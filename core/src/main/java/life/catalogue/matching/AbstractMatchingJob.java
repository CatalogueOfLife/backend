package life.catalogue.matching;

import life.catalogue.api.jackson.PermissiveEnumSerde;
import life.catalogue.api.model.*;
import life.catalogue.api.util.VocabularyUtils;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.MatchType;
import life.catalogue.api.vocab.MatchingMode;
import life.catalogue.api.vocab.TabularFormat;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.common.io.*;
import life.catalogue.api.vocab.JobPriority;
import life.catalogue.concurrent.*;
import life.catalogue.config.MatchingConfig;
import life.catalogue.csv.CsvReader;
import life.catalogue.dao.TreeStreams;
import life.catalogue.interpreter.NameInterpreter;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.parser.*;

import org.gbif.dwc.terms.DwcTerm;
import org.gbif.dwc.terms.Term;
import org.gbif.nameparser.api.Rank;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.regex.Pattern;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.annotation.Nullable;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.exception.ExceptionUtils;
import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.univocity.parsers.common.AbstractParser;
import com.univocity.parsers.common.AbstractWriter;
import com.univocity.parsers.common.ParsingContext;
import com.univocity.parsers.common.ResultIterator;
import com.univocity.parsers.csv.CsvWriter;
import com.univocity.parsers.csv.CsvWriterSettings;
import com.univocity.parsers.tsv.TsvWriter;
import com.univocity.parsers.tsv.TsvWriterSettings;

import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;

/**
 * Matching job for users that does not have the power to insert names into the names index.
 * Rematching of datasets is done by the DatasetMatcher instead.
 */
public abstract class AbstractMatchingJob extends DatasetJob {
  private static final Logger LOG = LoggerFactory.getLogger(AbstractMatchingJob.class);
  private static final String CUSTOM_COL_PREFIX = "original_";
  private static final CsvWriterSettings CSV = new CsvWriterSettings();
  static {
    CSV.setQuotationTriggers('"', ',');
  }

  /**
   * The "original" input columns emitted when the names to match come from a ChecklistBank source dataset
   * instead of a file upload. A file upload echoes its own raw header back; a source dataset has none, so
   * these mirror the {@link SimpleName} fields the matcher is given.
   */
  private static final String[] SOURCE_HEADER = {
    "ID", "scientificName", "authorship", "phrase", "rank", "code", "group", "status"
  };

  private static String[] sourceRow(SimpleName sn) {
    return new String[]{
      sn.getId(),
      sn.getName(),
      sn.getAuthorship(),
      sn.getPhrase(),
      str(sn.getRank()),
      str(sn.getCode()),
      str(sn.getGroup()),
      str(sn.getStatus())
    };
  }

  /**
   * Supplies the matcher to run against. Resolved on the job thread rather than at construction time, because
   * building a persistent store for a large dataset takes minutes and jobs are constructed on an HTTP request
   * thread.
   */
  @FunctionalInterface
  public interface MatcherSupplier {
    UsageMatcher get() throws IOException;
  }

  protected final MatchingConfig cfg;
  private final MatcherSupplier matcherSupplier;
  // resolved lazily by matcher(), so a job that is never executed never acquires (or builds) one
  private volatile UsageMatcher matcher;
  // whether this job acquired the matcher from the factory and must release it when done (vs. a shared,
  // externally-owned matcher like the standalone matching server's fixed instance)
  private final boolean ownsMatcher;
  private final java.util.concurrent.atomic.AtomicBoolean matcherReleased = new java.util.concurrent.atomic.AtomicBoolean(false);
  private final MatchingUtils utils;
  private final NameInterpreter interpreter = new NameInterpreter(new DatasetSettings(), true);
  // job specifics
  protected final MatchingRequest req;
  protected final JobResult result;
  protected final UsageCounter counter = new UsageCounter();
  private List<? extends SimpleName> rootClassification;

