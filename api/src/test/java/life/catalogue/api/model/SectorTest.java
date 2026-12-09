package life.catalogue.api.model;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.vocab.EntityType;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.api.vocab.TaxonomicStatus;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.util.EnumSet;
import java.util.Set;

import org.junit.Test;

import static org.junit.Assert.*;

public class SectorTest {

  static Sector full() {
    Sector s = new Sector();
    s.setDatasetKey(3);
    s.setId(17);
    s.setSubjectDatasetKey(1010);
    s.setMode(Sector.Mode.MERGE);
    var st = s.getSettings();
    st.setRanks(EnumSet.of(Rank.GENUS, Rank.SPECIES));
    st.setEntities(EnumSet.of(EntityType.NAME_USAGE, EntityType.VERNACULAR));
    st.setNameTypes(EnumSet.of(NameType.SCIENTIFIC));
    st.setNameStatusExclusion(EnumSet.of(NomStatus.CHRESONYM));
    st.setTaxonomicStatusExclusion(EnumSet.of(TaxonomicStatus.MISAPPLIED));
    st.setNameFilter("BOLD:.*");
    st.setExtinctFilter(false);
    st.setCopyAccordingTo(true);
    st.setRemoveOrdinals(true);
    st.setCreateImplicitNames(false);
    st.setCode(NomCode.ZOOLOGICAL);
    st.setAuthorshipUpdate(Sector.AuthorshipUpdate.MISSING);
    st.setIssueExclusion(EnumSet.of(Issue.DOUBTFUL_NAME));
    st.setBlockedNames(Set.of("Aus bus"));
    st.setBlockedNamePatterns(Set.of("^Incertae"));
    return s;
  }

  @Test
  public void copyIsDeep() {
    var s = full();
    var copy = new Sector(s);
    assertEquals(s, copy);
    assertEquals(s.getSettings(), copy.getSettings());
    assertNotSame(s.getSettings(), copy.getSettings());
    assertNotSame(s.getSettings().getRanks(), copy.getSettings().getRanks());
    // changing the copy leaves the original alone
    copy.getSettings().getRanks().add(Rank.FAMILY);
    assertFalse(s.getSettings().getRanks().contains(Rank.FAMILY));
  }

  @Test
  public void equalsSeesEverySetting() {
    var a = full();
    var b = full();
    b.getSettings().setCopyAccordingTo(false);
    assertNotEquals(a, b);
    b = full();
    b.getSettings().setRemoveOrdinals(null);
    assertNotEquals(a, b);
    b = full();
    b.getSettings().setBlockedNames(Set.of("Cus dus"));
    assertNotEquals(a, b);
    b = full();
    b.getSettings().setIssueExclusion(null);
    assertNotEquals(a, b);
    assertNotEquals(a.hashCode(), b.hashCode());
  }

  @Test
  public void settingsNeverNull() {
    var s = new Sector();
    assertNotNull(s.getSettings());
    assertNull(s.getSettings().getCopyAccordingTo());
    assertNull(s.getSettings().getAuthorshipUpdate());
    s.setSettings(null);
    assertNotNull(s.getSettings());
    assertEquals(new SectorSettings(), s.getSettings());
    var built = Sector.newBuilder().build();
    assertNotNull(built.getSettings());
    assertNull(built.getSettings().getCreateImplicitNames());
  }

  @Test
  public void builderWritesSettings() {
    var s = Sector.newBuilder()
      .ranks(EnumSet.of(Rank.SPECIES))
      .code(NomCode.BOTANICAL)
      .authorshipUpdate(Sector.AuthorshipUpdate.ALWAYS)
      .build();
    assertEquals(EnumSet.of(Rank.SPECIES), s.getSettings().getRanks());
    assertEquals(NomCode.BOTANICAL, s.getSettings().getCode());
    assertEquals(Sector.AuthorshipUpdate.ALWAYS, s.getSettings().getAuthorshipUpdate());
  }

  @Test
  public void builderCopiesGivenSettings() {
    var profile = new SectorSettings();
    profile.setCode(NomCode.ZOOLOGICAL);
    var s = Sector.newBuilder()
      .settings(profile)
      .ranks(EnumSet.of(Rank.SPECIES))
      .code(NomCode.BOTANICAL)
      .build();
    assertEquals(NomCode.BOTANICAL, s.getSettings().getCode());
    assertEquals(EnumSet.of(Rank.SPECIES), s.getSettings().getRanks());
    // the settings handed to the builder are left alone
    assertEquals(NomCode.ZOOLOGICAL, profile.getCode());
    assertNull(profile.getRanks());
  }

  @Test
  public void settingsAreNested() throws Exception {
    var s = new Sector();
    s.setId(1);
    s.getSettings().setRanks(EnumSet.of(Rank.SPECIES));
    s.getSettings().setCode(NomCode.ZOOLOGICAL);
    s.getSettings().setCreateImplicitNames(false);
    String json = ApiModule.MAPPER.writeValueAsString(s);
    var tree = ApiModule.MAPPER.readTree(json);
    assertTrue(tree.has("settings"));
    assertFalse(tree.has("ranks"));
    assertFalse(tree.has("code"));
    assertFalse(tree.has("createImplicitNames"));
    var settings = tree.get("settings");
    assertEquals(1, settings.get("ranks").size());
    assertEquals("species", settings.get("ranks").get(0).asText());
    assertEquals("zoological", settings.get("code").asText());
    assertFalse(settings.get("createImplicitNames").asBoolean());
    assertEquals(s, ApiModule.MAPPER.readValue(json, Sector.class));
    // a full sector survives the round trip
    json = ApiModule.MAPPER.writeValueAsString(full());
    assertEquals(full(), ApiModule.MAPPER.readValue(json, Sector.class));
  }

  @Test
  public void flatSettingsAreNotApplied() throws Exception {
    var s = ApiModule.MAPPER.readValue("{\"id\":1,\"ranks\":[\"species\"],\"code\":\"botanical\"}", Sector.class);
    assertEquals(1, (int) s.getId());
    assertNotNull(s.getSettings());
    assertNull(s.getSettings().getRanks());
    assertNull(s.getSettings().getCode());
    // but they are recorded, so saving the sector can refuse them
    assertEquals(Set.of("ranks", "code"), s.getFlatSettings());
  }

  @Test
  public void flatSettingsAreRecordedOnly() throws Exception {
    // the nested shape and other unknown properties record nothing
    var s = ApiModule.MAPPER.readValue("{\"id\":1,\"settings\":{\"ranks\":[\"species\"]},\"someFutureProperty\":2}", Sector.class);
    assertTrue(s.getFlatSettings().isEmpty());
    assertEquals(EnumSet.of(Rank.SPECIES), s.getSettings().getRanks());
    // the record is never serialized nor copied
    s = ApiModule.MAPPER.readValue("{\"id\":1,\"nameTypes\":[\"scientific\"]}", Sector.class);
    assertEquals(Set.of("nameTypes"), s.getFlatSettings());
    var tree = ApiModule.MAPPER.readTree(ApiModule.MAPPER.writeValueAsString(s));
    assertFalse(tree.has("flatSettings"));
    assertFalse(tree.has("nameTypes"));
    assertTrue(new Sector(s).getFlatSettings().isEmpty());
    assertEquals(s, new Sector(s));
  }

  @Test
  public void settingsJsonIgnoresUnknownProperties() throws Exception {
    var s = ApiModule.MAPPER.readValue("{\"ranks\":[\"genus\"],\"someFutureSetting\":true}", SectorSettings.class);
    assertEquals(EnumSet.of(Rank.GENUS), s.getRanks());
  }
}
