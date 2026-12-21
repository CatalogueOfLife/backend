package life.catalogue.resources.matching.gbif;

import life.catalogue.api.exception.NotFoundException;
import life.catalogue.api.model.*;
import life.catalogue.api.vocab.MatchType;
import life.catalogue.api.vocab.MatchingMode;
import life.catalogue.api.vocab.ThreatStatus;
import life.catalogue.interpreter.NameInterpreter;
import life.catalogue.matching.MatchingJob;
import life.catalogue.matching.MatchingUtils;
import life.catalogue.matching.NameAssembler;
import life.catalogue.matching.UsageMatch;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.matching.UsageMatcherFileStore;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.matching.sources.MatchingSourceInfo;
import life.catalogue.matching.sources.MatchingSources;
import life.catalogue.parser.NameParser;
import life.catalogue.parser.RankParser;
import life.catalogue.parser.SafeParser;
import life.catalogue.resources.matching.AbstractNameUsageMatchingResource;

import org.gbif.nameparser.api.Rank;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.Function;

import javax.annotation.Nullable;

import org.apache.commons.lang3.StringUtils;

/**
 * The GBIF v2 species match of https://github.com/gbif/matching-ws on top of a CLB usage matcher.
 * Shared by the resources serving it: the GBIF path of the matching server and the dataset scoped one of the
 * main and the bundle server. It only translates request and response, the matching is the usage matcher's.
 */
public class GbifSpeciesMatcher {
  private final NameInterpreter interpreter = new NameInterpreter(new DatasetSettings(), true);
  private final MatchingUtils utils;
  private final MatchingMode relaxed;

  /**
   * @param nameIndex the names index all matchers of the server use
   * @param fuzzy if true a request that is not strict is matched in FUZZY mode, as matching-ws does, otherwise RELAXED
   */
  public GbifSpeciesMatcher(NameIndex nameIndex, boolean fuzzy) {
    this.utils = new MatchingUtils(nameIndex);
    this.relaxed = fuzzy ? MatchingMode.FUZZY : MatchingMode.RELAXED;
  }

  /**
   * @param sources what the matcher store does not hold about the usages of the matched dataset
   */
  public GbifNameUsageMatch match(UsageMatcher matcher, GbifSources sources, GbifMatchRequest req,
                                  @Nullable Classification classification) {
    final long start = System.currentTimeMillis();
    GbifNameUsageMatch gm;
    if (StringUtils.isNotBlank(req.usageKey)) {
      // a usageKey is used exclusively, as matching-ws does
      gm = GbifMatchMapper.map(null, lookup(matcher, req.usageKey), req.verbose, 0);
    } else {
      gm = matchName(matcher, req, classification, start);
      gm = matchIds(matcher, sources, req, gm);
    }
    annotate(gm, sources);
    gm.diagnostics.timeTaken = System.currentTimeMillis() - start;
    return gm;
  }

  /**
   * The ids of a request in the order they are tried, with the issues they raise.
   */
  private enum IdParam {
    TAXON_ID(r -> r.taxonID, MatchingIssue.TAXON_ID_NOT_FOUND, MatchingIssue.TAXON_MATCH_TAXON_ID_IGNORED),
    TAXON_CONCEPT_ID(r -> r.taxonConceptID, MatchingIssue.TAXON_CONCEPT_ID_NOT_FOUND, MatchingIssue.TAXON_MATCH_TAXON_CONCEPT_ID_IGNORED),
    SCIENTIFIC_NAME_ID(r -> r.scientificNameID, MatchingIssue.SCIENTIFIC_NAME_ID_NOT_FOUND, MatchingIssue.TAXON_MATCH_SCIENTIFIC_NAME_ID_IGNORED);

    final Function<GbifMatchRequest, String> value;
    final MatchingIssue notFound;
    final MatchingIssue ignored;

    IdParam(Function<GbifMatchRequest, String> value, MatchingIssue notFound, MatchingIssue ignored) {
      this.value = value;
      this.notFound = notFound;
      this.ignored = ignored;
    }
  }

