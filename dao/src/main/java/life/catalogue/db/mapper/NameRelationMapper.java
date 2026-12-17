package life.catalogue.db.mapper;

import life.catalogue.api.model.DSID;
import life.catalogue.api.model.NameRelation;
import life.catalogue.api.model.NameUsageRelation;
import life.catalogue.api.vocab.NomRelType;
import life.catalogue.db.*;
import life.catalogue.db.NameBatchable;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import javax.annotation.Nullable;

import org.apache.ibatis.annotations.Param;

public interface NameRelationMapper extends Create<NameRelation>,
  DatasetProcessable<NameRelation>, SectorProcessable<NameRelation>, NameProcessable<NameRelation>,
  NameBatchable<NameRelation>, CopyDataset {
  
  /**
   * Returns the list of name relations for a single name on the other side of the relation (relatedNameId).
   */
  List<NameRelation> listByRelatedName(@Param("key") DSID<String> key);

  /**
   * Returns the list of name relations for a single name, including usage ids.
   */
  List<NameUsageRelation> listUsageRelByName(@Param("key") DSID<String> key);
  /**
   * Returns the list of name relations for a single name on the other side of the relation (relatedNameId),
   * including usages ids.
   */
  List<NameUsageRelation> listUsageRelByRelatedName(@Param("key") DSID<String> key);

  /**
   * Returns the list of related names of a given type for a single name on the nameId side of the relation only.
   */
  List<NameRelation> listByType(@Param("key") DSID<String> key, @Param("type") NomRelType type);

  /**
   * Lists the ids of all usages whose name is related by one of the given types to a name
   * whose usages share no accepted taxon with them. Misapplied names are ignored, and so are names whose accepted taxa
   * are nested, one an ancestor of the other: autonyms, nominotypical subgenera and coordinate family-group names share
   * their type with a name of another rank.
   */
  List<String> listUsageIDsOutsideHomotypicSynonymy(@Param("datasetKey") int datasetKey, @Param("types") Set<NomRelType> types);

  /**
   * Returns the unique list of ids from all related names within the same dataset that are (transitively) connected by relations of the given types.
   * The starting key is excluded from the result.
   *
   * Because of potential db overload by recursions this is limited to a max transitive path depth of 25 - more than enough
   * for any real nomenclatural situations.
   *
   * @param key the name id to start our from
   */
  List<String> listRelatedNameIDs(@Param("key") DSID<String> key, @Param("types") Set<NomRelType> types);

  /**
   * @return true if the dataset has any records at all
   */
  boolean entityExists(@Param("datasetKey") int datasetKey);

  boolean exists(@Param("datasetKey") int datasetKey, @Param("from") String from, @Param("to") String to, @Param("type") NomRelType type);

  /**
   * Lists all relations of a dataset that share their two names with another relation, in either direction,
   * all spelling corrections and all relations of a name to itself.
   */
  List<NameRelation> listConflictCandidates(@Param("datasetKey") int datasetKey);

  /**
   * Lists the basionym relations of all names of a dataset that have basionym relations to more than one other name.
   * Relations of a name to itself are left out.
   */
  List<NameRelation> listMultipleBasionyms(@Param("datasetKey") int datasetKey);

  /**
   * Deletes a single name relation.
   * @return number of deleted name relations
   */
  int delete(@Param("key") DSID<Integer> key);

  /**
   * Deletes all name relations that have no or broken links to a name or related name.
   * @param datasetKey the datasetKey to restrict the deletion to
   * @param before optional timestamp to restrict deletions to orphans before the given time
   * @return number of deleted name relations
   */
  int deleteOrphans(@Param("datasetKey") int datasetKey, @Param("before") @Nullable LocalDateTime before);

  /**
   * Deletes all relations from or to the names listed in the temporary table _orphan_name,
   * see NameMapper.createOrphanTable.
   * @return number of deleted name relations
   */
  int deleteOrphanTableNames(@Param("datasetKey") int datasetKey);
}
