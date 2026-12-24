package life.catalogue.db.mapper;

import life.catalogue.api.model.*;
import life.catalogue.api.search.DatasetSearchRequest;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.DatasetType;
import life.catalogue.api.vocab.TaxGroup;
import life.catalogue.db.CRUD;
import life.catalogue.db.GlobalPageable;
import life.catalogue.db.type2.StringCount;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import javax.annotation.Nullable;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.cursor.Cursor;

import com.google.common.annotations.VisibleForTesting;
import it.unimi.dsi.fastutil.ints.IntSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The dataset mappers create method expects the key to be provided.
 * Unless you know exactly what you are doing please use the DatasetDAO to create, modify or delete datasets.
 */
public interface DatasetMapper extends CRUD<Integer, Dataset>, GlobalPageable<Dataset> {
  Logger LOG = LoggerFactory.getLogger(DatasetMapper.class);

  int MAGIC_ADMIN_USER_KEY = -42;

  /**
   * Gets any dataset in its simple form, including deleted ones
   */
  DatasetSimple getSimple(@Param("key") int key);

  /**
   * Lists all non-temp datasets in simple form, including deleted ones.
   * Intended for bulk cache warm-up at startup.
   */
  List<DatasetSimple> listAllSimple();

  /**
   * List both concept and version DOI for the given dataset key.
   * @param key dataset key
   * @return list of dois, might be empty
   */
  List<DOI> getDois(@Param("key") int key);

  void deletePhysically(@Param("key") int key);

  default void createAll(DatasetWithSettings d) {
    create(d.getDataset());
    updateSettings(d.getKey(), d.getSettings(), d.getDataset().getModifiedBy());
  }

  void createWithID(Dataset obj);

  /**
   * List all keys equal or above the given minimum.
   * Includes deleted, private and temporary datasets!
   */
  List<Integer> keysAbove(@Param("min") int minID, @Nullable @Param("olderThan") LocalDateTime olderThan);

  DatasetSettings getSettings(@Param("key") int key);

  /**
   * Updates the settings. This requires an existing dataset record with a key to exist!
   * Editors are NOT updated, use the separate {@link #updateEditors} method instead
   */
  void updateSettings(@Param("key") int key, @Param("settings") DatasetSettings settings, @Param("userKey") int userKey);

  /**
   * Updates only the identifiers of a dataset.
   */
  void updateIdentifiers(@Param("key") int key, @Param("identifiers") List<Identifier> identifiers);

  /**
   * Updates only the DOI of a dataset.
   * @param key
   * @param doi
   */
  void updateDOI(@Param("key") int key, @Param("doi") DOI doi);

  /**
   * Updates only the version DOI of a dataset.
   * @param key
   * @param doi
   */
  void updateVersionDOI(@Param("key") int key, @Param("doi") DOI doi);

  /**
   * Updates the taxonomic group scope of a given dataset.
   * It adds missing parental groups to the set before storing it with the dataset.
   */
  default void updateTaxonomicGroupScope(int key, Set<TaxGroup> groups) {
    Set<TaxGroup> allGroups = EnumSet.noneOf(TaxGroup.class);
    // expand group to include all parents
    for (TaxGroup g : groups) {
      allGroups.add(g);
      allGroups.addAll(g.classification());
    }
    LOG.debug("Store {} taxon groups for dataset {} ", allGroups.size(), key);
    _updateTaxonomicGroupScope(key, allGroups);
  }

  void _updateTaxonomicGroupScope(@Param("key") int key, @Param("groups") Set<TaxGroup> groups);

  IntSet getReviewer(@Param("key") int key);

  void addReviewer(@Param("key") int key, @Param("reviewer") int reviewer, @Param("userKey") int userKey);

  void removeReviewer(@Param("key") int key, @Param("reviewer") int reviewer, @Param("userKey") int userKey);

  void removeReviewerEverywhere(@Param("reviewer") int reviewer, @Param("userKey") int userKey);


  IntSet getEditors(@Param("key") int key);

  void updateEditors(@Param("key") int key, @Param("editor") IntSet editors, @Param("userKey") int userKey);

  void addEditor(@Param("key") int key, @Param("editor") int editor, @Param("userKey") int userKey);

