package life.catalogue.db.mapper;

import life.catalogue.api.model.DSID;
import life.catalogue.api.model.Page;
import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SectorImport;
import life.catalogue.api.model.SectorMetrics;
import life.catalogue.api.vocab.JobStatus;
import life.catalogue.db.DatasetProcessable;
import life.catalogue.db.type2.StringCount;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

import javax.annotation.Nullable;

import org.apache.ibatis.annotations.Param;

/**
 * The MyBatis mapper interface for SectorImport.
 */
public interface SectorImportMapper extends DatasetProcessable<SectorImport> {
  
  /**
   * Retrieves the sector import metrics for a given sector and attempt.
   */
  SectorImport get(@Param("key") DSID<Integer> sectorKey, @Param("attempt") int attempt);

  /**
   * Count all imports by their state
   */
  int count(@Param("sectorKey") @Nullable Integer sectorKey,
            @Param("datasetKey") @Nullable Integer datasetKey,
            @Param("subjectDatasetKey") @Nullable Integer subjectDatasetKey,
            @Param("states") Collection<JobStatus> states,
            @Param("modes") @Nullable Collection<Sector.Mode> modes);
  
  /**
   * List all imports optionally filtered by their sectorKey and state(s).
   * Ordered by starting date from latest to historical.
   *
   * @param current if true only lists the attempt that was last successful and is currently referred to from the sector.
   */
  List<SectorImport> list(@Param("sectorKey") @Nullable Integer sectorKey,
                          @Param("datasetKey") @Nullable Integer datasetKey,
                          @Param("subjectDatasetKey") @Nullable Integer subjectDatasetKey,
                          @Param("states") @Nullable Collection<JobStatus> states,
                          @Param("modes") @Nullable Collection<Sector.Mode> modes,
                          @Param("current") @Nullable Boolean current,
                          @Param("page") @Nullable Page page);

  /**
   * One compact row per sector of datasetKey, carrying the metrics of the sync attempt the sector points at.
   *
   * This exists because a release cannot be queried through {@link #list} at all: that statement joins
   * {@code sector s ON s.id=si.sector_key AND s.dataset_key=si.dataset_key}, and a release's sector rows are
   * copies under the release key while the sector_import rows stay under the project key, so the join never
   * matches and a release always answers with nothing. Here the two keys are given separately.
   *
   * @param datasetKey the dataset whose sectors are listed - a project or one of its releases
   * @param projectKey the project the sector_import metrics live under. Pass the same value as datasetKey for a project.
   * @return one row per sector, with zero counts and a null attempt for a sector that has no metrics
   */
  List<SectorMetrics> listMetrics(@Param("datasetKey") int datasetKey, @Param("projectKey") int projectKey);

  void create(@Param("imp") SectorImport sectorImport);

  void update(@Param("imp") SectorImport sectorImport);

  /**
   * Deletes all imports for the given sector
   */
  int delete(@Param("key") DSID<Integer> sectorKey);

  /**
   * Slim projection of a sector import used by retention, so we never select the ~60 metric columns.
   */
  class AttemptInfo {
    private int sectorKey;
    private int attempt;
    private LocalDateTime started;
    private Integer nameCount;

    public int getSectorKey() {
      return sectorKey;
    }

    public void setSectorKey(int sectorKey) {
      this.sectorKey = sectorKey;
    }

    public int getAttempt() {
      return attempt;
    }

    public void setAttempt(int attempt) {
      this.attempt = attempt;
    }

    public LocalDateTime getStarted() {
      return started;
    }

    public void setStarted(LocalDateTime started) {
      this.started = started;
    }

    public Integer getNameCount() {
      return nameCount;
    }

    public void setNameCount(Integer nameCount) {
      this.nameCount = nameCount;
    }
  }

  /**
   * One page of attempts ordered by (sector_key, attempt), starting strictly after the given position.
   * Pass nulls for the first page. Keyset pagination over the primary key, so each call is a short,
   * self-contained read - no long lived cursor and no transaction held across the pages.
   *
   * afterSectorKey and afterAttempt must both be null or both non-null. A half-null pair makes the
   * {@code > (afterSectorKey, afterAttempt)} row-value comparison evaluate to NULL for every row, so the
   * page silently comes back empty - ending the scan as if it had reached the end, having actually
   * examined nothing from that point on. The mapper XML deliberately does not guard against this by
   * widening its {@code <if>} to require both non-null: doing so would silently drop the predicate
   * instead and restart the scan from the very beginning, i.e. loop forever. Callers must check this
   * themselves before calling.
   */
  List<AttemptInfo> listAttempts(@Param("datasetKey") int datasetKey,
                                 @Param("afterSectorKey") @Nullable Integer afterSectorKey,
                                 @Param("afterAttempt") @Nullable Integer afterAttempt,
                                 @Param("limit") int limit);

  /**
   * Deletes the given (sectorKey, attempt) pairs of one dataset. The two arrays are parallel: index i of
   * sectorKeys pairs with index i of attempts, matched as true row-value tuples via a joint unnest() in
   * the mapper SQL - not independent per-column filters, which would wrongly match every cross
   * combination of the given sector keys and attempts.
   * @return number of rows deleted
   */
  int deleteAttempts(@Param("datasetKey") int datasetKey, @Param("sectorKeys") int[] sectorKeys, @Param("attempts") int[] attempts);

  /**
   * @return the created timestamp of the projects most recent release, or null if it has none
   */
  LocalDateTime lastReleaseCreated(@Param("projectKey") int projectKey);

  /**
   * @return every (sectorKey, attempt) pinned by the project itself or by one of its releases
   */
  List<AttemptInfo> listPinnedAttempts(@Param("projectKey") int projectKey);

  /**
   * @return the attempt behind the current content of every synced sector of the project - the one its sync_attempt
   *         points at - with the time that sync started
   */
  List<AttemptInfo> listCurrentAttempts(@Param("projectKey") int projectKey);

  /**
   * @return the highest attempt of every sector of the project, pinned or not
   */
  List<AttemptInfo> listNewestAttempts(@Param("projectKey") int projectKey);

  Integer countBareName(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  Integer countDistribution(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  Integer countEstimate(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  Integer countMedia(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  Integer countName(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  Integer countNameMatches(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  Integer countReference(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  Integer countSynonym(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  Integer countTaxon(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  Integer countTreatment(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  Integer countTypeMaterial(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  Integer countTaxonProperty(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);

  Integer countVernacular(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);

  List<StringCount> countDistributionsByGazetteer(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countExtinctTaxaByRank(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countIssues(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countMediaByType(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countNameRelationsByType(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countNamesByCode(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countNamesByRank(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countNamesByStatus(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countNamesByType(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countSecondarySourceByInfo(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countSpeciesInteractionsByType(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countSynonymsByRank(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countTaxaByRank(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countTaxaByScrutinizer(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countTaxonConceptRelationsByType(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countTypeMaterialByStatus(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countUsagesByOrigin(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countUsagesByStatus(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
  List<StringCount> countVernacularsByLanguage(@Param("datasetKey") int datasetKey, @Param("sectorKey") int sectorKey);
}
