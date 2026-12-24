package life.catalogue.csv;

import life.catalogue.api.model.VerbatimRecord;
import life.catalogue.api.util.VocabularyUtils;
import life.catalogue.api.vocab.Issue;
import life.catalogue.common.io.CharsetDetectingStream;
import life.catalogue.common.io.PathUtils;

import org.gbif.dwc.terms.DwcTerm;
import org.gbif.dwc.terms.Term;
import org.gbif.dwc.terms.TermFactory;
import org.gbif.dwc.terms.UnknownTerm;
import org.gbif.nameparser.api.Rank;

import java.io.BufferedReader;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

import javax.annotation.Nullable;

import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CharMatcher;
import com.google.common.base.Joiner;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.univocity.parsers.common.*;
import com.univocity.parsers.csv.CsvParserSettings;
import com.univocity.parsers.tsv.TsvParserSettings;

import static life.catalogue.common.io.TabReader.newParser;
/**
 * A reader giving access to a set of delimited text files in a folder
 * by offering verbatim values as standard TermRecords.
 * <p>
 * Very basic value cleaning is done:
 * - NULL and \N values are considered null
 * - Whitespace including control characters is trimmed and collapsed to a single space
 * - Unicode characters are normalised into the composed NFC form.
 * This includes the combining modifier characters, see https://docs.oracle.com/javase/tutorial/i18n/text/normalizerapi.html
 * <p>
 * It forms the basis for reading ColDP, DWC and ACEF files.
 */
public class CsvReader implements AutoCloseable {
  private static final Logger LOG = LoggerFactory.getLogger(CsvReader.class);
  private static final TsvParserSettings TSV = new TsvParserSettings();
  private static final CsvParserSettings CSV = new CsvParserSettings();
  private static final CharMatcher SPACE_MATCHER = CharMatcher.whitespace().or(CharMatcher.javaIsoControl());
  public static final String LOGO_FILENAME = "logo.png";
  private static final Term UNKNOWN_TERM = TermFactory.instance().findTerm("void", false);
  public static final String ARCHIVE_SUFFIX = "archive";

  static {
    // try with tabs as default if autoconfig fails
    for (CommonParserSettings<?> common : List.of(TSV, CSV)) {
      common.setLineSeparatorDetectionEnabled(true);
      common.setSkipEmptyLines(true);
      common.setReadInputOnSeparateThread(false);
      common.trimValues(true);
      common.setNullValue(null);
      common.setMaxColumns(256);
      common.setMaxCharsPerColumn(64 * 1024 * 1024);
    }
  }

  private static final Set<String> SUFFICES = Set.of("csv", "tsv", "tab", "txt", "text", "archive", "dwca");
  private static final Pattern NULL_PATTERN = Pattern.compile("^\\s*(\\\\N|\\\\?NULL|null)\\s*$");
  private static final int STREAM_CHARACTERISTICS = Spliterator.ORDERED | Spliterator.DISTINCT | Spliterator.NONNULL | Spliterator.IMMUTABLE;
  
  private static final Joiner LINE_JOIN = Joiner.on('\n');
  
  protected final Path folder;
  private final String subfolder;
  // live iterators with an open data file stream, to be released by close()
  private final Set<TermRecIterator> openIterators = Collections.newSetFromMap(new ConcurrentHashMap<>());
  protected final Map<Term, Schema> schemas = Maps.newHashMap();
  protected final MappingInfos mappingFlags = new MappingInfos();
  // if we encounter tab delimted files we ignore any quotes!
  private static final Character[] delimiterCandidates = {'\t', ',', ';', '|'};
  // we also use \0 for hopefully no quote, but convert the combination of \t and \0 to TsvFormat
  private static final Character[] quoteCandidates = {'"', '\'', '\0'};

