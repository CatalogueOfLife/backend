package life.catalogue.resources.matching.gbif;

import life.catalogue.api.model.Name;
import life.catalogue.api.model.SimpleName;
import life.catalogue.api.model.SimpleNameCached;
import life.catalogue.api.model.SimpleNameClassified;
import life.catalogue.api.vocab.MatchType;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.parser.NameParser;
import life.catalogue.matching.UsageMatch;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.matching.similarity.ScientificNameSimilarity;
import life.catalogue.matching.RankComparator;
import life.catalogue.resources.matching.openrefine.OpenRefineMapper;

import org.gbif.nameparser.api.Rank;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

import org.apache.commons.lang3.StringUtils;

/**
 * Pure mapping from a CLB usage match to the response of the GBIF v2 species match service.
 * Kept free of HTTP concerns so it can be unit tested in isolation.
 */
public class GbifMatchMapper {

  private static final double FUZZY_MAX = 95;
  private static final ScientificNameSimilarity SIMILARITY = new ScientificNameSimilarity();

  private GbifMatchMapper() {}

  /**
   * @param query the interpreted name the match was made for, used to classify picked ambiguous matches and alternatives
   * @param verbose if true alternatives are included
   * @param millis time the match took
   */
  public static GbifNameUsageMatch map(@Nullable SimpleName query, UsageMatch m, boolean verbose, long millis) {
    var gm = new GbifNameUsageMatch();
    gm.diagnostics.timeTaken = millis;
    MatchType type = m == null || m.type == null ? MatchType.NONE : m.type;
    if (type == MatchType.VARIANT && m.isMatch() && sameName(query, m.usage)) {
      type = MatchType.EXACT;
    }
    if (m != null && m.isMatch()) {
      setUsage(gm, m.usage);
      gm.diagnostics.matchType = gbifType(type == MatchType.AMBIGUOUS ? labelType(query, m.usage) : type);
    } else {
      gm.diagnostics.matchType = gbifType(MatchType.NONE);
    }
    // there is no match to be confident about, see https://github.com/gbif/matching-ws/issues/13
    if (m != null && m.isMatch()) {
      Rank queryRank = query == null ? null : query.getRank();
      gm.diagnostics.confidence = m.fuzzyEdits != null
        ? fuzzyConfidence(query, m.usage, queryRank)
        : confidence(type, queryRank, m.usage.getRank());
    }
    if (m != null && m.fuzzyEdits != null) {
      gm.diagnostics.note = "fuzzy match of " + m.fuzzyEdits + (m.fuzzyEdits == 1 ? " edit" : " edits");
    } else if (gm.diagnostics.matchType == null || !gm.diagnostics.matchType.equals(type.name())) {
      gm.diagnostics.note = "clb matchType=" + type;
    }
    if (verbose && m != null && m.alternatives != null && !m.alternatives.isEmpty()) {
      gm.diagnostics.alternatives = new ArrayList<>();
      for (var alt : m.alternatives) {
        var ga = new GbifNameUsageMatch();
        setUsage(ga, alt);
        ga.diagnostics.matchType = gbifType(labelType(query, alt));
        gm.diagnostics.alternatives.add(ga);
      }
    }
    return gm;
  }

  /**
   * A confidence of 0-100 for a match, derived from the CLB match type using the OpenRefine scores,
   * lowered slightly when the usage has another rank than the query asked for.
   */
  static int confidence(MatchType type, @Nullable Rank queryRank, @Nullable Rank usageRank) {
    return (int) OpenRefineMapper.score(type, queryRank, usageRank);
  }

  /**
   * The similarity of the names, at most 95 so a typo stays below a stemmed spelling variant of 98,
   * lowered like any other match when the usage has another rank than the query asked for.
   */
  static int fuzzyConfidence(@Nullable SimpleName query, SimpleName usage, @Nullable Rank queryRank) {
    double sim = query == null || query.getName() == null || usage.getName() == null
      ? FUZZY_MAX
      : Math.min(FUZZY_MAX, SIMILARITY.getSimilarity(query.getName(), usage.getName()));
    return (int) Math.max(0, sim - RankComparator.scorePenalty(queryRank, usage.getRank()));
  }

  /**
   * GBIF has no CANONICAL, AMBIGUOUS or UNSUPPORTED match type.
   * A canonical match ignores a missing authorship, which GBIF considers EXACT.
   */
  static String gbifType(MatchType type) {
    return switch (type) {
      case EXACT, CANONICAL -> "EXACT";
      case VARIANT -> "VARIANT";
      case HIGHERRANK -> "HIGHERRANK";
      case AMBIGUOUS, NONE, UNSUPPORTED -> "NONE";
    };
  }

