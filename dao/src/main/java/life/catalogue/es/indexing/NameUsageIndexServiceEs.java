package life.catalogue.es.indexing;

import life.catalogue.api.exception.NotFoundException;
import life.catalogue.api.model.DSID;
import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SimpleNameClassification;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.api.search.NameUsageWrapper;
import life.catalogue.common.func.BatchConsumer;
import life.catalogue.common.util.LoggingUtils;
import life.catalogue.concurrent.ExecutorUtils;
import life.catalogue.concurrent.NamedThreadFactory;
import life.catalogue.config.EsConfig;
import life.catalogue.dao.DatasetInfoCache;
import life.catalogue.dao.NameUsageProcessor;
import life.catalogue.db.PgUtils;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.NameUsageWrapperMapper;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.es.EsException;
import life.catalogue.es.EsUtil;
import life.catalogue.es.json.EsModule;
import life.catalogue.matching.TaxGroupAnalyzer;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import org.apache.ibatis.cursor.Cursor;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;

import co.elastic.clients.elasticsearch.ElasticsearchClient;

import static java.util.stream.Collectors.joining;
import static java.util.stream.Collectors.toList;

public class NameUsageIndexServiceEs implements NameUsageIndexService {

  private static final Logger LOG = LoggerFactory.getLogger(NameUsageIndexServiceEs.class);
  private static final int BATCH_SIZE = 1000;
  private final ElasticsearchClient client;
  private final EsConfig esConfig;
  private final SqlSessionFactory factory;
  private final NameUsageProcessor processor;
  private final TaxGroupAnalyzer groupAnalyzer = new TaxGroupAnalyzer();

  public NameUsageIndexServiceEs(ElasticsearchClient client, EsConfig esConfig, File tmpDir, SqlSessionFactory factory) {
    this.client = client;
    this.esConfig = esConfig;
    this.factory = factory;
    this.processor = new NameUsageProcessor(factory, tmpDir);
  }

  @Override
  public Stats indexDataset(int datasetKey) {
    return indexDatasetInternal(datasetKey, true);
  }

  /**
   * Parallelize indexing of several datasets.
   */
  @Override
  public Stats indexDatasets(List<Integer> keys, boolean clearIndex) {
    LOG.info("Index {} datasets", keys.size());
    final Stats total = new Stats();

    final AtomicInteger counter = new AtomicInteger(0);
    final AtomicInteger failed = new AtomicInteger(0);
    ExecutorService exec = Executors.newFixedThreadPool(esConfig.indexingThreads, new NamedThreadFactory("ES-Indexer"));
    for (Integer datasetKey : keys) {
      CompletableFuture.supplyAsync(() -> indexDatasetInternal(datasetKey, clearIndex), exec)
        .whenComplete((st, ex) -> {
          if (ex != null) {
            failed.incrementAndGet();
            LOG.error("Error indexing dataset {}", datasetKey, ex.getCause());
          } else {
            total.add(st);
            LOG.info("Indexed {}/{} dataset {}. Total usages {}", counter.incrementAndGet(), keys.size(), datasetKey, total.usages);
          }
        });
    }
    ExecutorUtils.shutdown(exec);

    LOG.info("Successfully indexed {} datasets, {} failed. Index: {}. Usages: {}. Bare names: {}. Total: {}.",
      counter, failed, esConfig.index.name, total.usages, total.names, total.total());
    return total;
  }

  @Override
  public IndexerBatchConsumer buildDatasetIndexingHandler(int datasetKey) {
    LOG.info("Start indexing dataset {}", datasetKey);
    try {
      LOG.info("Remove dataset {} from index", datasetKey);
      createOrEmptyIndex(datasetKey);

      NameUsageIndexer indexer = new NameUsageIndexer(client, esConfig.index.name);
      return new IndexerBatchConsumer(indexer);

    } catch (IOException e) {
      throw new EsException(e);
    }
  }

  public SqlSessionFactory getFactory() {
    return factory;
  }

  public static class IndexerBatchConsumer extends BatchConsumer<NameUsageWrapper> {
    public final NameUsageIndexer indexer;
    public IndexerBatchConsumer(NameUsageIndexer indexer) {
      super(indexer, BATCH_SIZE);
      this.indexer = indexer;
    }
    @Override
    public void close() {
      super.close();
      EsUtil.refreshIndex(indexer.getEsClient(), indexer.getIndexName());
    }
  }
  private void index(Cursor<NameUsageWrapper> cursor, NameUsageIndexer indexer) throws IOException {
    try (BatchConsumer<NameUsageWrapper> handler = new BatchConsumer<>(indexer, BATCH_SIZE)) {
      PgUtils.consume(
        () -> cursor,
        handler
      );
    }
  }

