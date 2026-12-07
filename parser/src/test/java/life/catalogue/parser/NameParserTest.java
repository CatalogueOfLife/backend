package life.catalogue.parser;

import life.catalogue.api.model.IssueContainer;
import life.catalogue.api.model.Name;
import life.catalogue.api.model.ParsedNameUsage;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.NomStatus;

import org.gbif.nameparser.api.*;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import org.junit.Ignore;
import org.junit.jupiter.api.Disabled;
import org.junit.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

import static org.gbif.nameparser.api.Rank.UNRANKED;
import static org.junit.Assert.*;

/**
 * The bulk of parsing tests are part of the GBIF Name Parser project.
 * Some name parsing tests kept in this project.
 */
public class NameParserTest {
  static Logger LOG = LoggerFactory.getLogger(NameParserTest.class);
  static AtomicInteger COUNTER = new AtomicInteger(0);

  NameParser parser = NameParser.PARSER;

  /**
   * https://github.com/CatalogueOfLife/checklistbank/issues/1769
   */
  @Test
  public void declaredType() throws Exception {
    var issues = IssueContainer.simple();
    Name n = NameParser.PARSER.parse(" Large\tmammal", null, Rank.UNRANKED, null, NameType.OTHER, issues).get().getName();
    assertEquals("Large mammal", n.getScientificName());
    assertEquals(NameType.OTHER, n.getType());
    assertEquals(Rank.UNRANKED, n.getRank());
    assertNull(n.getAuthorship());
    assertNull(n.getCode());
    assertFalse(n.isParsed());
    assertFalse(issues.hasIssues());

    n = NameParser.PARSER.parse("Large mammal", "auct.", Rank.FAMILY, NomCode.ZOOLOGICAL, NameType.PLACEHOLDER, issues).get().getName();
    assertEquals("Large mammal", n.getScientificName());
    assertEquals("auct.", n.getAuthorship());
    assertEquals(NameType.PLACEHOLDER, n.getType());
    assertEquals(Rank.FAMILY, n.getRank());
    assertEquals(NomCode.ZOOLOGICAL, n.getCode());

    // parsable declared types change nothing
    for (NameType t : new NameType[]{null, NameType.SCIENTIFIC, NameType.INFORMAL}) {
      n = NameParser.PARSER.parse("Large mammal", null, Rank.UNRANKED, null, t, issues).get().getName();
      assertEquals(NameType.SCIENTIFIC, n.getType());
      assertEquals("Large", n.getGenus());
      assertEquals(Rank.SPECIES, n.getRank());
    }

    assertTrue(NameParser.PARSER.parse("  ", null, Rank.UNRANKED, null, NameType.OTHER, issues).isEmpty());
  }

  @Test
  public void parseAuthorship() throws Exception {
    assertAuthorship("L.f", null, "L.f");
    assertAuthorship("DC.", null, "DC.");
  }

  @Test
  public void sic() throws Exception {
    Name n = new Name();
    n.setScientificName("Boyeria vinosa [sic] (Say, 1840)");
    n.setRank(Rank.SPECIES);
    n.setId("957");
    assertNull(n.isOriginalSpelling());

    IssueContainer issues = new IssueContainer.Simple();
    NameParser.PARSER.parse(n, issues);
    assertFalse(issues.hasIssues());
    assertTrue(n.isOriginalSpelling());

    n = new Name();
    n.setScientificName("Boyeria vinosa corrig. (Say, 1840)");
    n.setRank(Rank.SPECIES);
    n.setId("957");
    NameParser.PARSER.parse(n, issues);
    assertFalse(issues.hasIssues());
    assertFalse(n.isOriginalSpelling());
  }

  @Test
  public void inconsistentAuthorship() throws Exception {
    Name n = new Name();
    n.setScientificName("Boyeria vinosa (Say, 1840)");
    n.setAuthorship("(Say, 1840)");
    n.setGenus("Boyeria");
    n.setSpecificEpithet("vinosa");
    n.setRank(Rank.SPECIES);
    n.setId("957");
    IssueContainer issues = new IssueContainer.Simple();
    NameParser.PARSER.parse(n, issues);
    assertFalse(issues.hasIssues());
  }

  @Test
  public void parseNameWithAuthorshipInfersNoCode() throws InterruptedException {
    Name n = new Name();
    n.setScientificName("Cerastium ligusticum subsp. granulatum");
    n.setAuthorship("(Huter et al.) P. D. Sell & Whitehead");
    n.setRank(Rank.SUBSPECIES);
    ParsedNameUsage pnu = NameParser.PARSER.parse(n, IssueContainer.VOID).get();
    // a recombination authorship is citation style shared across codes and implies no code
    assertNull(pnu.getName().getCode());
    // the rebuilt scientific name still keeps the subsp. rank marker
    assertEquals("Cerastium ligusticum subsp. granulatum", pnu.getName().getScientificName());
  }

