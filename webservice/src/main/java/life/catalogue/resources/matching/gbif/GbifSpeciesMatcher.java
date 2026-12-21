package life.catalogue.resources.matching.gbif;

import life.catalogue.api.exception.NotFoundException;
import life.catalogue.api.model.*;
import life.catalogue.api.vocab.MatchType;
import life.catalogue.api.vocab.MatchingMode;
import life.catalogue.interpreter.NameInterpreter;
import life.catalogue.matching.MatchingJob;
import life.catalogue.matching.MatchingUtils;
import life.catalogue.matching.NameAssembler;
import life.catalogue.matching.UsageMatch;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.parser.RankParser;
import life.catalogue.parser.SafeParser;
import life.catalogue.resources.matching.AbstractNameUsageMatchingResource;

import org.gbif.nameparser.api.Rank;

import java.time.LocalDateTime;
import java.util.Set;
import java.util.UUID;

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
    var gm = matchUsage(matcher, req, classification, start);
    annotate(gm, sources);
    return gm;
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
  }

  private GbifNameUsageMatch matchUsage(UsageMatcher matcher, GbifMatchRequest req, @Nullable Classification classification,
                                        long start) {
    final boolean verbose = req.verbose;
    final boolean strict = req.strict;
    final Set<String> exclude = req.exclude == null ? Set.of() : req.exclude;
    String id = StringUtils.firstNonBlank(req.usageKey, req.taxonID);
    if (id != null) {
      return GbifMatchMapper.map(null, lookup(matcher, id), verbose, System.currentTimeMillis() - start);
    }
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
    var md = new GbifNameUsageMatch.Metadata();
    md.created = created.toString();
    md.mainIndex.clbDatasetKey = String.valueOf(dataset.getKey());
    md.mainIndex.datasetKey = checklistKey == null ? null : checklistKey.toString();
    md.mainIndex.datasetAlias = dataset.getAlias();
    md.mainIndex.datasetTitle = dataset.getTitle();
    md.mainIndex.nameUsageCount = matcher.store().size();
    return md;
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