  public static TsvParserSettings tsvSetting() {
    return TSV.clone();
  }
  public static CsvParserSettings csvSetting() {
    return CSV.clone();
  }
  /**
   * @param folder
   */
  protected CsvReader(Path folder, String termPrefix, String subfolder) throws IOException {
    if (!Files.isDirectory(folder)) {
      throw new FileNotFoundException("Folder does not exist: " + folder);
    }
    this.folder = folder;
    this.subfolder = subfolder;
    discoverSchemas(termPrefix);
    validate();
  }
  
  /**
   * @param termPrefix optional preferred term namespace prefix to use when looking up class & property terms
   * @throws IOException
   */
  protected void discoverSchemas(String termPrefix) throws IOException {
    // allow root directory, optional data subfolder or a subfolder called like the format
    List<Path> dirs = Lists.newArrayList(folder, folder.resolve("data"));
    if (subfolder != null) {
      dirs.add(folder.resolve(subfolder));
    }
    
    for (Path dir : dirs) {
      for (Path df : listDataFiles(dir)) {
        putSchema(buildSchema(df, termPrefix));
      }
      discoverMoreSchemas(dir);
    }
  }
  
  protected void discoverMoreSchemas(Path dir) throws IOException {
    // override to discover more schemas in any of the supported folders
  }
  
  /**
   * Override to add custom validations and set the mapping flags
   */
  protected void validate() {
    // check at least one schema exists
    if (isEmpty()) {
      throw new SourceInvalidException("No data files found in " + folder);
    }
  }

  /**
   * Replaces an existing schema by its row type.
   * Can be used to "modify" a schema which is final.
   */
  public void updateSchema(Schema s) {
    schemas.put(s.rowType, s);
  }

  protected void putSchema(Schema s) {
    if (s != null) {
      if (schemas.containsKey(s.rowType)) {
        Schema first = schemas.get(s.rowType);
        if (rowTypeMatchesFilename(s) && !rowTypeMatchesFilename(first)) {
          LOG.warn("Replace existing schema for rowtype {} with new schema {} that also matches the filename", s.rowType, s);
          schemas.put(s.rowType, s);
        } else {
          LOG.warn("Rowtype {} exists already. Skip later schema {}", s.rowType, s);
        }
      } else {
        schemas.put(s.rowType, s);
      }
    }
  }

  private static boolean rowTypeMatchesFilename(Schema s) {
    String fn = PathUtils.getBasename(s.getFirstFile());
    return fn.equalsIgnoreCase(s.rowType.simpleName());
  }

  protected void filterSchemas(Predicate<Term> keepRowType) {
    // allow only COL row types
    Iterator<Schema> iter = schemas.values().iterator();
    while (iter.hasNext()) {
      Schema s = iter.next();
      if (!keepRowType.test(s.rowType)) {
        LOG.info("Remove non COL rowType {} for file {}", s.rowType, s.getFirstFile());
        iter.remove();
      }
    }
  }
  
  /**
   * Finds a file of the source by its path relative to the folder.
   * That path is often taken from the source itself, so it is only followed within the folder.
   *
   * @param filename relative path
   * @return the path of the existing file or empty if there is no such file within the folder
   */
  protected Optional<Path> findFile(String filename) throws IOException {
    final Path file;
    try {
      file = folder.resolve(filename);
    } catch (InvalidPathException e) {
      LOG.warn("Invalid file path {}", filename);
      return Optional.empty();
    }
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    // resolves symbolic links too
    if (!file.toRealPath().startsWith(folder.toRealPath())) {
      LOG.warn("Ignore file {} outside of the source folder", filename);
      return Optional.empty();
    }
    return Optional.of(file);
  }
  
  /**
   * @param termPrefix optional preferred term namespace prefix to use when looking up class & property terms
   */
  public static CsvReader from(Path folder, String termPrefix) throws IOException {
    return new CsvReader(folder, termPrefix, null);
  }

  public static CsvReader from(Path folder) throws IOException {
    return from(folder, null);
  }
  
  protected void requireSchema(Term rowType) {
    if (!hasData(rowType)) {
      throw new SourceInvalidException(rowType + " file required but missing from " + folder);
    }
  }

