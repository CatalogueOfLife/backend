package life.catalogue.dao;

import life.catalogue.db.mapper.SettingsMapper;
import life.catalogue.db.mapper.SettingsRow;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

import javax.annotation.Nullable;

import org.apache.ibatis.cursor.Cursor;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks every stored settings object of sectors, sector profiles and datasets, deleted and released ones included,
 * against the current code with {@link SettingsCompliance}, logs each problem as a warning and keeps the last report.
 * Nothing is changed: fixing stored settings is a deliberate data change, usually a migration.
 */
public class SettingsCheck {
  private static final Logger LOG = LoggerFactory.getLogger(SettingsCheck.class);
  private final SqlSessionFactory factory;
  private volatile SettingsReport last;

  public SettingsCheck(SqlSessionFactory factory) {
    this.factory = factory;
  }

  /**
   * Checks all stored settings and keeps the report as the last one.
   */
  public synchronized SettingsReport run() {
    var started = LocalDateTime.now();
    List<SettingsReport.Problem> problems = new ArrayList<>();
    int checked = 0;
    // a session without autocommit, so the cursors stream instead of loading every row
    try (SqlSession session = factory.openSession(false)) {
      var sm = session.getMapper(SettingsMapper.class);
      checked += check("sector", sm.processSectors(), SettingsCompliance::sectorSettings, problems);
      checked += check("sector_profile", sm.processProfiles(), SettingsCompliance::sectorSettings, problems);
      checked += check("dataset", sm.processDatasets(), SettingsCompliance::datasetSettings, problems);
    }
    var report = new SettingsReport(started, LocalDateTime.now(), checked, List.copyOf(problems));
    if (report.isCompliant()) {
      LOG.info("All {} stored settings fit the code", checked);
    } else {
      LOG.warn("{} of {} stored settings do not fit the code", problems.size(), checked);
    }
    last = report;
    return report;
  }

  private static int check(String table, Cursor<SettingsRow> rows, Function<String, List<String>> compliance,
                           List<SettingsReport.Problem> problems) {
    int counter = 0;
    try (rows) {
      for (SettingsRow row : rows) {
        counter++;
        var found = compliance.apply(row.getJson());
        if (!found.isEmpty()) {
          var p = new SettingsReport.Problem(table, row.getDatasetKey(), row.getId(), List.copyOf(found));
          LOG.warn("Stored settings do not fit the code: {}", p);
          problems.add(p);
        }
      }
    } catch (java.io.IOException e) {
      throw new RuntimeException("Failed to close the " + table + " settings cursor", e);
    }
    return counter;
  }

  /**
   * Runs the check in the background, on its own daemon thread.
   */
  public CompletableFuture<SettingsReport> runAsync() {
    var future = new CompletableFuture<SettingsReport>();
    Thread t = new Thread(() -> {
      try {
        future.complete(run());
      } catch (Throwable e) {
        LOG.error("Settings check failed", e);
        future.completeExceptionally(e);
      }
    }, "settings-check");
    t.setDaemon(true);
    t.start();
    return future;
  }

  /**
   * @return the report of the last check that finished, null if none did yet
   */
  @Nullable
  public SettingsReport last() {
    return last;
  }
}
