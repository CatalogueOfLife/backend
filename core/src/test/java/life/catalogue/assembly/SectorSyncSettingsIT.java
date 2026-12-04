package life.catalogue.assembly;

import life.catalogue.TestDataRules;
import life.catalogue.api.model.DSID;
import life.catalogue.api.model.NameUsageBase;
import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SectorProfile;
import life.catalogue.api.vocab.DataFormat;
import life.catalogue.api.vocab.Datasets;
import life.catalogue.api.vocab.JobStatus;
import life.catalogue.api.vocab.Users;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.SectorProfileMapper;
import life.catalogue.junit.*;

import org.gbif.nameparser.api.Rank;

import java.io.IOException;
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

  @Test
  public void staleProfileKeyRefusesSync() throws Exception {
    var key = dipteraSector();
    staleProfile();
    var e = assertThrows(IllegalArgumentException.class,
      () -> SyncFactoryRule.getFactory().project(key, null, TestDataRule.TEST_USER.getKey()));
    assertTrue(e.getMessage(), e.getMessage().contains("profile " + everySector.getId() + ": rank:"));
    // the readers skip the unknown key
    assertNotNull(read(key));
  }

  @Test
  public void staleSectorKeyRefusesSync() throws Exception {
    var key = dipteraSector();
    staleSector(key);
    var e = assertThrows(IllegalArgumentException.class,
      () -> SyncFactoryRule.getFactory().project(key, null, TestDataRule.TEST_USER.getKey()));
    assertTrue(e.getMessage(), e.getMessage().contains("sector: rank:"));
    assertNotNull(read(key));
  }

  @Test
  public void unreadableProfileValueRefusesSync() throws Exception {
    var key = dipteraSector();
    execute("UPDATE sector_profile SET settings = '{\"ranks\":[\"specie\"]}' WHERE dataset_key=" + Datasets.COL + " AND id=" + everySector.getId());
    var e = assertThrows(IllegalArgumentException.class,
      () -> SyncFactoryRule.getFactory().project(key, null, TestDataRule.TEST_USER.getKey()));
    assertTrue(e.getMessage(), e.getMessage().contains("profile " + everySector.getId() + ": ranks:"));
  }

  @Test
  public void unreadableSectorValueRefusesSync() throws Exception {
    var key = dipteraSector();
    execute("UPDATE sector SET settings = '{\"code\":\"botanic\"}' WHERE dataset_key=" + key.getDatasetKey() + " AND id=" + key.getId());
    var e = assertThrows(IllegalArgumentException.class,
      () -> SyncFactoryRule.getFactory().project(key, null, TestDataRule.TEST_USER.getKey()));
    assertTrue(e.getMessage(), e.getMessage().contains("sector: code:"));
  }

  /**
   * Settings broken while the sync waits in the queue fail it when it runs.
   */
  @Test
  public void settingsBrokenAfterSubmitFailSync() throws Exception {
    var key = dipteraSector();
    var sync = SyncFactoryRule.getFactory().project(key, null, TestDataRule.TEST_USER.getKey());
    staleSector(key);
    sync.run();
    assertEquals(JobStatus.FAILED, sync.getStatus());
    assertTrue(sync.getState().getError(), sync.getState().getError().contains("sector: rank:"));
  }

  @Test
  public void hierarchySyncRefusesToo() throws Exception {
    var key = dipteraSector();
    staleProfile();
    var e = assertThrows(IllegalArgumentException.class,
      () -> SyncFactoryRule.getFactory().hierarchy(key, null, TestDataRule.TEST_USER.getKey()));
    assertTrue(e.getMessage(), e.getMessage().contains("profile " + everySector.getId() + ": rank:"));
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
