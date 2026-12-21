package life.catalogue.matching;

import life.catalogue.api.model.DatasetSettings;
import life.catalogue.api.model.IssueContainer;
import life.catalogue.api.model.SimpleName;
import life.catalogue.api.model.SimpleNameCached;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.MatchType;
import life.catalogue.api.vocab.MatchingMode;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.interpreter.NameInterpreter;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.matching.nidx.NameIndexFactory;
import life.catalogue.matching.nidx.NamesIndexConfig;

import org.gbif.nameparser.api.Rank;

import java.util.List;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * FUZZY matches a misspelt name that is not in the dataset to the one name it was meant to be.
 * The cases come from the comparison of GBIF occurrence names, see docs/2026-12-21-gbif-match-parity.md
 */
public class UsageMatcherFuzzyTest {
  NameIndex ni;
  MatchingUtils utils;
  UsageMatcher matcher;
  final NameInterpreter interpreter = new NameInterpreter(new DatasetSettings(), true);

  @Before
  public void init() throws Exception {
    ni = NameIndexFactory.build(NamesIndexConfig.memory(512), null, AuthorshipNormalizer.createWithoutAuthormap()).started();
    utils = new MatchingUtils(ni);
    var store = new UsageMatcherMemStore(1);
    add(store, "ani", "Animalia", null, Rank.KINGDOM, null);
    add(store, "pla", "Plantae", null, Rank.KINGDOM, null);
    add(store, "col", "Columbidae", null, Rank.FAMILY, "ani");
    add(store, "str", "Streptopelia", "Bonaparte, 1855", Rank.GENUS, "col");
    add(store, "so", "Streptopelia orientalis", "(Latham, 1790)", Rank.SPECIES, "str");
    add(store, "pap", "Papilio", "Linnaeus, 1758", Rank.GENUS, "ani");
    add(store, "pm", "Papilio machaon", "Linnaeus, 1758", Rank.SPECIES, "pap");
    add(store, "cel", "Celastraceae", null, Rank.FAMILY, "pla");
    add(store, "euo", "Euonymus", "L.", Rank.GENUS, "cel");
    add(store, "ee", "Euonymus europaeus", "L.", Rank.SPECIES, "euo");
    add(store, "vir", "Virgularia", "Lamarck, 1816", Rank.GENUS, "ani");
    add(store, "vg", "Virgularia gracilis", "Kölliker, 1880", Rank.SPECIES, "vir");
    add(store, "pti", "Ptilosarcus", "Gray, 1860", Rank.GENUS, "ani");
    add(store, "pg", "Ptilosarcus glacialis", "Smith", Rank.SPECIES, "pti");
    // two near names in one genus
    add(store, "tes", "Testus", null, Rank.GENUS, "ani");
    add(store, "t1", "Testus abcdefx", null, Rank.SPECIES, "tes");
    add(store, "t2", "Testus abcdefz", null, Rank.SPECIES, "tes");
    // a synonym one letter off its accepted name
    add(store, "eph", "Ephippidae", null, Rank.FAMILY, "ani");
    add(store, "zab", "Zabidius", "Whitley, 1930", Rank.GENUS, "eph");
    add(store, "zn", "Zabidius novemaculeatus", "(McCulloch, 1916)", Rank.SPECIES, "zab");
    addSynonym(store, "zsyn", "Zabidus novemaculeatus", "(McCulloch, 1916)", "zn");
    add(store, "hel", "Helicidae", null, Rank.FAMILY, "ani");
    add(store, "ibe", "Iberus", "Montfort, 1810", Rank.GENUS, "hel");
    add(store, "ig", "Iberus gualtieranus", "(Linnaeus, 1758)", Rank.SPECIES, "ibe");
    matcher = new UsageMatcher(1, ni, store, false);
  }

  @After
  public void close() throws Exception {
    matcher.close();
    ni.close();
  }

  @Test
  public void misspeltEpithet() {
    var issues = new IssueContainer.Simple();
    var m = match("Streptopelia orietalis", MatchingMode.FUZZY, issues);
    assertFuzzy("so", m);
    assertTrue(issues.contains(Issue.MATCHING_FUZZY));

    assertFuzzy("pm", match("Papilio macahon", MatchingMode.FUZZY));
  }

