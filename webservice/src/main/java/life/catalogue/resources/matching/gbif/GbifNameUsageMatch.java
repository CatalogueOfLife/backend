package life.catalogue.resources.matching.gbif;

import java.util.ArrayList;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The response of the GBIF v2 species match service (https://github.com/gbif/matching-ws),
 * kept as a plain DTO so the CLB API takes no dependency on GBIF's models.
 * Enums are plain upper case strings, as GBIF renders them, not the lower case CLB enums.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class GbifNameUsageMatch {
  public Usage usage;
  public Usage acceptedUsage;
  public List<RankedName> classification;
  public Diagnostics diagnostics = new Diagnostics();
  public boolean synonym;
  /**
   * The environments of the accepted usage, upper case.
   */
  public List<String> environments;
  /**
   * The IUCN Red List category of the accepted usage, one per IUCN source of the server.
   */
  public List<Status> additionalStatus;

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static class Usage {
    public String key;
    public String name;
    public String canonicalName;
    public String authorship;
    public String rank;
    public String code;
    public String status;
    public String uninomial;
    public String genericName;
    public String infragenericEpithet;
    public String specificEpithet;
    public String infraspecificEpithet;
    public String type = "SCIENTIFIC";
    public String formattedName;
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static class RankedName {
    public String key;
    public String name;
    public String rank;

    public RankedName() {
    }

    public RankedName(String key, String name, String rank) {
      this.key = key;
      this.name = name;
      this.rank = rank;
    }
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static class Diagnostics {
    public String matchType;
    public Integer confidence;
    public String note;
    public Long timeTaken;
    public List<GbifNameUsageMatch> alternatives;
    /**
     * GBIF's MatchingIssue names.
     */
    public List<String> issues;
    /**
     * The id the match was found by.
     */
    public ExternalID matchedID;

    public void addIssue(MatchingIssue issue) {
      if (issues == null) {
        issues = new ArrayList<>();
      }
      if (!issues.contains(issue.name())) {
        issues.add(issue.name());
      }
    }
  }

  /**
   * An id of a source dataset of the matching server and the usage of the main dataset it is joined to.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static class ExternalID {
    public String id;
    public String mainIndexID;
    public String datasetKey;
    public String clbDatasetKey;
    public String datasetTitle;
    public String parentID;
    public String scientificName;
    /**
     * The name without authorship, to compare a given name with.
     */
    @JsonIgnore
    public String canonicalName;
    public String rank;
    public String status;
    public List<String> recognizedVariants;
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static class Status {
    public String clbDatasetKey;
    public String datasetAlias;
    public String datasetKey;
    public String status;
    public String statusCode;
    public String sourceId;
  }

  /**
   * GBIF's metadata about the checklist a match service instance serves, see /match/gbif/metadata.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static class Metadata {
    public String created;
    public MainIndex mainIndex = new MainIndex();
    public List<MainIndex> identifierIndexes = new ArrayList<>();
    public List<MainIndex> ancillaryIndexes = new ArrayList<>();
  }

  /**
   * The metadata of an index, named after the main one as its fields are those of all of them.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public static class MainIndex {
    public String clbDatasetKey;
    public String datasetKey;
    public String datasetAlias;
    public String datasetTitle;
    public Long sizeInMB;
    public Integer nameUsageCount;
    public Long matchesToMain;
  }
}
