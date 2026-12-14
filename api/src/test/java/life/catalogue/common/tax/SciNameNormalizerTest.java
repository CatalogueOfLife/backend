package life.catalogue.common.tax;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;


public class SciNameNormalizerTest {
  @Test
  public void removeHybridMarker() throws Exception {
    assertEquals("Abies", SciNameNormalizer.removeHybridMarker("Abies"));
    assertEquals("Abies", SciNameNormalizer.removeHybridMarker("×Abies"));
    assertEquals("Carex cayouettei", SciNameNormalizer.removeHybridMarker("Carex ×cayouettei"));
    assertEquals("Platanus hispanica", SciNameNormalizer.removeHybridMarker("Platanus x hispanica"));
  }

  @Test
  public void testNormalize() throws Exception {
    assertEquals("", SciNameNormalizer.normalize(""));
    assertEquals("Abies", SciNameNormalizer.normalize("Abies "));
    assertEquals("Abiies", SciNameNormalizer.normalize("Abiies "));
    assertEquals("Abyes", SciNameNormalizer.normalize("Abyes "));
    assertEquals("Abyes alb", SciNameNormalizer.normalize("Abyes  albus"));
    assertEquals("Abyes albiet", SciNameNormalizer.normalize("Abyes albieta"));
    assertEquals("Abies albiet", SciNameNormalizer.normalize("Abies albijeta"));
    assertEquals("Abies albiet", SciNameNormalizer.normalize("Abies albyeta"));
    assertEquals("Abies alb", SciNameNormalizer.normalize(" \txAbies × ållbbus\t"));

    assertEquals("Abies alb", SciNameNormalizer.normalize(" \txAbies × ållbbus\t"));
    assertEquals("Rhachis takt", SciNameNormalizer.normalize("Rhachis taktos"));

    assertEquals("Hieracium sabaud", SciNameNormalizer.normalize("Hieracium sabaudum"));
    assertEquals("Hieracium scorzoneraefoli", SciNameNormalizer.normalize("Hieracium scorzoneræfolium"));
    assertEquals("Hieracium scorzonerifoli", SciNameNormalizer.normalize("Hieracium scorzonerifolium"));
    assertEquals("Macrozamia platirach", SciNameNormalizer.normalize("Macrozamia platyrachis"));
    assertEquals("Macrozamia platirach", SciNameNormalizer.normalize("Macrozamia platyrhachis"));
    assertEquals("Cycas circinal", SciNameNormalizer.normalize("Cycas circinalis"));
    assertEquals("Cycas circinal", SciNameNormalizer.normalize("Cycas circinnalis"));
    assertEquals("Isolona perier", SciNameNormalizer.normalize("Isolona perrieri"));
    assertEquals("Isolona perier", SciNameNormalizer.normalize("Isolona perrierii"));

    assertEquals("Carex caiout", SciNameNormalizer.normalize("Carex ×cayouettei"));
    assertEquals("Platanus hispanic", SciNameNormalizer.normalize("Platanus x hispanica"));
    // https://github.com/gbif/checklistbank/issues/7
    assertEquals(SciNameNormalizer.normalize("Eragrostis brownii"), SciNameNormalizer.normalize("Eragrostis brownei"));
    assertEquals("Eragrostis brown", SciNameNormalizer.normalize("Eragrostis brownei"));
    assertEquals("Theridion uhlig", SciNameNormalizer.normalize("Theridion uhlighi"));
    assertEquals("Theridion uhlig", SciNameNormalizer.normalize("Theridion uhliigi"));

    // all epithets of a trinomial should be stemmed
    assertEquals("Lynx ruf baile", SciNameNormalizer.normalize("Lynx rufus baileii"));
    assertEquals("Lynx ruf baile", SciNameNormalizer.normalize("Lynx rufus baileyi"));

    assertEquals("Larus fusc fusc", SciNameNormalizer.normalize("Larus fuscus fusca"));
    assertEquals("Eragrostis brown brown", SciNameNormalizer.normalize("Eragrostis brownei brownii"));
    assertEquals("Larus fusc Miller", SciNameNormalizer.normalize("Larus fuscus Miller"));

    assertEquals("Poecile montan afin", SciNameNormalizer.normalize("Poecile montanus affinis"));
    assertEquals("Poecile montan afin", SciNameNormalizer.normalize("Poecile montana affinis"));
    assertEquals("Poecile montan afin", SciNameNormalizer.normalize("Poecile montana affina"));
    assertEquals("Poecile montan afin", SciNameNormalizer.normalize("Poecile montanus affinus"));
    assertEquals("Mara mari", SciNameNormalizer.normalize("Mara mariae"));
    assertEquals("Mara mari", SciNameNormalizer.normalize("Mara marie"));
    assertEquals("Larus heterozig", SciNameNormalizer.normalize("Larus heterozygous"));
    assertEquals("Larus heterozig", SciNameNormalizer.normalize("Larus heterozygus"));
  }

