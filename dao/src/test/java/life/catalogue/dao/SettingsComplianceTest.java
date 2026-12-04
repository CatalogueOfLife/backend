package life.catalogue.dao;

import life.catalogue.api.vocab.Frequency;
import life.catalogue.api.vocab.Setting;
import life.catalogue.db.type2.SettingsTypeHandler;

import org.gbif.nameparser.api.NomCode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import static org.junit.Assert.*;

public class SettingsComplianceTest {

  static void assertProblems(List<String> problems, String... keys) {
    assertEquals(problems.toString(), keys.length, problems.size());
    for (int i = 0; i < keys.length; i++) {
      final String key = keys[i];
      assertTrue(problems + " lacks " + key, problems.stream().anyMatch(p -> p.startsWith(key + ":")));
    }
  }

  @Test
  public void compliant() {
    assertProblems(SettingsCompliance.sectorSettings("{\"ranks\":[\"species\",\"genus\"],\"createImplicitNames\":false}"));
    assertProblems(SettingsCompliance.sectorSettings(
      "{\"code\":\"zoological\",\"authorshipUpdate\":\"missing\",\"taxonomicStatusExclusion\":[\"provisionally accepted\"]," +
      "\"blockedNames\":[\"Aus bus\"],\"nameFilter\":\"^A\",\"extinctFilter\":false}"));
  }

  @Test
  public void nullAndEmpty() {
    assertProblems(SettingsCompliance.sectorSettings(null));
    assertProblems(SettingsCompliance.sectorSettings(""));
    assertProblems(SettingsCompliance.sectorSettings("{}"));
    // null and empty mean not set, as they do for the reader
    assertProblems(SettingsCompliance.sectorSettings("{\"ranks\":[],\"nameFilter\":null}"));
  }

  @Test
  public void orderOfListsIgnored() {
    assertProblems(SettingsCompliance.sectorSettings("{\"ranks\":[\"genus\",\"species\"]}"));
    assertProblems(SettingsCompliance.sectorSettings("{\"ranks\":[\"species\",\"genus\"]}"));
  }

  @Test
  public void unknownKeys() {
    assertProblems(SettingsCompliance.sectorSettings("{\"rank\":[\"species\"],\"foo\":1}"), "rank", "foo");
  }

  @Test
  public void unknownEnumValue() {
    assertProblems(SettingsCompliance.sectorSettings("{\"ranks\":[\"specie\"]}"), "ranks");
    assertProblems(SettingsCompliance.sectorSettings("{\"code\":\"klingon\",\"ranks\":[\"genus\"]}"), "code");
  }

  @Test
  public void wrongType() {
    assertProblems(SettingsCompliance.sectorSettings("{\"createImplicitNames\":\"yes\"}"), "createImplicitNames");
    assertProblems(SettingsCompliance.sectorSettings("{\"ranks\":\"species\"}"), "ranks");
  }

  @Test
  public void notCurrentForm() {
    assertProblems(SettingsCompliance.sectorSettings("{\"ranks\":[\"SPECIES\"]}"), "ranks");
    assertProblems(SettingsCompliance.sectorSettings("{\"taxonomicStatusExclusion\":[\"provisionally_accepted\"]}"),
      "taxonomicStatusExclusion");
    assertProblems(SettingsCompliance.sectorSettings("{\"createImplicitNames\":\"true\"}"), "createImplicitNames");
  }

  @Test
  public void brokenRegex() {
    assertProblems(SettingsCompliance.sectorSettings("{\"nameFilter\":\"[a-\"}"), "nameFilter");
    assertProblems(SettingsCompliance.sectorSettings("{\"blockedNamePatterns\":[\"(x\"]}"), "blockedNamePatterns");
  }

  @Test
  public void noObject() {
    assertProblems(SettingsCompliance.sectorSettings("[1]"), "settings");
    assertProblems(SettingsCompliance.sectorSettings("{\"ranks\":"), "settings");
  }

  @Test
  public void datasetCompliant() throws Exception {
    Map<Setting, Object> map = new LinkedHashMap<>();
    map.put(Setting.IMPORT_FREQUENCY, Frequency.WEEKLY);
    map.put(Setting.NOMENCLATURAL_CODE, NomCode.BOTANICAL);
    map.put(Setting.BLOCK_MERGE_SYNCS, true);
    map.put(Setting.SYNC_SCHEDULER_SOURCES, List.of(3, 1));
    String json = SettingsTypeHandler.write(map);
    assertProblems(SettingsCompliance.datasetSettings(json));
    assertEquals(map, SettingsTypeHandler.read(json));
    assertProblems(SettingsCompliance.datasetSettings(null));
    assertProblems(SettingsCompliance.datasetSettings("{}"));
  }

  @Test
  public void datasetUnknownKey() throws Exception {
    String json = SettingsTypeHandler.write(Map.of(Setting.NOMENCLATURAL_CODE, NomCode.BOTANICAL));
    json = json.substring(0, json.length() - 1) + ",\"no such setting\":true}";
    assertProblems(SettingsCompliance.datasetSettings(json), "no such setting");
  }

  @Test
  public void datasetBadValue() throws Exception {
    String json = SettingsTypeHandler.write(Map.of(Setting.NOMENCLATURAL_CODE, NomCode.BOTANICAL));
    json = json.replace("botanical", "klingon");
    var problems = SettingsCompliance.datasetSettings(json);
    assertEquals(problems.toString(), 1, problems.size());
    String key = ApiModuleKey.of(Setting.NOMENCLATURAL_CODE);
    assertTrue(problems.toString(), problems.get(0).startsWith(key + ":"));
  }

  @Test
  public void datasetWrongType() throws Exception {
    String key = ApiModuleKey.of(Setting.BLOCK_MERGE_SYNCS);
    assertProblems(SettingsCompliance.datasetSettings("{\"" + key + "\":\"perhaps\"}"), key);
    key = ApiModuleKey.of(Setting.SYNC_SCHEDULER_SOURCES);
    assertProblems(SettingsCompliance.datasetSettings("{\"" + key + "\":7}"), key);
  }

  /**
   * The key a setting is written with. The writer does not look at the value.
   */
  static class ApiModuleKey {
    static String of(Setting s) throws Exception {
      String json = SettingsTypeHandler.write(Map.of(s, true));
      return json.substring(2, json.indexOf('"', 2));
    }
  }
}
