package life.catalogue.db.mapper;

import life.catalogue.api.model.Deploy;
import life.catalogue.dao.DeployDao;
import life.catalogue.junit.SqlSessionFactoryRule;
import life.catalogue.junit.TestDataRule;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Properties;

import org.junit.Test;

import static org.junit.Assert.*;

public class DeployMapperTest extends MapperTestBase<DeployMapper> {
  static final String A = "d8ef58397b2f5c29f047e2e0d817191295ef27df";
  static final String B = "4f978ca6dbd1e2a8a1c1f0b2b1e9a2c7d3e4f5a6";

  public DeployMapperTest() {
    super(DeployMapper.class, TestDataRule.empty());
  }

  @Test
  public void insertIfChanged() throws Exception {
    assertTrue(mapper().list().isEmpty());
    LocalDateTime commitTime = LocalDateTime.of(2026, 12, 3, 12, 32, 59);

    assertEquals(1, mapper().insertIfChanged(A, commitTime, "1.7.4-SNAPSHOT"));
    commit();
    // a restart of the same commit
    assertEquals(0, mapper().insertIfChanged(A, commitTime, "1.7.4-SNAPSHOT"));
    commit();
    assertEquals(1, mapper().insertIfChanged(B, null, null));
    commit();
    // a rollback
    assertEquals(1, mapper().insertIfChanged(A, commitTime, "1.7.4-SNAPSHOT"));
    commit();

    List<Deploy> deploys = mapper().list();
    assertEquals(List.of(A, B, A), deploys.stream().map(Deploy::getCommitId).toList());
    Deploy first = deploys.getFirst();
    assertNotNull(first.getId());
    assertEquals(commitTime, first.getCommitTime());
    assertEquals("1.7.4-SNAPSHOT", first.getBuildVersion());
    // started is UTC, whatever the time zone of the database
    LocalDateTime utcNow = LocalDateTime.now(ZoneOffset.UTC);
    assertTrue(Math.abs(ChronoUnit.MINUTES.between(first.getStarted(), utcNow)) < 5);
    assertNull(deploys.get(1).getCommitTime());
  }

  /**
   * Backfilled deploys get higher ids than the ones recorded before them, so everything orders by started.
   */
  @Test
  public void orderedByStarted() throws Exception {
    assertEquals(1, mapper().insertIfChanged(B, null, null));
    commit();
    LocalDateTime earlier = LocalDateTime.of(2026, 11, 19, 19, 5);
    mapper().create(new Deploy(earlier, A, null, "1.7.2-SNAPSHOT"));
    commit();

    List<Deploy> deploys = mapper().list();
    assertEquals(List.of(A, B), deploys.stream().map(Deploy::getCommitId).toList());
    assertEquals(earlier, deploys.getFirst().getStarted());
    // the latest deploy by start is still B
    assertEquals(0, mapper().insertIfChanged(B, null, null));
    commit();
  }

  @Test
  public void recordAndHistory() throws Exception {
    DeployDao dao = new DeployDao(SqlSessionFactoryRule.getSqlSessionFactory());
    assertFalse(dao.record(null));
    assertFalse(dao.record(new Properties()));

    Properties git = new Properties();
    git.setProperty("git.commit.id", A);
    git.setProperty("git.commit.time", "2026-12-03T13:32:59+01:00");
    git.setProperty("git.build.version", "1.7.4-SNAPSHOT");
    assertTrue(dao.record(git));
    assertFalse(dao.record(git));

    var history = dao.history(0);
    assertEquals(1, history.size());
    var p = history.getFirst();
    assertEquals(A, p.getCommitId());
    assertEquals(LocalDateTime.of(2026, 12, 3, 12, 32, 59).atOffset(ZoneOffset.UTC), p.getCommitTime());
    assertEquals("1.7.4-SNAPSHOT", p.getBuildVersion());
    assertNotNull(p.getLiveSince());
    assertNull(p.getLiveUntil());
    assertEquals(1, p.getDeploys());
  }
}
