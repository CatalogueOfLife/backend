package life.catalogue.resources.matching.gbif;

/**
 * The issues of GBIF's species match, see MatchingIssue of https://github.com/gbif/matching-ws.
 * GBIF's pipelines turn them into occurrence issues of the same name.
 */
public enum MatchingIssue {
  /**
   * The id was not used: its pattern belongs to no source, it is not unique in its source, or its usage in the source
   * is joined to none of the main dataset.
   */
  TAXON_MATCH_SCIENTIFIC_NAME_ID_IGNORED,
  TAXON_MATCH_TAXON_CONCEPT_ID_IGNORED,
  TAXON_MATCH_TAXON_ID_IGNORED,

  /**
   * The id has the pattern of a source, but the source does not have it.
   */
  SCIENTIFIC_NAME_ID_NOT_FOUND,
  TAXON_CONCEPT_ID_NOT_FOUND,
  TAXON_ID_NOT_FOUND,

  /**
   * The scientific name given differs from the name of the usage found by an id.
   */
  SCIENTIFIC_NAME_AND_ID_INCONSISTENT,

  /**
   * The usage found by an id is another taxon than the one the names give.
   */
  TAXON_MATCH_NAME_AND_ID_AMBIGUOUS
}
