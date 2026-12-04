package life.catalogue.db;

import life.catalogue.api.model.DSID;
import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SectorSettings;
import life.catalogue.api.vocab.EntityType;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.dao.DaoTestBase;
import life.catalogue.dao.SettingsCompliance;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.SectorMapperTest;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.apache.commons.io.IOUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Proves the backfill of the prod migration in dbschema.md, 2026-12-04: it turns the 15 setting columns of a sector
 * into settings the app reads back as they were and the compliance check accepts.
 */
public class SectorSettingsMigrationIT extends DaoTestBase {

  // the setting columns as dbschema.sql had them before they became sector.settings
  private static final String[] OLD_COLUMNS = {
    "DO $$ BEGIN CREATE TYPE SECTOR_AUTHORSHIPUPDATE AS ENUM ('NONE', 'MISSING', 'ALWAYS'); " +
      "EXCEPTION WHEN duplicate_object THEN null; END $$",
    "ALTER TABLE sector " +
      "ADD COLUMN IF NOT EXISTS authorship_update SECTOR_AUTHORSHIPUPDATE, " +
      "ADD COLUMN IF NOT EXISTS code NOMCODE, " +
      "ADD COLUMN IF NOT EXISTS ranks RANK[] DEFAULT '{}', " +
      "ADD COLUMN IF NOT EXISTS entities ENTITYTYPE[] DEFAULT NULL, " +
      "ADD COLUMN IF NOT EXISTS name_types NAMETYPE[] DEFAULT NULL, " +
      "ADD COLUMN IF NOT EXISTS name_status_exclusion NOMSTATUS[] DEFAULT NULL, " +
      "ADD COLUMN IF NOT EXISTS taxonomic_status_exclusion TAXONOMICSTATUS[] DEFAULT NULL, " +
      "ADD COLUMN IF NOT EXISTS extinct_filter BOOLEAN, " +
      "ADD COLUMN IF NOT EXISTS name_filter TEXT, " +
      "ADD COLUMN IF NOT EXISTS copy_according_to BOOLEAN, " +
      "ADD COLUMN IF NOT EXISTS remove_ordinals BOOLEAN, " +
      "ADD COLUMN IF NOT EXISTS create_implicit_names BOOLEAN, " +
      "ADD COLUMN IF NOT EXISTS issue_exclusion ISSUE[], " +
      "ADD COLUMN IF NOT EXISTS blocked_names TEXT[], " +
      "ADD COLUMN IF NOT EXISTS blocked_name_patterns TEXT[]"
  };
  private static final String[] DROP_OLD_COLUMNS = {
    "ALTER TABLE sector DROP COLUMN IF EXISTS authorship_update, DROP COLUMN IF EXISTS code, DROP COLUMN IF EXISTS ranks, " +
      "DROP COLUMN IF EXISTS entities, DROP COLUMN IF EXISTS name_types, DROP COLUMN IF EXISTS name_status_exclusion, " +
      "DROP COLUMN IF EXISTS taxonomic_status_exclusion, DROP COLUMN IF EXISTS extinct_filter, DROP COLUMN IF EXISTS name_filter, " +
      "DROP COLUMN IF EXISTS copy_according_to, DROP COLUMN IF EXISTS remove_ordinals, " +
      "DROP COLUMN IF EXISTS create_implicit_names, DROP COLUMN IF EXISTS issue_exclusion, " +
      "DROP COLUMN IF EXISTS blocked_names, DROP COLUMN IF EXISTS blocked_name_patterns",
    "DROP TYPE IF EXISTS SECTOR_AUTHORSHIPUPDATE"
  };
  private static final String SET_OLD_COLUMNS = "UPDATE sector SET " +
    "ranks = '{SPECIES,SUBSPECIES}', entities = '{NAME_USAGE,VERNACULAR}', name_types = '{SCIENTIFIC}', " +
    "taxonomic_status_exclusion = '{PROVISIONALLY_ACCEPTED}', issue_exclusion = '{ACCEPTED_NAME_MISSING}', " +
    "name_filter = '^A', extinct_filter = false, remove_ordinals = true, code = 'ZOOLOGICAL', " +
    "authorship_update = 'MISSING', blocked_names = '{Aus bus}', " +
    "name_status_exclusion = '{}', blocked_name_patterns = NULL " +
    "WHERE dataset_key = %s AND id = %s";

