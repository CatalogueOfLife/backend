package life.catalogue.assembly;

import life.catalogue.TestDataRules;
import life.catalogue.api.model.DSID;
import life.catalogue.api.model.NameUsageBase;
import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SectorImport;
import life.catalogue.api.model.SectorProfile;
import life.catalogue.api.model.SimpleNameLink;
import life.catalogue.api.vocab.DataFormat;
import life.catalogue.api.vocab.Datasets;
import life.catalogue.api.vocab.JobStatus;
import life.catalogue.api.vocab.Users;
import life.catalogue.dao.JobDao;
import life.catalogue.db.mapper.SectorImportMapper;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.SectorProfileMapper;
import life.catalogue.junit.*;

import org.gbif.nameparser.api.Rank;

import java.io.IOException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.apache.ibatis.session.SqlSession;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

import static org.junit.Assert.*;

/**
 * A sync refuses stored settings of its sector or of a profile matching it that do not fit the current code,
 * see SettingsCompliance. A deletion does not care about settings.
 */
public class SectorSyncSettingsIT extends SectorSyncTestBase {

  final static SqlSessionFactoryRule pg = new PgSetupRule();
  final static TestDataRule dataRule = TestDataRules.syncs();
  final static TreeRepoRule treeRepoRule = new TreeRepoRule();
  final static NameMatchingRule matchingRule = new NameMatchingRule();
  final static SyncFactoryRule syncFactoryRule = new SyncFactoryRule();

  @ClassRule
  public final static TestRule classRules = RuleChain
    .outerRule(pg)
    .around(dataRule)
    .around(treeRepoRule)
    .around(matchingRule)
    .around(syncFactoryRule);

  TestDataRule draftRule;
  SectorProfile everySector;