  public AbstractMatchingJob(MatchingRequest req, int userKey, Dataset dataset, List<? extends SimpleName> rootClassification,
                             MatcherSupplier matcherSupplier, boolean ownsMatcher, MatchingConfig cfg, NameIndex nidx) {
    super(req.getDatasetKey(), userKey, JobPriority.LOW);
    req.setMode(supportedMode(req.getMode()));
    this.logToFile = true;
    this.cfg = cfg;
    this.utils = new MatchingUtils(nidx);
    this.req = Preconditions.checkNotNull(req);
    this.result = new JobResult(getKey());
    this.dataset = dataset;
    this.matcherSupplier = Preconditions.checkNotNull(matcherSupplier);
    this.ownsMatcher = ownsMatcher;
    this.rootClassification = rootClassification;
  }

  /**
   * Resolves the matcher on first use — i.e. on the job thread — and caches it for the rest of the job.
   * Jobs execute single threaded, so no locking is needed here.
   */
  private UsageMatcher matcher() throws IOException {
    UsageMatcher m = matcher;
    if (m == null) {
      m = matcherSupplier.get();
      matcher = m;
    }
    return m;
  }

  /**
   * Only needed for source dataset requests
   */
  public abstract SqlSession openSession();

  @Override
  public JobResult getResult() {
    return result;
  }

  public MatchingRequest getRequest() {
    return req;
  }

  @Override
  public Object getParams() {
    return req;
  }

  @Override
  public String getEmailTemplatePrefix() {
    return "matching";
  }

  @Override
  public boolean isDuplicate(BackgroundJob other) {
    if (other instanceof AbstractMatchingJob) {
      var mj = (AbstractMatchingJob) other;
      return req.equals(mj.req);
    }
    return super.isDuplicate(other);
  }

  /**
   * @param os the stream to write to. Will be closed by this method!
   * @throws Exception
   */
  protected void matchToOut(OutputStream os) throws Exception {
    // the single entry point for every matching job, so this is where the matcher gets resolved
    final UsageMatcher matcher = matcher();
    LOG.info("Matching names against dataset {}", matcher.datasetKey);
    try (BufferedOutputStream bos = new BufferedOutputStream(os);
         ZipOutputStream zos = new ZipOutputStream(bos)
    ) {
      zos.putNextEntry(new ZipEntry(req.resultFileName()));

      AbstractWriter<?> writer = req.getFormat() == TabularFormat.CSV ?
                                 new CsvWriter(zos, StandardCharsets.UTF_8, CSV) :
                                 new TsvWriter(zos, StandardCharsets.UTF_8, new TsvWriterSettings());
      // match
      if (req.getUpload() != null) {
        LOG.info("Match uploaded names from {}", req.getUpload());
        try {
          var mstream = streamUpload();
          writeMatches(writer, mstream.mapper.rawHeader, mstream.stream, matcher);
        } finally {
          // delete file upload, also when matching failed
          FileUtils.deleteQuietly(req.getUpload());
        }

      } else if (req.getSourceDatasetKey() != null) {
        try (SqlSession session = openSession()) {
          // we need to swap datasetKey for sourceDatasetKey - we dont want to traverse and match the target!
          final TreeTraversalParameter ttp = new TreeTraversalParameter(req);
          ttp.setDatasetKey(req.getSourceDatasetKey());
          final AtomicLong count = new AtomicLong(0);
          writeMatches(writer, SOURCE_HEADER, TreeStreams.dataset(session, ttp)
                                          .map(sn -> {
                                            // capture the source usage as the "original" input before we alter its classification
                                            String[] row = sourceRow(sn);
                                            if (rootClassification != null) {
                                              List<SimpleName> cl = new ArrayList<>();
                                              cl.addAll(sn.getClassification());
                                              cl.addAll(rootClassification);
                                              sn.setClassification(cl);
                                            }
                                            return new IssueName(sn, new IssueContainer.Simple(), row, count.incrementAndGet());
                                          }), matcher
          );
        }

      } else {
        throw new IllegalArgumentException("Upload or sourceDatasetKey required");
      }
      writer.flush();
      zos.closeEntry();
    }
  }

  static class IssueName {
    final SimpleNameClassified<SimpleName> name;
    final IssueContainer issues;
    final long line;
    final String[] row;

    IssueName(SimpleNameClassified<SimpleName> name, IssueContainer issues, String[] row, long line) {
      this.issues = issues;
      this.name = name;
      this.line = line;
      this.row = row;
    }
  }