  protected Term findFirstSchema(Term... rowTypes) {
    for (Term rt : rowTypes) {
      if (hasData(rt)) {
        return rt;
      }
    }
    return null;
  }

  protected Term requireOneSchema(Term... rowTypes) {
    for (Term rt : rowTypes) {
      if (hasData(rt)) {
        return rt;
      }
    }
    throw new SourceInvalidException("One of " + concat(rowTypes) + " files required but all are missing from " + folder);
  }

  protected void require(Term rowType, Term... term) {
    for (Term t : term) {
      if (hasData(rowType) && !hasData(rowType, t)) {
        Schema s = schemas.remove(rowType);
        LOG.warn("Required term {} missing. Ignore file {}!", t, s.getFirstFile());
      }
    }
  }

  /**
   * Makes sure at least one of the given terms is mapped
   */
  protected void requireOne(Term rowType, Term... terms) {
    if (hasData(rowType)) {
      for (Term t : terms) {
        if (hasData(rowType, t)) {
          // found at least one, good!
          return;
        }
      }
      Schema s = schemas.remove(rowType);
      LOG.warn("One term required from {} but all missing. Ignore file {}!", concat(terms), s.getFirstFile());
    }
  }

  private static String concat(Term... terms){
    return Arrays.stream(terms).map(Term::prefixedName).collect(Collectors.joining(", "));
  }

  protected void disallow(Term rowType, Term term) {
    if (hasData(rowType) && hasData(rowType, term)) {
      LOG.warn("Removing disallowed term {} in {}", term, rowType);
      Schema s = schemas.get(rowType);
      List<Schema.Field> cols = new ArrayList<>();
      for (Schema.Field f : s.columns) {
        if (f.term == term) {
          cols.add(new Schema.Field(UNKNOWN_TERM, f.index));
        } else {
          cols.add(f);
        }
      }
      Schema s2 = new Schema(s.files, s.rowType, s.encoding, s.settings, cols);
      schemas.put(rowType, s2);
    }
  }

  protected <T extends Enum & Term> void reportMissingSchemas(Class<T> enumClass) {
    for (T t : enumClass.getEnumConstants()) {
      if (t.isClass() && !hasData(t)) {
        LOG.debug("{} schema not existing in {}", t.prefixedName(), enumClass.getSimpleName(), folder);
      }
    }
  }
  
  public MappingInfos getMappingFlags() {
    return mappingFlags;
  }
  
  /**
   * Detects the used CSV format by trying all combinations of delimiter and quote
   * and selecting the one with the most columns in a consistent manner
   */
  @VisibleForTesting
  static CommonParserSettings<?> discoverFormat(List<String> lines) {
    List<CommonParserSettings<?>> candidates = Lists.newLinkedList();
    // first try with plain TSV or CSV without quotes
    candidates.add(TSV.clone());
    candidates.add(CSV.clone());
    // now some other common delimiters
    for (char del : delimiterCandidates) {
      for (char quote : quoteCandidates) {
        CsvParserSettings cfg = CSV.clone();
        cfg.getFormat().setDelimiter(del);
        cfg.setDelimiterDetectionEnabled(false);
        cfg.getFormat().setQuote(quote);
        cfg.getFormat().setQuoteEscape(quote);
        cfg.setQuoteDetectionEnabled(false);
        candidates.add(cfg);
      }
    }
    // also try univocitys autodetection if nothing works
    CsvParserSettings univoc = CSV.clone();
    univoc.detectFormatAutomatically();
    candidates.add(univoc);
    
    // find best settings, default to autodetection if all others fail
    final String sample = LINE_JOIN.join(lines);
    CommonParserSettings<?> best = univoc;
    int maxCols = 0;
    int minTotalLength = 0;
    for (CommonParserSettings<?> cfg : candidates) {
      try {
        AbstractParser<?> parser = newSampleParser(cfg, sample);
        int cols = 0;
        int totalLength = 0;
        for (String[] row : parser.parseAll(new StringReader(sample))) {
          if (isAllNull(row)) continue;
          
          if (cols == 0) {
            // the first row is the header and defines how many columns this candidate yields
            cols = row.length;
          } else if (row.length > cols) {
            // more columns than the header means this delimiter also occurs unquoted inside the data, so it is the wrong one
            cols = -1;
            break;
          }
          // rows with fewer columns are fine - writers commonly omit trailing empty fields.
          // Rejecting those made a single short row disqualify the correct delimiter, leaving a bogus
          // single column fallback and a misleading "no data files found" error further down.
          totalLength += Arrays.stream(row).mapToInt(CsvReader::nullsafeLength).sum();
        }
        if (cols > maxCols || cols == maxCols && totalLength < minTotalLength) {
          best = cfg;
          maxCols = cols;
          minTotalLength = totalLength;
        }
        
      } catch (TextParsingException e) {
        // parser exception, e.g. if too many columns.
        // Swallow and simply consider failed attempt
      }
    }
    return best;
  }
  
