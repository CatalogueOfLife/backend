package life.catalogue.db.mapper;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.db.*;

import org.gbif.api.vocabulary.NomenclaturalStatus;
import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.Rank;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Set;

import javax.annotation.Nullable;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.cursor.Cursor;

import jakarta.ws.rs.QueryParam;

/**
 * When creating a new name if the homotypic group key is not yet set the newly created name key will be
 * used to point to the name itself
 */
public interface NameMapper extends CRUD<DSID<String>, Name>, DatasetProcessable<Name>, DatasetPageable<Name>, SectorProcessable<Name>,
  CopyDataset, TempNameUsageRelated {

  /**
   * Selects a number of distinct name from a single dataset by their keys
   *
   * @param ids must contain at least one value, not allowed to be empty !!!
   */
  List<Name> listByIds(@Param("datasetKey") int datasetKey, @Param("ids") Set<String> ids);

  /**
   * Lists all names with the given names index in the given dataset.
   */
  List<Name> listByNidx(@Param("datasetKey") int datasetKey, @Param("nidx") int nidx);

  /**
   * Retrieve the name id only for a given usage key
   */
  String getNameIdByUsage(@Param("datasetKey") int datasetKey, @Param("usageId") String usageId);

  Name getByUsage(@Param("datasetKey") int datasetKey, @Param("usageId") String usageId);

  /**
   * Lists all name ids of a dataset or sector belonging to ranks that are UNRANKED or OTHER
   * and which can be placed anywhere in the classification.
   */
  List<String> unrankedRankNameIds(@Param("datasetKey") int datasetKey,
                                   @Param("sectorKey") @Nullable Integer sectorKey);

  /**
   * Removes the publishedIn reference, page and page link from all names of other sectors or the project itself
   * that cite a reference of the given sector. A merge sector gives existing names its references,
   * which would otherwise block deleting the sector's references before it is synced again.
   * @param key the sector key
   * @return number of names changed
   */
  int removeForeignPublishedIn(@Param("key") DSID<Integer> key);

  /**
   * Iterates over the names that are missing a name match record of a given dataset.
   */
  Cursor<Name> processDatasetWithoutMatches(@Nullable @Param("datasetKey") Integer datasetKey);

  /**
   * Iterates over all names returning the concatenation of scientific name and authorship from the names table.
   */
  Cursor<String> processNameStrings(@Param("datasetKey") int datasetKey,
                                 @Nullable @Param("sectorKey") Integer sectorKey);

  /**
   * SimpleName.id = Name.id
   * @param rank highest rank to exclude. Filters out all itself and all lower ranks
   */
  Cursor<SimpleNameInDataset> processAll(@Nullable @Param("rank") Rank rank);

  /**
   * Lists all names with the same names index key across all datasets.
   *
   * @param nidx names index key!
   */
  List<Name> indexGroup(@Param("nidx") int nidx);

  /**
   * @return true if at least one record for the given dataset exists
   */
  boolean hasData(@Param("datasetKey") int datasetKey);

  /**
   * Updates only the verbatimSourceKey of the name
   * @param key
   * @param verbatimSourceKey
   */
  void updateVerbatimSourceKey(@Param("key") DSID<String> key, @Param("vsKey") Integer verbatimSourceKey);

  /**
   * Creates the temporary table _orphan_name of name ids, dropped on commit.
   * Fill it with addOrphans and delete what refers to the names before the names themselves with deleteOrphanTableNames,
   * so it works with immediate foreign keys too.
   */
  void createOrphanTable();

  /**
   * Adds all names without a single name usage, i.e. all bare names, to the temporary table _orphan_name,
   * but spares the bare names a sector sync copied: those with a sector key and one of the given nomenclatural status.
   * @param datasetKey the datasetKey to restrict the orphans to
   * @param before optional timestamp to restrict the orphans to names last modified before the given time
   * @param keepStatus the status of the sector bare names to keep, e.g. BareName.UNAVAILABLE_STATUS. Null or empty keeps none
   * @return number of orphan names added
   */
  int addOrphans(@Param("datasetKey") int datasetKey,
                 @Param("before") @Nullable LocalDateTime before,
                 @Param("keepStatus") @Nullable Collection<NomStatus> keepStatus);

  /**
   * Gives the planner statistics of the temporary table _orphan_name.
   */
  void analyzeOrphanTable();

  /**
   * Deletes the names listed in the temporary table _orphan_name.
   * @return number of deleted names
   */
  int deleteOrphanTableNames(@Param("datasetKey") int datasetKey);

  /**
   * @return true if the dataset holds a bare name with one of the given status
   * that belongs to another sector of the same source dataset than the one given.
   */
  boolean hasBareNamesOfSource(@Param("datasetKey") int datasetKey,
                               @Param("sourceDatasetKey") int sourceDatasetKey,
                               @Param("sectorKey") int sectorKey,
                               @Param("status") Collection<NomStatus> status);

  /**
   * Iterates over all bare names of a dataset that have a sector key and one of the given status, with their names index id.
   */
  Cursor<Name> processSectorBareNames(@Param("datasetKey") int datasetKey,
                                      @Param("status") Collection<NomStatus> status);

  /**
   * Deletes the bare names of a sector with one of the given status and their names index matches.
   * @return number of deleted names
   */
  int deleteSectorBareNames(@Param("key") DSID<Integer> sectorKey,
                            @Param("status") Collection<NomStatus> status);

  List<Name> listOrphans(@Param("datasetKey") int datasetKey,
                         @Param("before") @Nullable LocalDateTime before,
                         @Param("page") Page page);

  class NameSearchRequest {
    @QueryParam("sectorKey") Integer sectorKey;
    @QueryParam("status") NomenclaturalStatus status;
    @QueryParam("rank") Rank rank;
    @QueryParam("type") NameType type;
    @QueryParam("name") String namePrefix;
    @QueryParam("hasMatch") Boolean hasMatch;
  }
  List<Name> search(@Param("datasetKey") int datasetKey,
                    @Param("req") NameSearchRequest filter,
                    @Param("page") Page page
  );

  List<Name> find(@Param("datasetKey") int datasetKey,
                  @Param("name") String name,
                  @Param("rank") Rank rank
  );

  /**
   * Adds extra identifiers to the name
   * @param key name to add to
   * @param identifiers ids to add
   */
  default void addIdentifier(DSID<String> key, List<Identifier> identifiers) {
    if (identifiers != null && !identifiers.isEmpty()) {
      _addIdentifier(key, identifiers.stream().map(Identifier::toString).toList());
    }
  }

  void _addIdentifier(@Param("key") DSID<String> key, @Param("ids") List<String> identifiers);
}
