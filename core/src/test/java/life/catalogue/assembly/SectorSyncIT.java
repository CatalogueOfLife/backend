package life.catalogue.assembly;

import life.catalogue.TestDataRules;
import life.catalogue.api.model.*;
import life.catalogue.api.vocab.*;
import life.catalogue.dao.TaxonDao;
import life.catalogue.db.mapper.*;
import life.catalogue.junit.*;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.io.IOException;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.ibatis.session.SqlSession;
import org.junit.After;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

import static org.junit.Assert.*;

/**
 * Testing SectorSync but also SectorDelete and SectorDeleteFull.
 * The test takes some time and prepares various sources for all tests, hence we test deletions here too avoiding duplication of the time consuming overhead.
 *
 * Before we start any test we prepare the db with imports that can be reused across tests later on.
 */
public class SectorSyncIT extends SectorSyncTestBase {
  
  final static SqlSessionFactoryRule pg = new PgSetupRule(); // PgConnectionRule("col", "postgres", "postgres");
  final static TestDataRule dataRule = TestDataRules.syncs();
  final static TreeRepoRule treeRepoRule = new TreeRepoRule();
  final static NameMatchingRule matchingRule = new NameMatchingRule();
  final static SyncFactoryRule syncFactoryRule = new SyncFactoryRule();

  @ClassRule
  public final static TestRule classRules = RuleChain
      .outerRule(pg)
      .around(dataRule)
      .around(treeRepoRule)
      .around(matchingRule)
      .around(syncFactoryRule);

  TaxonDao tdao;
  TestDataRule draftRule;
  SectorProfile projectDefaults;