  /**
   * Builds a parser for a sample of a file only. Univocity allocates the full maxCharsPerColumn as a char array for every
   * parser it builds, 128 MiB for our 64M limit, and sniffing the format of a single data file builds 16 parsers.
   * No column of the sample can be longer than the sample itself, so a limit just above its length never triggers.
   * The limit is only read when the parser is constructed, and it is restored straight after so the settings keep the
   * real limit for parsing the whole file.
   */
  private static AbstractParser<?> newSampleParser(CommonParserSettings<?> cfg, String sample) {
    final int max = cfg.getMaxCharsPerColumn();
    cfg.setMaxCharsPerColumn(sample.length() + 1);
    try {
      return newParser(cfg);
    } finally {
      cfg.setMaxCharsPerColumn(max);
    }
  }

  /**
   * Builds a parser for an entire data file. Univocity allocates the full maxCharsPerColumn upfront, see
   * {@link #newSampleParser(CommonParserSettings, String)}, and imports keep several files open at the same time.
   * No column can have more characters than its file has bytes, so the limit is lowered to that.
   */
  private static AbstractParser<?> newFileParser(CommonParserSettings<?> cfg, Path file) throws IOException {
    // the settings of a schema are shared by all its iterators
    final CommonParserSettings<?> set = cfg instanceof TsvParserSettings tsv ? tsv.clone() : ((CsvParserSettings) cfg).clone();
    set.setMaxCharsPerColumn((int) Math.min(cfg.getMaxCharsPerColumn(), Files.size(file) + 1));
    return newParser(set);
  }

  private static int nullsafeLength(String x) {
    return x == null ? 0 : x.length();
  }

  private Schema buildSchema(Path df, @Nullable String termPrefix) {
    return buildSchema(df, termPrefix, this::detectRowType);
  }

