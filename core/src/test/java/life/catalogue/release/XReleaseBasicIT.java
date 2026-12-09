package life.catalogue.release;

import life.catalogue.TestConfigs;
import life.catalogue.TestUtils;
import life.catalogue.api.model.DSID;
import life.catalogue.api.model.Page;
import life.catalogue.api.model.Sector;
import life.catalogue.api.vocab.*;
import life.catalogue.assembly.SectorSyncIT;
import life.catalogue.assembly.TreeMergeHandler;
import life.catalogue.assembly.SyncFactoryRule;
import life.catalogue.concurrent.DatasetLock;
import life.catalogue.concurrent.EmailNotificationTemplateTest;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.config.MatchingConfig;
import life.catalogue.dao.DatasetDao;
import life.catalogue.dao.DatasetExportDao;
import life.catalogue.dao.DatasetImportDao;
import life.catalogue.dao.ReferenceDao;
import life.catalogue.db.mapper.DatasetImportMapper;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.DatasetSourceContributionMapper;
import life.catalogue.db.mapper.NameMapper;
import life.catalogue.db.mapper.NameMatchMapper;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.VerbatimSourceMapper;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.event.EventBroker;
import life.catalogue.exporter.ExportManager;
import life.catalogue.img.ImageService;
import life.catalogue.junit.*;
import life.catalogue.matching.UsageMatcherFactory;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.Rank;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.apache.ibatis.session.SqlSession;
import org.junit.*;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;
import org.mockito.Mock;

import jakarta.validation.Validation;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

public class XReleaseBasicIT {

  public final static TestDataRule.TestData XRELEASE_DATA = new TestDataRule.TestData("xrelease", 13,
    Map.of(
      "sector", Map.of("created_by", 100, "modified_by", 100),
      "name", Map.of("type", NameType.SCIENTIFIC)
    ), null, false);
  final int projectKey = Datasets.COL;


  @ClassRule
  public final static PgSetupRule pg = new PgSetupRule();

  IdProvider provider;
  final NameMatchingRule matchingRule = new NameMatchingRule();
  final SyncFactoryRule syncFactoryRule = new SyncFactoryRule();
  ProjectCopyFactory projectCopyFactory;
  private TestConfigs cfg;
  @Mock
  JobExecutor jobExecutor;

  @Rule
  public final TestRule chain = RuleChain
    .outerRule(new TestDataRule(XRELEASE_DATA))
    .around(new ArchivingRule())
    .around(matchingRule)
    .around(syncFactoryRule);


  @Before
  public void init() throws IOException {
    cfg = TestConfigs.build();
    cfg.apiURI = null;
    cfg.clbURI = URI.create("https://www.dev.checklistbank.org");

    var factory = SqlSessionFactoryRule.getSqlSessionFactory();
    provider = new IdProvider(projectKey, projectKey, DatasetOrigin.XRELEASE,1, -1, cfg.release, cfg.projectRelease, factory);

    EventBroker bus = TestUtils.mockedBroker();
    DatasetExportDao exDao = mock(DatasetExportDao.class);
    ReferenceDao rdao = mock(ReferenceDao.class);
    var validator = Validation.buildDefaultValidatorFactory().getValidator();
    var nuIdxService = NameUsageIndexService.passThru();
    var imgService = ImageService.passThru();
    var diDao = new DatasetImportDao(factory, TreeRepoRule.getRepo());
    var dDao = new DatasetDao(factory, cfg.normalizer, cfg.release, cfg.gbif, cfg.doi, null, imgService, diDao, exDao, nuIdxService, null, bus, validator);
    var matcherFactory = new UsageMatcherFactory(new MatchingConfig(), NameMatchingRule.getIndex(), SqlSessionFactoryRule.getSqlSessionFactory(), jobExecutor);
    projectCopyFactory = new ProjectCopyFactory(null, NameMatchingRule.getIndex(), SyncFactoryRule.getFactory(), matcherFactory,
      syncFactoryRule.getDiDao(), dDao, syncFactoryRule.getSiDao(), rdao, syncFactoryRule.getnDao(), syncFactoryRule.getSdao(),
      nuIdxService, imgService, factory, validator,
      cfg.release, cfg.apiURI, cfg.clbURI, null
    );
  }

