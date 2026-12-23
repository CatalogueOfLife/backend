package life.catalogue.matching;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.MatchType;

import java.util.List;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import com.fasterxml.jackson.annotation.JsonIgnore;

public class UsageMatch implements DSID<String> {
  @JsonIgnore
  public int datasetKey; // dataset key the usage and classification belongs to
  public final SimpleNameClassified<SimpleNameCached> usage;
  public final Integer sectorKey; // optional sector key to identify the source of the usage in a project
  @JsonIgnore
  public final boolean ignore;
  public final SimpleNameClassified<SimpleNameCached> doubtfulUsage;
  public final MatchType type;
  public final List<SimpleNameClassified<SimpleNameCached>> alternatives;
  /**
   * True when there was no match because same-canonical candidates existed but could not be told apart
   * from this name - see {@link #unresolvedHomonym(MatchType, List, int)}.
   */
  @JsonIgnore
  public final boolean unresolvedHomonym;
  /**
   * For a match without a usage: the deepest usage all candidates of the name are placed in, null if there is none.
   * External queries use it as a higher rank match, see UsageMatcher.
   */
  @JsonIgnore
  @Nullable
  public final SimpleNameClassified<SimpleNameCached> ancestor;
  /**
   * For a fuzzy match of a name the dataset does not hold: the edits between the names index keys of the query and the
   * matched name, null for any other match. The match is a {@link MatchType#VARIANT}, see MatchingMode.FUZZY.
   */
  @JsonIgnore
  @Nullable
  public final Integer fuzzyEdits;

  protected UsageMatch(UsageMatch src) {
    this(src.datasetKey, src.usage, src.sectorKey, src.type, src.ignore, src.doubtfulUsage, src.alternatives, src.unresolvedHomonym,
      src.ancestor, src.fuzzyEdits);
  }

  protected UsageMatch(UsageMatch src, MatchType type) {
    this(src.datasetKey, src.usage, src.sectorKey, type, src.ignore, src.doubtfulUsage, src.alternatives, src.unresolvedHomonym,
      src.ancestor, src.fuzzyEdits);
  }

  protected UsageMatch(int datasetKey, SimpleNameClassified<SimpleNameCached> usage, Integer sectorKey, MatchType type, boolean ignore, SimpleNameClassified<SimpleNameCached> doubtfulUsage, List<SimpleNameClassified<SimpleNameCached>> alternatives) {
    this(datasetKey, usage, sectorKey, type, ignore, doubtfulUsage, alternatives, false, null);
  }

  protected UsageMatch(int datasetKey, SimpleNameClassified<SimpleNameCached> usage, Integer sectorKey, MatchType type, boolean ignore,
                       SimpleNameClassified<SimpleNameCached> doubtfulUsage, List<SimpleNameClassified<SimpleNameCached>> alternatives,
                       boolean unresolvedHomonym, @Nullable SimpleNameClassified<SimpleNameCached> ancestor) {
    this(datasetKey, usage, sectorKey, type, ignore, doubtfulUsage, alternatives, unresolvedHomonym, ancestor, null);
  }

  private UsageMatch(int datasetKey, SimpleNameClassified<SimpleNameCached> usage, Integer sectorKey, MatchType type, boolean ignore,
                     SimpleNameClassified<SimpleNameCached> doubtfulUsage, List<SimpleNameClassified<SimpleNameCached>> alternatives,
                     boolean unresolvedHomonym, @Nullable SimpleNameClassified<SimpleNameCached> ancestor, @Nullable Integer fuzzyEdits) {
    this.datasetKey = datasetKey;
    this.usage = usage;
    this.sectorKey = sectorKey;
    this.type = type;
    this.ignore = ignore;
    this.doubtfulUsage = doubtfulUsage;
    this.alternatives = alternatives;
    this.unresolvedHomonym = unresolvedHomonym;
    this.ancestor = ancestor;
    this.fuzzyEdits = fuzzyEdits;
  }

  /**
   * @return a copy of this match carrying the given ancestor
   */
  public UsageMatch withAncestor(@Nullable SimpleNameClassified<SimpleNameCached> ancestor) {
    return new UsageMatch(datasetKey, usage, sectorKey, type, ignore, doubtfulUsage, alternatives, unresolvedHomonym, ancestor, fuzzyEdits);
  }