  private void writeMatches(AbstractWriter<?> writer, String[] srcHeader, Stream<IssueName> names, UsageMatcher matcher) {
    AtomicLong none = new AtomicLong(0);
    try (names) {
      // write header
      List<String> cols = new ArrayList<>();
      // first the original columns, prefixed by "original_"
      if (srcHeader != null) {
        for (var h : srcHeader) {
          cols.add(CUSTOM_COL_PREFIX + StringUtils.stripToEmpty(h));
        }
      }
      final int firstColIdx = cols.size();
      cols.addAll(List.of(
        "matchType",
        "matchIssues",
        "ID",
        "rank",
        "scientificName",
        "authorship",
        "status",
        "acceptedID",
        "acceptedScientificName",
        "acceptedAuthorship",
        "kingdom",
        "phylum",
        "class",
        "order",
        "family",
        "genus",
        "classification"
      ));
      writer.writeHeaders(cols);
      final int size = cols.size();

      // match & write to file
      names.forEach(n -> {
        var m = match(n, matcher);
        var row = new String[size];
        // first add all original input columns if provided
        if (srcHeader != null && n.row != null) {
          int idx = 0;
          for (String val : n.row) {
            // make sure we dont have more columns than headers
            if (idx < firstColIdx) {
              row[idx] = val;
            }
            idx++;
          }
        }

        row[firstColIdx] = str(m.type);
        row[firstColIdx+1] = concat(m.issues);
        if (m.usage != null) {
          row[firstColIdx+2] = m.usage.getId();
          row[firstColIdx+3] = str(m.usage.getRank());
          row[firstColIdx+4] = m.usage.getName();
          row[firstColIdx+5] = m.usage.getAuthorship();
          row[firstColIdx+6] = str(m.usage.getStatus());
          if (m.usage.getStatus().isSynonym() && !m.usage.getClassification().isEmpty()) {
            var acc = m.usage.getClassification().get(0);
            row[firstColIdx+7] = acc.getId();
            row[firstColIdx+8] = acc.getName();
            row[firstColIdx+9] = acc.getAuthorship();
          } else {
            row[firstColIdx+7] = null;
            row[firstColIdx+8] = null;
            row[firstColIdx+9] = null;
          }
          Classification cl = new Classification(m.usage.getClassification());
          row[firstColIdx+10] = cl.getKingdom();
          row[firstColIdx+11] = cl.getPhylum();
          row[firstColIdx+12] = cl.getClass_();
          row[firstColIdx+13] = cl.getOrder();
          row[firstColIdx+14] = cl.getFamily();
          row[firstColIdx+15] = cl.getGenus();
          row[firstColIdx+16] = str(m.usage.getClassification());
        } else {
          none.incrementAndGet();
        }
        writer.writeRow(row);
        counter.inc(n.name);
        if (counter.get() % 10_000 == 0) {
          LOG.debug("Matched {} out of {} names against dataset {} so far", counter.get() - none.get(), counter, matcher.datasetKey);
        }
      });

    } catch (Exception e) {
      writer.writeRow(String.format("Matching failed on line #%s: %s", counter.get()+1, e.getMessage()));
      writer.writeRow(ExceptionUtils.getStackTrace(e));
      LOG.error("Matching failed on line #{}: {}", counter.get()+1, e.getMessage(), e);
      throw e;

    } finally {
      writer.flush();
      LOG.info("Matched {} out of {} names against dataset {}", counter.get()-none.get(), counter, matcher.datasetKey);
    }
  }

  /**
   * Releases the matcher lease we acquired for this job (no-op for a caller-owned matcher). Idempotent and
   * safe to call from the job's lifecycle finally and from the creator on a failed submit, so the shared
   * store's lease is balanced on every exit path.
   */
  public void releaseMatcher() {
    UsageMatcher m = matcher; // null when the job never ran, so nothing was ever acquired
    if (m != null && ownsMatcher && matcherReleased.compareAndSet(false, true)) {
      try {
        m.close();
      } catch (Exception ex) {
        LOG.warn("Failed to release matcher for dataset {}", m.datasetKey, ex);
      }
    }
  }

  /**
   * @return the given mode, RELAXED if none
   */
  public static MatchingMode supportedMode(@Nullable MatchingMode mode) {
    return mode == null ? MatchingMode.RELAXED : mode;
  }