  @After
  public void destroy() {
    org.apache.commons.io.FileUtils.deleteQuietly(cfg.release.reportDir);
  }


  @Test
  public void release() throws Exception {
    var xrel = projectCopyFactory.buildExtendedRelease(13, Users.TESTER);
    var cfg = new ProjectReleaseConfig();
    cfg.metadata.alias = "COL{date,yy}";
    cfg.metadata.description = "The XR addresses {mergeSources} gaps of the base release with {metrics.mergedUsagesCount} merged names, "
      + "{metrics.taxaByRankCount.species} species and {metrics.namesByTypeCount.identifier} BINs.";
    cfg.metadata.confidence=5;
    cfg.stableNameIds = true;
    xrel.setPrCfg(cfg);
    xrel.run();
    assertEquals(xrel.getFailedSyncs()+" failed syncs",0, xrel.getFailedSyncs());

    assertEquals(JobStatus.FINISHED, xrel.getStatus());

    // assert tree
    InputStream tree = getClass().getResourceAsStream("/assembly-trees/xrelease-expected.tree");
    SectorSyncIT.assertTree("xrelease", xrel.newDatasetKey, tree);

    // verify secondary sources
    try(SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession()) {
      VerbatimSourceMapper vsm = session.getMapper(VerbatimSourceMapper.class);

      NameUsageMapper num = session.getMapper(NameUsageMapper.class);
      var names = num.listByRegex(xrel.newDatasetKey, xrel.projectKey, "^Urocyon citrinus", null, null, null, null, new Page());
      assertEquals(1, names.size());
      assertEquals("Stoker, 1887", names.get(0).getAuthorship()); // not Stokker from 101
      var dsid = names.get(0).toDSID(xrel.newDatasetKey);

      // 2 sectors from dataset 101 & 102 have an authorship update for that name
      // make sure we only have one as the secondary source
      var src = vsm.addSources(vsm.getByUsage(dsid));
      assertEquals(1, src.getSecondarySources().size());
      assertEquals(100, (int)src.getSourceDatasetKey());
      assertEquals("srcX", src.getSourceId());
      // sector from dataset 102 has prio over the 101 one, so the author update comes from that
      assertTrue(DSID.equals(DSID.of(102, "x2"), src.getSecondarySources().get(InfoGroup.AUTHORSHIP)));

      // what the sources gave was recorded when the release finished and adds up to what the release received
      var dscm = session.getMapper(DatasetSourceContributionMapper.class);
      assertTrue(dscm.get(xrel.newDatasetKey, 102).getByInfo().get(InfoGroup.AUTHORSHIP) > 0);
      Map<InfoGroup, Integer> given = new HashMap<>();
      session.getMapper(SectorMapper.class).listByDataset(xrel.newDatasetKey, null, null).stream()
        .map(Sector::getSubjectDatasetKey)
        .distinct()
        .map(key -> dscm.get(xrel.newDatasetKey, key))
        .filter(Objects::nonNull)
        .forEach(c -> c.getByInfo().forEach((k, v) -> given.merge(k, v, Integer::sum)));
      var received = DatasetImportDao.countMap(InfoGroup.class, session.getMapper(DatasetImportMapper.class).countSecondarySourceByInfo(xrel.newDatasetKey));
      assertFalse(received.isEmpty());
      assertEquals(received, given);

      // assert metadata
      var dm = session.getMapper(DatasetMapper.class);
      var d = dm.get(xrel.newDatasetKey);
      assertEquals("COL26", d.getAlias());
      // the description is rendered with the final metrics of the release
      var m = xrel.getMetrics();
      assertEquals(9, (int) m.getMergedUsagesCount());
      assertEquals(10, (int) m.getTaxaByRankCount().get(Rank.SPECIES));
      assertEquals("The XR addresses 3 gaps of the base release with 9 merged names, 10 species and 0 BINs.", d.getDescription());
      assertEquals((Integer)5, d.getConfidence());

      // every name takes the id of one of its own usages, so no merged name keeps its temporary merge id
      var mergeSectors = session.getMapper(SectorMapper.class).listByDataset(xrel.newDatasetKey, null, Sector.Mode.MERGE).stream()
        .map(Sector::getId)
        .collect(Collectors.toSet());
      Map<String, Set<String>> usageIdsByName = new HashMap<>();
      int merged = 0;
      try (var cursor = num.processDataset(xrel.newDatasetKey)) {
        for (var u : cursor) {
          usageIdsByName.computeIfAbsent(u.getName().getId(), k -> new HashSet<>()).add(u.getId());
          if (mergeSectors.contains(u.getSectorKey())) {
            merged++;
          }
        }
      }
      assertTrue(merged > 0);
      usageIdsByName.forEach((nameId, usageIds) -> {
        assertNotEquals("temporary name id " + nameId, TreeMergeHandler.ID_PREFIX, nameId.charAt(0));
        assertTrue("name id " + nameId + " is not the id of any of its own usages " + usageIds, usageIds.contains(nameId));
      });
    }

    // test email templates
    EmailNotificationTemplateTest.testTemplates(xrel);
  }