  void removeEditor(@Param("key") int key, @Param("editor") int editor, @Param("userKey") int userKey);

  void removeEditorEverywhere(@Param("editor") int editor, @Param("userKey") int userKey);

  /**
   * Removes all access control keys for all users to the given dataset
   * @param key dataset key to clear
   */
  void clearACL(@Param("key") int key, @Param("userKey") int userKey);

  default void updateAll(DatasetWithSettings d) {
    update(d.getDataset());
    updateSettings(d.getKey(), d.getSettings(), d.getDataset().getModifiedBy());
  }

  /**
   * Iterates over all datasets with a cursor, ignoring deleted ones.
   * Includes private datasets.
   *
   * @param filter optional SQL where clause (without WHERE)
   */
  Cursor<Dataset> process(@Nullable @Param("filter") String filter);

  /**
   * @param userKey optional user key so that private datasets for that user will be included in the count.
   *                Use -42 for admins and other roles that should always see all private datasets
   */
  int count(@Param("req") DatasetSearchRequest request, @Param("userKey") Integer userKey);

  /**
   * @param userKey optional user key so that private datasets for that user will be included in the results.
   *                Use -42 for admins and other roles that should always see all private datasets
   */
  List<Dataset> search(@Param("req") DatasetSearchRequest request,
                       @Param("userKey") Integer userKey,
                       @Param("page") Page page
  );

  /**
   * Same as the regular search, but does return only information needed for the CLB search interface,
   *               i.e. no description, contributors, identifiers, sources, etc
   * @param userKey optional user key so that private datasets for that user will be included in the results.
   *                Use -42 for admins and other roles that should always see all private datasets
   */
  List<Dataset> searchSimple(@Param("req") DatasetSearchRequest request,
                       @Param("userKey") Integer userKey,
                       @Param("page") Page page
  );

  default List<DatasetSimple> suggest(@Param("q") String query,
                              @Param("contributesTo") Integer contributesTo,
                              @Param("inclMerge") boolean inclMergeSources,
                              @Param("limit") int limit) {
    try {
      var key = Integer.parseInt(query);
      return suggestInternal(null, key, contributesTo, inclMergeSources, limit);
    } catch (NumberFormatException e) {
      return suggestInternal(query, null, contributesTo, inclMergeSources, limit);
    }
  }

  /**
   * Filters datasets to only list those that contribute as a source dataset with at least one sector to a given project.
   * @param contributesTo project or release to contribute to, i.e. be a source. If null all datasets are candidates
   * @param datasetKey the exact dataset key of the source to suggest. When known can be used to force the correct lookup
   */
  List<DatasetSimple> suggestInternal(@Param("q") String query,
                              @Param("key") Integer datasetKey,
                              @Param("contributesTo") Integer contributesTo,
                              @Param("inclMerge") boolean inclMergeSources,
                              @Param("limit") int limit
  );

  /**
   * Type ahead over all datasets the user may see, ranking the dataset key, then alias matches, then title matches
   * and finally full text prefix matches. Articles rank lower unless their key or alias was given exactly.
   * @param req filters to apply on top, its q and sortBy are ignored and must be null
   * @param q the query text, required
   * @param key the dataset key given as the query, if it was numeric
   * @param prefixQuery a tsquery with every query word as a prefix, see DatasetDao.prefixQuery, null to skip full text
   * @param userKey optional user key so that private datasets for that user are included. Use -42 for admins.
   */
  List<DatasetSimple> suggestByQuery(@Param("req") DatasetSearchRequest req,
                                     @Param("q") String q,
                                     @Nullable @Param("key") Integer key,
                                     @Nullable @Param("prefixQuery") String prefixQuery,
                                     @Nullable @Param("userKey") Integer userKey,
                                     @Param("limit") int limit
  );

  /**
   * Suggests existing publisher names of datasets, matched case- and accent-insensitively as a substring.
   * Returns each distinct publisher name with the count of datasets visible to the given user.
   * @param userKey optional user key so that private datasets for that user are included. Use -42 for admins.
   */
  List<StringCount> suggestPublishers(@Param("q") String q,
                                      @Param("limit") int limit,
                                      @Param("userKey") Integer userKey);

