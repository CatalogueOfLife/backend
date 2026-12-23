package life.catalogue.matching.authorship;

import life.catalogue.api.model.Name;
import life.catalogue.common.io.Resources;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.matching.Equality;
import life.catalogue.matching.authorship.AuthorshipComparison.Reason;
import life.catalogue.parser.NameParser;

import org.gbif.nameparser.api.Authorship;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.ParsedAuthorship;

import java.util.List;
import java.util.stream.Collectors;

import org.junit.Test;

import com.google.common.base.Strings;
import com.google.common.collect.Lists;

import static org.junit.Assert.*;

public class AuthorComparatorTest {
  AuthorComparator comp = new AuthorComparator(AuthorshipNormalizer.INSTANCE);
  
  public static Authorship parse(String x) {
    return NameParser.PARSER.parseAuthorship(x).orElse(new ParsedAuthorship()).getCombinationAuthorship();
  }
  
  public static Authorship parse(String x, String year) throws InterruptedException {
    if (year != null) {
      x = Strings.nullToEmpty(x) + " " + year;
    }
    return parse(x);
  }
  
  @Test
  public void testCompareName() throws Exception {
    var p1 = new Name();
    var p2 = new Name();

    assertEquals(Equality.UNKNOWN, comp.compare(p1, p2));
    
    p1.getCombinationAuthorship().setAuthors(Lists.newArrayList("L."));
    assertEquals(Equality.UNKNOWN, comp.compare(p1, p2));
    
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Linne"));
    ;
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p1.getCombinationAuthorship().setAuthors(Lists.newArrayList("Linné"));
    ;
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p1.getCombinationAuthorship().setYear("1847");
    p2.getCombinationAuthorship().setYear("1877");
    assertEquals(Equality.DIFFERENT, comp.compare(p1, p2));
    
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Carl von Linne"));
    ;
    assertEquals(Equality.DIFFERENT, comp.compare(p1, p2));
    
    p2.getCombinationAuthorship().setYear("184?");
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    
    p1 = new Name();
    p1.getCombinationAuthorship().setAuthors(Lists.newArrayList("Reich."));

    p2 = new Name();
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList(""));
    assertEquals(Equality.UNKNOWN, comp.compare(p1, p2));
    
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Reichen."));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Reichenbrg."));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Reichenberger"));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Müller"));
    assertEquals(Equality.DIFFERENT, comp.compare(p1, p2));
    
    p2.setCombinationAuthorship(parse("Jenkins, Marx & Kluse"));
    assertEquals(Equality.DIFFERENT, comp.compare(p1, p2));
    
    p1.getCombinationAuthorship().setAuthors(Lists.newArrayList("Mill."));
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("L."));
    assertEquals(Equality.DIFFERENT, comp.compare(p1, p2));

    p1.setCombinationAuthorship(Authorship.yearAuthors("1933","Mortensen"));
    p2.setCombinationAuthorship(Authorship.yearAuthors("1924","Meixner"));
    assertEquals(Equality.DIFFERENT, comp.compare(p1, p2));


    p1 = new Name();
    p1.setCombinationAuthorship(Authorship.yearAuthors("1776", "O.F. Müller"));

    p2 = new Name();
    p2.setCombinationAuthorship(Authorship.yearAuthors("1785", "Müller O.F."));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
  }

  /**
   * https://github.com/CatalogueOfLife/data/issues/1340#issuecomment-3583782645
   */
  @Test
  public void testGeoffrey() throws Exception {
    Name p1 = new Name();
    Name p2 = new Name();

    p1.setCombinationAuthorship(parse("Geoffroy"));
    p2.setCombinationAuthorship(parse("É. Geoffroy Saint-Hilaire"));

    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
  }

  /**
   * Ignore the sanctioning author
   */
  @Test
  public void testCompareSanctioning() throws Exception {
    Name p1 = new Name();
    Name p2 = new Name();
    
    p1.setCombinationAuthorship(parse("Fr. : Fr."));
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Fr."));
    
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p2.setCombinationAuthorship(parse("Fr. : Pers."));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p1.getBasionymAuthorship().setAuthors(Lists.newArrayList("Mill."));
    p2.setBasionymAuthorship(parse("Mill. : Pers."));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
  }

  /**
   * Ignore the ex author and allow for swapped authors as ex is used differently in zoology and botany
   */
  @Test
  public void compareEx() throws Exception {
    Name p1 = new Name();
    Name p2 = new Name();

    p1.setCombinationAuthorship(parse("Döring ex Miller"));
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Miller"));

    assertEquals(Equality.EQUAL, comp.compare(p1, p2));

    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Döring"));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
  }

  /**
   * X in Y: the name is X's, published in a work of Y, and cited either way. The year still has to agree.
   * See https://github.com/CatalogueOfLife/backend/issues/1652
   */
  @Test
  public void compareIn() throws Exception {
    assertTrue(parse("Natterer in Kuhl, 1817").hasInAuthors());
    assertAuth("Natterer in Kuhl, 1817", Equality.EQUAL, "Kuhl, 1817");
    assertAuth("Natterer in Kuhl, 1817", Equality.EQUAL, "Natterer, 1817");
    assertAuth("Kuhl, 1817", Equality.EQUAL, "Natterer in Kuhl, 1817");
    assertAuth("Natterer in Kuhl", Equality.EQUAL, "Kuhl");
    assertAuth("Boucher ex DC. in Lam. & DC.", Equality.EQUAL, "Lam.");
    // the year still has to agree, within a year when only the work tells: Kuhl may have named another bus later on
    assertAuth("Natterer in Kuhl, 1817", Equality.DIFFERENT, "Kuhl, 1850");
    assertAuth("Natterer in Kuhl, 1817", Equality.DIFFERENT, "Kuhl, 1822");
    assertAuth("Natterer in Kuhl, 1817", Equality.EQUAL, "Kuhl, 1818");
    assertAuth("Natterer in Kuhl, 1817", Equality.EQUAL, "Natterer, 1822");
    assertAuth("Natterer in Kuhl, 1817", Equality.DIFFERENT, "Smith, 1817");
    // names published in the same work are told apart by their own authors
    assertAuth("Natterer in Kuhl, 1817", Equality.EQUAL, "Natterer in Kuhl, 1817");
    assertAuth("Natterer in Kuhl, 1817", Equality.DIFFERENT, "Smith in Kuhl, 1817");
    // in the basionym authorship
    assertAuth(null, null, "Natterer in Kuhl", "1817", Equality.EQUAL, null, null, "Kuhl", "1817");
    // strict and authors first comparisons too
    assertAuthStrict("Natterer in Kuhl", "1817", true, "Kuhl", "1817", NomCode.ZOOLOGICAL);
    assertAuthStrict("Natterer in Kuhl", "1817", false, "Smith", "1817", NomCode.ZOOLOGICAL);
    assertEquals(Equality.EQUAL, comp.compareAuthorsFirst(parse("Natterer in Kuhl, 1817"), parse("Kuhl, 1817")));
  }

  /**
   * Et al should match to a more extensive list of authors.
   */
  @Test
  public void compareEtAl() throws Exception {
    Name p1 = new Name();
    Name p2 = new Name();

    p1.setCombinationAuthorship(Authorship.yearAuthors("1978", "Young", "Dye", "Wilkie"));
    p2.setCombinationAuthorship(Authorship.yearAuthors("1978", "Young"));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));

    p2.setCombinationAuthorship(Authorship.yearAuthors("1978", "Young", "Dye"));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));

    p2.setCombinationAuthorship(Authorship.yearAuthors("1978", "Young", "et al."));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));

    // without the year
    p1.setCombinationAuthorship(Authorship.authors("Young", "Dye", "Wilkie"));
    p2.setCombinationAuthorship(Authorship.authors("Young"));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));

    p2.setCombinationAuthorship(Authorship.authors("Young", "Dye"));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));

    p2.setCombinationAuthorship(Authorship.authors("Young", "et al."));
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
  }

  @Test
  public void testCompareOptYear() throws Exception {
    assertAuth("Pallas, 1771", Equality.DIFFERENT, "Pimbus, 1771");
    assertAuth("Pallas, 1771", Equality.EQUAL, "1771");
    assertAuth("Pallas, 1771", Equality.EQUAL, "Pallas");
    assertAuth("Pallas, 1771", Equality.DIFFERENT, "1778");
    assertAuth("Pallas", Equality.UNKNOWN, "1771");
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1557
   */
  @Test
  public void vonMueller() throws Exception {
    assertAuth("F.Muell.", Equality.EQUAL, "F. V. Mueller");
    assertAuth("F.Muell.", Equality.EQUAL, "F.v.Muell.");
    assertAuth("F.Muell.", Equality.EQUAL, "F. von Mueller");
    assertAuth("F.Muell.", Equality.EQUAL, "Ferdinand von Mueller");
    assertAuth("F.Muell.", Equality.DIFFERENT, "J.Müll.");
  }

  @Test
  public void vonBaldenstein() throws Exception {
    assertAuth("Conrad von Baldenstein, 1827", Equality.EQUAL, "Conrad von Baldenstein, 1827");
    assertAuth("Conrad von Baldenstein, 1827", Equality.EQUAL, "Conrad von Baldenstein, 1828");
    assertAuth("Conrad von Baldenstein, 1827", Equality.EQUAL, "Conrad von Baldenstein, 1837");
    assertAuth("Conrad von Baldenstein, 1827", Equality.EQUAL, "C. v. Baldenstein, 1824");
    assertAuth("Conrad von Baldenstein, 1827", Equality.EQUAL, "C. Baldenstein, 1828");
    assertAuth("Conrad von Baldenstein, 1827", Equality.EQUAL, "C. Baldenstein, 1838");
    assertAuth("Conrad von Baldenstein, 1827", Equality.EQUAL, "Baldenstein, 1827");
    assertAuth("Conrad von Baldenstein, 1827", Equality.EQUAL, "Baldenstone, 1827");

    assertAuth("Conrad von Baldenstein, 1827", Equality.DIFFERENT, "Baldenstone, 1838");
    assertAuth("Conrad von Baldenstein, 1827", Equality.DIFFERENT, "Conrad von Buddenbrocks, 1827");
    assertAuth("Conrad von Baldenstein, 1827", Equality.DIFFERENT, "Buddenbrocks, 1827");
  }

  @Test
  public void ex() throws Exception {
    assertAuth("Rollison ex Gordon", Equality.EQUAL, "Rollisson ex Godr.");
  }

  @Test
  public void compareInternal() throws Exception {
    // the internal compare method assumes an already normalised single author!
    assertAuth(
      new AuthorshipNormalizer.Author("novicki", null, "novicki", null),
      Equality.EQUAL,
      new AuthorshipNormalizer.Author("novicki", null, "novicki", null)
    );
    assertAuth(
      new AuthorshipNormalizer.Author("novicki", null, "novicki", null),
      Equality.EQUAL,
      new AuthorshipNormalizer.Author("nowicki", null, "nowicki", null)
    );
    assertAuth(
      new AuthorshipNormalizer.Author("novicki", "a", "novicki", null),
      Equality.EQUAL,
      new AuthorshipNormalizer.Author("nowicki", "a", "nowicki", null)
    );
    assertAuth(
      new AuthorshipNormalizer.Author("novicki", "k.", "novicki", null),
      Equality.DIFFERENT,
      new AuthorshipNormalizer.Author("nowicki", "a.", "nowicki", null)
    );
    assertAuth(
      new AuthorshipNormalizer.Author("novicki", null, "novicki", null),
      Equality.DIFFERENT,
      new AuthorshipNormalizer.Author("nowicki", null, "nowicki", "f.")
    );
    assertAuth(
      new AuthorshipNormalizer.Author("novicki", null, "novicki", null),
      Equality.DIFFERENT,
      new AuthorshipNormalizer.Author("nowa", null, "nowa", null)
    );
    assertAuth(
      new AuthorshipNormalizer.Author("hirats", null, "hirats", null),
      Equality.DIFFERENT,
      new AuthorshipNormalizer.Author("hirats", null, "hirats", "f.")
    );
    assertAuth(
      new AuthorshipNormalizer.Author("jones", "f.r.", "jones", "bis"),
      Equality.DIFFERENT,
      new AuthorshipNormalizer.Author("jones", "f.r.", "jones", "ter")
    );
    assertAuth(
      new AuthorshipNormalizer.Author("jones", "f.r.", "jones", "bis"),
      Equality.DIFFERENT,
      new AuthorshipNormalizer.Author("jones", "f.r.", "jones", null)
    );
  }

  @Test
  public void compareAuthorFile() throws Exception {
    final AuthorComparator comp = new AuthorComparator(AuthorshipNormalizer.INSTANCE);

    int equal = 0;
    System.out.println("Read and parse all authors");
    List<Authorship> authors = Resources.lines("authors.txt")
      .map(AuthorComparatorTest::parse)
      .collect(Collectors.toList());
    System.out.println("Parsed "+authors.size()+" authors");

    for (var a1 : authors) {
      for (var a2 : authors) {
        if (!a1.equals(a2)) {
          var cp = comp.compare(a1, a2);
          if (cp == Equality.EQUAL) {
            equal++;
            System.out.println("EQUAL: "+a1 + " VS " + a2);
          }
        }
      }
    }
    System.out.println("\nTOTAL EQUAL authors: " + equal);
    // headroom for the Wikidata-enriched author map (~60k entries); enriched value is ~1200 vs ~1188 on the base map
    assertTrue(equal < 1300);
  }

  @Test
  public void testCompare() throws Exception {
    // https://github.com/CatalogueOfLife/xcol/issues/113
    assertAuth("Novicki", "1936", Equality.EQUAL, "Nowicki", "1936");
    assertAuth("Novicki", "1936", Equality.EQUAL, "Noviçki", "1936");

    // https://github.com/gbif/checklistbank/issues/196
    assertAuth("Quél.", null, Equality.EQUAL, "Quel.", null);

    assertAuth("Debreczy & I. Rácz", null, Equality.EQUAL, "Rácz", null);
    assertAuth("DC. ex Lam. et DC.", null, Equality.EQUAL, "DC.", null);
    
    assertAuth(null, null, Equality.UNKNOWN, null, null);
    assertAuth("", "  ", Equality.UNKNOWN, " ", "   ");
    assertAuth("L.", null, Equality.UNKNOWN, null, null);
    
    assertAuth("Bluff & Fingerh.", null, Equality.DIFFERENT, "Lindl.", null);
    assertAuth("Lindl.", null, Equality.EQUAL, "Lindl.", null);
    
    assertAuth(null, "1978", Equality.DIFFERENT, null, "1934");
    assertAuth(null, "1978", Equality.EQUAL, null, "1978");
    
    assertAuth("H. Christ", null, Equality.DIFFERENT, "C. Chr.", null);
    assertAuth("Reichenbach", "1837", Equality.EQUAL, "Abasicarpon Andrz. ex Rchb.", null);
    
    assertAuth("Torr et Gray", null, Equality.EQUAL, "Torr. & A.Gray", null);
    assertAuth("A.Murr", "1863", Equality.EQUAL, "A.Murray", null);
    assertAuth("Maxim.", null, Equality.EQUAL, "Max.", null);
    
    assertAuth("A.Murr", "1863", Equality.EQUAL, "A. Murray", null);
    assertAuth("A.Murr", "1863", Equality.EQUAL, "A.Murray", null);
    assertAuth("A.Murr", "1863", Equality.EQUAL, "A. Murr.", null);
    assertAuth("A.Murr", "1863", Equality.DIFFERENT, "B. Murr.", null);
    
    assertAuth("Debreczy & I. Rácz", null, Equality.EQUAL, "Rácz", null);
    assertAuth("Debreczy & I. Rácz", null, Equality.EQUAL, "Debreczy", null);
    
    assertAuth("White, Herbert & Harvey", null, Equality.EQUAL, "A.J. White, Herbert et P.J. Harvey", null);
    assertAuth("A.J.White", null, Equality.EQUAL, "A.J. White, Herbert et P.J. Harvey", null);
    assertAuth("Harvey", null, Equality.EQUAL, "A.J. White, Herbert et P.J. Harvey", null);
    
    assertAuth("R.H.Roberts", null, Equality.DIFFERENT, "R.J.Roberts", null);
    assertAuth("V.J.Chapm.", null, Equality.DIFFERENT, "F.R.Chapm.", null);
    assertAuth("V.J.Chapm.", null, Equality.DIFFERENT, "F.Chapm.", null);
    assertAuth("Chapm.", null, Equality.EQUAL, "F.R.Chapm.", null);
    assertAuth("Chapm.", null, Equality.EQUAL, "A.W.Chapm.", null);
    
    assertAuth("Brot. ex Willk. & Lange", null, Equality.DIFFERENT, "L.", null);
    
    assertAuth("Brugg.", null, Equality.EQUAL, "Brug.", null);
    assertAuth("A.Bruggen.", null, Equality.EQUAL, "Brug.", null);
    assertAuth("Brug.", null, Equality.EQUAL, "Pascal Bruggeman", null);
    
    assertAuth("Presl ex DC.", null, Equality.EQUAL, "C. Presl ex de Candolle", null);
    
    // https://github.com/gbif/checklistbank/issues/7
    assertAuth("G. Don f.", null, Equality.EQUAL, "G. Don fil.", null);
    assertAuth("Don f.", null, Equality.EQUAL, "Don fil.", null);
    assertAuth("F.K. Schimp. et Spenn.", null, Equality.EQUAL, "K.F. Schimp. et Spenn.", null);
    assertAuth("J.A. Weinm.", null, Equality.EQUAL, "Weinm.", null);
    assertAuth("DC. ex Lam. et DC.", null, Equality.EQUAL, "DC.", null);
    
    assertAuth("Koch", null, Equality.EQUAL, "Johann Friedrich Wilhelm Koch", null);
    assertAuth("Koch", null, Equality.EQUAL, "J F W Koch", null);
    assertAuth("Koch", null, Equality.EQUAL, "H Koch", null);
    
    assertAuth("L.f", null, Equality.EQUAL, "Linnaeus filius", null);
    assertAuth("L. f", null, Equality.EQUAL, "Linnaeus filius", null);
    assertAuth("L.fil.", null, Equality.EQUAL, "Linnaeus filius", null);
    
    assertAuth("Schultz-Bip", null, Equality.EQUAL, "Sch.Bip.", null);
    
    assertAuth("Bruand", "1850", Equality.EQUAL, "Bruand", "1850");
    assertAuth("Bruand", "1850", Equality.EQUAL, "Bruand", "1851");
    assertAuth("Bruand", "1850", Equality.DIFFERENT, null, "1998");
    assertAuth("Bruand", "1850", Equality.EQUAL, null, "1850");
    assertAuth("Bruand", "1850", Equality.EQUAL, "Bruand", null);
    
    // https://github.com/gbif/checklistbank/issues/2
    assertAuth("L. f.", null, Equality.EQUAL, "L.fil.", null);
    assertAuth("L.", null, Equality.DIFFERENT, "L.fil.", null);
    assertAuth("L. Bolus", null, Equality.EQUAL, "L. Bol.", null);

    // examples from https://www.indexfungorum.org/Names/AuthorsOfFungalNamesPreface.htm
    assertAuth("F.R. Jones", null, Equality.DIFFERENT, "F.R. Jones bis", null);
    assertAuth("F.R. Jones", null, Equality.EQUAL, "Fred Revel Jones", null);
    assertAuth("Hirats.", null, Equality.DIFFERENT, "Hirats. f.", null);

    assertAuth("A.M.C. Duméril", null, Equality.EQUAL, "A.Duméril", null);
    assertAuth("A.M.C. Duméril", null, Equality.DIFFERENT, "A.H.A. Duméril", null);

    assertAuth("Reichenbach", "1837", Equality.EQUAL, "Abasicarpon Andrz. ex Rchb.", null);
    assertAuth("Reichenbach", null, Equality.EQUAL, "Abasicarpon Andrz. ex Rchb.", null);
    assertAuth("Reichenbach", "1837", Equality.EQUAL, "Abasicarpon Andrz. ex Rchb.", "1837");
    // ex author swapping in regular mode
    assertAuth("Reichenbach", "1837", Equality.EQUAL, "Rchb. ex Andrz.", "1837");
    assertAuth("Endlicher", "1837", Equality.EQUAL, "Endl.", null);
  }
  
  @Test
  public void testCompareStrict() throws Exception {
    assertFalse(comp.compareStrict(null, null, null, 0));
    assertFalse(comp.compareStrict(new Authorship(), new Authorship(), null, 0));
    assertFalse(comp.compareStrict(null, new Authorship(), null, 0));
    
    assertAuthStrict("", "  ", false, " ", "   ");
    assertAuthStrict("L.", null, false, null, null);
    
    assertAuthStrict("Bluff & Fingerh.", null, false, "Lindl.", null);
    assertAuthStrict("Lindl.", null, true, "Lindl.", null);
    
    assertAuthStrict(null, "1978", false, null, "1934");
    assertAuthStrict(null, "1978", false, null, "1978");
    
    assertAuthStrict("H. Christ", null, false, "C. Chr.", null);
    assertAuthStrict("Reichenbach", "1837", true, "Abasicarpon Andrz. ex Rchb.", null);
    assertAuthStrict("Reichenbach", null, true, "Abasicarpon Andrz. ex Rchb.", null);
    assertAuthStrict("Reichenbach", "1837", true, "Abasicarpon Andrz. ex Rchb.", "1837");
    // no ex author swapping in scrict mode !!!
    assertAuthStrict("Reichenbach", "1837", false, "Rchb. ex Andrz.", "1837");
    assertAuthStrict("Reichenbach", "1837", false, "Rchb. ex Andrz.", "1837", NomCode.BOTANICAL);
    // "Rchb." is only a known abbreviation in the botanical author map (Reichenbach was a botanist), not the zoological one,
    // so a zoologically coded comparison must no longer expand it to "Reichenbach" - it now correctly returns false since
    // AuthorComparator.compareAuthorteam forwards NomCode into the lookup instead of always resolving via the botanical map.
    assertAuthStrict("Reichenbach", "1837", false, "Rchb. ex Andrz.", "1837", NomCode.ZOOLOGICAL);

    assertAuthStrict("Torr et Gray", null, true, "Torr. & A.Gray", null);
    
    assertAuthStrict("Boed.", null, true, "Boed.", null);
    assertAuthStrict("Boed.", null, false, "F.Boos", null);
    assertAuthStrict("Boed.", null, false, "Boott", null);
    assertAuthStrict("Boed.", null, false, "F.Bolus", null);
    assertAuthStrict("Boed.", null, false, "Borchs.", null);
    
    assertAuthStrict("Hett.", null, false, "Scheffers", null);
    assertAuthStrict("Hett.", null, false, "Schew.", null);
    assertAuthStrict("Hett.", null, false, "Schemmann", null);
    assertAuthStrict("Hett.", null, false, "W.Mast.", null);
    assertAuthStrict("Hett.", null, false, "Kirschst.", null);
    
    
    /**
     * http://dev.gbif.org/issues/browse/POR-398
     */
    assertAuthStrict("Ridgway", "1893", true, "Ridgway", "1893");
    assertAuthStrict("K. Koch", null, true, "K. Koch", null);
    assertAuthStrict("K.Koch", null, true, "K. Koch", null);
    assertAuthStrict("A. Nelson", null, true, "A Nélson", null);
    assertAuthStrict("Colla", null, true, "Bertero ex Colla", null);
    assertAuthStrict("Taczanowski & Berlepsch", "1885", true, "Berlepsch & Taczanowski", "188?");
    
    assertAuthStrict("Oberholser", "1917", false, "Oberholser", "1919");
    assertAuthStrict("Gould", "1860", false, "Gould", "1862");
    assertAuthStrict("Gould", "1860", false, "Gould", "1863");
    assertAuthStrict("A. Nelson", null, false, "E.E. Nelson", null);
    
    assertAuthStrict("Koch", "1897", false, "K. Koch", null);
    assertAuthStrict("Koch", null, false, "K. Koch", null);
    assertAuthStrict("J Koch", null, true, "Koch", null);
    assertAuthStrict("Koch", null, true, "Johann Friedrich Wilhelm Koch", null);
    assertAuthStrict("Koch", null, true, "J F W Koch", null);
    assertAuthStrict("Koch.", null, false, "H Koch", null);
    
    assertAuthStrict("Taczanowski & Berlepsch", "1885", false, "Berlepsch & Taczanowski", "1883");
    assertAuthStrict("Taczanowski & Berlepsch", "1885", true, "Berlepsch & Taczanowski", "1885");
    
    assertAuthStrict("Chapm.", null, false, "F.R.Chapm.", null);
    assertAuthStrict("Chapm.", null, true, "A.W.Chapm.", null);
    
    assertAuthStrict("Brugg.", null, true, "Brug.", null);
    assertAuthStrict("A.Bruggen.", null, false, "Brug.", null);
    assertAuthStrict("Brug.", null, true, "Pascal Bruggeman", null);

    assertAuthStrict("Endlicher", "1837", true, "Endl.", null);
  }
  
  @Test
  public void testEqualsWithBasionym() throws Exception {
    assertAuth("Maxim.", null, "Trautv. ex Maxim.", null, Equality.EQUAL, "Maxim.", null, null, null);
    assertAuth("Maxim.", null, "Trautv. ex Karl Johann Maximowicz", null, Equality.EQUAL, "Max.", null, null, null);
    assertAuth("Maxim.", null, null, null, Equality.EQUAL, "Karl Johann Maximowicz", null, null, null);
    
    assertAuth("Bluff & Fingerh.", null, "L.", null, Equality.DIFFERENT, "Mill.", "1768", null, null);
    assertAuth("Mill.", null, "L.", null, Equality.EQUAL, "Mill.", "1768", null, null);
    
    assertAuth("Debreczy & I. Rácz", null, null, null, Equality.EQUAL, "Debreczy & Rácz", null, null, null);
    // the basionym author of the other cited alone is only probably equal, merges keep these apart, see #1660
    assertAuth("Debreczy & I.Rácz", null, null, null, Equality.PROBABLY_EQUAL, "Silba", null, "Debreczy & I.Rácz", null);
    assertAuth("Debreczy & I.Rácz", null, null, null, Equality.DIFFERENT, "Silba", null, "Farjon", null);
    
    assertAuth(null, null, "Pauly", "1986", Equality.EQUAL, null, null, "Pauly", "1986");
    assertAuth(null, null, "Moure", "1956", Equality.DIFFERENT, null, null, "Pauly", "1986");
    // missing brackets is a common error so make this a positive comparison!
    assertAuth("Pauly", "1986", null, null, Equality.EQUAL, null, null, "Pauly", "1986");
    
    // two different original authors, one cited with and one without brackets
    assertAuth("Erichson", "1847", null, null, Equality.PROBABLY_DIFFERENT, null, null, "Linnaeus", "1758");

    // missing brackets - do we want this to compare as equal???
    assertAuth("Linnaeus", null, null, null, Equality.EQUAL, null, null, "L.", null);
  }

  /**
   * The cases of comparing authorships cited in different roles, with and without brackets, all with real examples
   * from COL releases, numbered as in the case table of docs/2026-11-10-author-brackets.md, every example of the
   * table included. The rules do not depend on the nomenclatural code.
   */
  @Test
  public void bracketsAndRoles() throws Exception {
    // 1 one side without author: nothing to compare
    assertReason(null, Equality.UNKNOWN, Reason.MISSING, "J.St.-Hil.");
    assertReason("Mill.", Equality.UNKNOWN, Reason.MISSING, null);

    // 2 both without brackets: compared as they are
    assertReason("Marti, 1940", Equality.EQUAL, Reason.SAME_AUTHOR, "Marty, 1940");
    assertReason("Dyar, 1880", Equality.DIFFERENT, Reason.DIFFERENT_YEAR, "Dyar, 1902");
    assertReason("Natterer in Kuhl, 1817", Equality.EQUAL, Reason.PUBLISHED_IN, "Kuhl, 1817");

    // 3 both only bracketed: compared as they are
    assertReason("(Thiele, 1909)", Equality.EQUAL, Reason.SAME_AUTHOR, "(Thiele, 1910)");
    assertReason("(Moure, 1986)", Equality.DIFFERENT, Reason.DIFFERENT_AUTHOR, "(Pauly, 1986)");
    // when years and authors differ, the author is the reason
    assertReason("(Moure, 1956)", Equality.DIFFERENT, Reason.DIFFERENT_AUTHOR, "(Pauly, 1986)");

    // 4 both with brackets and combination author: the combination author decides, whatever the basionym author
    assertReason("(Kunth) Desv.", Equality.EQUAL, Reason.SAME_AUTHOR, "(Humb. & Bonpl.) Desv.");

    // 5 only bracketed against a full authorship: the basionym authors are compared
    assertReason("(Olsson, 1869)", Equality.EQUAL, Reason.SAME_AUTHOR, "(Olsson, 1869) Stunkard, 1962");

    // 6a without brackets = the other's combination author: the basionym author left out
    assertReason("Suksd.", Equality.EQUAL, Reason.BASIONYM_OMITTED, "(G.S.Torr.) Suksd.");

    // 6b without brackets = the other's bracketed author, next to a combination author: only probably equal.
    // Both names often exist, an original name and a later transfer of a basionym of the same author from another
    // genus. Merges keep them apart, see #1660
    assertReason("L.", Equality.PROBABLY_EQUAL, Reason.BASIONYM_AUTHOR_CITED, "(L.) Mill.");
    assertReason("Kirby, 1837", Equality.PROBABLY_EQUAL, Reason.BASIONYM_AUTHOR_CITED, "(Kirby, 1837) LeConte");
    assertReason("Kirby, 1837", Equality.PROBABLY_EQUAL, Reason.BASIONYM_AUTHOR_CITED, "(Kirby, 1837) LeConte, 1850");
    assertReason("Baker", Equality.PROBABLY_EQUAL, Reason.BASIONYM_AUTHOR_CITED, "(Baker) Mez");

    // 6c matching neither the combination nor the basionym author
    assertReason("Mill.", Equality.DIFFERENT, Reason.DIFFERENT_AUTHOR, "(L.) DC.");
    assertReason("DC.", Equality.DIFFERENT, Reason.DIFFERENT_AUTHOR, "(L.) Mill.");

    // an author without brackets is the original author, so against an only bracketed one it is ...
    // 7a ... the same author: brackets added or lost
    assertReason("Pascoe, 1864", Equality.EQUAL, Reason.BRACKETS, "(Pascoe, 1859)");
    assertReason("1840", Equality.EQUAL, Reason.BRACKETS, "(Kirby, 1840)");
    // 7b ... the same author with years more than 11 apart: probably different
    assertReason("Kennel, 1879", Equality.PROBABLY_DIFFERENT, Reason.DIFFERENT_YEAR, "(Kennel, 1899)");
    // a year alone is told apart by the year only, close or not, with brackets or without
    assertReason("1837", Equality.PROBABLY_DIFFERENT, Reason.DIFFERENT_YEAR, "(Kirby, 1840)");
    assertReason("1837", Equality.DIFFERENT, Reason.DIFFERENT_YEAR, "Kirby, 1840");
    // 7c ... a different author: probably different
    assertReason("Gemminger & Harold, 1873", Equality.PROBABLY_DIFFERENT, Reason.DIFFERENT_AUTHOR, "(Bates, 1864)");
    assertReason("Matsumura, 1925", Equality.PROBABLY_DIFFERENT, Reason.DIFFERENT_AUTHOR, "(Linnaeus, 1758)");
    assertReason("Harrington, 1899", Equality.PROBABLY_DIFFERENT, Reason.DIFFERENT_AUTHOR, "(Kirby, 1837)");

    // 8 notes inside the authorship: the parser moves them out, the rest is compared as above.
    // A misapplication note leaves no author at all: Cicer songaricum auct. non (DC.) Bunge
    assertReason("auct. non (DC.) Bunge", Equality.UNKNOWN, Reason.MISSING, "Jaub. & Spach");
    // the note keeps the basionym author only, a different original author: Cicada annulata
    assertReason("(Hagen, 1856) non Brullé, 1832", Equality.PROBABLY_DIFFERENT, Reason.DIFFERENT_AUTHOR, "Germar, 1830");
    // a nomenclatural status: Abax brunnipes
    assertReason("Letzner, 1852 unavailable name", Equality.EQUAL, Reason.SAME_AUTHOR, "Letzner, 1852");
  }

  @Test
  public void probablyDifferentIsNoDifferenceForMatching() {
    // callers checking for DIFFERENT, like the usage matcher, keep reading it as unknown
    var eq = comp.compare(name("Harrington, 1899"), name("(Kirby, 1837)"));
    assertEquals(Equality.PROBABLY_DIFFERENT, eq);
    assertNotEquals(Equality.DIFFERENT, eq);
    assertTrue(eq.isDifferent());
    assertEquals(Equality.DIFFERENT, Equality.PROBABLY_DIFFERENT.and(Equality.DIFFERENT));
    assertEquals(Equality.PROBABLY_DIFFERENT, Equality.EQUAL.and(Equality.PROBABLY_DIFFERENT));
    assertEquals(Equality.PROBABLY_DIFFERENT, Equality.UNKNOWN.and(Equality.PROBABLY_DIFFERENT));
  }

  private static Name name(String authorship) {
    Name n = new Name();
    if (authorship != null) {
      NameParser.PARSER.parseAuthorship(authorship).ifPresent(a -> {
        n.setCombinationAuthorship(a.getCombinationAuthorship());
        n.setBasionymAuthorship(a.getBasionymAuthorship());
      });
    }
    return n;
  }

  private void assertReason(String a1, Equality eq, Reason reason, String a2) {
    var c = comp.compareWithReason(name(a1), name(a2));
    assertEquals(a1 + " vs " + a2, new AuthorshipComparison(eq, reason), c);
    // symmetric
    assertEquals(a2 + " vs " + a1, c, comp.compareWithReason(name(a2), name(a1)));
  }
  
  @Test
  public void testEqualsSubstring() throws Exception {
    Name p1 = new Name();
    Name p2 = new Name();
    
    p1.getCombinationAuthorship().setAuthors(Lists.newArrayList("L."));
    ;
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Linne"));
    ;
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Lin."));
    ;
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p1.getCombinationAuthorship().setAuthors(Lists.newArrayList("DC."));
    ;
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("De Candolle"));
    ;
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p1.getCombinationAuthorship().setAuthors(Lists.newArrayList("Miller"));
    ;
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Mill."));
    ;
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p1.getCombinationAuthorship().setAuthors(Lists.newArrayList("Hern."));
    ;
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Hernandez"));
    ;
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p1.setCombinationAuthorship(parse("Robertson, T., Miller, P. et Jameson, R. J."));
    ;
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Miller"));
    ;
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p1.setCombinationAuthorship(parse("T. Robertson, P. Miller & R.J. Jameson"));
    ;
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Miller"));
    ;
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Mülles"));
    ;
    assertEquals(Equality.DIFFERENT, comp.compare(p1, p2));
  }
  
  
  @Test
  public void testBlattariaAuthors() throws Exception {
    Name p1 = new Name();
    p1.getCombinationAuthorship().setAuthors(Lists.newArrayList("P. Miller"));
    ;
    p1.getCombinationAuthorship().setYear("1754");
    
    Name p2 = new Name();
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("O. Kuntze"));
    ;
    p2.getCombinationAuthorship().setYear("1891");
    
    Name p3 = new Name();
    p3.getCombinationAuthorship().setAuthors(Lists.newArrayList("Voet, ?"));
    ;
    p3.getCombinationAuthorship().setYear("1806");
    
    Name p4 = new Name();
    p4.getCombinationAuthorship().setAuthors(Lists.newArrayList("Weyenbergh"));
    ;
    p4.getCombinationAuthorship().setYear("1874");
    
    List<Name> names = Lists.newArrayList(p1, p2, p3, p4);
    for (Name p : names) {
      if (!p1.equals(p)) {
        assertEquals(Equality.DIFFERENT, comp.compare(p1, p));
      }
      if (!p2.equals(p)) {
        assertEquals(Equality.DIFFERENT, comp.compare(p2, p));
      }
      if (!p3.equals(p)) {
        assertEquals(Equality.DIFFERENT, comp.compare(p3, p));
      }
      if (!p4.equals(p)) {
        assertEquals(Equality.DIFFERENT, comp.compare(p4, p));
      }
    }
  }
  
  @Test
  public void testUnparsedAuthors() throws Exception {
    Name p3 = new Name();
    p3.setScientificName("Blattaria Voet, ?, 1806");
    p3.setGenus("Blattaria");
    
    Name p4 = new Name();
    p4.setScientificName("Blattaria Weyenbergh, 1874");
    p4.setGenus("Blattaria");
    
    assertEquals(Equality.UNKNOWN, comp.compare(p3, p4));
  }
  
  @Test
  public void testAlikeAuthors() throws Exception {
    Name p1 = new Name();
    p1.getCombinationAuthorship().setAuthors(Lists.newArrayList("Voet"));
    ;
    
    Name p2 = new Name();
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Weyenbergh"));
    ;
    
    assertEquals(Equality.DIFFERENT, comp.compare(p1, p2));
    
    p2 = new Name();
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Voetington"));
    ;
    
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    
    p2 = new Name();
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Vellington"));
    ;
    
    assertEquals(Equality.DIFFERENT, comp.compare(p1, p2));
  }
  
  /**
   * see http://dev.gbif.org/issues/browse/PF-2445
   */
  @Test
  public void testTransliterations() throws Exception {
    Name p1 = new Name();
    p1.getCombinationAuthorship().setAuthors(Lists.newArrayList("Müller"));
    ;
    
    Name p2 = new Name();
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Muller"));
    ;
    
    Name p3 = new Name();
    p3.getCombinationAuthorship().setAuthors(Lists.newArrayList("Mueller"));
    ;
    
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    assertEquals(Equality.EQUAL, comp.compare(p1, p3));
    assertEquals(Equality.EQUAL, comp.compare(p2, p3));
    
    
    p1.getCombinationAuthorship().setAuthors(Lists.newArrayList("Müll."));
    ;
    p2.getCombinationAuthorship().setAuthors(Lists.newArrayList("Mull"));
    ;
    p3.getCombinationAuthorship().setAuthors(Lists.newArrayList("Muell"));
    ;
    
    assertEquals(Equality.EQUAL, comp.compare(p1, p2));
    assertEquals(Equality.EQUAL, comp.compare(p1, p3));
    assertEquals(Equality.EQUAL, comp.compare(p2, p3));
  }

  /**
   * Two authors with the same full name are equal, whatever their surname or initials parse to
   */
  @Test
  public void sameFullname() {
    for (String a : List.of("l", "dc", "j b smith", "smith f", "bory de saint vincent", "o kuntze")) {
      var a1 = new AuthorshipNormalizer.Author(a);
      var a2 = new AuthorshipNormalizer.Author(a);
      assertEquals(a, Equality.EQUAL, AuthorComparator.compare(a1, a2, 4, 80));
    }
  }

  @Test
  public void testZoologicalDoesNotExpandBotanicalAbbrev() {
    // "DC." would expand to "Augustin Pyramus de Candolle" under botany; under zoology it must be treated as a plain, unexpanded token.
    // Note: the brief's original example ("L." vs "Linnaeus") does not discriminate here because a lone initial surname ("l")
    // always fuzzy-matches any surname sharing its first letter via the generic short-common-substring heuristic in
    // AuthorComparator.compare(Author, Author, ...), regardless of NomCode or the author map. "DC." vs "de Candolle" has no
    // such common-prefix relationship (surnames "dc" vs "candolle"), so it correctly isolates the author-map lookup behavior.
    var dc = new org.gbif.nameparser.api.Authorship();
    dc.addAuthor("DC.");
    var candolle = new org.gbif.nameparser.api.Authorship();
    candolle.addAuthor("Augustin Pyramus de Candolle");

    // botany: abbreviation expands, so they match
    assertEquals(Equality.EQUAL, comp.compareAuthorteam(dc, candolle, org.gbif.nameparser.api.NomCode.BOTANICAL));
    // zoology: "DC." is not expanded -> surnames "dc" vs "candolle" do not match
    assertEquals(Equality.DIFFERENT, comp.compareAuthorteam(dc, candolle, org.gbif.nameparser.api.NomCode.ZOOLOGICAL));
  }

  /**
   * A compound surname with a nobiliary particle is often cited by its first part alone,
   * e.g. "Bory" for "Bory de Saint-Vincent" or "Kerner" for "Kerner von Marilaun".
   * https://github.com/CatalogueOfLife/backend/issues/1595
   */
  @Test
  public void compoundSurnames() throws Exception {
    // the Achnanthes genus duplicated in XR 26.9: Brazil, AlgaeBase and FinBIF spellings of the same author
    assertAuth("Bory", Equality.EQUAL, "Bory de Saint-Vincent");
    assertAuth("Bory de Saint-Vincent", Equality.EQUAL, "J.B.M. Bory de St. Vincent");
    assertAuth("Bory", Equality.EQUAL, "J.B.M. Bory de St. Vincent");
    // initials on both sides, compatible
    assertAuth("J.B. Bory", Equality.EQUAL, "J.B.M. Bory de St. Vincent");

    assertAuth("Kerner", Equality.EQUAL, "Kerner von Marilaun");
    assertAuth("Kerner", Equality.EQUAL, "A. Kerner von Marilaun");
    assertAuth("Palisot", Equality.EQUAL, "Palisot de Beauvois");

    // conflicting initials still separate relatives
    assertAuth("K. Bory", Equality.DIFFERENT, "J.B.M. Bory de St. Vincent");
    assertAuth("J.E.Sm.", Equality.DIFFERENT, "J.G.Sm.");
    // and unrelated surnames stay different
    assertAuth("Bory", Equality.DIFFERENT, "Kerner von Marilaun");
    assertAuth("Conrad von Baldenstein", Equality.DIFFERENT, "Buddenbrocks");
  }

  /**
   * A surname starting with a nobiliary particle is also written as one word: De Geer, DeGeer and Degeer are the same
   * author, cited all three ways for beetles in UKSI and COL.
   */
  @Test
  public void particleSurnames() throws Exception {
    assertAuth("De Geer", Equality.EQUAL, "DeGeer");
    assertAuth("De Geer", Equality.EQUAL, "Degeer");
    assertAuth("DeGeer", Equality.EQUAL, "De Geer");
    assertAuth("C. De Geer", Equality.EQUAL, "Degeer");
    assertAuth("De Geer", "1775", Equality.EQUAL, "Degeer", "1775");
    assertAuth("van der Wulp", Equality.EQUAL, "Vanderwulp");
    assertAuth("Du Bois", Equality.EQUAL, "Dubois");
    assertAuth("A. de la Cruz", Equality.EQUAL, "Delacruz");

    // conflicting initials still separate relatives
    assertAuth("C. De Geer", Equality.DIFFERENT, "K. DeGeer");
    // the particle is no initial: Geer alone was not De Geer before and is not now
    assertAuth("De Geer", Equality.DIFFERENT, "Degen");
    assertAuth("De Geer", Equality.DIFFERENT, "Leer");
  }

  /**
   * The IPNI derived authormap canonicals used to collapse the first part of a compound surname into an
   * invented initial ("A A F von Waldheim" for Fischer von Waldheim), so a standard form that only the map
   * can resolve never matched a source citing initials and that first part.
   * https://github.com/CatalogueOfLife/backend/issues/1597
   */
  @Test
  public void authormapCompoundSurnames() throws Exception {
    assertAuth("A.A.Fisch.Waldh.", Equality.EQUAL, "A.A. Fischer");
    assertAuth("Dum.Cours.", Equality.EQUAL, "G.L.M. Dumont");
    assertAuth("Cherm.Mir.", Equality.EQUAL, "V. Chermont");
    assertAuth("Rot Schreck.", Equality.EQUAL, "F. Rot");
    assertAuth("P.Beauv.", Equality.EQUAL, "A.M.F.J. Palisot");
    // a generational suffix is no surname, but father and son still stay apart
    assertAuth("J.Kickx", Equality.DIFFERENT, "J.Kickx f.");
  }

  private void assertAuth(AuthorshipNormalizer.Author a1, Equality eq, AuthorshipNormalizer.Author a2) {
    assertEquals(eq, comp.compare(a1, a2, AuthorComparator.MIN_AUTHOR_LENGTH_WITHOUT_LOOKUP, AuthorComparator.MIN_JARO_SURNAME_DISTANCE));
  }
  private void assertAuth(String a1, String y1, Equality eq, String a2, String y2) throws InterruptedException {
    assertEquals(a1 + " VS " + a2, eq, comp.compare(parse(a1, y1), parse(a2, y2)));
  }
  
  /**
   * https://github.com/CatalogueOfLife/backend/issues/1611
   */
  @Test
  public void anonymous() throws Exception {
    Authorship anon = parse("Anon.");
    assertTrue(anon.isAnonymous());
    assertFalse(anon.hasAuthors());

    // two anonymous works are the same, unless both attribute their authors
    assertAuth("Anon.", Equality.EQUAL, "anon.");
    assertAuth("Anonymous, 1798", Equality.EQUAL, "Anonymous [Lacepède], 1798");
    assertAuth("Anon.", Equality.EQUAL, "[Lacepède]");
    assertAuth("[Denis & Schiffermüller]", Equality.DIFFERENT, "[Smith]");
    assertAuth("[Denis & Schiffermüller], 1775", Equality.EQUAL, "Denis & Schiffermüller, 1775");
    assertAuth("Anonymous, 1798", Equality.DIFFERENT, "Anonymous, 1830");
    assertTrue(comp.compareStrict(anon, parse("Anonymous"), NomCode.BOTANICAL, 0));
    assertEquals(Equality.EQUAL, comp.compareAuthorsFirst(anon, parse("Anonymous")));

    // an anonymous work against named authors: only the year can tell
    assertAuth("Anon.", Equality.UNKNOWN, "Thunb.");
    assertAuth("Anonymous, 1798", Equality.EQUAL, "Lacepède, 1798");
    assertAuth("Anonymous, 1798", Equality.DIFFERENT, "Lacepède, 1830");
    assertFalse(comp.compareStrict(anon, parse("Thunb."), NomCode.BOTANICAL, 0));

    // an anonymous basionym against the original combination
    assertAuth(null, null, "Anonymous", "1798", Equality.EQUAL, "Anonymous", "1798", null, null);
  }

  private void assertAuth(String a1, Equality eq, String a2) throws InterruptedException {
    assertEquals(eq, comp.compare(parse(a1), parse(a2)));
  }
  
  private void assertAuthStrict(String a1, String y1, boolean eq, String a2, String y2) throws InterruptedException {
    assertAuthStrict(a1, y1, eq, a2, y2, NomCode.BOTANICAL);
  }
  private void assertAuthStrict(String a1, String y1, boolean eq, String a2, String y2, NomCode code) throws InterruptedException {
    assertEquals(eq, comp.compareStrict(parse(a1, y1), parse(a2, y2), code, 0));
  }

  private void assertAuth(String a1, String y1, String a1b, String y1b, Equality eq, String a2, String y2, String a2b, String y2b) throws InterruptedException {
    Name p1 = new Name();
    p1.setCombinationAuthorship(parse(a1, y1));
    p1.setBasionymAuthorship(parse(a1b, y1b));
    
    Name p2 = new Name();
    p2.setCombinationAuthorship(parse(a2, y2));
    p2.setBasionymAuthorship(parse(a2b, y2b));
    
    assertEquals(eq, comp.compare(p1, p2));
  }

}