package life.catalogue.assembly;

import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SectorImport;
import life.catalogue.api.model.SectorSettings;
import life.catalogue.common.lang.InterruptedRuntimeException;
import life.catalogue.dao.SectorSettingsResolver;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.SectorProfileMapper;
import life.catalogue.matching.nidx.NameIndex;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;

/**
 * TEMPORARY, to be removed with XReleaseConfig.baseSourceBareNames once the extended release
 * on the annual base release 2026 is published.
 *
 * Copies the unavailable bare names of the sources of attach and union sectors into a dataset without syncing
 * anything else. A project sync does that as its last step once Setting.UNAVAILABLE_BARE_NAMES is on, but the annual
 * base release was built before, so it has no bare names an extended release could read.
 * See https://github.com/CatalogueOfLife/backend/issues/1604
 */
public class BaseSourceBareNames {

  /**
   * @return all attach and union sectors of the dataset with the settings a sync would use, in the order of their keys
   */
  public static List<Sector> sectors(SqlSessionFactory factory, int datasetKey) {
    try (SqlSession session = factory.openSession(true)) {
      var spm = session.getMapper(SectorProfileMapper.class);
      var sectors = session.getMapper(SectorMapper.class).listByDataset(datasetKey, null, null).stream()
        .filter(s -> s.getMode() != Sector.Mode.MERGE && s.getMode() != Sector.Mode.HIERARCHY)
        .sorted(Comparator.comparing(Sector::getId))
        .toList();
      for (Sector s : sectors) {
        var settings = SectorSettingsResolver.resolve(s, spm.listMatching(s));
        s.setSettings(SectorSettings.of(settings.getSettings()));
      }
      return sectors;
    }
  }

  /**
   * Copies the unavailable bare names of the source of the given sector into the dataset of the sector, as names of
   * that sector. Nothing is copied if another sector of the same source holds such names already, so the first sector
   * of a source owns them as in a project.
   *
   * @param sector one of {@link #sectors(SqlSessionFactory, int)}
   * @return number of bare names created
   */
  public static int copy(SqlSessionFactory factory, NameIndex nameIndex, Sector sector, int user) throws InterruptedException {
    try (var handler = new TreeCopyHandler(sector.getDatasetKey(), new HashMap<>(), factory, nameIndex, user, sector, new SectorImport())) {
      handler.useUnavailableBareNames();
      return handler.copyBareNames(factory);
    } catch (InterruptedRuntimeException e) {
      throw e.asChecked();
    }
  }
}