  private static Schema buildSchema(Path df, @Nullable String termPrefix, BiFunction<Schema, String, Optional<Term>> detectRowTypeFunc) {
    LOG.debug("Detecting schema for file {}", PathUtils.getFilename(df));
    try {
      try (CharsetDetectingStream in = CharsetDetectingStream.create(Files.newInputStream(df))) {
        final Charset charset = in.getCharset();
        LOG.info("Use encoding {} for file {}", charset, PathUtils.getFilename(df));
        
        List<String> lines = Lists.newArrayList();
        BufferedReader br = CharsetDetectingStream.createReader(in, in.getCharset());
        String line;
        while ((line = br.readLine()) != null && lines.size() < 20) {
          lines.add(line);
        }
        br.close();

        if (lines.size() < 2) {
          // first line MUST be a header row...
          LOG.info("{} contains no data", PathUtils.getFilename(df));

        } else if (containsNonTabularData(lines)) {
          LOG.info("{} contains no tabular data", PathUtils.getFilename(df));

        } else {
          CommonParserSettings<?> set = discoverFormat(lines);
          
          final String sample = LINE_JOIN.join(lines);
          AbstractParser<?> parser = newSampleParser(set, sample);
          parser.beginParsing(new StringReader(sample));
          String[] header = parser.parseNext();
          parser.stopParsing();
          
          if (header == null) {
            LOG.info("{} contains no data", PathUtils.getFilename(df));
            
          } else {
            int idx = 0;
            List<Schema.Field> columns = Lists.newArrayList();
            int unknownCounter = 0;
            for (String col : header) {
              if (StringUtils.isBlank(col)) {
                // a column without a name, e.g. the row names written by R or pandas, still is a column of the data
                idx++;
                continue;
              }
              Optional<Term> termOpt = VocabularyUtils.findTerm(termPrefix, col, false);
              if (termOpt.isPresent()) {
                Term term = termOpt.get();
                columns.add(new Schema.Field(term, idx++));
                if (term instanceof UnknownTerm) {
                  unknownCounter++;
                  LOG.info("Unknown Term {} found in file {}", term.qualifiedName(), PathUtils.getFilename(df));
                }
              } else {
                idx++;
                LOG.warn("Illegal term {} found in file {}", col, PathUtils.getFilename(df));
              }
            }
            if (columns.isEmpty()) {
              LOG.warn("No terms found in header");
              return null;
            }
            
            int unknownPerc = unknownCounter * 100 / columns.size();
            if (unknownPerc > 80) {
              LOG.warn("{} percent unknown terms found as header", unknownPerc);
            }
            // ignore header row - needs changed if we parse the settings externally
            set.setNumberOfRowsToSkip(1);
            
            // we create a tmp dummy schema with wrong rowType for convenience to find the real rowType - it will not survive
            final Optional<Term> rowType = detectRowTypeFunc.apply(new Schema(List.of(df), DwcTerm.Taxon, charset, set, columns), termPrefix);
            if (rowType.isPresent()) {
              LOG.info("CSV {} schema with {} columns found for {} encoded file {}: {}",
                rowType.get().prefixedName(), columns.size(), charset, PathUtils.getFilename(df),
                columns.stream()
                       .map(Schema.Field::toString)
                       .collect(Collectors.joining(","))
              );
              return new Schema(List.of(df), rowType.get(), charset, set, columns);
            }
            LOG.warn("Failed to identify row type for {}", PathUtils.getFilename(df));
          }
        }
      }
      
      
    } catch (RuntimeException | IOException e) {
      LOG.error("Failed to read schema for {}", PathUtils.getFilename(df), e);
    }
    return null;
  }

  @VisibleForTesting
  static boolean containsNonTabularData(List<String> lines) {
    // we often see html as bad server responses or xml
    for (String l : lines) {
      l = l.toLowerCase(); // doctype declaration is case insensitive
      if (l.contains("<!doctype ") || l.contains("<html>")) {
        return true;
      }
    }
    return false;
  }

  protected Optional<Term> detectRowType(Schema schema, String termPrefix) {
    String fn = PathUtils.getBasename(schema.getFirstFile());
    // special treatment for archives which are just one CSV file - the filename does not matter in this case!
    String ext = PathUtils.getFileExtension(schema.getFirstFile());
    Optional<Term> rt;
    if (ext.equalsIgnoreCase(ARCHIVE_SUFFIX)) {
      // use dwc core
      rt = Optional.of(DwcTerm.Taxon);
      LOG.info("Use dwc:Taxon rowType for single text file {}", schema.getFirstFile());
      
    } else {
      rt = VocabularyUtils.findTerm(termPrefix, fn, true);
      if (!rt.isPresent() || rt.get() instanceof UnknownTerm) {
        Optional<Term> orig = rt;
        // try without plural s
        if (fn.endsWith("s")) {
          rt = VocabularyUtils.findTerm(termPrefix, fn.substring(0,fn.length() - 1), true);
        }
        // specials for taxon/taxa
        if (!rt.isPresent() || rt.get() instanceof UnknownTerm) {
          if (fn.equalsIgnoreCase("taxa")) {
            rt = VocabularyUtils.findTerm(termPrefix, "Taxon", true);
          }
        }
        // revert to first parsed unknown term
        if (!rt.isPresent() || rt.get() instanceof UnknownTerm) {
          rt = orig;
        }
      }
    }
    
    return rt;
  }
  