  @Test
  public void testNormalizeAll() throws Exception {
    assertEquals("", SciNameNormalizer.normalizeAll(""));
    assertEquals("Abies", SciNameNormalizer.normalizeAll("Abies "));
    assertEquals("Abies", SciNameNormalizer.normalizeAll("Abiies "));
    assertEquals("Abies", SciNameNormalizer.normalizeAll("Abyes "));
    assertEquals("Abies alb", SciNameNormalizer.normalizeAll("Abyes  albus"));
    assertEquals("Abies alb var cret", SciNameNormalizer.normalizeAll("Abyes  albus var. creta"));
    assertEquals("Abies albiet", SciNameNormalizer.normalizeAll("Abyes albieta"));
    assertEquals("Abies albiet", SciNameNormalizer.normalizeAll("Abies albijeta"));
    assertEquals("Abies albiet", SciNameNormalizer.normalizeAll("Abies albyeta"));
    assertEquals("Abies alb", SciNameNormalizer.normalizeAll(" \txAbies × ållbbus\t"));

    assertEquals("Abies alb", SciNameNormalizer.normalizeAll(" \txAbies × ållbbus\t"));
    assertEquals("Rach takt", SciNameNormalizer.normalizeAll("Rhachis taktos"));

    assertEquals("Hieraci sabaud", SciNameNormalizer.normalizeAll("Hieracium sabaudum"));
    assertEquals("Hieraci scorzoneraefoli", SciNameNormalizer.normalizeAll("Hieracium scorzoneræfolium"));
    assertEquals("Hieraci scorzonerifoli", SciNameNormalizer.normalizeAll("Hieracium scorzonerifolium"));
    assertEquals("Macrozami platirach", SciNameNormalizer.normalizeAll("Macrozamia platyrachis"));
    assertEquals("Macrozami platirach", SciNameNormalizer.normalizeAll("Macrozamia platyrhachis"));
    assertEquals("Cic circinal", SciNameNormalizer.normalizeAll("Cycas circinalis"));
    assertEquals("Cic circinal", SciNameNormalizer.normalizeAll("Cycas circinnalis"));
    assertEquals("Isolon perier", SciNameNormalizer.normalizeAll("Isolona perieri"));
    assertEquals("Isolon perier", SciNameNormalizer.normalizeAll("Isolona perrieri"));
    assertEquals("Isolon perier", SciNameNormalizer.normalizeAll("Isolona perrierii"));

    assertEquals("Carex caiout", SciNameNormalizer.normalizeAll("Carex ×cayouettei"));
    assertEquals("Platan hispanic", SciNameNormalizer.normalizeAll("Platanus x hispanica"));
    // https://github.com/gbif/checklistbank/issues/7
    assertEquals("Eragrost brown", SciNameNormalizer.normalizeAll("Eragrostis brownii"));
    assertEquals("Eragrost brown", SciNameNormalizer.normalizeAll("Eragrostis brownei"));
  }