  private Stats indexDatasetInternal(int datasetKey, boolean clearIndex) {
    try {
      LoggingUtils.setDatasetMDC(datasetKey, getClass());
      Stats stats = new Stats();
      NameUsageIndexer indexer = new NameUsageIndexer(client, esConfig.index.name);
      if (clearIndex) {
        LOG.info("Remove dataset {} from index", datasetKey);
        createOrEmptyIndex(datasetKey);
      }
      try (BatchConsumer<NameUsageWrapper> handler = new BatchConsumer<>(indexer, BATCH_SIZE)) {
        LOG.info("Indexing usages from dataset {}", datasetKey);
        processor.processDataset(datasetKey, handler);
      }
      EsUtil.refreshIndex(client, esConfig.index.name);
      stats.usages = indexer.documentsIndexed();
      indexer.reset();

      try (SqlSession session = factory.openSession()) {
        LOG.info("Indexing bare names from dataset {}", datasetKey);
        NameUsageWrapperMapper mapper = session.getMapper(NameUsageWrapperMapper.class);
        index(mapper.processDatasetBareNames(datasetKey, null), indexer);
      }

      EsUtil.refreshIndex(client, esConfig.index.name);
      stats.names = indexer.documentsIndexed();

      // taxon groups dataset scope
      try (SqlSession session = factory.openSession(true)) {
        var dm = session.getMapper(DatasetMapper.class);
        dm.updateTaxonomicGroupScope(datasetKey, indexer.getTaxGroups());
      }

      LOG.info("Successfully indexed dataset {} into index {}. Usages: {}. Bare names: {}. Total: {}.",
        datasetKey, esConfig.index.name, stats.usages, stats.names, stats.total());
      return stats;

    } catch (IOException e) {
      throw new EsException(e);

    } finally {
      LoggingUtils.removeDatasetMDC();
    }
  }

  @Override
  public int deleteDataset(int datasetKey) {
    try {
      LoggingUtils.setDatasetMDC(datasetKey, getClass());
      LOG.info("Removing dataset {} from index {}", datasetKey, esConfig.index.name);
      int cnt = EsUtil.deleteDataset(client, esConfig.index.name, datasetKey);
      LOG.info("Deleted all {} documents from dataset {} from index {}", cnt, datasetKey, esConfig.index.name);
      EsUtil.refreshIndex(client, esConfig.index.name);
      return cnt;

    } finally {
      LoggingUtils.removeDatasetMDC();
    }
  }

  @Override
  public Stats indexSector(DSID<Integer> sectorKey) {
    Stats stats = new Stats();
    try {
      LoggingUtils.setSectorMDC(sectorKey);
      // every session here is scoped to its own query: indexing the usages of a large sector like Mollusca
      // outlasts the idle-in-transaction timeout of the server, which kills any transaction left open meanwhile, see #1690
      final Sector s;
      try (SqlSession session = factory.openSession(true)) {
        s = session.getMapper(SectorMapper.class).get(sectorKey);
      }
      if (s == null) throw NotFoundException.notFound(Sector.class, sectorKey);

      NameUsageIndexer indexer = new NameUsageIndexer(client, esConfig.index.name);
      deleteSector(s);

      try (BatchConsumer<NameUsageWrapper> handler = new BatchConsumer<>(indexer, BATCH_SIZE)) {
        LOG.info("Indexing usages from sector {}", s.getKey());
        processor.processSector(s, handler);
      }
      stats.usages = indexer.documentsIndexed();
      indexer.reset();

      // the cursor needs autocommit off to stream
      try (SqlSession session = factory.openSession()) {
        LOG.info("Indexing bare names from sector {}", s.getKey());
        NameUsageWrapperMapper mapper = session.getMapper(NameUsageWrapperMapper.class);
        index(mapper.processDatasetBareNames(s.getDatasetKey(), s.getId()), indexer);
      }

      EsUtil.refreshIndex(client, esConfig.index.name);
      stats.names = indexer.documentsIndexed();

      LOG.info("Successfully indexed sector {}. Index: {}. Usages: {}. Bare names: {}. Total: {}.",
        sectorKey, esConfig.index.name, stats.usages, stats.names, stats.total());
      return stats;

    } catch (IOException e) {
      throw new EsException(e);

    } finally {
      LoggingUtils.removeSectorMDC();
    }
  }