  @Before
  public void init() throws IOException, SQLException {
    draftRule = TestDataRule.draft();
    draftRule.initSession();
    draftRule.truncateDraft();
    draftRule.loadData();
    matchingRule.rematch(draftRule.testData.key);

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var pm = session.getMapper(SectorProfileMapper.class);
      pm.deleteByDataset(Datasets.COL);
      // an empty selector matches every sector of the project
      everySector = new SectorProfile();
      everySector.setDatasetKey(Datasets.COL);
      everySector.setTitle("Every sector");
      everySector.getSettings().setCopyAccordingTo(false);
      everySector.applyUser(Users.TESTER);
      pm.create(everySector);
    }
  }

  @After
  public void after() {
    draftRule.getSqlSession().close();
  }

  private static void execute(String sql) throws SQLException {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true);
         Statement st = session.getConnection().createStatement()
    ) {
      st.execute(sql);
    }
  }

  private DSID<Integer> dipteraSector() {
    final int srcKey = dataRule.mapKey(DataFormat.COLDP, 14);
    NameUsageBase src = getByName(srcKey, Rank.ORDER, "Diptera");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    return createSector(Sector.Mode.ATTACH, src, trg);
  }

  private void staleSector(DSID<Integer> key) throws SQLException {
    execute("UPDATE sector SET settings = '{\"rank\":[\"species\"]}' WHERE dataset_key=" + key.getDatasetKey() + " AND id=" + key.getId());
  }

  private void staleProfile() throws SQLException {
    execute("UPDATE sector_profile SET settings = '{\"rank\":[\"species\"]}' WHERE dataset_key=" + Datasets.COL + " AND id=" + everySector.getId());
  }

  private static Sector read(DSID<Integer> key) {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      return session.getMapper(SectorMapper.class).get(key);
    }
  }

  private static SectorSync project(DSID<Integer> key) {
    return SyncFactoryRule.getFactory().project(key, null, TestDataRule.TEST_USER.getKey());
  }

  /**
   * A refused sync is accepted and queued like any other, fails when it starts, before it changed anything,
   * and is recorded in the sector's sync history with the message.
   */
  private static SectorImport assertRefused(DSID<Integer> key, SectorRunnable sync, String... expected) throws SQLException {
    assertEquals(JobStatus.FAILED, sync.getStatus());
    var error = sync.getState().getError();
    assertTrue(error, error.contains("Sector " + key.getDatasetKey() + ":" + key.getId()
      + " cannot be synced, its stored settings do not fit the current code: "));
    for (var exp : expected) {
      assertTrue(error, error.contains(exp));
    }
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var si = session.getMapper(SectorImportMapper.class).get(key, sync.getState().getAttempt());
      assertNotNull("the refused attempt is in the sync history", si);
      assertNull("a refused sync never touched the sector's content", si.getNameCount());
      // read as stored, a value no reader can read fails SectorMapper.get
      try (Statement st = session.getConnection().createStatement();
           ResultSet rs = st.executeQuery("SELECT sync_attempt FROM sector WHERE dataset_key=" + key.getDatasetKey() + " AND id=" + key.getId())
      ) {
        assertTrue(rs.next());
        rs.getInt(1);
        assertTrue("the sector keeps pointing at its last successful attempt, none", rs.wasNull());
      }
      return si;
    }
  }

  @Test
  public void staleProfileKeyFailsSync() throws Exception {
    var key = dipteraSector();
    staleProfile();
    var sync = project(key);
    sync.run();
    assertRefused(key, sync, "profile " + everySector.getId() + ": rank:");
  }

  @Test
  public void staleSectorKeyFailsSync() throws Exception {
    var key = dipteraSector();
    staleSector(key);
    var sync = project(key);
    sync.run();
    assertRefused(key, sync, "sector: rank:");
  }

  /**
   * Values no reader can read are named too, the settings are checked as stored before any reader sees them.
   * Here they break while the sync waits in the queue.
   */
  @Test
  public void unreadableValuesFailSync() throws Exception {
    var key = dipteraSector();
    var sync = project(key);
    execute("UPDATE sector SET settings = '{\"code\":\"botanic\"}' WHERE dataset_key=" + key.getDatasetKey() + " AND id=" + key.getId());
    execute("UPDATE sector_profile SET settings = '{\"ranks\":[\"specie\"]}' WHERE dataset_key=" + Datasets.COL + " AND id=" + everySector.getId());
    sync.run();
    assertRefused(key, sync, "sector: code:", "profile " + everySector.getId() + ": ranks:");
  }

  /**
   * An XRelease merges its sectors with runEmbedded and fails a sector whose sync did not finish,
   * so a refusal must end as a failed job, not as an exception. With its job persisted, as the executor and
   * an XRelease do, the error is in the sector's sync history.
   */
  @Test
  public void embeddedSyncFails() throws Exception {
    var key = dipteraSector();
    staleProfile();
    var sync = project(key);
    sync.runEmbedded(new JobDao(SqlSessionFactoryRule.getSqlSessionFactory()));
    var si = assertRefused(key, sync, "profile " + everySector.getId() + ": rank:");
    assertTrue(si.getError(), si.getError().contains("cannot be synced, its stored settings do not fit the current code: profile "
      + everySector.getId() + ": rank: unknown setting"));
  }

  @Test
  public void hierarchySyncFailsToo() throws Exception {
    var key = createSector(Sector.Mode.HIERARCHY, dataRule.mapKey(DataFormat.COLDP, 14), (SimpleNameLink) null, null);
    staleProfile();
    var sync = SyncFactoryRule.getFactory().hierarchy(key, null, TestDataRule.TEST_USER.getKey());
    sync.run();
    assertRefused(key, sync, "profile " + everySector.getId() + ": rank:");
  }

  @Test
  public void deleteIgnoresSettings() throws Exception {
    var key = dipteraSector();
    sync(read(key));
    staleSector(key);
    staleProfile();
    var del = SyncFactoryRule.getFactory().delete(key, null, TestDataRule.TEST_USER.getKey());
    del.run();
    assertEquals(del.getState().getError(), JobStatus.FINISHED, del.getStatus());
  }

  @Test
  public void compliantSyncs() throws Exception {
    var key = dipteraSector();
    var si = sync(read(key));
    assertNull(si.getError());
    assertTrue(si.getUsagesCount() > 0);
  }
}
