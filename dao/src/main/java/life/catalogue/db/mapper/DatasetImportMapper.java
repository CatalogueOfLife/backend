package life.catalogue.db.mapper;

import life.catalogue.api.model.DatasetImport;
import life.catalogue.api.model.Page;
import life.catalogue.api.search.JobSearchRequest;
import life.catalogue.api.vocab.DataFormat;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.JobStatus;
import life.catalogue.db.DatasetProcessable;
import life.catalogue.db.type2.StringCount;

import org.gbif.dwc.terms.Term;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import javax.annotation.Nullable;

import org.apache.ibatis.annotations.Param;

/**
 * The MyBatis mapper interface for DatasetImport.
 */
public interface DatasetImportMapper extends DatasetProcessable<DatasetImport> {
  
  DatasetImport get(@Param("key") int datasetKey, @Param("attempt") int attempt);

  DatasetImport getByJobKey(@Param("jobKey") java.util.UUID jobKey);

  /**
   * Looks up the next dataset import with the given job status, i.e. the import with a higher attempt
   */
  DatasetImport getNext(@Param("key") int datasetKey,
                        @Param("attempt") int attempt,
                        @Param("status") JobStatus status);

  /**
   * Looks up the last dataset import with the given job status, i.e. the import with a higher attempt
   */
  DatasetImport getLast(@Param("key") int datasetKey,
                        @Param("attempt") int attempt,
                        @Param("status") JobStatus status);

  /**
   * Returns just the MD5 hash of the dataset archive used for the given import attempt.
   */
  String getMD5(@Param("key") int datasetKey, @Param("attempt") int attempt);

  /**
   * Whether any import between two attempts, both excluded, got as far as reading its source archive.
   * Between the last successful attempt and the current one these are the imports that failed or were cancelled,
   * as an unchanged import deletes its record again. They might have replaced some of the data already.
   */
  boolean hasStartedBetween(@Param("key") int datasetKey, @Param("after") int after, @Param("before") int before);

  /**
   * Returns just the time the given import attempt finished, null while it runs or for an unknown attempt.
   * It is the Last-Modified date of the source archive of that attempt.
   */
  @Nullable
  LocalDateTime finished(@Param("key") int datasetKey, @Param("attempt") int attempt);

  /**
   * @param datasetKey
   * @return Return last import attempt for given dataset no matter which state it is in or null
   */
  DatasetImport last(@Param("key") int datasetKey);

  /**
   * Return last successful import for the given dataset
   * as it is stored in the dataset table
   * @param datasetKey
   * @return Return last successful import for the given dataset
   */
  DatasetImport current(@Param("key") int datasetKey);

  /**
   * Count all imports by their state
   */
  int count(@Param("req") @Nullable JobSearchRequest req);
  
  /**
   * List all imports optionally filtered by their datasetKey and state(s).
   * Ordered by starting date from latest to historical.
   */
  List<DatasetImport> list(@Param("req") @Nullable JobSearchRequest req,
                           @Param("page") Page page);

  /**
   * Creates a new dataset import and sets the new attempt in the DatasetImport object
   */
  void create(@Param("imp") DatasetImport datasetImport);
  
  void update(@Param("imp") DatasetImport datasetImport);

  /**
   * Replaces only the issue counts of an import, e.g. after a job flagged more of the dataset's records.
   */
  void updateIssuesCount(@Param("key") int datasetKey, @Param("attempt") int attempt, @Param("issuesCount") Map<Issue, Integer> issuesCount);

  void delete(@Param("key") int datasetKey, @Param("attempt") int attempt);

  /**
   * Lists the imports that recorded no data format, with the data format configured in their dataset's settings
   * if there is one.
   */
  List<MissingFormat> listMissingFormat();

  /**
   * Sets the data format of an import that has none, never overwriting a recorded one.
   * @return number of updated imports, 0 or 1
   */
  int updateFormat(@Param("key") int datasetKey, @Param("attempt") int attempt, @Param("format") DataFormat format);

  /**
   * Sets the missing data format of imports from the format recorded by another import of the same dataset
   * with the same source MD5, i.e. from the very same source files.
   * @return number of updated imports
   */
  int updateFormatFromSameSource();

  class MissingFormat {
    private int datasetKey;
    private int attempt;
    private String setting;

    public int getDatasetKey() {
      return datasetKey;
    }

    public void setDatasetKey(int datasetKey) {
      this.datasetKey = datasetKey;
    }

    public int getAttempt() {
      return attempt;
    }

    public void setAttempt(int attempt) {
      this.attempt = attempt;
    }

    /**
     * @return the data format configured in the dataset settings as the API renders it, e.g. "text tree"
     */
    public String getSetting() {
      return setting;
    }

    public void setSetting(String setting) {
      this.setting = setting;
    }
  }

  Integer countBareName(@Param("key") int datasetKey);
  Integer countDistribution(@Param("key") int datasetKey);
  Integer countEstimate(@Param("key") int datasetKey);
  Integer countMedia(@Param("key") int datasetKey);
  Integer countName(@Param("key") int datasetKey);
  Integer countNameMatches(@Param("key") int datasetKey);
  Integer countReference(@Param("key") int datasetKey);
  Integer countSynonym(@Param("key") int datasetKey);
  Integer countTaxon(@Param("key") int datasetKey);
  Integer countTreatment(@Param("key") int datasetKey);
  Integer countTypeMaterial(@Param("key") int datasetKey);
  Integer countVerbatim(@Param("key") int datasetKey);
  Integer countTaxonProperty(@Param("key") int datasetKey);

  Integer countVernacular(@Param("key") int datasetKey);
  
  List<StringCount> countDistributionsByGazetteer(@Param("key") int datasetKey);
  List<StringCount> countExtinctTaxaByRank(@Param("key") int datasetKey);
  List<StringCount> countIssues(@Param("key") int datasetKey);
  List<StringCount> countMediaByType(@Param("key") int datasetKey);
  List<StringCount> countMergedSynonymsByRank(@Param("key") int datasetKey);
  List<StringCount> countMergedTaxaByRank(@Param("key") int datasetKey);
  List<StringCount> countNameRelationsByType(@Param("key") int datasetKey);
  List<StringCount> countNamesByCode(@Param("key") int datasetKey);
  List<StringCount> countNamesByRank(@Param("key") int datasetKey);
  List<StringCount> countNamesByStatus(@Param("key") int datasetKey);
  List<StringCount> countNamesByType(@Param("key") int datasetKey);
  List<StringCount> countProjectIssues(@Param("key") int datasetKey);
  List<StringCount> countSecondarySourceByInfo(@Param("key") int datasetKey);
  List<StringCount> countSpeciesInteractionsByType(@Param("key") int datasetKey);
  List<StringCount> countSynonymsByRank(@Param("key") int datasetKey);
  List<StringCount> countTaxaByRank(@Param("key") int datasetKey);
  List<StringCount> countTaxaByScrutinizer(@Param("key") int datasetKey);
  List<StringCount> countTaxonConceptRelationsByType(@Param("key") int datasetKey);
  List<StringCount> countTypeMaterialByStatus(@Param("key") int datasetKey);
  List<StringCount> countUsagesByOrigin(@Param("key") int datasetKey);
  List<StringCount> countUsagesByStatus(@Param("key") int datasetKey);
  List<StringCount> countVerbatimByType(@Param("key") int datasetKey);
  List<StringCount> countVerbatimTerms(@Param("key") int datasetKey, @Param("rowType") Term rowType);
  List<StringCount> countVernacularsByLanguage(@Param("key") int datasetKey);

}
