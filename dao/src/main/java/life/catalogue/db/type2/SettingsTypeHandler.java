package life.catalogue.db.type2;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.jackson.SettingsDeserializer;
import life.catalogue.api.vocab.Frequency;
import life.catalogue.api.vocab.Setting;

import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import javax.annotation.Nullable;

import org.apache.ibatis.type.JdbcType;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.google.common.base.Strings;

/**
 * Postgres type handler converting an map of object values into a postgres JSONB data type.
 */
public class SettingsTypeHandler extends JsonAbstractHandler<Map<Setting, Object>> {
  private static final TypeReference<Map<Setting, Object>> TYPE = new TypeReference<Map<Setting, Object>>() {};
  private static final ObjectReader RAW_READER = ApiModule.MAPPER.readerFor(new TypeReference<Map<String, Object>>() {});
  private static final ObjectWriter WRITER = ApiModule.MAPPER.writerFor(TYPE);

  public SettingsTypeHandler() {
    super("map", TYPE);
  }

  /**
   * Reads dataset settings the way they are stored in postgres.
   * Keys that are no setting (anymore) are skipped instead of failing every reader of the dataset.
   * @throws IllegalArgumentException or another runtime exception for a value that does not fit its setting
   */
  public static Map<Setting, Object> read(@Nullable String json) throws IOException {
    if (Strings.isNullOrEmpty(json)) return Collections.emptyMap();
    Map<Setting, Object> map = SettingsDeserializer.keysFromJson(RAW_READER.readValue(json));
    // we treat frequency special and store its days to allow simpler calculations in SQL
    Integer days = (Integer) map.remove(Setting.IMPORT_FREQUENCY);
    SettingsDeserializer.convertFromJSON(map);
    if (days != null) {
      map.put(Setting.IMPORT_FREQUENCY, Frequency.fromDays(days));
    }
    return map;
  }

  /**
   * Writes dataset settings the way they are stored in postgres.
   */
  public static String write(Map<Setting, Object> settings) throws JsonProcessingException {
    // we treat frequency special and store its days to allow simpler calculations in SQL
    if (settings.containsKey(Setting.IMPORT_FREQUENCY)) {
      Map<Setting, Object> freqMap = new HashMap<>(settings);
      Frequency freq = (Frequency) freqMap.get(Setting.IMPORT_FREQUENCY);
      freqMap.replace(Setting.IMPORT_FREQUENCY, freq.getDays());
      return WRITER.writeValueAsString(freqMap);
    }
    return WRITER.writeValueAsString(settings);
  }

  @Override
  public void setNonNullParameter(PreparedStatement ps, int i, Map<Setting, Object> parameter, JdbcType jdbcType) throws SQLException {
    try {
      ps.setString(i, write(parameter));
    } catch (JsonProcessingException e) {
      throw new SQLException("Unable to convert dataset settings to JSONB", e);
    }
  }

  @Override
  protected Map<Setting, Object> fromJson(String json) throws SQLException {
    try {
      return read(json);
    } catch (IOException e) {
      throw new SQLException("Unable to convert JSONB to dataset settings", e);
    }
  }

}