  @Override
  public void deleteSector(DSID<Integer> sectorKey) {
    try {
      LoggingUtils.setSectorMDC(sectorKey);
      int cnt = EsUtil.deleteSector(client, esConfig.index.name, sectorKey);
      LOG.info("Deleted all {} documents from sector {} from index {}", cnt, sectorKey, esConfig.index.name);
      EsUtil.refreshIndex(client, esConfig.index.name);

    } finally {
      LoggingUtils.removeSectorMDC();
    }
  }

  @Override
  public int deleteBareNames(int datasetKey, Collection<NomStatus> keepStatus) {
    try {
      LoggingUtils.setDatasetMDC(datasetKey);
      int cnt = EsUtil.deleteBareNames(client, esConfig.index.name, datasetKey, keepStatus);
      LOG.info("Deleted {} bare name documents from dataset {} from index {}", cnt, datasetKey, esConfig.index.name);
      EsUtil.refreshIndex(client, esConfig.index.name);
      return cnt;
    } finally {
      LoggingUtils.removeDatasetMDC();
    }
  }

  @Override
  public void deleteSubtree(DSID<String> root, boolean keepRoot) {
    int cnt = EsUtil.deleteSubtree(client, esConfig.index.name, root, keepRoot);
    LOG.info("Deleted {} documents for entire subtree of root taxon {} from index {}", cnt, root, esConfig.index.name);
    EsUtil.refreshIndex(client, esConfig.index.name);
  }

  @Override
  public void delete(DSID<String> usageId) {
    if (usageId != null) {
      LOG.debug("Delete usage {} from dataset {}", usageId.getId(), usageId.getDatasetKey());
      EsUtil.deleteNameUsages(client, esConfig.index.name, usageId.getDatasetKey(), List.of(usageId.getId()));
      EsUtil.refreshIndex(client, esConfig.index.name);
    }
  }

  @Override
  public void update(int datasetKey, Collection<String> usageIds) {
    if (!usageIds.isEmpty()) {
      String first = usageIds.iterator().next();
      LOG.info("Syncing {} taxa from dataset {}. First id: {}", usageIds.size(), datasetKey, first);
      int deleted = EsUtil.deleteNameUsages(client, esConfig.index.name, datasetKey, usageIds);
      int inserted = indexNameUsages(datasetKey, usageIds);
      EsUtil.refreshIndex(client, esConfig.index.name);
      LOG.info("Finished syncing {} taxa (first id: {}) from dataset {}. Deleted: {}. Inserted: {}.",
          usageIds.size(),
          first,
          datasetKey,
          deleted,
          inserted);
    }
  }

  @Override
  public int add(List<NameUsageWrapper> usages) {
    if (!usages.isEmpty()) {
      NameUsageWrapper first = usages.iterator().next();
      LOG.info("Adding {} usages. First: {}", usages.size(), first.getUsage());
      NameUsageIndexer indexer = new NameUsageIndexer(client, esConfig.index.name);
      indexer.accept(usages);
      return indexer.documentsIndexed();
    }
    return 0;
  }

  @Override
  public String updateClassification(int datasetKey, String rootTaxonId) {
    final SimpleNameClassification root;
    try (SqlSession session = factory.openSession()) {
      root = session.getMapper(NameUsageWrapperMapper.class).classification(datasetKey, rootTaxonId);
    }
    if (root == null || root.getClassification() == null) {
      LOG.warn("Cannot update classifications below unknown usage {} of dataset {}", rootTaxonId, datasetKey);
      return null;
    }
    // send the new classification in exactly the shape the indexer would have written it,
    // ranks as ordinals and labels dropped, so spliced entries match indexed ones
    List<Map<String, Object>> classification = EsModule.contentMapper()
      .convertValue(root.getClassification(), new TypeReference<List<Map<String, Object>>>() {});
    String task = EsUtil.updateClassification(client, esConfig.index.name, DSID.of(datasetKey, rootTaxonId), classification);
    LOG.info("Updating classifications below {} of dataset {} in ES task {}", rootTaxonId, datasetKey, task);
    return task;
  }

