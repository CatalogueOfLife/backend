package life.catalogue.dao;

import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SectorProfile;
import life.catalogue.api.vocab.Datasets;
import life.catalogue.api.vocab.Users;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.SectorMapperTest;
import life.catalogue.db.mapper.SectorProfileMapper;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.stream.Collectors;

import org.junit.Test;

import static org.junit.Assert.*;

public class SettingsCheckTest extends DaoTestBase {

  private void execute(String sql) throws SQLException {
    try (var session = factory().openSession(true);
         Statement st = session.getConnection().createStatement()
    ) {
      st.execute(sql);
    }
  }

  private int count(String sql) throws SQLException {
    try (var session = factory().openSession(true);
         Statement st = session.getConnection().createStatement();
         ResultSet rs = st.executeQuery(sql)
    ) {
      rs.next();
      return rs.getInt(1);
    }
  }

  @Test
  public void reportsEveryNonCompliantRow() throws Exception {
    Sector ok = SectorMapperTest.create();
    mapper(SectorMapper.class).create(ok);
    Sector bad = SectorMapperTest.create();
    mapper(SectorMapper.class).create(bad);
    var profile = new SectorProfile();
    profile.setDatasetKey(Datasets.COL);
    profile.setTitle("stale");
    profile.applyUser(Users.TESTER);
    mapper(SectorProfileMapper.class).create(profile);
    commit();

    execute("UPDATE sector SET settings = '{\"rank\":[\"species\"]}' WHERE dataset_key=" + bad.getDatasetKey() + " AND id=" + bad.getId());
    execute("UPDATE sector_profile SET settings = '{\"ranks\":[\"SPECIES\"]}' WHERE dataset_key=" + profile.getDatasetKey() + " AND id=" + profile.getId());
    execute("UPDATE dataset SET settings = '{\"no such setting\":true}' WHERE key=" + bad.getSubjectDatasetKey());

    var check = new SettingsCheck(factory());
    assertNull(check.last());
    var report = check.run();
    assertNotNull(report.started());
    assertNotNull(report.finished());
    assertFalse(report.isCompliant());
    assertEquals(report.problems().toString(), 3, report.problems().size());

    var byTable = report.problems().stream().collect(Collectors.toMap(SettingsReport.Problem::table, p -> p));
    var p = byTable.get("sector");
    assertEquals((int) bad.getDatasetKey(), p.datasetKey());
    assertEquals((int) bad.getId(), p.id());
    assertTrue(p.problems().get(0).startsWith("rank:"));

    p = byTable.get("sector_profile");
    assertEquals((int) profile.getDatasetKey(), p.datasetKey());
    assertEquals((int) profile.getId(), p.id());
    assertTrue(p.problems().get(0).startsWith("ranks:"));

    p = byTable.get("dataset");
    assertEquals((int) bad.getSubjectDatasetKey(), p.datasetKey());
    assertEquals((int) bad.getSubjectDatasetKey(), p.id());
    assertTrue(p.problems().get(0).startsWith("no such setting:"));

    int rows = count("SELECT count(*) FROM sector")
      + count("SELECT count(*) FROM sector_profile")
      + count("SELECT count(*) FROM dataset WHERE settings IS NOT NULL");
    assertEquals(rows, report.checked());
    assertSame(report, check.last());

    var async = check.runAsync().get();
    assertEquals(report.problems(), async.problems());
    assertSame(async, check.last());
  }

  @Test
  public void compliantData() throws Exception {
    var report = new SettingsCheck(factory()).run();
    assertTrue(report.problems().toString(), report.isCompliant());
    assertEquals(List.of(), report.problems());
  }

  @Test
  public void singleRows() throws Exception {
    Sector bad = SectorMapperTest.create();
    mapper(SectorMapper.class).create(bad);
    commit();
    execute("UPDATE sector SET settings = '{\"rank\":[\"species\"]}' WHERE dataset_key=" + bad.getDatasetKey() + " AND id=" + bad.getId());
    try (var session = factory().openSession(true)) {
      var sm = session.getMapper(life.catalogue.db.mapper.SettingsMapper.class);
      assertEquals("{\"rank\": [\"species\"]}", sm.sectorSettings(bad.getKey()));
      assertNull(sm.sectorSettings(life.catalogue.api.model.DSID.of(bad.getDatasetKey(), -1)));
      assertNull(sm.profileSettings(Datasets.COL, -1));
    }
  }
}