  private static MatchType labelType(@Nullable SimpleName query, SimpleName usage) {
    if (query == null || sameName(query, usage)) {
      return MatchType.EXACT;
    }
    return UsageMatcher.labelType(query, usage);
  }

  /**
   * For GBIF a match of exactly the same name is EXACT, whatever the authorship says, and a VARIANT means a fuzzy
   * match of a differently spelled name, which GBIF flags on its occurrences. The CLB matcher compares full labels
   * and calls a different authorship or subgenus a VARIANT, so the names are compared without both here.
   * A spelling variant sharing the stemmed names index entry, like peplis and peplus, stays a VARIANT.
   */
  static boolean sameName(@Nullable SimpleName query, SimpleName usage) {
    return query != null && query.getName() != null && usage.getName() != null
      && withoutSubgenus(query.getName()).equalsIgnoreCase(withoutSubgenus(usage.getName()));
  }

  // a subgenus in round brackets after the genus of a bi- or trinomial
  private static final Pattern SUBGENUS = Pattern.compile("^(\\S+) \\([^)]+\\)(?= )");

  private static String withoutSubgenus(String name) {
    return SUBGENUS.matcher(StringUtils.normalizeSpace(name)).replaceFirst("$1");
  }

  static String gbifStatus(@Nullable TaxonomicStatus status) {
    if (status == null) return null;
    return switch (status) {
      case ACCEPTED -> "ACCEPTED";
      case PROVISIONALLY_ACCEPTED, BARE_NAME -> "DOUBTFUL";
      case SYNONYM -> "SYNONYM";
      case AMBIGUOUS_SYNONYM -> "PROPARTE_SYNONYM";
      case MISAPPLIED -> "MISAPPLIED";
    };
  }

  /**
   * Sets usage, acceptedUsage, synonym and the root first classification.
   * A CLB classification starts with the direct parent, which for a synonym is its accepted name.
   * GBIF lists the classification root first and ends it with the accepted usage itself.
   */
  private static void setUsage(GbifNameUsageMatch gm, SimpleNameClassified<SimpleNameCached> u) {
    gm.usage = usage(u);
    List<SimpleNameCached> cl = u.getClassification() == null ? List.of() : u.getClassification();
    gm.synonym = u.getStatus() != null && u.getStatus().isSynonym();
    gm.classification = new ArrayList<>();
    for (var p : cl.reversed()) {
      gm.classification.add(rankedName(p));
    }
    if (gm.synonym) {
      if (!cl.isEmpty()) {
        gm.acceptedUsage = usage(cl.getFirst());
      }
    } else {
      gm.classification.add(rankedName(u));
    }
  }

  private static GbifNameUsageMatch.RankedName rankedName(SimpleName sn) {
    return new GbifNameUsageMatch.RankedName(sn.getId(), sn.getName(), sn.getRank() == null ? null : sn.getRank().name());
  }

  private static GbifNameUsageMatch.Usage usage(SimpleName sn) {
    var u = new GbifNameUsageMatch.Usage();
    u.key = sn.getId();
    u.name = sn.getLabel();
    u.canonicalName = sn.getName();
    u.authorship = sn.getAuthorship();
    u.rank = sn.getRank() == null ? null : sn.getRank().name();
    u.code = sn.getCode() == null ? null : sn.getCode().name();
    u.status = gbifStatus(sn.getStatus());
    u.formattedName = sn.getLabelHtml();
    setNameParts(u, sn);
    return u;
  }

  /**
   * The store keeps no parsed names, so the parts and the name type are parsed again, as GBIF's pipelines read them.
   */
  private static void setNameParts(GbifNameUsageMatch.Usage u, SimpleName sn) {
    if (sn.getName() == null) {
      return;
    }
    var opt = NameParser.PARSER.parse(sn);
    if (opt.isPresent()) {
      Name n = opt.get().getName();
      u.type = n.getType() == null ? null : n.getType().name();
      if (n.getType() != null && n.getType().isParsable()) {
        u.uninomial = n.getUninomial();
        u.genericName = n.getGenus();
        u.infragenericEpithet = n.getInfragenericEpithet();
        u.specificEpithet = n.getSpecificEpithet();
        u.infraspecificEpithet = n.getInfraspecificEpithet();
      }
    }
  }
}
