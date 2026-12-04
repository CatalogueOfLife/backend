package life.catalogue.dw.health;

import life.catalogue.concurrent.JobExecutor;
import life.catalogue.dao.SettingsCheck;
import life.catalogue.dao.SettingsReport;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class SettingsHealthCheckTest {
  SettingsCheck check;
  JobExecutor exec;
  SettingsHealthCheck health;

  @Before
  public void init() {
    check = mock(SettingsCheck.class);
    exec = mock(JobExecutor.class);
    health = new SettingsHealthCheck(check, exec);
  }

  private static SettingsReport report(int problems) {
    List<SettingsReport.Problem> list = new ArrayList<>();
    for (int i = 1; i <= problems; i++) {
      list.add(new SettingsReport.Problem("sector", 3, i, List.of("rank: unknown setting")));
    }
    var now = LocalDateTime.now();
    return new SettingsReport(now, now, 100, list);
  }

  @Test
  public void noReportYet() throws Exception {
    when(exec.hasStarted()).thenReturn(true);
    assertTrue(health.check().isHealthy());
  }

  @Test
  public void stoppedExecutorIsHealthy() throws Exception {
    when(check.last()).thenReturn(report(2));
    when(exec.hasStarted()).thenReturn(false);
    var r = health.check();
    assertTrue(r.isHealthy());
    assertTrue(r.getMessage(), r.getMessage().contains("2"));
  }

  @Test
  public void problemsWhileRunning() throws Exception {
    when(check.last()).thenReturn(report(7));
    when(exec.hasStarted()).thenReturn(true);
    var r = health.check();
    assertFalse(r.isHealthy());
    assertTrue(r.getMessage(), r.getMessage().contains("7 of 100"));
    assertTrue(r.getMessage(), r.getMessage().contains("sector 3:1 [rank: unknown setting]"));
    assertTrue(r.getMessage(), r.getMessage().contains("sector 3:5 [rank: unknown setting]"));
    assertFalse("at most 5 examples", r.getMessage().contains("sector 3:6 "));
  }

  @Test
  public void compliantWhileRunning() throws Exception {
    when(check.last()).thenReturn(report(0));
    when(exec.hasStarted()).thenReturn(true);
    var r = health.check();
    assertTrue(r.isHealthy());
    assertTrue(r.getMessage(), r.getMessage().contains("100"));
  }
}
