package life.catalogue.dw.health;

import life.catalogue.concurrent.JobExecutor;
import life.catalogue.dao.SettingsCheck;
import life.catalogue.dao.SettingsReport;

import java.util.stream.Collectors;

import com.codahale.metrics.health.HealthCheck;

/**
 * Reports stored settings of sectors, sector profiles and datasets that do not fit the current code, as found by the
 * last {@link SettingsCheck}. The full report is served by GET /admin/settings/check.
 * Healthy until the first check has finished, and while the job executor is stopped. The executor runs the syncs that
 * refuse non-compliant settings, so the check turns red exactly when that refusal can happen. A deploy, which polls the
 * health of the new app before it starts its components, therefore never depends on the result, and the old app,
 * whose components are stopped, stays healthy like with the {@link OutboxHealthCheck}.
 */
public class SettingsHealthCheck extends HealthCheck {
  private static final int EXAMPLES = 5;
  private final SettingsCheck check;
  private final JobExecutor exec;

  public SettingsHealthCheck(SettingsCheck check, JobExecutor exec) {
    this.check = check;
    this.exec = exec;
  }

  @Override
  protected Result check() throws Exception {
    SettingsReport r = check.last();
    if (r == null) {
      return Result.healthy("No settings check has finished yet");
    }
    if (r.isCompliant()) {
      return Result.healthy("All %s stored settings fit the code, checked %s", r.checked(), r.finished());
    }
    String msg = r.problems().size() + " of " + r.checked() + " stored settings do not fit the code";
    if (!exec.hasStarted()) {
      return Result.healthy(msg + ", the job executor is stopped");
    }
    String examples = r.problems().stream()
      .limit(EXAMPLES)
      .map(SettingsReport.Problem::toString)
      .collect(Collectors.joining("; "));
    return Result.unhealthy(msg + ", see GET /admin/settings/check: " + examples);
  }
}