  /**
   * Resolves the ids of the request through the sources, as matching-ws does after the name match. The first id
   * leading to a usage of the dataset replaces the name match. An id no source recognises, one not unique in its source
   * or joined to no usage is IGNORED, as GBIF's occurrence issues define it, while matching-ws reports all of them as
   * NOT_FOUND. The issues of ids tried before stay with the match.
   */
  private static GbifNameUsageMatch matchIds(UsageMatcher matcher, GbifSources sources, GbifMatchRequest req,
                                             GbifNameUsageMatch nameMatch) {
    final Set<String> exclude = req.exclude == null ? Set.of() : req.exclude;
    List<MatchingIssue> issues = new ArrayList<>();
    for (IdParam p : IdParam.values()) {
      String id = p.value.apply(req);
      if (StringUtils.isBlank(id)) {
        continue;
      }
      var l = sources.lookup(id.trim());
      UsageMatch um = null;
      switch (l.outcome()) {
        case UNRECOGNISED, NOT_UNIQUE, NOT_JOINED -> issues.add(p.ignored);
        case NOT_FOUND -> issues.add(p.notFound);
        case MAIN -> {
          um = lookup(matcher, l.searchId());
          if (!um.isMatch()) {
            issues.add(p.notFound);
          }
        }
        case FOUND -> {
          um = lookup(matcher, l.usage().mainId());
          if (!um.isMatch()) {
            // the build joined it, so the store is not the one it was built for
            issues.add(p.ignored);
          }
        }
      }
      if (um != null && um.isMatch() && excluded(um, exclude)) {
        issues.add(p.ignored);
        um = null;
      }
      if (um != null && um.isMatch()) {
        var gm = GbifMatchMapper.map(null, um, req.verbose, 0);
        gm.diagnostics.confidence = 100;
        gm.diagnostics.matchedID = externalID(l, um);
        issues.forEach(gm.diagnostics::addIssue);
        checkName(gm, req);
        checkNameMatch(gm, nameMatch);
        return gm;
      }
    }
    issues.forEach(nameMatch.diagnostics::addIssue);
    return nameMatch;
  }

  private static boolean excluded(UsageMatch um, Set<String> exclude) {
    if (exclude.isEmpty()) {
      return false;
    }
    if (exclude.contains(um.usage.getId())) {
      return true;
    }
    var cl = um.usage.getClassification();
    return cl != null && cl.stream().anyMatch(p -> exclude.contains(p.getId()));
  }

  /**
   * Flags an id match whose name is neither the given scientific name, nor the name the id has in its source, nor the
   * accepted name of a synonym found.
   */
  private static void checkName(GbifNameUsageMatch gm, GbifMatchRequest req) {
    if (StringUtils.isBlank(req.scientificName)) {
      return;
    }
    Rank rank = SafeParser.parse(RankParser.PARSER, StringUtils.firstNonBlank(req.taxonRank, req.verbatimTaxonRank, req.rank)).orNull();
    var pn = NameParser.PARSER.parse(req.scientificName, rank, null, IssueContainer.VOID);
    if (pn.isEmpty() || !pn.get().getName().isParsed()) {
      // nothing to compare for a formula, an OTU, a placeholder or other non names
      return;
    }
    String name = pn.get().getName().getScientificName();
    var id = gm.diagnostics.matchedID;
    if (!name.equalsIgnoreCase(gm.usage.canonicalName)
      && (id == null || !name.equalsIgnoreCase(id.canonicalName))
      && (gm.acceptedUsage == null || !name.equalsIgnoreCase(gm.acceptedUsage.canonicalName))
    ) {
      gm.diagnostics.addIssue(MatchingIssue.SCIENTIFIC_NAME_AND_ID_INCONSISTENT);
    }
  }

  /**
   * Flags an id match that leads to another taxon than the name match. Two synonyms of one taxon are the same.
   */
  private static void checkNameMatch(GbifNameUsageMatch gm, GbifNameUsageMatch nameMatch) {
    if (nameMatch.usage == null || gm.usage == null || Objects.equals(gm.usage.key, nameMatch.usage.key)) {
      return;
    }
    if (!Objects.equals(acceptedKey(gm), acceptedKey(nameMatch))) {
      gm.diagnostics.addIssue(MatchingIssue.TAXON_MATCH_NAME_AND_ID_AMBIGUOUS);
    }
  }

  private static String acceptedKey(GbifNameUsageMatch m) {
    return m.acceptedUsage != null ? m.acceptedUsage.key : m.usage.key;
  }

