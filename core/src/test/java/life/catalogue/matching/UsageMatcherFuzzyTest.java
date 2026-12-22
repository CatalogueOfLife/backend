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
    // a wasp subfamily the dataset lacks is one letter off a snail subfamily
    add(store, "hym", "Hymenoptera", null, Rank.ORDER, "ani");
    add(store, "dpr", "Diapriidae", "Haliday, 1833", Rank.FAMILY, "hym");
    add(store, "mol", "Mollusca", null, Rank.PHYLUM, "ani");
    add(store, "cav", "Cavoliniidae", null, Rank.FAMILY, "mol");
    add(store, "dcr", "Diacriinae", "Rampal, 2019", Rank.SUBFAMILY, "cav");
    add(store, "neu", "Neuroptera", null, Rank.ORDER, "ani");
    add(store, "chr", "Chrysopidae", "Schneider, 1851", Rank.FAMILY, "neu");
    add(store, "bac", "Bacteria", null, Rank.KINGDOM, null);
    add(store, "cya", "Cyanobacteria", null, Rank.PHYLUM, "bac");
    // a bacterial genus the dataset lacks is one letter off one of another phylum, the same taxonomic group
    add(store, "ver", "Verrucomicrobiota", null, Rank.PHYLUM, "bac");
    add(store, "vmb", "Verrucomicrobiae", null, Rank.CLASS, "ver");
    add(store, "pse", "Pseudomonadota", null, Rank.PHYLUM, "bac");
    add(store, "cht", "Chthonobacter", "Kim et al., 2017", Rank.GENUS, "pse");
    // a plant genus one letter off another one
    add(store, "cyt", "Cytinus", "L.", Rank.GENUS, "pla");
    add(store, "chy", "Cytinus hypocistis", "(L.) L.", Rank.SPECIES, "cyt");
    add(store, "fab", "Fabaceae", null, Rank.FAMILY, "pla");
    add(store, "cys", "Cytisus", "L.", Rank.GENUS, "fab");
    add(store, "csc", "Cytisus scoparius", "(L.) Link", Rank.SPECIES, "cys");
    // a species moved to another genus
    add(store, "her", "Herpestes", "Illiger, 1811", Rank.GENUS, "ani");
    add(store, "urv", "Urva", "Hodgson, 1837", Rank.GENUS, "ani");
    add(store, "uau", "Urva auropunctata", "(Hodgson, 1836)", Rank.SPECIES, "urv");
    addSynonym(store, "hau", "Herpestes auropunctatus", "(Hodgson, 1836)", "uau");
    // an order of birds
    add(store, "cho", "Chordata", null, Rank.PHYLUM, "ani");
    add(store, "ave", "Aves", null, Rank.CLASS, "cho");
    add(store, "pic", "Piciformes", null, Rank.ORDER, "ave");
    // a subphylum one letter off an order the dataset lacks
    add(store, "chm", "Chromista", null, Rank.KINGDOM, null);
    add(store, "big", "Bigyra", "Cavalier-Smith, 1998", Rank.PHYLUM, "chm");
    add(store, "bia", "Bicosoecia", null, Rank.SUBPHYLUM, "big");
    // a synonym keeping a misspelt epithet
    add(store, "ros", "Rosa", "L.", Rank.GENUS, "pla");
    add(store, "rot", "Rosa orientalis", "Dupont ex Ser.", Rank.SPECIES, "ros");
    addSynonym(store, "roi", "Rosa orietalis", "Dupont ex Ser.", "rot");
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

  /**
   * Synonyms keep misspellings, so only the epithets of accepted names are words: Rosa orietalis does not make
   * Streptopelia orietalis a real name. The synonym itself still matches as it is.
   */
  @Test
  public void synonymEpithetsAreNoWords() {
    assertFuzzy("so", match("Streptopelia orietalis", MatchingMode.FUZZY));
    var m = match("Rosa orietalis", MatchingMode.FUZZY);
    assertEquals("roi", m.usage.getId());
    assertNull(m.fuzzyEdits);
  }

  /**
   * Ranks above the family are no contradiction for a name spelt exactly, as sources rank the same taxon differently,
   * but a fuzzy match has nothing else to confirm it: Bicosoecida sent as an order is no misspelt subphylum Bicosoecia,
   * though both lie in Bigyra.
   */
  @Test
  public void fuzzyKeepsTheRank() {
    var m = match("Bicosoecida", Rank.ORDER, MatchingMode.FUZZY, cl("Chromista", Rank.KINGDOM), cl("Bigyra", Rank.CLASS));
    assertNull(m.fuzzyEdits);
    assertEquals("big", m.usage.getId());
    // the same major rank is no contradiction
    assertFuzzy("bia", match("Bicosoecida", Rank.PHYLUM, MatchingMode.FUZZY, cl("Chromista", Rank.KINGDOM)));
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

  /**
   * A single word is only taken for a typo of a name that lies within the taxon the classification of the query places
   * it in: Chthoniobacter of the Verrucomicrobiae is a genus the dataset lacks, not Chthonobacter of the Pseudomonadota.
   */
  @Test
  public void uninomialWithinClassification() {
    var m = match("Chthoniobacter", MatchingMode.FUZZY, new IssueContainer.Simple(), cl("Verrucomicrobiae", Rank.CLASS));
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("vmb", m.usage.getId());

    m = match("Diapriinae", MatchingMode.FUZZY, new IssueContainer.Simple(), cl("Diapriidae", Rank.FAMILY));
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("dpr", m.usage.getId());

    assertFuzzy("chr", match("Chrisopidae", MatchingMode.FUZZY, new IssueContainer.Simple(), cl("Neuroptera", Rank.ORDER)));
  }

  /**
   * A single word is only taken for a typo if its classification places it close: in the order for a family, in the
   * class for an order. Pisciformes of the Chordata is no misspelt order of woodpeckers.
   */
  @Test
  public void uninomialClosely() {
    var m = match("Pisciformes", MatchingMode.FUZZY, new IssueContainer.Simple(), cl("Chordata", Rank.PHYLUM));
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("cho", m.usage.getId());

    assertFuzzy("pic", match("Pisciformes", MatchingMode.FUZZY, new IssueContainer.Simple(), cl("Aves", Rank.CLASS)));
  }

  @Test
  public void closelyAbove() {
    assertTrue(UsageMatcher.closelyAbove(Rank.ORDER, Rank.FAMILY));
    assertTrue(UsageMatcher.closelyAbove(Rank.SUPERFAMILY, Rank.SUBFAMILY));
    assertTrue(UsageMatcher.closelyAbove(Rank.SUBFAMILY, Rank.GENUS));
    assertTrue(UsageMatcher.closelyAbove(Rank.DOMAIN, Rank.KINGDOM));
    assertFalse(UsageMatcher.closelyAbove(Rank.CLASS, Rank.FAMILY));
    assertFalse(UsageMatcher.closelyAbove(Rank.KINGDOM, Rank.GENUS));
    assertFalse(UsageMatcher.closelyAbove(Rank.UNRANKED, Rank.GENUS));
    assertFalse(UsageMatcher.closelyAbove(Rank.ORDER, Rank.UNRANKED));
  }

  /**
   * The other words of a misspelt binomial are evidence of their own, so its match is not checked against the genus
   * the query names: Herpestes auropunctatus is a synonym of a species of Urva.
   */
  @Test
  public void binomialMovedToAnotherGenus() {
    assertFuzzy("hau", match("Herpestes auropuncatus", MatchingMode.FUZZY));
  }

  /**
   * A single word without a classification placing it is never taken for a typo.
   */
  @Test
  public void uninomialNeedsClassification() {
    assertFalse(match("Diapriinae", MatchingMode.FUZZY).isMatch());
    assertFalse(match("Chrisopidae", MatchingMode.FUZZY).isMatch());
  }

  /**
   * A taxon of the classification of the query is no typo of it: the class Cyanobacteriia is not its phylum.
   */
  @Test
  public void notItsOwnClassification() {
    var m = match("Cyanobacteriia", MatchingMode.FUZZY, new IssueContainer.Simple(),
      cl("Bacteria", Rank.KINGDOM), cl("Cyanobacteria", Rank.PHYLUM));
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("cya", m.usage.getId());
  }

  @Test
  public void contradictingAuthorship() {
    var m = match("Papilio macahon Smith, 1900", MatchingMode.FUZZY);
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("pap", m.usage.getId());
  }

  /**
   * A misspelt genus may be one the dataset holds too: Cytinus scoparius (L.) Link is the broom Cytisus scoparius (L.) Link.
   */
  @Test
  public void misspeltGenusOfTheDataset() {
    assertFuzzy("csc", match("Cytinus scoparius (L.) Link", MatchingMode.FUZZY));
  }

  private static SimpleNameCached cl(String name, Rank rank) {
    return new SimpleNameCached(null, name, rank);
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

  private UsageMatch match(String name, Rank rank, MatchingMode mode, SimpleNameCached... classification) {
    return AbstractMatchingJob.matchQuery(SimpleName.sn(rank, name), List.of(classification), new IssueContainer.Simple(),
      false, mode, interpreter, utils, matcher).match();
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
