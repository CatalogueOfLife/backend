package life.catalogue.db.mapper;

/**
 * The settings of one row as stored in postgres, as jsonb text.
 * For a dataset the id is the dataset key.
 */
public class SettingsRow {
  private int datasetKey;
  private int id;
  private String json;

  public int getDatasetKey() {
    return datasetKey;
  }

  public void setDatasetKey(int datasetKey) {
    this.datasetKey = datasetKey;
  }

  public int getId() {
    return id;
  }

  public void setId(int id) {
    this.id = id;
  }

  public String getJson() {
    return json;
  }

  public void setJson(String json) {
    this.json = json;
  }
}