  @Before
  public void init () throws IOException, SQLException {
    // reset draft
    draftRule = TestDataRule.draft();
    draftRule.initSession();
    draftRule.truncateDraft();
    draftRule.loadData();
    // rematch draft
    matchingRule.rematch(draftRule.testData.key);
    tdao = syncFactoryRule.getTdao();

    // accordingTo syncs are off by default for the project
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var pm = session.getMapper(SectorProfileMapper.class);
      pm.deleteByDataset(Datasets.COL);
      projectDefaults = new SectorProfile();
      projectDefaults.setDatasetKey(Datasets.COL);
      projectDefaults.setTitle("Project defaults");
      projectDefaults.getSettings().setCopyAccordingTo(false);
      projectDefaults.applyUser(Users.TESTER);
      pm.create(projectDefaults);
    }
  }

  @After
  public void after () throws IOException, SQLException {
    //PgUtils.killAllConnections(draftRule.getSqlSession());
    draftRule.getSqlSession().close();
  }

  @Test
  public void accordingto() throws Exception {
    final int srcKey = dataRule.mapKey(DataFormat.COLDP, 14);
    final DSID<String> key = DSID.root(srcKey);
    final String rKey = "r456";
    final String uKey = "Culicidae-Culicinae-Culicini-Culex-americanus-d0be074c0";
    // create one species with according to
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var rm = session.getMapper(ReferenceMapper.class);
      var tm = session.getMapper(TaxonMapper.class);

      var r = new Reference();
      r.setId(rKey);
      r.setDatasetKey(srcKey);
      r.setCitation("Döring (1999): PonTaurus");
      r.applyUser(TestDataRule.TEST_USER);
      rm.create(r);

      var nu = tm.get(DSID.of(srcKey, uKey));
      nu.setAccordingToId(rKey);
      tm.update(nu);
    }

    print(Datasets.COL);
    print(srcKey);

    NameUsageBase src = getByName(srcKey, Rank.ORDER, "Diptera");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    // the sector leaves copyAccordingTo unset, so the project defaults profile decides
    final var sid = createSector(Sector.Mode.ATTACH, src, trg, s -> {
      s.getSettings().setRemoveOrdinals(true);
    });

    syncAll();
    assertTree("cat14b.txt");
    NameUsageBase u = getByName(Datasets.COL, Rank.SPECIES, "Culex americanus");
    assertNull(u.getAccordingToId());
    assertNull(u.getAccordingTo());

    // sync again but this time allow accordingTo
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      projectDefaults.getSettings().setCopyAccordingTo(true);
      session.getMapper(SectorProfileMapper.class).update(projectDefaults);
    }
    syncAll();
    assertTree("cat14b2.txt");
    u = getByName(Datasets.COL, Rank.SPECIES, "Culex americanus");
    assertNotNull(u.getAccordingToId());
    assertNotNull(u.getAccordingTo());

    // cleanup dataset which persists for all tests
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var tm = session.getMapper(TaxonMapper.class);
      var nu = tm.get(key.id(uKey));
      nu.setAccordingToId(null);
      tm.update(nu);

      session.getMapper(ReferenceMapper.class).delete(key.id(rKey));
    }
  }

  /**
   * Blocked names apply to attach sectors, too. A blocked taxon is skipped like any other filtered one:
   * its children attach to its parent, and the sector import counts it.
   */
  @Test
  public void attachBlockedNames() throws Exception {
    final int srcKey = dataRule.mapKey(DataFormat.COLDP, 14);
    NameUsageBase src = getByName(srcKey, Rank.ORDER, "Diptera");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    final var sid = createSector(Sector.Mode.ATTACH, src, trg, s -> {
      s.getSettings().setBlockedNames(Set.of("Culiciomyia"));
      s.getSettings().setBlockedNamePatterns(Set.of("Tinolestes\\)"));
      // implicit names would recreate the blocked subgenus as Culex (Culiciomyia) from its species' epithet,
      // as they do for a subgenus dropped by the rank filter
      s.getSettings().setCreateImplicitNames(false);
    });

    var imports = syncAll(null, null);
    var si = imports.stream().filter(i -> sid.getId().equals(i.getSectorKey())).findFirst().orElseThrow();
    assertEquals(2, (int) si.getIgnoredByReasonCount().get(IgnoreReason.BLOCKED_NAME));

    assertTrue(listByName(Datasets.COL, Rank.SUBGENUS, "Culiciomyia").isEmpty());
    assertTrue(listByName(Datasets.COL, Rank.SPECIES, "Culex (Tinolestes) latisquama").isEmpty());
    // the species of the blocked subgenus attach to its parent, the genus
    NameUsageBase azurini = getByName(Datasets.COL, Rank.SPECIES, "Culex (Culiciomyia) azurini");
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var parent = session.getMapper(NameUsageMapper.class).get(DSID.of(Datasets.COL, azurini.getParentId()));
      assertEquals(Rank.GENUS, parent.getRank());
      assertEquals("Culex", parent.getName().getScientificName());
    }
  }

  /**
   * A synced name without a names index match must not leave an empty match record in the project.
   */
  @Test
  public void unmatchedName() throws Exception {
    final int srcKey = dataRule.mapKey(DataFormat.COLDP, 14);
    final DSID<String> id = DSID.of(srcKey, "unmatchable");
    // add a species with a name the names index never accepts, as its label has no letters or digits.
    // Placeholder and informal names would not do, the test sectors ignore those name types
    var n = life.catalogue.api.TestEntityGenerator.newMinimalName(srcKey, id.getId(), "Culex unmatchable", Rank.SPECIES);
    n.setType(org.gbif.nameparser.api.NameType.OTHER);
    n.setGenus(null);
    n.setSpecificEpithet(null);
    n.setScientificName("???");
    var t = life.catalogue.api.TestEntityGenerator.newTaxon(n, id.getId(), getByName(srcKey, Rank.GENUS, "Culex").getId());
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      session.getMapper(life.catalogue.db.mapper.NameMapper.class).create(n);
      session.getMapper(life.catalogue.db.mapper.TaxonMapper.class).create(t);
    }
    try {
      NameUsageBase src = getByName(srcKey, Rank.ORDER, "Diptera");
      NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
      createSector(Sector.Mode.ATTACH, src, trg);
      // every sync verifies there are no empty name matches in the project
      syncAll();

    } finally {
      // the source dataset persists for all tests
      try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
        session.getMapper(life.catalogue.db.mapper.TaxonMapper.class).delete(id);
        session.getMapper(life.catalogue.db.mapper.NameMapper.class).delete(id);
      }
    }
  }

  /**
   * A merge must not create a ranked name the parser could not make sense of, like the TaiCOL family "0".
   * Once created, the merge patched the classification of the project genus below it and moved it under "0".
   * Virus names are OTHER too and must still merge.
   * https://github.com/CatalogueOfLife/data/issues/1730
   */
  @Test
  public void mergeIgnoresOtherNames() throws Exception {
    var culex = mergeFamilyZero(null);
    assertNull("family 0 must not be merged", getByName(Datasets.COL, Rank.FAMILY, "0"));
    assertEquals("Culex stays directly below Diptera", "diptera", culex.getParentId());
    assertNotNull("virus names are OTHER and must still merge", getByName(Datasets.COL, Rank.SPECIES, "Culex zero virus 1"));
    assertNull("unranked junk must not be merged", getByName(Datasets.COL, Rank.UNRANKED, "R ogas eurinus"));
  }

  /**
   * A profile default that admits OTHER names for every sector, as COL's "Project defaults" does, is no reviewed
   * exception for a sector and must not open the door to family "0". https://github.com/CatalogueOfLife/backend/issues/1636
   */
  @Test
  public void mergeIgnoresOtherNamesOfProfileDefaults() throws Exception {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      projectDefaults.getSettings().setNameTypes(Set.of(NameType.FORMULA, NameType.SCIENTIFIC, NameType.OTHER));
      session.getMapper(SectorProfileMapper.class).update(projectDefaults);
    }
    var culex = mergeFamilyZero(null);
    assertNull("family 0 must not be merged", getByName(Datasets.COL, Rank.FAMILY, "0"));
    assertEquals("Culex stays directly below Diptera", "diptera", culex.getParentId());
    assertNotNull("virus names are OTHER and must still merge", getByName(Datasets.COL, Rank.SPECIES, "Culex zero virus 1"));
  }

  /**
   * An explicit sector name type filter has the final say and can still merge OTHER names.
   */
  @Test
  public void mergeOtherNamesIfConfigured() throws Exception {
    var culex = mergeFamilyZero(Set.of(NameType.SCIENTIFIC, NameType.OTHER));
    var zero = getByName(Datasets.COL, Rank.FAMILY, "0");
    assertNotNull("family 0 is merged when the sector asks for OTHER names", zero);
    assertEquals(zero.getId(), culex.getParentId());
    // unranked names have to be OTU style identifiers, an OTHER name filter does not change that
    assertNull("unranked junk must not be merged", getByName(Datasets.COL, Rank.UNRANKED, "R ogas eurinus"));
  }

  /**
   * Places a family "0" between Diptera and Culex in the source, plus an unranked OTHER name below Culex,
   * merges it into a project that has Culex directly below Diptera and returns the project's Culex afterwards. All source changes are reverted, the source persists for all tests.
   */
  private NameUsageBase mergeFamilyZero(Set<NameType> nameTypes) throws Exception {
    final int srcKey = dataRule.mapKey(DataFormat.COLDP, 14);
    final var srcDiptera = getByName(srcKey, Rank.ORDER, "Diptera");
    final var srcCulex = getByName(srcKey, Rank.GENUS, "Culex");
    final String culexParentID = srcCulex.getParentId();
    final DSID<String> zeroID = DSID.of(srcKey, "zero");
    final DSID<String> virusID = DSID.of(srcKey, "zero-virus");
    final DSID<String> junkID = DSID.of(srcKey, "zero-junk");

    var zero = life.catalogue.api.TestEntityGenerator.newMinimalName(srcKey, zeroID.getId(), "Zero", Rank.FAMILY);
    zero.setUninomial(null);
    zero.setScientificName("0");
    zero.setType(NameType.OTHER);
    zero.setCode(null);
    var virus = life.catalogue.api.TestEntityGenerator.newMinimalName(srcKey, virusID.getId(), "Culex zero virus 1", Rank.SPECIES);
    virus.setGenus(null);
    virus.setSpecificEpithet(null);
    virus.setInfraspecificEpithet(null);
    virus.setScientificName("Culex zero virus 1");
    virus.setType(NameType.OTHER);
    virus.setCode(NomCode.VIRUS);
    // unparsable garbage as sector 63980 has it. It used to pass as an OTU, which name-parser v4 typed OTHER
    var junk = life.catalogue.api.TestEntityGenerator.newMinimalName(srcKey, junkID.getId(), "Junk", Rank.UNRANKED);
    junk.setUninomial(null);
    junk.setScientificName("R ogas eurinus");
    junk.setType(NameType.OTHER);
    junk.setCode(NomCode.ZOOLOGICAL);
    // the project already has Culex, directly below the order
    var diptera = life.catalogue.api.TestEntityGenerator.newMinimalName(Datasets.COL, "diptera", "Diptera", Rank.ORDER);
    var culex = life.catalogue.api.TestEntityGenerator.newMinimalName(Datasets.COL, "culex", "Culex", Rank.GENUS);
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var nm = session.getMapper(NameMapper.class);
      var tm = session.getMapper(TaxonMapper.class);
      nm.create(zero);
      tm.create(life.catalogue.api.TestEntityGenerator.newTaxon(zero, zeroID.getId(), srcDiptera.getId()));
      nm.create(virus);
      tm.create(life.catalogue.api.TestEntityGenerator.newTaxon(virus, virusID.getId(), srcCulex.getId()));
      nm.create(junk);
      tm.create(life.catalogue.api.TestEntityGenerator.newTaxon(junk, junkID.getId(), srcCulex.getId()));
      session.getMapper(NameUsageMapper.class).updateParentId(srcCulex, zeroID.getId(), Users.TESTER);
      nm.create(diptera);
      tm.create(life.catalogue.api.TestEntityGenerator.newTaxon(diptera, diptera.getId(), getByName(Datasets.COL, Rank.CLASS, "Insecta").getId()));
      nm.create(culex);
      tm.create(life.catalogue.api.TestEntityGenerator.newTaxon(culex, culex.getId(), diptera.getId()));
    }
    matchingRule.rematch(Datasets.COL);
    try {
      createSector(Sector.Mode.MERGE, srcKey, srcDiptera, getByID("diptera"), s -> {
        s.getSettings().setNameTypes(nameTypes);
        s.getSettings().setRanks(Set.of(Rank.ORDER, Rank.FAMILY, Rank.GENUS, Rank.SPECIES, Rank.UNRANKED));
        disableAutoBlocking(s);
      });
      syncMergesOnly();
      print(Datasets.COL);
      return getByID("culex");

    } finally {
      try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
        session.getMapper(NameUsageMapper.class).updateParentId(srcCulex, culexParentID, Users.TESTER);
        var nm = session.getMapper(NameMapper.class);
        var tm = session.getMapper(TaxonMapper.class);
        for (var id : List.of(junkID, virusID, zeroID)) {
          tm.delete(id);
          nm.delete(id);
        }
      }
    }
  }

  /**
   * https://github.com/gbif/checklistbank/issues/187
   */
  @Test
  public void culex() throws Exception {
    final int srcKey = dataRule.mapKey(DataFormat.COLDP, 14);
    print(Datasets.COL);
    print(srcKey);

    NameUsageBase src = getByName(srcKey, Rank.ORDER, "Diptera");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    createSector(Sector.Mode.ATTACH, src, trg);

    syncAll();
    assertTree("cat14b.txt");
  }

  /**
   * https://github.com/CatalogueOfLife/testing/issues/189
   */
  @Test
  public void wcvpInfraspecies() throws Exception {
    final int srcKey = dataRule.mapKey(DataFormat.COLDP, 22);
    print(Datasets.COL);
    print(srcKey);

    NameUsageBase src = getByName(srcKey, Rank.FAMILY, "Acoraceae");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    createSector(Sector.Mode.ATTACH, src, trg);

    syncAll();
    assertTree("cat22.txt");
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1230
   */
  /**
   * A sync validates every name it copies but used to throw those issues away,
   * so the live project showed no name issues at all between releases.
   */
  @Test
  public void nameIssuesStoredBySync() throws Exception {
    // ATTACH sector, copied by the TreeCopyHandler
    final int srcKey = dataRule.mapKey(DataFormat.COLDP, 14);
    stripAuthorship(srcKey, "Culicidae-Culicinae-Culicini-Culex-americanus-d0be074c0");

    NameUsageBase src = getByName(srcKey, Rank.ORDER, "Diptera");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    createSector(Sector.Mode.ATTACH, src, trg);
    syncAll();

    assertIssue(getByName(Datasets.COL, Rank.SPECIES, "Culex americanus"), Issue.MISSING_AUTHORSHIP);

    // MERGE sector, created by the TreeMergeHandler
    final int mergeKey = dataRule.mapKey(DataFormat.COLDP, 35);
    stripAuthorship(mergeKey, "s2");

    NameUsageBase msrc = getByName(mergeKey, Rank.FAMILY, "Chrysomelidae");
    createSector(Sector.Mode.MERGE, msrc, trg, s -> {
      s.getSettings().setRanks(Set.of(Rank.FAMILY, Rank.GENUS, Rank.SUBGENUS, Rank.SPECIES));
    });
    syncMergesOnly();

    assertIssue(getByName(Datasets.COL, Rank.SPECIES, "Chaetocnema (Chaetocnema) babai"), Issue.MISSING_AUTHORSHIP);
  }

  void assertIssue(NameUsageBase u, Issue issue) {
    assertNotNull(u);
    var v = getSource(DSID.of(Datasets.COL, u.getId()));
    assertNotNull("no verbatim source for " + u.getLabel(), v);
    assertTrue("missing " + issue + " on " + u.getLabel() + ", found " + v.getIssues(), v.getIssues().contains(issue));
  }

  private void stripAuthorship(int datasetKey, String nameID) {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var nm = session.getMapper(NameMapper.class);
      Name n = nm.get(DSID.of(datasetKey, nameID));
      assertNotNull("no name " + nameID + " in dataset " + datasetKey, n);
      n.setAuthorship(null);
      n.setCombinationAuthorship(new org.gbif.nameparser.api.Authorship());
      n.setBasionymAuthorship(new org.gbif.nameparser.api.Authorship());
      nm.update(n);
    }
  }

  @Test
  public void subgenera() throws Exception {
    final int srcKey1 = dataRule.mapKey(DataFormat.COLDP, 34);
    print(Datasets.COL);
    print(srcKey1);

    NameUsageBase src = getByName(srcKey1, Rank.ORDER, "Coleoptera");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    createSector(Sector.Mode.ATTACH, src, trg);

    syncAll();
    assertTree("cat34.txt");

    final int srcKey2 = dataRule.mapKey(DataFormat.COLDP, 35);
    src = getByName(srcKey2, Rank.FAMILY, "Chrysomelidae");
    trg = getByName(Datasets.COL, Rank.FAMILY, "Chrysomelidae");
    createSector(Sector.Mode.MERGE, src, trg, s -> {
      s.getSettings().setRanks(Set.of(Rank.FAMILY, Rank.GENUS, Rank.SUBGENUS, Rank.SPECIES, Rank.SUBSPECIES));
    });
    print(srcKey2);

    syncAll();
    assertTree("cat34-35.txt");
  }

  /**
   * A merge sector that syncs no usage entities inserts nothing, so it must not be auto blocked by the
   * subject of an attach sector reading the same source - it would silently sync an empty tree.
   * https://github.com/CatalogueOfLife/backend/issues/1576
   */
  @Test
  public void vernacularOnlyMergeNotBlockedByAttach() throws Exception {
    final int srcKey = dataRule.mapKey(DataFormat.ACEF, 1);

    NameUsageBase src = getByName(srcKey, Rank.ORDER, "Fabales");
    NameUsageBase trg = getByName(Datasets.COL, Rank.PHYLUM, "Tracheophyta");
    // attach the entire Fabales subtree, but deliberately without any vernacular names
    createSector(Sector.Mode.ATTACH, src, trg, s -> s.getSettings().setEntities(Set.of(EntityType.NAME_USAGE)));
    syncAll();

    Taxon glycine = getDraftTaxonBySourceID(srcKey, "13287"); // Glycine max
    assertTrue(listVernaculars(glycine).isEmpty());

    // give the source vernaculars verbatim records, as an import does
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true);
         var st = session.getConnection().createStatement()) {
      st.execute("INSERT INTO verbatim (id, dataset_key, type) VALUES (999001, " + srcKey + ", 'VernacularName')");
      st.execute("UPDATE vernacular_name SET verbatim_key = 999001 WHERE dataset_key = " + srcKey);
    }

    // a vernacular only merge sector on the very same source, covering the very same subtree
    createSector(Sector.Mode.MERGE, srcKey, null, null, s -> {
      s.getSettings().setEntities(Set.of(EntityType.VERNACULAR));
      s.getSettings().setRanks(Set.of(Rank.SPECIES, Rank.SUBSPECIES, Rank.VARIETY));
    });
    syncMergesOnly();

    var names = vernacularNames(glycine);
    assertFalse("the merge sector was blocked and synced an empty tree", names.isEmpty());
    assertTrue(names.contains("Sojabohne"));
    assertTrue(names.contains("Glicine"));
    assertTrue(names.contains("Bhat"));
    // the verbatim record of a source vernacular belongs to the source, a project has none
    var srcGlycine = listVernaculars(DSID.of(srcKey, "13287"));
    assertFalse(srcGlycine.isEmpty());
    assertTrue("the source vernaculars must have verbatim records for this to test anything",
      srcGlycine.stream().allMatch(vn -> vn.getVerbatimKey() != null));
    for (VernacularName vn : listVernaculars(glycine)) {
      assertNull(vn.getName() + " carries the verbatim key of its source", vn.getVerbatimKey());
      assertNotNull(vn.getName() + " lacks its verbatim source", vn.getVerbatimSourceKey());
    }
  }

  /**
   * The counterpart of {@link #vernacularOnlyMergeNotBlockedByAttach()}: a merge sector that does sync usages
   * can duplicate an attach sectors subtree, so it stays auto blocked. The COL project relies on this for the
   * few sources that carry both attach and merge sectors.
   */
  @Test
  public void usageMergeStaysBlockedByAttach() throws Exception {
    final int srcKey = dataRule.mapKey(DataFormat.ACEF, 1);

    NameUsageBase src = getByName(srcKey, Rank.ORDER, "Fabales");
    NameUsageBase trg = getByName(Datasets.COL, Rank.PHYLUM, "Tracheophyta");
    createSector(Sector.Mode.ATTACH, src, trg, s -> s.getSettings().setEntities(Set.of(EntityType.NAME_USAGE)));
    syncAll();

    Taxon glycine = getDraftTaxonBySourceID(srcKey, "13287"); // Glycine max
    assertTrue(listVernaculars(glycine).isEmpty());

    createSector(Sector.Mode.MERGE, srcKey, null, null, s -> {
      s.getSettings().setEntities(Set.of(EntityType.NAME_USAGE, EntityType.VERNACULAR));
      s.getSettings().setRanks(Set.of(Rank.SPECIES, Rank.SUBSPECIES, Rank.VARIETY));
    });
    syncMergesOnly();

    assertTrue("the attached subtree must stay shielded from a usage syncing merge sector", listVernaculars(glycine).isEmpty());
  }

  private static List<VernacularName> listVernaculars(DSID<String> usage) {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      return session.getMapper(VernacularNameMapper.class).listByTaxon(usage);
    }
  }

  private static Set<String> vernacularNames(DSID<String> usage) {
    Set<String> names = new HashSet<>();
    for (VernacularName vn : listVernaculars(usage)) {
      names.add(vn.getName());
    }
    return names;
  }

  @Test
  public void test1_5_6() throws Exception {
    final int srcKey1 = dataRule.mapKey(DataFormat.ACEF, 1);
    final int srcKey2 = dataRule.mapKey(DataFormat.ACEF, 5);
    final int srcKey3 = dataRule.mapKey(DataFormat.ACEF, 6);
    print(Datasets.COL);
    print(srcKey1);
    print(srcKey2);
    print(srcKey3);
  
    NameUsageBase src = getByName(srcKey1, Rank.ORDER, "Fabales");
    NameUsageBase trg = getByName(Datasets.COL, Rank.PHYLUM, "Tracheophyta");
    DSID<Integer> s1 = DSID.copy(createSector(Sector.Mode.ATTACH, src, trg));
  
    src = getByName(srcKey2, Rank.CLASS, "Insecta");
    trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    createSector(Sector.Mode.UNION, src, trg);
  
    src = getByName(srcKey3, Rank.FAMILY, "Theridiidae");
    trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    createSector(Sector.Mode.ATTACH, src, trg);

    syncAll();
    assertTree("cat1_5_6.txt");
  
    Taxon vogelii = (Taxon) getByName(Datasets.COL, Rank.SUBSPECIES, "Astragalus vogelii subsp. vogelii");
    assertEquals(s1, vogelii.getSectorDSID());
    assertHasVerbatimSource(vogelii, "5177");

    Taxon sp = (Taxon) getByID(vogelii.getParentId());
    assertEquals(Origin.SOURCE, vogelii.getOrigin());
    assertHasVerbatimSource(sp, "5175");

    UsageInfo ti = tdao.getUsageInfo(sp);

    Reference r = ti.getReference(sp.getName().getPublishedInId());
    assertEquals(sp.getDatasetKey(), r.getDatasetKey());
    assertEquals(sp.getSectorKey(), r.getSectorKey());
    assertEquals("Greuter,W. et al. (1989). Med-Checklist Vol.4 (Published).", r.getCitation());
    assertEquals(2, ti.getReferences().size());

    Taxon t = getDraftTaxonBySourceID(srcKey1, "13287");
    assertEquals(Datasets.COL, (int) t.getDatasetKey());
    // 19 vernaculars, 5 distinct refs
    ti = tdao.getUsageInfo(t);
    assertEquals(19, ti.getVernacularNames().size());
    Set<String> keys = new HashSet<>();
    for (VernacularName vn : ti.getVernacularNames()) {
      assertEquals(Datasets.COL, (int) vn.getDatasetKey());
      assertNotNull(vn.getName());
      if (vn.getReferenceId() != null) {
        r = ti.getReference(vn.getReferenceId());
        keys.add(r.getId());
        assertEquals(Datasets.COL, (int) r.getDatasetKey());
        assertEquals(t.getSectorKey(), r.getSectorKey());
        assertNotNull(r.getCitation());
      }
    }
    assertEquals(5, keys.size());
  }
  
  /**
   * https://github.com/Sp2000/colplus-backend/issues/493
   */
  @Test
  public void testDecisions() throws Exception {
    final int d4key = dataRule.mapKey(DataFormat.COLDP, 4);
    print(Datasets.COL);
    print(d4key);

    NameUsageBase coleoptera = getByName(d4key, Rank.ORDER, "Coleoptera");
    NameUsageBase insecta = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    createSector(Sector.Mode.ATTACH, coleoptera, insecta);
    createDecision(d4key, simple(coleoptera), EditorialDecision.Mode.UPDATE, null, null, true);

    NameUsageBase src = getByID(d4key, "12");
    createDecision(d4key, simple(src), EditorialDecision.Mode.BLOCK, null, null, null);


    src = getByID(d4key, "11");
    Name newName = new Name();
    newName.setScientificName("Euplectus cavicollis");
    newName.setAuthorship("LeConte, J. L., 1878");
    createDecision(d4key, simple(src), EditorialDecision.Mode.UPDATE, newName, null, false);
    
    syncAll();
    assertTree("cat4.txt");
  
    NameUsageBase eucav = getByName(Datasets.COL, Rank.SPECIES, "Euplectus cavicollis");
    assertEquals("Euplectus cavicollis", eucav.getName().getScientificName());
    assertEquals("LeConte, J. L., 1878", eucav.getName().getAuthorship());
    assertEquals(NameType.SCIENTIFIC, eucav.getName().getType());
  }

  /**
   * https://github.com/CatalogueOfLife/data/issues/593#issuecomment-1833491252
   */
  @Test
  public void syn2accDecision() throws Exception {
    final int dkey = 102;
    print(dkey);

    NameUsageBase subject = getByName(dkey, Rank.FAMILY, "Fabaceae");
    NameUsageBase target = getByName(Datasets.COL, Rank.PHYLUM, "Tracheophyta");
    createSector(Sector.Mode.ATTACH, subject, target);

    NameUsageBase src = getByName(dkey, Rank.SPECIES, "Acacia riparioides");
    createDecision(dkey, simple(src), EditorialDecision.Mode.UPDATE, null, TaxonomicStatus.ACCEPTED, null);

    src = getByName(dkey, Rank.SUBSPECIES, "Astragalus caprinus subsp. lanigerus");
    createDecision(dkey, simple(src), EditorialDecision.Mode.UPDATE, null, TaxonomicStatus.ACCEPTED, null);

    src = getByName(dkey, Rank.VARIETY, "Astragalus caprinus var. hirsutus");
    createDecision(dkey, simple(src), EditorialDecision.Mode.UPDATE, null, TaxonomicStatus.ACCEPTED, null);

    syncAll();
    assertTree("cat1.txt");
  }

  /**
   * Nested sectors
   * see https://github.com/Sp2000/colplus-backend/issues/438
   */
  @Test
  public void test6_11() throws Exception {
    final int d1key = dataRule.mapKey(DataFormat.ACEF, 6);
    final int d2key = dataRule.mapKey(DataFormat.ACEF, 11);
    print(Datasets.COL);
    print(d1key);
    print(d2key);
    
    NameUsageBase src = getByName(d1key, Rank.FAMILY, "Theridiidae");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    final DSID<Integer> s1 = createSector(Sector.Mode.ATTACH, src, trg);
    
    src = getByName(d2key, Rank.GENUS, "Dectus");
    // target without id so far
    final DSID<Integer> s2 = DSID.copy(createSector(Sector.Mode.ATTACH, src.getDatasetKey(), simple(src),
      SimpleNameLink.of("Theridiidae", Rank.FAMILY)
    ));
  
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      Sector s = sm.get(s1);
      sync(s);
      
      // update sector with now existing Theridiidae key
      NameUsageBase ther = getByName(Datasets.COL, Rank.FAMILY, "Theridiidae");
      assertNotNull(ther);
      s = sm.get(s2);
      s.getTarget().setId(ther.getId());
      sm.update(s);

      sync(s);

      NameUsageBase u = getByName(Datasets.COL, Rank.SPECIES, "Dectus mascha");
      assertNotNull(u);
      assertEquals(u.getSectorDSID(), s2);
      assertTree("cat6_11.txt");
      
      // make sure that we can resync and still get the same results with the nested sector
      s = sm.get(s1);
      sync(s);
      assertTree("cat6_11.txt");
    }
  }
  
  /**
   * Deletion of nested sectors
   */
  @Test
  public void testDeletionFull() throws Exception {
    final int d1key = dataRule.mapKey(DataFormat.ACEF, 5);
    final int d2key = dataRule.mapKey(DataFormat.ACEF, 6);
    final int d3key = dataRule.mapKey(DataFormat.ACEF, 11);
    print(Datasets.COL);
    print(d1key);
    print(d2key);
    print(d3key);
  
    NameUsageBase src = getByName(d1key, Rank.CLASS, "Insecta");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    final DSID<Integer> s5 = createSector(Sector.Mode.UNION, src, trg);

    src = getByName(d2key, Rank.FAMILY, "Theridiidae");
    trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    final DSID<Integer> s6 = createSector(Sector.Mode.ATTACH, src, trg);
    
    src = getByName(d3key, Rank.GENUS, "Dectus");
    // target without id so far
    final DSID<Integer> s11 = createSector(Sector.Mode.ATTACH, src.getDatasetKey(), simple(src),
      SimpleNameLink.of("Theridiidae", Rank.FAMILY)
    );
    
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      sync(sm.get(s5));
      sync(sm.get(s6));
      
      // update sector with now existing Theridiidae key
      NameUsageBase ther = getByName(Datasets.COL, Rank.FAMILY, "Theridiidae");
      Sector s = sm.get(s11);
      s.getTarget().setId(ther.getId());
      sm.update(s);
      
      sync(s);
      assertTree("cat5_6_11.txt");
      
      // first we delete the merged sector which should have no nested sectors
      deleteFull(sm.get(s5));
      assertTree("cat5_6_11_delete_full_5.txt");
  
      // now we delete Theridiidae with its nested genus Dectus
      deleteFull(sm.get(s6));
      assertTree("cat5_6_11_delete_full_5_6.txt");
    }
  }

  /**
   * A sector whose target is one of its own usages is its own child sector.
   * The recursive deletion used to call itself forever until the stack overflowed - which on prod corrupted a pooled
   * connection and left the job hanging for two days (project 315654, sector 4).
   */
  @Test(timeout = 300_000)
  public void testDeletionFullSelfTarget() throws Exception {
    final int d2key = dataRule.mapKey(DataFormat.ACEF, 6);
    final int d3key = dataRule.mapKey(DataFormat.ACEF, 11);

    NameUsageBase src = getByName(d2key, Rank.FAMILY, "Theridiidae");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    final DSID<Integer> s6 = createSector(Sector.Mode.ATTACH, src, trg);

    src = getByName(d3key, Rank.GENUS, "Dectus");
    final DSID<Integer> s11 = createSector(Sector.Mode.ATTACH, src.getDatasetKey(), simple(src),
      SimpleNameLink.of("Theridiidae", Rank.FAMILY)
    );

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      sync(sm.get(s6));

      // both sectors now target the Theridiidae that s6 itself synced
      NameUsageBase ther = getByName(Datasets.COL, Rank.FAMILY, "Theridiidae");
      assertEquals(s6.getId(), ther.getSectorKey());
      Sector s = sm.get(s11);
      s.getTarget().setId(ther.getId());
      sm.update(s);
      sync(s);

      s = sm.get(s6);
      s.getTarget().setId(ther.getId());
      sm.update(s);

      SectorDeleteFull sd = SyncFactoryRule.getFactory().deleteFull(sm.get(s6), null, TestDataRule.TEST_USER.getKey());
      sd.run();
      assertEquals(JobStatus.FINISHED, sd.getStatus());
      assertNull(sm.get(s6));
      assertNull(sm.get(s11));
      assertTree("cat5_6_11_delete_full_5_6.txt");
    }
  }

  /**
   * Deletion of nested sectors only removing species
   */
  @Test
  public void testDeletion() throws Exception {
    final int d1key = dataRule.mapKey(DataFormat.ACEF, 5);
    final int d2key = dataRule.mapKey(DataFormat.ACEF, 6);
    final int d3key = dataRule.mapKey(DataFormat.ACEF, 11);
    print(Datasets.COL);
    print(d1key);
    print(d2key);
    print(d3key);

    NameUsageBase src = getByName(d1key, Rank.CLASS, "Insecta");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    final DSID<Integer> s5 = createSector(Sector.Mode.UNION, src, trg);

    src = getByName(d2key, Rank.FAMILY, "Theridiidae");
    trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    final DSID<Integer> s6 = createSector(Sector.Mode.ATTACH, src, trg);

    src = getByName(d3key, Rank.GENUS, "Dectus");
    // target without id so far
    final DSID<Integer> s11 = createSector(Sector.Mode.ATTACH, src.getDatasetKey(), simple(src),
      SimpleNameLink.of("Theridiidae", Rank.FAMILY)
    );

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      sync(sm.get(s5));
      sync(sm.get(s6));

      // update sector with now existing Theridiidae key
      NameUsageBase ther = getByName(Datasets.COL, Rank.FAMILY, "Theridiidae");
      Sector s = sm.get(s11);
      s.getTarget().setId(ther.getId());
      sm.update(s);

      sync(s);
      assertTree("cat5_6_11.txt");

      // first we delete the merged sector which should have no nested sectors
      delete(sm.get(s5));
      assertTree("cat5_6_11_delete_5.txt");

      // now we delete Theridiidae with its nested genus Dectus
      delete(sm.get(s6));
      assertTree("cat5_6_11_delete_5_6.txt");
    }
  }

  /**
   * Taxon properties of deleted usages must be removed too, as they reference the usage by a foreign key.
   */
  @Test
  public void testDeletionWithTaxonProperty() throws Exception {
    final int d2key = dataRule.mapKey(DataFormat.ACEF, 6);
    NameUsageBase src = getByName(d2key, Rank.FAMILY, "Theridiidae");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    final DSID<Integer> s6 = createSector(Sector.Mode.ATTACH, src, trg);

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      sync(sm.get(s6));

      NameUsageBase sp = getByName(Datasets.COL, Rank.SPECIES, "Latrodectus hesperus");
      var tp = new TaxonProperty();
      tp.setDatasetKey(Datasets.COL);
      tp.setSectorKey(s6.getId());
      tp.setProperty("size");
      tp.setValue("12mm");
      tp.applyUser(TestDataRule.TEST_USER);
      var tpm = session.getMapper(TaxonPropertyMapper.class);
      tpm.create(tp, sp.getId());
      assertEquals(1, tpm.listByTaxon(sp).size());

      delete(sm.get(s6));
      assertNull(sm.get(s6));
      assertTrue(tpm.listByTaxon(sp).isEmpty());
    }
  }

  /**
   * Species interactions are copied with their related taxon if that was synced too, otherwise with just its name.
   */
  @Test
  public void speciesInteractions() throws Exception {
    final int d2key = dataRule.mapKey(DataFormat.ACEF, 6);
    NameUsageBase src = getByName(d2key, Rank.FAMILY, "Theridiidae");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    final DSID<Integer> s6 = createSector(Sector.Mode.ATTACH, src, trg);

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      // external source datasets have no id sequences
      session.getMapper(DatasetPartitionMapper.class).createSequences(d2key);
      var sim = session.getMapper(SpeciesInteractionMapper.class);
      final var hesperus = getByName(d2key, Rank.SPECIES, "Latrodectus hesperus");
      final var mactans = getByName(d2key, Rank.SPECIES, "Latrodectus mactans");
      // outside of the sector
      final var arthropoda = getByName(d2key, Rank.PHYLUM, "Arthropoda");
      sim.create(interaction(d2key, SpeciesInteractionType.EATS, hesperus, mactans));
      sim.create(interaction(d2key, SpeciesInteractionType.PARASITE_OF, mactans, arthropoda));

      SectorMapper sm = session.getMapper(SectorMapper.class);
      sync(sm.get(s6));

      final var hesperus2 = getByName(Datasets.COL, Rank.SPECIES, "Latrodectus hesperus");
      final var mactans2 = getByName(Datasets.COL, Rank.SPECIES, "Latrodectus mactans");
      var sis = sim.listByTaxon(hesperus2);
      assertEquals(1, sis.size());
      assertEquals(SpeciesInteractionType.EATS, sis.getFirst().getType());
      assertEquals(mactans2.getId(), sis.getFirst().getRelatedTaxonId());
      assertEquals(s6.getId(), sis.getFirst().getSectorKey());

      sis = sim.listByTaxon(mactans2);
      assertEquals(1, sis.size());
      assertNull(sis.getFirst().getRelatedTaxonId());
      assertEquals("Arthropoda", sis.getFirst().getRelatedTaxonScientificName());

      // a resync replaces them
      sync(sm.get(s6));
      final var hesperus3 = getByName(Datasets.COL, Rank.SPECIES, "Latrodectus hesperus");
      assertEquals(1, sim.listByTaxon(hesperus3).size());
    }
  }

  static SpeciesInteraction interaction(int datasetKey, SpeciesInteractionType type, NameUsageBase taxon, NameUsageBase related) {
    var si = new SpeciesInteraction();
    si.setDatasetKey(datasetKey);
    si.setType(type);
    si.setTaxonId(taxon.getId());
    si.setRelatedTaxonId(related.getId());
    si.applyUser(TestDataRule.TEST_USER);
    return si;
  }

  @Test
  public void testImplicitGenus() throws Exception {
    final int d1key = dataRule.mapKey(DataFormat.COLDP, 0);
    final int d2key = dataRule.mapKey(DataFormat.COLDP, 2);
    print(Datasets.COL);
    print(d1key);
    print(d2key);
    
    NameUsageBase asteraceae   = getByName(d1key, Rank.FAMILY, "Asteraceae");
    NameUsageBase tracheophyta = getByName(Datasets.COL, Rank.PHYLUM, "Tracheophyta");
    createSector(Sector.Mode.ATTACH, asteraceae, tracheophyta);
  
    NameUsageBase coleoptera = getByName(d2key, Rank.ORDER, "Coleoptera");
    NameUsageBase insecta = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    createSector(Sector.Mode.ATTACH, coleoptera, insecta);
    
    syncAll();
    assertTree("cat0_2.txt");

    // implicit names keep their id in a re-sync just like the copies of source usages
    var ids = sectorUsages();
    assertFalse(ids.isEmpty());
    syncAll();
    assertTree("cat0_2.txt");
    assertEquals(ids, sectorUsages());
  }

  /**
   * A re-sync deletes the usages of its sector and copies them again. The copy of a source usage keeps the project id
   * the previous copy had, so whatever refers to it by id stays intact: every sync gave all usages of the Archis attach
   * sectors new ids, and the imports and rewired usages of the hierarchy sector had to find their parents by name
   * again. A usage of another sector is put back below the usage with the id of its former parent, and below its
   * accepted name if the source made that parent a synonym. Looked up by name it stayed at the sector target, as the
   * name of a synonym matches no taxon.
   */
  @Test
  public void resyncKeepsUsageIds() throws Exception {
    final int d2key = dataRule.mapKey(DataFormat.ACEF, 6);
    NameUsageBase src = getByName(d2key, Rank.FAMILY, "Theridiidae");
    NameUsageBase trg = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    final DSID<Integer> s6 = createSector(Sector.Mode.ATTACH, src, trg);
    final var srcHesperus = getByName(d2key, Rank.SPECIES, "Latrodectus hesperus");
    final var srcVariolus = getByName(d2key, Rank.SPECIES, "Latrodectus variolus");
    final var srcSynonyms = new java.util.ArrayList<String>();

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      var num = session.getMapper(NameUsageMapper.class);
      sync(sm.get(s6));
      final var ids = sectorUsages();
      assertFalse(ids.isEmpty());
      final String hesperus = getByName(Datasets.COL, Rank.SPECIES, "Latrodectus hesperus").getId();
      final String variolus = getByName(Datasets.COL, Rank.SPECIES, "Latrodectus variolus").getId();
      final String genus = getByName(Datasets.COL, Rank.GENUS, "Latrodectus").getId();

      // usages of no sector below usages of the sector
      var n1 = life.catalogue.api.TestEntityGenerator.newMinimalName(Datasets.COL, "foreign1", "Latrodectus hesperus foreignus", Rank.SUBSPECIES);
      var n2 = life.catalogue.api.TestEntityGenerator.newMinimalName(Datasets.COL, "foreign2", "Latrodectus foreignus", Rank.SPECIES);
      session.getMapper(NameMapper.class).create(n1);
      session.getMapper(NameMapper.class).create(n2);
      session.getMapper(TaxonMapper.class).create(life.catalogue.api.TestEntityGenerator.newTaxon(n1, "foreign1", hesperus));
      session.getMapper(TaxonMapper.class).create(life.catalogue.api.TestEntityGenerator.newTaxon(n2, "foreign2", genus));

      try {
        // the source sinks Latrodectus hesperus into Latrodectus variolus
        for (var syn : num.listByName(d2key, "Aranea mactans", Rank.SPECIES, new Page(0, 100))) {
          if (srcHesperus.getId().equals(syn.getParentId())) {
            srcSynonyms.add(syn.getId());
            num.updateParentId(DSID.of(d2key, syn.getId()), srcVariolus.getId(), Users.TESTER);
          }
        }
        num.updateParentAndStatus(srcHesperus, srcVariolus.getId(), TaxonomicStatus.SYNONYM, Users.TESTER);

        sync(sm.get(s6));

        // the very same ids with the very same names, only the status of one changed
        final var ids2 = sectorUsages();
        assertEquals(ids.keySet(), ids2.keySet());
        var syn = num.get(DSID.of(Datasets.COL, hesperus));
        assertEquals(TaxonomicStatus.SYNONYM, syn.getStatus());
        assertEquals(variolus, syn.getParentId());
        assertEquals("Latrodectus variolus", getByID(variolus).getName().getScientificName());
        // the foreign usages are back below their parent, or its accepted name
        assertEquals(genus, getByID("foreign2").getParentId());
        assertEquals(variolus, getByID("foreign1").getParentId());

      } finally {
        num.updateParentAndStatus(srcHesperus, srcHesperus.getParentId(), TaxonomicStatus.ACCEPTED, Users.TESTER);
        for (String id : srcSynonyms) {
          num.updateParentId(DSID.of(d2key, id), srcHesperus.getId(), Users.TESTER);
        }
      }
    }
  }

  /**
   * @return the label of every usage of a sector in the project by its id
   */
  private static java.util.Map<String, String> sectorUsages() throws IOException {
    var usages = new java.util.TreeMap<String, String>();
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(false)) {
      var num = session.getMapper(NameUsageMapper.class);
      for (Sector s : session.getMapper(SectorMapper.class).list(Datasets.COL, null)) {
        try (var cursor = num.processSectorSimple(s)) {
          for (var u : cursor) {
            usages.put(u.getId(), u.getRank() + " " + u.getLabel());
          }
        }
      }
    }
    return usages;
  }
  
  @Test
  public void testKingdomSectorAndTypeMaterial() throws Exception {
    final int d1key = dataRule.mapKey(DataFormat.COLDP, 0);
    print(Datasets.COL);
    print(d1key);
    
    NameUsageBase src = getByName(d1key, Rank.KINGDOM, "Plantae");
    NameUsageBase plant = getByName(Datasets.COL, Rank.KINGDOM, "Plantae");
    createSector(Sector.Mode.UNION, src, plant);
  
    final String plantID = plant.getId();
    assertNull(plant.getSectorKey());
    
    syncAll();
    // Paulownia × tomentosa f. pasta is a provisional name and should not create implicit taxa!
    // https://github.com/CatalogueOfLife/backend/issues/1003
    assertTree("cat0.txt");
    plant = getByName(Datasets.COL, Rank.KINGDOM, "Plantae");
    // make sure the kingdom is not part of the sector, we merged!
    assertNull(plant.getSectorKey());
    assertEquals(plantID, plant.getId());

    var crepisbakeri = getByName(Datasets.COL, Rank.SPECIES, "Crepis bakeri");
    // make sure the kingdom is not part of the sector, we merged!
    assertNotNull(crepisbakeri.getSectorKey());

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var typeMapper = session.getMapper(TypeMaterialMapper.class);
      var types = typeMapper.listByName(crepisbakeri.getName());
      assertEquals(1, types.size());
    }

  }
  
  /**
   * https://github.com/Sp2000/colplus-backend/issues/452
   */
  @Test
  public void testVirus() throws Exception {
    final int d1key = dataRule.mapKey(DataFormat.ACEF, 14);
    print(d1key);
    
    NameUsageBase src = getByName(d1key, Rank.KINGDOM, "Viruses");
    NameUsageBase trg = getByName(Datasets.COL, Rank.UNRANKED, "Viruses");
    createSector(Sector.Mode.UNION, src, trg);
    
    syncAll();
    
    assertTree("cat14.txt");
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1150
   */
  @Test
  public void testDipteraUncertainGenus() throws Exception {
    final int d1key = dataRule.mapKey(DataFormat.COLDP, 24);
    print(d1key);

    NameUsageBase diptera = getByName(d1key, Rank.ORDER, "Diptera");
    NameUsageBase insecta = getByName(Datasets.COL, Rank.CLASS, "Insecta");
    // exclude OTHER names (former NO_NAME/OTU placeholders like the bracketed uncertain genera) so they stay out
    createSector(Sector.Mode.ATTACH, diptera, insecta, s -> s.getSettings().setNameTypes(
      Set.of(NameType.SCIENTIFIC, NameType.FORMULA, NameType.INFORMAL, NameType.PLACEHOLDER)));

    syncAll();

    assertTree("cat24.txt");
  }

  @Test
  public void testMerge() throws Exception {
    final int d1key = dataRule.mapKey(DataFormat.COLDP, 0);
    final int d2key = dataRule.mapKey(DataFormat.DWCA, 1);
    final int d3key = dataRule.mapKey(DataFormat.DWCA, 2);
    final int d4key = dataRule.mapKey(DataFormat.COLDP, 25);
    print("cat0.txt");

    NameUsageBase src = getByName(d1key, Rank.KINGDOM, "Plantae");
    final NameUsageBase plant = getByName(Datasets.COL, Rank.KINGDOM, "Plantae");
    createSector(Sector.Mode.UNION, src, plant);

    syncAll();

    src = getByName(d2key, Rank.KINGDOM, "Plantae");
    createSector(Sector.Mode.MERGE, src, plant);

    src = getByName(d3key, Rank.PHYLUM, "Basidiomycota");
    final NameUsageBase basi = getByName(Datasets.COL, Rank.PHYLUM, "Basidiomycota");
    createSector(Sector.Mode.MERGE, src, basi);

    src = getByName(d4key, Rank.FAMILY, "Asteraceae");
    final NameUsageBase asteraceae = getByName(Datasets.COL, Rank.FAMILY, "Asteraceae");
    createSector(Sector.Mode.MERGE, src, asteraceae);

    // do the merges 3 times to make sure internal deletions and the matcher cache work correct
    mergeAndTest(plant);
    mergeAndTest(plant);
    mergeAndTest(plant);
  }

  @Test
  public void mergeCarettas() throws Exception {
    final int srcDatasetKey = dataRule.mapKey(DataFormat.COLDP, 26);
    final NameUsageBase animalia = getByName(Datasets.COL, Rank.KINGDOM, "Animalia");
    var src = getByName(srcDatasetKey, Rank.FAMILY, "Cheloniidae");
    createSector(Sector.Mode.ATTACH, src, animalia);

    syncAll();
    print(Datasets.COL);

    src = getByName(srcDatasetKey, Rank.FAMILY, "Keloniidae");
    createSector(Sector.Mode.MERGE, src, animalia);

    src = getByName(srcDatasetKey, Rank.FAMILY, "Teeloniidae");
    createSector(Sector.Mode.MERGE, src, animalia);

    src = getByName(srcDatasetKey, Rank.FAMILY, "Pheloniidae");
    createSector(Sector.Mode.MERGE, src, animalia);

    // do the merges 2 times to make sure internal deletions and the matcher cache work correct
    syncMergesOnly();
    print(Datasets.COL);

    var caretta = getByName(Datasets.COL, Rank.SPECIES, "Caretta caretta");
    assertEquals("Caretta caretta", caretta.getName().getScientificName());
    assertEquals("Linnaeus, 1758", caretta.getName().getAuthorship());

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var vsm = session.getMapper(VerbatimSourceMapper.class);
      var vs = vsm.addSources(vsm.getByUsage(caretta));
      assertEquals(srcDatasetKey, (int) vs.getSourceDatasetKey());
      assertEquals("10", vs.getSourceId());
      assertTrue(DSID.equals(DSID.of(srcDatasetKey, "11"), vs.getSecondarySources().get(InfoGroup.AUTHORSHIP)));
      assertTrue(DSID.equals(DSID.of(srcDatasetKey, "13"), vs.getSecondarySources().get(InfoGroup.PUBLISHED_IN)));
      assertEquals(2, vs.getSecondarySources().size());
    }
  }

  /**
   * Skip synonyms with a bad accepted name in merge syncs
   */
  @Test
  public void mergeBadSynonym() throws Exception {
    final int srcDatasetKey = dataRule.mapKey(DataFormat.DWCA, 45);
    final NameUsageBase animalia = getByName(Datasets.COL, Rank.KINGDOM, "Animalia");
    final var secID = createSector(Sector.Mode.MERGE, srcDatasetKey, null, animalia, s -> {
      s.getSettings().setNameTypes(null);
    });
    Sector s = sector(secID);

    var stats = sync(s);
    print(Datasets.COL);

    // by default we include all names
    assertEquals(2, stats.getIgnoredByReasonCount().keySet().size());
    assertEquals(7, (int)stats.getIgnoredByReasonCount().get(IgnoreReason.RANK));
    assertEquals(8, (int)stats.getIgnoredByReasonCount().get(IgnoreReason.IGNORED_PARENT));
    var parent = getByName(Datasets.COL, Rank.UNRANKED, "3372");
    assertNull(parent); // we dont sync unranked
    var reticulatus = getByName(Datasets.COL, Rank.SPECIES, "Tenebrio reticulatus");
    assertNull(reticulatus); // we dont sync synonyms without parent
  }

  /**
   * Skip ambiguous name matches.
   */
  @Test
  public void mergeAmbiguous() throws Exception {
    final int srcDatasetKey = dataRule.mapKey(DataFormat.COLDP, 26);
    final NameUsageBase animalia = getByName(Datasets.COL, Rank.KINGDOM, "Animalia");
    var src = getByName(srcDatasetKey, Rank.KINGDOM, "Animalia");
    createSector(Sector.Mode.UNION, src, animalia);

    syncAll();
    print(Datasets.COL);
    var carettas = listByName(Datasets.COL, Rank.SPECIES, "Caretta caretta");
    assertEquals(4, carettas.size());

    createSector(Sector.Mode.MERGE, srcDatasetKey, animalia);

    src = getByName(srcDatasetKey, Rank.FAMILY, "Keloniidae");
    createSector(Sector.Mode.MERGE, src, animalia);

    // do the merges 2 times to make sure internal deletions and the matcher cache work correct
    syncMergesOnly();
    print(Datasets.COL);
    syncMergesOnly();
    print(Datasets.COL);

    // still just 4
    carettas = listByName(Datasets.COL, Rank.SPECIES, "Caretta caretta");
    assertEquals(4, carettas.size());
  }

  @Test
  public void mergeOutsideTarget() throws Exception {
    final int srcDatasetKey = dataRule.mapKey(DataFormat.COLDP, 27);
    final NameUsageBase animalia = getByName(Datasets.COL, Rank.KINGDOM, "Animalia");
    createSector(Sector.Mode.MERGE, srcDatasetKey, null, animalia);

    print(Datasets.COL);
    syncAll();
    print(Datasets.COL);

    // we have one plant that falls outside the target Animalia sector:
    // 20	Plantae	Tracheophyta	Apiaceae		species	Oenanthe aquatica	(L.) Poir.
    var oa = getByName(Datasets.COL, Rank.SPECIES, "Oenanthe aquatica");
    Classification cl = new Classification(getClassification(oa));
    assertEquals("Plantae", cl.getKingdom());
    var v = getSource(oa);
    assertTrue(v.contains(Issue.SYNC_OUTSIDE_TARGET));
  }

  @Test
  public void mergeOddNameTypes() throws Exception {
    final int srcDatasetKey = dataRule.mapKey(DataFormat.COLDP, 38);
    print(srcDatasetKey);

    final NameUsageBase plants = getByName(Datasets.COL, Rank.KINGDOM, "Plantae");
    final NameUsageBase asteracea = getByID(srcDatasetKey, "1");
    // base attachment with just major linnean ranks and scientific names
    createSector(Sector.Mode.ATTACH, srcDatasetKey, asteracea, plants, s -> {
      s.getSettings().setNameTypes(Set.of(NameType.SCIENTIFIC));
      s.getSettings().setRanks(Set.of(Rank.FAMILY, Rank.GENUS, Rank.SPECIES));
    });
    syncAll();
    print(Datasets.COL);

    createSector(Sector.Mode.MERGE, srcDatasetKey, null, plants, s -> {
      // keep OTHER out: former NO_NAME/OTU placeholders (e.g. "I want a hamburger!") should not sync
      s.getSettings().setNameTypes(Set.of(NameType.SCIENTIFIC, NameType.INFORMAL));
      s.getSettings().setRanks(null);
      s.getSettings().setCode(NomCode.BOTANICAL);
      disableAutoBlocking(s);
    });
    syncMergesOnly();
    assertTree("cat38.txt");
  }

  /**
   * BOLD BINs and UNITE SH codes are unranked names, and since name-parser 5.0 they carry
   * NameType.IDENTIFIER (they were OTU up to v3 and folded into OTHER in v4). A merge sector drops
   * unranked names, but must keep exempting these - otherwise an XRelease silently loses every BOLD
   * and UNITE name, which is what happened to sectors 2233/2234 in the 2026-08-22 XRelease.
   */
  @Test
  public void mergeUnrankedIdentifierNames() throws Exception {
    final int srcDatasetKey = dataRule.mapKey(DataFormat.COLDP, 38);
    print(srcDatasetKey);

    final NameUsageBase plants = getByName(Datasets.COL, Rank.KINGDOM, "Plantae");
    createSector(Sector.Mode.MERGE, srcDatasetKey, null, plants, s -> {
      s.getSettings().setNameTypes(Set.of(NameType.IDENTIFIER));
      // the BOLD & UNITE sectors explicitly allow UNRANKED - the merge default would drop them by rank already
      s.getSettings().setRanks(Set.of(Rank.FAMILY, Rank.GENUS, Rank.SPECIES, Rank.UNRANKED));
      s.getSettings().setCode(NomCode.BOTANICAL);
      disableAutoBlocking(s);
    });
    syncAll(s -> s.getMode() == Sector.Mode.MERGE, null);
    print(Datasets.COL);

    assertNotNull("unranked BOLD BIN must sync", getByName(Datasets.COL, Rank.UNRANKED, "BOLD:AAB1234"));
    assertNotNull("unranked UNITE SH code must sync", getByName(Datasets.COL, Rank.UNRANKED, "SH19186714.17FU"));
  }

  /**
   * name-parser v4 folded NameType.OTU into OTHER, so a sector can no longer isolate OTU names such as
   * BOLD or UNITE SH names from other OTHER type names by name type alone. A sector nameFilter regex
   * lets us sync only the names whose scientific name fully matches the pattern.
   * Dataset 38 has exactly two OTHER type names: "BOLD:AAC0545" (matches BOLD:.*) and
   * "I want a hamburger!" (does not).
   */
  @Test
  public void mergeWithNameFilter() throws Exception {
    final int srcDatasetKey = dataRule.mapKey(DataFormat.COLDP, 38);
    print(srcDatasetKey);

    final NameUsageBase plants = getByName(Datasets.COL, Rank.KINGDOM, "Plantae");
    // merge the whole odd-name-types source but keep only names matching the BOLD OTU pattern
    createSector(Sector.Mode.MERGE, srcDatasetKey, null, plants, s -> {
      s.getSettings().setNameFilter("BOLD:.*");
      s.getSettings().setRanks(null);
      s.getSettings().setCode(NomCode.BOTANICAL);
      disableAutoBlocking(s);
    });
    var imports = syncAll(s -> s.getMode() == Sector.Mode.MERGE, null);
    print(Datasets.COL);

    // the BOLD OTU name matches the filter and was synced
    var bold = getByName(Datasets.COL, Rank.SPECIES, "BOLD:AAC0545");
    assertNotNull("BOLD OTU name should have been synced", bold);
    assertNotNull(bold.getSectorKey());
    // the other OTHER type name does not match and stays out
    assertNull("non-matching OTHER name must not sync", getByName(Datasets.COL, Rank.SPECIES, "I want a hamburger!"));
    // a scientific name that does not match the regex is excluded as well
    assertNull("scientific name not matching the filter must not sync", getByName(Datasets.COL, Rank.SPECIES, "Crepis acuminata nom.nud."));
    // the filter is recorded as the ignore reason
    assertTrue("expected NAME_FILTER ignores to be counted", imports.stream()
      .anyMatch(si -> si.getIgnoredByReasonCount().getOrDefault(IgnoreReason.NAME_FILTER, 0) > 0));
  }

  void mergeAndTest(NameUsageBase plant) throws IOException {
    syncMergesOnly();

    final String plantID = plant.getId();
    assertNull(plant.getSectorKey());

    // Paulownia × tomentosa f. pasta is a provisional name and should not create implicit taxa!
    // https://github.com/CatalogueOfLife/backend/issues/1003
    assertTree("cat-merge1.txt");
    var plant2 = getByName(Datasets.COL, Rank.KINGDOM, "Plantae");
    // make sure the kingdom is not part of the sector, we merged!
    assertNull(plant2.getSectorKey());
    assertEquals(plantID, plant2.getId());
  }
}