  @Test
  public void testHybridCross() throws Exception {
    assertEquals("xcayouettei", SciNameNormalizer.normalize("xcayouettei"));
    assertEquals("cayouettei", SciNameNormalizer.normalize("×cayouettei"));

    assertEquals("Carex xcaiout", SciNameNormalizer.normalize("Carex xcayouettei"));
    assertEquals("Carex caiout", SciNameNormalizer.normalize("Carex ×cayouettei"));
    assertEquals("Carex caiout", SciNameNormalizer.normalize("×Carex cayouettei"));
    assertEquals("Carex xcaiout", SciNameNormalizer.normalize("xCarex xcayouettei"));
    assertEquals("Carex caiout", SciNameNormalizer.normalize("XCarex cayouettei"));
    assertEquals("Carex caiout", SciNameNormalizer.normalize("xCarex ×cayouettei"));
    assertEquals("Carex caiout", SciNameNormalizer.normalize("xCarex ×caiouettei"));

    assertEquals("Platanus hispanic", SciNameNormalizer.normalize("Platanus x hispanica"));

  }

  /**
   * https://github.com/CatalogueOfLife/checklistbank/issues/1755
   */
  @Test
  public void formula() throws Exception {
    assertEquals("", SciNameNormalizer.normalizeFormula(null));
    assertEquals("", SciNameNormalizer.normalizeFormula(" "));
    // the cross stays, otherwise the formula is the trinomial Corvus corone cornix
    assertEquals("Corvus coron cornix", SciNameNormalizer.normalize("Corvus corone x cornix"));
    assertEquals("Corvus coron x cornix", SciNameNormalizer.normalizeFormula("Corvus corone x cornix"));
    assertEquals("Corvus coron x cornix", SciNameNormalizer.normalizeFormula("Corvus corone × cornix"));
    assertEquals("Corvus coron x cornix", SciNameNormalizer.normalizeFormula("Corvus corone X  cornix"));
    assertEquals("Corvus coron x cornix", SciNameNormalizer.normalizeFormula("Corvus corone ×cornix"));
    assertEquals("Corvus coron coron x cornix", SciNameNormalizer.normalizeFormula("Corvus corone corone x cornix"));
    // an epithet parent is stemmed like the epithet of a binomial
    assertEquals(SciNameNormalizer.normalize("Acer lobelii").substring(5),
        SciNameNormalizer.normalizeFormula("Acer campestre x lobelii").substring("Acer campestr x ".length()));
    assertEquals("Acer campestr x lobel", SciNameNormalizer.normalizeFormula("Acer campestre x lobelii"));
    assertEquals("Acer campestr x monspesulan subsp monspesulan",
        SciNameNormalizer.normalizeFormula("Acer campestre x monspessulanum subsp. monspessulanum"));
    // binomial parents
    assertEquals("Acer niger x Acer sach", SciNameNormalizer.normalizeFormula("Acer nigrum × Acer saccharum"));
    assertEquals("Agropyron cristat x Agropyron fragil", SciNameNormalizer.normalizeFormula("Agropyron cristatum × Agropyron fragile"));
    assertEquals("Salix alb x Salix fragil x Salix purpure",
        SciNameNormalizer.normalizeFormula("Salix alba x Salix fragilis x Salix purpurea"));
    // a leading cross marks a nothogenus
    assertEquals("Agropogon litoral x Agrostis stolonifer",
        SciNameNormalizer.normalizeFormula("×Agropogon littoralis × Agrostis stolonifera"));
    // the x of a single word is no cross
    assertEquals("Xanthium spinos x Xanthium strumari", SciNameNormalizer.normalizeFormula("Xanthium spinosum x Xanthium strumarium"));
  }

  @Test
  public void testNonAscii() throws Exception {
    assertEquals("Cem Andrexi", SciNameNormalizer.normalize("Çem Ándrexï"));
    assertEquals("SOEZsoezY¥µAAAAAAAECEEEEIIIIDNOOOOOOUUUUYssaaaaaaaeceeeeiiiidnoooooouuuuyy", SciNameNormalizer.normalize("ŠŒŽšœžŸ¥µÀÁÂÃÄÅÆÇÈÉÊËÌÍÎÏÐÑÒÓÔÕÖØÙÚÛÜÝßàáâãäåæçèéêëìíîïðñòóôõöøùúûüýÿ"));
  }