  private static GbifNameUsageMatch.ExternalID externalID(MatchingSources.IdLookup l, UsageMatch um) {
    var x = new GbifNameUsageMatch.ExternalID();
    var info = l.source();
    if (info != null) {
      x.clbDatasetKey = info.clbDatasetKey == null ? null : info.clbDatasetKey.toString();
      x.datasetKey = info.datasetKey == null ? null : info.datasetKey.toString();
      x.datasetTitle = info.datasetTitle;
    }
    var u = l.usage();
    if (u == null) {
      // an id of the main dataset
      x.id = um.usage.getId();
      x.mainIndexID = um.usage.getId();
      x.scientificName = um.usage.getLabel();
      x.canonicalName = um.usage.getName();
      x.rank = um.usage.getRank() == null ? null : um.usage.getRank().name();
      x.status = um.usage.getStatus() == null ? null : um.usage.getStatus().name();
      x.parentID = um.usage.getParent();
      if (info != null) {
        x.recognizedVariants = info.source.variants(um.usage.getId());
      }
    } else {
      fill(x, info, u);
    }
    return x;
  }

  private static void fill(GbifNameUsageMatch.ExternalID x, @Nullable MatchingSourceInfo info, life.catalogue.matching.sources.SourceUsage u) {
    x.id = info == null ? u.id() : info.source.output(u.id());
    x.mainIndexID = u.mainId();
    x.canonicalName = u.name();
    x.scientificName = u.authorship() == null ? u.name() : u.name() + " " + u.authorship();
    x.rank = u.rank();
    x.status = u.status();
    x.parentID = u.parentId();
    if (info != null) {
      x.recognizedVariants = info.source.variants(u.id());
    }
  }

  /**
   * @return the usages of each source that has the id, joined to the dataset or not, as matching-ws' id lookup does
   */
  public static List<GbifNameUsageMatch.ExternalID> ids(GbifSources sources, String id) {
    List<GbifNameUsageMatch.ExternalID> ids = new ArrayList<>();
    for (var l : sources.lookupAll(id)) {
      var x = new GbifNameUsageMatch.ExternalID();
      var info = l.source();
      if (info != null) {
        x.clbDatasetKey = info.clbDatasetKey == null ? null : info.clbDatasetKey.toString();
        x.datasetKey = info.datasetKey == null ? null : info.datasetKey.toString();
        x.datasetTitle = info.datasetTitle;
      }
      fill(x, info, l.usage());
      ids.add(x);
    }
    return ids;
  }

  /**
   * Adds what the sources know about the accepted usage of a match.
   */
  private static void annotate(GbifNameUsageMatch gm, GbifSources sources) {
    var accepted = gm.synonym ? gm.acceptedUsage : gm.usage;
    if (accepted == null || accepted.key == null) {
      return;
    }
    var envs = sources.environments(accepted.key);
    if (envs != null && !envs.isEmpty()) {
      gm.environments = envs.stream().map(Enum::name).sorted().toList();
    }
    var iucn = sources.iucn(accepted.key);
    if (iucn != null && !iucn.isEmpty()) {
      gm.additionalStatus = new ArrayList<>();
      for (var st : iucn) {
        var s = new GbifNameUsageMatch.Status();
        var info = st.source();
        s.clbDatasetKey = info.clbDatasetKey == null ? null : info.clbDatasetKey.toString();
        s.datasetKey = info.datasetKey == null ? null : info.datasetKey.toString();
        s.datasetAlias = info.datasetAlias;
        ThreatStatus status = st.status();
        s.status = status.name();
        s.statusCode = status.code();
        s.sourceId = st.sourceId();
        gm.additionalStatus.add(s);
      }
    }
  }

