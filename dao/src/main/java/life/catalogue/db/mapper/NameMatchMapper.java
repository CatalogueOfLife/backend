package life.catalogue.db.mapper;

import life.catalogue.api.model.DSID;
import life.catalogue.api.model.LabelCount;
import life.catalogue.api.model.NameMatch;
import life.catalogue.db.CopyDataset;
import life.catalogue.db.DatasetProcessable;
import life.catalogue.db.NameProcessable;
import life.catalogue.db.SectorProcessable;

import java.util.Collections;
import java.util.List;

import javax.annotation.Nullable;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.cursor.Cursor;

/**
 * WARNING !!!
 * Only SectorProcessable.deleteBySector is implemented, no other methods of SectorProcessable!!!
 * We also store NameMatches for archived names of a project, as those names belong to the project and have unique ids not used any longer in the project itself.
 * Processing a manage dataset therefore includes the matches of these archived names.
 */
public interface NameMatchMapper extends MatchMapper, CopyDataset, NameProcessable<NameMatch>, DatasetProcessable<NameMatch>, SectorProcessable<Integer> {

  /**
   * @return true if at least one name match for the given dataset & sector exists
   */
  boolean exists(@Param("datasetKey") int datasetKey,
                 @Param("sectorKey") @Nullable Integer sectorKey);

  /**
   * The match of the name a usage carries. {@link #get} is keyed by the name id, which is not the usage id in general:
   * releases only share them with stable name ids.
   * @param key the usage key
   * @return the match of the usage's name, null if the usage does not exist or its name has no match
   */
  @Nullable
  NameMatch getByUsage(@Param("key") DSID<String> key);

  /**
   * Lists all distinct index ids from the name match table.
   */
  Cursor<Integer> processIndexIds(@Param("datasetKey") int datasetKey,
                                  @Param("sectorKey") @Nullable Integer sectorKey);

  @Override
  default Cursor<Integer> processIndexIds(@Param("datasetKey") int datasetKey) {
    return processIndexIds(datasetKey, null);
  }
  @Override
  default List<NameMatch> listByName(@Param("key") DSID<String> key) {
    var m = get(key);
    if (m != null) {
      return List.of(m);
    }
    return Collections.emptyList();
  }

  @Override
  default int deleteByName(@Param("key") DSID<String> key) {
    return delete(key);
  }

  /**
   * Groups all name_match rows pointing at the given names index entry by their rendered
   * "scientificName [authorship]" label, counting occurrences across all datasets.
   * @param indexId the names index (nidx) key to aggregate labels for
   * @return distinct labels with their occurrence count, ordered by count descending
   */
  List<LabelCount> labelCounts(@Param("indexId") int indexId);

  /**
   * Deletes the matches of the names listed in the temporary table _orphan_name, see NameMapper.createOrphanTable.
   * @return number of deleted matches
   */
  int deleteOrphanTableNames(@Param("datasetKey") int datasetKey);

}