  @Test
  public void testEpithetStemming() throws Exception {
    assertEquals("", SciNameNormalizer.stemEpithet(""));

    assertEquals("alb", SciNameNormalizer.stemEpithet("alba"));
    assertEquals("alb", SciNameNormalizer.stemEpithet("albus"));
    assertEquals("alb", SciNameNormalizer.stemEpithet("album"));

    assertEquals("dentat", SciNameNormalizer.stemEpithet("dentata"));
    assertEquals("dentat", SciNameNormalizer.stemEpithet("dentatus"));
    assertEquals("dentat", SciNameNormalizer.stemEpithet("dentatum"));

    assertEquals("mult", SciNameNormalizer.stemEpithet("multi"));
    assertEquals("mult", SciNameNormalizer.stemEpithet("multae"));
    assertEquals("mult", SciNameNormalizer.stemEpithet("multa"));

    assertEquals("facil", SciNameNormalizer.stemEpithet("facilis"));
    assertEquals("facil", SciNameNormalizer.stemEpithet("facile"));

    assertEquals("dulc", SciNameNormalizer.stemEpithet("dulcis"));
    assertEquals("dulc", SciNameNormalizer.stemEpithet("dulce"));

    assertEquals("virid", SciNameNormalizer.stemEpithet("viridis"));
    assertEquals("virid", SciNameNormalizer.stemEpithet("viride"));

    assertEquals("capens", SciNameNormalizer.stemEpithet("capensis"));
    assertEquals("capens", SciNameNormalizer.stemEpithet("capense"));

    assertEquals("laniger", SciNameNormalizer.stemEpithet("laniger"));
    assertEquals("laniger", SciNameNormalizer.stemEpithet("lanigera"));
    assertEquals("laniger", SciNameNormalizer.stemEpithet("lanigerum"));

    assertEquals("cerifer", SciNameNormalizer.stemEpithet("cerifer"));
    assertEquals("cerifer", SciNameNormalizer.stemEpithet("cerifera"));
    assertEquals("cerifer", SciNameNormalizer.stemEpithet("ceriferum"));

    assertEquals("ruber", SciNameNormalizer.stemEpithet("ruber"));
    assertEquals("ruber", SciNameNormalizer.stemEpithet("rubra"));

    assertEquals("porifer", SciNameNormalizer.stemEpithet("porifera"));
    assertEquals("porifer", SciNameNormalizer.stemEpithet("porifer"));
    assertEquals("porifer", SciNameNormalizer.stemEpithet("poriferum"));

    assertEquals("niger", SciNameNormalizer.stemEpithet("niger"));
    assertEquals("niger", SciNameNormalizer.stemEpithet("nigra"));
    assertEquals("niger", SciNameNormalizer.stemEpithet("nigrum"));

    assertEquals("pulcher", SciNameNormalizer.stemEpithet("pulcher")); // should we stem cher too?
    assertEquals("pulcher", SciNameNormalizer.stemEpithet("pulchra"));
    assertEquals("pulcher", SciNameNormalizer.stemEpithet("pulchrum"));

    assertEquals("muliebr", SciNameNormalizer.stemEpithet("muliebris"));
    assertEquals("muliebr", SciNameNormalizer.stemEpithet("muliebre"));

    assertEquals("allb", SciNameNormalizer.stemEpithet("allbus"));
    assertEquals("alab", SciNameNormalizer.stemEpithet("alaba"));
    assertEquals("ala", SciNameNormalizer.stemEpithet("alaus"));
    assertEquals("ala", SciNameNormalizer.stemEpithet("alaa"));

    assertEquals("pericul", SciNameNormalizer.stemEpithet("periculum"));
    assertEquals("pericul", SciNameNormalizer.stemEpithet("periculi"));
    assertEquals("pericul", SciNameNormalizer.stemEpithet("pericula"));

    assertEquals("viator", SciNameNormalizer.stemEpithet("viatrix"));
    assertEquals("viator", SciNameNormalizer.stemEpithet("viator"));
    assertEquals("viator", SciNameNormalizer.stemEpithet("viatoris"));

    assertEquals("nevadens", SciNameNormalizer.stemEpithet("nevadense"));
    assertEquals("nevadens", SciNameNormalizer.stemEpithet("nevadensis"));

    assertEquals("oriental", SciNameNormalizer.stemEpithet("orientale"));
    assertEquals("oriental", SciNameNormalizer.stemEpithet("orientalis"));

    assertEquals("heterozyg", SciNameNormalizer.stemEpithet("heterozygous"));
    assertEquals("heterozyg", SciNameNormalizer.stemEpithet("heterozygus"));

    assertEquals("mari", SciNameNormalizer.stemEpithet("mariae"));
    assertEquals("mari", SciNameNormalizer.stemEpithet("marie"));

    // UNCHANGED
    assertEquals("ferox", SciNameNormalizer.stemEpithet("ferox"));
    assertEquals("simplex", SciNameNormalizer.stemEpithet("simplex"));
    assertEquals("elegans", SciNameNormalizer.stemEpithet("elegans"));
    assertEquals("pubescens", SciNameNormalizer.stemEpithet("pubescens"));
    // greek names stay as they are
    assertEquals("albon", SciNameNormalizer.stemEpithet("albon"));
  }