  /**
   * @return a fuzzy VARIANT match of the usage of this match
   */
  public UsageMatch fuzzy(int edits) {
    return new UsageMatch(datasetKey, usage, sectorKey, MatchType.VARIANT, ignore, doubtfulUsage, alternatives, unresolvedHomonym,
      ancestor, edits);
  }

  public static UsageMatch ignore(UsageMatch original) {
    return new UsageMatch(original.datasetKey, original.usage, original.sectorKey, original.type, true, original.doubtfulUsage, original.alternatives);
  }

  /**
   * A match with no type yet. UsageMatcher.match classifies it from the labels, see UsageMatcher#labelType.
   */
  public static UsageMatch match(SimpleNameClassified<SimpleNameCached> usage, int datasetKey, List<SimpleNameClassified<SimpleNameCached>> alternatives) {
    return UsageMatch.match(MatchType.NONE, usage, datasetKey, rmFromAlt(usage, alternatives));
  }

  public static UsageMatch match(MatchType type, SimpleNameClassified<SimpleNameCached> usage, int datasetKey, List<SimpleNameClassified<SimpleNameCached>> alternatives) {
    return new UsageMatch(datasetKey, usage, usage.getSectorKey(), type, false, null, rmFromAlt(usage, alternatives));
  }

  /**
   * Snaps to a usage but flag it to be ignored in immediate processing.
   */
  public static UsageMatch snap(SimpleNameClassified<SimpleNameCached> usage, int datasetKey, List<SimpleNameClassified<SimpleNameCached>> alternatives) {
    return new UsageMatch(datasetKey, usage, null, MatchType.NONE, true, null, rmFromAlt(usage, alternatives));
  }

  /**
   * No match
   */
  public static UsageMatch empty(MatchType type, List<SimpleNameClassified<SimpleNameCached>> alternatives, int datasetKey) {
    return new UsageMatch(datasetKey, null, null, type, false, null, alternatives);
  }

  /**
   * No match, and deliberately not one that should be created either: candidates sharing the canonical
   * name did exist, but carried different authorship over a classification too shallow to tell a real
   * homonym from the very same taxon. Creating a new usage would fabricate a duplicate, so callers are
   * expected to skip the name instead of inserting it.
   */
  public static UsageMatch unresolvedHomonym(MatchType type, List<SimpleNameClassified<SimpleNameCached>> alternatives, int datasetKey) {
    return new UsageMatch(datasetKey, null, null, type, false, null, alternatives, true, null);
  }

  public static UsageMatch empty(int datasetKey, MatchType type) {
    return new UsageMatch(datasetKey, null, null, type, false, null, null);
  }

  public static UsageMatch empty(int datasetKey) {
    return new UsageMatch(datasetKey, null, null, MatchType.NONE, false, null, null);
  }

  public static UsageMatch unsupported(int datasetKey) {
    return new UsageMatch(datasetKey, null, null, MatchType.UNSUPPORTED, true, null, null);
  }

  public boolean isMatch() {
    return usage != null;
  }

  private static List<SimpleNameClassified<SimpleNameCached>> rmFromAlt(SimpleName usage, List<SimpleNameClassified<SimpleNameCached>> alternatives) {
    if (usage != null && alternatives != null) {
      return alternatives.stream()
                         .filter(u -> !u.getId().equals(usage.getId()))
                         .collect(Collectors.toList());
    }
    return alternatives;
  }

  @Override
  public String toString() {
    if (usage == null) {
      return String.format("[%s] %s", type, datasetKey);
    } else {
      return String.format("%s [%s] %s", usage, type, datasetKey);
    }
  }

  @Override
  public String getId() {
    return usage == null ? null : usage.getId();
  }

  @Override
  public void setId(String id) {
    throw new UnsupportedOperationException();
  }

  @Override
  public Integer getDatasetKey() {
    return datasetKey;
  }

  @Override
  public void setDatasetKey(Integer key) {
    throw new UnsupportedOperationException();
  }
}
