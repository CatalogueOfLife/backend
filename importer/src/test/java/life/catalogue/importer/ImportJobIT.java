package life.catalogue.importer;

import life.catalogue.TestConfigs;
import life.catalogue.TestUtils;
import life.catalogue.api.model.DatasetImport;
import life.catalogue.api.model.DatasetWithSettings;
import life.catalogue.api.vocab.*;
import life.catalogue.common.io.DownloadUtil;
import life.catalogue.dao.*;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.img.ImageServiceFS;
import life.catalogue.img.ThumborConfig;
import life.catalogue.img.ThumborService;
import life.catalogue.importer.store.ImportStoreFactory;
import life.catalogue.junit.PgSetupRule;
import life.catalogue.junit.SqlSessionFactoryRule;
import life.catalogue.junit.TestDataRule;
import life.catalogue.junit.TreeRepoRule;
import life.catalogue.matching.nidx.NameIndexFactory;

import java.net.URI;

import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.ibatis.session.SqlSession;
import org.junit.*;
import org.junit.runner.RunWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.MockitoJUnitRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import jakarta.validation.Validator;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Integration test for imports with an embedded nginx serving external dataset archives.
 * This allows to verify MD5 hashes, unmodified archives, last symlinks and forced imports.
 */
@RunWith(MockitoJUnitRunner.class)
public class ImportJobIT {
  private static final Logger LOG = LoggerFactory.getLogger(ImportJobIT.class);
  private static final URI CALLBACK = URI.create("http://localhost:1/import-done");

  CloseableHttpClient hc;
  DatasetImportDao diDao;
  @Mock
  Validator validator;

  @ClassRule
  public static NginxRule nginxRule = new NginxRule();

  @ClassRule
  public static PgSetupRule pgSetupRule = new PgSetupRule();

  @Rule
  public TestDataRule testDataRule = TestDataRule.empty();

  @Rule
  public final TreeRepoRule treeRepoRule = new TreeRepoRule();

  private TestConfigs cfg;
  private ImportJob job;
  private DatasetWithSettings d;
  private NameUsageIndexService indexService;
  private SectorDao sDao;
  private DecisionDao dDao;
  private DatasetDao datasetDao;
  private ImportStoreFactory importStoreFactory;


  @Before
  public void init() throws Exception {
    cfg = TestConfigs.build();
    cfg.removeCfgDirs();
    hc = HttpClients.createDefault();
    importStoreFactory = new ImportStoreFactory(cfg.normalizer);
    diDao = new DatasetImportDao(SqlSessionFactoryRule.getSqlSessionFactory(), treeRepoRule.getRepo());
    indexService = NameUsageIndexService.passThru();
    NameDao nDao = new NameDao(SqlSessionFactoryRule.getSqlSessionFactory(), indexService, NameIndexFactory.passThru(), validator);
    TaxonDao tDao = new TaxonDao(SqlSessionFactoryRule.getSqlSessionFactory(), nDao, null, new ThumborService(new ThumborConfig()), indexService, null, validator);
    sDao = new SectorDao(SqlSessionFactoryRule.getSqlSessionFactory(), indexService, tDao, validator);
    dDao = new DecisionDao(SqlSessionFactoryRule.getSqlSessionFactory(), NameUsageIndexService.passThru(), validator);
    datasetDao = new DatasetDao(SqlSessionFactoryRule.getSqlSessionFactory(), null,diDao, validator, TestUtils.mockedBroker());
    LOG.warn("Test initialized");
  }

  @After
  public void shutdown() throws Exception {
    LOG.warn("Shutting down test");
    hc.close();
  }

  private void setupAndRun(DataFormat format, URI archive){
    createDataset(format, archive);
    run(false);
  }

  private void createDataset(DataFormat format, URI archive){
    d = new DatasetWithSettings();
    d.setType(DatasetType.OTHER);
    d.setOrigin(DatasetOrigin.EXTERNAL);
    d.setCreatedBy(TestDataRule.TEST_USER.getKey());
    d.setModifiedBy(TestDataRule.TEST_USER.getKey());
    d.setTitle("Test import");
    d.setDataFormat(format);
    d.setDataAccess(archive);
    try(SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession()){
      session.getMapper(DatasetMapper.class).createAll(d);
      session.commit();
    }
  }

  private void run (boolean force) {
    run(force, null);
    if (job.getStatus() != JobStatus.FINISHED) {
      LOG.error("Failed", job.getError());
      fail("Import Error");
    }
  }

