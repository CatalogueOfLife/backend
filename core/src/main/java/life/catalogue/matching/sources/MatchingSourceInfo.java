package life.catalogue.matching.sources;

import java.util.UUID;

import javax.annotation.Nullable;

/**
 * A source as the matching server build found it: its configuration with what was read from its dataset and the
 * counts of the join to the main dataset. Written to sources.json and read by the matching server.
 */
public class MatchingSourceInfo {
  public MatchingSource source;
  public Integer clbDatasetKey;
  /**
   * The GBIF dataset key, if the dataset has one.
   */
  @Nullable
  public UUID datasetKey;
  @Nullable
  public String datasetAlias;
  @Nullable
  public String datasetTitle;
  @Nullable
  public Integer attempt;
  /**
   * All usages of the source dataset.
   */
  public long nameUsageCount;
  /**
   * The usages of the source joined to a usage of the main dataset.
   */
  public long matchesToMain;
  /**
   * The taxa of the main dataset with an IUCN category from the source.
   */
  public long iucnCount;

  public MatchingSourceInfo() {
  }

  MatchingSourceInfo(MatchingSource source) {
    this.source = source;
    this.datasetAlias = source.alias;
  }

  @Override
  public String toString() {
    return clbDatasetKey + " " + (datasetAlias == null ? datasetTitle : datasetAlias);
  }
}
