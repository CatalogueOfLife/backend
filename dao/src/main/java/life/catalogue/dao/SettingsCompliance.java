package life.catalogue.dao;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.model.SectorSettings;
import life.catalogue.api.util.VocabularyUtils;
import life.catalogue.api.vocab.Setting;
import life.catalogue.db.type2.SettingsTypeHandler;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.annotation.Nullable;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.base.Strings;

/**
 * Tells whether a settings object stored as jsonb fits the current code: every key is a known setting, every value
 * has the type of its setting and is stored the way the current code writes it, never in another spelling such as an
 * upper case or aliased enum value, and every regular expression compiles.
 * The readers are more lenient - they skip unknown keys and accept other spellings - which is what lets stored settings
 * drift away from the code unnoticed until a renamed or removed value makes a reader fail.
 *
 * A null value, an empty list and an empty string mean "not set" to the readers and are compliant.
 * Every problem starts with the key it is about, followed by a colon. A problem with the object as a whole starts with
 * {@code settings}.
 */
public final class SettingsCompliance {
  private static final ObjectMapper MAPPER = ApiModule.MAPPER;

  private SettingsCompliance() {
  }

  /**
   * @param json the settings of a sector or a sector profile as stored in postgres
   * @return the problems found, empty if compliant
   */
  public static List<String> sectorSettings(@Nullable String json) {
    List<String> problems = new ArrayList<>();
    ObjectNode stored = parse(json, problems);
    if (stored == null) return problems;
    Set<String> known = SectorSettingsResolver.fieldNames();
    for (var it = stored.fields(); it.hasNext(); ) {
      var e = it.next();
      String key = e.getKey();
      JsonNode value = e.getValue();
      if (!known.contains(key)) {
        problems.add(key + ": unknown setting");
        continue;
      }
      if (isUnset(value)) continue;
      // read one value at a time so a bad one does not hide another
      SectorSettings one;
      try {
        one = MAPPER.treeToValue(single(key, value), SectorSettings.class);
      } catch (JsonProcessingException | RuntimeException ex) {
        problems.add(key + ": cannot be read, " + message(ex));
        continue;
      }
      try {
        SectorProfileDao.validatePatterns(one);
      } catch (IllegalArgumentException ex) {
        problems.add(key + ": " + ex.getMessage());
      }
      compare(key, value, MAPPER.valueToTree(one).get(key), problems);
    }
    return problems;
  }

  /**
   * @param json the settings of a dataset as stored in postgres
   * @return the problems found, empty if compliant
   */
  public static List<String> datasetSettings(@Nullable String json) {
    List<String> problems = new ArrayList<>();
    ObjectNode stored = parse(json, problems);
    if (stored == null) return problems;
    for (var it = stored.fields(); it.hasNext(); ) {
      var e = it.next();
      String key = e.getKey();
      JsonNode value = e.getValue();
      Setting setting;
      try {
        setting = VocabularyUtils.lookupEnum(key, Setting.class);
      } catch (IllegalArgumentException ex) {
        problems.add(key + ": unknown setting");
        continue;
      }
      if (isUnset(value)) continue;
      Map<Setting, Object> map;
      try {
        map = SettingsTypeHandler.read(single(key, value).toString());
        checkType(setting, map.get(setting));
      } catch (IOException | RuntimeException ex) {
        problems.add(key + ": cannot be read, " + message(ex));
        continue;
      }
      JsonNode current;
      try {
        current = MAPPER.readTree(SettingsTypeHandler.write(map));
      } catch (IOException | RuntimeException ex) {
        problems.add(key + ": cannot be written, " + message(ex));
        continue;
      }
      String currentKey = current.fieldNames().next();
      if (!currentKey.equals(key)) {
        problems.add(key + ": not in its current form, the key is written as \"" + currentKey + "\"");
      }
      compare(key, value, current.get(currentKey), problems);
    }
    return problems;
  }

  /**
   * @return the stored object, or null if there is nothing to check
   */
  private static ObjectNode parse(@Nullable String json, List<String> problems) {
    if (Strings.isNullOrEmpty(json) || json.isBlank()) return null;
    JsonNode node;
    try {
      node = MAPPER.readTree(json);
    } catch (IOException e) {
      problems.add("settings: no valid JSON, " + message(e));
      return null;
    }
    if (node == null || node.isNull() || node.isMissingNode()) return null;
    if (!node.isObject()) {
      problems.add("settings: not a JSON object but " + node.getNodeType().name().toLowerCase());
      return null;
    }
    return (ObjectNode) node;
  }

  private static ObjectNode single(String key, JsonNode value) {
    ObjectNode node = MAPPER.createObjectNode();
    node.set(key, value);
    return node;
  }

  private static boolean isUnset(JsonNode value) {
    return value == null || value.isNull()
           || (value.isArray() && value.isEmpty())
           || (value.isTextual() && value.textValue().isEmpty());
  }

  /**
   * The value types a dataset setting reader leaves alone, converting only enums, dates, URIs and UUIDs.
   */
  private static void checkType(Setting setting, Object value) {
    if (setting.isMultiple()) {
      if (!(value instanceof List<?> list)) {
        throw new IllegalArgumentException("not a list");
      }
      for (Object v : list) {
        checkSingleType(setting, v);
      }
    } else {
      checkSingleType(setting, value);
    }
  }

  private static void checkSingleType(Setting setting, Object value) {
    Class<?> type = setting.getType();
    boolean ok;
    if (type.equals(Character.class)) {
      ok = value instanceof Character || (value instanceof String s && s.length() == 1);
    } else {
      ok = type.isInstance(value);
    }
    if (!ok) {
      throw new IllegalArgumentException("not a " + type.getSimpleName() + ": " + value);
    }
  }

  private static void compare(String key, JsonNode stored, @Nullable JsonNode current, List<String> problems) {
    boolean same;
    if (current == null) {
      same = false;
    } else if (stored.isArray() && current.isArray()) {
      same = asSet(stored).equals(asSet(current));
    } else {
      same = stored.equals(current);
    }
    if (!same) {
      problems.add(key + ": not in its current form, stored " + stored + ", current " + (current == null ? "nothing" : current));
    }
  }

  private static Set<JsonNode> asSet(JsonNode array) {
    Set<JsonNode> set = new HashSet<>();
    array.forEach(set::add);
    return set;
  }

  private static String message(Exception e) {
    if (e instanceof JsonProcessingException jpe && jpe.getOriginalMessage() != null) {
      return jpe.getOriginalMessage();
    }
    return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
  }
}
