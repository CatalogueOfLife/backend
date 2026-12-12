package life.catalogue.assembly;

import life.catalogue.TestUtils;
import life.catalogue.api.model.*;
import life.catalogue.api.vocab.*;
import life.catalogue.api.vocab.area.GenericArea;
import life.catalogue.cache.LatestDatasetKeyCache;
import life.catalogue.config.IdentifierScopeConfig;
import life.catalogue.config.MatchingConfig;
import life.catalogue.dao.DatasetInfoCache;
import life.catalogue.dao.SectorDao;
import life.catalogue.dao.SectorImportDao;
import life.catalogue.db.mapper.*;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.event.EventBroker;
import life.catalogue.junit.NameMatchingRule;
import life.catalogue.junit.PgSetupRule;
import life.catalogue.junit.SqlSessionFactoryRule;
import life.catalogue.junit.TestDataRule;
import life.catalogue.junit.TreeRepoRule;
import life.catalogue.matching.IdentifierScopeResolver;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.matching.UsageMatcherFactory;

import org.gbif.nameparser.api.Authorship;
import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.BiFunction;

import org.apache.ibatis.session.SqlSession;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

import static org.junit.Assert.*;

/**
 * End-to-end test for {@link HierarchySync}: builds a tiny target dataset and a project,
 * runs all three phases, and asserts on the outcome including idempotency on a second run.
 *
 * <p>Project (Datasets.COL = 3) initial state:
 * <pre>
 *   Felis (genus, root, ACCEPTED, identifier="test:T_Felis")
 *     └ Felis catus (species, ACCEPTED, identifier="test:T_Felis_catus")
 *   Lynx (genus, root, ACCEPTED in project — target says SYNONYM, identifier="test:T_Lynx")
 *   Canis (genus, root, ACCEPTED, identifier="test:T_Canis")
 * </pre>
 *
 * <p>Target external dataset:
 * <pre>
 *   Animalia (kingdom, root)
 *     ├ Felidae (family)
 *     │   └ Felis (genus)
 *     │       ├ Felis catus (species)
 *     │       │   └ Felis silvestris (synonym of Felis catus)
 *     │       └ Lynx (synonym of Felis)
 *     └ Canidae (family)
 *         └ Canis (genus)
 * </pre>
 *
 * <p>Expected after sync:
 * <ul>
 *   <li>Phase 1: Animalia, Felidae, Canidae imported into the project; project Felis and Canis
 *       rewired under Felidae and Canidae respectively (project Lynx is not rewired in phase 1
 *       because its target counterpart is a synonym).</li>
 *   <li>Phase 2: project Lynx demoted to SYNONYM with parent_id pointing at project Felis.</li>
 *   <li>Phase 3: Felis silvestris copied as a synonym under project Felis catus. Lynx is NOT
 *       copied as a synonym of project Felis (its target id is already represented in the project
 *       via the matched Lynx usage).</li>
 *   <li>Idempotency: a second run produces the same end-state.</li>
 * </ul>
 */
public class HierarchySyncIT {

  static final String SCOPE = "test";
  static final int PROJECT_KEY = Datasets.COL;
  static int targetKey;

  // target ids (deterministic so we can match them via identifier)
  static final String T_Animalia = "T_Animalia";
  static final String T_Felidae = "T_Felidae";
  static final String T_Canidae = "T_Canidae";
  static final String T_Felis = "T_Felis";
  static final String T_Felis_catus = "T_Felis_catus";
  static final String T_Felis_silvestris = "T_Felis_silvestris";
  static final String T_Lynx = "T_Lynx";
  static final String T_Canis = "T_Canis";

  // project ids
  static final String P_Felis = "p_Felis";
  static final String P_Felis_catus = "p_Felis_catus";
  static final String P_Lynx = "p_Lynx";
  static final String P_Canis = "p_Canis";

  static int USER; // initialised in @Before once TestDataRule has loaded

  static final SqlSessionFactoryRule pg = new PgSetupRule();
  static final TreeRepoRule treeRepoRule = new TreeRepoRule();

  @ClassRule
  public static final TestRule classRules = RuleChain
    .outerRule(pg)
    .around(treeRepoRule);

  // per-test: re-empties the schema so each @Test starts from scratch
  public final TestDataRule dataRule = TestDataRule.empty();
  // per-test as well, after the data rule: the sync writes name matches, and an index kept for the whole class
  // hands out ids of names_index rows the data rule has wiped since
  final NameMatchingRule matchingRule = new NameMatchingRule();

  @org.junit.Rule
  public final TestRule testRules = RuleChain
    .outerRule(dataRule)
    .around(matchingRule);

  Sector hierarchySector;
  NameUsageIndexService indexService = NameUsageIndexService.passThru();
  IdentifierScopeResolver scopeResolver;

  @BeforeClass
  public static void wipeCache() {
    DatasetInfoCache.CACHE.clear();
  }

  @AfterClass
  public static void clearCache() {
    DatasetInfoCache.CACHE.clear();
  }

  @Before
  public void setup() {
    USER = TestDataRule.TEST_USER.getKey();
    DatasetInfoCache.CACHE.clear();
    targetKey = createExternalDataset("hierarchy-sync-target");
    populateTargetDataset(targetKey);
    populateProjectDataset();
    hierarchySector = createHierarchySector(targetKey);

    IdentifierScopeConfig cfg = new IdentifierScopeConfig();
    cfg.mapping.put(SCOPE, targetKey);
    scopeResolver = new IdentifierScopeResolver(cfg);
  }

  @Test
  public void fullSyncAllPhases() throws Exception {
    runHierarchySync();

    // Phase 1: above-genus ancestors imported
    NameUsageBase animalia = getByName(PROJECT_KEY, Rank.KINGDOM, "Animalia");
    NameUsageBase felidae = getByName(PROJECT_KEY, Rank.FAMILY, "Felidae");
    NameUsageBase canidae = getByName(PROJECT_KEY, Rank.FAMILY, "Canidae");
    assertNotNull("Animalia should have been imported", animalia);
    assertNotNull("Felidae should have been imported", felidae);
    assertNotNull("Canidae should have been imported", canidae);
    // imported records carry the sector key (sector_mode is derived via JOIN with the sector table
    // when read by certain mappers — not stored on the row, so we don't assert it here)
    assertEquals(hierarchySector.getId(), animalia.getSectorKey());
    assertEquals(hierarchySector.getId(), felidae.getSectorKey());
    assertEquals(hierarchySector.getId(), canidae.getSectorKey());
    // and the target identifier was attached
    assertHasIdentifier(felidae, SCOPE, T_Felidae);
    assertHasIdentifier(animalia, SCOPE, T_Animalia);

    // Phase 1: project genera rewired under their imported families
    NameUsageBase pFelis = getByID(PROJECT_KEY, P_Felis);
    NameUsageBase pCanis = getByID(PROJECT_KEY, P_Canis);
    assertEquals("Felis should now be under Felidae", felidae.getId(), pFelis.getParentId());
    assertEquals("Canis should now be under Canidae", canidae.getId(), pCanis.getParentId());

    // Phase 1: matched accepted species keeps its existing matched genus parent (Felis catus must
    // stay under project Felis, not be re-anchored under the imported Felidae).
    NameUsageBase pFelisCatus = getByID(PROJECT_KEY, P_Felis_catus);
    assertEquals("Felis catus should stay under project Felis, not jump to Felidae", P_Felis, pFelisCatus.getParentId());

    // Phase 2: Lynx demoted to synonym, parent pointing at Felis
    NameUsageBase pLynx = getByID(PROJECT_KEY, P_Lynx);
    assertTrue("Lynx should now be a synonym", pLynx.getStatus().isSynonym());
    assertEquals("Lynx parent should be project Felis", P_Felis, pLynx.getParentId());

    // Phase 3: Felis silvestris copied as synonym under project Felis catus
    List<NameUsageBase> silvestris = listByName(PROJECT_KEY, Rank.SPECIES, "Felis silvestris");
    assertEquals("expected exactly one Felis silvestris synonym", 1, silvestris.size());
    NameUsageBase syn = silvestris.get(0);
    assertTrue("Felis silvestris should be a synonym", syn.getStatus().isSynonym());
    assertEquals("Felis silvestris parent should be project Felis catus", P_Felis_catus, syn.getParentId());
    assertEquals("Felis silvestris should be tagged with the hierarchy sector", hierarchySector.getId(), syn.getSectorKey());
    assertHasIdentifier(syn, SCOPE, T_Felis_silvestris);

    // VerbatimSource: every synced record (imported ancestor + copied synonym) must carry a
    // verbatim_source row linking it back to its origin in the source dataset.
    assertVerbatimSource(felidae, targetKey, T_Felidae);
    assertVerbatimSource(animalia, targetKey, T_Animalia);
    assertVerbatimSource(canidae, targetKey, T_Canidae);
    assertVerbatimSource(syn, targetKey, T_Felis_silvestris);

    // Phase 3: Lynx is NOT additionally copied as a synonym under project Felis — its target id is
    // already mapped to a project usage (the demoted p_Lynx)
    List<NameUsageBase> lynxes = listByName(PROJECT_KEY, Rank.GENUS, "Lynx");
    assertEquals("expected exactly one Lynx in the project", 1, lynxes.size());
    assertEquals(P_Lynx, lynxes.get(0).getId());
  }

  /**
   * A project can do without the synonymy of the source: the classification and the status of its own names still
   * follow the source.
   */
  @Test
  public void copySynonymsOffCopiesNoSynonyms() throws Exception {
    updateSettings(s -> s.setCopySynonyms(false));
    for (int run = 1; run <= 2; run++) {
      runHierarchySync();
      assertTrue("no synonym is copied", listByName(PROJECT_KEY, Rank.SPECIES, "Felis silvestris").isEmpty());
      assertNotNull("the ancestors are imported all the same", getByName(PROJECT_KEY, Rank.FAMILY, "Felidae"));
      NameUsageBase pLynx = getByID(PROJECT_KEY, P_Lynx);
      assertTrue("Lynx is demoted all the same", pLynx.getStatus().isSynonym());
      assertEquals(P_Felis, pLynx.getParentId());
    }
  }

  /**
   * Every name the sync imports - ancestors and copied synonyms - is matched to the names index. A release gives only
   * usages with a match a stable id, so all imports of a hierarchy sector kept their random project id in the EEA
   * releases: 25,580 of 27,693 usages of EEACOL 26.10. https://github.com/CatalogueOfLife/data/issues/1885
   */
  @Test
  public void importsAreMatchedToNamesIndex() throws Exception {
    runHierarchySync();
    assertSectorNamesMatched();

    // a re-sync deletes its imports with their matches, then imports and matches them again
    runHierarchySync();
    assertSectorNamesMatched();
  }