  protected static Iterable<Path> listDataFiles(Path folder) throws IOException {
    return PathUtils.listFiles(folder, SUFFICES);
  }
  
  protected static Iterable<Path> listFiles(Path folder) throws IOException {
    return PathUtils.listFiles(folder, null);
  }
  
  protected void detectMappedClassification(Term rowType, Map<? extends Term, Rank> terms) {
    schema(rowType).ifPresent(s -> {
      for (Map.Entry<? extends Term, Rank> ent : terms.entrySet()) {
        if (s.hasTerm(ent.getKey())) {
          mappingFlags.getDenormedRanksMapped().add(ent.getValue());
        }
      }
    });
  }

  public Optional<Path> logo() {
    List<Path> sources = Lists.newArrayList();
    sources.add(folder);
    if (subfolder != null) {
      sources.add(folder.resolve(subfolder));
    }
    for (Path p : sources) {
      Path logo = p.resolve(LOGO_FILENAME);
      if (Files.exists(logo)) {
        return Optional.of(logo);
      }
    }
    return Optional.empty();
  }

  public Set<Term> rowTypes() {
    return schemas.keySet();
  }
  
  public Collection<Schema> schemas() {
    return schemas.values();
  }
  
  public boolean hasData(Term rowType) {
    return schemas.containsKey(rowType);
  }
  
  public boolean hasData(Term rowType, Term term) {
    return schemas.containsKey(rowType) && schemas.get(rowType).hasTerm(term);
  }
  
  /**
   * @return number of available schemas
   */
  public int size() {
    return schemas.size();
  }
  
  /**
   * @return true if no schema is mapped
   */
  public boolean isEmpty() {
    return schemas.isEmpty();
  }
  
  public Optional<Schema> schema(Term rowType) {
    return Optional.ofNullable(schemas.get(rowType));
  }
  
  public boolean hasSchema(Term rowType) {
    return schemas.containsKey(rowType);
  }

  /**
   * Releases all data file streams that are still open because their schema was only read partially.
   * Streams consumed to the end release themselves, so closing is only strictly required
   * for partial reads, but it is always safe to call.
   */
  @Override
  public void close() {
    // iterate over a copy, close() removes from the set
    for (TermRecIterator it : List.copyOf(openIterators)) {
      it.close();
    }
    openIterators.clear();
  }

  public Stream<VerbatimRecord> stream(Term rowType) {
    Preconditions.checkArgument(rowType.isClass(), "RowType " + rowType + " is not a class term");
    if (schemas.containsKey(rowType)) {
      return stream(schemas.get(rowType));
    } else {
      return Stream.empty();
    }
  }
  
  /**
   * Returns the first content row of the given data file, skipping any header if existing.
   */
  public Optional<VerbatimRecord> readFirstRow(Term rowType) {
    if (schemas.containsKey(rowType)) {
      // a partial read never reaches EOF, so close the stream to release the data file
      try (Stream<VerbatimRecord> stream = stream(schemas.get(rowType))) {
        return stream.findFirst();
      }
    }
    return Optional.empty();
  }
  
  private static class TermRecIterator implements Iterator<VerbatimRecord>, AutoCloseable {
    private final Schema s;
    private final CsvReader owner;
    private final int maxIdx;
    private final Iterator<Path> fileIter;
    private ResultIterator<String[], ParsingContext> iter;
    private AbstractParser<?> parser;
    private Reader dataReader;
    private boolean closed;
    private String filename;
    private long records;
    private long skipped;
    private long recordsStartFile;
    private long skippedStartFile;
    private boolean skippedLast;
    private String[] row;
    private String[] queuedRow;
    private long lineNumber;