  private UsageMatchWithOriginal match(IssueName n, UsageMatcher matcher) {
    UsageMatch match = interpretAndMatch(n.name, MatchingUtils.toSimpleNameCached(n.name.getClassification()), n.issues, false,
      req.getMode(), interpreter, utils, matcher);
    return new UsageMatchWithOriginal(match, n.issues, n.name, n.line);
  }

  public static UsageMatch interpretAndMatch(SimpleName sn, List<SimpleNameCached> classification, IssueContainer issues, boolean verbose,
                                       NameInterpreter interpreter, MatchingUtils utils, UsageMatcher matcher
  ) {
    return interpretAndMatch(sn, classification, issues, verbose, MatchingMode.RELAXED, interpreter, utils, matcher);
  }

  /**
   * Matches an external query, writing nothing. See {@link UsageMatcher#match(SimpleNameClassified, MatchingMode, boolean)}.
   * @param mode RELAXED if null
   */
  public static UsageMatch interpretAndMatch(SimpleName sn, List<SimpleNameCached> classification, IssueContainer issues, boolean verbose,
                                       @Nullable MatchingMode mode, NameInterpreter interpreter, MatchingUtils utils, UsageMatcher matcher
  ) {
    return interpretAndMatch(sn, classification, issues, verbose, mode, Set.of(), interpreter, utils, matcher);
  }

  /**
   * @param exclude ids of usages to exclude with all their descendants
   */
  public static UsageMatch interpretAndMatch(SimpleName sn, List<SimpleNameCached> classification, IssueContainer issues, boolean verbose,
                                       @Nullable MatchingMode mode, Set<String> exclude, NameInterpreter interpreter,
                                       MatchingUtils utils, UsageMatcher matcher
  ) {
    if (StringUtils.isBlank(sn.getName()) && classification != null && !classification.isEmpty()) {
      // no usable name, e.g. epithets without any genus: only the classification can be matched, never in STRICT mode
      return matcher.matchClassification(classification, mode, exclude, verbose);
    }
    return matchQuery(sn, classification, issues, verbose, mode, exclude, interpreter, utils, matcher).match();
  }

  /**
   * @param query the name as it was matched in the end, null if it cannot be parsed
   * @param rankIgnored true if the match was only found by ignoring the given rank
   */
  public record QueryMatch(@Nullable QueryName query, UsageMatch match, boolean rankIgnored) {}

  /**
   * Interprets and matches a name, which needs to be given. A given rank that contradicts the name, a subspecies or a
   * genus sent as a species, keeps the matcher from finding it, so unless the mode is STRICT such a name that was not
   * found exactly is matched again without the rank. A rank that fits the name stays binding.
   * An aggregate marker in the name, agg., coll. or group, wins over any other rank sent with it unless the mode is
   * STRICT, as it says the name is a broader concept than the species it is named after.
   * See https://github.com/CatalogueOfLife/backend/issues/1649 and https://github.com/gbif/portal-feedback/issues/2935
   * @param mode RELAXED if null
   */
  public static QueryMatch matchQuery(SimpleName sn, List<SimpleNameCached> classification, IssueContainer issues, boolean verbose,
                                      @Nullable MatchingMode mode, NameInterpreter interpreter, MatchingUtils utils, UsageMatcher matcher
  ) {
    return matchQuery(sn, classification, issues, verbose, mode, Set.of(), interpreter, utils, matcher);
  }

  /**
   * @param exclude ids of usages to exclude with all their descendants, see {@link UsageMatcher#match(SimpleNameClassified, MatchingMode, Set, boolean)}
   */
  public static QueryMatch matchQuery(SimpleName sn, List<SimpleNameCached> classification, IssueContainer issues, boolean verbose,
                                      @Nullable MatchingMode mode, Set<String> exclude, NameInterpreter interpreter,
                                      MatchingUtils utils, UsageMatcher matcher
  ) {
    var qm = matchQuery0(sn, classification, issues, verbose, mode, exclude, interpreter, utils, matcher);
    if (qm.match().fuzzyEdits != null) {
      issues.add(Issue.MATCHING_FUZZY);
    }
    return qm;
  }

