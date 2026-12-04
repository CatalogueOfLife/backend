package life.catalogue.dao;

import life.catalogue.api.jackson.ApiModule;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.Test;

import static org.junit.Assert.*;

public class SettingsReportTest {

  /**
   * The json GET and POST /admin/settings/check answer.
   */
  @Test
  public void json() throws Exception {
    var started = LocalDateTime.of(2026, 12, 4, 10, 0);
    var r = new SettingsReport(started, started.plusSeconds(3), 12, List.of(
      new SettingsReport.Problem("sector_profile", 3, 7, List.of("rank: unknown setting"))
    ));
    var json = ApiModule.MAPPER.readTree(ApiModule.MAPPER.writeValueAsString(r));
    assertEquals(12, json.get("checked").asInt());
    assertFalse(json.get("compliant").asBoolean());
    assertTrue(json.get("started").asText(), json.get("started").asText().startsWith("2026-12-04T10:00"));
    var p = json.get("problems").get(0);
    assertEquals("sector_profile", p.get("table").asText());
    assertEquals(3, p.get("datasetKey").asInt());
    assertEquals(7, p.get("id").asInt());
    assertEquals("rank: unknown setting", p.get("problems").get(0).asText());

    var compliant = new SettingsReport(started, started, 12, List.of());
    json = ApiModule.MAPPER.readTree(ApiModule.MAPPER.writeValueAsString(compliant));
    assertTrue(json.get("compliant").asBoolean());
  }
}