  /**
   * List all dataset keys including private datasets.
   */
  List<Integer> listKeys();

  /**
   * List all dataset keys filtered by a search request.
   * @param userKey optional user key so that the private datasets that user can read are included in the results,
   *                {@link #MAGIC_ADMIN_USER_KEY} for all
   */
  List<Integer> searchKeys(@Param("req") DatasetSearchRequest request, @Param("userKey") Integer userKey);

  /**
   * List all dataset keys of all project which are not deleted.
   * This includes both private and public datasets.
   */
  List<Integer> listProjectKeys();

  /**
   * List all releases of a project, including deleted and private ones.
   * Ordered chronologically starting with the first release. Sorted by attempt, key
   */
  List<Dataset> listReleases(@Param("projectKey") int projectKey, @Param("inclDeleted") boolean inclDeleted, @Param("inclPrivate") boolean inclPrivate);

  /**
   * Same as above, but returning just a minimal object which is much quicker to load.
   * Ordered chronologically starting with the first release. Sorted by attempt, key
   */
  List<DatasetRelease> listReleasesQuick(@Param("projectKey") int projectKey, @Param("inclDeleted") boolean inclDeleted, @Param("inclPrivate") boolean inclPrivate);

  /**
   * Lists the public releases of a project for the name usage archive, deleted ones included, but no private or temporary
   * datasets, ordered by attempt. An extended release carries the base release key its job recorded, if any.
   */
  List<ArchivableRelease> listReleasesForArchive(@Param("projectKey") int projectKey);

  /**
   * @return all deleted datasets incl regular datasets, not just releases.
   */
  List<DatasetRelease> listDeletedQuick();

  /**
   * List all dataset keys of (x)releases for the given project.
   * This includes both private and public datasets.
   */
  List<Integer> listReleaseKeys(@Param("projectKey") int projectKey, @Param("inclDeleted") boolean inclDeleted, @Param("inclPrivate") boolean inclPrivate);

  /**
   * Retrieves a release quickly with minimal information.
   * @return the release or null if no release exists for the given dataset key or the dataset is not a release dataset.
   */
  DatasetRelease getRelease(@Param("key") int key);

  /**
   * Looks for potential duplicates of a dataset by aggregating them on title and description.
   * This method avoids temporary datasets used e.g. for validation.
   *
   * @param minCount minimum number of datasets to be considered a duplicate.
   * @param gbifPublisherKey optional publisher filter
   *
   * @return list of duplicate titles, each with all dataset keys listed in it.
   */
  List<Duplicate.IntKeys> duplicates(@Param("minCount") Integer minCount, @Param("gbifPublisherKey") UUID gbifPublisherKey);

  /**
   * Lists public external datasets whose latest import flagged at least the given share and number of its accepted
   * genera with a PLACEMENT_CONFLICT, highest share first.
   *
   * @param minRatio minimum share of conflicting accepted genera, 0-1
   * @param minConflicts minimum number of conflicting accepted genera
   * @param type optional dataset type filter
   */
  List<PlacementConflicts> listPlacementConflicts(@Param("minRatio") double minRatio,
                                                  @Param("minConflicts") int minConflicts,
                                                  @Nullable @Param("type") DatasetType type,
                                                  @Param("page") Page page);

  int countPlacementConflicts(@Param("minRatio") double minRatio,
                              @Param("minConflicts") int minConflicts,
                              @Nullable @Param("type") DatasetType type);

  /**
   * Lists private, not deleted, non temporary projects and external datasets that have not been used since the cutoff,
   * longest unused first. Used means the dataset was created, changed its metadata, was imported or, for a project,
   * synced a sector.
   * Only small tables are read, never the data records.
   *
   * @param cutoff datasets used at or after it are excluded
   * @param origin optional origins to list, by default PROJECT and EXTERNAL
   */
  List<UnusedDataset> listUnused(@Param("cutoff") LocalDateTime cutoff,
                                 @Nullable @Param("origin") Collection<DatasetOrigin> origin,
                                 @Nullable @Param("page") Page page);

  int countUnused(@Param("cutoff") LocalDateTime cutoff, @Nullable @Param("origin") Collection<DatasetOrigin> origin);

