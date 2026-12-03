package life.catalogue.matching;

import life.catalogue.api.model.Name;
import life.catalogue.api.model.VerbatimRecord;
import life.catalogue.api.vocab.Issue;

import org.gbif.nameparser.api.Authorship;
import org.gbif.nameparser.api.NamePart;
import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 *
 */
public class NameValidatorTest {

  private void verify(Name n, Issue ... expected) {
    VerbatimRecord v = new VerbatimRecord();
    if (expected.length == 0) {
      var flagged = NameValidator.flagIssues(n, n.getType(), v);
      assertNull("unexpected issues " + v.getIssues(), flagged);

    } else {
      assertNotNull( NameValidator.flagIssues(n, n.getType(), v) );
      for (Issue iss : expected) {
        assertTrue(v.contains(iss));
      }
    }
  }

  /**
   * Authorship values that are really indetermination markers, not authors.
   * All of these were taken from the merge sectors of the COL26.8 XR draft (dataset 316165).
   * See https://github.com/CatalogueOfLife/backend/issues/1510
   */
  @Test
  public void isIndetAuthorship() {
    for (String a : new String[]{
      "sp.", "sp", "Sp.", "SP.", "spp.", "cf.", "aff.", "indet.",
      "sp. 1", "sp. 2", "sp. 3", "sp. 1.", "sp. nov.", "sp.nov.", "sp. nov. 1", "n. sp.", "gen. nov.",
      "? sp.", "? sp. 1", "(?) (?) sp.", "?", "(?)", "  sp.  ", "forma n", "cf. sp.", "sp.spp.",
      "sp. A", "sp. A-D", "sp. AS 30", "sp. CCZ _ 165", "sp. (NHM _ 381",
      "sp. A Soto-Adames, 2010", "sp. 1 Franz et al., 2018", "sp. 2 (undescribed",
      "aff. Vitrinella sp. 1 (sensu Blatterer, 2019"
    }) {
      assertTrue("expected indet authorship: " + a, NameValidator.isIndetAuthorship(a));
    }
  }

  /**
   * Real authors that must never be mistaken for an indetermination marker.
   * "Sp. Bate" is the carcinologist Charles Spence Bate and "Sp. Pl." / "Sp. Fil." / "Sp. Lup."
   * are book citations - a naive substring or case insensitive prefix match kills all of them.
   * A "sp. nov." tail behind a real author is a nomenclatural note on a validly described new species.
   */
  @Test
  public void isIndetAuthorshipKeepsRealAuthors() {
    for (String a : new String[]{
      null, "", "   ",
      "Spach", "(L.) Spach", "Haw. ex Spach", "Jaub. & Spach", "Span.", "Zipp. ex Span.",
      "Spaeth", "Spaeth, 1913", "(Spaeth)", "Spaeth in Hincks, 1952", "Sp\u00e5ngberg, 1878",
      "Sp. Bate, 1856", "(Sp. Bate, 1856)", "Sp. Bate, 1862", "Sp. Schn., 1906", "Sp. Schneider",
      "Willd., Sp. Pl.", "Hook., Sp. Fil.", "C. P. Sm., Sp. Lup.", "L. Sp. Pl.",
      "Nov\u00e1k, 1950", "Nov, 1997", "F. Muell.", "Mill.", "L.",
      "Forman", "(Forman)", "Varn", "Gennov",
      "L. Li & S. H. Li, sp. nov.", "Bing Liu & Rioual, sp. nov.", "Liu & Xu\uff0csp. nov."
    }) {
      assertFalse("must not be flagged as indet authorship: " + a, NameValidator.isIndetAuthorship(a));
    }
  }

  @Test
  public void flagIndetAuthorship() {
    Name n = new Name();
    n.setType(NameType.SCIENTIFIC);
    n.setRank(Rank.GENUS);
    n.setUninomial("Berkeleyia");
    n.setScientificName("Berkeleyia");
    n.setAuthorship("sp.");
    verify(n, Issue.AUTHORSHIP_INDET_MARKER);

    n.setAuthorship("Spach");
    verify(n);
  }