  private GbifNameUsageMatch matchName(UsageMatcher matcher, GbifMatchRequest req, @Nullable Classification classification,
                                       long start) {
    final boolean verbose = req.verbose;
    final boolean strict = req.strict;
    final Set<String> exclude = req.exclude == null ? Set.of() : req.exclude;
    // GBIF's parameter names first, the CLB ones of /match/nameusage are accepted as aliases
    String author = StringUtils.firstNonBlank(req.scientificNameAuthorship, req.authorship);
    String rnk = StringUtils.firstNonBlank(req.taxonRank, req.verbatimTaxonRank, req.rank);
    Classification cl = classification == null ? new Classification() : new Classification(classification);
    // like GBIF build the name from all its pieces: an abbreviated genus, epithets only, or else the classification
    Rank parsedRank = SafeParser.parse(RankParser.PARSER, rnk).orNull();
    var assembled = NameAssembler.build(req.scientificName, author, req.genericName, req.specificEpithet, req.infraspecificEpithet,
      parsedRank, cl);
    String name = assembled.name();
    if (assembled.fromClassification()) {
      // no name at all: match the lowest taxon of the classification, as GBIF does
      rnk = assembled.rank().name();
      cl.clearRankAndBelow(assembled.rank());
    }
    if (StringUtils.isBlank(name)) {
      // no usable name, e.g. epithets without any genus: like GBIF match the classification as a higher rank
      UsageMatch m = matcher.matchClassification(cl.asSimpleNameCached(), strict ? MatchingMode.STRICT : MatchingMode.RELAXED,
        exclude, verbose);
      return GbifMatchMapper.map(null, m, verbose, System.currentTimeMillis() - start);
    }

    // GBIF's strict parameter is the STRICT matching mode
    final MatchingMode mode = strict ? MatchingMode.STRICT : relaxed;
    IssueContainer issues = new IssueContainer.Simple();
    // the assembled name carries the authorship
    var sn = AbstractNameUsageMatchingResource.interpret(null, null, null, name, null, req.code, rnk, null, cl, issues);
    var qm = MatchingJob.matchQuery(sn, sn.getClassification(), issues, verbose, mode, exclude, interpreter, utils, matcher);
    var gm = GbifMatchMapper.map(qm.query(), qm.match(), verbose, System.currentTimeMillis() - start);
    if (qm.rankIgnored()) {
      String note = "taxonRank " + rnk + " ignored as it contradicts the name";
      gm.diagnostics.note = gm.diagnostics.note == null ? note : gm.diagnostics.note + "; " + note;
    }
    return gm;
  }

  /**
   * @param checklistKey the GBIF dataset key of the matched checklist, if known
   * @param created when the service started
   */
  public static GbifNameUsageMatch.Metadata metadata(Dataset dataset, UsageMatcher matcher, @Nullable UUID checklistKey,
                                                     LocalDateTime created) {
    return metadata(dataset, matcher, checklistKey, created, GbifSources.NONE);
  }

  /**
   * @param sources the identifier and IUCN sources listed as indexes
   */
  public static GbifNameUsageMatch.Metadata metadata(Dataset dataset, UsageMatcher matcher, @Nullable UUID checklistKey,
                                                     LocalDateTime created, GbifSources sources) {
    var md = new GbifNameUsageMatch.Metadata();
    md.created = created.toString();
    md.mainIndex.clbDatasetKey = String.valueOf(dataset.getKey());
    md.mainIndex.datasetKey = checklistKey == null ? null : checklistKey.toString();
    md.mainIndex.datasetAlias = dataset.getAlias();
    md.mainIndex.datasetTitle = dataset.getTitle();
    md.mainIndex.nameUsageCount = matcher.store().size();
    if (matcher.store() instanceof UsageMatcherFileStore fs) {
      md.mainIndex.sizeInMB = megaBytes(fs.sizeInBytes());
    }
    sources.identifierSources().forEach(i -> md.identifierIndexes.add(index(i, sources, i.matchesToMain)));
    // as an ancillary index a source joins the taxa it gives a category
    sources.iucnSources().forEach(i -> md.ancillaryIndexes.add(index(i, sources, i.iucnCount)));
    return md;
  }

  private static GbifNameUsageMatch.MainIndex index(MatchingSourceInfo i, GbifSources sources, long matchesToMain) {
    var idx = new GbifNameUsageMatch.MainIndex();
    idx.clbDatasetKey = i.clbDatasetKey == null ? null : i.clbDatasetKey.toString();
    idx.datasetKey = i.datasetKey == null ? null : i.datasetKey.toString();
    idx.datasetAlias = i.datasetAlias;
    idx.datasetTitle = i.datasetTitle;
    idx.nameUsageCount = (int) i.nameUsageCount;
    idx.matchesToMain = matchesToMain;
    idx.sizeInMB = megaBytes(sources.sizeInBytes(i));
    return idx;
  }

  private static long megaBytes(long bytes) {
    return Math.round(bytes / (1024.0 * 1024.0));
  }

  private static UsageMatch lookup(UsageMatcher matcher, String id) {
    try {
      var u = matcher.store().getSNClassified(id);
      if (u != null) {
        return UsageMatch.match(MatchType.EXACT, u, matcher.getDatasetKey(), null);
      }
    } catch (NotFoundException e) {
      // no such usage
    }
    return UsageMatch.empty(matcher.getDatasetKey());
  }
}