    TermRecIterator(Schema schema, CsvReader owner) throws IOException {
      s = schema;
      this.owner = owner;
      maxIdx = schema.columns.stream()
                             .filter(f -> f.value == null) // only consider fields that do not have a default value
                             .map(f -> f.index)
                             .filter(Objects::nonNull)
                             .reduce(Integer::max)
                             .orElse(0);
      fileIter = schema.files.iterator();
      owner.openIterators.add(this);
      try {
        if (nextFile()) {
          nextRow();
        } else {
          row = null;
          close();
        }
      } catch (RuntimeException e) {
        close();
        throw e;
      }
    }

    private boolean nextFile() {
      if (fileIter.hasNext()) {
        // the previous file was read to EOF and closed by univocity, but be defensive about any leftover
        closeCurrentFile();
        var p = fileIter.next();
        filename = PathUtils.getFilename(p);

        try {
          parser = newFileParser(s.settings, p);
          dataReader = CharsetDetectingStream.createReader(Files.newInputStream(p), s.encoding);
          IterableResult<String[], ParsingContext> it = parser.iterate(dataReader);
          this.iter = it.iterator();
          recordsStartFile = records;
          skippedStartFile = skipped;
          return true;

        } catch (IOException e) {
          throw new UncheckedIOException("Failed to read " + filename, e);
        }
      }
      return false;
    }

    /**
     * Releases the stream of the file currently being parsed.
     * univocity closes it itself once the parser is driven to EOF, but a partial read leaves it open.
     */
    private void closeCurrentFile() {
      if (parser != null) {
        try {
          parser.stopParsing(); // closes the reader univocity was given
        } catch (RuntimeException e) {
          LOG.debug("Failed to stop parser for {}", filename, e);
        }
        parser = null;
      }
      if (dataReader != null) {
        try {
          dataReader.close(); // idempotent, in case stopParsing did not get that far
        } catch (IOException | RuntimeException e) {
          LOG.debug("Failed to close data file {}", filename, e);
        }
        dataReader = null;
      }
    }

    @Override
    public void close() {
      if (!closed) {
        closed = true;
        closeCurrentFile();
        owner.openIterators.remove(this);
      }
    }

    @Override
    public boolean hasNext() {
      return row != null;
    }

    /**
     * Updates this.row with a new row record which might spawn several lines
     */
    private boolean readCompleteRow() {
      String[] newRow;
      // we might have a leftover from the last multiline join
      if (queuedRow != null){
        lineNumber = iter.getContext().currentLine() - 1;
        newRow = queuedRow;
        queuedRow = null;
      } else {
        lineNumber = iter.getContext().currentLine();
        newRow = iter.next();
      }
      // try to read next line and append it for strayed multiline data if the column numbers match the header
      while (newRow != null && newRow.length > 1 && newRow.length < maxIdx + 1 && iter.hasNext() && queuedRow == null) {
        String[] nextRow = iter.next();
        // merging 2 rows reduces the columns by 1
        if (nextRow != null && nextRow.length > 0) {
          if (newRow.length + nextRow.length - 1 <= maxIdx + 1) {
            // extend the last column with data from the first columns of the new row
            if (nextRow[0] != null) {
              newRow[newRow.length - 1] = newRow[newRow.length - 1] + "\n" + nextRow[0];
            }
            if (nextRow.length > 1) {
              nextRow = Arrays.copyOfRange(nextRow, 1, nextRow.length);
              newRow = ArrayUtils.addAll(newRow, nextRow);
            }
          } else {
            // save newRow for next round...
            queuedRow = nextRow;
            row = newRow;
            return true;
          }
        }
      }
      row = newRow;
      return true;
    }

    private boolean iterHasMore() {
      return (iter != null && iter.hasNext()) || queuedRow != null;
    }