  private void run (boolean force, ImportCallbackNotifier notifier) {
    ImportRequest req = ImportRequest.external(d.getKey(), Users.TESTER, force);
    if (notifier != null) {
      req.callback = CALLBACK;
    }
    job = new ImportJob(req, d, cfg.importer, cfg.normalizer, cfg.doi, new DownloadUtil(hc), SqlSessionFactoryRule.getSqlSessionFactory(), importStoreFactory,
      NameIndexFactory.passThru(), validator, null,
      indexService, new ImageServiceFS(cfg.img, null), diDao, datasetDao, sDao, dDao, TestUtils.mockedBroker(),
      null, null, null, null, notifier);
    job.run();
  }

  private DatasetImport captureCallback(ImportCallbackNotifier notifier) {
    var captor = ArgumentCaptor.forClass(DatasetImport.class);
    verify(notifier).notifyCallback(eq(CALLBACK), captor.capture());
    return captor.getValue();
  }

  /**
   * The status, step and error of an import live on the job record, not on dataset_import.
   * The in memory DatasetImport is created as WAITING and never learns the terminal state,
   * so it has to be stamped before it is handed to the completion callback.
   * https://github.com/CatalogueOfLife/backend/issues/1552
   */
  @Test
  public void callbackReportsFinalState() {
    var notifier = mock(ImportCallbackNotifier.class);
    createDataset(DataFormat.DWCA, nginxRule.getArchive(DataFormat.DWCA));
    run(false, notifier);

    var di = captureCallback(notifier);
    assertEquals(JobStatus.FINISHED, di.getStatus());
    assertNull(di.getStep());
    assertNull(di.getError());
    assertEquals(1, (int) di.getAttempt());
    assertEquals(d.getKey(), di.getDatasetKey());
  }

  /**
   * A failed import must report its failure, the step it died at and the error to the callback.
   */
  @Test
  public void callbackReportsFailure() throws Exception {
    var notifier = mock(ImportCallbackNotifier.class);
    createDataset(DataFormat.DWCA, nginxRule.getBaseUrl().toURI().resolve("missing.zip"));
    run(false, notifier);
    assertEquals(JobStatus.FAILED, job.getStatus());

    var di = captureCallback(notifier);
    assertEquals(JobStatus.FAILED, di.getStatus());
    assertEquals(ImportState.DOWNLOADING.name().toLowerCase(), di.getStep());
    assertNotNull(di.getError());
  }

  /**
   * An import cancelled right after it started, before it created its attempt, still notifies its callback.
   * The cancel interrupts the job thread, which the job sees when it checks for a cancel at the start of execute.
   * That reported nothing at all, as there was no DatasetImport yet, and left the client waiting for good:
   * ImportManagerTest.cancelledUploadCallback failed whenever its cancel landed in that window.
   */
  @Test
  public void callbackForCancelBeforeAttempt() {
    var notifier = mock(ImportCallbackNotifier.class);
    createDataset(DataFormat.DWCA, nginxRule.getArchive(DataFormat.DWCA));
    Thread.currentThread().interrupt();
    try {
      run(false, notifier);
    } finally {
      // clear the flag in case the job never looked at it
      Thread.interrupted();
    }
    assertEquals(JobStatus.CANCELED, job.getStatus());

    var di = captureCallback(notifier);
    assertEquals(JobStatus.CANCELED, di.getStatus());
    assertEquals(d.getKey(), di.getDatasetKey());
    assertEquals(job.getKey(), di.getJobKey());
    // no attempt was created, like for an import cancelled while queued
    assertEquals(0, (int) di.getAttempt());
  }

  /**
   * The metrics computed at the end of a successful import have to reach the dataset_import row.
   * The only thing that persisted them was the final updateState(FINISHED); once that was dropped
   * the row kept the empty metrics written by updateState(ANALYZING) and never got a finished date.
   */
  @Test
  public void metricsArePersisted() {
    setupAndRun(DataFormat.DWCA, nginxRule.getArchive(DataFormat.DWCA));

    var imp = diDao.getLast(d.getKey());
    assertNotNull("import has no finished date", imp.getFinished());
    assertNotNull("no names counted", imp.getNameCount());
    assertTrue("no names counted", imp.getNameCount() > 0);
    assertTrue("no usages counted", imp.getUsagesCount() > 0);
    assertFalse("no names by rank", imp.getNamesByRankCount().isEmpty());
    assertNotNull("no verbatim records counted", imp.getVerbatimCount());
    assertTrue("no verbatim records counted", imp.getVerbatimCount() > 0);
    assertTrue("no classification depth", imp.getMaxClassificationDepth() > 0);
  }