  private static void assertSame(String... names) {
    String first = SciNameNormalizer.normalize(names[0]);
    for (String n : names) {
      assertEquals(n, first, SciNameNormalizer.normalize(n));
    }
  }

  private static void assertDifferent(String n1, String n2) {
    assertNotEquals(SciNameNormalizer.normalize(n1), SciNameNormalizer.normalize(n2));
  }

  /**
   * https://github.com/CatalogueOfLife/data/issues/1916
   */
  @Test
  public void numerals() {
    assertSame("Libellula 4-maculata", "Libellula 4maculata", "Libellula quadrimaculata", "Libellula quadri-maculata");
    assertSame("Propylea 14-punctata", "Propylea quatuordecimpunctata", "Propylea quattuordecimpunctata");
    assertSame("Hippodamia variegata 13-punctata", "Hippodamia variegata tredecimpunctata");
    assertSame("Psyllobora 22-punctata", "Psyllobora vigintiduopunctata");
    // no Latin prefix, no compound epithet
    assertDifferent("Coccinella 45-maculata", "Coccinella maculata");
    assertEquals("Coccinella 11 maculat", SciNameNormalizer.normalize("Coccinella 11 maculata"));
    assertDifferent("Aus 2a", "Aus 2");
    // the key of an indetermined name is built from its whole scientific name, strain labels included. A number too
    // long for an int is no numeral to write out either: it threw, and failed the rematch of NCBI and ENA
    assertEquals("Bacillus sp 12345678901abc", SciNameNormalizer.normalize("Bacillus sp. 12345678901abc"));
    // hyphens are dropped before, which joins the digits of a date
    assertEquals("Bacillus sp 201503170001abc", SciNameNormalizer.normalize("Bacillus sp. 2015-0317-0001abc"));
  }

  /**
   * https://github.com/CatalogueOfLife/data/issues/1916
   */
  @Test
  public void umlautTranscriptions() {
    assertSame("Helix muelleri", "Helix mülleri", "Helix mulleri", "Helix müllerii");
    assertSame("Entomobrya schoetti", "Entomobrya schötti", "Entomobrya schotti");
    assertSame("Trichodium muehlenbergianum", "Trichodium muhlenbergianum");
    assertSame("Nannoglottis yuennanensis", "Nannoglottis yunnanensis");
    assertSame("Serripes groenlandicum", "Serripes grönlandicus");
    assertSame("Fusus holboelli", "Fusus holböllii");
    // latin words keep their diphthongs
    assertDifferent("Musca puella", "Musca pulla");
    assertDifferent("Carabus amoenus", "Carabus ammon");
    assertDifferent("Papilio phoebe", "Papilio phobos");
    // ae is too often latin, even in genitives
    assertDifferent("Carabus laetus", "Carabus latus");
    assertDifferent("Phalanger kraemeri", "Phalanger krameri");
    // genus names are not epithets
    assertDifferent("Boea", "Boa");
    assertDifferent("Bothus maximus", "Boethus maximus");
    assertEquals("muler", SciNameNormalizer.normalizeEpithet("muelleri"));
    assertEquals("", SciNameNormalizer.normalizeEpithet(null));
  }
}