  private void assertSectorNamesMatched() {
    var key = DSID.of(PROJECT_KEY, hierarchySector.getId());
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var nmm = s.getMapper(NameMatchMapper.class);
      int names = 0;
      for (Name n : s.getMapper(NameMapper.class).processSector(key)) {
        names++;
        var m = nmm.get(DSID.of(PROJECT_KEY, n.getId()));
        assertNotNull("imported name " + n.getLabel() + " has no names index match", m);
        assertNotNull("imported name " + n.getLabel() + " has no nidx", m.getNidx());
      }
      assertTrue("the sync imported no names", names > 0);
      int matches = 0;
      for (Object ignore : nmm.processSector(key)) {
        matches++;
      }
      assertEquals("one match per imported name, tagged with the sector", names, matches);
    }
  }

  /**
   * A demoted usage takes nothing with it: its synonyms and accepted children move to its new accepted name, even
   * where their names belong to the demoted genus. Leaving them behind made synonyms of synonyms, which no read of
   * the usage can map, and the extended text tree of an Archis release failed with
   * "Taxa cannot have a SYNONYM status". The accepted children are flagged PARENT_NAME_MISMATCH by the release.
   * https://github.com/CatalogueOfLife/backend/issues/1689
   */
  @Test
  public void demotionMovesSynonymsAndChildren() throws Exception {
    final String P_Caracal = "p_Caracal";
    final String P_Lynx_lynx = "p_Lynx_lynx";
    final String P_Felis_rufus = "p_Felis_rufus";
    insertSynonym(PROJECT_KEY, P_Caracal, P_Lynx, Rank.GENUS, "Caracal");
    insertTaxon(PROJECT_KEY, P_Lynx_lynx, P_Lynx, Rank.SPECIES, "Lynx lynx");
    // already named in the genus it moves to
    insertTaxon(PROJECT_KEY, P_Felis_rufus, P_Lynx, Rank.SPECIES, "Felis rufus");

    runHierarchySync();
    assertDemotedLynxDependents(P_Caracal, P_Lynx_lynx, P_Felis_rufus);

    // a re-run finds Lynx a synonym already and leaves everything where it is
    runHierarchySync();
    assertDemotedLynxDependents(P_Caracal, P_Lynx_lynx, P_Felis_rufus);
  }

  private static void assertDemotedLynxDependents(String caracalId, String lynxLynxId, String felisRufusId) {
    NameUsageBase lynx = getByID(PROJECT_KEY, P_Lynx);
    assertTrue("Lynx should now be a synonym", lynx.getStatus().isSynonym());
    assertEquals(P_Felis, lynx.getParentId());

    NameUsageBase caracal = getByID(PROJECT_KEY, caracalId);
    assertTrue(caracal.getStatus().isSynonym());
    assertEquals("the synonym of the demoted Lynx must follow it to Felis", P_Felis, caracal.getParentId());

    NameUsageBase lynxLynx = getByID(PROJECT_KEY, lynxLynxId);
    assertTrue(lynxLynx.getStatus().isTaxon());
    assertEquals("the accepted child of the demoted Lynx must move to Felis", P_Felis, lynxLynx.getParentId());
    assertHasVerbatimIssue(PROJECT_KEY, lynxLynxId, Issue.PARENT_NAME_MISMATCH);

    NameUsageBase felisRufus = getByID(PROJECT_KEY, felisRufusId);
    assertEquals(P_Felis, felisRufus.getParentId());
    assertEquals(0, verbatimIssueCount(PROJECT_KEY, felisRufusId, Issue.PARENT_NAME_MISMATCH));

    // no usage of the project may hang off a synonym
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      NameUsageMapper num = s.getMapper(NameUsageMapper.class);
      assertTrue(num.childrenIds(DSID.of(PROJECT_KEY, P_Lynx)).isEmpty());
    }
  }

  /**
   * The accepted name of an ambiguous synonym is just one of several, so a demotion to one keeps the accepted children
   * in the old parent. Only the synonyms follow, a synonym must point at an accepted name. COL has the class
   * Entognatha as a pro parte synonym of Protura, and moving the order Collembola into Protura was wrong.
   * https://github.com/CatalogueOfLife/backend/issues/1689
   */
  @Test
  public void ambiguousSynonymDemotionKeepsChildrenInOldParent() throws Exception {
    final String T_Pantheridae = "T_Pantheridae";
    final String P_Carnivora = "p_Carnivora";
    final String P_Pantheridae = "p_Pantheridae";
    final String P_Panthera = "p_Panthera";
    final String P_Leonidae = "p_Leonidae";
    insertSynonym(targetKey, T_Pantheridae, T_Felidae, Rank.FAMILY, "Pantheridae", TaxonomicStatus.AMBIGUOUS_SYNONYM);
    insertTaxon(PROJECT_KEY, P_Carnivora, null, Rank.ORDER, "Carnivora");
    insertTaxonWithIdentifier(PROJECT_KEY, P_Pantheridae, P_Carnivora, Rank.FAMILY, "Pantheridae", T_Pantheridae);
    insertTaxon(PROJECT_KEY, P_Panthera, P_Pantheridae, Rank.GENUS, "Panthera");
    insertSynonym(PROJECT_KEY, P_Leonidae, P_Pantheridae, Rank.FAMILY, "Leonidae");

    runHierarchySync();

    NameUsageBase felidae = getByName(PROJECT_KEY, Rank.FAMILY, "Felidae");
    NameUsageBase pantheridae = getByID(PROJECT_KEY, P_Pantheridae);
    assertEquals(TaxonomicStatus.AMBIGUOUS_SYNONYM, pantheridae.getStatus());
    assertEquals(felidae.getId(), pantheridae.getParentId());

    NameUsageBase panthera = getByID(PROJECT_KEY, P_Panthera);
    assertTrue(panthera.getStatus().isTaxon());
    assertEquals("the accepted child of an ambiguous synonym stays in its old parent", P_Carnivora, panthera.getParentId());
    assertEquals(0, verbatimIssueCount(PROJECT_KEY, P_Panthera, Issue.PARENT_NAME_MISMATCH));

    NameUsageBase leonidae = getByID(PROJECT_KEY, P_Leonidae);
    assertTrue(leonidae.getStatus().isSynonym());
    assertEquals("a synonym must point at an accepted name", felidae.getId(), leonidae.getParentId());
  }

  /**
   * A promotion places the usage under the nearest ancestor of its source parent the project has. Phase 1 imports
   * nothing below genus, so a source parent ranked subgenus was never found: COL has Pitymys subterraneus as a synonym of
   * Microtus (Terricola) subterraneus, and in a project with the two inverted the promotion was skipped and the demotion
   * blocked as a cycle, leaving them inverted.
   * https://github.com/CatalogueOfLife/backend/issues/1689
   */
  @Test
  public void promotionUnderMissingSubgenusUsesNearestProjectAncestor() throws Exception {
    final String T_Catolynx = "T_Catolynx";
    final String T_Felis_chaus = "T_Felis_chaus";
    final String T_Catolynx_chaus = "T_Catolynx_chaus";
    final String P_Felis_chaus = "p_Felis_chaus";
    final String P_Catolynx_chaus = "p_Catolynx_chaus";
    insertTaxon(targetKey, T_Catolynx, T_Felis, Rank.SUBGENUS, "Catolynx");
    insertTaxon(targetKey, T_Felis_chaus, T_Catolynx, Rank.SPECIES, "Felis chaus");
    insertSynonym(targetKey, T_Catolynx_chaus, T_Felis_chaus, Rank.SPECIES, "Catolynx chaus");
    // inverted in the project
    insertTaxonWithIdentifier(PROJECT_KEY, P_Catolynx_chaus, P_Felis, Rank.SPECIES, "Catolynx chaus", T_Catolynx_chaus);
    insertSynonymWithIdentifier(PROJECT_KEY, P_Felis_chaus, P_Catolynx_chaus, Rank.SPECIES, "Felis chaus", T_Felis_chaus);

    runHierarchySync();

    NameUsageBase felisChaus = getByID(PROJECT_KEY, P_Felis_chaus);
    assertTrue("Felis chaus is accepted in the source and must be promoted", felisChaus.getStatus().isTaxon());
    assertEquals("the source parent Catolynx is missing, so the genus Felis takes it", P_Felis, felisChaus.getParentId());

    NameUsageBase catolynxChaus = getByID(PROJECT_KEY, P_Catolynx_chaus);
    assertTrue("Catolynx chaus is a synonym in the source and must be demoted", catolynxChaus.getStatus().isSynonym());
    assertEquals(P_Felis_chaus, catolynxChaus.getParentId());
  }

  /**
   * Regression for the Sabulina parent-cycle bug. Project sec X has an inverted synonymy compared
   * to the target: A is accepted with B as its synonym in the project, but the target has B
   * accepted with A as its synonym. Phase 2 must not produce the 2-cycle A ↔ B (which the old
   * code did, because it happily resolved a target accepted id to the project synonym that
   * carried that id and used the synonym as a parent_id). Since promotions run before demotions
   * the pair ends up exactly as in the target.
   */
  @Test
  public void invertedSynonymyDoesNotCreateCycle() throws Exception {
    final String P_A = "p_invertedA";
    final String P_B = "p_invertedB";
    final String T_A = "T_invertedA"; // synonym in target
    final String T_B = "T_invertedB"; // accepted in target
    final String T_TestGenus = "T_TestGenus";

    // Target: TestGenus (root genus) > B (accepted species) > A (synonym of B)
    insertTaxon(targetKey, T_TestGenus, null, Rank.GENUS, "Testgenus");
    insertTaxon(targetKey, T_B, T_TestGenus, Rank.SPECIES, "Testgenus betaspec");
    insertSynonym(targetKey, T_A, T_B, Rank.SPECIES, "Testgenus alphaspec");

    // Project: A accepted (root, identifier=T_A), B synonym of A (identifier=T_B) — INVERTED vs target.
    insertTaxonWithIdentifier(PROJECT_KEY, P_A, null, Rank.SPECIES, "Testgenus alphaspec", T_A);
    insertSynonymWithIdentifier(PROJECT_KEY, P_B, P_A, Rank.SPECIES, "Testgenus betaspec", T_B);

    runHierarchySync();

    NameUsageBase a = getByID(PROJECT_KEY, P_A);
    NameUsageBase b = getByID(PROJECT_KEY, P_B);
    assertNotNull(a);
    assertNotNull(b);

    // Promotions run before demotions: B leaves A first, so A can then become B's synonym without closing a loop.
    assertTrue("B is accepted in the target and must have been promoted", b.getStatus().isTaxon());
    assertNotEquals("P_B must no longer point at P_A", P_A, b.getParentId());
    assertTrue("A is a synonym in the target and must have been demoted", a.getStatus().isSynonym());
    assertEquals("A must have become a synonym of B", P_B, a.getParentId());
  }

  /**
   * Two project usages carry the same source identifier: the Archis source gave the synonym Acanthocardia echinatum
   * the id of its accepted name. Only the usage with the source's own name may follow the source - promoting the
   * synonym as well left both names accepted.
   * https://github.com/CatalogueOfLife/backend/issues/1593
   */
  @Test
  public void sharedIdentifierRealignsOnlyTheSameName() throws Exception {
    final String T_Acanthocardia = "T_Acanthocardia";
    final String T_echinata = "T_echinata";
    final String P_echinata = "p_echinata";
    final String P_echinatum = "p_echinatum";
    insertTaxon(targetKey, T_Acanthocardia, T_Animalia, Rank.GENUS, "Acanthocardia");
    insertTaxon(targetKey, T_echinata, T_Acanthocardia, Rank.SPECIES, "Acanthocardia echinata");

    // the synonym first, so it is not merely the order of the project usages that decides
    insertTaxonWithIdentifier(PROJECT_KEY, P_echinata, null, Rank.SPECIES, "Acanthocardia echinata", T_echinata);
    insertSynonymWithIdentifier(PROJECT_KEY, P_echinatum, P_echinata, Rank.SPECIES, "Acanthocardia echinatum", T_echinata);

    HierarchySync sync = runHierarchySync();

    NameUsageBase echinata = getByID(PROJECT_KEY, P_echinata);
    NameUsageBase echinatum = getByID(PROJECT_KEY, P_echinatum);
    NameUsageBase genus = getByName(PROJECT_KEY, Rank.GENUS, "Acanthocardia");
    assertNotNull("the genus should have been imported", genus);
    assertTrue(echinata.getStatus().isTaxon());
    assertEquals("the usage with the source name follows the source", genus.getId(), echinata.getParentId());
    assertTrue("the synonym sharing the identifier must not be promoted", echinatum.getStatus().isSynonym());
    assertEquals(P_echinata, echinatum.getParentId());
    assertTrue("the sync should warn about the shared identifier: " + sync.getState().getWarnings(),
      sync.getState().getWarnings().stream().anyMatch(w -> w.startsWith("1 project usages share a " + SCOPE + " identifier")));
  }

  /**
   * An accepted name and its own synonym carry the same source identifier, and the source spells its accepted name like
   * the synonym: Archis has Holostaspella ornatus with the synonym Holostaspella ornata, both identified as COL's
   * accepted Holostaspella ornata. The synonym has the source's name and was promoted, while the accepted name was
   * placed by name next to it, so three Archis releases held both as accepted names. The two are one taxon: the former
   * accepted name becomes a synonym of the promoted one and hands it its synonyms and children.
   * https://github.com/CatalogueOfLife/checklistbank/issues/1770
   */
  @Test
  public void sharedIdentifierOfPromotedSynonymDemotesItsAccepted() throws Exception {
    final String T_Holostaspella = "T_Holostaspella";
    final String T_ornata = "T_ornata";
    final String P_ornatus = "p_ornatus";
    final String P_ornata = "p_ornata";
    final String P_holostaspis = "p_holostaspis";
    final String P_minor = "p_minor";
    insertTaxon(targetKey, T_Holostaspella, T_Animalia, Rank.GENUS, "Holostaspella");
    insertTaxon(targetKey, T_ornata, T_Holostaspella, Rank.SPECIES, "Holostaspella ornata");

    insertTaxonWithIdentifier(PROJECT_KEY, P_ornatus, null, Rank.SPECIES, "Holostaspella ornatus", T_ornata);
    insertSynonymWithIdentifier(PROJECT_KEY, P_ornata, P_ornatus, Rank.SPECIES, "Holostaspella ornata", T_ornata);
    insertSynonym(PROJECT_KEY, P_holostaspis, P_ornatus, Rank.SPECIES, "Holostaspis ornatus");
    insertTaxon(PROJECT_KEY, P_minor, P_ornatus, Rank.SUBSPECIES, "Holostaspella ornatus minor");
    rematchNames();

    for (int run = 1; run <= 2; run++) {
      HierarchySync sync = runHierarchySync();

      NameUsageBase genus = getByName(PROJECT_KEY, Rank.GENUS, "Holostaspella");
      assertNotNull("the genus should have been imported", genus);
      NameUsageBase ornata = getByID(PROJECT_KEY, P_ornata);
      assertTrue("run " + run + ": the synonym with the source name is promoted", ornata.getStatus().isTaxon());
      assertEquals(genus.getId(), ornata.getParentId());
      NameUsageBase ornatus = getByID(PROJECT_KEY, P_ornatus);
      assertEquals("run " + run + ": the former accepted name is the same taxon and becomes a synonym",
        TaxonomicStatus.SYNONYM, ornatus.getStatus());
      assertEquals(P_ornata, ornatus.getParentId());
      assertEquals("its synonyms move along", P_ornata, getByID(PROJECT_KEY, P_holostaspis).getParentId());
      assertEquals("its children move along", P_ornata, getByID(PROJECT_KEY, P_minor).getParentId());
      assertTrue("the sync should warn about the shared identifier: " + sync.getState().getWarnings(),
        sync.getState().getWarnings().stream().anyMatch(w -> w.contains("Holostaspella ornatus")));
    }
  }

  /**
   * As above, but the source has the shared identifier as a synonym of another taxon: Archis has Phaulodinychus
   * repletus with the synonym Phaulodinychus repleta, both identified as COL's Phaulodinychus repleta, a synonym of
   * Uropoda repleta. The project synonym was retargeted, but the accepted name stayed accepted and was placed in the
   * genus Uropoda by name. Both are synonyms of the source's accepted name now.
   */
  @Test
  public void sharedIdentifierOfSourceSynonymDemotesTheAcceptedToo() throws Exception {
    final String T_Uropoda = "T_Uropoda";
    final String T_Uropoda_repleta = "T_Uropoda_repleta";
    final String T_Phaulodinychus_repleta = "T_Phaulodinychus_repleta";
    final String P_repletus = "p_repletus";
    final String P_repleta = "p_repleta";
    insertTaxon(targetKey, T_Uropoda, T_Animalia, Rank.GENUS, "Uropoda");
    insertTaxon(targetKey, T_Uropoda_repleta, T_Uropoda, Rank.SPECIES, "Uropoda repleta");
    insertSynonym(targetKey, T_Phaulodinychus_repleta, T_Uropoda_repleta, Rank.SPECIES, "Phaulodinychus repleta");

    insertTaxonWithIdentifier(PROJECT_KEY, P_repletus, null, Rank.SPECIES, "Phaulodinychus repletus", T_Phaulodinychus_repleta);
    insertSynonymWithIdentifier(PROJECT_KEY, P_repleta, P_repletus, Rank.SPECIES, "Phaulodinychus repleta", T_Phaulodinychus_repleta);
    rematchNames();

    for (int run = 1; run <= 2; run++) {
      runHierarchySync();

      NameUsageBase accepted = getByName(PROJECT_KEY, Rank.SPECIES, "Uropoda repleta");
      assertNotNull("the accepted name of the source synonym should have been imported", accepted);
      assertTrue(accepted.getStatus().isTaxon());
      assertEquals(getByName(PROJECT_KEY, Rank.GENUS, "Uropoda").getId(), accepted.getParentId());
      NameUsageBase repleta = getByID(PROJECT_KEY, P_repleta);
      assertTrue(repleta.getStatus().isSynonym());
      assertEquals(accepted.getId(), repleta.getParentId());
      NameUsageBase repletus = getByID(PROJECT_KEY, P_repletus);
      assertTrue("run " + run + ": the accepted name sharing the identifier is a synonym in the source too",
        repletus.getStatus().isSynonym());
      assertEquals(accepted.getId(), repletus.getParentId());
    }
  }

  /**
   * A child carries the source identifier of its parent: Archis has informal groups below Prunus domestica subsp.
   * insititia, each identified as that subspecies. They lost the identifier to the subspecies and were then placed by
   * name, which took 12 of them out of their subspecies and into the genus. A usage below the one that keeps the
   * identifier stays where it is. The groups are names of type other, Prunus domestica subsp. insititia (Gro-1), with a
   * names index id of their own, so they are no copy of the subspecies either.
   */
  @Test
  public void sharedIdentifierOfChildStaysBelowItsParent() throws Exception {
    final String T_Prunus = "T_Prunus";
    final String T_domestica = "T_domestica";
    final String T_insititia = "T_insititia";
    final String P_domestica = "p_domestica";
    final String P_insititia = "p_insititia";
    final String P_group = "p_insititia_group";
    insertTaxon(targetKey, T_Prunus, T_Animalia, Rank.GENUS, "Prunus");
    insertTaxon(targetKey, T_domestica, T_Prunus, Rank.SPECIES, "Prunus domestica");
    insertTaxon(targetKey, T_insititia, T_domestica, Rank.SUBSPECIES, "Prunus domestica insititia");

    insertTaxonWithIdentifier(PROJECT_KEY, P_domestica, null, Rank.SPECIES, "Prunus domestica", T_domestica);
    insertTaxonWithIdentifier(PROJECT_KEY, P_insititia, P_domestica, Rank.SUBSPECIES, "Prunus domestica insititia", T_insititia);
    // an informal group of the subspecies, named after it
    insertOtherTaxonWithIdentifier(PROJECT_KEY, P_group, P_insititia, "Prunus domestica insititia (Gro-1)", T_insititia);
    rematchNames();

    runHierarchySync();

    NameUsageBase genus = getByName(PROJECT_KEY, Rank.GENUS, "Prunus");
    assertNotNull("the genus should have been imported", genus);
    assertEquals(genus.getId(), getByID(PROJECT_KEY, P_domestica).getParentId());
    assertEquals(P_domestica, getByID(PROJECT_KEY, P_insititia).getParentId());
    NameUsageBase group = getByID(PROJECT_KEY, P_group);
    assertTrue(group.getStatus().isTaxon());
    assertEquals("the child sharing the identifier of its parent must stay below it", P_insititia, group.getParentId());
  }

  /**
   * A source lists one name twice, and both copies carry the same source identifier. The copy that does not stand for the
   * source taxon is the same name and becomes its synonym: it used to be left accepted next to it, like Calammophila
   * next to × Calammophila in ArchisPlants. https://github.com/CatalogueOfLife/backend/issues/1720
   */
  @Test
  public void sharedIdentifierOfDuplicateBecomesSynonym() throws Exception {
    final String T_Hordeum = "T_Hordeum";
    final String T_vulgare = "T_vulgare";
    final String P_vulgare1 = "p_vulgare1";
    final String P_vulgare2 = "p_vulgare2";
    final String P_child = "p_vulgare2_child";
    insertTaxon(targetKey, T_Hordeum, T_Animalia, Rank.GENUS, "Hordeum");
    insertTaxon(targetKey, T_vulgare, T_Hordeum, Rank.SPECIES, "Hordeum vulgare");

    insertTaxonWithIdentifier(PROJECT_KEY, P_vulgare1, null, Rank.SPECIES, "Hordeum vulgare", T_vulgare);
    insertTaxonWithIdentifier(PROJECT_KEY, P_vulgare2, null, Rank.SPECIES, "Hordeum vulgare", T_vulgare);
    insertTaxon(PROJECT_KEY, P_child, P_vulgare2, Rank.SUBSPECIES, "Hordeum vulgare nudum");
    rematchNames();

    for (int run = 1; run <= 2; run++) {
      HierarchySync sync = runHierarchySync();

      NameUsageBase genus = getByName(PROJECT_KEY, Rank.GENUS, "Hordeum");
      assertNotNull("the genus should have been imported", genus);
      NameUsageBase first = getByID(PROJECT_KEY, P_vulgare1);
      assertTrue(first.getStatus().isTaxon());
      assertEquals("run " + run + ": the smaller id stands for the source taxon", genus.getId(), first.getParentId());
      NameUsageBase other = getByID(PROJECT_KEY, P_vulgare2);
      assertEquals("run " + run + ": the other copy of the name becomes its synonym", TaxonomicStatus.SYNONYM, other.getStatus());
      assertEquals(P_vulgare1, other.getParentId());
      assertEquals("its children move along", P_vulgare1, getByID(PROJECT_KEY, P_child).getParentId());
      assertTrue("the sync should list every usage sharing an identifier: " + sync.getState().getWarnings(),
        sync.getState().getWarnings().stream().anyMatch(w -> w.contains(T_vulgare) && w.contains("Hordeum vulgare")));
    }
  }

  /**
   * The copy the source has as a synonym stands for the source taxon, so the other copy becomes a synonym of the
   * accepted name the source gives: ArchisPlants has the genus × Calammophila and the genus Calammophila, both
   * identified as COL's synonym × Calammophila Brand of Calamagrostis.
   */
  @Test
  public void sharedIdentifierOfDuplicateFollowsSourceSynonym() throws Exception {
    final String T_Calamagrostis = "T_Calamagrostis";
    final String T_Calammophila = "T_Calammophila";
    final String P_Calammophila1 = "p_Calammophila1";
    final String P_Calammophila2 = "p_Calammophila2";
    insertTaxon(targetKey, T_Calamagrostis, T_Animalia, Rank.GENUS, "Calamagrostis");
    insertSynonym(targetKey, T_Calammophila, T_Calamagrostis, Rank.GENUS, "Calammophila");

    insertTaxonWithIdentifier(PROJECT_KEY, P_Calammophila1, null, Rank.GENUS, "Calammophila", T_Calammophila);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Calammophila2, null, Rank.GENUS, "Calammophila", T_Calammophila);
    rematchNames();

    runHierarchySync();

    NameUsageBase accepted = getByName(PROJECT_KEY, Rank.GENUS, "Calamagrostis");
    assertNotNull("the accepted name of the source synonym should have been imported", accepted);
    for (String id : List.of(P_Calammophila1, P_Calammophila2)) {
      NameUsageBase u = getByID(PROJECT_KEY, id);
      assertTrue(id + " should be a synonym", u.getStatus().isSynonym());
      assertEquals(id + " should be a synonym of the source's accepted name", accepted.getId(), u.getParentId());
    }
  }

  /**
   * A synonym carrying the identifier of a taxon of the same name becomes a synonym of the usage standing for it, and
   * stays the kind of synonym it is: ArchisPlants has Pastinaca sativa subsp. urens as an accepted subspecies and again
   * as a synonym of Pastinaca sativa, while COL accepts the subspecies.
   */
  @Test
  public void sharedIdentifierOfDuplicateSynonymMovesToTheTaxon() throws Exception {
    final String T_Pastinaca = "T_Pastinaca";
    final String T_sativa = "T_sativa";
    final String T_urens = "T_urens";
    final String P_sativa = "p_sativa";
    final String P_urens = "p_urens";
    final String P_urens_syn = "p_urens_syn";
    insertTaxon(targetKey, T_Pastinaca, T_Animalia, Rank.GENUS, "Pastinaca");
    insertTaxon(targetKey, T_sativa, T_Pastinaca, Rank.SPECIES, "Pastinaca sativa");
    insertTaxon(targetKey, T_urens, T_sativa, Rank.SUBSPECIES, "Pastinaca sativa urens");

    insertTaxonWithIdentifier(PROJECT_KEY, P_sativa, null, Rank.SPECIES, "Pastinaca sativa", T_sativa);
    insertTaxonWithIdentifier(PROJECT_KEY, P_urens, P_sativa, Rank.SUBSPECIES, "Pastinaca sativa urens", T_urens);
    insertSynonymWithIdentifier(PROJECT_KEY, P_urens_syn, P_sativa, Rank.SUBSPECIES, "Pastinaca sativa urens", T_urens);
    rematchNames();

    runHierarchySync();

    NameUsageBase urens = getByID(PROJECT_KEY, P_urens);
    assertTrue(urens.getStatus().isTaxon());
    assertEquals(P_sativa, urens.getParentId());
    NameUsageBase syn = getByID(PROJECT_KEY, P_urens_syn);
    assertEquals(TaxonomicStatus.SYNONYM, syn.getStatus());
    assertEquals("the synonym copy moves to the taxon of its name", P_urens, syn.getParentId());
  }

  /**
   * Two different names carry the same source identifier. Only one can stand for the source taxon, and the other is left
   * exactly as it is: it is no copy of that name, and the identifier is wrong on it.
   */
  @Test
  public void sharedIdentifierOfDifferentNameIsLeftUntouched() throws Exception {
    final String T_Hordeum = "T_Hordeum";
    final String T_vulgare = "T_vulgare";
    final String P_vulgare = "p_vulgare";
    final String P_distichon = "p_distichon";
    insertTaxon(targetKey, T_Hordeum, T_Animalia, Rank.GENUS, "Hordeum");
    insertTaxon(targetKey, T_vulgare, T_Hordeum, Rank.SPECIES, "Hordeum vulgare");

    insertTaxonWithIdentifier(PROJECT_KEY, P_vulgare, null, Rank.SPECIES, "Hordeum vulgare", T_vulgare);
    insertTaxonWithIdentifier(PROJECT_KEY, P_distichon, null, Rank.SPECIES, "Hordeum distichon", T_vulgare);
    rematchNames();

    HierarchySync sync = runHierarchySync();

    NameUsageBase genus = getByName(PROJECT_KEY, Rank.GENUS, "Hordeum");
    assertNotNull("the genus should have been imported", genus);
    assertEquals("the source's own name stands for the source taxon", genus.getId(), getByID(PROJECT_KEY, P_vulgare).getParentId());
    NameUsageBase other = getByID(PROJECT_KEY, P_distichon);
    assertTrue(other.getStatus().isTaxon());
    assertNull("the other name must be left untouched", other.getParentId());
    assertEquals(0, verbatimIssueCount(PROJECT_KEY, P_distichon, Issue.MATCHING_HIGHERRANK));
    assertTrue("the sync should list every usage sharing an identifier: " + sync.getState().getWarnings(),
      sync.getState().getWarnings().stream().anyMatch(w -> w.contains(T_vulgare) && w.contains("Hordeum distichon")));
  }

  /**
   * Two homonyms carry the same source identifier. They share a names index id, which only knows the canonical name,
   * but their authorships contradict each other, so neither becomes the synonym of the other.
   */
  @Test
  public void sharedIdentifierOfHomonymIsLeftUntouched() throws Exception {
    final String T_Morus = "T_Morus";
    // the smaller id wins a tie, so the bird carrying the source authorship keeps the identifier
    final String P_Morus_V = "p_Morus_1";
    final String P_Morus_L = "p_Morus_2";
    insertTaxonWithAuthorship(targetKey, T_Morus, T_Animalia, Rank.GENUS, "Morus", auth("Vieillot", "1816"), null);

    insertTaxonWithAuthorship(PROJECT_KEY, P_Morus_V, null, Rank.GENUS, "Morus", auth("Vieillot", "1816"), T_Morus);
    insertTaxonWithAuthorship(PROJECT_KEY, P_Morus_L, null, Rank.GENUS, "Morus", auth("Linnaeus", "1753"), T_Morus);
    rematchNames();

    runHierarchySync();

    NameUsageBase plant = getByID(PROJECT_KEY, P_Morus_L);
    assertTrue("a homonym with a contradicting authorship must not become a synonym", plant.getStatus().isTaxon());
    assertNull(plant.getParentId());
    NameUsageBase bird = getByID(PROJECT_KEY, P_Morus_V);
    assertTrue(bird.getStatus().isTaxon());
    assertNotNull("the usage keeping the identifier is placed below the source parent", bird.getParentId());
  }

  /**
   * Inverted synonymy where the demoted project name has the same name as another synonym of the source accepted:
   * the project matches Chlamys opercularis to the source synonym Chlamys (Aequipecten) opercularis, and the source
   * also has a synonym Chlamys opercularis. Copying that one next to the demoted project name duplicated it.
   * https://github.com/CatalogueOfLife/backend/issues/1594
   */
  @Test
  public void invertedSynonymyDoesNotDuplicateSynonym() throws Exception {
    final String T_Aequipecten = "T_Aequipecten";
    final String T_acc = "T_Aequipecten_opercularis";
    final String T_s1 = "T_Chlamys_Aequipecten_opercularis";
    final String T_s2 = "T_Chlamys_opercularis";
    final String P_chlamys = "p_Chlamys_opercularis";
    final String P_aequipecten = "p_Aequipecten_opercularis";
    insertTaxon(targetKey, T_Aequipecten, T_Animalia, Rank.GENUS, "Aequipecten");
    insertTaxonWithAuthorship(targetKey, T_acc, T_Aequipecten, Rank.SPECIES, "Aequipecten opercularis", auth("Linnaeus", "1758"), null);
    insertSynonymWithAuthorship(targetKey, T_s1, T_acc, Rank.SPECIES, "Chlamys (Aequipecten) opercularis", auth("Linnaeus", "1758"));
    insertSynonymWithAuthorship(targetKey, T_s2, T_acc, Rank.SPECIES, "Chlamys opercularis", auth("Linnaeus", "1758"));

    // project: inverted, and without any authorship
    insertTaxonWithIdentifier(PROJECT_KEY, P_chlamys, null, Rank.SPECIES, "Chlamys opercularis", T_s1);
    insertSynonymWithIdentifier(PROJECT_KEY, P_aequipecten, P_chlamys, Rank.SPECIES, "Aequipecten opercularis", T_acc);

    runHierarchySync();
    assertChlamysOpercularisOnce(P_chlamys, P_aequipecten);

    runHierarchySync();
    assertChlamysOpercularisOnce(P_chlamys, P_aequipecten);
  }

  private static void assertChlamysOpercularisOnce(String chlamysId, String aequipectenId) {
    NameUsageBase aequipecten = getByID(PROJECT_KEY, aequipectenId);
    NameUsageBase chlamys = getByID(PROJECT_KEY, chlamysId);
    assertTrue("Aequipecten opercularis is accepted in the source and must be promoted", aequipecten.getStatus().isTaxon());
    assertTrue("Chlamys opercularis is a synonym in the source and must be demoted", chlamys.getStatus().isSynonym());
    assertEquals(aequipectenId, chlamys.getParentId());
    List<NameUsageBase> chlamyses = listByName(PROJECT_KEY, Rank.SPECIES, "Chlamys opercularis");
    assertEquals("Chlamys opercularis must exist only once: " + chlamyses, 1, chlamyses.size());
  }

  /**
   * The name dedup of copied synonyms must not swallow a homonym: the same name by a different author is a
   * different name and still copied.
   */
  @Test
  public void sameNameSynonymWithConflictingAuthorIsCopied() throws Exception {
    final String T_Aequipecten = "T_Aequipecten";
    final String T_acc = "T_Aequipecten_opercularis";
    final String T_syn = "T_Chlamys_opercularis";
    final String P_aequipecten = "p_Aequipecten_opercularis";
    final String P_syn = "p_Chlamys_opercularis";
    insertTaxon(targetKey, T_Aequipecten, T_Animalia, Rank.GENUS, "Aequipecten");
    insertTaxon(targetKey, T_acc, T_Aequipecten, Rank.SPECIES, "Aequipecten opercularis");
    insertSynonymWithAuthorship(targetKey, T_syn, T_acc, Rank.SPECIES, "Chlamys opercularis", auth("Smith", "1901"));

    insertTaxonWithIdentifier(PROJECT_KEY, P_aequipecten, null, Rank.SPECIES, "Aequipecten opercularis", T_acc);
    insertSynonymWithAuthorship(PROJECT_KEY, P_syn, P_aequipecten, Rank.SPECIES, "Chlamys opercularis", auth("Linnaeus", "1758"));

    runHierarchySync();

    List<NameUsageBase> chlamyses = listByName(PROJECT_KEY, Rank.SPECIES, "Chlamys opercularis");
    assertEquals("a different author is a different name: " + chlamyses, 2, chlamyses.size());
  }

  /**
   * Regression for the 2026-09-02 OOM. The source has a parent cycle between two accepted species,
   * so phase 4 walks a chain for each that resolves to the other. Rewiring both would close the very
   * A ↔ B loop that made the following ES reindex build a 95 million entry classification and take the
   * rw server down. The second rewire must be blocked.
   */
  @Test
  public void mutualRewireDoesNotCreateCycle() throws Exception {
    final String P_A = "p_mutualA";
    final String P_B = "p_mutualB";
    final String T_A = "T_mutualA";
    final String T_B = "T_mutualB";

    // Target: A and B are each others parent - a cycle in the source data. The (dataset_key, parent_id)
    // FK means a cycle can only ever be closed by an update, never by an insert - which is exactly how
    // rewireProjectParents produced one in production.
    insertTaxon(targetKey, T_A, null, Rank.SPECIES, "Prunus domestica insititia");
    insertTaxon(targetKey, T_B, null, Rank.SUBSPECIES, "Prunus domestica subsp. insititia");
    setParent(targetKey, T_A, T_B);
    setParent(targetKey, T_B, T_A);

    // Project: both matched by identifier, both roots
    insertTaxonWithIdentifier(PROJECT_KEY, P_A, null, Rank.SPECIES, "Prunus domestica insititia", T_A);
    insertTaxonWithIdentifier(PROJECT_KEY, P_B, null, Rank.SUBSPECIES, "Prunus domestica subsp. insititia", T_B);

    runHierarchySync();

    NameUsageBase a = getByID(PROJECT_KEY, P_A);
    NameUsageBase b = getByID(PROJECT_KEY, P_B);
    assertNotNull(a);
    assertNotNull(b);
    assertFalse("P_A and P_B must not end up as each others parent",
      P_B.equals(a.getParentId()) && P_A.equals(b.getParentId()));
  }

  /**
   * Regression for the Vicia/Lentilla reassignment scenario. Target reassigns Vicia and its
   * species under a different accepted genus (Lentilla) by treating the project's accepted names
   * as synonyms of accepted Lentilla counterparts. The hierarchy sync must demote both accepted
   * project records into synonyms of the target-accepted equivalents, rather than rewiring them
   * under a higher classification rank.
   */
  @Test
  public void viciaLentillaReassignmentDemotesAcceptedToSynonym() throws Exception {
    final String T_Fabaceae = "T_Fabaceae";
    final String T_Lentilla = "T_Lentilla";
    final String T_Lentilla_faba = "T_Lentilla_faba";
    final String T_Vicia = "T_Vicia";
    final String T_Vicia_faba = "T_Vicia_faba";

    // Target: Animalia (already in fixture) > Fabaceae (family) > Lentilla (acc) > Lentilla faba (acc);
    // Vicia is a synonym of Lentilla, Vicia faba is a synonym of Lentilla faba.
    insertTaxon(targetKey, T_Fabaceae, T_Animalia, Rank.FAMILY, "Fabaceae");
    insertTaxon(targetKey, T_Lentilla, T_Fabaceae, Rank.GENUS, "Lentilla");
    insertTaxon(targetKey, T_Lentilla_faba, T_Lentilla, Rank.SPECIES, "Lentilla faba");
    insertSynonym(targetKey, T_Vicia, T_Lentilla, Rank.GENUS, "Vicia");
    insertSynonym(targetKey, T_Vicia_faba, T_Lentilla_faba, Rank.SPECIES, "Vicia faba");

    // Project: Lentilla / Lentilla faba and Vicia / Vicia faba all accepted; identifiers point at
    // the corresponding target ids (accepted ids for Lentilla pair, synonym ids for Vicia pair).
    final String P_Lentilla = "p_Lentilla";
    final String P_Lentilla_faba = "p_Lentilla_faba";
    final String P_Vicia = "p_Vicia";
    final String P_Vicia_faba = "p_Vicia_faba";
    insertTaxonWithIdentifier(PROJECT_KEY, P_Lentilla, null, Rank.GENUS, "Lentilla", T_Lentilla);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Lentilla_faba, P_Lentilla, Rank.SPECIES, "Lentilla faba", T_Lentilla_faba);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Vicia, null, Rank.GENUS, "Vicia", T_Vicia);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Vicia_faba, P_Vicia, Rank.SPECIES, "Vicia faba", T_Vicia_faba);

    runHierarchySync();

    // Lentilla and Lentilla faba stay accepted.
    NameUsageBase pLentilla = getByID(PROJECT_KEY, P_Lentilla);
    NameUsageBase pLentillaFaba = getByID(PROJECT_KEY, P_Lentilla_faba);
    assertNotNull(pLentilla);
    assertNotNull(pLentillaFaba);
    assertTrue("Lentilla should stay accepted", pLentilla.getStatus().isTaxon());
    assertTrue("Lentilla faba should stay accepted", pLentillaFaba.getStatus().isTaxon());
    // Lentilla faba sits under its matched genus Lentilla (species-under-matched-genus, not jumping to family).
    assertEquals("Lentilla faba should stay under project Lentilla", P_Lentilla, pLentillaFaba.getParentId());

    // Vicia: demoted to synonym, parent = project Lentilla.
    NameUsageBase pVicia = getByID(PROJECT_KEY, P_Vicia);
    assertNotNull(pVicia);
    assertTrue("Vicia should now be a synonym", pVicia.getStatus().isSynonym());
    assertEquals("Vicia synonym should point at project Lentilla", P_Lentilla, pVicia.getParentId());

    // Vicia faba: demoted to synonym, parent = project Lentilla faba.
    NameUsageBase pViciaFaba = getByID(PROJECT_KEY, P_Vicia_faba);
    assertNotNull(pViciaFaba);
    assertTrue("Vicia faba should now be a synonym", pViciaFaba.getStatus().isSynonym());
    assertEquals("Vicia faba synonym should point at project Lentilla faba", P_Lentilla_faba, pViciaFaba.getParentId());
  }

  @Test
  public void idempotentRerun() throws Exception {
    runHierarchySync();
    // capture counts after first run
    int taxaAfterFirst = countDataset(PROJECT_KEY, false);
    int synAfterFirst = countDataset(PROJECT_KEY, true);

    runHierarchySync();
    int taxaAfterSecond = countDataset(PROJECT_KEY, false);
    int synAfterSecond = countDataset(PROJECT_KEY, true);

    assertEquals("a second sync must not duplicate accepted taxa", taxaAfterFirst, taxaAfterSecond);
    assertEquals("a second sync must not duplicate synonyms", synAfterFirst, synAfterSecond);

    // and the structural assertions still hold after the rerun
    NameUsageBase felidae = getByName(PROJECT_KEY, Rank.FAMILY, "Felidae");
    assertNotNull(felidae);
    NameUsageBase pFelis = getByID(PROJECT_KEY, P_Felis);
    assertEquals(felidae.getId(), pFelis.getParentId());
    NameUsageBase pLynx = getByID(PROJECT_KEY, P_Lynx);
    assertTrue(pLynx.getStatus().isSynonym());
  }

  /**
   * Phase 4 with {@link Sector.AuthorshipUpdate#MISSING}: a matched project name that lacks an
   * authorship gets it copied from the source, and the source is tracked as an
   * {@link InfoGroup#AUTHORSHIP} secondary source on the project name's verbatim source.
   */
  @Test
  public void enrichesMissingAuthorshipFromSource() throws Exception {
    final String T_Auth = "T_Authoria";
    final String P_Auth = "p_Authoria";
    insertTaxonWithAuthorship(targetKey, T_Auth, T_Animalia, Rank.GENUS, "Authoria", auth("Smith", "1850"), null);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Auth, null, Rank.GENUS, "Authoria", T_Auth);

    setAuthorshipUpdate(Sector.AuthorshipUpdate.MISSING);
    runHierarchySync();

    Name pn = getName(PROJECT_KEY, P_Auth);
    assertNotNull(pn);
    assertTrue("project Authoria should have gained an authorship", pn.hasAuthorship());
    assertTrue("authorship should come from the source", pn.getAuthorship().contains("Smith") && pn.getAuthorship().contains("1850"));
    assertAuthorshipSecondarySource(PROJECT_KEY, P_Auth, targetKey, T_Auth);
  }

  /**
   * Phase 4 with {@link Sector.AuthorshipUpdate#MISSING}: a matched project name that already has
   * an authorship is left untouched even though the source has a different one.
   */
  @Test
  public void missingModeKeepsExistingAuthorship() throws Exception {
    final String T_Auth = "T_Authoria";
    final String P_Auth = "p_Authoria";
    insertTaxonWithAuthorship(targetKey, T_Auth, T_Animalia, Rank.GENUS, "Authoria", auth("Smith", "1850"), null);
    insertTaxonWithAuthorship(PROJECT_KEY, P_Auth, null, Rank.GENUS, "Authoria", auth("Jones", "1999"), T_Auth);

    setAuthorshipUpdate(Sector.AuthorshipUpdate.MISSING);
    runHierarchySync();

    Name pn = getName(PROJECT_KEY, P_Auth);
    assertNotNull(pn);
    assertTrue("existing authorship must be kept", pn.getAuthorship().contains("Jones"));
    assertFalse("source authorship must not be applied in MISSING mode when one exists", pn.getAuthorship().contains("Smith"));
  }

  /**
   * Phase 4 with {@link Sector.AuthorshipUpdate#ALWAYS}: an existing project authorship is
   * overwritten with the source's whenever the source has one.
   */
  @Test
  public void alwaysModeOverwritesExistingAuthorship() throws Exception {
    final String T_Auth = "T_Authoria";
    final String P_Auth = "p_Authoria";
    insertTaxonWithAuthorship(targetKey, T_Auth, T_Animalia, Rank.GENUS, "Authoria", auth("Smith", "1850"), null);
    insertTaxonWithAuthorship(PROJECT_KEY, P_Auth, null, Rank.GENUS, "Authoria", auth("Jones", "1999"), T_Auth);

    setAuthorshipUpdate(Sector.AuthorshipUpdate.ALWAYS);
    runHierarchySync();

    Name pn = getName(PROJECT_KEY, P_Auth);
    assertNotNull(pn);
    assertTrue("ALWAYS should apply the source authorship", pn.getAuthorship().contains("Smith"));
    assertFalse("ALWAYS should drop the previous authorship", pn.getAuthorship().contains("Jones"));
    assertAuthorshipSecondarySource(PROJECT_KEY, P_Auth, targetKey, T_Auth);
  }

  /**
   * Phase 4 with the default {@link Sector.AuthorshipUpdate#NONE}: authorship is never touched.
   */
  @Test
  public void noneModeLeavesAuthorshipUntouched() throws Exception {
    final String T_Auth = "T_Authoria";
    final String P_Auth = "p_Authoria";
    insertTaxonWithAuthorship(targetKey, T_Auth, T_Animalia, Rank.GENUS, "Authoria", auth("Smith", "1850"), null);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Auth, null, Rank.GENUS, "Authoria", T_Auth);

    // sector defaults to AuthorshipUpdate.NONE
    runHierarchySync();

    Name pn = getName(PROJECT_KEY, P_Auth);
    assertNotNull(pn);
    assertFalse("NONE mode must not add an authorship", pn.hasAuthorship());
  }

  /**
   * An identified project taxon above genus takes the rank of the source, whatever the authorship setting. Archis kept
   * Actinopterygii a class inside the class Osteichthyes, which COL has as a gigaclass in the parvphylum Osteichthyes,
   * see backend#1720. A name ranked genus or below keeps its rank.
   */
  @Test
  public void identifiedTaxaAboveGenusTakeTheSourceRank() throws Exception {
    final String P_Felidae = "p_Felidae";
    final String P_Canidae = "p_Canidae";
    final String T_Panthera = "T_Panthera";
    final String P_Panthera = "p_Panthera";
    insertTaxonWithIdentifier(PROJECT_KEY, P_Felidae, null, Rank.ORDER, "Felidae", T_Felidae);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Canidae, null, Rank.SUPRAGENERIC_NAME, "Canidae", T_Canidae);
    insertTaxon(targetKey, T_Panthera, T_Felidae, Rank.GENUS, "Panthera");
    insertTaxonWithIdentifier(PROJECT_KEY, P_Panthera, null, Rank.SUBGENUS, "Panthera", T_Panthera);

    for (int run = 1; run <= 2; run++) {
      runHierarchySync();
      assertEquals(Rank.FAMILY, getName(PROJECT_KEY, P_Felidae).getRank());
      assertEquals("an uncertain rank above genus takes the source rank", Rank.FAMILY, getName(PROJECT_KEY, P_Canidae).getRank());
      assertEquals("a name below genus keeps its rank", Rank.SUBGENUS, getName(PROJECT_KEY, P_Panthera).getRank());
      assertEquals("a genus keeps its rank", Rank.GENUS, getName(PROJECT_KEY, P_Felis).getRank());
      assertSecondarySource(PROJECT_KEY, P_Felidae, InfoGroup.RANK, targetKey, T_Felidae);
      assertEquals("the project family is reused, not imported", 1, listByName(PROJECT_KEY, Rank.FAMILY, "Felidae").size());
      assertEquals(P_Felidae, getByID(PROJECT_KEY, P_Felis).getParentId());
    }
  }

  /**
   * Project-side dedup: when the project already provides an (accepted) genus that is reached as an
   * ancestor of an id-matched species, the sync reuses it instead of importing a duplicate, and the
   * reused genus stays untagged by the sector. The species nests under the existing project genus.
   */
  @Test
  public void dedupReusesExistingProjectGenus() throws Exception {
    final String T_Rosaceae = "T_Rosaceae";
    final String T_Alchemilla = "T_Alchemilla";
    final String T_Alch_vulgaris = "T_Alch_vulgaris";
    final String P_Alchemilla = "p_Alchemilla";
    final String P_Alch_vulgaris = "p_Alch_vulgaris";

    // Source: Animalia > Rosaceae > Alchemilla > Alchemilla vulgaris
    insertTaxon(targetKey, T_Rosaceae, T_Animalia, Rank.FAMILY, "Rosaceae");
    insertTaxon(targetKey, T_Alchemilla, T_Rosaceae, Rank.GENUS, "Alchemilla");
    insertTaxon(targetKey, T_Alch_vulgaris, T_Alchemilla, Rank.SPECIES, "Alchemilla vulgaris");

    // Project: genus Alchemilla WITHOUT identifier (must be reused by name), species id-matched to source.
    insertTaxon(PROJECT_KEY, P_Alchemilla, null, Rank.GENUS, "Alchemilla");
    insertTaxonWithIdentifier(PROJECT_KEY, P_Alch_vulgaris, P_Alchemilla, Rank.SPECIES, "Alchemilla vulgaris", T_Alch_vulgaris);

    // names must be matched to the names index for the postgres matcher to find candidates
    NameMatchingRule.getIndex().reset();
    matchingRule.rematch(targetKey);
    matchingRule.rematch(PROJECT_KEY);

    runHierarchySync();

    // exactly one Alchemilla genus in the project — the original, reused (no duplicate import)
    List<NameUsageBase> alch = listByName(PROJECT_KEY, Rank.GENUS, "Alchemilla");
    assertEquals("expected exactly one Alchemilla genus", 1, alch.size());
    assertEquals(P_Alchemilla, alch.get(0).getId());
    assertNull("reused project genus must not be tagged with the sector", alch.get(0).getSectorKey());

    // Rosaceae + Animalia were imported (sector-tagged)
    NameUsageBase rosaceae = getByName(PROJECT_KEY, Rank.FAMILY, "Rosaceae");
    assertNotNull(rosaceae);
    assertEquals(hierarchySector.getId(), rosaceae.getSectorKey());
    NameUsageBase animalia = getByName(PROJECT_KEY, Rank.KINGDOM, "Animalia");
    assertNotNull(animalia);
    assertEquals(hierarchySector.getId(), animalia.getSectorKey());

    // the id-matched species nests under the existing project genus (not under the family)
    NameUsageBase pAV = getByID(PROJECT_KEY, P_Alch_vulgaris);
    assertEquals("species should nest under the existing project genus", P_Alchemilla, pAV.getParentId());
  }

  /**
   * Name-match fallback, HIGHERRANK: a floating species with no source identifier whose species is
   * absent from the source is placed under the genus the matcher resolves, with the genus imported.
   * The placed usage is flagged MATCHING_HIGHERRANK and re-runs stay idempotent.
   */
  @Test
  public void nameMatchHigherRankPlacesUnderGenus() throws Exception {
    final String T_Rosaceae = "T_Rosaceae";
    final String T_Alchemilla = "T_Alchemilla";
    final String P_floating = "p_alch_acutiloba";

    // Source: Animalia > Rosaceae > Alchemilla (no species in source)
    insertTaxon(targetKey, T_Rosaceae, T_Animalia, Rank.FAMILY, "Rosaceae");
    insertTaxon(targetKey, T_Alchemilla, T_Rosaceae, Rank.GENUS, "Alchemilla");

    // Project: floating species at root, no identifier
    insertTaxon(PROJECT_KEY, P_floating, null, Rank.SPECIES, "Alchemilla acutiloba");

    // reset the shared in-memory nidx so stale IDs from prior tests do not cause FK violations
    NameMatchingRule.getIndex().reset();
    matchingRule.rematch(targetKey);
    matchingRule.rematch(PROJECT_KEY);

    runHierarchySync();

    NameUsageBase genus = getByName(PROJECT_KEY, Rank.GENUS, "Alchemilla");
    assertNotNull("genus Alchemilla should have been imported", genus);
    assertEquals(hierarchySector.getId(), genus.getSectorKey());

    NameUsageBase floating = getByID(PROJECT_KEY, P_floating);
    assertEquals("floating species should nest under the imported genus", genus.getId(), floating.getParentId());
    assertTrue("placed species should stay accepted", floating.getStatus().isTaxon());
    assertNull("placed species must not gain an identifier", floating.getIdentifier());
    assertHasVerbatimIssue(PROJECT_KEY, P_floating, Issue.MATCHING_HIGHERRANK);

    // idempotency: a second run keeps a single genus and a single issue
    runHierarchySync();
    assertEquals(1, listByName(PROJECT_KEY, Rank.GENUS, "Alchemilla").size());
    assertEquals(1, verbatimIssueCount(PROJECT_KEY, P_floating, Issue.MATCHING_HIGHERRANK));
  }

  /**
   * A release is refused while the hierarchy sector was not synced after a sector that is synced before it. An attach
   * sync copies its usages again with the parents and status of their source and so undoes the hierarchy, which is
   * what the Archis releases 317044 to 317057 were built from. Nothing queues the hierarchy sync automatically.
   */
  @Test
  public void releaseIsRefusedUntilHierarchySectorIsSyncedLast() throws Exception {
    final var factory = SqlSessionFactoryRule.getSqlSessionFactory();
    insertTaxon(PROJECT_KEY, "p_guard", null, Rank.GENUS, "Guardia");
    final Sector attach = createAttachSectorWithTarget(getByID(PROJECT_KEY, "p_guard"));

    // nothing was synced yet
    life.catalogue.release.ProjectCopyFactory.assertHierarchySynced(factory, PROJECT_KEY);

    // the attach sector was, the hierarchy sector never
    syncedNow(attach);
    try {
      life.catalogue.release.ProjectCopyFactory.assertHierarchySynced(factory, PROJECT_KEY);
      fail("a hierarchy sector that was never synced is out of date");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("hierarchy sector " + hierarchySector.getId() + " (never synced)"));
      assertTrue(e.getMessage(), e.getMessage().contains("attach sector " + attach.getId()));
    }

    runHierarchySync();
    life.catalogue.release.ProjectCopyFactory.assertHierarchySynced(factory, PROJECT_KEY);

    // the attach sector is synced again
    Thread.sleep(5);
    syncedNow(attach);
    try {
      life.catalogue.release.ProjectCopyFactory.assertHierarchySynced(factory, PROJECT_KEY);
      fail("the attach sync reset what the hierarchy sector did");
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("hierarchy sector " + hierarchySector.getId() + " (synced "));
      assertTrue(e.getMessage(), e.getMessage().contains("force=true"));
    }

    Thread.sleep(5);
    runHierarchySync();
    life.catalogue.release.ProjectCopyFactory.assertHierarchySynced(factory, PROJECT_KEY);
  }

  /**
   * Records a sync of the sector that starts now, as its current attempt.
   */
  private static void syncedNow(Sector sector) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var imp = new SectorImport();
      imp.setDatasetKey(sector.getDatasetKey());
      imp.setSectorKey(sector.getId());
      imp.setJob(SectorSync.class.getSimpleName());
      imp.setCreatedBy(USER);
      imp.setStarted(java.time.LocalDateTime.now());
      imp.setFinished(imp.getStarted());
      s.getMapper(SectorImportMapper.class).create(imp);
      s.getMapper(SectorMapper.class).updateLastSync(sector, imp.getAttempt());
    }
  }

  /**
   * The sync rewires, promotes, demotes and enriches usages of every other sector, and a moved taxon changes the
   * classification of its whole subtree. Reindexing its own imports only left the search index of the Archis project
   * with the parents and status the attach syncs had written, so the whole project is indexed.
   */
  @Test
  public void reindexesTheWholeProject() throws Exception {
    indexService = org.mockito.Mockito.mock(NameUsageIndexService.class);

    runHierarchySync();

    org.mockito.Mockito.verify(indexService).indexDataset(PROJECT_KEY);
  }

  /**
   * The name match places a usage that has no place yet. A usage without identifier inside the project's own
   * classification stays there: its parent is already as specific as the genus the match could offer. Archis has
   * sections of Carex below a subgenus and the subspecies of Lamiastrum luteum below their species, none of them
   * identified, and release 317057 had all of them directly in the genus.
   */
  @Test
  public void nameMatchLeavesUsageBelowLowerRankedParent() throws Exception {
    final String T_Cyperaceae = "T_Cyperaceae";
    final String T_Carex = "T_Carex";
    final String P_Carex = "p_Carex";
    final String P_nova = "p_Carex_nova";
    final String P_minor = "p_Carex_nova_minor";
    insertTaxon(targetKey, T_Cyperaceae, T_Animalia, Rank.FAMILY, "Cyperaceae");
    insertTaxon(targetKey, T_Carex, T_Cyperaceae, Rank.GENUS, "Carex");

    insertTaxonWithIdentifier(PROJECT_KEY, P_Carex, null, Rank.GENUS, "Carex", T_Carex);
    insertTaxon(PROJECT_KEY, P_nova, P_Carex, Rank.SPECIES, "Carex nova");
    insertTaxon(PROJECT_KEY, P_minor, P_nova, Rank.SUBSPECIES, "Carex nova minor");
    rematchNames();

    runHierarchySync();

    assertEquals(getByName(PROJECT_KEY, Rank.FAMILY, "Cyperaceae").getId(), getByID(PROJECT_KEY, P_Carex).getParentId());
    assertEquals(P_Carex, getByID(PROJECT_KEY, P_nova).getParentId());
    assertEquals("a subspecies below its species must not be moved into the genus", P_nova, getByID(PROJECT_KEY, P_minor).getParentId());
    assertEquals("a usage that was not placed is not flagged", 0, verbatimIssueCount(PROJECT_KEY, P_minor, Issue.MATCHING_HIGHERRANK));
    assertEquals("a usage that was not placed is not flagged", 0, verbatimIssueCount(PROJECT_KEY, P_nova, Issue.MATCHING_HIGHERRANK));
  }

  /**
   * A placement anchor is ranked above the usage it places. A genus matching a source synonym was placed below the
   * accepted genus of that synonym: Hierochloë below Anthoxanthum and Calammophila below Calamagrostis in release
   * 317057. It goes below the family now.
   */
  @Test
  public void nameMatchAnchorsAboveTheRankOfTheUsage() throws Exception {
    final String T_Poaceae = "T_Poaceae";
    final String T_Anthoxanthum = "T_Anthoxanthum";
    final String T_Hierochloe = "T_Hierochloe";
    final String P_Anthoxanthum = "p_Anthoxanthum";
    final String P_Hierochloe_syn = "p_Hierochloe_syn";
    final String P_Hierochloe = "p_Hierochloe";
    insertTaxon(targetKey, T_Poaceae, T_Animalia, Rank.FAMILY, "Poaceae");
    insertTaxon(targetKey, T_Anthoxanthum, T_Poaceae, Rank.GENUS, "Anthoxanthum");
    insertSynonym(targetKey, T_Hierochloe, T_Anthoxanthum, Rank.GENUS, "Hierochloe");

    insertTaxonWithIdentifier(PROJECT_KEY, P_Anthoxanthum, null, Rank.GENUS, "Anthoxanthum", T_Anthoxanthum);
    insertSynonymWithIdentifier(PROJECT_KEY, P_Hierochloe_syn, P_Anthoxanthum, Rank.GENUS, "Hierochloe", T_Hierochloe);
    // the same genus once more, accepted and without identifier. The source synonym is taken, so it is only placed
    insertTaxon(PROJECT_KEY, P_Hierochloe, null, Rank.GENUS, "Hierochloe");
    rematchNames();

    runHierarchySync();

    NameUsageBase family = getByName(PROJECT_KEY, Rank.FAMILY, "Poaceae");
    assertNotNull("the family should have been imported", family);
    assertEquals(family.getId(), getByID(PROJECT_KEY, P_Anthoxanthum).getParentId());
    NameUsageBase hierochloe = getByID(PROJECT_KEY, P_Hierochloe);
    assertTrue(hierochloe.getStatus().isTaxon());
    assertEquals("a genus must not be placed below a genus", family.getId(), hierochloe.getParentId());
    assertHasVerbatimIssue(PROJECT_KEY, P_Hierochloe, Issue.MATCHING_HIGHERRANK);
  }

  /**
   * Full name match: a species that exists in the source but was never id-matched is placed under its genus
   * (imported) and treated like an identifier match - it gains the source identifier and is no higher rank
   * placement. See backend#1582.
   */
  @Test
  public void nameMatchFullMatchPlacesUnderGenus() throws Exception {
    final String T_Caryo = "T_Caryophyllaceae";
    final String T_Agrostemma = "T_Agrostemma";
    final String T_Ag_githago = "T_Ag_githago";
    final String P_floating = "p_ag_githago";

    insertTaxon(targetKey, T_Caryo, T_Animalia, Rank.FAMILY, "Caryophyllaceae");
    insertTaxon(targetKey, T_Agrostemma, T_Caryo, Rank.GENUS, "Agrostemma");
    insertTaxon(targetKey, T_Ag_githago, T_Agrostemma, Rank.SPECIES, "Agrostemma githago");

    insertTaxon(PROJECT_KEY, P_floating, null, Rank.SPECIES, "Agrostemma githago");

    // reset the shared in-memory nidx so stale IDs from prior tests do not cause FK violations
    NameMatchingRule.getIndex().reset();
    matchingRule.rematch(targetKey);
    matchingRule.rematch(PROJECT_KEY);

    runHierarchySync();

    NameUsageBase genus = getByName(PROJECT_KEY, Rank.GENUS, "Agrostemma");
    assertNotNull("genus Agrostemma should have been imported", genus);
    NameUsageBase floating = getByID(PROJECT_KEY, P_floating);
    assertEquals("floating species should nest under its genus", genus.getId(), floating.getParentId());
    assertHasIdentifier(floating, SCOPE, T_Ag_githago);
    assertEquals("a full match is no higher rank placement", 0,
      verbatimIssueCount(PROJECT_KEY, P_floating, Issue.MATCHING_HIGHERRANK));
  }

  /**
   * Name-match fallback, ambiguous: when the source has two genera sharing the same canonical name,
   * the higher-rank match is AMBIGUOUS and the floating species is left at the root, unflagged.
   */
  @Test
  public void nameMatchAmbiguousLeavesUsageUntouched() throws Exception {
    final String T_FamA = "T_FamA";
    final String T_FamB = "T_FamB";
    final String T_GenusA = "T_GenusA";
    final String T_GenusB = "T_GenusB";
    final String P_floating = "p_dupgenus_spec";

    // two genera "Dupgenus" under different families => higher match is ambiguous
    insertTaxon(targetKey, T_FamA, T_Animalia, Rank.FAMILY, "Aaaaceae");
    insertTaxon(targetKey, T_FamB, T_Animalia, Rank.FAMILY, "Bbbbceae");
    insertTaxon(targetKey, T_GenusA, T_FamA, Rank.GENUS, "Dupgenus");
    insertTaxon(targetKey, T_GenusB, T_FamB, Rank.GENUS, "Dupgenus");

    insertTaxon(PROJECT_KEY, P_floating, null, Rank.SPECIES, "Dupgenus specia");

    // reset the shared in-memory nidx so stale IDs from prior tests do not cause FK violations
    NameMatchingRule.getIndex().reset();
    matchingRule.rematch(targetKey);
    matchingRule.rematch(PROJECT_KEY);

    runHierarchySync();

    NameUsageBase floating = getByID(PROJECT_KEY, P_floating);
    assertNull("ambiguous floating species should stay at the root", floating.getParentId());
    assertEquals("ambiguous floating species must not be flagged", 0,
      verbatimIssueCount(PROJECT_KEY, P_floating, Issue.MATCHING_HIGHERRANK));
  }

  /**
   * Name-match fallback ignores synonyms: a floating synonym whose name matches a source genus is
   * not re-parented (its parent stays its accepted taxon).
   */
  @Test
  public void nameMatchSkipsSynonyms() throws Exception {
    final String T_Caryo = "T_Caryophyllaceae";
    final String T_Agrostemma = "T_Agrostemma";
    final String P_acc = "p_acc_genus";
    final String P_syn = "p_syn_under_acc";

    insertTaxon(targetKey, T_Caryo, T_Animalia, Rank.FAMILY, "Caryophyllaceae");
    insertTaxon(targetKey, T_Agrostemma, T_Caryo, Rank.GENUS, "Agrostemma");

    insertTaxon(PROJECT_KEY, P_acc, null, Rank.GENUS, "Somegenus");
    insertSynonym(PROJECT_KEY, P_syn, P_acc, Rank.SPECIES, "Agrostemma githago");

    // reset the shared in-memory nidx so stale IDs from prior tests do not cause FK violations
    NameMatchingRule.getIndex().reset();
    matchingRule.rematch(targetKey);
    matchingRule.rematch(PROJECT_KEY);

    runHierarchySync();

    NameUsageBase syn = getByID(PROJECT_KEY, P_syn);
    assertTrue("synonym should stay a synonym", syn.getStatus().isSynonym());
    assertEquals("synonym parent must be unchanged", P_acc, syn.getParentId());
  }

  /**
   * Idempotency of name-match placement under a STABLE (deduped) project genus. The project provides
   * an existing accepted genus "Alchemilla" with NO identifier (dedup reuses it by name) and a
   * floating accepted species "Alchemilla mollis" at root with NO identifier. The genus is NOT
   * tagged by the sector and therefore survives {@code deleteBySector}. A second sync run must:
   * (a) still find exactly one "Alchemilla" genus with the original id and no sector tag, (b) leave
   * the floating species' parentId unchanged, and (c) produce exactly one MATCHING_HIGHERRANK issue
   * (no duplication from re-flagging the already-correctly-placed usage).
   */
  @Test
  public void nameMatchHigherRankIdempotentUnderDedupedGenus() throws Exception {
    final String T_Rosaceae = "T_Rosaceae";
    final String T_Alchemilla = "T_Alchemilla";
    final String P_Alchemilla = "p_Alchemilla";
    final String P_floating = "p_alch_mollis";

    // Source: Animalia > Rosaceae > Alchemilla (no species in source, so floating species gets a
    // HIGHERRANK match to the genus Alchemilla).
    insertTaxon(targetKey, T_Rosaceae, T_Animalia, Rank.FAMILY, "Rosaceae");
    insertTaxon(targetKey, T_Alchemilla, T_Rosaceae, Rank.GENUS, "Alchemilla");

    // Project: an existing accepted genus "Alchemilla" WITHOUT identifier (dedup will reuse it by
    // name, and deleteBySector will NOT wipe it since it has no sector tag), plus a floating
    // accepted species at root WITHOUT identifier.
    insertTaxon(PROJECT_KEY, P_Alchemilla, null, Rank.GENUS, "Alchemilla");
    insertTaxon(PROJECT_KEY, P_floating, null, Rank.SPECIES, "Alchemilla mollis");

    // reset the shared in-memory nidx so stale IDs from prior tests do not cause FK violations
    NameMatchingRule.getIndex().reset();
    matchingRule.rematch(targetKey);
    matchingRule.rematch(PROJECT_KEY);

    // Run 1 — initial placement
    runHierarchySync();

    List<NameUsageBase> alch = listByName(PROJECT_KEY, Rank.GENUS, "Alchemilla");
    assertEquals("expected exactly one Alchemilla genus after run 1", 1, alch.size());
    assertEquals("genus should be the original project entry (deduped, not imported)", P_Alchemilla, alch.get(0).getId());
    assertNull("reused project genus must not be tagged with the sector", alch.get(0).getSectorKey());

    NameUsageBase floating = getByID(PROJECT_KEY, P_floating);
    assertEquals("floating species should nest under the existing project genus after run 1", P_Alchemilla, floating.getParentId());

    // Run 2 — exercises the "unchanged → still flag" idempotency branch in placeNameMatches
    runHierarchySync();

    alch = listByName(PROJECT_KEY, Rank.GENUS, "Alchemilla");
    assertEquals("second run must not duplicate the Alchemilla genus", 1, alch.size());
    assertEquals("genus id must remain the original project entry after second run", P_Alchemilla, alch.get(0).getId());
    assertNull("reused genus must still not be tagged with the sector after second run", alch.get(0).getSectorKey());

    floating = getByID(PROJECT_KEY, P_floating);
    assertEquals("floating species parent must be unchanged after second run", P_Alchemilla, floating.getParentId());
    assertEquals("MATCHING_HIGHERRANK should appear exactly once after the second run (no duplication)",
      1, verbatimIssueCount(PROJECT_KEY, P_floating, Issue.MATCHING_HIGHERRANK));
  }

  /**
   * An unranked project usage is never name-placed. UsageMatcher skips its rank filter outright for an
   * unranked query, so such a name matches any canonical homonym at any rank - which put a project's
   * unranked container "Biota" under the plant genus Platycladus.
   * https://github.com/CatalogueOfLife/backend/issues/1575
   */
  @Test
  public void nameMatchSkipsUnrankedNames() throws Exception {
    final String T_Bioticaceae = "T_Bioticaceae";
    final String T_Biotica = "T_Biotica";
    final String P_container = "p_biotica_container";

    // source holds a genus of that name in an unrelated lineage
    insertTaxon(targetKey, T_Bioticaceae, T_Animalia, Rank.FAMILY, "Bioticaceae");
    insertTaxon(targetKey, T_Biotica, T_Bioticaceae, Rank.GENUS, "Biotica");

    // project holds a hand made unranked container of the same name at the root
    insertTaxon(PROJECT_KEY, P_container, null, Rank.UNRANKED, "Biotica");

    NameMatchingRule.getIndex().reset();
    matchingRule.rematch(targetKey);
    matchingRule.rematch(PROJECT_KEY);

    runHierarchySync();

    NameUsageBase container = getByID(PROJECT_KEY, P_container);
    assertNull("an unranked container must never be re-parented by a name match", container.getParentId());
    assertEquals(0, verbatimIssueCount(PROJECT_KEY, P_container, Issue.MATCHING_HIGHERRANK));
  }

  /**
   * A taxon other sectors attach into is a structural anchor of the project. Moving it drags every
   * sector's output along, so the name-match fallback must leave it alone even when it matches cleanly.
   */
  @Test
  public void nameMatchSkipsSectorTargets() throws Exception {
    final String T_Anchorfam = "T_Anchorfam";
    final String T_Anchorgenus = "T_Anchorgenus";
    final String P_target = "p_anchor_target";

    insertTaxon(targetKey, T_Anchorfam, T_Animalia, Rank.FAMILY, "Anchoridae");
    insertTaxon(targetKey, T_Anchorgenus, T_Anchorfam, Rank.GENUS, "Anchorgenus");

    insertTaxon(PROJECT_KEY, P_target, null, Rank.GENUS, "Anchorgenus");
    createAttachSectorWithTarget(getByID(PROJECT_KEY, P_target));

    NameMatchingRule.getIndex().reset();
    matchingRule.rematch(targetKey);
    matchingRule.rematch(PROJECT_KEY);

    runHierarchySync();

    NameUsageBase target = getByID(PROJECT_KEY, P_target);
    assertNull("a sector target must never be re-parented by a name match", target.getParentId());
    assertEquals(0, verbatimIssueCount(PROJECT_KEY, P_target, Issue.MATCHING_HIGHERRANK));
  }

  /**
   * A source identifier the source no longer knows must not shadow the name-match fallback: sources
   * delete and reissue ids, and trusting the mere presence of one leaves the usage unplaced forever.
   */
  @Test
  public void nameMatchRescuesStaleIdentifier() throws Exception {
    final String T_Stalefam = "T_Stalefam";
    final String T_Stalegenus = "T_Stalegenus";
    final String T_Stalesp = "T_Stalesp";
    final String P_floating = "p_stale_species";

    insertTaxon(targetKey, T_Stalefam, T_Animalia, Rank.FAMILY, "Staleidae");
    insertTaxon(targetKey, T_Stalegenus, T_Stalefam, Rank.GENUS, "Stalegenus");
    insertTaxon(targetKey, T_Stalesp, T_Stalegenus, Rank.SPECIES, "Stalegenus specia");

    // the project still points at an id the source has since deleted
    insertTaxonWithIdentifier(PROJECT_KEY, P_floating, null, Rank.SPECIES, "Stalegenus specia", "T_DELETED_BY_SOURCE");

    NameMatchingRule.getIndex().reset();
    matchingRule.rematch(targetKey);
    matchingRule.rematch(PROJECT_KEY);

    runHierarchySync();

    NameUsageBase genus = getByName(PROJECT_KEY, Rank.GENUS, "Stalegenus");
    assertNotNull("genus should have been imported for the name match", genus);
    NameUsageBase floating = getByID(PROJECT_KEY, P_floating);
    assertEquals("a usage with a stale identifier must be placed by name instead", genus.getId(), floating.getParentId());
    assertHasIdentifier(floating, SCOPE, T_Stalesp);

    // the next run follows the identifier that still resolves and adds no further one
    runHierarchySync();
    assertEquals(2, getByID(PROJECT_KEY, P_floating).getIdentifier().size());
  }

  /**
   * The floating usage is matched with its own project classification, so the matcher can apply its
   * taxonomic group filter. Without it a zoological name silently matches its botanical homonym and the
   * usage is re-parented into the wrong kingdom.
   */
  @Test
  public void nameMatchRejectsDisparateKingdom() throws Exception {
    final String T_Plantae = "T_Plantae";
    final String T_Lamiaceae = "T_Lamiaceae";
    final String T_Homonymus = "T_Homonymus";
    final String P_Animalia = "p_Animalia";
    final String P_floating = "p_homonymus_specia";

    // the source knows this genus only as a plant
    insertTaxon(targetKey, T_Plantae, null, Rank.KINGDOM, "Plantae");
    insertTaxon(targetKey, T_Lamiaceae, T_Plantae, Rank.FAMILY, "Lamiaceae");
    insertTaxon(targetKey, T_Homonymus, T_Lamiaceae, Rank.GENUS, "Homonymus");

    // the project knows it as an animal
    insertTaxon(PROJECT_KEY, P_Animalia, null, Rank.KINGDOM, "Animalia");
    insertTaxon(PROJECT_KEY, P_floating, P_Animalia, Rank.SPECIES, "Homonymus specia");

    NameMatchingRule.getIndex().reset();
    matchingRule.rematch(targetKey);
    matchingRule.rematch(PROJECT_KEY);

    runHierarchySync();

    // the genus candidate is rejected as a different taxonomic group, so the walk up settles on the
    // kingdom the usage already sits under - a no-op placement rather than a jump into the plants
    NameUsageBase floating = getByID(PROJECT_KEY, P_floating);
    assertEquals("an animal must not be placed under its botanical homonym", P_Animalia, floating.getParentId());
    assertNull("the botanical genus must not have been imported", getByName(PROJECT_KEY, Rank.GENUS, "Homonymus"));
    assertNull("no part of the botanical lineage may be imported", getByName(PROJECT_KEY, Rank.FAMILY, "Lamiaceae"));
  }

  // ---------- a synonym of an accepted taxon the project lacks, backend#1582 ----------

  static final String T_Planorbidae = "T_Planorbidae";
  static final String T_Armiger = "T_Armiger";
  static final String T_Arm_crista = "T_Arm_crista";
  static final String T_Gyr_crista = "T_Gyr_crista";
  static final String P_Gyr_crista = "p_Gyr_crista";

  /**
   * The project name carries the id of a source synonym whose accepted taxon the project does not hold.
   * The accepted has to be imported and the project name demoted to its synonym. It used to stay accepted
   * and was moved under the accepted's genus instead: Gyraulus crista under Armiger in the Archis project.
   * https://github.com/CatalogueOfLife/backend/issues/1582
   */
  @Test
  public void idMatchedSynonymOfMissingAcceptedIsDemoted() throws Exception {
    populateArmigerCrista(null);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Gyr_crista, null, Rank.SPECIES, "Gyraulus crista", T_Gyr_crista);

    runHierarchySync();

    assertDemotedToImportedArmigerCrista();
  }

  /**
   * A re-run deletes the imported accepted the demoted synonym points at. The synonym is then a project
   * synonym of a source synonym and has to be retargeted to the re-imported accepted.
   */
  @Test
  public void demotionToImportedAcceptedSurvivesRerun() throws Exception {
    populateArmigerCrista(null);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Gyr_crista, null, Rank.SPECIES, "Gyraulus crista", T_Gyr_crista);

    runHierarchySync();
    int taxa = countDataset(PROJECT_KEY, false);
    int synonyms = countDataset(PROJECT_KEY, true);

    runHierarchySync();

    assertEquals("a second sync must not duplicate accepted taxa", taxa, countDataset(PROJECT_KEY, false));
    assertEquals("a second sync must not duplicate synonyms", synonyms, countDataset(PROJECT_KEY, true));
    assertDemotedToImportedArmigerCrista();
  }

  /**
   * A full name match is as good as an identifier: without one the name is demoted all the same, and it
   * gains the source identifier so the next run can find the synonym it became.
   */
  @Test
  public void exactNameMatchSynonymOfMissingAcceptedIsDemoted() throws Exception {
    populateArmigerCrista(null);
    insertTaxon(PROJECT_KEY, P_Gyr_crista, null, Rank.SPECIES, "Gyraulus crista");
    rematchNames();

    runHierarchySync();

    assertDemotedToImportedArmigerCrista();
    assertHasIdentifier(getByID(PROJECT_KEY, P_Gyr_crista), SCOPE, T_Gyr_crista);
    assertEquals("a full match is no higher rank placement", 0,
      verbatimIssueCount(PROJECT_KEY, P_Gyr_crista, Issue.MATCHING_HIGHERRANK));
  }

  /**
   * The source synonym carries an authorship the project name lacks - the shape of the Archis text tree names.
   */
  @Test
  public void variantNameMatchSynonymOfMissingAcceptedIsDemoted() throws Exception {
    populateArmigerCrista(auth("Linnaeus", "1758"));
    insertTaxon(PROJECT_KEY, P_Gyr_crista, null, Rank.SPECIES, "Gyraulus crista");
    rematchNames();

    runHierarchySync();

    assertDemotedToImportedArmigerCrista();
    assertHasIdentifier(getByID(PROJECT_KEY, P_Gyr_crista), SCOPE, T_Gyr_crista);
  }

  /**
   * Once demoted a name-matched usage is a synonym and never name matched again, so only the identifier it
   * gained keeps it attached to the accepted that the re-run imports anew.
   */
  @Test
  public void nameMatchedDemotionSurvivesRerun() throws Exception {
    populateArmigerCrista(null);
    insertTaxon(PROJECT_KEY, P_Gyr_crista, null, Rank.SPECIES, "Gyraulus crista");
    rematchNames();

    runHierarchySync();
    runHierarchySync();

    assertDemotedToImportedArmigerCrista();
    assertEquals("a re-run must not add the identifier again", 1, getByID(PROJECT_KEY, P_Gyr_crista).getIdentifier().size());
  }

  /**
   * The accepted exists in the project already, without any identifier. It is reused, not imported again.
   */
  @Test
  public void demotesToExistingProjectAccepted() throws Exception {
    final String P_Armiger = "p_Armiger";
    final String P_Arm_crista = "p_Arm_crista";
    populateArmigerCrista(null);
    insertTaxon(PROJECT_KEY, P_Armiger, null, Rank.GENUS, "Armiger");
    insertTaxon(PROJECT_KEY, P_Arm_crista, P_Armiger, Rank.SPECIES, "Armiger crista");
    insertTaxonWithIdentifier(PROJECT_KEY, P_Gyr_crista, null, Rank.SPECIES, "Gyraulus crista", T_Gyr_crista);
    rematchNames();

    runHierarchySync();

    NameUsageBase accepted = getByName(PROJECT_KEY, Rank.SPECIES, "Armiger crista");
    assertEquals("the existing project Armiger crista must be reused", P_Arm_crista, accepted.getId());
    assertNull(accepted.getSectorKey());
    NameUsageBase gyr = getByID(PROJECT_KEY, P_Gyr_crista);
    assertTrue(gyr.getStatus().isSynonym());
    assertEquals(P_Arm_crista, gyr.getParentId());
  }

  /**
   * An infraspecific accepted whose species the project does not hold brings its species. It used to go right into
   * the genus: 45 of the 56 PARENT_SPECIES_MISSING issues of Archis release 317046 were such imports. The species
   * brings nothing else, its other infraspecific taxa stay in the source.
   */
  @Test
  public void importedInfraspecificAcceptedNestsUnderImportedSpecies() throws Exception {
    final String T_Arm_crista_cristata = "T_Arm_crista_cristata";
    final String T_Arm_crista_crista = "T_Arm_crista_crista";
    final String T_Gyr_crista_cristata = "T_Gyr_crista_cristata";
    final String P_Gyr_crista_cristata = "p_Gyr_crista_cristata";
    populateArmigerCrista(null);
    insertTaxon(targetKey, T_Arm_crista_cristata, T_Arm_crista, Rank.SUBSPECIES, "Armiger crista cristata");
    insertTaxon(targetKey, T_Arm_crista_crista, T_Arm_crista, Rank.SUBSPECIES, "Armiger crista crista");
    insertSynonym(targetKey, T_Gyr_crista_cristata, T_Arm_crista_cristata, Rank.SUBSPECIES, "Gyraulus crista cristata");
    insertTaxonWithIdentifier(PROJECT_KEY, P_Gyr_crista_cristata, null, Rank.SUBSPECIES, "Gyraulus crista cristata", T_Gyr_crista_cristata);

    runHierarchySync();
    final String speciesId = assertCristataUnderImportedSpecies(P_Gyr_crista_cristata);
    final int taxa = countDataset(PROJECT_KEY, false);

    runHierarchySync();
    assertEquals("a re-run keeps the id of the imported species", speciesId, assertCristataUnderImportedSpecies(P_Gyr_crista_cristata));
    assertEquals("a re-run must not duplicate taxa", taxa, countDataset(PROJECT_KEY, false));
  }

  /**
   * @return the id of the imported species
   */
  private String assertCristataUnderImportedSpecies(String gyrId) {
    NameUsageBase armiger = getByName(PROJECT_KEY, Rank.GENUS, "Armiger");
    assertNotNull(armiger);
    NameUsageBase species = getByName(PROJECT_KEY, Rank.SPECIES, "Armiger crista");
    assertNotNull("the species of the missing infraspecific accepted should have been imported", species);
    assertTrue(species.getStatus().isTaxon());
    assertEquals(hierarchySector.getId(), species.getSectorKey());
    assertEquals(armiger.getId(), species.getParentId());
    NameUsageBase accepted = getByName(PROJECT_KEY, Rank.SUBSPECIES, "Armiger crista cristata");
    assertNotNull("the missing infraspecific accepted should have been imported", accepted);
    assertEquals("it nests under its imported species", species.getId(), accepted.getParentId());
    assertNull("the other infraspecific taxa of the species are not imported",
      getByName(PROJECT_KEY, Rank.SUBSPECIES, "Armiger crista crista"));
    NameUsageBase gyr = getByID(PROJECT_KEY, gyrId);
    assertTrue(gyr.getStatus().isSynonym());
    assertEquals(accepted.getId(), gyr.getParentId());
    return species.getId();
  }

  // ---------- autonyms the project does not have, backend#1720 ----------

  static final String T_Euphthiracaridae = "T_Euphthiracaridae";
  static final String T_Acrotritia = "T_Acrotritia";
  static final String T_Acr_ardua = "T_Acr_ardua";
  static final String T_Acr_ardua_ardua = "T_Acr_ardua_ardua";
  static final String T_Acr_ardua_americana = "T_Acr_ardua_americana";
  static final String T_Rhy_ardua = "T_Rhy_ardua";
  static final String T_Hop_ardua = "T_Hop_ardua";
  static final String T_Rhy_ardua_ardua = "T_Rhy_ardua_ardua";
  static final String T_Rhy_ardua_americana = "T_Rhy_ardua_americana";
  static final String T_Pht_arduus = "T_Pht_arduus";
  static final String P_Acr_ardua = "p_Acr_ardua";
  static final String P_Rhy_ardua = "p_Rhy_ardua";
  static final String P_Rhy_ardua_ardua = "p_Rhy_ardua_ardua";

  /**
   * Source: Animalia > Euphthiracaridae > Acrotritia > Acrotritia ardua with the synonym Phthiracarus arduus and two
   * subspecies: the autonym Acrotritia ardua ardua with the synonyms Rhysotritia ardua, Hoplophora ardua and
   * Rhysotritia ardua ardua, and Acrotritia ardua americana with the synonym Rhysotritia ardua americana.
   * COL keeps the synonyms of a species with subspecies on its autonym, see backend#1720.
   */
  private static void populateArdua() {
    insertTaxon(targetKey, T_Euphthiracaridae, T_Animalia, Rank.FAMILY, "Euphthiracaridae");
    insertTaxon(targetKey, T_Acrotritia, T_Euphthiracaridae, Rank.GENUS, "Acrotritia");
    insertTaxon(targetKey, T_Acr_ardua, T_Acrotritia, Rank.SPECIES, "Acrotritia ardua");
    insertSynonym(targetKey, T_Pht_arduus, T_Acr_ardua, Rank.SPECIES, "Phthiracarus arduus");
    insertTaxon(targetKey, T_Acr_ardua_ardua, T_Acr_ardua, Rank.SUBSPECIES, "Acrotritia ardua ardua");
    insertSynonym(targetKey, T_Rhy_ardua, T_Acr_ardua_ardua, Rank.SPECIES, "Rhysotritia ardua");
    insertSynonym(targetKey, T_Hop_ardua, T_Acr_ardua_ardua, Rank.SPECIES, "Hoplophora ardua");
    insertSynonym(targetKey, T_Rhy_ardua_ardua, T_Acr_ardua_ardua, Rank.SUBSPECIES, "Rhysotritia ardua ardua");
    insertTaxon(targetKey, T_Acr_ardua_americana, T_Acr_ardua, Rank.SUBSPECIES, "Acrotritia ardua americana");
    insertSynonym(targetKey, T_Rhy_ardua_americana, T_Acr_ardua_americana, Rank.SUBSPECIES, "Rhysotritia ardua americana");
  }

  /**
   * The project has the species but not its autonym. The synonyms COL keeps on the autonym become synonyms of the
   * species, while neither the autonym nor the other subspecies nor their synonyms enter the project.
   */
  @Test
  public void foldedAutonymGivesItsSynonymsToTheSpecies() throws Exception {
    populateArdua();
    insertTaxonWithIdentifier(PROJECT_KEY, P_Acr_ardua, null, Rank.SPECIES, "Acrotritia ardua", T_Acr_ardua);

    runHierarchySync();
    final int taxa = countDataset(PROJECT_KEY, false);
    final int synonyms = countDataset(PROJECT_KEY, true);
    assertArduaSynonymsOnSpecies(P_Acr_ardua);

    runHierarchySync();
    assertArduaSynonymsOnSpecies(P_Acr_ardua);
    assertEquals("a re-run must not duplicate taxa", taxa, countDataset(PROJECT_KEY, false));
    assertEquals("a re-run must not duplicate synonyms", synonyms, countDataset(PROJECT_KEY, true));
  }

  private void assertArduaSynonymsOnSpecies(String speciesId) {
    assertSynonymOf(speciesId, Rank.SPECIES, "Phthiracarus arduus");
    assertSynonymOf(speciesId, Rank.SPECIES, "Rhysotritia ardua");
    assertSynonymOf(speciesId, Rank.SPECIES, "Hoplophora ardua");
    assertSynonymOf(speciesId, Rank.SUBSPECIES, "Rhysotritia ardua ardua");
    assertNull("the autonym is folded into its species", getByName(PROJECT_KEY, Rank.SUBSPECIES, "Acrotritia ardua ardua"));
    assertNull("no other subspecies enters the project", getByName(PROJECT_KEY, Rank.SUBSPECIES, "Acrotritia ardua americana"));
    assertNull("nor its synonyms", getByName(PROJECT_KEY, Rank.SUBSPECIES, "Rhysotritia ardua americana"));
  }

  /** With foldAutonyms off the project only gets the synonyms COL has for the species itself. */
  @Test
  public void foldAutonymsOffCopiesOnlyTheSynonymsOfTheSpecies() throws Exception {
    updateSettings(s -> s.setFoldAutonyms(false));
    populateArdua();
    insertTaxonWithIdentifier(PROJECT_KEY, P_Acr_ardua, null, Rank.SPECIES, "Acrotritia ardua", T_Acr_ardua);

    runHierarchySync();

    assertSynonymOf(P_Acr_ardua, Rank.SPECIES, "Phthiracarus arduus");
    assertNull(getByName(PROJECT_KEY, Rank.SPECIES, "Hoplophora ardua"));
    assertNull(getByName(PROJECT_KEY, Rank.SPECIES, "Rhysotritia ardua"));
    assertNull(getByName(PROJECT_KEY, Rank.SUBSPECIES, "Acrotritia ardua ardua"));
  }

  /**
   * A species of the project that COL has as a synonym of an autonym becomes a synonym of the species when the
   * project lacks the autonym. The Archis species Rhysotritia ardua brought the subspecies Acrotritia ardua ardua into
   * the project, which lists species only.
   */
  @Test
  public void speciesMatchedToSynonymOfAutonymIsDemotedToTheSpecies() throws Exception {
    populateArdua();
    insertTaxonWithIdentifier(PROJECT_KEY, P_Rhy_ardua, null, Rank.SPECIES, "Rhysotritia ardua", T_Rhy_ardua);

    runHierarchySync();
    final String speciesId = assertRhysotritiaDemotedToImportedSpecies();
    final int taxa = countDataset(PROJECT_KEY, false);
    final int synonyms = countDataset(PROJECT_KEY, true);

    runHierarchySync();
    assertEquals("a re-run keeps the id of the imported species", speciesId, assertRhysotritiaDemotedToImportedSpecies());
    assertEquals("a re-run must not duplicate taxa", taxa, countDataset(PROJECT_KEY, false));
    assertEquals("a re-run must not duplicate synonyms", synonyms, countDataset(PROJECT_KEY, true));
  }

  /**
   * @return the id of the imported species
   */
  private String assertRhysotritiaDemotedToImportedSpecies() {
    NameUsageBase genus = getByName(PROJECT_KEY, Rank.GENUS, "Acrotritia");
    assertNotNull(genus);
    NameUsageBase species = getByName(PROJECT_KEY, Rank.SPECIES, "Acrotritia ardua");
    assertNotNull("the species of the autonym should have been imported", species);
    assertTrue(species.getStatus().isTaxon());
    assertEquals(genus.getId(), species.getParentId());
    NameUsageBase rhy = getByID(PROJECT_KEY, P_Rhy_ardua);
    assertTrue("Rhysotritia ardua should have been demoted", rhy.getStatus().isSynonym());
    assertEquals("Rhysotritia ardua should be a synonym of the species", species.getId(), rhy.getParentId());
    assertEquals("the demoted name must not be copied in again", 1, listByName(PROJECT_KEY, Rank.SPECIES, "Rhysotritia ardua").size());
    assertSynonymOf(species.getId(), Rank.SPECIES, "Hoplophora ardua");
    assertSynonymOf(species.getId(), Rank.SPECIES, "Phthiracarus arduus");
    assertNull("the autonym is folded into its species", getByName(PROJECT_KEY, Rank.SUBSPECIES, "Acrotritia ardua ardua"));
    return species.getId();
  }

  /** The project species is reused as the accepted name, nothing is imported. */
  @Test
  public void speciesMatchedToSynonymOfAutonymIsDemotedToTheExistingSpecies() throws Exception {
    populateArdua();
    insertTaxonWithIdentifier(PROJECT_KEY, P_Acr_ardua, null, Rank.SPECIES, "Acrotritia ardua", T_Acr_ardua);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Rhy_ardua, null, Rank.SPECIES, "Rhysotritia ardua", T_Rhy_ardua);

    for (int run = 1; run <= 2; run++) {
      runHierarchySync();
      NameUsageBase rhy = getByID(PROJECT_KEY, P_Rhy_ardua);
      assertTrue(rhy.getStatus().isSynonym());
      assertEquals(P_Acr_ardua, rhy.getParentId());
      assertEquals("one Acrotritia ardua only", 1, listByName(PROJECT_KEY, Rank.SPECIES, "Acrotritia ardua").size());
      assertSynonymOf(P_Acr_ardua, Rank.SPECIES, "Hoplophora ardua");
      assertNull(getByName(PROJECT_KEY, Rank.SUBSPECIES, "Acrotritia ardua ardua"));
    }
  }

  /** With foldAutonyms off the autonym is imported to demote the species to, as COL has it. */
  @Test
  public void foldAutonymsOffDemotesToTheImportedAutonym() throws Exception {
    updateSettings(s -> s.setFoldAutonyms(false));
    populateArdua();
    insertTaxonWithIdentifier(PROJECT_KEY, P_Rhy_ardua, null, Rank.SPECIES, "Rhysotritia ardua", T_Rhy_ardua);

    runHierarchySync();

    assertRhysotritiaUnderImportedAutonym(P_Rhy_ardua);
  }

  /** A name of infraspecific rank still brings the autonym: the project then holds subspecies of the species. */
  @Test
  public void infraspecificNameMatchedToSynonymOfAutonymBringsTheAutonym() throws Exception {
    populateArdua();
    insertTaxonWithIdentifier(PROJECT_KEY, P_Rhy_ardua_ardua, null, Rank.SUBSPECIES, "Rhysotritia ardua ardua", T_Rhy_ardua_ardua);

    for (int run = 1; run <= 2; run++) {
      runHierarchySync();
      NameUsageBase autonym = assertRhysotritiaUnderImportedAutonym(P_Rhy_ardua_ardua);
      assertSynonymOf(autonym.getId(), Rank.SPECIES, "Hoplophora ardua");
      assertSynonymOf(autonym.getId(), Rank.SPECIES, "Rhysotritia ardua");
    }
  }

  private NameUsageBase assertRhysotritiaUnderImportedAutonym(String projectId) {
    NameUsageBase species = getByName(PROJECT_KEY, Rank.SPECIES, "Acrotritia ardua");
    assertNotNull(species);
    NameUsageBase autonym = getByName(PROJECT_KEY, Rank.SUBSPECIES, "Acrotritia ardua ardua");
    assertNotNull("the autonym should have been imported", autonym);
    assertTrue(autonym.getStatus().isTaxon());
    assertEquals(species.getId(), autonym.getParentId());
    NameUsageBase rhy = getByID(PROJECT_KEY, projectId);
    assertTrue(rhy.getStatus().isSynonym());
    assertEquals(autonym.getId(), rhy.getParentId());
    return autonym;
  }

  private static void assertSynonymOf(String acceptedId, Rank rank, String name) {
    List<NameUsageBase> usages = listByName(PROJECT_KEY, rank, name);
    assertEquals("expected exactly one " + name, 1, usages.size());
    NameUsageBase u = usages.get(0);
    assertTrue(name + " should be a synonym", u.getStatus().isSynonym());
    assertEquals(name + " should be a synonym of " + acceptedId, acceptedId, u.getParentId());
  }

  // ---------- inverted synonymy of a genus, the Archis Corallorhiza ----------

  /**
   * The project has the source's accepted genus as a synonym of a genus the source has as its synonym. The source
   * genus is an ancestor to import, and the project synonym identified as it has to be promoted instead of importing
   * a copy: Archis ended up with two accepted Corallorhiza, each with the same copied synonyms.
   */
  @Test
  public void invertedGenusSynonymyPromotesInsteadOfDuplicating() throws Exception {
    final String T_Orchidaceae = "T_Orchidaceae";
    final String T_Corallorhiza = "T_Corallorhiza";
    final String T_Corallorrhiza = "T_Corallorrhiza";
    final String T_Cladorhiza = "T_Cladorhiza";
    final String T_trifida = "T_Corallorhiza_trifida";
    final String P_Corallorhiza = "p_Corallorhiza";
    final String P_Corallorrhiza = "p_Corallorrhiza";
    final String P_trifida = "p_Corallorhiza_trifida";
    insertTaxon(targetKey, T_Orchidaceae, T_Animalia, Rank.FAMILY, "Orchidaceae");
    insertTaxon(targetKey, T_Corallorhiza, T_Orchidaceae, Rank.GENUS, "Corallorhiza");
    insertSynonym(targetKey, T_Corallorrhiza, T_Corallorhiza, Rank.GENUS, "Corallorrhiza");
    insertSynonym(targetKey, T_Cladorhiza, T_Corallorhiza, Rank.GENUS, "Cladorhiza");
    insertTaxon(targetKey, T_trifida, T_Corallorhiza, Rank.SPECIES, "Corallorhiza trifida");

    insertTaxonWithIdentifier(PROJECT_KEY, P_Corallorrhiza, null, Rank.GENUS, "Corallorrhiza", T_Corallorrhiza);
    insertSynonymWithIdentifier(PROJECT_KEY, P_Corallorhiza, P_Corallorrhiza, Rank.GENUS, "Corallorhiza", T_Corallorhiza);
    insertTaxonWithIdentifier(PROJECT_KEY, P_trifida, P_Corallorrhiza, Rank.SPECIES, "Corallorhiza trifida", T_trifida);

    runHierarchySync();
    assertCorallorhizaOnce(P_Corallorhiza, P_Corallorrhiza, P_trifida);

    runHierarchySync();
    assertCorallorhizaOnce(P_Corallorhiza, P_Corallorrhiza, P_trifida);
  }

  private static void assertCorallorhizaOnce(String corallorhizaId, String corallorrhizaId, String trifidaId) {
    List<NameUsageBase> genera = listByName(PROJECT_KEY, Rank.GENUS, "Corallorhiza");
    assertEquals("Corallorhiza must exist only once: " + genera, 1, genera.size());
    NameUsageBase genus = getByID(PROJECT_KEY, corallorhizaId);
    assertTrue("the project synonym is the accepted source genus and must be promoted", genus.getStatus().isTaxon());
    assertEquals(getByName(PROJECT_KEY, Rank.FAMILY, "Orchidaceae").getId(), genus.getParentId());
    NameUsageBase old = getByID(PROJECT_KEY, corallorrhizaId);
    assertTrue(old.getStatus().isSynonym());
    assertEquals(corallorhizaId, old.getParentId());
    assertEquals(corallorhizaId, getByID(PROJECT_KEY, trifidaId).getParentId());
    List<NameUsageBase> cladorhiza = listByName(PROJECT_KEY, Rank.GENUS, "Cladorhiza");
    assertEquals("the synonyms of the source genus are copied once: " + cladorhiza, 1, cladorhiza.size());
    assertEquals(corallorhizaId, cladorhiza.get(0).getParentId());
  }

  /**
   * A project synonym the source has as an accepted species, while its project accepted name is a synonym of a
   * subspecies of that species in the source: Archis has Clausilia parvula with the synonym Clausilia rugosa, COL has
   * Clausilia rugosa with the subspecies Clausilia rugosa parvula and Clausilia parvula as its synonym. The subspecies
   * has to be imported, below its species. That species resolved to the accepted name of the project synonym, so the
   * subspecies was imported below the very name to demote to it, the demotion closed a cycle and was skipped, and
   * Clausilia parvula stayed accepted at the root with a COL subspecies below it (release 317057, Oxychilus
   * helveticus alike). The synonym is promoted first now.
   */
  @Test
  public void synonymIsPromotedBeforeTaxaAreImportedBelowIt() throws Exception {
    final String T_Clausilia = "T_Clausilia";
    final String T_rugosa = "T_rugosa";
    final String T_rugosa_parvula = "T_rugosa_parvula";
    final String T_parvula = "T_parvula";
    final String P_parvula = "p_parvula";
    final String P_rugosa = "p_rugosa";
    insertTaxon(targetKey, T_Clausilia, T_Animalia, Rank.GENUS, "Clausilia");
    insertTaxon(targetKey, T_rugosa, T_Clausilia, Rank.SPECIES, "Clausilia rugosa");
    insertTaxon(targetKey, T_rugosa_parvula, T_rugosa, Rank.SUBSPECIES, "Clausilia rugosa parvula");
    insertSynonym(targetKey, T_parvula, T_rugosa_parvula, Rank.SPECIES, "Clausilia parvula");

    insertTaxonWithIdentifier(PROJECT_KEY, P_parvula, null, Rank.SPECIES, "Clausilia parvula", T_parvula);
    insertSynonymWithIdentifier(PROJECT_KEY, P_rugosa, P_parvula, Rank.SPECIES, "Clausilia rugosa", T_rugosa);
    rematchNames();

    for (int run = 1; run <= 2; run++) {
      runHierarchySync();

      NameUsageBase genus = getByName(PROJECT_KEY, Rank.GENUS, "Clausilia");
      assertNotNull("the genus should have been imported", genus);
      NameUsageBase rugosa = getByID(PROJECT_KEY, P_rugosa);
      assertTrue("run " + run + ": the project synonym is accepted in the source and must be promoted", rugosa.getStatus().isTaxon());
      assertEquals(genus.getId(), rugosa.getParentId());
      assertEquals("the species must not be imported next to the promoted synonym", 1,
        listByName(PROJECT_KEY, Rank.SPECIES, "Clausilia rugosa").size());
      NameUsageBase subspecies = getByName(PROJECT_KEY, Rank.SUBSPECIES, "Clausilia rugosa parvula");
      assertNotNull("the accepted subspecies should have been imported", subspecies);
      assertEquals("run " + run + ": the subspecies belongs below its species", P_rugosa, subspecies.getParentId());
      NameUsageBase parvula = getByID(PROJECT_KEY, P_parvula);
      assertTrue("run " + run + ": the former accepted name is a synonym in the source", parvula.getStatus().isSynonym());
      assertEquals(subspecies.getId(), parvula.getParentId());
    }
  }

  /**
   * A project synonym carries the identifier of a higher source taxon that has nothing to do with its accepted name:
   * the Archis source lists Arvicolinae as a synonym of the skua Stercorarius pomarinus, with the id of COL's vole
   * subfamily. That subfamily resolved to the accepted name of the synonym, and the vole genera Myodes, Microtus and
   * Arvicola were imported below the bird (release 317057). The synonym is the source taxon and is promoted.
   */
  @Test
  public void higherTaxonListedAsSynonymDoesNotAdoptItsAccepted() throws Exception {
    final String T_Cricetidae = "T_Cricetidae";
    final String T_Arvicolinae = "T_Arvicolinae";
    final String T_Microtus = "T_Microtus";
    final String T_arvalis = "T_Microtus_arvalis";
    final String T_Stercorarius = "T_Stercorarius";
    final String T_pomarinus = "T_Stercorarius_pomarinus";
    final String P_pomarinus = "p_pomarinus";
    final String P_Arvicolinae = "p_Arvicolinae";
    final String P_arvalis = "p_arvalis";
    insertTaxon(targetKey, T_Cricetidae, T_Animalia, Rank.FAMILY, "Cricetidae");
    insertTaxon(targetKey, T_Arvicolinae, T_Cricetidae, Rank.SUBFAMILY, "Arvicolinae");
    insertTaxon(targetKey, T_Microtus, T_Arvicolinae, Rank.GENUS, "Microtus");
    insertTaxon(targetKey, T_arvalis, T_Microtus, Rank.SPECIES, "Microtus arvalis");
    insertTaxon(targetKey, T_Stercorarius, T_Animalia, Rank.GENUS, "Stercorarius");
    insertTaxon(targetKey, T_pomarinus, T_Stercorarius, Rank.SPECIES, "Stercorarius pomarinus");

    insertTaxonWithIdentifier(PROJECT_KEY, P_pomarinus, null, Rank.SPECIES, "Stercorarius pomarinus", T_pomarinus);
    insertSynonymWithIdentifier(PROJECT_KEY, P_Arvicolinae, P_pomarinus, Rank.UNRANKED, "Arvicolinae", T_Arvicolinae);
    insertTaxonWithIdentifier(PROJECT_KEY, P_arvalis, null, Rank.SPECIES, "Microtus arvalis", T_arvalis);
    rematchNames();

    runHierarchySync();

    NameUsageBase pomarinus = getByID(PROJECT_KEY, P_pomarinus);
    assertEquals(getByName(PROJECT_KEY, Rank.GENUS, "Stercorarius").getId(), pomarinus.getParentId());
    NameUsageBase arvicolinae = getByID(PROJECT_KEY, P_Arvicolinae);
    assertTrue("the synonym is an accepted taxon in the source", arvicolinae.getStatus().isTaxon());
    assertEquals(getByName(PROJECT_KEY, Rank.FAMILY, "Cricetidae").getId(), arvicolinae.getParentId());
    NameUsageBase microtus = getByName(PROJECT_KEY, Rank.GENUS, "Microtus");
    assertNotNull("the vole genus should have been imported", microtus);
    assertEquals("the vole genus must not end up below the skua", P_Arvicolinae, microtus.getParentId());
    assertEquals(microtus.getId(), getByID(PROJECT_KEY, P_arvalis).getParentId());
  }

  // ---------- a synonym whose source id went stale ----------

  /**
   * A name the sync demoted to an imported accepted keeps the id of the source synonym it was identified as. When the
   * source reissues that synonym, the stale id matched nothing and synonyms were never name matched, so the accepted
   * was not imported again and the name was left a synonym without an accepted name. It is matched by name now.
   */
  @Test
  public void staleIdOfDemotedSynonymIsRescuedByName() throws Exception {
    final String T_Gyr_crista_new = "T_Gyr_crista_reissued";
    populateArmigerCrista(null);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Gyr_crista, null, Rank.SPECIES, "Gyraulus crista", T_Gyr_crista);

    runHierarchySync();
    assertDemotedToImportedArmigerCrista();

    deleteUsage(targetKey, T_Gyr_crista);
    insertSynonym(targetKey, T_Gyr_crista_new, T_Arm_crista, Rank.SPECIES, "Gyraulus crista");
    rematchNames();

    runHierarchySync();

    assertDemotedToImportedArmigerCrista();
    assertHasIdentifier(getByID(PROJECT_KEY, P_Gyr_crista), SCOPE, T_Gyr_crista_new);
    assertEquals(0, verbatimIssueCount(PROJECT_KEY, P_Gyr_crista, Issue.ACCEPTED_ID_INVALID));
  }

  /**
   * Guard for the promotion of name matches: an authorship conflict removes the species candidate, so the
   * usage falls back to a higher rank placement and keeps its status.
   */
  @Test
  public void authorshipConflictStaysPlacementOnly() throws Exception {
    populateArmigerCrista(auth("Linnaeus", "1758"));
    insertTaxon(targetKey, "T_Gyraulus", T_Planorbidae, Rank.GENUS, "Gyraulus");
    insertTaxonWithAuthorship(PROJECT_KEY, P_Gyr_crista, null, Rank.SPECIES, "Gyraulus crista", auth("Smith", "1900"), null);
    rematchNames();

    runHierarchySync();

    NameUsageBase gyraulus = getByName(PROJECT_KEY, Rank.GENUS, "Gyraulus");
    assertNotNull("the genus should have been imported for the higher rank match", gyraulus);
    NameUsageBase gyr = getByID(PROJECT_KEY, P_Gyr_crista);
    assertTrue("a higher rank placement must not change the status", gyr.getStatus().isTaxon());
    assertEquals(gyraulus.getId(), gyr.getParentId());
    assertNull("a higher rank placement must not gain an identifier", gyr.getIdentifier());
    assertHasVerbatimIssue(PROJECT_KEY, P_Gyr_crista, Issue.MATCHING_HIGHERRANK);
    assertNull("nothing may be imported for the conflicting species", getByName(PROJECT_KEY, Rank.SPECIES, "Armiger crista"));
  }

  /**
   * Source: Animalia > Planorbidae > Armiger > Armiger crista, with Gyraulus crista as its synonym.
   * An authorship on the synonym makes an authorless project name a VARIANT rather than an EXACT match.
   */
  private static void populateArmigerCrista(Authorship synonymAuthorship) {
    insertTaxon(targetKey, T_Planorbidae, T_Animalia, Rank.FAMILY, "Planorbidae");
    insertTaxon(targetKey, T_Armiger, T_Planorbidae, Rank.GENUS, "Armiger");
    insertTaxon(targetKey, T_Arm_crista, T_Armiger, Rank.SPECIES, "Armiger crista");
    insertSynonymWithAuthorship(targetKey, T_Gyr_crista, T_Arm_crista, Rank.SPECIES, "Gyraulus crista", synonymAuthorship);
  }

  private void assertDemotedToImportedArmigerCrista() {
    NameUsageBase armiger = getByName(PROJECT_KEY, Rank.GENUS, "Armiger");
    assertNotNull("genus Armiger should have been imported", armiger);
    NameUsageBase accepted = getByName(PROJECT_KEY, Rank.SPECIES, "Armiger crista");
    assertNotNull("the missing accepted Armiger crista should have been imported", accepted);
    assertTrue(accepted.getStatus().isTaxon());
    assertEquals(hierarchySector.getId(), accepted.getSectorKey());
    assertEquals("the imported accepted should nest under its genus", armiger.getId(), accepted.getParentId());
    assertHasIdentifier(accepted, SCOPE, T_Arm_crista);
    assertVerbatimSource(accepted, targetKey, T_Arm_crista);

    NameUsageBase gyr = getByID(PROJECT_KEY, P_Gyr_crista);
    assertTrue("Gyraulus crista should have been demoted to a synonym", gyr.getStatus().isSynonym());
    assertEquals("Gyraulus crista should be a synonym of the imported Armiger crista", accepted.getId(), gyr.getParentId());
    assertEquals("the demoted name must not be copied in again as a synonym", 1,
      listByName(PROJECT_KEY, Rank.SPECIES, "Gyraulus crista").size());
  }

  /** Names must be matched to the names index for the postgres matcher to find candidates. */
  private void rematchNames() {
    // reset the shared in-memory nidx so stale IDs from prior tests do not cause FK violations
    NameMatchingRule.getIndex().reset();
    matchingRule.rematch(targetKey);
    matchingRule.rematch(PROJECT_KEY);
  }

  // ---------- a genus homonym in another kingdom, checklistbank#1762 ----------

  static final String T_Plantae = "T_Plantae";
  static final String T_Moraceae = "T_Moraceae";
  static final String T_Morus_L = "T_Morus_L";
  static final String T_Morus_nigra = "T_Morus_nigra";
  static final String T_Aves = "T_Aves";
  static final String T_Sulidae = "T_Sulidae";
  static final String T_Sula = "T_Sula";
  static final String T_Morus_V = "T_Morus_V";
  static final String T_Morus_bassanus = "T_Morus_bassanus";
  static final String T_Sula_bassana = "T_Sula_bassana";
  static final String P_Plantae = "p_Plantae";
  static final String P_Moraceae = "p_Moraceae";
  static final String P_Morus = "p_Morus";
  static final String P_Morus_nigra = "p_Morus_nigra";
  static final String P_Animalia = "p_Animalia";
  static final String P_Aves = "p_Aves";
  static final String P_Sulidae = "p_Sulidae";
  static final String P_Sula = "p_Sula";
  static final String P_Sula_bassana = "p_Sula_bassana";
  static final String P_Morus_bassanus = "p_Morus_bassanus";

  /**
   * The gannet Morus bassanus is a synonym of Sula bassana in the project but accepted in the source, in the bird genus
   * Morus Vieillot. The project already holds the plant genus Morus, which must not stand in for the bird genus: the
   * Archis release placed the gannet among the mulberries. https://github.com/CatalogueOfLife/checklistbank/issues/1762
   */
  @Test
  public void genusHomonymOfAnotherKingdomIsNotReused() throws Exception {
    populateMorus(true);
    populateProjectMorus(P_Moraceae, T_Morus_L);
    rematchNames();

    runHierarchySync();

    assertGannetInBirdGenus();
  }

  /** The bird genus is imported again on a re-run, and the plant genus stays untouched. */
  @Test
  public void genusHomonymOfAnotherKingdomSurvivesRerun() throws Exception {
    populateMorus(true);
    populateProjectMorus(P_Moraceae, T_Morus_L);
    rematchNames();

    runHierarchySync();
    int taxa = countDataset(PROJECT_KEY, false);
    runHierarchySync();

    assertEquals("a second sync must not duplicate accepted taxa", taxa, countDataset(PROJECT_KEY, false));
    assertGannetInBirdGenus();
  }

  /**
   * Without any identifier on the plant genus only its classification tells it apart from the bird genus. The source
   * has no plant Morus, so the project's is not matched to anything either.
   */
  @Test
  public void genusHomonymIsToldApartByClassification() throws Exception {
    populateMorus(false);
    populateProjectMorus(P_Moraceae, null);
    rematchNames();

    runHierarchySync();

    assertGannetInBirdGenus();
  }

  /**
   * A project genus without any classification gives no taxonomic group to compare, but it is identified as the
   * source's plant Morus already and therefore cannot be the bird genus.
   */
  @Test
  public void genusIdentifiedAsAnotherSourceTaxonIsNotReused() throws Exception {
    populateMorus(true);
    populateProjectMorus(null, T_Morus_L);
    rematchNames();

    runHierarchySync();

    assertGannetInBirdGenus();
  }

  /**
   * Source: Animalia > Aves > Sulidae > Morus Vieillot, 1816 > Morus bassanus, with Sula bassana as its synonym, and the
   * genus Sula. With plants also Plantae > Moraceae > Morus L. > Morus nigra.
   */
  private static void populateMorus(boolean withPlants) {
    if (withPlants) {
      insertTaxon(targetKey, T_Plantae, null, Rank.KINGDOM, "Plantae");
      insertTaxon(targetKey, T_Moraceae, T_Plantae, Rank.FAMILY, "Moraceae");
      insertTaxonWithAuthorship(targetKey, T_Morus_L, T_Moraceae, Rank.GENUS, "Morus", auth("L.", null), null);
      insertTaxon(targetKey, T_Morus_nigra, T_Morus_L, Rank.SPECIES, "Morus nigra");
    }
    insertTaxon(targetKey, T_Aves, T_Animalia, Rank.CLASS, "Aves");
    insertTaxon(targetKey, T_Sulidae, T_Aves, Rank.FAMILY, "Sulidae");
    insertTaxon(targetKey, T_Sula, T_Sulidae, Rank.GENUS, "Sula");
    insertTaxonWithAuthorship(targetKey, T_Morus_V, T_Sulidae, Rank.GENUS, "Morus", auth("Vieillot", "1816"), null);
    insertTaxon(targetKey, T_Morus_bassanus, T_Morus_V, Rank.SPECIES, "Morus bassanus");
    insertSynonym(targetKey, T_Sula_bassana, T_Morus_bassanus, Rank.SPECIES, "Sula bassana");
  }

  /**
   * The project as the Archis attach sectors build it: the gannet accepted as Sula bassana with the synonym Morus
   * bassanus, and the plant genus Morus without authorship.
   *
   * @param plantParent the parent of the plant genus, null for a root
   * @param plantGenusId the source id the plant genus is identified with, null for none
   */
  private static void populateProjectMorus(String plantParent, String plantGenusId) {
    insertTaxon(PROJECT_KEY, P_Plantae, null, Rank.KINGDOM, "Plantae");
    insertTaxon(PROJECT_KEY, P_Moraceae, P_Plantae, Rank.FAMILY, "Moraceae");
    if (plantGenusId == null) {
      insertTaxon(PROJECT_KEY, P_Morus, plantParent, Rank.GENUS, "Morus");
    } else {
      insertTaxonWithIdentifier(PROJECT_KEY, P_Morus, plantParent, Rank.GENUS, "Morus", plantGenusId);
    }
    insertTaxon(PROJECT_KEY, P_Morus_nigra, P_Morus, Rank.SPECIES, "Morus nigra");
    insertTaxon(PROJECT_KEY, P_Animalia, null, Rank.KINGDOM, "Animalia");
    insertTaxon(PROJECT_KEY, P_Aves, P_Animalia, Rank.CLASS, "Aves");
    insertTaxon(PROJECT_KEY, P_Sulidae, P_Aves, Rank.FAMILY, "Sulidae");
    insertTaxon(PROJECT_KEY, P_Sula, P_Sulidae, Rank.GENUS, "Sula");
    insertTaxonWithIdentifier(PROJECT_KEY, P_Sula_bassana, P_Sula, Rank.SPECIES, "Sula bassana", T_Sula_bassana);
    insertSynonymWithIdentifier(PROJECT_KEY, P_Morus_bassanus, P_Sula_bassana, Rank.SPECIES, "Morus bassanus", T_Morus_bassanus);
  }

  private void assertGannetInBirdGenus() {
    NameUsageBase gannet = getByID(PROJECT_KEY, P_Morus_bassanus);
    assertTrue("Morus bassanus should have been promoted", gannet.getStatus().isTaxon());
    assertNotEquals("Morus bassanus must not be placed in the plant genus Morus", P_Morus, gannet.getParentId());
    NameUsageBase genus = getByID(PROJECT_KEY, gannet.getParentId());
    assertEquals(Rank.GENUS, genus.getRank());
    assertEquals("Morus", genus.getName().getScientificName());
    assertEquals("the bird genus should have been imported", hierarchySector.getId(), genus.getSectorKey());
    assertHasIdentifier(genus, SCOPE, T_Morus_V);
    assertEquals("the bird genus belongs into Sulidae", P_Sulidae, genus.getParentId());

    NameUsageBase sula = getByID(PROJECT_KEY, P_Sula_bassana);
    assertTrue("Sula bassana should have been demoted", sula.getStatus().isSynonym());
    assertEquals(P_Morus_bassanus, sula.getParentId());

    NameUsageBase plant = getByID(PROJECT_KEY, P_Morus);
    assertTrue(plant.getStatus().isTaxon());
    assertNull("the plant genus is project data", plant.getSectorKey());
    assertEquals(P_Morus, getByID(PROJECT_KEY, P_Morus_nigra).getParentId());
  }

  // ---------- references to imported usages across re-syncs ----------

  /**
   * A re-sync deletes what the sector imported and imports it again. It has to come back under the same ids,
   * or everything pointing at the imported usages - children, synonyms, sector targets - dangles.
   */
  @Test
  public void resyncKeepsIdsOfImportedUsages() throws Exception {
    runHierarchySync();
    String felidae = getByName(PROJECT_KEY, Rank.FAMILY, "Felidae").getId();
    String silvestris = getByName(PROJECT_KEY, Rank.SPECIES, "Felis silvestris").getId();

    runHierarchySync();

    assertEquals("an imported ancestor must keep its id", felidae, getByName(PROJECT_KEY, Rank.FAMILY, "Felidae").getId());
    assertEquals("a copied synonym must keep its id", silvestris, getByName(PROJECT_KEY, Rank.SPECIES, "Felis silvestris").getId());
  }

  /**
   * The accepted taxon a copied synonym hangs off becomes a synonym itself, by a curator or an older sync. Reading the
   * previous imports must not map that synonym's parent as a taxon - it failed the whole re-sync of Archis sector 5,
   * whose copied synonyms of the fern genus Pteridium ended up under a demoted Pteridium.
   */
  @Test
  public void resyncSurvivesCopiedSynonymOfASynonym() throws Exception {
    runHierarchySync();
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      s.getMapper(NameUsageMapper.class).updateParentAndStatus(DSID.of(PROJECT_KEY, P_Felis_catus), P_Felis, TaxonomicStatus.SYNONYM, USER);
    }

    runHierarchySync();

    NameUsageBase silvestris = getByName(PROJECT_KEY, Rank.SPECIES, "Felis silvestris");
    assertNotNull(silvestris);
    NameUsageBase accepted = getByID(PROJECT_KEY, silvestris.getParentId());
    assertTrue("the copied synonym must hang off an accepted taxon", accepted.getStatus().isTaxon());
  }

  /**
   * A curator places a taxon under an imported ancestor. The next sync must not leave it pointing at a deleted row.
   */
  @Test
  public void usageUnderImportedTaxonSurvivesResync() throws Exception {
    runHierarchySync();
    String felidae = getByName(PROJECT_KEY, Rank.FAMILY, "Felidae").getId();
    insertTaxon(PROJECT_KEY, P_Custom, felidae, Rank.GENUS, "Customia");

    runHierarchySync();

    NameUsageBase custom = getByID(PROJECT_KEY, P_Custom);
    assertEquals(felidae, custom.getParentId());
    assertNotNull("the parent must still exist", getByID(PROJECT_KEY, custom.getParentId()));
    assertEquals(0, verbatimIssueCount(PROJECT_KEY, P_Custom, Issue.PARENT_ID_INVALID));
  }

  /**
   * A merge sector adds vernacular names to usages another sector owns - the imported ancestors included.
   * They carry the merge sector's key, so the hierarchy sync neither deletes nor copies them, and they must survive.
   */
  @Test
  public void foreignVernacularOnImportedTaxonSurvivesResync() throws Exception {
    runHierarchySync();
    String felidae = getByName(PROJECT_KEY, Rank.FAMILY, "Felidae").getId();
    Sector merge = createMergeSector();
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      VernacularName vn = new VernacularName();
      vn.setDatasetKey(PROJECT_KEY);
      vn.setSectorKey(merge.getId());
      vn.setName("Katzen");
      vn.setLanguage("deu");
      vn.applyUser(USER);
      s.getMapper(VernacularNameMapper.class).create(vn, felidae);
    }

    runHierarchySync();

    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var vnames = s.getMapper(VernacularNameMapper.class).listByTaxon(DSID.of(PROJECT_KEY, felidae));
      assertEquals("the merge sector's vernacular must still be attached to Felidae", 1, vnames.size());
      assertEquals("Katzen", vnames.get(0).getName());
    }
  }

  /**
   * Editors attach any extension to any usage, the imported ancestors included. Their foreign keys would fail the
   * delete of the previous imports, so every kind has to survive a re-sync, relations with either end imported.
   */
  @Test
  public void foreignEntitiesOnImportedTaxaSurviveResync() throws Exception {
    runHierarchySync();
    final String felidae = getByName(PROJECT_KEY, Rank.FAMILY, "Felidae").getId();
    final String canidae = getByName(PROJECT_KEY, Rank.FAMILY, "Canidae").getId();
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var d = new Distribution();
      d.copyArea(new GenericArea("Europe"));
      s.getMapper(DistributionMapper.class).create(withUser(d), felidae);

      var m = new Media();
      m.setUrl(URI.create("https://example.org/felidae.jpg"));
      s.getMapper(MediaMapper.class).create(withUser(m), felidae);

      var p = new TaxonProperty();
      p.setProperty("habitat");
      p.setValue("forest");
      s.getMapper(TaxonPropertyMapper.class).create(withUser(p), felidae);

      var t = new Treatment();
      t.setId(felidae);
      t.setDocument("Cats");
      t.setFormat(TreatmentFormat.PLAIN_TEXT);
      s.getMapper(TreatmentMapper.class).create(withUser(t));

      // only one end is imported
      var si = new SpeciesInteraction();
      si.setType(SpeciesInteractionType.EATS);
      si.setTaxonId(P_Lynx);
      si.setRelatedTaxonId(felidae);
      s.getMapper(SpeciesInteractionMapper.class).create(withUser(si));

      // both ends are imported
      var tc = new TaxonConceptRelation();
      tc.setType(TaxonConceptRelType.OVERLAPS);
      tc.setTaxonId(felidae);
      tc.setRelatedTaxonId(canidae);
      s.getMapper(TaxonConceptRelationMapper.class).create(withUser(tc));
    }

    HierarchySync sync = runHierarchySync();

    assertTrue("nothing may be dropped: " + sync.getState().getWarnings(), sync.getState().getWarnings().isEmpty());
    final var key = DSID.of(PROJECT_KEY, felidae);
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      assertEquals(1, s.getMapper(DistributionMapper.class).listByTaxon(key).size());
      assertEquals(1, s.getMapper(MediaMapper.class).listByTaxon(key).size());
      assertEquals(1, s.getMapper(TaxonPropertyMapper.class).listByTaxon(key).size());
      assertEquals("Cats", s.getMapper(TreatmentMapper.class).get(key).getDocument());

      var sis = s.getMapper(SpeciesInteractionMapper.class).listByRelatedTaxon(key);
      assertEquals(1, sis.size());
      assertEquals(P_Lynx, sis.getFirst().getTaxonId());

      var tcs = s.getMapper(TaxonConceptRelationMapper.class).listByTaxon(key);
      assertEquals(1, tcs.size());
      assertEquals(canidae, tcs.getFirst().getRelatedTaxonId());
    }
  }

  /**
   * An entity attached to an import whose source taxon is gone has nothing to go back to. It is dropped with a warning.
   */
  @Test
  public void foreignEntityOnDroppedImportIsDropped() throws Exception {
    runHierarchySync();
    final String felidae = getByName(PROJECT_KEY, Rank.FAMILY, "Felidae").getId();
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var d = new Distribution();
      d.copyArea(new GenericArea("Europe"));
      s.getMapper(DistributionMapper.class).create(withUser(d), felidae);
    }
    // the source dissolves Felidae
    setParent(targetKey, T_Felis, T_Animalia);
    deleteUsage(targetKey, T_Felidae);

    HierarchySync sync = runHierarchySync();

    assertNull(getByName(PROJECT_KEY, Rank.FAMILY, "Felidae"));
    assertTrue("the sync should warn about the dropped entity: " + sync.getState().getWarnings(),
      sync.getState().getWarnings().contains("1 entities of other sectors were dropped, as their taxon is no longer imported"));
  }

  /**
   * The source dropped a taxon the project still refers to. Whatever is left pointing at the deleted import loses its
   * parent and is flagged, instead of dangling: a missing parent aborts releases and a synonym without accepted aborts
   * the search index.
   */
  @Test
  public void referencesToDroppedImportsAreRepaired() throws Exception {
    runHierarchySync();
    String felidae = getByName(PROJECT_KEY, Rank.FAMILY, "Felidae").getId();
    insertTaxon(PROJECT_KEY, P_Custom, felidae, Rank.GENUS, "Customia");
    insertSynonym(PROJECT_KEY, P_Custom_syn, felidae, Rank.FAMILY, "Customiidae");
    // the source dissolves Felidae
    setParent(targetKey, T_Felis, T_Animalia);
    deleteUsage(targetKey, T_Felidae);

    HierarchySync sync = runHierarchySync();

    NameUsageBase custom = getByID(PROJECT_KEY, P_Custom);
    assertNull("a taxon under the dropped import must lose its parent", custom.getParentId());
    assertHasVerbatimIssue(PROJECT_KEY, P_Custom, Issue.PARENT_ID_INVALID);
    NameUsageBase syn = getByID(PROJECT_KEY, P_Custom_syn);
    assertNull("a synonym of the dropped import must lose its accepted", syn.getParentId());
    assertHasVerbatimIssue(PROJECT_KEY, P_Custom_syn, Issue.ACCEPTED_ID_INVALID);
    assertTrue("the sync should warn about the repair: " + sync.getState().getWarnings(),
      sync.getState().getWarnings().stream().anyMatch(w -> w.startsWith("2 usages pointed at a parent that no longer exists")));
  }

  /**
   * A sync that fails after deleting its imports must still repair what points at them.
   */
  @Test
  public void failedSyncStillRepairsDanglingParents() throws Exception {
    runHierarchySync();
    String felidae = getByName(PROJECT_KEY, Rank.FAMILY, "Felidae").getId();
    insertTaxon(PROJECT_KEY, P_Custom, felidae, Rank.GENUS, "Customia");

    // the source matcher is first needed right after the old imports are gone
    HierarchySync sync = newHierarchySync((dk, session) -> {
      throw new IllegalStateException("source matcher unavailable");
    });
    sync.run();
    assertEquals(JobStatus.FAILED, sync.getStatus());

    NameUsageBase custom = getByID(PROJECT_KEY, P_Custom);
    assertNull(custom.getParentId());
    assertHasVerbatimIssue(PROJECT_KEY, P_Custom, Issue.PARENT_ID_INVALID);
  }

  static final String P_Custom = "p_custom";
  static final String P_Custom_syn = "p_custom_syn";

  // ---------- helpers ----------

  private static <T extends DatasetScopedEntity<?>> T withUser(T obj) {
    obj.setDatasetKey(PROJECT_KEY);
    obj.setCreatedBy(USER);
    obj.setModifiedBy(USER);
    return obj;
  }

  private static Sector createMergeSector() {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Sector sector = new Sector();
      sector.setMode(Sector.Mode.MERGE);
      sector.setDatasetKey(PROJECT_KEY);
      sector.setSubjectDatasetKey(targetKey);
      sector.applyUser(USER);
      s.getMapper(SectorMapper.class).create(sector);
      return sector;
    }
  }

  private static void deleteUsage(int datasetKey, String id) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      s.getMapper(NameUsageMapper.class).delete(DSID.of(datasetKey, id));
    }
  }

  private static void insertSynonymWithAuthorship(int datasetKey, String id, String acceptedId, Rank rank, String scientificName,
                                                  Authorship combinationAuthorship) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Name n = buildName(datasetKey, id, scientificName, rank);
      if (combinationAuthorship != null) {
        n.setCombinationAuthorship(combinationAuthorship);
        n.rebuildAuthorship();
      }
      s.getMapper(NameMapper.class).create(n);
      Synonym syn = new Synonym();
      syn.setDatasetKey(datasetKey);
      syn.setId(id);
      syn.setName(n);
      syn.setStatus(TaxonomicStatus.SYNONYM);
      syn.setParentId(acceptedId);
      syn.setOrigin(life.catalogue.api.vocab.Origin.SOURCE);
      syn.applyUser(USER);
      s.getMapper(SynonymMapper.class).create(syn);
    }
  }

  private static Sector createAttachSectorWithTarget(NameUsageBase target) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Sector sector = new Sector();
      sector.setMode(Sector.Mode.ATTACH);
      sector.setDatasetKey(PROJECT_KEY);
      sector.setSubjectDatasetKey(targetKey);
      sector.setTarget(target.toSimpleNameLink());
      sector.applyUser(USER);
      s.getMapper(SectorMapper.class).create(sector);
      return sector;
    }
  }

  private HierarchySync runHierarchySync() throws Exception {
    HierarchySync sync = newHierarchySync(null);
    sync.run();
    if (sync.getStatus() != JobStatus.FINISHED) {
      throw new AssertionError("HierarchySync did not finish cleanly: status=" + sync.getStatus() + " error=" + sync.getState().getError());
    }
    return sync;
  }

  /**
   * @param sourceMatcherProvider replaces the postgres matcher against the source dataset if given
   */
  private HierarchySync newHierarchySync(BiFunction<Integer, SqlSession, UsageMatcher> sourceMatcherProvider) {
    SectorDao sdao = new SectorDao(SqlSessionFactoryRule.getSqlSessionFactory(), NameUsageIndexService.passThru(), null, null);
    SectorImportDao siDao = new SectorImportDao(SqlSessionFactoryRule.getSqlSessionFactory(), TreeRepoRule.getRepo());
    EventBroker bus = TestUtils.mockedBroker();
    // postgres matchers read live data and hold no resources beyond the session they are given
    UsageMatcherFactory matcherFactory = new UsageMatcherFactory(new MatchingConfig(), NameMatchingRule.getIndex(), SqlSessionFactoryRule.getSqlSessionFactory(), null);
    return new HierarchySync(
      hierarchySector,
      SqlSessionFactoryRule.getSqlSessionFactory(),
      NameMatchingRule.getIndex(),
      session -> matcherFactory.postgres(PROJECT_KEY, session),
      sourceMatcherProvider != null ? sourceMatcherProvider : (dk, session) -> matcherFactory.postgres(dk, session),
      LatestDatasetKeyCache.passThru(),
      bus,
      indexService,
      sdao,
      siDao,
      null,
      scopeResolver,
      USER
    );
  }

  private static int createExternalDataset(String title) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Dataset d = new Dataset();
      d.setTitle(title);
      d.setOrigin(DatasetOrigin.EXTERNAL);
      d.setType(DatasetType.TAXONOMIC);
      d.setLicense(License.CC0);
      d.setPrivat(false);
      d.setGbifKey(UUID.randomUUID());
      d.applyUser(Users.DB_INIT);
      s.getMapper(DatasetMapper.class).create(d);
      return d.getKey();
    }
  }

  private static void populateTargetDataset(int dsKey) {
    insertTaxon(dsKey, T_Animalia, null, Rank.KINGDOM, "Animalia");
    insertTaxon(dsKey, T_Felidae, T_Animalia, Rank.FAMILY, "Felidae");
    insertTaxon(dsKey, T_Canidae, T_Animalia, Rank.FAMILY, "Canidae");
    insertTaxon(dsKey, T_Felis, T_Felidae, Rank.GENUS, "Felis");
    insertTaxon(dsKey, T_Canis, T_Canidae, Rank.GENUS, "Canis");
    insertTaxon(dsKey, T_Felis_catus, T_Felis, Rank.SPECIES, "Felis catus");
    // synonyms have status=SYNONYM and parent_id pointing at the accepted taxon
    insertSynonym(dsKey, T_Lynx, T_Felis, Rank.GENUS, "Lynx");
    insertSynonym(dsKey, T_Felis_silvestris, T_Felis_catus, Rank.SPECIES, "Felis silvestris");
  }

  private static void populateProjectDataset() {
    insertTaxonWithIdentifier(PROJECT_KEY, P_Felis, null, Rank.GENUS, "Felis", T_Felis);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Felis_catus, P_Felis, Rank.SPECIES, "Felis catus", T_Felis_catus);
    // Lynx is accepted in the project even though target says synonym - phase 2 will demote it
    insertTaxonWithIdentifier(PROJECT_KEY, P_Lynx, null, Rank.GENUS, "Lynx", T_Lynx);
    insertTaxonWithIdentifier(PROJECT_KEY, P_Canis, null, Rank.GENUS, "Canis", T_Canis);
  }

  private static void insertTaxon(int datasetKey, String id, String parentId, Rank rank, String scientificName) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Name n = buildName(datasetKey, id, scientificName, rank);
      s.getMapper(NameMapper.class).create(n);
      Taxon t = buildTaxon(datasetKey, id, parentId, n, TaxonomicStatus.ACCEPTED);
      s.getMapper(TaxonMapper.class).create(t);
    }
  }

  /** Repoints an existing usage - the only way to close a parent cycle past the (dataset_key, parent_id) FK. */
  private static void setParent(int datasetKey, String id, String parentId) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      s.getMapper(NameUsageMapper.class).updateParentId(DSID.of(datasetKey, id), parentId, USER);
    }
  }

  private static void insertSynonym(int datasetKey, String id, String acceptedId, Rank rank, String scientificName) {
    insertSynonym(datasetKey, id, acceptedId, rank, scientificName, TaxonomicStatus.SYNONYM);
  }

  private static void insertSynonym(int datasetKey, String id, String acceptedId, Rank rank, String scientificName,
                                    TaxonomicStatus status) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Name n = buildName(datasetKey, id, scientificName, rank);
      s.getMapper(NameMapper.class).create(n);
      Synonym syn = new Synonym();
      syn.setDatasetKey(datasetKey);
      syn.setId(id);
      syn.setName(n);
      syn.setStatus(status);
      syn.setParentId(acceptedId);
      syn.setOrigin(life.catalogue.api.vocab.Origin.SOURCE);
      syn.applyUser(USER);
      s.getMapper(SynonymMapper.class).create(syn);
    }
  }

  private static void insertTaxonWithIdentifier(int datasetKey, String id, String parentId, Rank rank, String scientificName, String targetId) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Name n = buildName(datasetKey, id, scientificName, rank);
      s.getMapper(NameMapper.class).create(n);
      Taxon t = buildTaxon(datasetKey, id, parentId, n, TaxonomicStatus.ACCEPTED);
      t.setIdentifier(new java.util.ArrayList<>(List.of(new Identifier(SCOPE, targetId))));
      s.getMapper(TaxonMapper.class).create(t);
    }
  }

  /** An unranked name the source declares as of type other, which is not parsed into its parts. */
  private static void insertOtherTaxonWithIdentifier(int datasetKey, String id, String parentId, String scientificName, String targetId) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Name n = new Name();
      n.setDatasetKey(datasetKey);
      n.setId(id + "_n");
      n.setScientificName(scientificName);
      n.setRank(Rank.UNRANKED);
      n.setType(NameType.OTHER);
      n.setOrigin(life.catalogue.api.vocab.Origin.SOURCE);
      n.applyUser(USER);
      s.getMapper(NameMapper.class).create(n);
      Taxon t = buildTaxon(datasetKey, id, parentId, n, TaxonomicStatus.ACCEPTED);
      t.setIdentifier(new java.util.ArrayList<>(List.of(new Identifier(SCOPE, targetId))));
      s.getMapper(TaxonMapper.class).create(t);
    }
  }

  private static void insertSynonymWithIdentifier(int datasetKey, String id, String acceptedId, Rank rank, String scientificName, String targetId) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Name n = buildName(datasetKey, id, scientificName, rank);
      s.getMapper(NameMapper.class).create(n);
      Synonym syn = new Synonym();
      syn.setDatasetKey(datasetKey);
      syn.setId(id);
      syn.setName(n);
      syn.setStatus(TaxonomicStatus.SYNONYM);
      syn.setParentId(acceptedId);
      syn.setOrigin(life.catalogue.api.vocab.Origin.SOURCE);
      syn.setIdentifier(new java.util.ArrayList<>(List.of(new Identifier(SCOPE, targetId))));
      syn.applyUser(USER);
      s.getMapper(SynonymMapper.class).create(syn);
    }
  }

  /**
   * Inserts an accepted taxon whose name carries a parsed combination authorship. A target
   * identifier can optionally be attached (pass null to skip).
   */
  private static void insertTaxonWithAuthorship(int datasetKey, String id, String parentId, Rank rank, String scientificName,
                                                Authorship combinationAuthorship, String targetId) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Name n = buildName(datasetKey, id, scientificName, rank);
      n.setCombinationAuthorship(combinationAuthorship);
      n.rebuildAuthorship();
      s.getMapper(NameMapper.class).create(n);
      Taxon t = buildTaxon(datasetKey, id, parentId, n, TaxonomicStatus.ACCEPTED);
      if (targetId != null) {
        t.setIdentifier(new java.util.ArrayList<>(List.of(new Identifier(SCOPE, targetId))));
      }
      s.getMapper(TaxonMapper.class).create(t);
    }
  }

  private static Authorship auth(String author, String year) {
    Authorship a = new Authorship();
    a.setAuthors(new java.util.ArrayList<>(List.of(author)));
    a.setYear(year);
    return a;
  }

  private static Name buildName(int datasetKey, String id, String scientificName, Rank rank) {
    Name n = new Name();
    n.setDatasetKey(datasetKey);
    n.setId(id + "_n");
    n.setScientificName(scientificName);
    n.setRank(rank);
    n.setType(NameType.SCIENTIFIC);
    n.setOrigin(life.catalogue.api.vocab.Origin.SOURCE);
    n.setCode(NomCode.ZOOLOGICAL);
    if (rank.isGenusOrSuprageneric()) {
      n.setUninomial(scientificName);
    } else if (rank.isInfraspecific() && scientificName.split(" ").length == 3) {
      String[] parts = scientificName.split(" ");
      n.setGenus(parts[0]);
      n.setSpecificEpithet(parts[1]);
      n.setInfraspecificEpithet(parts[2]);
    } else {
      String[] parts = scientificName.split(" ", 2);
      n.setGenus(parts[0]);
      if (parts.length > 1) {
        n.setSpecificEpithet(parts[1]);
      }
    }
    n.applyUser(USER);
    return n;
  }

  private static Taxon buildTaxon(int datasetKey, String id, String parentId, Name name, TaxonomicStatus status) {
    Taxon t = new Taxon();
    t.setDatasetKey(datasetKey);
    t.setId(id);
    t.setName(name);
    t.setStatus(status);
    t.setParentId(parentId);
    t.setOrigin(life.catalogue.api.vocab.Origin.SOURCE);
    t.applyUser(USER);
    return t;
  }

  /** Persists the authorship-update mode on the hierarchy sector (and mirrors it on the in-memory instance). */
  private void setAuthorshipUpdate(Sector.AuthorshipUpdate mode) {
    updateSettings(s -> s.setAuthorshipUpdate(mode));
  }

  /** Changes the settings of the hierarchy sector in the db, which the sync reads them from, and on the instance. */
  private void updateSettings(java.util.function.Consumer<SectorSettings> change) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      SectorMapper sm = s.getMapper(SectorMapper.class);
      Sector sec = sm.get(hierarchySector);
      change.accept(sec.getSettings());
      sm.update(sec);
    }
    change.accept(hierarchySector.getSettings());
  }

  private static Sector createHierarchySector(int targetDatasetKey) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Sector sector = new Sector();
      sector.setMode(Sector.Mode.HIERARCHY);
      sector.setDatasetKey(PROJECT_KEY);
      sector.setSubjectDatasetKey(targetDatasetKey);
      sector.setUseXRelease(true);
      sector.applyUser(USER);
      s.getMapper(SectorMapper.class).create(sector);
      return sector;
    }
  }

  // ---------- assertion helpers ----------

  private static NameUsageBase getByID(int datasetKey, String id) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      return s.getMapper(NameUsageMapper.class).get(DSID.of(datasetKey, id));
    }
  }

  private static NameUsageBase getByName(int datasetKey, Rank rank, String name) {
    List<NameUsageBase> results = listByName(datasetKey, rank, name);
    if (results.isEmpty()) return null;
    if (results.size() > 1) throw new IllegalStateException("Multiple usages found for " + name + " (rank=" + rank + ")");
    return results.get(0);
  }

  private static List<NameUsageBase> listByName(int datasetKey, Rank rank, String name) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      return s.getMapper(NameUsageMapper.class).listByName(datasetKey, name, rank, new Page(0, 100));
    }
  }

  private static int countDataset(int datasetKey, boolean synonyms) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      if (synonyms) {
        return s.getMapper(SynonymMapper.class).count(datasetKey);
      }
      return s.getMapper(TaxonMapper.class).count(datasetKey);
    }
  }

  private static void assertVerbatimSource(NameUsageBase u, int expectedSourceDatasetKey, String expectedSourceId) {
    assertNotNull("usage should not be null", u);
    assertNotNull("usage " + u.getId() + " should carry a verbatim_source_key", u.getVerbatimSourceKey());
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var v = s.getMapper(life.catalogue.db.mapper.VerbatimSourceMapper.class)
        .get(DSID.of(u.getDatasetKey(), u.getVerbatimSourceKey()));
      assertNotNull("expected verbatim_source row for " + u.getId(), v);
      assertEquals("verbatim_source should record the source dataset", Integer.valueOf(expectedSourceDatasetKey), v.getSourceDatasetKey());
      assertEquals("verbatim_source.source_id should point at the original source record", expectedSourceId, v.getSourceId());
    }
  }

  private static Name getName(int datasetKey, String usageId) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      return s.getMapper(NameMapper.class).getByUsage(datasetKey, usageId);
    }
  }

  private static void assertAuthorshipSecondarySource(int datasetKey, String usageId, int expectedSourceDatasetKey, String expectedSourceId) {
    assertSecondarySource(datasetKey, usageId, InfoGroup.AUTHORSHIP, expectedSourceDatasetKey, expectedSourceId);
  }

  private static void assertSecondarySource(int datasetKey, String usageId, InfoGroup group, int expectedSourceDatasetKey, String expectedSourceId) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Name n = s.getMapper(NameMapper.class).getByUsage(datasetKey, usageId);
      assertNotNull("name should not be null", n);
      assertNotNull("name " + usageId + " should carry a verbatim_source_key", n.getVerbatimSourceKey());
      var sources = s.getMapper(VerbatimSourceMapper.class).getSources(DSID.of(datasetKey, n.getVerbatimSourceKey()));
      SecondarySource ss = sources.get(group);
      assertNotNull("expected an " + group + " secondary source on " + usageId, ss);
      assertEquals("secondary source dataset", Integer.valueOf(expectedSourceDatasetKey), ss.getDatasetKey());
      assertEquals("secondary source id", expectedSourceId, ss.getId());
    }
  }

  private static void assertHasVerbatimIssue(int datasetKey, String usageId, Issue issue) {
    assertEquals("usage " + usageId + " should carry verbatim issue " + issue, 1,
      verbatimIssueCount(datasetKey, usageId, issue));
  }

  private static int verbatimIssueCount(int datasetKey, String usageId, Issue issue) {
    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      VerbatimSourceMapper vsm = s.getMapper(VerbatimSourceMapper.class);
      Integer vsKey = vsm.getVSKeyByUsage(DSID.of(datasetKey, usageId));
      if (vsKey == null) return 0;
      VerbatimSource v = vsm.getIssues(DSID.of(datasetKey, vsKey));
      if (v == null || v.getIssues() == null) return 0;
      return v.getIssues().contains(issue) ? 1 : 0;
    }
  }

  private static void assertHasIdentifier(NameUsageBase u, String scope, String value) {
    assertNotNull("usage should not be null", u);
    List<Identifier> ids = u.getIdentifier();
    assertNotNull("usage should have identifiers", ids);
    boolean found = ids.stream().anyMatch(id -> scope.equalsIgnoreCase(id.getScope()) && value.equals(id.getId()));
    assertTrue("usage " + u.getId() + " should carry identifier " + scope + ":" + value + " but had " + ids, found);
  }
}
