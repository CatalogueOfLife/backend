package life.catalogue.dao;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.model.Deploy;
import life.catalogue.api.model.DeployPeriod;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.Test;

import static org.junit.Assert.*;

public class DeployDaoTest {
  static final Duration DAY = Duration.ofHours(24);
  static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 1, 9, 0);

  static Deploy deploy(String commit, int hoursAfterT0) {
    return new Deploy(T0.plusHours(hoursAfterT0), commit, null, "1.7.4-SNAPSHOT");
  }

  static void assertPeriod(DeployPeriod p, String commit, int sinceHours, Integer untilHours, int deploys) {
    assertEquals(commit, p.getCommitId());
    assertEquals(T0.plusHours(sinceHours).atOffset(ZoneOffset.UTC), p.getLiveSince());
    if (untilHours == null) {
      assertNull(p.getLiveUntil());
    } else {
      assertEquals(T0.plusHours(untilHours).atOffset(ZoneOffset.UTC), p.getLiveUntil());
    }
    assertEquals(deploys, p.getDeploys());
  }

  /**
   * The json the changelog documents: times in UTC, no liveUntil for the current deploy.
   */
  @Test
  public void json() throws Exception {
    var p = DeployDao.squash(List.of(deploy("a", 0)), DAY).getFirst();
    String json = ApiModule.MAPPER.writeValueAsString(p);
    assertTrue(json, json.contains("\"liveSince\":\"2026-12-01T09:00:00Z\""));
    assertTrue(json, json.contains("\"commitId\":\"a\""));
    assertTrue(json, json.contains("\"deploys\":1"));
    assertFalse(json, json.contains("liveUntil"));
  }

  @Test
  public void empty() {
    assertTrue(DeployDao.squash(List.of(), DAY).isEmpty());
  }

  @Test
  public void current() {
    var periods = DeployDao.squash(List.of(deploy("a", 0)), DAY);
    assertEquals(1, periods.size());
    assertPeriod(periods.getFirst(), "a", 0, null, 1);
  }

  @Test
  public void raw() {
    var periods = DeployDao.squash(List.of(deploy("a", 0), deploy("b", 2), deploy("c", 3)), Duration.ZERO);
    assertEquals(3, periods.size());
    assertPeriod(periods.get(0), "c", 3, null, 1);
    assertPeriod(periods.get(1), "b", 2, 3, 1);
    assertPeriod(periods.get(2), "a", 0, 2, 1);
  }

  /**
   * Four deploys in one morning count as one, live since the first of them with the commit of the last.
   */
  @Test
  public void chainOfShortOnes() {
    var periods = DeployDao.squash(List.of(
      deploy("a", 0), deploy("b", 2), deploy("c", 3), deploy("d", 6),
      deploy("e", 50), deploy("f", 51)
    ), DAY);
    assertEquals(2, periods.size());
    // the current deploy is never folded away, but takes the short one before it
    assertPeriod(periods.get(0), "f", 50, null, 2);
    assertPeriod(periods.get(1), "d", 0, 50, 4);
  }

  /**
   * A version replaced for an hour only is one period.
   */
  @Test
  public void shortRollback() {
    var periods = DeployDao.squash(List.of(deploy("a", 0), deploy("b", 48), deploy("a", 49)), DAY);
    assertEquals(1, periods.size());
    assertPeriod(periods.getFirst(), "a", 0, null, 3);
  }

  /**
   * A replacement that lasted stays visible, and so does the rollback.
   */
  @Test
  public void longRollback() {
    var periods = DeployDao.squash(List.of(deploy("a", 0), deploy("b", 48), deploy("a", 96)), DAY);
    assertEquals(3, periods.size());
    assertPeriod(periods.get(0), "a", 96, null, 1);
    assertPeriod(periods.get(1), "b", 48, 96, 1);
    assertPeriod(periods.get(2), "a", 0, 48, 1);
  }

  /**
   * A current deploy younger than the minimum stands on its own until the next one comes.
   */
  @Test
  public void youngCurrent() {
    var periods = DeployDao.squash(List.of(deploy("a", 0), deploy("b", 72)), DAY);
    assertEquals(2, periods.size());
    assertPeriod(periods.get(0), "b", 72, null, 1);
    assertPeriod(periods.get(1), "a", 0, 72, 1);
  }

  @Test
  public void utc() {
    assertEquals(LocalDateTime.of(2026, 12, 3, 12, 32, 59), DeployDao.utc("2026-12-03T13:32:59+01:00"));
    assertEquals(LocalDateTime.of(2026, 12, 3, 13, 32, 59), DeployDao.utc("2026-12-03T13:32:59Z"));
    assertNull(DeployDao.utc(null));
    assertNull(DeployDao.utc("yesterday"));
  }
}