  @Test
  public void removeHybrid() {
    assertEquals("Abies", NameValidator.removeHybrid("Abies"));
    assertEquals("alba", NameValidator.removeHybrid("alba"));
    assertEquals("Abies alba", NameValidator.removeHybrid("Abies × alba"));
    assertEquals("a alba", NameValidator.removeHybrid("a alba"));
    assertEquals("Abies", NameValidator.removeHybrid("× Abies"));
  }

  @Test
  public void isMultiWord() throws Exception {
    assertFalse(NameValidator.isMultiWord("Abies"));
    assertFalse(NameValidator.isMultiWord("alba"));
    assertFalse(NameValidator.isMultiWord("× Abies"));

    assertTrue(NameValidator.isMultiWord("Abies × alba"));
    assertTrue(NameValidator.isMultiWord("a alba"));
    assertTrue(NameValidator.isMultiWord("Abies alba"));
  }

  @Test
  public void nonLetterPattern() throws Exception {
    assertFalse(NameValidator.NON_LETTER.matcher("").find());
    assertFalse(NameValidator.NON_LETTER.matcher("Asteraceae").find());
    assertFalse(NameValidator.NON_LETTER.matcher("Cephaëlis").find());
    
    assertTrue(NameValidator.NON_LETTER.matcher("sax€tana").find());
    assertTrue(NameValidator.NON_LETTER.matcher("saxétana").find());
  }
  
  @Test
  public void unmatchedBrackets() throws Exception {
    assertFalse(NameValidator.hasUnmatchedBrackets(null));
    assertFalse(NameValidator.hasUnmatchedBrackets(""));
    assertFalse(NameValidator.hasUnmatchedBrackets("a"));
    assertFalse(NameValidator.hasUnmatchedBrackets(" "));
    assertFalse(NameValidator.hasUnmatchedBrackets("Ay (Du)"));
    
    assertTrue(NameValidator.hasUnmatchedBrackets("Ay (Du"));
    assertTrue(NameValidator.hasUnmatchedBrackets("Ay [ick?] (Du la"));
    assertFalse(NameValidator.hasUnmatchedBrackets("Ay [ick?] (Du) la"));
  }
  
  
  @Test
  public void testIsInconsistent() throws Exception {
    Name n = new Name();
    n.setId("#1");
    n.setType(NameType.SCIENTIFIC);
    
    verify(n, Issue.MISSING_AUTHORSHIP);
    
    n.setUninomial("Asteraceae");
    n.setRank(Rank.FAMILY);
    verify(n, Issue.MISSING_AUTHORSHIP);
    
    for (Rank r : Rank.values()) {
      if (r.isSuprageneric() && r != Rank.FAMILY && !r.isUncomparable()) {
        n.setRank(r);
        verify(n, Issue.MISSING_AUTHORSHIP, Issue.RANK_NAME_SUFFIX_CONFLICT);
      }
    }
    
    n.setRank(Rank.GENUS);
    verify(n, Issue.MISSING_AUTHORSHIP, Issue.RANK_NAME_SUFFIX_CONFLICT);
    
    n.setUninomial("Abies");
    verify(n, Issue.MISSING_AUTHORSHIP);
    
    n.getCombinationAuthorship().addAuthor("Mill.");
    n.rebuildAuthorship();
    verify(n);
    
    n.setRank(Rank.SPECIES);
    verify(n, Issue.INCONSISTENT_NAME);
    
    n.setInfragenericEpithet("Pinoideae");
    verify(n, Issue.INCONSISTENT_NAME);
    
    n.setRank(Rank.SUBGENUS);
    // uninomial is not allowed!
    verify(n, Issue.INCONSISTENT_NAME);
    
    n.setUninomial(null);
    n.setGenus("Abies");
    verify(n);
    
    n.setSpecificEpithet("alba");
    verify(n, Issue.INCONSISTENT_NAME);
    
    n.setRank(Rank.SPECIES);
    verify(n);
    
    n.setInfragenericEpithet(null);
    verify(n);
    
    n.setRank(Rank.VARIETY);
    verify(n, Issue.INCONSISTENT_NAME);
    
    n.setInfraspecificEpithet("alpina");
    verify(n);
    
    n.setRank(Rank.SPECIES);
    verify(n, Issue.INCONSISTENT_NAME);
    
    n.setRank(Rank.UNRANKED);
    verify(n);
    
    n.setSpecificEpithet(null);
    verify(n, Issue.INCONSISTENT_NAME);
  }
  