    private void nextRow() {
      skippedLast = false;
      if (iterHasMore()) {
        while (iterHasMore() && readCompleteRow() && rowIsEmpty(true));
        // if the last rows were empty we would getUsage the last non empty row again, clear it in that case!
        if (!iter.hasNext() && rowIsEmpty(false)) {
          row = null;
        } else {
          records++;
        }
      } else if (fileIter.hasNext()) {
        LOG.info("Read {} records from file {}, skipping {} bad lines in total", records-recordsStartFile, filename, skipped-skippedStartFile);
        nextFile();
        nextRow();
      } else {
        row = null;
      }
      // log stats at the end
      if (row == null) {
        LOG.info("Read {} records from all files incl. {}, skipping {} bad lines in total", records, filename, skipped);
        // fully consumed, release right away so long lived readers do not accumulate iterators
        close();
      }
    }
    
    private boolean rowIsEmpty(boolean log) {
      if (row == null) {
        // ignore this row, dont log
      } else if (isAllNull(row)) {
        if (log) {
          skippedLast = true;
          skipped++;
          LOG.debug("{} skip line {} with only empty columns", filename, iter.getContext().currentLine());
        }
      } else {
        // expand row with empty columns if too small
        if (row.length < maxIdx + 1) {
          row = Arrays.copyOf(row, maxIdx + 1);
          if (log) {
            LOG.debug("{} line {} with too few columns (found {}, expected {})", filename, iter.getContext().currentLine() - 1, row.length, maxIdx + 1);
          }
        }
        return false;
      }
      return true;
    }

    @Override
    public VerbatimRecord next() {
      VerbatimRecord tr = new VerbatimRecord(lineNumber, filename, s.rowType);
      for (Schema.Field f : s.columns) {
        if (f != null) {
          String val = null;
          if (f.index != null && row.length > f.index) {
            if (!Strings.isNullOrEmpty(row[f.index])) {
              val = clean(row[f.index]);
            }
          }
          // use default?
          if (val == null && f.value != null) {
            val = f.value;
          }
          if (val != null) {
            tr.put(f.term, val);
            if (ValueLength.isUnusual(f.term, val)) {
              tr.add(Issue.UNUSUAL_VALUE_LENGTH);
            }
          }
        }
      }
      if (skippedLast) {
        tr.add(Issue.PREVIOUS_LINE_SKIPPED);
      }
      // load next non empty row
      nextRow();
      return tr;
    }
  }
  
  private Stream<VerbatimRecord> stream(final Schema s) {
    try {
      TermRecIterator it = new TermRecIterator(s, this);
      return StreamSupport.stream(Spliterators.spliteratorUnknownSize(it, STREAM_CHARACTERISTICS), false)
                          .onClose(it::close);

    } catch (IOException e) {
      // not an empty stream: an import would take it as a file without records and remove those it had before
      throw new UncheckedIOException("Failed to read " + s.getFilesLabel(), e);
    }
  }

  /**
   * Cheap precondition of {@link #NULL_PATTERN} that saves running the regex on almost every value:
   * every alternative of the anchored pattern starts with a backslash, N or n after optional whitespace.
   */
  @VisibleForTesting
  static boolean mayBeNull(String x) {
    for (int i = 0; i < x.length(); i++) {
      char c = x.charAt(i);
      switch (c) {
        case ' ', '\t', '\n', '\u000B', '\f', '\r':
          continue; // the \s of the pattern
        case '\\', 'N', 'n':
          return true;
        default:
          return false;
      }
    }
    return false;
  }

  @VisibleForTesting
  static String clean(String x) {
    if (Strings.isNullOrEmpty(x) || mayBeNull(x) && NULL_PATTERN.matcher(x).find()) {
      return null;
    }
    x = SPACE_MATCHER.trimAndCollapseFrom(x, ' ');
    // normalise unicode into NFC
    x = Normalizer.normalize(x, Normalizer.Form.NFC);
    return Strings.emptyToNull(x.trim());
  }
  
  private static boolean isAllNull(String[] row) {
    for (String x : row) {
      if (x != null) return false;
    }
    return true;
  }
}