  /**
   * Merge sources are read live for the whole merge, so a source that an import changes or emptied must not be merged.
   * Neither fails the release, but both have to show up as failed sectors.
   * https://github.com/CatalogueOfLife/backend/issues/1634 and #1635
   */
  @Test
  public void refusedSources() throws Exception {
    // an import of 101 is running
    final UUID importJob = UUID.randomUUID();
    assertNull(DatasetLock.tryLock(101, importJob, DatasetLock.Mode.EXCLUSIVE));
    // and 102 lost its data to a failed import
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      session.getMapper(NameMatchMapper.class).deleteByDataset(102);
      session.getMapper(NameUsageMapper.class).deleteByDataset(102);
      session.getMapper(NameMapper.class).deleteByDataset(102);
    }
    try {
      var xrel = projectCopyFactory.buildExtendedRelease(13, Users.TESTER);
      var cfg = new ProjectReleaseConfig();
      cfg.metadata.alias = "COL{date,yy}";
      xrel.setPrCfg(cfg);
      xrel.run();
      assertEquals(JobStatus.FINISHED, xrel.getStatus());

      var failed = xrel.getFailedSectors();
      assertEquals(Set.of(101, 102), failed.stream().map(XRelease.FailedSector::subjectDatasetKey).collect(Collectors.toSet()));
      for (var fs : failed) {
        assertTrue(fs.reason(), fs.reason().contains(fs.subjectDatasetKey() == 101 ? "being changed by job " + importJob : "is empty"));
      }
      // job params
      var params = (XRelease.XReleaseParams) xrel.getParams();
      assertEquals(failed, params.failedSectors());
      // release report
      File report = new File(this.cfg.release.reportDir(projectKey, xrel.attempt), "failed-sectors.tsv");
      assertEquals(failed.size() + 1, Files.readAllLines(report.toPath()).size());
      // release notes
      try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession()) {
        var d = session.getMapper(DatasetMapper.class).get(xrel.newDatasetKey);
        assertTrue(d.getNotes(), d.getNotes().contains(failed.size() + " merge sectors failed"));
      }
      // the release let go of the sources it merged, but not of the lock the import holds
      assertTrue(DatasetLock.isLocked(100).isEmpty());
      assertTrue(DatasetLock.isLocked(102).isEmpty());
      assertEquals(Set.of(importJob), DatasetLock.holders(101));

      EmailNotificationTemplateTest.testTemplates(xrel);
    } finally {
      DatasetLock.unlockAll(importJob);
    }
  }

}