  /**
   * logger_name:life.catalogue.admin.task.importer.acef.AcefInterpreter
   * message:Inconsistent name W-Msc-1005056: null/W-Msc-1005056[SCIENTIFIC] G:Marmorana IG:Ambigua S:saxetana R:SUBSPECIES IS:forsythi A:null BA:null
   */
  @Test
  public void isConsistent2() throws Exception {
    Name n = new Name();
    n.setType(NameType.SCIENTIFIC);
    
    n.setGenus("Marmorana");
    n.setInfragenericEpithet("Ambigua");
    n.setSpecificEpithet("saxetana");
    n.setInfraspecificEpithet("forsythi");
    n.setRank(Rank.SUBSPECIES);
    
    verify(n, Issue.MISSING_AUTHORSHIP);
  }

  private static Name authored(Name n, String author) {
    n.setType(NameType.SCIENTIFIC);
    n.setCombinationAuthorship(Authorship.authors(author));
    n.setAuthorship(author);
    return n;
  }

  /**
   * A cultivar epithet can sit on a species or a genus directly
   * https://github.com/CatalogueOfLife/backend/issues/1711
   */
  @Test
  public void cultivars() throws Exception {
    Name n = authored(new Name(), "L.");
    n.setGenus("Bos");
    n.setSpecificEpithet("taurus");
    n.setCultivarEpithet("Jersey");
    n.setRank(Rank.CULTIVAR);
    verify(n);

    n.setCode(NomCode.CULTIVARS);
    verify(n);

    // trinomial
    n.setGenus("Gallus");
    n.setSpecificEpithet("gallus");
    n.setInfraspecificEpithet("domesticus");
    verify(n);

    // genus
    n = authored(new Name(), "L.");
    n.setGenus("Rosa");
    n.setCultivarEpithet("Kiese");
    n.setRank(Rank.CULTIVAR);
    verify(n);

    n.setRank(Rank.CULTIVAR_GROUP);
    verify(n);

    // a cultivar rank without a cultivar epithet is incomplete
    n = authored(new Name(), "L.");
    n.setGenus("Bos");
    n.setSpecificEpithet("taurus");
    n.setRank(Rank.CULTIVAR);
    verify(n, Issue.INCONSISTENT_NAME);

    // a convariety needs its infraspecific epithet
    n.setRank(Rank.CONVARIETY);
    verify(n, Issue.INCONSISTENT_NAME);
    n.setInfraspecificEpithet("capitata");
    verify(n);
  }

  /**
   * A nothogenus written alone has its genus in the uninomial
   * https://github.com/CatalogueOfLife/backend/issues/1713
   */
  @Test
  public void notho() throws Exception {
    Name n = authored(new Name(), "Wittm.");
    n.setUninomial("Triticosecale");
    n.setRank(Rank.GENUS);
    n.setNotho(NamePart.GENERIC);
    verify(n);

    n = authored(new Name(), "L.");
    n.setGenus("Triticosecale");
    n.setSpecificEpithet("rimpaui");
    n.setRank(Rank.SPECIES);
    n.setNotho(NamePart.GENERIC);
    verify(n);

    n.setNotho(NamePart.SPECIFIC);
    verify(n);

    n.setNotho(NamePart.INFRASPECIFIC);
    verify(n, Issue.NOTHO_NOT_APPLICABLE);

    n.setNotho(NamePart.INFRAGENERIC);
    verify(n, Issue.NOTHO_NOT_APPLICABLE);
  }

  @Test
  public void infragenerics() throws Exception {
    // infrageneric names should be given with an infragenericEpithet property, not uninomial
    Name n = new Name();
    n.setType(NameType.SCIENTIFIC);
    n.setRank(Rank.SUBGENUS);
    n.setUninomial("Abies");
    verify(n, Issue.INCONSISTENT_NAME);

    n.setGenus("Marmorana");
    verify(n, Issue.INCONSISTENT_NAME);

    n.setInfragenericEpithet("Abies");
    n.setUninomial(null);
    verify(n, Issue.MISSING_AUTHORSHIP);

    n.setGenus(null);
    verify(n, Issue.MISSING_AUTHORSHIP);

    n.setSpecificEpithet("saxetana");
    verify(n, Issue.MISSING_AUTHORSHIP, Issue.INCONSISTENT_NAME);
  }
  
