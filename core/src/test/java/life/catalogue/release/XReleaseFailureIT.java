package life.catalogue.release;

import life.catalogue.TestConfigs;
import life.catalogue.TestUtils;
import life.catalogue.api.model.*;
import life.catalogue.api.vocab.*;
import life.catalogue.assembly.SyncFactory;
import life.catalogue.assembly.SyncFactoryRule;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.config.MatchingConfig;
import life.catalogue.dao.*;
import life.catalogue.db.mapper.*;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.img.ImageService;
import life.catalogue.junit.*;
import life.catalogue.matching.UsageMatcherFactory;

import org.gbif.nameparser.api.Rank;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.ibatis.session.SqlSession;
import org.junit.*;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

import jakarta.validation.Validation;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * What an extended release leaves behind when it fails or is cancelled, and how it repairs a broken classification.
 */
public class XReleaseFailureIT {
  private static final int BASE_RELEASE = 13;
  private static final String CYCLE_PARENT = "cycleParentPlaceholder";

  @ClassRule
  public final static PgSetupRule pg = new PgSetupRule();

  final SyncFactoryRule syncFactoryRule = new SyncFactoryRule();

  @Rule
  public final TestRule chain = RuleChain
    .outerRule(new TestDataRule(XReleaseBasicIT.XRELEASE_DATA))
    .around(new ArchivingRule())
    .around(new NameMatchingRule())
    .around(syncFactoryRule);

  private TestConfigs testCfg;
  private DatasetDao datasetDao;
  private XReleaseConfig xCfg;
  private List<Integer> before;

  @Before
  public void init() throws Exception {
    testCfg = TestConfigs.build();
    testCfg.apiURI = null;
    testCfg.clbURI = URI.create("https://www.dev.checklistbank.org");
    datasetDao = new DatasetDao(SqlSessionFactoryRule.getSqlSessionFactory(), testCfg.normalizer, testCfg.release, testCfg.gbif, testCfg.doi, null,
      ImageService.passThru(), syncFactoryRule.getDiDao(), mock(DatasetExportDao.class), NameUsageIndexService.passThru(), null,
      TestUtils.mockedBroker(), Validation.buildDefaultValidatorFactory().getValidator());
    xCfg = new XReleaseConfig();
    before = extendedReleases();
  }

  @After
  public void destroy() {
    org.apache.commons.io.FileUtils.deleteQuietly(testCfg.release.reportDir);
  }

  private class TestRelease extends XRelease {
    TestRelease(SyncFactory syncFactory) {
      super(SqlSessionFactoryRule.getSqlSessionFactory(), syncFactory,
        new UsageMatcherFactory(new MatchingConfig(), NameMatchingRule.getIndex(), SqlSessionFactoryRule.getSqlSessionFactory(), mock(JobExecutor.class)),
        NameMatchingRule.getIndex(), NameUsageIndexService.passThru(), ImageService.passThru(),
        datasetDao, syncFactoryRule.getDiDao(), syncFactoryRule.getSiDao(), mock(ReferenceDao.class), syncFactoryRule.getnDao(), syncFactoryRule.getSdao(),
        BASE_RELEASE, Users.TESTER, testCfg.release, testCfg.apiURI, testCfg.clbURI, null, Validation.buildDefaultValidatorFactory().getValidator());
      setPrCfg(new ProjectReleaseConfig());
      setCfg(xCfg);
    }
  }

  /**
   * A failure while the release still works on its temporary project used to delete the temporary project only.
   */
  @Test
  public void failureLeavesNoDatasets() throws Exception {
    // fails when the merge configs are prepared, i.e. before anything is merged
    xCfg.protectedGroups = Map.of(Rank.KINGDOM, Set.of("Nonexistia"));
    var rel = new TestRelease(SyncFactoryRule.getFactory());
    rel.run();
    assertEquals(JobStatus.FAILED, rel.getStatus());
    assertTrue(rel.getError().getMessage(), rel.getError().getMessage().contains("Nonexistia"));
    assertEquals(before, extendedReleases());
  }

  /**
   * The merges run on the thread of the release, so they receive the interrupt of its cancellation.
   */
  @Test
  public void cancelDuringMerge() throws Exception {
    SyncFactory syncFactory = spy(SyncFactoryRule.getFactory());
    doAnswer(inv -> {
      var sync = inv.callRealMethod();
      Thread.currentThread().interrupt();
      return sync;
    }).when(syncFactory).release(any(), anyInt(), any(), any(), any(), any(), any(), anyInt());
    var rel = new TestRelease(syncFactory);
    rel.run();
    // do not let the flag leak into the next test
    boolean interrupted = Thread.interrupted();
    assertEquals(JobStatus.CANCELED, rel.getStatus());
    assertNull(rel.getError());
    assertFalse("the cancel was dealt with", interrupted);
    assertEquals(before, extendedReleases());
  }

  /**
   * The job can be cancelled right when it starts, before it has any metrics or dataset.
   */
  @Test
  public void cancelBeforeInit() throws Exception {
    var rel = new TestRelease(SyncFactoryRule.getFactory());
    Thread.currentThread().interrupt();
    rel.run();
    Thread.interrupted();
    assertEquals(JobStatus.CANCELED, rel.getStatus());
    assertNull(rel.getError());
    assertEquals(before, extendedReleases());
  }