  @Before
  public void addOldColumns() throws Exception {
    execute(OLD_COLUMNS);
  }

  @After
  public void dropOldColumns() throws Exception {
    execute(DROP_OLD_COLUMNS);
  }

  private void execute(String... sqls) throws SQLException {
    try (var session = factory().openSession(true);
         Statement st = session.getConnection().createStatement()
    ) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private void backfill() throws Exception {
    String sql = IOUtils.toString(getClass().getResourceAsStream("/sql/sector-settings-backfill.sql"), StandardCharsets.UTF_8);
    execute(sql);
  }

  private Sector createWithoutSettings() {
    Sector s = SectorMapperTest.create();
    s.setSettings(null);
    mapper(SectorMapper.class).create(s);
    commit();
    return s;
  }

  private String rawSettings(DSID<Integer> key) throws SQLException {
    try (var session = factory().openSession(true);
         Statement st = session.getConnection().createStatement();
         ResultSet rs = st.executeQuery("SELECT settings::text FROM sector WHERE dataset_key = " + key.getDatasetKey() + " AND id = " + key.getId())
    ) {
      assertTrue(rs.next());
      return rs.getString(1);
    }
  }

  private Sector read(DSID<Integer> key) {
    try (var session = factory().openSession(true)) {
      return session.getMapper(SectorMapper.class).get(key);
    }
  }

  static SectorSettings expected() {
    var exp = new SectorSettings();
    exp.setRanks(EnumSet.of(Rank.SPECIES, Rank.SUBSPECIES));
    exp.setEntities(EnumSet.of(EntityType.NAME_USAGE, EntityType.VERNACULAR));
    exp.setNameTypes(EnumSet.of(NameType.SCIENTIFIC));
    exp.setTaxonomicStatusExclusion(EnumSet.of(TaxonomicStatus.PROVISIONALLY_ACCEPTED));
    exp.setIssueExclusion(EnumSet.of(Issue.ACCEPTED_NAME_MISSING));
    exp.setNameFilter("^A");
    exp.setExtinctFilter(false);
    exp.setRemoveOrdinals(true);
    exp.setCode(NomCode.ZOOLOGICAL);
    exp.setAuthorshipUpdate(Sector.AuthorshipUpdate.MISSING);
    exp.setBlockedNames(Set.of("Aus bus"));
    return exp;
  }

  @Test
  public void backfillWritesCompliantSettings() throws Exception {
    Sector s1 = createWithoutSettings();
    execute(String.format(SET_OLD_COLUMNS, s1.getDatasetKey(), s1.getId()));
    backfill();

    String raw = rawSettings(s1.getKey());
    assertEquals(raw, List.of(), SettingsCompliance.sectorSettings(raw));
    var settings = read(s1.getKey()).getSettings();
    assertEquals(expected(), settings);
    assertNull(settings.getNameStatusExclusion());
    assertNull(settings.getCopyAccordingTo());
    assertNull(settings.getCreateImplicitNames());
    assertNull(settings.getBlockedNamePatterns());

    // a sector the old app creates after the first run, and a change to the old columns of the first sector,
    // which the new app no longer reads
    Sector s2 = createWithoutSettings();
    execute(String.format(SET_OLD_COLUMNS, s2.getDatasetKey(), s2.getId()));
    execute("UPDATE sector SET ranks = '{GENUS}' WHERE dataset_key = " + s1.getDatasetKey() + " AND id = " + s1.getId());
    backfill();

    assertEquals(expected(), read(s2.getKey()).getSettings());
    assertEquals(List.of(), SettingsCompliance.sectorSettings(rawSettings(s2.getKey())));
    assertEquals(raw, rawSettings(s1.getKey()));
  }

  @Test
  public void backfillLeavesUnsetSectorsEmpty() throws Exception {
    Sector s = createWithoutSettings();
    backfill();
    assertEquals("{}", rawSettings(s.getKey()));
    assertEquals(new SectorSettings(), read(s.getKey()).getSettings());
  }
}