  @Test
  public void isConsistentChars() throws Exception {
    Name n = new Name();
    n.setType(NameType.SCIENTIFIC);
    
    n.setGenus("Marmorana");
    verify(n, Issue.MISSING_AUTHORSHIP);
    
    n.setSpecificEpithet("sax€tana");
    verify(n, Issue.MISSING_AUTHORSHIP, Issue.UNUSUAL_NAME_CHARACTERS);
    
    n.setSpecificEpithet("saxetana");
    verify(n, Issue.MISSING_AUTHORSHIP);
    
    n.setInfraspecificEpithet("forsythi");
    n.setRank(Rank.SUBSPECIES);
    verify(n, Issue.MISSING_AUTHORSHIP);
    
    n.setInfraspecificEpithet("for sythi");
    verify(n, Issue.MISSING_AUTHORSHIP, Issue.UNUSUAL_NAME_CHARACTERS);
  }

  @Test
  public void epithets() throws Exception {
    Name n = new Name();
    n.setType(NameType.SCIENTIFIC);

    n.setUninomial("Marmorana");
    verify(n, Issue.MISSING_AUTHORSHIP);

    n.setUninomial("Marmorana magna");
    verify(n, Issue.MISSING_AUTHORSHIP, Issue.MULTI_WORD_MONOMIAL);

    n.setUninomial("MARMORANA");
    verify(n, Issue.MISSING_AUTHORSHIP, Issue.WRONG_MONOMIAL_CASE);

    n.setUninomial("marmorana");
    verify(n, Issue.MISSING_AUTHORSHIP, Issue.WRONG_MONOMIAL_CASE);

    n.setUninomial("mArmorana");
    verify(n, Issue.MISSING_AUTHORSHIP, Issue.WRONG_MONOMIAL_CASE);
  }

  @Test
  public void suffixBad() throws Exception {
    var nb = Name.newBuilder().type(NameType.SCIENTIFIC);

    // all no issues cause name is unranked
    verify(nb.uninomial("Chamberlinini").build(), Issue.MISSING_AUTHORSHIP);
    nb.code(NomCode.BOTANICAL);
    verify(nb.uninomial("Chamberlinini").build(), Issue.MISSING_AUTHORSHIP);
    nb.code(NomCode.ZOOLOGICAL);
    verify(nb.uninomial("Chamberlinini").build(), Issue.MISSING_AUTHORSHIP);

    nb.rank(Rank.GENUS);
    verify(nb.uninomial("Chamberlinini").build(), Issue.MISSING_AUTHORSHIP, Issue.RANK_NAME_SUFFIX_CONFLICT);
    // botanical ones dont have such an ending
    nb.code(NomCode.BOTANICAL);
    verify(nb.uninomial("Chamberlinini").build(), Issue.MISSING_AUTHORSHIP);

    nb.code(NomCode.ZOOLOGICAL);
    nb.rank(Rank.TRIBE);
    verify(nb.uninomial("Chamberlinini").build(), Issue.MISSING_AUTHORSHIP);

    nb.code(NomCode.BOTANICAL);
    verify(nb.uninomial("Asteraceae").build(), Issue.RANK_NAME_SUFFIX_CONFLICT);
    nb.rank(Rank.FAMILY);
    verify(nb.uninomial("Asteraceae").build(), Issue.MISSING_AUTHORSHIP);
  }

