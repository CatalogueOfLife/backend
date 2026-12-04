package life.catalogue.db.mapper;

import life.catalogue.api.model.DSID;

import javax.annotation.Nullable;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.cursor.Cursor;

/**
 * The settings of sectors, sector profiles and datasets as the jsonb text stored in postgres, not read into objects,
 * so they can be checked against the current code even when a reader would fail on them. See SettingsCompliance.
 */
public interface SettingsMapper {

  /**
   * All sectors, of releases too.
   */
  Cursor<SettingsRow> processSectors();

  /**
   * All sector profiles, of releases too.
   */
  Cursor<SettingsRow> processProfiles();

  /**
   * All datasets with settings, deleted ones too. The id is the dataset key.
   */
  Cursor<SettingsRow> processDatasets();

  @Nullable
  String sectorSettings(@Param("key") DSID<Integer> key);

  @Nullable
  String profileSettings(@Param("datasetKey") int datasetKey, @Param("id") int id);
}
