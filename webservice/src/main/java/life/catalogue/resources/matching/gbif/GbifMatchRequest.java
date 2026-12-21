package life.catalogue.resources.matching.gbif;

import java.util.HashSet;
import java.util.Set;

import jakarta.ws.rs.QueryParam;

/**
 * The query parameters of GBIF's v2 species match (https://github.com/gbif/matching-ws), shared by the resources
 * serving it. The classification comes as its own bean parameter.
 * GBIF's parameter names come first, the CLB ones of /match/nameusage are accepted as aliases.
 */
public class GbifMatchRequest {
  @QueryParam("usageKey")
  public String usageKey;
  @QueryParam("taxonID")
  public String taxonID;
  @QueryParam("taxonConceptID")
  public String taxonConceptID;
  @QueryParam("scientificNameID")
  public String scientificNameID;
  @QueryParam("scientificName")
  public String scientificName;
  @QueryParam("scientificNameAuthorship")
  public String scientificNameAuthorship;
  @QueryParam("authorship")
  public String authorship;
  @QueryParam("taxonRank")
  public String taxonRank;
  @QueryParam("verbatimTaxonRank")
  public String verbatimTaxonRank;
  @QueryParam("rank")
  public String rank;
  @QueryParam("code")
  public String code;
  @QueryParam("genericName")
  public String genericName;
  @QueryParam("specificEpithet")
  public String specificEpithet;
  @QueryParam("infraspecificEpithet")
  public String infraspecificEpithet;
  /**
   * Keys of usages to exclude from the match with everything placed within them.
   */
  @QueryParam("exclude")
  public Set<String> exclude = new HashSet<>();
  @QueryParam("strict")
  public boolean strict;
  @QueryParam("verbose")
  public boolean verbose;

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder {
    private final GbifMatchRequest req = new GbifMatchRequest();

    public Builder usageKey(String usageKey) {
      req.usageKey = usageKey;
      return this;
    }

    public Builder taxonID(String taxonID) {
      req.taxonID = taxonID;
      return this;
    }

    public Builder taxonConceptID(String taxonConceptID) {
      req.taxonConceptID = taxonConceptID;
      return this;
    }

    public Builder scientificNameID(String scientificNameID) {
      req.scientificNameID = scientificNameID;
      return this;
    }

    public Builder scientificName(String scientificName) {
      req.scientificName = scientificName;
      return this;
    }

    public Builder scientificNameAuthorship(String scientificNameAuthorship) {
      req.scientificNameAuthorship = scientificNameAuthorship;
      return this;
    }

    public Builder authorship(String authorship) {
      req.authorship = authorship;
      return this;
    }

    public Builder taxonRank(String taxonRank) {
      req.taxonRank = taxonRank;
      return this;
    }

    public Builder verbatimTaxonRank(String verbatimTaxonRank) {
      req.verbatimTaxonRank = verbatimTaxonRank;
      return this;
    }

    public Builder rank(String rank) {
      req.rank = rank;
      return this;
    }

    public Builder code(String code) {
      req.code = code;
      return this;
    }

    public Builder genericName(String genericName) {
      req.genericName = genericName;
      return this;
    }

    public Builder specificEpithet(String specificEpithet) {
      req.specificEpithet = specificEpithet;
      return this;
    }

    public Builder infraspecificEpithet(String infraspecificEpithet) {
      req.infraspecificEpithet = infraspecificEpithet;
      return this;
    }

    public Builder exclude(Set<String> exclude) {
      req.exclude = exclude;
      return this;
    }

    public Builder strict(boolean strict) {
      req.strict = strict;
      return this;
    }

    public Builder verbose(boolean verbose) {
      req.verbose = verbose;
      return this;
    }

    public GbifMatchRequest build() {
      return req;
    }
  }
}