  /**
   * https://github.com/CatalogueOfLife/data/issues/1920
   */
  @Test
  public void suffixRank() throws Exception {
    var zoo = Name.newBuilder().type(NameType.SCIENTIFIC).code(NomCode.ZOOLOGICAL).rank(Rank.GENUS);
    assertEquals(Rank.FAMILY, NameValidator.suffixRank(zoo.uninomial("Callianopsidae").build()));
    assertEquals(Rank.SUBFAMILY, NameValidator.suffixRank(zoo.uninomial("Alvinocaridinae").build()));
    assertEquals(Rank.SUBTRIBE, NameValidator.suffixRank(zoo.uninomial("Carina").build()));
    assertNull(NameValidator.suffixRank(zoo.uninomial("Callianopsis").build()));
    assertNull(NameValidator.suffixRank(zoo.rank(Rank.FAMILY).uninomial("Callianopsidae").build()));
    assertNull(NameValidator.suffixRank(zoo.rank(Rank.UNRANKED).uninomial("Callianopsidae").build()));

    var bot = Name.newBuilder().type(NameType.SCIENTIFIC).code(NomCode.BOTANICAL).rank(Rank.GENUS);
    assertEquals(Rank.FAMILY, NameValidator.suffixRank(bot.uninomial("Pteridaceae").build()));
    // a binomial is never a suprageneric name
    assertNull(NameValidator.suffixRank(Name.newBuilder().type(NameType.SCIENTIFIC).code(NomCode.BOTANICAL)
      .rank(Rank.SPECIES).genus("Pteridaceae").specificEpithet("vittata").build()));
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1632
   */
  @Test
  public void botanicalAutonymsHaveNoAuthorship() throws Exception {
    var nb = Name.newBuilder()
      .type(NameType.SCIENTIFIC)
      .genus("Glycine")
      .specificEpithet("sericea")
      .infraspecificEpithet("sericea")
      .rank(Rank.VARIETY)
      .code(NomCode.BOTANICAL);
    assertNoMissingAuthorship(nb.build());
    assertNoMissingAuthorship(nb.rank(Rank.SUBSPECIES).build());
    // without a code it could be zoological
    verify(nb.code(null).build(), Issue.MISSING_AUTHORSHIP);
    // zoological nominotypical subspecies carry the species author
    verify(nb.code(NomCode.ZOOLOGICAL).build(), Issue.MISSING_AUTHORSHIP);
    // no autonym
    verify(nb.code(NomCode.BOTANICAL).infraspecificEpithet("alba").build(), Issue.MISSING_AUTHORSHIP);
    // the species itself needs an author
    verify(nb.infraspecificEpithet(null).rank(Rank.SPECIES).build(), Issue.MISSING_AUTHORSHIP);

    // infrageneric autonyms
    nb = Name.newBuilder()
      .type(NameType.SCIENTIFIC)
      .genus("Abies")
      .infragenericEpithet("Abies")
      .rank(Rank.SECTION_BOTANY)
      .code(NomCode.BOTANICAL);
    assertNoMissingAuthorship(nb.build());
    verify(nb.infragenericEpithet("Pseudotsuga").build(), Issue.MISSING_AUTHORSHIP);
  }

  /**
   * ICTV names parse as scientific names, but the ICVCN cites no authors and allows digits in species epithets.
   * https://github.com/CatalogueOfLife/backend/issues/1638
   */
  @Test
  public void virusNames() throws Exception {
    var nb = Name.newBuilder()
      .type(NameType.SCIENTIFIC)
      .genus("Acajnonavirus")
      .specificEpithet("acj9")
      .rank(Rank.SPECIES)
      .code(NomCode.VIRUS);
    verify(nb.build());
    verify(nb.genus("Ahphunavirus").specificEpithet("yong1").build());
    // other parsed name rules still apply
    verify(nb.specificEpithet("Yong1").build(), Issue.UPPERCASE_EPITHET);
    // the same names under another code are flagged
    verify(nb.specificEpithet("yong1").code(NomCode.ZOOLOGICAL).build(), Issue.MISSING_AUTHORSHIP, Issue.UNUSUAL_NAME_CHARACTERS);

    nb = Name.newBuilder()
      .type(NameType.SCIENTIFIC)
      .uninomial("Adnaviria")
      .rank(Rank.REALM)
      .code(NomCode.VIRUS);
    verify(nb.build());
  }

  private static void assertNoMissingAuthorship(Name n) {
    VerbatimRecord v = new VerbatimRecord();
    NameValidator.flagIssues(n, n.getType(), v);
    assertFalse(v.contains(Issue.MISSING_AUTHORSHIP));
  }
}