  @Test
  public void authorships() throws Exception {
    Name n = new Name();
    n.setScientificName("Acrolophus rhenanus");
    n.setAuthorship("(Boreau ex Nyman) Á. Löve & D. Löve");
    n.setRank(Rank.SPECIES);
    n.setId("x");
    IssueContainer issues = new IssueContainer.Simple();
    NameParser.PARSER.parse(n, issues);

    assertEquals(1, n.getBasionymAuthorship().getAuthors().size());
    assertEquals(1, n.getBasionymAuthorship().getExAuthors().size());
    assertNull(n.getBasionymAuthorship().getYear());

    assertEquals(2, n.getCombinationAuthorship().getAuthors().size());
    assertFalse(n.getCombinationAuthorship().hasExAuthors());
    assertNull(n.getCombinationAuthorship().getYear());

    assertFalse(issues.hasIssues());
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1523
   * "Rchb.f." (Reichenbach filius) must be kept as the parenthesised basionym author, not reduced to
   * a bare "f." with the basionym brackets lost, when the authorship is parsed inline from the name string.
   */
  @Test
  public void reichenbachFilius() throws Exception {
    assertName("Paphiopedilum villosum var. boxallii (Rchb.f.) Pfitzer, 1903", "Paphiopedilum villosum var. boxallii")
        .infraSpecies("Paphiopedilum", "villosum", Rank.VARIETY, "boxallii")
        .basAuthors(null, "Rchb.f.")
        .combAuthors("1903", "Pfitzer")
        .nothingElse();
  }

  /**
   * https://api.checklistbank.org/dataset/1048/diff?attempts=9..10
   * An author whose name ends in "et" after a non-ASCII letter (Behçet) must not have it read as the
   * conjunction "et": Java's \b is ASCII-only, so "ç|et" counted as a word boundary.
   */
  @Test
  public void nonAsciiLetterBeforeConjunction() throws Exception {
    assertEquals("A. Ilçim & L. Behçet", normalizeAuthorship("A. Ilçim & L. Behçet", null));
    assertEquals("Öztürk & Ağaçet", normalizeAuthorship("Öztürk et Ağaçet", null));
    assertEquals("Smith et al., 2020", normalizeAuthorship("Smith et al 2020", null));
    assertEquals("Görand & Müllerund", normalizeAuthorship("Görand and Müllerund", null));

    Name n = new Name();
    n.setScientificName("Geranium kalenderianum");
    n.setAuthorship("A. Ilçim & L. Behçet");
    n.setRank(Rank.SPECIES);
    n.setCode(NomCode.BOTANICAL);
    NameParser.PARSER.parse(n, new IssueContainer.Simple());
    assertEquals("A. Ilçim & L. Behçet", n.getAuthorship());
    assertEquals(List.of("A.Ilçim", "L.Behçet"), n.getCombinationAuthorship().getAuthors());
  }

  /**
   * The leftover of a separately given authorship that only parses partly is already in the authorship,
   * so it must not be added to the scientific name as well, which doubled it in the label.
   * https://api.checklistbank.org/dataset/1027/taxon/18-.08-.28-.00-.001-.000-.011-.-
   */
  @Test
  public void partlyParsedAuthorshipIsNotDoubled() throws Exception {
    assertLabel("Pachypus baroniensis", "Ahrens, Bazzato, Lopez, etal, 2026", Rank.SPECIES, NomCode.ZOOLOGICAL,
      "Pachypus baroniensis Ahrens, Bazzato, Lopez, etal, 2026");
    assertLabel("Anasterias suteri", "(deLoriol, 1894)", Rank.SPECIES, NomCode.ZOOLOGICAL,
      "Anasterias suteri (deLoriol, 1894)");
    assertLabel("Udara etsuzoi", "Eliot & kawazoé, 1983", Rank.SPECIES, NomCode.ZOOLOGICAL,
      "Udara etsuzoi Eliot & kawazoé, 1983");
    assertLabel("Asteroschematinae", "Verrill, 1899 emended Okanishi et al., 2011", Rank.SUBFAMILY, NomCode.ZOOLOGICAL,
      "Asteroschematinae Verrill, 1899 emended Okanishi et al., 2011");
    assertLabel("Carinomiformes", "Chernyshev, 1995, stat.", Rank.ORDER, NomCode.ZOOLOGICAL,
      "Carinomiformes Chernyshev, 1995, stat.");
    // the parser keeps the authorship of an informal name in its phrase
    assertLabel("Geranium", "L.", Rank.SPECIES, NomCode.BOTANICAL, "Geranium sp. L.");
    assertLabel("Trachyderes sp.", "Dupont, 1838", Rank.SPECIES, NomCode.ZOOLOGICAL, "Trachyderes sp. Dupont, 1838");
    // an unparsed rest of the name itself stays in the scientific name
    assertLabel("Abies alba Mill. foo 1234 bar", null, Rank.SPECIES, NomCode.BOTANICAL, "Abies alba foo 1234 bar Mill.");
    assertLabel("Abies alba Mill. foo 1234 bar", "Mill.", Rank.SPECIES, NomCode.BOTANICAL, "Abies alba foo 1234 bar Mill.");
  }

  /**
   * A taxonomic note removed from the authorship must take its brackets along, not leave "()" or "[]" behind.
   */
  @Test
  public void removedNoteLeavesNoEmptyBrackets() throws Exception {
    assertLabel("Astroceras pergamena", "Matsumoto, 1917 (non Lyman, 1879)", Rank.SPECIES, NomCode.ZOOLOGICAL,
      "Astroceras pergamena Matsumoto, 1917");
    assertLabel("Listriolobus", "Fischer, 1926 [not Spengel, 1912]", Rank.GENUS, NomCode.ZOOLOGICAL,
      "Listriolobus Fischer, 1926");
    assertLabel("Aspidiophorus ontarionensis", "Schwank, 1990 [sensu Schwank & Kånneby, 2014]", Rank.SPECIES, NomCode.ZOOLOGICAL,
      "Aspidiophorus ontarionensis Schwank, 1990");
    assertLabel("Dysteria lanceolata", "(sensu Calkins, 1902) Kahl, 1931", Rank.SPECIES, NomCode.ZOOLOGICAL,
      "Dysteria lanceolata Kahl, 1931");
    assertLabel("Acanthodiscus", "MacCallum, 1916 (nec 1918)", Rank.GENUS, NomCode.ZOOLOGICAL,
      "Acanthodiscus MacCallum, 1916");
    assertLabel("Dactylogyrus simplex", "Mizelle, 1937 (nec Bychowsky, 1936; nec Birgi & Lambert, 1987)", Rank.SPECIES, NomCode.ZOOLOGICAL,
      "Dactylogyrus simplex Mizelle, 1937");
    assertLabel("Asterias alta", "Philippi (MS) in Quijada, 1911 [not seen]", Rank.SPECIES, NomCode.ZOOLOGICAL,
      "Asterias alta Philippi (MS) in Quijada, 1911");
    // empty brackets in the source
    assertLabel("Ervilia monostylus", "() Dujardin", Rank.SPECIES, NomCode.ZOOLOGICAL, "Ervilia monostylus Dujardin");
    // a basionym authorship stays
    assertLabel("Ophiopeza fallax", "(Lütken, 1869) Peters (non Peters, 1851)", Rank.SPECIES, NomCode.ZOOLOGICAL,
      "Ophiopeza fallax (Lütken, 1869) Peters");
  }

  /**
   * The taxonomic note is parsed from name and authorship together, so it can be spelled differently from the one in
   * the authorship, or be all the authorship holds. Found in the interpreter corpus.
   */
  @Test
  public void noteFromNameAndAuthorship() throws Exception {
    String label = parse("Ammonifex emend. Miroshnichenko & al. , 2008", "Huber & Stetter, 1996 emend. Miroshnichenko et al., 2008",
      Rank.GENUS, NomCode.BACTERIAL).getLabel();
    assertTrue(label, label.startsWith("Ammonifex Huber & Stetter"));
    assertFalse(label, label.contains("emend"));
    assertLabel("Sclerotinia cinerea sensu", "auct NZ", Rank.SPECIES, NomCode.BOTANICAL, "Sclerotinia cinerea");
    // a note in the name string only leaves the authorship alone
    assertLabel("Abies alba sensu Smith 1999", "Mill.", Rank.SPECIES, NomCode.BOTANICAL, "Abies alba Mill.");
    // an authorship that is a word of the note only
    assertLabel("Abies alba sensu lato", "L.", Rank.SPECIES, NomCode.BOTANICAL, "Abies alba L.");
  }

  /**
   * A taxonomic note is removed from the authorship with a regular expression made from the note,
   * which must match the characters of the note literally. Braces made it throw, found in the interpreter corpus.
   */
  @Test
  public void noteWithRegexCharacters() throws Exception {
    var pnu = NameParser.PARSER.parse("Coccus adonidum", "Auctorum ({non} Linnaeus, 1767), 1767", Rank.SPECIES, null, new IssueContainer.Simple()).get();
    assertNotNull(pnu.getTaxonomicNote());
    assertFalse(pnu.getName().getLabel(), pnu.getName().getLabel().contains(pnu.getTaxonomicNote()));
    assertTrue("x a{1} * b+ y".matches(".*" + NameParser.note2pattern("a{1} *b+") + ".*"));
  }

  private static void assertLabel(String name, String authorship, Rank rank, NomCode code, String expected) {
    Name n = NameParser.PARSER.parse(name, authorship, rank, code, new IssueContainer.Simple()).get().getName();
    assertEquals(expected, n.getLabel());
  }

  static String normalizeAuthorship(String authorship, String taxnote) {
    ParsedNameUsage pnu = new ParsedNameUsage();
    pnu.setName(new Name());
    pnu.getName().setOriginalSpelling(true);
    return NameParser.setNormalizeAuthorship(pnu, authorship, taxnote);
  }
  @Test
  public void normalizeAuthorship() throws Exception {
    // https://github.com/CatalogueOfLife/backend/issues/1067
    assertNull(normalizeAuthorship("(non Snyder, 1904)", "non Snyder, 1904"));
    assertNull(normalizeAuthorship("( non Snyder, 1904 )", "(non Snyder, 1904)"));

    assertEquals("Rosicky, 1955", normalizeAuthorship("Rosicky, 1955", null));
    assertEquals("(Huteret ali)", normalizeAuthorship("(Huteret ali)", null));
    assertEquals("(Huter et al.) P. D. Sell & Whitehead", normalizeAuthorship("(Huter et al.) P. D. Sell & Whitehead", null));
    assertNull(normalizeAuthorship("sensu Wilson & Henderson [Brit. Rust Fungi:47-48 (1966) ]; fide Checklist of Basidiomycota of Great", "sensu Wilson & Henderson[Brit. Rust Fungi:47-48 (1966) ]; fide Checklist of Basidiomycota of Great"));
    assertEquals("Brouss. ex Willd.", normalizeAuthorship("Brouss. ex Willd.", null));
    assertEquals("(St.John) Sachet", normalizeAuthorship("(St.John) Sachet", null));
    assertEquals("Trautv. & Meyer", normalizeAuthorship("Trautv.&Meyer", null));
    assertEquals("Trautv. & Meyer", normalizeAuthorship("Trautv. & Meyer", null));
    assertEquals("Rossi, 1988", normalizeAuthorship("Rossi 1988 non DC.1988", "non DC. 1988"));
    assertEquals("Rossi, 1790", normalizeAuthorship("Rossi, 1790", null));
    assertEquals("Rossi, 1790", normalizeAuthorship("Rossi 1790", null));
    assertEquals("(Rossi, 1790)", normalizeAuthorship("(Rossi 1790)", null));
    assertEquals("(Ridl.) ined.", normalizeAuthorship("(Ridl.) ined.", null));
    assertEquals("(L.) DC", normalizeAuthorship("( L.)DC ", null));
    assertEquals("(Walther & Rück) van der Damme & Resorbin, 1999", normalizeAuthorship("( Walther&Rück ) van der Damme and Resorbin 1999", null));
    assertEquals("Miller, 1989", normalizeAuthorship("Miller 1989 sensu Carol 2001", "sensu Carol 2001"));

    assertNull(normalizeAuthorship("(non Scacchi, 1836) sensu Zibrowius, 1968", "(non Scacchi, 1836) sensu Zibrowius, 1968"));
    assertEquals("Fischer-Le Saux et al., 1999", normalizeAuthorship("Fischer-Le Saux et al., 1999 emend. Akhurst et al., 2004", "emend. Akhurst et al. , 2004"));
    assertEquals("Engl., nom. illeg.", normalizeAuthorship("Engl., nom. illeg., non. A. lancea.", "non. A.lancea."));

    assertNull(normalizeAuthorship("[sic]", ""));
    assertNull(normalizeAuthorship("[sic!]", ""));

    // anonymous authors are kept as given, https://github.com/CatalogueOfLife/backend/issues/1611
    assertEquals("anon., 1830", normalizeAuthorship("anon., 1830", null));
    assertEquals("(anon.) Baker", normalizeAuthorship("(anon.) Baker", null));
    assertEquals("anon. ex Baker", normalizeAuthorship("anon. ex Baker", null));
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1611
   */
  @Test
  public void anonymous() throws Exception {
    // a separate authorship string is kept as given
    Name n = parse("Aodon", "Anonymous, 1798", Rank.GENUS, NomCode.ZOOLOGICAL);
    assertTrue(n.getCombinationAuthorship().isAnonymous());
    assertFalse(n.getCombinationAuthorship().hasAuthors());
    assertEquals("1798", n.getCombinationAuthorship().getYear());
    assertEquals("Anonymous, 1798", n.getAuthorship());

    // attributed authors keep their names
    n = parse("Lycaena virgaureae", "[Denis & Schiffermüller], 1775", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertTrue(n.getCombinationAuthorship().isAnonymous());
    assertEquals(List.of("Denis", "Schiffermüller"), n.getCombinationAuthorship().getAuthors());
    assertEquals("1775", n.getCombinationAuthorship().getYear());
    assertEquals("[Denis & Schiffermüller], 1775", n.getAuthorship());

    // an anonymous basionym
    n = parse("Agaricus muscarius", "(anon.) Baker", Rank.SPECIES, null);
    assertTrue(n.getBasionymAuthorship().isAnonymous());
    assertFalse(n.getBasionymAuthorship().hasAuthors());
    assertFalse(n.getCombinationAuthorship().isAnonymous());
    assertEquals(List.of("Baker"), n.getCombinationAuthorship().getAuthors());

    // an authorship built from the parsed parts is rendered per code
    n = parse("Aodon Anonymous, 1798", null, Rank.GENUS, NomCode.ZOOLOGICAL);
    assertTrue(n.getCombinationAuthorship().isAnonymous());
    assertEquals("Anon., 1798", n.getAuthorship());

    n = parse("Abies alba var. aurea Anon.", null, Rank.VARIETY, NomCode.BOTANICAL);
    assertTrue(n.getCombinationAuthorship().isAnonymous());
    assertEquals("anon.", n.getAuthorship());
  }

  /**
   * name-parser-api 5.2 keeps the sanctioning author on each authorship, so a sanctioned basionym has one too.
   */
  @Test
  public void sanctioningAuthor() throws Exception {
    Name n = parse("Boletus edulis Bull. : Fr.", null, Rank.SPECIES, NomCode.BOTANICAL);
    assertEquals("Fr.", n.getCombinationAuthorship().getSanctioningAuthor());
    assertEquals(List.of("Bull."), n.getCombinationAuthorship().getAuthors());
    assertEquals("Bull. : Fr.", n.getAuthorship());

    n = parse("Merulius lacrimans (Wulfen : Fr.) Schum.", null, Rank.SPECIES, NomCode.BOTANICAL);
    assertEquals("Fr.", n.getBasionymAuthorship().getSanctioningAuthor());
    assertNull(n.getCombinationAuthorship().getSanctioningAuthor());
    assertEquals("(Wulfen : Fr.) Schum.", n.getAuthorship());
  }

  /**
   * name-parser-api 5.4 flags a year known only from evidence outside the work, given in square brackets.
   */
  @Test
  public void bracketedYear() throws Exception {
    Name n = parse("Toleria aegerides (Strand, [1916])", null, Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertTrue(n.getBasionymAuthorship().isBracketedYear());
    assertEquals("1916", n.getBasionymAuthorship().getYear());
    assertFalse(n.getCombinationAuthorship().isBracketedYear());
    assertEquals("(Strand, [1916])", n.getAuthorship());

    n = parse("Lycaena virgaureae", "Denis & Schiffermüller, [1775]", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertTrue(n.getCombinationAuthorship().isBracketedYear());
    assertEquals("1775", n.getCombinationAuthorship().getYear());
    assertEquals("Denis & Schiffermüller, [1775]", n.getAuthorship());

    n = parse("Toleria aegerides (Strand, 1916)", null, Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertFalse(n.getBasionymAuthorship().isBracketedYear());
    assertEquals("(Strand, 1916)", n.getAuthorship());
  }

  /**
   * name-parser-api 5.4 keeps the Candidatus prefix of an informal name.
   */
  @Test
  public void informalCandidatus() throws Exception {
    var pnu = NameParser.PARSER.parse("Candidatus Phytoplasma sp. ASHY", null, Rank.SPECIES, null, new IssueContainer.Simple()).get();
    Name n = pnu.getName();
    assertEquals(NameType.INFORMAL, n.getType());
    assertTrue(n.isCandidatus());
    assertEquals("Phytoplasma", n.getGenus());
  }

  /**
   * name-parser 6.0 flags a graft-chimaera instead of reading its plus sign as a hybrid marker.
   */
  @Test
  public void graftChimaera() throws Exception {
    Name n = parse("+Crataegomespilus", null, Rank.GENUS, null);
    assertTrue(n.isGraftChimaera());
    assertTrue(n.getNotho().isEmpty());
    assertEquals("Crataegomespilus", n.getUninomial());
    assertEquals("+ Crataegomespilus", n.getScientificName());

    n = parse("+ Laburnocytisus adamii", null, Rank.SPECIES, null);
    assertTrue(n.isGraftChimaera());
    assertTrue(n.getNotho().isEmpty());
    assertEquals("Laburnocytisus", n.getGenus());
    assertEquals("+ Laburnocytisus adamii", n.getScientificName());

    n = parse("Abies alba", null, Rank.SPECIES, null);
    assertFalse(n.isGraftChimaera());
  }

  /**
   * The authorship string is kept as given, but not the broken characters of
   * https://github.com/CatalogueOfLife/data/issues/1765 and 1766 the parser already dropped from the authorship atoms.
   */
  @Test
  public void authorshipCharacters() throws Exception {
    // non breaking hyphens
    Name n = parse("Opegaster gorgonioi", "Aguilar‑Aguilar, 2025", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertEquals("Aguilar-Aguilar, 2025", n.getAuthorship());
    n = parse("Scaphytopius ancorus", "Arias\u2011Paco & Godoy, 2025", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertEquals("Arias-Paco & Godoy, 2025", n.getAuthorship());
    // en and em dashes joining a double surname, data#1862
    n = parse("Dilta benahoarense", "Palacios\u2013Martinez & Garc\u00eda-Par\u00eds, 2025", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertEquals("Palacios-Martinez & Garc\u00eda-Par\u00eds, 2025", n.getAuthorship());
    n = parse("Xerocrassa marina", "Mart\u00ednez\u2013Ort\u00ed, 2026", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertEquals("Mart\u00ednez-Ort\u00ed, 2026", n.getAuthorship());
    n = parse("Abies alba", "Lopes\u2014Andrade, 2026", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertEquals("Lopes-Andrade, 2026", n.getAuthorship());
    // but not a year range, nor a dash that is a mis-decoded \u00f3 (Mac Roman read as Windows-1252)
    n = parse("Abies alba", "Linnaeus, 1758\u20131759", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertTrue(n.getAuthorship().contains("\u2013"));
    n = parse("Porphyra umbilicalis", "(K\u00fctzing) J\u2014nsson", Rank.SPECIES, NomCode.BOTANICAL);
    assertTrue(n.getAuthorship().contains("\u2014"));

    // a cyrillic homoglyph in an otherwise latin authorship
    n = parse("Ochetosoma megametricum", "(Talbot, 1934) Caballero y С. & Vogelsang, 1947", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertEquals("(Talbot, 1934) Caballero y C. & Vogelsang, 1947", n.getAuthorship());

    // homoglyphs keep their case
    n = parse("Abies alba", "Villalo\u0432os-Guerrero & \u0412akken, 2018", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertEquals("Villalobos-Guerrero & Bakken, 2018", n.getAuthorship());
    n = parse("Abies alba", "Krupi\u0442sky, 2018", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertEquals("Krupitsky, 2018", n.getAuthorship());
    // greek capitals as initials are replaced, a lone small greek letter is no homoglyph but numbers a variety
    n = parse("Abies alba", "C. \u0391. Meyer", Rank.SPECIES, NomCode.BOTANICAL);
    assertEquals("C. A. Meyer", n.getAuthorship());
    n = parse("Abies alba", "(Laxmann, 1769) \u03B1. afiaticus", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertTrue(n.getAuthorship().contains("\u03B1"));

    // a cyrillic authorship stays cyrillic
    n = parse("Abies alba", "Скворцов, 1966", Rank.SPECIES, NomCode.BOTANICAL);
    assertEquals("Скворцов, 1966", n.getAuthorship());
    n = parse("Abies alba", "Смит & Скворцов, 1966", Rank.SPECIES, NomCode.BOTANICAL);
    assertEquals("Смит & Скворцов, 1966", n.getAuthorship());

    // the dagger of an extinct name
    var pnu = NameParser.PARSER.parse("Stylina waltoni", "(Milne Edwards & Haime, 1851) †", Rank.SPECIES, NomCode.ZOOLOGICAL, new IssueContainer.Simple()).get();
    assertTrue(pnu.isExtinct());
    assertEquals("(Milne Edwards & Haime, 1851)", pnu.getName().getAuthorship());

    // unbalanced brackets are completed, they mostly lost their partner by truncation
    n = parse("Aricidea (Aricidea)", "[Webster, 1879", Rank.SUBGENUS, NomCode.ZOOLOGICAL);
    assertEquals("[Webster, 1879]", n.getAuthorship());
    n = parse("Colotis lais", "(Butler, 1876", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertEquals("(Butler, 1876)", n.getAuthorship());
    n = parse("Jania pedunculata var. adhaerens", "J.V.Lamouroux) A.S.Harvey, Woelkerling & Reviers, 2020", Rank.VARIETY, NomCode.BOTANICAL);
    assertEquals("(J.V.Lamouroux) A.S.Harvey, Woelkerling & Reviers, 2020", n.getAuthorship());
    n = parse("Bombyx lacertula", "[Denis & Schiffermueller) 1775", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertEquals("[Denis & Schiffermueller], 1775", n.getAuthorship());

    // a taxonomic note removed from inside a bracket leaves no comma behind
    n = parse("Aus bus", "(Smith, 1879, sensu stricto)", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertEquals("(Smith, 1879)", n.getAuthorship());

    // a colon after an in
    n = parse("Pseudocharopinus tenshken", "Montes, Castro-Romero & Bovcon, 2025 in: Montes, Castro-Romero & Bovcon, 2025", Rank.SPECIES, NomCode.ZOOLOGICAL);
    assertEquals("Montes, Castro-Romero & Bovcon, 2025 in Montes, Castro-Romero & Bovcon, 2025", n.getAuthorship());
  }

  static Name parse(String name, String authorship, Rank rank, NomCode code) {
    return NameParser.PARSER.parse(name, authorship, rank, code, new IssueContainer.Simple()).get().getName();
  }

  @Test
  public void parseManuscript() throws Exception {
    assertName("Acranthera virescens (Ridl.) ined.", "Acranthera virescens")
          .species("Acranthera", "virescens")
          .basAuthors(null, "Ridl.")
          .type(NameType.SCIENTIFIC)
          .nomNote("ined.")
          .status(NomStatus.MANUSCRIPT)
          .nothingElse();
  }

  @Test
  @Disabled @Ignore
  public void parseLinnaeusPubIn() throws Exception {
    assertName("Poa annua L. Sp. Pl. 1: 68 1753", "Poa annua")
      .species("Poa", "annua")
      .combAuthors(null, "L.", "Sp.", "Pl.")
      .unparsed("1: 68 1753")
      .nothingElse();
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1229
   */
  @Test
  public void parseBracketYear() throws Exception {
    assertName("Toleria aegerides (Strand, [1916])", "Toleria aegerides")
      .species("Toleria", "aegerides")
      // a bracketed year alone is the actual year, known from evidence outside the work (ICZN Rec. 22A.2.3)
      .basAuthors("1916", "Strand")
      .nothingElse();
  }

  @Test
  public void parsePhrases() throws Exception {
    assertName("Lepidoptera sp. JGP0404", "Lepidoptera sp. JGP0404", NameType.INFORMAL)
      .species("Lepidoptera", null)
      // 5.0 keeps the rank marker in the informal phrase; NameFormatter skips the synthetic "sp."
      // so the scientific name is not doubled, and the parsed rank stays SPECIES
      .unparsed("sp. JGP0404")
      .type(NameType.INFORMAL)
      .nothingElse();
  }
  
  @Test
  public void parseSubgenera() throws Exception {
    assertName("Eteone subgen. Mysta", "Eteone (Mysta)") // no code given, defaults to zoology
        .infraGeneric("Eteone", Rank.SUBGENUS, "Mysta")
        .nothingElse();
    
    assertName("Eteone (Mysta)", Rank.SUBGENUS, NomCode.ZOOLOGICAL, "Eteone (Mysta)")
        .infraGeneric("Eteone", Rank.SUBGENUS, "Mysta")
        .nothingElse();
  }
  
  @Test
  public void parseSpecies() throws Exception {
    
    assertName("Zophosis persis (Chatanay 1914)", "Zophosis persis")
        .species("Zophosis", "persis")
        .basAuthors("1914", "Chatanay")
        .nothingElse();
    
    assertName("Abies alba Mill.", "Abies alba")
        .species("Abies", "alba")
        .combAuthors(null, "Mill.")
        .nothingElse();
  
    assertName("Acranthera virescens (Ridl.) ined.", "Acranthera virescens")
        .species("Acranthera", "virescens")
        .basAuthors(null, "Ridl.")
        .status(NomStatus.MANUSCRIPT)
        .nomNote("ined.")
        .nothingElse();

    assertName("Alstonia vieillardii Van Heurck & Müll.Arg.", "Alstonia vieillardii")
        .species("Alstonia", "vieillardii")
        .combAuthors(null, "Van Heurck", "Müll.Arg.")
        .nothingElse();
    //TODO: do we expect d'urvilleana or durvilleana ???
    assertName("Angiopteris d'urvilleana de Vriese", "Angiopteris d'urvilleana")
        .species("Angiopteris", "d'urvilleana")
        .combAuthors(null, "de Vriese")
        .nothingElse();
  }
  
  @Test
  public void parseInfraSpecies() throws Exception {
    
    assertName("Abies alba ssp. alpina Mill.", "Abies alba subsp. alpina")
        .infraSpecies("Abies", "alba", Rank.SUBSPECIES, "alpina")
        .combAuthors(null, "Mill.")
        .nothingElse();
    
    assertName("Festuca ovina L. subvar. gracilis Hackel", "Festuca ovina subvar. gracilis")
        .infraSpecies("Festuca", "ovina", Rank.SUBVARIETY, "gracilis")
        .combAuthors(null, "Hackel")
        .nothingElse();
    
    assertName("Pseudomonas syringae pv. aceris (Ark, 1939) Young, Dye & Wilkie, 1978", "Pseudomonas syringae pv. aceris")
        .infraSpecies("Pseudomonas", "syringae", Rank.PATHOVAR, "aceris")
        .combAuthors("1978", "Young", "Dye", "Wilkie")
        .basAuthors("1939", "Ark");
    
    assertName("Baccharis microphylla Kunth var. rhomboidea Wedd. ex Sch. Bip. (nom. nud.)", "Baccharis microphylla var. rhomboidea")
        .infraSpecies("Baccharis", "microphylla", Rank.VARIETY, "rhomboidea")
        .combAuthors(null, "Sch.Bip.")
        .combExAuthors("Wedd.")
        .nomNote("nom. nud.")
        .nothingElse();
    
    assertName("Achillea millefolium subsp. pallidotegula B. Boivin var. pallidotegula", "Achillea millefolium var. pallidotegula")
        .infraSpecies("Achillea", "millefolium", Rank.VARIETY, "pallidotegula")
        .nothingElse();
    
  }
  
  @Test
  public void test4PartedNames() throws Exception {
    assertName("Bombus sichelii alticola latofasciatus", "Bombus sichelii latofasciatus")
        .infraSpecies("Bombus", "sichelii", Rank.INFRASUBSPECIFIC_NAME, "latofasciatus")
        .nothingElse();
    
    assertName("Poa pratensis kewensis primula (L.) Rouy, 1913", "Poa pratensis primula")
        .infraSpecies("Poa", "pratensis", Rank.INFRASUBSPECIFIC_NAME, "primula")
        .combAuthors("1913", "Rouy")
        .basAuthors(null, "L.")
        .nothingElse();
    
    assertName("Acipenser gueldenstaedti colchicus natio danubicus Movchan, 1967", "Acipenser gueldenstaedti natio danubicus")
        .infraSpecies("Acipenser", "gueldenstaedti", Rank.NATIO, "danubicus")
        .combAuthors("1967", "Movchan");
  }
  
  @Test
  public void parseMonomial() throws Exception {
    
    assertName("Acripeza Guérin-Ménéville 1838", "Acripeza")
        .monomial("Acripeza", Rank.UNRANKED)
        .combAuthors("1838", "Guérin-Ménéville")
        .nothingElse();
    
  }
  
  @Test
  public void parseInfraGeneric() throws Exception {
    
    assertName("Zignoella subgen. Trematostoma Sacc.", "Zignoella (Trematostoma)")
        .infraGeneric("Zignoella", Rank.SUBGENUS, "Trematostoma")
        .combAuthors(null, "Sacc.")
        .nothingElse();
    
    assertName("subgen. Trematostoma Sacc.", "Trematostoma")
        .infraGeneric(null, Rank.SUBGENUS, "Trematostoma")
        .combAuthors(null, "Sacc.")
        .nothingElse();
    
  }
  
  @Test
  public void parsePlaceholder() throws Exception {
    
    assertName("[unassigned] Cladobranchia", "[unassigned] Cladobranchia", NameType.PLACEHOLDER)
        .nothingElse();
    
    // a placeholder hanging off a real taxon is anchored on it, the placeholder kept as the unparsed rest
    assertName("Biota incertae sedis", "Biota incertae sedis", NameType.PLACEHOLDER)
        .monomial("Biota", Rank.UNRANKED)
        .unparsed("incertae sedis")
        .noIssue(Issue.PARTIALLY_PARSABLE_NAME)
        .nothingElse();
    
    assertName("Mollusca not assigned", "Mollusca not assigned", NameType.PLACEHOLDER)
        .monomial("Mollusca", Rank.UNRANKED)
        .unparsed("not assigned")
        .noIssue(Issue.PARTIALLY_PARSABLE_NAME)
        .nothingElse();
  }

  @Test
  public void flagBadAuthorship() throws Exception {
    assertName("Cynoglossus aurolineatus Not applicable", "Cynoglossus aurolineatus", NameType.SCIENTIFIC)
      .species("Cynoglossus", "aurolineatus")
      .issue(Issue.AUTHORSHIP_REMOVED)
      .nothingElse();

    assertName("Asellus major Not given", "Asellus major", NameType.SCIENTIFIC)
      .species("Asellus", "major")
      .issue(Issue.AUTHORSHIP_REMOVED)
      .nothingElse();
  }

  @Test
  public void newAuthorshipSignals() throws Exception {
    // v4.2 warnings translated into issues
    assertIssue("Abies alba Mill., 3050", Rank.SPECIES, null, Issue.UNLIKELY_YEAR);
    assertIssue("Abies alba Jarocki or Schinz", Rank.SPECIES, null, Issue.AUTHORSHIP_UNCERTAIN);
    assertIssue("Abies alba Smith/Jones", Rank.SPECIES, null, Issue.AUTHORSHIP_UNCERTAIN);
    // superfluous authorship on the genus / species part of a more specific name
    assertIssue("Cordia (Adans.) Kuntze sect. Salimori", Rank.SECTION_BOTANY, NomCode.BOTANICAL, Issue.SUPERFLUOUS_AUTHORSHIP);
    assertIssue("Acer campestre L. cv. 'Elsrijk' Broerse", Rank.CULTIVAR, NomCode.CULTIVARS, Issue.SUPERFLUOUS_AUTHORSHIP);
  }

  /**
   * VASCAN gives botanical autonyms with the species authorship inside the name string and again as the authorship,
   * which belongs to the species and must not become the authorship of the autonym.
   */
  @Test
  public void autonymWithSpeciesAuthorship() throws Exception {
    for (String name : new String[]{"Eriocoma nelsonii (Scribner) Romaschenko subsp. nelsonii", "Eriocoma nelsonii subsp. nelsonii"}) {
      var issues = new IssueContainer.Simple();
      var n = NameParser.PARSER.parse(name, "(Scribner) Romaschenko", Rank.SUBSPECIES, NomCode.BOTANICAL, issues).get().getName();
      assertEquals("Eriocoma nelsonii subsp. nelsonii", n.getScientificName());
      if (name.contains("Scribner")) {
        assertNull(name, n.getAuthorship());
        assertFalse(name, n.hasAuthorship());
        assertTrue(issues.contains(Issue.SUPERFLUOUS_AUTHORSHIP));
      } else {
        // nothing tells us it belongs to the species, keep it as given
        assertEquals("(Scribner) Romaschenko", n.getAuthorship());
      }
    }
  }

  @Test
  public void publishedInYear() throws Exception {
    var issues = new IssueContainer.Simple();
    var n = NameParser.PARSER.parse("Samyda arborea Rich., Actes Soc. Hist. Nat. Paris 1: 109 (1792).", null, null, issues).get().getName();
    assertEquals(Integer.valueOf(1792), n.getPublishedInYear());
  }

  static void assertIssue(String name, Rank rank, NomCode code, Issue expected) {
    var issues = new IssueContainer.Simple();
    NameParser.PARSER.parse(name, rank, code, issues);
    assertTrue("expected " + expected + " for " + name + " but got " + issues.getIssues(), issues.contains(expected));
  }

  @Test
  public void retainSuppliedRank() throws Exception {
    // a markerless trinomial parses to the generic INFRASPECIFIC_NAME, but a concrete infraspecific
    // rank supplied by the caller must be retained rather than downgraded
    assertName("Nervus venustus venustus", Rank.SUBSPECIES, null, "Nervus venustus subsp. venustus")
      .infraSpecies("Nervus", "venustus", Rank.SUBSPECIES, "venustus")
      .nothingElse();
    // with no supplied rank the parser's generic rank stands
    assertName("Nervus venustus venustus", "Nervus venustus venustus")
      .infraSpecies("Nervus", "venustus", Rank.INFRASPECIFIC_NAME, "venustus")
      .nothingElse();
    // a supplied rank that contradicts the parsed name shape (trinomial mislabeled as species) is
    // not retained - the parser's infraspecific rank wins
    assertName("Nervus venustus venustus", Rank.SPECIES, null, "Nervus venustus venustus")
      .infraSpecies("Nervus", "venustus", Rank.INFRASPECIFIC_NAME, "venustus")
      .nothingElse();
  }

  @Test
  public void unparserOTUs() throws Exception {
    // 5.0 classifies structured OTU/BIN identifiers (BOLD BINs, UNITE SH codes) as NameType.IDENTIFIER
    assertName("BOLD:AAA3374", "BOLD:AAA3374", NameType.IDENTIFIER)
      .nothingElse();

    assertName("SH19186714.17FU", "SH19186714.17FU", NameType.IDENTIFIER)
      .nothingElse();

    assertName("sh19186714.17fu", "SH19186714.17FU", NameType.IDENTIFIER)
      .nothingElse();

    // free-form placeholders are not recognised as identifiers, they stay OTHER
    assertName("0-14-0-10-38-17 sp002774085", "0-14-0-10-38-17 sp002774085", NameType.OTHER)
      .nothingElse();

    assertName("18JY21-1 sp004344915", "18JY21-1 sp004344915", NameType.OTHER)
      .nothingElse();

    // no OTU names
    assertName("Boldenaria", "Boldenaria")
      .monomial("Boldenaria", UNRANKED)
      .nothingElse();
  }
  
  /**
   * Expect empty results for nothing or whitespace
   */
  @Test
  public void testEmpty() throws Exception {
    assertEquals(Optional.empty(), NameParser.PARSER.parse((String) null, Rank.UNRANKED, null, IssueContainer.VOID));
    assertEquals(Optional.empty(), NameParser.PARSER.parse("", Rank.UNRANKED, null, IssueContainer.VOID));
    assertEquals(Optional.empty(), NameParser.PARSER.parse(" ", Rank.UNRANKED, null, IssueContainer.VOID));
    assertEquals(Optional.empty(), NameParser.PARSER.parse("\t", Rank.UNRANKED, null, IssueContainer.VOID));
    assertEquals(Optional.empty(), NameParser.PARSER.parse("\n", Rank.UNRANKED, null, IssueContainer.VOID));
    assertEquals(Optional.empty(), NameParser.PARSER.parse("\t\n", Rank.UNRANKED, null, IssueContainer.VOID));
  }
  
  /**
   * Avoid NPEs and other exceptions for very short non names and other extremes found in occurrences.
   */
  @Test
  public void testAvoidNPE() throws Exception {
    assertNoName("\\");
    assertNoName(".");
    assertNoName("a");
    assertNoName("X");
    assertNoName("@");
    assertNoName("&nbsp;");
  }
  
  private void assertNoName(String name) throws UnparsableException, InterruptedException {
    assertName(name, name, NameType.OTHER)
        .nothingElse();
  }
  
  @Test
  public void parseSanctioned() throws Exception {
    // since name-parser-api 5.2 a sanctioned basionym keeps its own sanctioning author
    assertName("Agaricus compactus sarcocephalus (Fr. : Fr.) Fr. ", "Agaricus compactus sarcocephalus")
        .infraSpecies("Agaricus", "compactus", Rank.INFRASPECIFIC_NAME, "sarcocephalus")
        .combAuthors(null, "Fr.")
        .basAuthors(null, "Fr.")
        .basSanctAuthor("Fr.")
        .nothingElse();
    
    assertName("Boletus versicolor L. : Fr.", "Boletus versicolor")
        .species("Boletus", "versicolor")
        .combAuthors(null, "L.")
        .sanctAuthor("Fr.")
        .nothingElse();
  }
  
  @Test
  public void parseNothotaxa() throws Exception {
    // https://github.com/GlobalNamesArchitecture/gnparser/issues/410
    assertName("Iris germanica nothovar. florentina", "Iris germanica nothovar. florentina")
        .infraSpecies("Iris", "germanica", Rank.VARIETY, "florentina")
        .notho(NamePart.INFRASPECIFIC)
        .nothingElse();
    
    assertName("Abies alba var. ×alpina L.", "Abies alba nothovar. alpina")
        .infraSpecies("Abies", "alba", Rank.VARIETY, "alpina")
        .notho(NamePart.INFRASPECIFIC)
        .combAuthors(null, "L.")
        .nothingElse();
  }
  
  @Test
  public void parseHybridFormulas() throws Exception {
    // fix hybrids formulas
    assertName("Asplenium rhizophyllum DC. x ruta-muraria E.L. Braun 1939", "Asplenium rhizophyllum DC. x ruta-muraria E.L. Braun 1939", NameType.FORMULA)
        .nothingElse();
  }

  @Test
  public void phraseNames() throws Exception {
    assertName("Acacia sp. Bigge Island (A.A. Mitchell 3436) WA Herbarium", "Acacia sp. Bigge Island (A.A. Mitchell 3436) WA Herbarium", NameType.INFORMAL)
      .species("Acacia", null)
      // 5.0 keeps the "sp." rank marker as part of the informal phrase (rank stays SPECIES)
      .unparsed("sp. Bigge Island (A.A. Mitchell 3436) WA Herbarium")
      .nothingElse();
  }



  static void assertAuthorship(String authorship, String year, String... authors) throws InterruptedException, UnparsableException {
    ParsedAuthorship pa = NameParser.PARSER.parseAuthorship(authorship).get();
    Authorship a = new Authorship();
    a.setYear(year);
    for (String x : authors) {
      a.addAuthor(x);
    }
    assertEquals(a, pa.getCombinationAuthorship());
  }
  
  static NameAssertion assertName(String rawName, String sciname) throws UnparsableException, InterruptedException {
    return assertName(rawName, sciname, NameType.SCIENTIFIC);
  }
  
  static NameAssertion assertName(String rawName, String sciname, NameType type) throws UnparsableException, InterruptedException {
    return assertName(rawName, null, null, sciname, type);
  }
  
  static NameAssertion assertName(String rawName, Rank rank, NomCode code, String sciname) throws UnparsableException, InterruptedException {
    return assertName(rawName, rank, code, sciname, NameType.SCIENTIFIC);
  }
  
  static NameAssertion assertName(String rawName, Rank rank, NomCode code, String sciname, NameType type) throws InterruptedException {
    var issues = new IssueContainer.Simple();
    ParsedNameUsage n = NameParser.PARSER.parse(rawName, rank, code, issues).get();
    assertEquals(sciname, n.getName().getScientificName());
    return new NameAssertion(n.getName(), issues).type(type);
  }

  static class NameAssertion {
    private final Name n;
    private final IssueContainer issues;
    private Set<NP> tested = Sets.newHashSet();
    
    private enum NP {
      EPITHETS,
      NOTHO,
      AUTH,
      EXAUTH,
      BAS,
      EXBAS,
      SANCT,
      BASSANCT,
      RANK,
      TYPE,
      STATUS,
      NOMNOTE,
      UNPARSED,
      REMARKS,
      IMPRINT
    }
    
    public NameAssertion(Name n, IssueContainer issues) {
      this.n = n;
      this.issues = issues;
    }
    
    void nothingElse() {
      for (NP p : NP.values()) {
        if (!tested.contains(p)) {
          switch (p) {
            case EPITHETS:
              assertNull(n.getUninomial());
              assertNull(n.getGenus());
              assertNull(n.getInfragenericEpithet());
              assertNull(n.getSpecificEpithet());
              assertNull(n.getInfraspecificEpithet());
              break;
            case NOTHO:
              assertTrue(n.getNotho().isEmpty());
              break;
            case AUTH:
              assertNull(n.getCombinationAuthorship().getYear());
              assertFalse(n.getCombinationAuthorship().hasAuthors());
              break;
            case EXAUTH:
              assertFalse(n.getCombinationAuthorship().hasExAuthors());
              break;
            case BAS:
              assertNull(n.getBasionymAuthorship().getYear());
              assertFalse(n.getBasionymAuthorship().hasAuthors());
              break;
            case EXBAS:
              assertFalse(n.getBasionymAuthorship().hasExAuthors());
              break;
            case SANCT:
              assertNull(n.getCombinationAuthorship().getSanctioningAuthor());
              break;
            case BASSANCT:
              assertNull(n.getBasionymAuthorship().getSanctioningAuthor());
              break;
            case RANK:
              assertEquals(Rank.UNRANKED, n.getRank());
              break;
            case TYPE:
              assertEquals(NameType.SCIENTIFIC, n.getType());
              break;
            case STATUS:
              assertNull(n.getNomStatus());
              break;
            case NOMNOTE:
              assertNull(n.getNomenclaturalNote());
              break;
            case UNPARSED:
              assertNull(n.getUnparsed());
              break;
            case REMARKS:
              assertNull(n.getRemarks());
              break;
            case IMPRINT:
              assertNull(n.getImprintYear());
          }
        }
      }
    }
    
    private NameAssertion add(NP... props) {
      for (NP p : props) {
        tested.add(p);
      }
      return this;
    }

    NameAssertion issue(Issue issue) {
      assertTrue(this.issues.contains(issue));
      return this;
    }

    NameAssertion noIssue(Issue issue) {
      assertFalse(this.issues.contains(issue));
      return this;
    }

    NameAssertion monomial(String monomial, Rank rank) {
      assertEquals(monomial, n.getUninomial());
      assertNull(n.getGenus());
      assertNull(n.getInfragenericEpithet());
      assertNull(n.getSpecificEpithet());
      assertNull(n.getInfraspecificEpithet());
      assertEquals(rank, n.getRank());
      return add(NP.EPITHETS, NP.RANK);
    }
    
    NameAssertion infraGeneric(String genus, Rank rank, String infraGeneric) {
      assertNull(n.getUninomial());
      assertEquals(genus, n.getGenus());
      assertEquals(infraGeneric, n.getInfragenericEpithet());
      assertNull(n.getSpecificEpithet());
      assertNull(n.getInfraspecificEpithet());
      assertEquals(rank, n.getRank());
      return add(NP.EPITHETS, NP.RANK);
    }
    
    NameAssertion species(String genus, String epithet) {
      assertNull(n.getUninomial());
      assertEquals(genus, n.getGenus());
      assertNull(n.getInfragenericEpithet());
      assertEquals(epithet, n.getSpecificEpithet());
      assertNull(n.getInfraspecificEpithet());
      assertEquals(Rank.SPECIES, n.getRank());
      return add(NP.EPITHETS, NP.RANK);
    }
    
    NameAssertion infraSpecies(String genus, String epithet, Rank rank, String infraEpithet) {
      assertNull(n.getUninomial());
      assertEquals(genus, n.getGenus());
      assertNull(n.getInfragenericEpithet());
      assertEquals(epithet, n.getSpecificEpithet());
      assertEquals(infraEpithet, n.getInfraspecificEpithet());
      assertEquals(rank, n.getRank());
      return add(NP.EPITHETS, NP.RANK);
    }
    
    NameAssertion combAuthors(String year, String... authors) {
      assertEquals(year, n.getCombinationAuthorship().getYear());
      assertEquals(Lists.newArrayList(authors), n.getCombinationAuthorship().getAuthors());
      return add(NP.AUTH);
    }
    
    NameAssertion notho(NamePart notho) {
      assertEquals(Set.of(notho), n.getNotho());
      return add(NP.NOTHO);
    }
    
    NameAssertion sanctAuthor(String author) {
      assertEquals(author, n.getCombinationAuthorship().getSanctioningAuthor());
      return add(NP.SANCT);
    }

    NameAssertion basSanctAuthor(String author) {
      assertEquals(author, n.getBasionymAuthorship().getSanctioningAuthor());
      return add(NP.BASSANCT);
    }
    
    NameAssertion combExAuthors(String... authors) {
      assertEquals(Lists.newArrayList(authors), n.getCombinationAuthorship().getExAuthors());
      return add(NP.EXAUTH);
    }
    
    NameAssertion basAuthors(String year, String... authors) {
      assertEquals(year, n.getBasionymAuthorship().getYear());
      assertEquals(Lists.newArrayList(authors), n.getBasionymAuthorship().getAuthors());
      return add(NP.BAS);
    }
    
    NameAssertion basExAuthors(String year, String... authors) {
      assertEquals(Lists.newArrayList(authors), n.getBasionymAuthorship().getExAuthors());
      return add(NP.EXBAS);
    }

    NameAssertion type(NameType type) {
      assertEquals(type, n.getType());
      return add(NP.TYPE);
    }
  
    NameAssertion status(NomStatus status) {
      assertEquals(status, n.getNomStatus());
      return add(NP.STATUS);
    }

    NameAssertion remarks(String remarks) {
      assertEquals(remarks, n.getRemarks());
      return add(NP.REMARKS);
    }

    NameAssertion nomNote(String nomNote) {
      assertEquals(nomNote, n.getNomenclaturalNote());
      return add(NP.NOMNOTE);
    }

    NameAssertion unparsed(String unparsed) {
      assertEquals(unparsed, n.getUnparsed());
      return add(NP.UNPARSED);
    }

    NameAssertion imprintYear(String imprintYear) {
      assertEquals(imprintYear, n.getImprintYear());
      return add(NP.IMPRINT);
    }
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1621
   */
  @Test
  public void removeTrailingAuthorship() throws Exception {
    assertEquals("Aries", NameParser.removeTrailingAuthorship("Aries Linnæus, 1758", "Linnaeus 1758"));
    assertEquals("Aries", NameParser.removeTrailingAuthorship("Aries (Linnæus, 1758)", "(Linnaeus 1758)"));
    assertNull(NameParser.removeTrailingAuthorship("Champion, 1923", "Champion 1923"));
    assertEquals("Aries Linnæus, 1758", NameParser.removeTrailingAuthorship("Aries Linnæus, 1758", "Mill."));
    assertEquals("Aries Linnæus, 1758", NameParser.removeTrailingAuthorship("Aries Linnæus, 1758", "nnaeus 1758"));
  }
}