  @Override
  public int createEmptyIndex() {
    try {
      EsUtil.deleteIndex(client, esConfig.index.name);
      return EsUtil.createIndex(client, esConfig.index);
    } catch (IOException e) {
      throw new EsException(e);
    }
  }

  @Override
  public Stats indexAll(int ... excludedDatasetKeys) {
    createEmptyIndex();

    final List<Integer> keys;
    try (SqlSession session = factory.openSession(true)) {
      keys = session.getMapper(DatasetMapper.class).keys(false);
      int allDatasets = keys.size();
      if (excludedDatasetKeys != null) {
        for (Integer dk : excludedDatasetKeys) {
          keys.remove(dk);
        }
      }
      LOG.info("Index {} datasets out of all {} datasets", keys.size(), allDatasets);
    }
    return indexDatasets(keys, false);
  }

  private void createOrEmptyIndex(int datasetKey) throws IOException {
    if (EsUtil.indexExists(client, esConfig.index.name)) {
      EsUtil.deleteDataset(client, esConfig.index.name, datasetKey);
      EsUtil.refreshIndex(client, esConfig.index.name);
    } else {
      EsUtil.createIndex(client, esConfig.index);
    }
  }

  /*
   * Indexes documents but does not refresh the index! Must be done by caller.
   */
  private int indexNameUsages(int datasetKey, Collection<String> usageIds) {
    NameUsageIndexer indexer = new NameUsageIndexer(client, esConfig.index.name);
    var usages = buildNameUsageWrappers(datasetKey, usageIds);
    if (usages.isEmpty()) {
      LOG.warn("None of the provided name usage IDs found in dataset {}: {}.", datasetKey, usageIds.stream().collect(joining(", ")));
      return 0;
    }
    if (usages.size() != usageIds.size()) {
      List<String> ids = new ArrayList<>(usageIds);
      ids.removeAll(usages.stream().map(nuw -> nuw.getUsage().getId()).collect(toList()));
      LOG.warn("Some usage IDs not found in dataset {}: {}", datasetKey, ids.stream().collect(joining(", ")));
    }
    indexer.accept(usages);
    return indexer.documentsIndexed();
  }

  public List<NameUsageWrapper> buildNameUsageWrappers(int datasetKey, Collection<String> usageIds) {
    try (SqlSession session = factory.openSession()) {
      NameUsageWrapperMapper mapper = session.getMapper(NameUsageWrapperMapper.class);
      var dm = session.getMapper(DatasetMapper.class);
      var sm = session.getMapper(SectorMapper.class);

      final LoadingCache<Integer, NameUsageProcessor.SectorProps> sectors = Caffeine.newBuilder()
        .maximumSize(1000)
        .build(id -> loadSectorProp(datasetKey, id, sm, dm));

      // the following code populates individual name usage wrappers
      // Important! This always needs to match the logic for the bulk dataset/sector handling in NameUsageProcessor.processTree !!!
      final boolean isProjectOrRelease = DatasetInfoCache.CACHE.info(datasetKey).origin.isProjectOrRelease();
      List<NameUsageWrapper> usages = usageIds.stream()
        .map(id -> {
          // this already contains the classification, issues, decisions & secondary sources
          var nuw = mapper.get(datasetKey, isProjectOrRelease, id);
          if (nuw != null) {
            if (nuw.getUsage().getSectorKey() != null) {
              NameUsageProcessor.addUsageSectorData(nuw, sectors.get(nuw.getUsage().getSectorKey()));
            }
            if (nuw.getUsage().getName() != null && nuw.getUsage().getName().getSectorKey() != null) {
              NameUsageProcessor.addNameSectorData(nuw, sectors.get(nuw.getUsage().getName().getSectorKey()));
            }
            // group
            nuw.setGroup(groupAnalyzer.analyze(nuw.getUsage().toSimpleNameLink(), nuw.getClassification()));
          }
          return nuw;
        })
        .filter(Objects::nonNull)
        .collect(Collectors.toList());
      return usages;
    }
  }
  private NameUsageProcessor.SectorProps loadSectorProp(int datasetKey, Integer sectorKey, SectorMapper sm, DatasetMapper dm) {
    return new NameUsageProcessor.SectorProps(sm.get(DSID.of(datasetKey, sectorKey)), dm);
  }
}