  /**
   * @param inclDeleted optional include also deleted datasets, default false
   * @param origin optional dataset origin filter, combined with OR if multiple
   * @return list of all dataset keys which have not been deleted
   */
  default List<Integer> keys(@Param("inclDeleted") boolean inclDeleted, @Param("origin") DatasetOrigin... origin) {
    DatasetSearchRequest req = new DatasetSearchRequest();
    req.setInclDeleted(inclDeleted);
    if (origin != null) {
      req.setOrigin(List.of(origin));
    }
    return searchKeys(req, MAGIC_ADMIN_USER_KEY);
  }

  /**
   * @return list of all dataset keys which are not deleted and public
   */
  default List<Integer> publicKeys() {
    DatasetSearchRequest req = new DatasetSearchRequest();
    req.setInclDeleted(false);
    req.setPrivat(false);
    return searchKeys(req, MAGIC_ADMIN_USER_KEY);
  }

  /**
   * @return list of all dataset keys which have not been deleted and are published by the given gbif publisher key.
   */
  Set<Integer> keysByPublisher(@Param("publisher") UUID publisher);

  /**
   * list datasets which have not been imported before, ordered by date created.
   * Includes private datasets.
   *
   * @param limit maximum of datasets to return
   */
  List<DatasetAttempt> listNeverImported(@Param("limit") int limit);

  /**
   * list datasets which have already been imported before, but need a refresh. The dataset.importFrequency is respected for rescheduling an
   * already imported dataset.
   * Includes private datasets.
   *
   * @param limit maximum of datasets to return
   * @param defaultFrequency number in days to between import attempts when no explicit frequency is configured
   */
  List<DatasetAttempt> listToBeImported(@Param("defaultFrequency") int defaultFrequency, @Param("limit") int limit);

  class DatasetAttempt {
    private int key;
    private String alias;
    private String title;
    private boolean failed;
    private LocalDateTime lastImportAttempt;

    public int getKey() {
      return key;
    }

    public void setKey(int key) {
      this.key = key;
    }

    public String getAlias() {
      return alias;
    }

    public void setAlias(String alias) {
      this.alias = alias;
    }

    public String getTitle() {
      return title;
    }

    public void setTitle(String title) {
      this.title = title;
    }

    public boolean isFailed() {
      return failed;
    }

    public void setFailed(boolean failed) {
      this.failed = failed;
    }

    public LocalDateTime getLastImportAttempt() {
      return lastImportAttempt;
    }

    public void setLastImportAttempt(LocalDateTime lastImportAttempt) {
      this.lastImportAttempt = lastImportAttempt;
    }
  }

  /**
   * @return true if dataset exists and is not deleted
   */
  boolean exists(@Param("key") int key);

  Integer usageCount(@Param("key") int datasetKey);

  /**
   * @return true if dataset key exists and belongs to a private dataset. Can be a deleted dataset
   */
  boolean isPrivate(@Param("key") int key);

  /**
   * @return the keys of all private datasets that are not deleted
   */
  Set<Integer> privateKeys();

  /**
   * Looks up the dataset key of the latest release for a given project, ignoring temporary datasets
   * @param key the project key
   * @param publicOnly if true only include public releases
   * @param origin the kind of release, can be null to allow any
   * @param ignore list of dataset key to ignore as the latest release
   * @return dataset key of the latest release or null if no release exists
   */
  Integer latestRelease(@Param("key") int key,
                        @Param("public") boolean publicOnly,
                        @Nullable @Param("ignore") List<Integer> ignore,
                        @Nullable @Param("origin") DatasetOrigin origin
  );

  default Integer latestRelease(int key, boolean publicOnly, DatasetOrigin origin) {
    return latestRelease(key, publicOnly, null, origin);
  }

  /**
   * This looks up the public release just before the given one, ignoring any intermediate private releases.
   * Only previous releases with the same origin are considered!
   * @param key release dataset key
   */
  Integer previousRelease(@Param("key") int key);

  /**
   * Retrieves the public release following the given release key, which has the same origin
   * @param key
   * @return
   */
  Integer nextRelease(@Param("key") Integer key);

  /**
   * Looks up the dataset key of a specific release attempt
   * @param key the project key
   * @param attempt the release attempt
   * @return dataset key of the requested release attempt or null if no release exists that matches
   */
  Integer releaseAttempt(@Param("key") int key, @Param("attempt") int attempt);