  @Test
  public void misspeltGenus() {
    assertFuzzy("ee", match("Evonymus europaeus", MatchingMode.FUZZY));
  }

  @Test
  public void onlyFuzzyMode() {
    var issues = new IssueContainer.Simple();
    var m = match("Streptopelia orietalis", MatchingMode.RELAXED, issues);
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("str", m.usage.getId());
    assertFalse(issues.contains(Issue.MATCHING_FUZZY));
    assertNull(m.fuzzyEdits);

    assertFalse(match("Streptopelia orietalis", MatchingMode.STRICT).isMatch());
  }

  @Test
  public void realNamesStay() {
    // glacialis is used in the dataset, so it is no misspelt gracilis: the genus it is
    var m = match("Virgularia glacialis", MatchingMode.FUZZY);
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("vir", m.usage.getId());
  }

  @Test
  public void exactNamesStay() {
    var m = match("Papilio machaon", MatchingMode.FUZZY);
    assertEquals("pm", m.usage.getId());
    assertNull(m.fuzzyEdits);
  }

  @Test
  public void noGuesses() {
    // two names are as close, so neither is taken
    var m = match("Testus abcdefy", MatchingMode.FUZZY);
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("tes", m.usage.getId());
  }

  /**
   * Names as close that are one taxon are no guess: the accepted name is taken.
   */
  @Test
  public void synonymAsClose() {
    assertFuzzy("zn", match("Zabideus novemaculeatus", MatchingMode.FUZZY));
  }

  /**
   * The species of an infraspecific name may be misspelt too, then the species is the higher rank match.
   */
  @Test
  public void misspeltSpeciesOfInfraspecificName() {
    var m = match("Iberus gualterianus minor Serradell", MatchingMode.FUZZY);
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("ig", m.usage.getId());

    m = match("Iberus gualterianus minor Serradell", MatchingMode.RELAXED);
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("ibe", m.usage.getId());
  }

  @Test
  public void groupVeto() {
    // the classification says plant, the butterfly is no plant
    var m = match("Papilio macahon", MatchingMode.FUZZY, new IssueContainer.Simple(),
      new SimpleNameCached(null, "Plantae", Rank.KINGDOM));
    assertNotEquals(MatchType.VARIANT, m.type);
  }

  @Test
  public void exclude() {
    var m = AbstractMatchingJob.matchQuery(SimpleName.sn("Papilio macahon"), List.of(), new IssueContainer.Simple(), false,
      MatchingMode.FUZZY, Set.of("pm"), interpreter, utils, matcher).match();
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("pap", m.usage.getId());
  }

  private static void assertFuzzy(String id, UsageMatch m) {
    assertTrue("no match, expected " + id, m.isMatch());
    assertEquals(MatchType.VARIANT, m.type);
    assertEquals(id, m.usage.getId());
    assertEquals(1, (int) m.fuzzyEdits);
  }

  private UsageMatch match(String name, MatchingMode mode) {
    return match(name, mode, new IssueContainer.Simple());
  }

  private UsageMatch match(String name, MatchingMode mode, IssueContainer issues, SimpleNameCached... classification) {
    return AbstractMatchingJob.matchQuery(SimpleName.sn(name), List.of(classification), issues, false,
      mode, interpreter, utils, matcher).match();
  }

  private void addSynonym(UsageMatcherMemStore store, String id, String name, String authorship, String accepted) {
    add(store, id, name, authorship, Rank.SPECIES, accepted);
    var sn = store.get(id);
    sn.setStatus(TaxonomicStatus.SYNONYM);
    store.add(sn);
  }

  private void add(UsageMatcherMemStore store, String id, String name, String authorship, Rank rank, String parent) {
    var sn = new SimpleNameCached(id, name, rank);
    sn.setAuthorship(authorship);
    sn.setParent(parent);
    sn.setStatus(TaxonomicStatus.ACCEPTED);
    sn.applyMatch(ni.match(SimpleName.sn(rank, name, authorship), true, false));
    store.add(sn);
  }
}
