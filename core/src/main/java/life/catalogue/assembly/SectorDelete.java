package life.catalogue.assembly;

import life.catalogue.api.model.BareName;
import life.catalogue.api.model.DSID;
import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SimpleName;
import life.catalogue.api.model.TreeTraversalParameter;
import life.catalogue.api.vocab.ImportState;
import life.catalogue.dao.SectorDao;
import life.catalogue.dao.SectorImportDao;
import life.catalogue.db.SectorProcessable;
import life.catalogue.db.TempNameUsageRelated;
import life.catalogue.db.mapper.NameMapper;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.VerbatimSourceMapper;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.event.EventBroker;

import org.gbif.nameparser.api.Rank;

import java.io.IOException;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import javax.annotation.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deletes a sector but keeps its imports so we can still show historical releases properly which access the sync history of projects.
 * File based metrics are removed, i.e. the names files for each sync.
 *
 * A sector deletion keeps synced data of rank genus or above by default!
 * Names and taxa of rank genus or above are kept, but the sectorKey is removed from all entities that previously belonged to the deleted sector.
 * At the same time all verbatim source records and other associated data like vernacular names are entirely removed.
 */
public class SectorDelete extends SectorRunnable {
  private static final Logger LOG = LoggerFactory.getLogger(SectorDelete.class);
  private Rank cutoffRank = Rank.GENUS;

  SectorDelete(DSID<Integer> sectorKey, SqlSessionFactory factory, NameUsageIndexService indexService, SectorDao dao, SectorImportDao sid, EventBroker bus,
               @Nullable SyncCounter counter, int user) throws IllegalArgumentException {
    super(sectorKey, false, factory, indexService, dao, sid, bus, counter, false, user);
  }

  @Override
  void doWork() {
    setStep(ImportState.DELETING);
    deleteSector(sectorKey);
  }

  @Override
  void doMetrics() throws Exception {
    // we don't remove any sector sync metric anymore to avoid previous releases to be broken
    // see https://github.com/CatalogueOfLife/backend/issues/986

    // but we can still remove the sector name files for the diffs
    try {
      sid.deleteFiles(sectorKey);
    } catch (IOException e) {
      LOG.error("Failed to delete metrics files for sector {}", sectorKey, e);
    }
  }

  @Override
  void updateSearchIndex() throws Exception {
    indexService.deleteSector(sectorKey);
    LOG.info("Removed sector {} from search index", sectorKey);
  }

  private void deleteSector(DSID<Integer> sectorKey) {
    try (SqlSession session = factory.openSession(false)) {
      Sector s = session.getMapper(SectorMapper.class).get(sectorKey);
      if (s == null) {
        throw new IllegalArgumentException("Sector "+sectorKey+" does not exist");
      }
      NameUsageMapper um = session.getMapper(NameUsageMapper.class);
      VerbatimSourceMapper vsm = session.getMapper(VerbatimSourceMapper.class);

      // create a temp table that holds usage and name ids to be deleted - we need to be flexible keeping some
      // temp tables will be visible only to this session and removed by postgres once the session is closed
      LOG.info("Create temporary deletion table for sector {}", sectorKey);
      um.createTempTable();
      // add all synonyms from the sector to the temp table
      um.addSectorSynonymsToTemp(sectorKey);
      // add all accepted usages below genus from the sector to the temp table
      um.addSectorBelowRankToTemp(sectorKey, cutoffRank);
      // index temp table
      um.indexTempTable();
      // remove other and unranked usages from the temp table if they are in the higher classification
      removeHigherUnranked(sectorKey, session);

      // delete usages, names and related records that are listed in the temp table
      LOG.info("Delete records using temporary deletion table for sector {}", sectorKey);
      for (Class<? extends TempNameUsageRelated> mc : TempNameUsageRelated.MAPPERS) {
        TempNameUsageRelated m = session.getMapper(mc);
        int count = m.deleteByTemp(sectorKey.getDatasetKey());
        String type = m.getClass().getSimpleName().replace("Mapper", "");
        LOG.info("Deleted {} {} records from sector {}", count, type, sectorKey);
      }
      // the commit removes the temp table!!!
      session.commit();

      // TODO: remove refs and name rels

      // the unavailable bare names of the sector go with it. Without their sector they would be plain orphans
      // that keep another sector of the same source from copying them again
      int bare = session.getMapper(NameMapper.class).deleteSectorBareNames(sectorKey, BareName.UNAVAILABLE_STATUS);
      LOG.info("Deleted {} unavailable bare names from sector {}", bare, sectorKey);

      // remove sector from all entities left
      SectorProcessable.MAPPERS.forEach(mc -> {
        int count;
        SectorProcessable<?> m = session.getMapper(mc);
        if (mc.equals(VerbatimSourceMapper.class)) {
          count = m.deleteBySector(sectorKey);
          LOG.info("Deleted {} verbatim sources for sector {}", count, sectorKey);
        } else {
          count = m.removeSectorKey(sectorKey);
          String type = mc.getSimpleName().replace("Mapper", "");
          LOG.info("Removed sector key {} from {} {} records", sectorKey, count, type);
        }
      });

      // remove sector itself
      session.getMapper(SectorMapper.class).delete(sectorKey);
      session.commit();

      LOG.info("Deleted sector {}, keeping usages above {} level", sectorKey, cutoffRank);
    }
  }

  private void removeHigherUnranked(DSID<Integer> sectorKey, SqlSession session) {
    int counter = 0;
    List<String> nids = session.getMapper(NameMapper.class).unrankedRankNameIds(sectorKey.getDatasetKey(), sectorKey.getId());
    LOG.debug("Found {} unranked names. Check their usages next", nids.size());
    // if we have unranked names, filter out the ones that have children of ranks above or equals to GENUS
    // we iterate over children as we rarely even get unranked usages
    if (nids != null && !nids.isEmpty()) {
      NameUsageMapper um = session.getMapper(NameUsageMapper.class);
      for (String nid : nids) {
        usageLoop:
        for (String uid : um.listUsageIDsByNameID(sector.getDatasetKey(), nid)){
          TreeTraversalParameter ttp = TreeTraversalParameter.dataset(sector.getDatasetKey());
          ttp.setTaxonID(uid);
          ttp.setLowestRank(cutoffRank);
          ttp.setSynonyms(false);
          try (var cursor = um.processTreeSimple(ttp)) {
            for (SimpleName sn : cursor) {
              if (sn.getRank().higherOrEqualsTo(cutoffRank)) {
                um.removeFromTemp(nid);
                counter++;
                break usageLoop;
              }
            }
          } catch (IOException e) {
            throw new RuntimeException(e);
          }
        }
      }
    }
    LOG.info("Found {} unranked usages above genus from sector {} that we will keep", counter, sectorKey);
  }

}