  @Test
  public void successLeavesNoSequences() throws Exception {
    var rel = new TestRelease(SyncFactoryRule.getFactory());
    rel.run();
    assertEquals(JobStatus.FINISHED, rel.getStatus());
    assertEquals(List.of(), sql("SELECT relname FROM pg_class WHERE relkind='S' AND relname LIKE '%\\_" + rel.newDatasetKey + "\\_id\\_seq'"));
  }

  @Test
  public void repairClassification() throws Exception {
    assertRepaired(null);
  }

  @Test
  public void repairClassificationWithIncertae() throws Exception {
    assertRepaired(new SimpleNameClassified<>(SimpleName.sn(Rank.UNRANKED, "incertae sedis")));
  }

  /**
   * Breaks the classification of the merged project in every way flagLoops repairs and runs the release to its end.
   */
  private void assertRepaired(SimpleNameClassified<SimpleName> incertae) throws Exception {
    xCfg.incertaeSedis = incertae;
    final List<String> taxa = new ArrayList<>();
    final List<String> synonyms = new ArrayList<>();
    var rel = new TestRelease(SyncFactoryRule.getFactory()) {
      @Override
      protected void flagLoops() throws InterruptedException {
        final int key = newDatasetKey;
        try {
          taxa.addAll(sql("SELECT u.id FROM name_usage u WHERE u.dataset_key=" + key + " AND NOT is_synonym(u.status) AND u.parent_id IS NOT NULL"
            + " AND NOT EXISTS (SELECT 1 FROM name_usage c WHERE c.dataset_key=u.dataset_key AND c.parent_id=u.id) ORDER BY u.id LIMIT 4"));
          assertEquals(4, taxa.size());
          // 0 & 1 build a cycle. 2 stays accepted. 3 is placed below a synonym that itself is a synonym of a synonym of 2
          setParent(key, taxa.get(0), taxa.get(1));
          setParent(key, taxa.get(1), taxa.get(0));
          for (String id : List.of("syn1", "syn2")) {
            exec("INSERT INTO name_usage (dataset_key, id, name_id, parent_id, status, origin, created_by, modified_by)"
              + " SELECT dataset_key, '" + id + "', name_id, '" + taxa.get(2) + "', 'SYNONYM', 'OTHER', 0, 0"
              + " FROM name_usage WHERE dataset_key=" + key + " AND id='" + taxa.get(2) + "'");
            synonyms.add(id);
          }
          setParent(key, "syn2", "syn1");
          setParent(key, taxa.get(3), "syn2");
        } catch (Exception e) {
          throw new IllegalStateException(e);
        }
        super.flagLoops();
        try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
          var num = session.getMapper(NameUsageMapper.class);
          assertEquals(CYCLE_PARENT, num.getSimple(DSID.of(key, taxa.get(0))).getParent());
          assertEquals(CYCLE_PARENT, num.getSimple(DSID.of(key, taxa.get(1))).getParent());
          var holder = num.getSimple(DSID.of(key, CYCLE_PARENT));
          if (incertae == null) {
            assertNull(holder.getParent());
          } else {
            assertEquals("incertae sedis", num.getSimple(DSID.of(key, holder.getParent())).getName());
          }
          assertEquals(taxa.get(2), num.getSimple(DSID.of(key, "syn2")).getParent());
          assertEquals(taxa.get(2), num.getSimple(DSID.of(key, taxa.get(3))).getParent());

          // the issues belong to the repaired usage, not to the synonym it was placed under
          assertIssue(session, key, taxa.get(0), Issue.PARENT_CYCLE);
          assertIssue(session, key, taxa.get(1), Issue.PARENT_CYCLE);
          assertIssue(session, key, taxa.get(3), Issue.SYNONYM_PARENT);
          assertIssue(session, key, "syn2", Issue.CHAINED_SYNONYM);
          assertNull(session.getMapper(VerbatimSourceMapper.class).getByUsage(DSID.of(key, "syn1")));
        }
      }
    };
    rel.run();
    assertEquals(String.valueOf(rel.getError()), JobStatus.FINISHED, rel.getStatus());
    assertEquals(List.of("1"), sql("SELECT count(*) FROM name_usage u JOIN name n ON n.dataset_key=u.dataset_key AND n.id=u.name_id"
      + " WHERE u.dataset_key=" + rel.newDatasetKey + " AND n.scientific_name='Cycle parent holder'"));
  }

  private static void assertIssue(SqlSession session, int datasetKey, String id, Issue issue) {
    var vs = session.getMapper(VerbatimSourceMapper.class).getByUsage(DSID.of(datasetKey, id));
    assertNotNull(id + " has no verbatim source", vs);
    assertTrue(id + " has issues " + vs.getIssues(), vs.getIssues().contains(issue));
  }

  private static List<Integer> extendedReleases() throws Exception {
    return sql("SELECT key FROM dataset WHERE origin='XRELEASE' AND deleted IS NULL ORDER BY key").stream().map(Integer::valueOf).toList();
  }

  private static void setParent(int datasetKey, String id, String parentId) throws Exception {
    exec("UPDATE name_usage SET parent_id='" + parentId + "' WHERE dataset_key=" + datasetKey + " AND id='" + id + "'");
  }

  private static void exec(String sql) throws Exception {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true);
         var st = session.getConnection().createStatement()) {
      st.execute(sql);
    }
  }

  private static List<String> sql(String sql) throws Exception {
    List<String> rows = new ArrayList<>();
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true);
         var st = session.getConnection().createStatement();
         var rs = st.executeQuery(sql)) {
      while (rs.next()) {
        rows.add(rs.getString(1));
      }
    }
    return rows;
  }
}