  Integer getKeyByGBIF(@Param("key") UUID key);

  Dataset getByGBIF(@Param("key") UUID key);

  /**
   * Just looks up the publisher key for a dataset
   */
  UUID getPublisherKey(@Param("key") int key);

  /**
   * @return list of unique GBIF publisher keys of all datasets and of the organisation roles granted to users
   */
  List<UUID> listPublisherKeys();

  /**
   * Lists the keys of all non deleted datasets that have a GBIF registry key, but were not registered in GBIF by
   * ChecklistBank itself. These are the datasets the GBIF registry sync owns and deletes once GBIF dropped them.
   */
  List<Integer> listKeysSyncedFromGBIF();

  List<DatasetGBIF> listGBIF();

  /**
   * Updates only the GBIF registry modified timestamp we last synced for a dataset.
   * Used by the GBIF sync to track per-dataset deltas without touching any other dataset metadata.
   */
  int updateGbifModified(@Param("key") int key, @Param("modified") LocalDateTime modified);

  /**
   * Updates only the GBIF registry key and publishing organisation of a dataset.
   * Used when ChecklistBank registers a dataset in GBIF, changes its organisation or deregisters it,
   * as dataset updates otherwise keep the stored GBIF keys of a registered dataset.
   */
  int updateGbif(@Param("key") int key, @Nullable @Param("gbifKey") UUID gbifKey, @Nullable @Param("publisherKey") UUID publisherKey,
                 @Param("userKey") int userKey);

  /**
   * Updates only the created timestamp of a dataset.
   * Lets tests backdate a release so retention cutoffs can be exercised deterministically.
   */
  @VisibleForTesting
  int updateCreated(@Param("key") int key, @Param("created") LocalDateTime created);

  /**
   * @return the last import attempt or null if never attempted
   */
  Integer lastImportAttempt(@Param("key") int datasetKey);
  
  int updateLastImport(@Param("key") int key,
                       @Param("attempt") int attempt,
                       @Nullable @Param("doi") DOI versionDOI);

  /**
   * Sets the datasets LastImportAttempt timestamp to now()
   * @param key dataset key
   */
  int updateLastImportAttempt(@Param("key") int key);

  /**
   * A release of a project as the name usage archive ranks it, see life.catalogue.dao.ReleaseRanking.
   */
  class ArchivableRelease {
    private int key;
    private DatasetOrigin origin;
    private Integer attempt;
    private LocalDateTime created;
    private LocalDateTime deleted;
    private Integer baseReleaseKey; // as recorded by the job that built an extended release

    public ArchivableRelease() {
    }

    public ArchivableRelease(int key, DatasetOrigin origin, Integer attempt, LocalDateTime created,
                             @Nullable LocalDateTime deleted, @Nullable Integer baseReleaseKey) {
      this.key = key;
      this.origin = origin;
      this.attempt = attempt;
      this.created = created;
      this.deleted = deleted;
      this.baseReleaseKey = baseReleaseKey;
    }

    /**
     * @return true if the release is not deleted, so its data exists and may be archived
     */
    public boolean isArchivable() {
      return deleted == null;
    }

    public int getKey() {
      return key;
    }

    public void setKey(int key) {
      this.key = key;
    }

    public DatasetOrigin getOrigin() {
      return origin;
    }

    public void setOrigin(DatasetOrigin origin) {
      this.origin = origin;
    }

    public Integer getAttempt() {
      return attempt;
    }

    public void setAttempt(Integer attempt) {
      this.attempt = attempt;
    }


    public LocalDateTime getCreated() {
      return created;
    }

    public void setCreated(LocalDateTime created) {
      this.created = created;
    }

    public LocalDateTime getDeleted() {
      return deleted;
    }

    public void setDeleted(LocalDateTime deleted) {
      this.deleted = deleted;
    }

    public Integer getBaseReleaseKey() {
      return baseReleaseKey;
    }

    public void setBaseReleaseKey(Integer baseReleaseKey) {
      this.baseReleaseKey = baseReleaseKey;
    }

    @Override
    public String toString() {
      return origin + " " + key;
    }
  }

}