  /**
   * A data format configured in the dataset settings skips the format detection, but the import still has to record it:
   * GBIF registration and the format filter of the import search read it from the dataset_import row.
   */
  @Test
  public void configuredFormatIsRecorded() {
    setupAndRun(DataFormat.DWCA, nginxRule.getArchive(DataFormat.DWCA));
    assertEquals(DataFormat.DWCA, diDao.getLast(d.getKey()).getFormat());
  }

  /**
   * The job carries the attempt it produced, so the jobs API can point a running or failed import at
   * its metrics without joining anything - the live queue is rendered from memory. An unchanged import
   * deletes the dataset_import row it just created, so it must report no attempt at all.
   */
  @Test
  public void jobRecordsItsAttempt() {
    setupAndRun(DataFormat.DWCA, nginxRule.getArchive(DataFormat.DWCA));
    assertEquals((Integer) 1, job.attempt());

    run(false); // unchanged source, the attempt it created was deleted again
    assertNull(job.attempt());
    assertEquals("unchanged", job.getStep());

    run(true); // forced, so a real attempt #2
    assertEquals((Integer) 2, job.attempt());
  }

  /**
   * An import deletes the previous data before it inserts the new one. If it then fails or gets cancelled the dataset has
   * only some of its records left. The next import repairs that, even though the source has not changed since the last
   * successful one.
   */
  @Test
  public void unchangedAfterFailedImport() {
    setupAndRun(DataFormat.DWCA, nginxRule.getArchive(DataFormat.DWCA));
    final int usages = countUsages();
    assertTrue(usages > 0);

    // a failed download does not touch the data, so there is nothing to repair
    var url = d.getDataAccess();
    d.setDataAccess(URI.create(nginxRule.getBaseUrl() + "/missing.zip"));
    run(false, null);
    assertEquals(JobStatus.FAILED, job.getStatus());
    d.setDataAccess(url);
    run(false);
    assertEquals("unchanged", job.getStep());
    assertEquals(usages, countUsages());

    // elasticsearch cannot be reached, which the import only notices once it has deleted the previous data
    indexService = mock(NameUsageIndexService.class);
    when(indexService.buildDatasetIndexingHandler(anyInt())).thenThrow(new IllegalStateException("Connection refused"));
    run(true, null);
    assertEquals(JobStatus.FAILED, job.getStatus());
    assertEquals(0, countUsages());

    indexService = NameUsageIndexService.passThru();
    run(false);
    assertNotEquals("unchanged", job.getStep());
    assertEquals(usages, countUsages());
    int attempt = job.attempt();
    assertEquals(attempt, (int) datasetDao.get(d.getKey()).getAttempt());

    // all good again
    d.getDataset().setAttempt(attempt);
    run(false);
    assertEquals("unchanged", job.getStep());
    assertEquals(usages, countUsages());
  }

  private int countUsages() {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession()) {
      return session.getMapper(NameUsageMapper.class).count(d.getKey());
    }
  }

  @Test
  public void plaziUnchanged() {
    URI uri = nginxRule.getArchive(DataFormat.DWCA);
    setupAndRun(DataFormat.DWCA, uri);
    verifyLatest(1);

    run(false);
    verifyLatest(1);

    run(false);
    verifyLatest(1);

    run(true); // this creates a new import #2
    verifyLatest(2);

    run(false);
    verifyLatest(2);

    // try another archive with different md5
    d.setDataFormat(DataFormat.COLDP);
    d.setDataAccess(nginxRule.getArchive(DataFormat.COLDP));
    try(SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)){
      session.getMapper(DatasetMapper.class).updateSettings(d.getKey(), d.getSettings(), Users.TESTER);
    }
    run(false);
    verifyLatest(3);

    run(false);
    verifyLatest(3);

    run(false);
    verifyLatest(3);
  }

  private void verifyLatest(int attempt) {
    var dataset = datasetDao.get(d.getKey());
    assertEquals(attempt, (int) dataset.getAttempt());
    var imp = diDao.getLast(d.getKey());
    assertEquals((int) dataset.getAttempt(), imp.getAttempt());
    // no joined job status as the job runs standalone here without persistence - the live status is checked in run()

    var archive = cfg.normalizer.archive(d.getKey(), attempt);
    assertTrue(archive.exists());

    var archiveNext = cfg.normalizer.archive(d.getKey(), attempt+1);
    assertFalse(archiveNext.exists());
  }
}