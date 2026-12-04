package life.catalogue.dao;

import java.time.LocalDateTime;
import java.util.List;

/**
 * The outcome of a {@link SettingsCheck}: every stored settings object that does not fit the current code.
 *
 * @param checked the number of stored settings objects looked at
 */
public record SettingsReport(LocalDateTime started, LocalDateTime finished, int checked, List<Problem> problems) {

  /**
   * The problems of one row, see {@link SettingsCompliance}.
   *
   * @param table sector, sector_profile or dataset
   * @param id the sector or profile id, for a dataset its key
   */
  public record Problem(String table, int datasetKey, int id, List<String> problems) {

    @Override
    public String toString() {
      return table + " " + (table.equals("dataset") ? String.valueOf(datasetKey) : datasetKey + ":" + id) + " " + problems;
    }
  }

  public boolean isCompliant() {
    return problems.isEmpty();
  }
}