  private static QueryMatch matchQuery0(SimpleName sn, List<SimpleNameCached> classification, IssueContainer issues, boolean verbose,
                                        @Nullable MatchingMode mode, Set<String> exclude, NameInterpreter interpreter,
                                        MatchingUtils utils, UsageMatcher matcher
  ) {
    final boolean relaxedRanks = mode == null || mode.relaxedRanks();
    if (relaxedRanks && sn.getRank() != null && sn.getRank() != Rank.SPECIES_AGGREGATE && isAggregate(sn.getName())) {
      var unranked = new SimpleName(sn);
      unranked.setRank(null);
      var parsed = interpret(unranked, classification, issues, interpreter, utils);
      if (parsed.isPresent()) {
        issues.add(Issue.INCONSISTENT_NAME);
        return new QueryMatch(parsed.get(), matcher.match(parsed.get(), mode, exclude, verbose), true);
      }
    }
    var query = interpret(sn, classification, issues, interpreter, utils);
    if (query.isEmpty()) {
      return new QueryMatch(null, UsageMatch.empty(matcher.getDatasetKey()), false);
    }
    var m = matcher.match(query.get(), mode, exclude, verbose);
    if (relaxedRanks && !isExactOrVariant(m) && rankContradictsName(sn.getName(), query.get().getRank())) {
      var unranked = new SimpleName(sn);
      unranked.setRank(null);
      var parsed = interpret(unranked, classification, new IssueContainer.Simple(), interpreter, utils);
      if (parsed.isPresent()) {
        var m2 = matcher.match(parsed.get(), mode, exclude, verbose);
        if (isExactOrVariant(m2) || (!m.isMatch() && m2.isMatch()) || isLowerHigherRank(m2, m)) {
          issues.add(Issue.INCONSISTENT_NAME);
          return new QueryMatch(parsed.get(), m2, true);
        }
      }
    }
    return new QueryMatch(query.get(), m, false);
  }

  private static boolean isExactOrVariant(UsageMatch m) {
    return m.isMatch() && (m.type == MatchType.EXACT || m.type == MatchType.VARIANT);
  }

  /**
   * A contradicting rank also keeps the higher ranks of a name from being found: Culicoides sp. sent as a genus does
   * not count its own genus as a higher rank and ends at the family of its classification.
   * @return true if both are higher rank matches and m2 is the lower, so more precise one
   */
  private static boolean isLowerHigherRank(UsageMatch m2, UsageMatch m) {
    return m2.isMatch() && m.isMatch() && m2.type == MatchType.HIGHERRANK && m.type == MatchType.HIGHERRANK
      && m.usage.getRank().higherThan(m2.usage.getRank());
  }

  /**
   * @return true if the parser reads the name as a species aggregate, which only a marker like agg. or group makes
   */
  private static boolean isAggregate(String name) {
    return name != null && NameParser.PARSER.parse(name)
      .map(pnu -> pnu.getName().getRank() == Rank.SPECIES_AGGREGATE)
      .orElse(false);
  }

  /**
   * True if the given rank contradicts the rank the parser reads from the name alone: a trinomial or a binomial
   * sent with another rank, or a single word sent as SPECIES or lower. A name the parser cannot rank is only
   * contradicted by a species or lower rank.
   */
  @VisibleForTesting
  static boolean rankContradictsName(String name, @Nullable Rank given) {
    if (given == null) {
      return false;
    }
    Rank parsed = NameParser.PARSER.parse(name).map(pnu -> pnu.getName().getRank()).orElse(null);
    if (parsed == null || parsed == Rank.UNRANKED || parsed == Rank.OTHER) {
      return given.isSpeciesOrBelow();
    }
    if (parsed == Rank.INFRASPECIFIC_NAME) {
      return !given.isInfraspecific();
    }
    return parsed != given;
  }

  /**
   * Parses a name to be matched and looks it up in the names index.
   * This is the entry point for all external match queries, so it never inserts into the names index:
   * the index is only ever built from names held in ChecklistBank.
   * @return the name as the usage matcher expects it, empty and flagged as unparsable if it cannot be parsed
   */
  public static Optional<QueryName> interpret(SimpleName sn, List<SimpleNameCached> classification,
                                              IssueContainer issues, NameInterpreter interpreter, MatchingUtils utils
  ) {
    var opt = interpreter.interpret(sn, issues);
    if (opt.isPresent()) {
      NameUsageBase nu = (NameUsageBase) NameUsage.create(sn.getStatus(), opt.get().getName());
      // replace name parsers unranked with null to let the matcher know its coming from outside
      if (nu.getRank() == Rank.UNRANKED) {
        nu.getName().setRank(null);
      }
      var snc = utils.toSimpleNameClassified(nu, classification, false);
      return Optional.of(new QueryName(snc, classification, unmarkedRank(sn.getName(), nu.getName())));
    }
    issues.add(Issue.UNPARSABLE_NAME);
    return Optional.empty();
  }

  /**
   * @param query the name as it was queried
   * @param n the interpreted name, which shows the rank marker of its rank whether the query had one or not
   * @return true if the interpreted name is infraspecific, but the queried name has no rank marker between its epithets,
   *         e.g. Anas platyrhynchos domesticus sent with the rank variety
   */
  @VisibleForTesting
  static boolean unmarkedRank(@Nullable String query, Name n) {
    if (query == null || n.getRank() == null || !n.getRank().isInfraspecific()
        || n.getSpecificEpithet() == null || n.getInfraspecificEpithet() == null) {
      return false;
    }
    return Pattern.compile("(?<!\\p{L})" + Pattern.quote(n.getSpecificEpithet()) + "\\s+" + Pattern.quote(n.getInfraspecificEpithet()) + "(?!\\p{L})",
      Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(query).find();
  }

  private static class MappedStream {
    final RowMapper mapper;
    final Stream<IssueName> stream;

    private MappedStream(RowMapper mapper, Stream<IssueName> stream) {
      this.mapper = mapper;
      this.stream = stream;
    }
  }
  /**
   * Streams the uploaded file. Closing the returned stream closes the file, which is also closed if this fails,
   * e.g. on a missing header or name column.
   */
  private MappedStream streamUpload() throws IOException {
    final InputStream data = new FileInputStream(req.getUpload());
    try {
      return streamUpload(data);
    } catch (IOException | RuntimeException e) {
      IOUtils.closeQuietly(data);
      throw e;
    }
  }

  private MappedStream streamUpload(final InputStream data) throws IOException {
    var reader  = CharsetDetectingStream.createReader(data);
    // an explicit csv or tsv content type is kept as the upload file suffix, anything else is probed
    final String suffix = FilenameUtils.getExtension(req.getUpload().getName()).toLowerCase();
    final boolean explicit = suffix.equals("csv") || suffix.equals("tsv");
    final var fileFormat = explicit ?
                           TabularFormat.valueOf(suffix.toUpperCase()) :
                           TabularFormatDetection.detectFormat(req.getUpload(), reader.charset);
    LOG.info("Treat upload file {} as {} ({}) with {} encoding", req.getUpload(), fileFormat,
      explicit ? "content type" : "detected", reader.charset);
    final AbstractParser<?> parser = fileFormat == TabularFormat.CSV ?
                               TabReader.newParser(CsvReader.csvSetting()) :
                               TabReader.newParser(CsvReader.tsvSetting());

    parser.beginParsing(reader);
    ResultIterator<String[], ParsingContext> iter = parser.iterate(reader).iterator();
    final RowMapper mapper = new RowMapper(iter.next());

    // the parser only closes its input once it read it to the end
    Stream<String[]> rowStream = StreamSupport.stream(Spliterators.spliteratorUnknownSize(iter, Spliterator.ORDERED), false)
      .onClose(() -> IOUtils.closeQuietly(data));

    return new MappedStream(mapper, rowStream.map(row -> {
      final IssueContainer issues = new IssueContainer.Simple();
      long line = iter.getContext().currentLine();
      try {
        return new IssueName(mapper.build(row, issues), issues, row, line);
      } catch (Exception e) {
        LOG.error("Error parsing line {}", line, e);
        issues.add(Issue.NOT_INTERPRETED);
        return new IssueName(null, issues, row, line);
      }
    }));
  }

  static String str(Enum<?> val) {
    return val == null ? null : PermissiveEnumSerde.enumValueName(val);
  }

  static String str(List<SimpleNameCached> classification) {
    StringBuilder sb = new StringBuilder();
    for (var sn : classification) {
      if (sb.length()>1) {
        sb.append("|");
      }
      sb.append(sn.getRank());
      sb.append(":");
      sb.append(sn.getLabel());
    }
    return sb.toString();
  }

  static String concat(IssueContainer issues) {
    if (issues != null) {
      StringBuilder sb = new StringBuilder();
      for (var iss : issues.getIssues()) {
        if (sb.length()>1) {
          sb.append(";");
        }
        sb.append(iss);
      }
      return sb.toString();
    }
    return null;
  }

  static class RowMapper {
    final Object2IntMap<Term> header;
    final String[] rawHeader;

    public RowMapper(String[] header) {
      if (header == null) {
        throw new IllegalArgumentException("Header columns required. Failed to read matching input");
      }
      this.rawHeader = header;
      this.header = new Object2IntOpenHashMap<>();
      int idx = 0;
      for (String h : header) {
        var opt = VocabularyUtils.findTerm(ColdpTerm.ID.prefix(), h, false);
        if (opt.isPresent()){
          this.header.put(opt.get(), idx);
        }
        idx++;
      }
      if (!hasAny(ColdpTerm.scientificName, ColdpTerm.genericName, ColdpTerm.genus, ColdpTerm.specificEpithet,
        DwcTerm.genericName, DwcTerm.specificEpithet)) {
        throw new IllegalArgumentException("scientificName, genericName or specificEpithet column required");
      }
    }

    private boolean hasAny(Term... terms) {
      for (Term t : terms) {
        if (header.containsKey(t)) return true;
      }
      return false;
    }

    String val(Term t, String[] row) {
      return header.containsKey(t) ? row[header.getInt(t)] : null;
    }

    /**
     * @return the first value of the given terms, so ColDP and Darwin Core columns can both be used
     */
    String val(Term t1, Term t2, String[] row) {
      return StringUtils.firstNonBlank(val(t1, row), val(t2, row));
    }

    <T extends Enum<?>> T parse(Term t, String[] row, Parser<T> parser, Issue unparsableIssue, IssueContainer issues) {
      String val = val(t, row);
      return SafeParser.parse(parser, val).orNull(unparsableIssue, issues);
    }

    <T extends Enum<?>> T parse(Term t, String[] row, EnumNoteParser<T> parser, Issue unparsableIssue, IssueContainer issues) {
      String val = val(t, row);
      var note = SafeParser.parse(parser, val).orNull(unparsableIssue, issues);
      return note == null ? null : note.val;
    }

    SimpleNameClassified<SimpleName> build(String[] row, IssueContainer issues) {
      final SimpleNameClassified<SimpleName> sn = new SimpleNameClassified<>();
      sn.setId(val(ColdpTerm.ID, row));
      sn.setAuthorship(val(ColdpTerm.authorship, row));
      Rank rank = parse(ColdpTerm.rank, row, RankParser.PARSER, Issue.RANK_INVALID, issues);
      sn.setCode(parse(ColdpTerm.code, row, NomCodeParser.PARSER, Issue.NOMENCLATURAL_CODE_INVALID, issues));
      sn.setStatus(parse(ColdpTerm.status, row, TaxonomicStatusParser.PARSER, Issue.TAXONOMIC_STATUS_INVALID, issues));

      Classification cl = new Classification();
      for (var entry : header.object2IntEntrySet()) {
        Term t = entry.getKey();
        if (t instanceof ColdpTerm) {
          ColdpTerm ct = (ColdpTerm) t;
          cl.setByTerm(ct, row[entry.getIntValue()]);
        } else if (t instanceof DwcTerm) {
          DwcTerm dt = (DwcTerm) t;
          cl.setByTerm(dt, row[entry.getIntValue()]);
        }
      }
      // the name can also be given in parts, as an abbreviated genus or by the classification alone
      var assembled = NameAssembler.build(val(ColdpTerm.scientificName, row), null,
        val(ColdpTerm.genericName, DwcTerm.genericName, row), val(ColdpTerm.specificEpithet, DwcTerm.specificEpithet, row),
        val(ColdpTerm.infraspecificEpithet, DwcTerm.infraspecificEpithet, row), rank, cl);
      if (assembled.fromClassification()) {
        rank = assembled.rank();
        cl.clearRankAndBelow(rank);
      }
      sn.setName(assembled.name());
      sn.setRank(rank);
      sn.setClassification(cl.asSimpleNames());

      return sn;
    }

  }

}
