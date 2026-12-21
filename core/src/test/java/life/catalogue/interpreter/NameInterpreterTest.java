package life.catalogue.interpreter;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.api.vocab.Setting;
import life.catalogue.coldp.ColdpTerm;

import org.gbif.dwc.terms.Term;
import org.gbif.nameparser.api.Authorship;
import org.gbif.nameparser.api.NamePart;
import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.junit.MockitoJUnitRunner;

import static org.gbif.nameparser.api.NomCode.BACTERIAL;
import static org.junit.Assert.*;

@RunWith(MockitoJUnitRunner.class)
public class NameInterpreterTest {
  
  NameInterpreter ib;

  @Before
  public void init() {
    ib = new NameInterpreter(new DatasetSettings(), true);
  }

  void assertOenantheL(ParsedNameUsage pnu) {
    var n = pnu.getName();
    assertEquals("Oenanthe", n.getScientificName());
    assertEquals("L.", n.getAuthorship());
    assertEquals(Rank.UNRANKED, n.getRank());
    assertEquals("Oenanthe", n.getUninomial());
    assertNull(n.getGenus());
    assertNull(n.getInfragenericEpithet());
    assertNull(n.getSpecificEpithet());
    assertNull(n.getInfraspecificEpithet());
  }

  ParsedNameUsage interpret(String rank, String sciname, String authorship, VerbatimRecord v){
    return ib.interpret("1", rank, null,
      sciname, authorship,null,
      null, null, null, null, null, null,
      null,null,null,null,null,null,
      null, null, null, null,
      null, null, null, null, v
      ).get();
  }

  ParsedNameUsage interpret(String rank, String sciname, String authorship,
                            String link, String remarks, String identifiers, VerbatimRecord v){
    v.setTerms(vmap(
      ColdpTerm.link, link,
      ColdpTerm.remarks, remarks,
      ColdpTerm.alternativeID, identifiers
    ));
    return ib.interpret("1", rank, null,
      sciname, authorship,null,
      null, null, null, null, null, null,
      null,null,null,null,null,null,
      null, null, null, null,
      null, ColdpTerm.link, ColdpTerm.remarks, ColdpTerm.alternativeID, v
    ).get();
  }

  ParsedNameUsage interpret(String rank, String sciname, String authorship, String publishedInYear,
                            String uninomial, String genus, String infraGenus, String species, String infraspecies, VerbatimRecord v
  ){
    return interpret(rank, sciname, authorship, publishedInYear, uninomial, genus, infraGenus, species, infraspecies, null,
      null,null,null,null,null,null,
      null, null, null, null, v);
  }

  ParsedNameUsage interpret(String rank, String sciname, String authorship, String publishedInYear,
                            String uninomial, String genus, String infraGenus, String species, String infraspecies, String cultivar,
                            String notho, String originalSpelling, String nomCode, String nomStatus, VerbatimRecord v
  ){
    return interpret(rank, sciname, authorship, publishedInYear, uninomial, genus, infraGenus, species, infraspecies, cultivar,
      null,null,null,null,null,null,
      notho, originalSpelling, nomCode, nomStatus, v);
  }

  ParsedNameUsage interpret(String rank, String sciname, String authorship, String publishedInYear,
                            String uninomial, String genus, String infraGenus, String species, String infraspecies, String cultivar,
                            String combAuthors, String combExAuthors, String combAuthorsYear, String basAuthors, String basExAuthors, String basAuthorsYear,
                            String notho, String originalSpelling, String nomCode, String nomStatus, VerbatimRecord v
  ){
    v.setTerms(vmap(
      ColdpTerm.combinationAuthorship, combAuthors,
      ColdpTerm.combinationExAuthorship, combExAuthors,
      ColdpTerm.combinationAuthorshipYear, combAuthorsYear,
      ColdpTerm.basionymAuthorship, basAuthors,
      ColdpTerm.basionymExAuthorship, basExAuthors,
      ColdpTerm.basionymAuthorshipYear, basAuthorsYear,
      ColdpTerm.notho, notho,
      ColdpTerm.originalSpelling, originalSpelling,
      ColdpTerm.code, nomCode,
      ColdpTerm.status, nomStatus
    ));
    v.clear();
    return ib.interpret("1", rank, null,
      sciname, authorship,publishedInYear,
      uninomial, genus, infraGenus, species, infraspecies, cultivar,
      ColdpTerm.combinationAuthorship, ColdpTerm.combinationExAuthorship, ColdpTerm.combinationAuthorshipYear, ColdpTerm.basionymAuthorship, ColdpTerm.basionymExAuthorship, ColdpTerm.basionymAuthorshipYear,
      ColdpTerm.notho, ColdpTerm.originalSpelling, ColdpTerm.code, ColdpTerm.status, ColdpTerm.type,
      null, null, null, v
    ).get();
  }

  Map<Term, String> vmap(Object ... args) {
    var map = new HashMap<Term, String>();
    for (int i = 0; i < args.length; i=i+2) {
      Object val = args[i+1];
      if (val != null) {
        map.put((Term)args[i], (String)val);
      }
    }
    return map;
  }

  /**
   * WoRMS states misspellings only in the name remarks: https://github.com/CatalogueOfLife/backend/issues/1662
   */
  @Test
  public void misspellingFromRemarks() throws Exception {
    assertMisspelling(null, "misspelling - incorrect subsequent spelling", NomStatus.ORTHOGRAPHIC_VARIANT, true);
    assertMisspelling(null, "misspelling", NomStatus.ORTHOGRAPHIC_VARIANT, true);
    // a compatible status is refined
    assertMisspelling(NomStatus.NOT_ESTABLISHED, "misspelling - incorrect original spelling", NomStatus.ORTHOGRAPHIC_VARIANT, true);
    // a contradicting status stays
    assertMisspelling(NomStatus.ACCEPTABLE, "misspelling", NomStatus.ACCEPTABLE, false);
    // only remarks that are nothing but the statement count
    assertMisspelling(null, "unaccepted", null, false);
    assertMisspelling(null, "considered a misspelling by Smith 1990, but see Jones 2001", null, false);
    assertMisspelling(null, null, null, false);
  }

  static void assertMisspelling(NomStatus given, String remarks, NomStatus expected, boolean derived) {
    var n = new Name();
    n.setNomStatus(given);
    var v = new VerbatimRecord();
    NameInterpreter.deriveMisspellingFromRemarks(n, remarks, v);
    assertEquals(remarks, expected, n.getNomStatus());
    assertEquals(remarks, derived, v.contains(Issue.DERIVED_NOMENCLATURAL_STATUS));
  }

  /**
   * https://www.checklistbank.org/dataset/281817/verbatim/29763
   * A uninomial genus whose author carries a particle: "Protosialis van der Weele, 1909".
   * It must interpret as the genus "Protosialis" with authorship "van der Weele, 1909" - the
   * "van der Weele" particle author must not be swallowed into the name as a multi-word epithet.
   */
  @Test
  public void protosialisVanDerWeele() throws Exception {
    VerbatimRecord v = new VerbatimRecord();
    var pnu = interpret("genus", "Protosialis van der Weele, 1909", "van der Weele, 1909", v);
    var n = pnu.getName();
    assertEquals(Rank.GENUS, n.getRank());
    assertEquals("Protosialis", n.getUninomial());
    assertEquals("Protosialis", n.getScientificName());
    assertEquals("van der Weele, 1909", n.getAuthorship());
    assertNull(n.getGenus());
    assertNull(n.getSpecificEpithet());
    assertNull(n.getInfraspecificEpithet());
  }

  /**
   * https://github.com/CatalogueOfLife/data/issues/1568
   * Plazi ColDP archives atomise indetermined names, e.g. genericName=Scoloplos with
   * specificEpithet="sp. 1". Trusting those atoms used to stamp the name SCIENTIFIC, which let it
   * through the XRelease sector name type filter. The reconstructed label parses as INFORMAL and
   * that type has to win over the atoms.
   */
  @Test
  public void indetAtomsAreInformal() throws Exception {
    VerbatimRecord v = new VerbatimRecord();
    var pnu = interpret("species", "Scoloplos sp. 1", "de Blainville, 1828", null,
      null, "Scoloplos", null, "sp. 1", null, v);
    var n = pnu.getName();
    assertEquals(NameType.INFORMAL, n.getType());
    assertEquals(Rank.SPECIES, n.getRank());
    assertEquals("Scoloplos", n.getGenus());
    assertNull(n.getSpecificEpithet());
    assertTrue(v.contains(Issue.INDETERMINED));
    // this is what TreeBaseHandler.ignoreUsage keys the INDETERMINED merge filter off
    assertTrue(n.isIndetermined());
  }

  /**
   * APNI atomises phrase names, putting the whole phrase into the specificEpithet. Once the parser rejects the atoms
   * the verbatim scientific name is used, not the label rebuilt from atoms with a lowercased epithet.
   * https://github.com/CatalogueOfLife/backend/issues/1628
   */
  @Test
  public void rejectedAtomsUseScientificName() throws Exception {
    VerbatimRecord v = new VerbatimRecord();
    var n = interpret("species", "Hibiscus sp. Carnarvon (S.van Leeuwen 5110)", "WA Herbarium", null,
      null, "Hibiscus", null, "sp. Carnarvon (S.van Leeuwen 5110)", null, v).getName();
    assertEquals(NameType.INFORMAL, n.getType());
    assertEquals("Hibiscus", n.getGenus());
    assertTrue(n.getLabel(), n.getLabel().contains("Carnarvon (S.van Leeuwen 5110)"));
    assertFalse(v.contains(Issue.UPPERCASE_EPITHET));

    v = new VerbatimRecord();
    n = interpret("species", "Caladenia sp. A", null, null,
      null, "Caladenia", null, "sp. A", null, v).getName();
    assertEquals(NameType.INFORMAL, n.getType());
    assertEquals("Caladenia sp. A", n.getLabel());

    // without a scientific name the case of a phrase in the atoms is kept as well
    v = new VerbatimRecord();
    n = interpret("species", null, null, null,
      null, "Caladenia", null, "sp. A", null, v).getName();
    assertEquals(NameType.INFORMAL, n.getType());
    assertEquals("Caladenia sp. A", n.getLabel());
    assertTrue(v.contains(Issue.UPPERCASE_EPITHET));

    // a single word epithet is still lowercased
    v = new VerbatimRecord();
    n = interpret("species", null, null, null,
      null, "Caladenia", null, "Alba", null, v).getName();
    assertEquals(NameType.SCIENTIFIC, n.getType());
    assertEquals("alba", n.getSpecificEpithet());
    assertTrue(v.contains(Issue.UPPERCASE_EPITHET));
  }

  /**
   * A hybrid formula in an epithet atom is no nothospecies with both epithets glued together.
   * https://github.com/CatalogueOfLife/backend/issues/1629
   */
  @Test
  public void hybridFormulaAtom() throws Exception {
    VerbatimRecord v = new VerbatimRecord();
    var n = interpret("species", "Acacia adsurgens x Acacia rhodophloia", "Maiden & Blakely x Acacia rhodophloia Maslin", null,
      null, "Acacia", null, "adsurgens x rhodophloia", null, v).getName();
    assertEquals(NameType.FORMULA, n.getType());
    assertTrue(n.getNotho().isEmpty());
    assertNotEquals("adsurgensrhodophloia", n.getSpecificEpithet());

    // a leading sign is still the notho marker
    v = new VerbatimRecord();
    n = interpret("species", null, "Maiden", null,
      null, "Acacia", null, "x rhodophloia", null, v).getName();
    assertEquals(NameType.SCIENTIFIC, n.getType());
    assertEquals("rhodophloia", n.getSpecificEpithet());
    assertEquals(Set.of(NamePart.SPECIFIC), n.getNotho());
  }

  /**
   * The same trust must survive for genuinely determined names - atoms still win there.
   */
  @Test
  public void determinedAtomsStayScientific() throws Exception {
    VerbatimRecord v = new VerbatimRecord();
    var pnu = interpret("species", "Scoloplos armiger", "(O. F. Müller, 1776)", null,
      null, "Scoloplos", null, "armiger", null, v);
    var n = pnu.getName();
    assertEquals(NameType.SCIENTIFIC, n.getType());
    assertEquals("Scoloplos", n.getGenus());
    assertEquals("armiger", n.getSpecificEpithet());
  }

  /**
   * ColDP author columns carry an anonymous work as the lone anon author or as bracketed attributed authors.
   * https://github.com/CatalogueOfLife/backend/issues/1611
   */
  @Test
  public void anonymousAuthorAtoms() throws Exception {
    VerbatimRecord v = new VerbatimRecord();
    var n = interpret("genus", "Aodon", null, null, "Aodon", null, null, null, null, null,
      "Anon.", null, "1798", null, null, null,
      null, null, "zoological", null, v).getName();
    assertTrue(n.getCombinationAuthorship().isAnonymous());
    assertFalse(n.getCombinationAuthorship().hasAuthors());
    assertEquals("1798", n.getCombinationAuthorship().getYear());
    assertEquals("Anon., 1798", n.getAuthorship());

    v = new VerbatimRecord();
    n = interpret("species", "Lycaena virgaureae", null, null, null, "Lycaena", null, "virgaureae", null, null,
      "[Denis]|[Schiffermüller]", null, "1775", null, null, null,
      null, null, "zoological", null, v).getName();
    assertTrue(n.getCombinationAuthorship().isAnonymous());
    assertEquals(List.of("Denis", "Schiffermüller"), n.getCombinationAuthorship().getAuthors());
    assertEquals("[Denis & Schiffermüller], 1775", n.getAuthorship());

    v = new VerbatimRecord();
    n = interpret("species", "Abies parsonii", null, null, null, "Abies", null, "parsonii", null, null,
      "Bailly", null, null, null, null, null,
      null, null, "botanical", null, v).getName();
    assertFalse(n.getCombinationAuthorship().isAnonymous());
    assertEquals("Bailly", n.getAuthorship());
  }

  /**
   * ColDP has no column for a bracketed year, the year atom keeps its square brackets
   */
  @Test
  public void bracketedYearAtom() throws Exception {
    VerbatimRecord v = new VerbatimRecord();
    var n = interpret("species", "Toleria aegerides", null, null, null, "Toleria", null, "aegerides", null, null,
      null, null, null, "Strand", null, "[1916]",
      null, null, "zoological", null, v).getName();
    assertTrue(n.getBasionymAuthorship().isBracketedYear());
    assertEquals("1916", n.getBasionymAuthorship().getYear());
    assertFalse(n.getCombinationAuthorship().isBracketedYear());
    assertEquals("(Strand, [1916])", n.getAuthorship());
    assertFalse(v.getIssues().toString(), v.contains(Issue.UNPARSABLE_YEAR));
    assertFalse(v.getIssues().toString(), v.contains(Issue.UNLIKELY_YEAR));
  }

  @Test
  public void inlineRankMarkerIsAdopted() {
    // an explicit rank marker in the name string is the user stating the rank, not an inference
    assertEquals(Rank.SUBSPECIES, rank("Festuca rubra subsp. pruinosa"));
    assertEquals(Rank.VARIETY, rank("Festuca rubra var. pruinosa"));
    assertEquals(Rank.SUBVARIETY, rank("Festuca rubra subvar. pruinosa"));
    assertEquals(Rank.FORM, rank("Abies alba f. alba"));
    // infrageneric markers too
    assertEquals(Rank.SUBGENUS, rank("Quercus subg. Quercus"));
    assertEquals(Rank.SECTION_BOTANY, rank("Quercus sect. Cerris"));
    // and aggregate markers, which are the only way a name shows that rank
    assertEquals(Rank.SPECIES_AGGREGATE, rank("Galium mollugo agg."));
  }

  @Test
  public void rankFromNameStructureAloneIsNotAdopted() {
    // without a marker the parser derives a rank from the name structure only - keep ignoring that,
    // external match requests rely on staying unranked
    assertEquals(Rank.UNRANKED, rank("Festuca rubra pruinosa"));  // -> INFRASPECIFIC_NAME
    assertEquals(Rank.UNRANKED, rank("Aeshna subarctica"));       // -> SPECIES
    assertEquals(Rank.UNRANKED, rank("Aeshna (Aeshna) subarctica"));
    assertEquals(Rank.UNRANKED, rank("Poaceae"));                 // -> FAMILY by suffix
  }

  /**
   * An infrageneric epithet in brackets after the genus, with no species epithet following, is a name below the genus.
   * The vague rank leaves open which one, but is no genus: Chaetoceros (Hyalochaete) is not the plant genus Hyalochaete.
   */
  @Test
  public void bracketedInfragenericIsAdopted() {
    assertEquals(Rank.INFRAGENERIC_NAME, rank("Quercus (Cerris)"));
    assertEquals(Rank.INFRAGENERIC_NAME, rank("Aedes (Stegomyia)"));
    // with a zoological authorship the parser knows it is a subgenus
    assertEquals(Rank.SUBGENUS, rank("Aedes (Stegomyia) Theobald, 1901"));
    // a given rank still wins
    assertEquals(Rank.SUBGENUS, ib.interpret(SimpleName.sn(Rank.SUBGENUS, "Aedes (Stegomyia)"), new VerbatimRecord()).get().getName().getRank());
  }

  /**
   * A rank column stating unranked, no rank or clade says the source has no rank, not that the name has none.
   * Atoms given with it get the rank their structure implies, just as without any rank.
   */
  @Test
  public void unrankedAtomsGetStructuralRank() {
    var n = atoms("unranked", null, "Trifolium", "Camptoneurum", null, null, "F.Herm.");
    assertEquals(Rank.INFRAGENERIC_NAME, n.getRank());
    assertEquals("F.Herm.", n.getAuthorship());
    assertEquals("Trifolium", n.getGenus());
    assertEquals("Camptoneurum", n.getInfragenericEpithet());
    assertNull(n.getUninomial());

    assertEquals(Rank.INFRASPECIFIC_NAME, atoms("unranked", null, "Festuca", null, "rubra", "pruinosa", null).getRank());
    assertEquals(Rank.SPECIES, atoms("unranked", null, "Festuca", null, "rubra", null, null).getRank());
    assertEquals(Rank.INFRAGENERIC_NAME, atoms("no rank", null, "Trifolium", "Camptoneurum", null, null, null).getRank());
    assertEquals(Rank.INFRASPECIFIC_NAME, atoms("no rank", null, "Festuca", null, "rubra", "pruinosa", null).getRank());
    // no suffix based ranks for uninomials
    assertEquals(Rank.UNRANKED, atoms("unranked", "Poaceae", null, null, null, null, null).getRank());
    // a concrete rank still wins
    assertEquals(Rank.SUBGENUS, atoms("subgenus", null, "Trifolium", "Camptoneurum", null, null, null).getRank());
    // a rank marker in the name string as well
    assertEquals(Rank.SUBSPECIES, interpret("unranked", "Festuca rubra subsp. pruinosa", null, new VerbatimRecord()).getName().getRank());

    // unless ranks must not be inferred
    var settings = new DatasetSettings();
    settings.put(Setting.DONT_INFER_RANKS, true);
    ib = new NameInterpreter(settings, true);
    assertEquals(Rank.UNRANKED, atoms("unranked", null, "Festuca", null, "rubra", "pruinosa", null).getRank());
  }

  private Name atoms(String rank, String uninomial, String genus, String infraGenus, String species, String infraspecies, String authorship) {
    return interpret(rank, null, authorship, null, uninomial, genus, infraGenus, species, infraspecies, null,
      null, null, "botanical", null, new VerbatimRecord()).getName();
  }

  /**
   * The marker of an indetermined name stands in for its missing epithet and states the rank,
   * so Chaetoceros (Hyalochaete) spp. is a species and not the plant genus Hyalochaete.
   */
  @Test
  public void indeterminedRankIsAdopted() {
    assertEquals(Rank.SPECIES, rank("Xysticus sp."));
    assertEquals(Rank.SPECIES, rank("Chaetoceros spp."));
    assertEquals(Rank.SPECIES, rank("Chaetoceros (Hyalochaete) spp."));
    assertEquals(Rank.SUBSPECIES, rank("Panthera pardus ssp."));
  }

  @Test
  public void suppliedRankWinsOverInlineMarker() {
    VerbatimRecord v = new VerbatimRecord();
    assertEquals(Rank.VARIETY, ib.interpret(SimpleName.sn(Rank.VARIETY, "Festuca rubra subsp. pruinosa"), v).get().getName().getRank());
  }

  private Rank rank(String sciname) {
    return ib.interpret(SimpleName.sn(sciname), new VerbatimRecord()).get().getName().getRank();
  }

  @Test
  public void interpretName() throws Exception {
    VerbatimRecord v = new VerbatimRecord();
    ParsedNameUsage pnu;
    Name n;

    assertFalse(ib.interpret(null, v).isPresent());

    pnu = ib.interpret(SimpleName.sn(BACTERIAL, "Bacteroides tectus (corrig.) Love et al. 1986"), v).get();
    assertEquals("Bacteroides tectus", pnu.getName().getScientificName());
    assertFalse(pnu.getName().isOriginalSpelling());
    assertEquals("Love et al. 1986", pnu.getName().getAuthorship());
    assertEquals("Bacteroides tectus corrig. Love et al. 1986", pnu.getName().getLabel());

    for (var pn : List.of(
      ib.interpret(SimpleName.sn(Rank.GENUS, BACTERIAL, "Achromobacter", "Yabuuchi and Yano, 1981 emend. Yabuuchi et al., 1998"), v).get(),
      ib.interpret(SimpleName.sn(Rank.GENUS, "Achromobacter Yabuuchi and Yano, 1981 emend. Yabuuchi et al., 1998"), v).get()
    )) {
      assertEquals(Rank.GENUS, pn.getName().getRank());
      assertEquals("Achromobacter", pn.getName().getScientificName());
      assertEquals("Yabuuchi & Yano, 1981", pn.getName().getAuthorship());
      assertNull(pn.getName().isOriginalSpelling());
      assertEquals("Achromobacter Yabuuchi & Yano, 1981", pn.getName().getLabel());
      // emend. is considered a taxonomic note which we onky store in a taxon, so we only get this in the taxon label:
      Taxon t = new Taxon(pn.getName());
      t.setNamePhrase(pn.getTaxonomicNote());
      assertEquals("Achromobacter Yabuuchi & Yano, 1981 emend. Yabuuchi et al., 1998", t.getLabel());
    }

    for (var pn : List.of(
      ib.interpret(SimpleName.sn(Rank.FAMILY, BACTERIAL, "Alcanivoracaceae", "corrig. Golyshin et al., 2005"), v).get(),
      ib.interpret(SimpleName.sn(Rank.FAMILY, "Alcanivoracaceae corrig. Golyshin et al., 2005"), v).get()
    )) {
      assertEquals(Rank.FAMILY, pn.getName().getRank());
      assertEquals("Alcanivoracaceae", pn.getName().getScientificName());
      assertEquals("Golyshin et al., 2005", pn.getName().getAuthorship());
      assertFalse(pn.getName().isOriginalSpelling());
      assertEquals("Alcanivoracaceae corrig. Golyshin et al., 2005", pn.getName().getLabel());
    }

    pnu = ib.interpret(SimpleName.sn("Barleeidae [sic]"), v).get();
    assertTrue(pnu.getName().isOriginalSpelling());
    assertEquals("Barleeidae", pnu.getName().getScientificName());
    assertNull(pnu.getName().getAuthorship());

    pnu = ib.interpret(SimpleName.sn("Barleeidae", "[sic]"), v).get();
    assertTrue(pnu.getName().isOriginalSpelling());
    assertEquals("Barleeidae", pnu.getName().getScientificName());
    assertNull(pnu.getName().getAuthorship());

    pnu = ib.interpret(SimpleName.sn(Rank.FAMILY,"Polynicidae", "[sic!]"), v).get();
    assertTrue(pnu.getName().isOriginalSpelling());
    assertEquals("Polynicidae", pnu.getName().getScientificName());
    assertNull(pnu.getName().getAuthorship());

    // test various ways to supply the authorship
    pnu = ib.interpret(SimpleName.sn("Oenanthe L."), v).get();
    assertOenantheL(pnu);

    pnu = ib.interpret(SimpleName.sn("Oenanthe", "L."), v).get();
    assertOenantheL(pnu);

    pnu = interpret(null, "Oenanthe L.", null, v);
    assertOenantheL(pnu);

    pnu = interpret(null, "Oenanthe L.", "", v);
    assertOenantheL(pnu);

    pnu = interpret(null, "Oenanthe L.", "L.", v);
    assertOenantheL(pnu);

    pnu = interpret(null, "Oenanthe", "L.", v);
    assertOenantheL(pnu);

    // genus given wrongly - but corrected
    pnu = interpret("genus", "Picea", "Mill.", null,
      null, "Abies", null, null, null, v
    );
    n = pnu.getName();
    assertEquals("Abies", n.getScientificName());
    assertEquals("Abies", n.getUninomial());
    assertEquals("Mill.", n.getAuthorship());
    assertNull(n.getGenus());
    assertNull(n.getSpecificEpithet());
    assertEquals(List.of("Mill."), n.getCombinationAuthorship().getAuthors());
    assertNull("1881", n.getCombinationAuthorship().getYear());
    assertTrue(n.getBasionymAuthorship().isEmpty());
    assertTrue(v.contains(Issue.UNINOMIAL_FIELD_MISPLACED));

    // other
    pnu = interpret(null, "Cerastium ligusticum subsp. granulatum", "(Huter et al.) P. D. Sell & Whitehead",
      null, null, "tpl:234567", v);
    assertNull(pnu.getTaxonomicNote());
    n = pnu.getName();
    assertEquals("Cerastium ligusticum subsp. granulatum", n.getScientificName());
    assertEquals("(Huter et al.) P. D. Sell & Whitehead", n.getAuthorship());
    assertNull(n.getNomenclaturalNote());
    assertEquals(Rank.SUBSPECIES, n.getRank());
    assertNull(n.getUninomial());
    assertEquals("Cerastium", n.getGenus());
    assertNull(n.getInfragenericEpithet());
    assertEquals("ligusticum", n.getSpecificEpithet());
    assertEquals("granulatum", n.getInfraspecificEpithet());
    assertEquals("(Huter et al.) P. D. Sell & Whitehead", n.getAuthorship());
    assertNull(n.getBasionymAuthorship().getYear());
    assertEquals("Huter", n.getBasionymAuthorship().getAuthors().get(0));
    assertEquals("al.", n.getBasionymAuthorship().getAuthors().get(1));
    assertEquals("P.D.Sell", n.getCombinationAuthorship().getAuthors().get(0));
    assertEquals("Whitehead", n.getCombinationAuthorship().getAuthors().get(1));
    assertEquals(List.of(new Identifier("tpl", "234567")), n.getIdentifier());

    pnu = interpret("species", "Picea arlba", "Mill. and Desbrochers de Loges, 1881", null,
      null, "Abies", null, "alba", null, v
    );
    n = pnu.getName();
    assertEquals("Abies alba", n.getScientificName());
    assertEquals("Abies", n.getGenus());
    assertEquals("alba", n.getSpecificEpithet());
    assertEquals("Mill. & Desbrochers de Loges, 1881", n.getAuthorship());
    assertEquals(List.of("Mill.", "Desbrochers de Loges"), n.getCombinationAuthorship().getAuthors());
    assertEquals("1881", n.getCombinationAuthorship().getYear());

    // if atoms are given they take precedence over the full name
    pnu = interpret("species", "Picea arlba Mill. 2121", "",null,
      null, "Abies", null, "alba", null, v
    );
    n = pnu.getName();
    assertEquals("Abies alba", n.getScientificName());
    assertEquals("Abies", n.getGenus());
    assertEquals("alba", n.getSpecificEpithet());
    assertNull(n.getAuthorship());
    assertTrue(n.getCombinationAuthorship().isEmpty());
    assertNull(n.getCombinationAuthorship().getYear());

    // if no authorship is given it needs to be rebuild
    pnu = interpret("species", "Abies alba Mill. and Desbrochers de Loges, 1881", "", "",
      "", "", null, null, null, v);
    n = pnu.getName();
    assertEquals("Abies alba", n.getScientificName());
    assertEquals("Abies", n.getGenus());
    assertEquals("alba", n.getSpecificEpithet());
    assertEquals("Mill. & Desbrochers de Loges, 1881", n.getAuthorship());
    assertEquals(List.of("Mill.", "Desbrochers de Loges"), n.getCombinationAuthorship().getAuthors());
    assertEquals("1881", n.getCombinationAuthorship().getYear());

    // if no authorahip is given it needs to be rebuild
    pnu = interpret("species", "Abies alba Mill. and Desbrochers de Loges, 1881", "",null,
      "", "", null, null, null, v);
    n = pnu.getName();
    assertEquals("Abies alba", n.getScientificName());
    assertEquals("Abies", n.getGenus());
    assertEquals("alba", n.getSpecificEpithet());
    assertEquals("Mill. & Desbrochers de Loges, 1881", n.getAuthorship());
    assertEquals(List.of("Mill.", "Desbrochers de Loges"), n.getCombinationAuthorship().getAuthors());
    assertEquals("1881", n.getCombinationAuthorship().getYear());

    // exclude taxon notes from authorship
    pnu = interpret("species", "Abies alba Mill. and Desbrochers de Loges, 1881 sensu Döring 1999", "",null,
      null, "", null, null, null, v);
    assertEquals("sensu Döring 1999", pnu.getTaxonomicNote());
    n = pnu.getName();
    assertEquals("Abies alba", n.getScientificName());
    assertEquals("Abies", n.getGenus());
    assertEquals("alba", n.getSpecificEpithet());
    assertEquals("Mill. & Desbrochers de Loges, 1881", n.getAuthorship());
    assertEquals(List.of("Mill.", "Desbrochers de Loges"), n.getCombinationAuthorship().getAuthors());
    assertEquals("1881", n.getCombinationAuthorship().getYear());

    pnu = interpret("species", "Abies alba", "Mill. and Desbrochers de Loges, 1881 sensu Döring 1999", null,
      null, "", null, null, null, v);
    assertEquals("sensu Döring 1999", pnu.getTaxonomicNote());
    n = pnu.getName();
    assertEquals("Abies alba", n.getScientificName());
    assertEquals("Abies", n.getGenus());
    assertEquals("alba", n.getSpecificEpithet());
    assertEquals("Mill. & Desbrochers de Loges, 1881", n.getAuthorship());
    assertEquals(List.of("Mill.", "Desbrochers de Loges"), n.getCombinationAuthorship().getAuthors());
    assertEquals("1881", n.getCombinationAuthorship().getYear());

    pnu = interpret("family", "", "Miller", null,
      "Asteraceae", "", null, null, null, v);
    assertNull(pnu.getTaxonomicNote());
    n = pnu.getName();
    assertEquals("Asteraceae", n.getScientificName());
    assertEquals("Asteraceae", n.getUninomial());
    assertEquals(Rank.FAMILY, n.getRank());
    assertNull(n.getGenus());
    assertNull(n.getSpecificEpithet());
    assertEquals("Miller", n.getAuthorship());
    assertEquals(List.of("Miller"), n.getCombinationAuthorship().getAuthors());
    assertNull(n.getCombinationAuthorship().getYear());

    // https://github.com/CatalogueOfLife/backend/issues/788
    pnu = interpret("species", "Lutzomyia (Helcocyrtomyia) osornoi", "(Ristorcelli & Van ty, 1941)", null,
      null, "Lutzomyia", "Helcocyrtomyia", "osornoi", null, v);
    assertNull(pnu.getTaxonomicNote());
    n = pnu.getName();
    assertEquals("Lutzomyia (Helcocyrtomyia) osornoi", n.getScientificName());
    assertNull(n.getUninomial());
    assertEquals(Rank.SPECIES, n.getRank());
    assertEquals("Lutzomyia", n.getGenus());
    assertEquals("Helcocyrtomyia", n.getInfragenericEpithet());
    assertEquals("osornoi", n.getSpecificEpithet());
    assertEquals("(Ristorcelli & Van ty, 1941)", n.getAuthorship());
    assertTrue(n.getCombinationAuthorship().isEmpty());
    assertEquals("1941", n.getBasionymAuthorship().getYear());
    assertEquals("Ristorcelli", n.getBasionymAuthorship().getAuthors().get(0));
    assertEquals("Van ty", n.getBasionymAuthorship().getAuthors().get(1));
    assertFalse(n.getBasionymAuthorship().hasExAuthors());

    // https://github.com/CatalogueOfLife/backend/issues/788
    pnu = interpret("superfamily", "Eucnidoideae ined.", "ined.", v);
    assertNull(pnu.getTaxonomicNote());
    n = pnu.getName();
    assertEquals("Eucnidoideae", n.getScientificName());
    assertEquals("ined.", n.getAuthorship());
    assertEquals("ined.", n.getNomenclaturalNote());
    assertEquals(Rank.SUPERFAMILY, n.getRank());
    assertEquals("Eucnidoideae", n.getUninomial());
    assertNull(n.getGenus());
    assertNull(n.getInfragenericEpithet());
    assertNull(n.getSpecificEpithet());
    assertTrue(n.getCombinationAuthorship().isEmpty());
    assertTrue(n.getCombinationAuthorship().isEmpty());
    assertTrue(n.getBasionymAuthorship().isEmpty());

    // https://github.com/CatalogueOfLife/backend/issues/788
    pnu = interpret(null, "Cerastium ligusticum subsp. granulatum", "(Huter et al.) P. D. Sell & Whitehead", v);
    assertNull(pnu.getTaxonomicNote());
    n = pnu.getName();
    assertEquals("Cerastium ligusticum subsp. granulatum", n.getScientificName());
    assertEquals("(Huter et al.) P. D. Sell & Whitehead", n.getAuthorship());
    assertNull(n.getNomenclaturalNote());
    assertEquals(Rank.SUBSPECIES, n.getRank());
    assertNull(n.getUninomial());
    assertEquals("Cerastium", n.getGenus());
    assertNull(n.getInfragenericEpithet());
    assertEquals("ligusticum", n.getSpecificEpithet());
    assertEquals("granulatum", n.getInfraspecificEpithet());
    assertEquals("(Huter et al.) P. D. Sell & Whitehead", n.getAuthorship());
    assertNull(n.getBasionymAuthorship().getYear());
    assertEquals("Huter", n.getBasionymAuthorship().getAuthors().get(0));
    assertEquals("al.", n.getBasionymAuthorship().getAuthors().get(1));
    assertEquals("P.D.Sell", n.getCombinationAuthorship().getAuthors().get(0));
    assertEquals("Whitehead", n.getCombinationAuthorship().getAuthors().get(1));

    // Odonata INCONSISTENT_AUTHORSHIP
    v = new VerbatimRecord();
    pnu = interpret("species", "Boyeria vinosa (Say, 1840)", "(Say, 1840)",null,
      null, "Boyeria", null, "vinosa", null, v);
    assertNull(pnu.getTaxonomicNote());
    n = pnu.getName();
    // a year is citation style shared across codes and implies no code
    assertEquals(Set.of(), v.getIssues());

    // explicit unranked should stay: https://github.com/CatalogueOfLife/backend/issues/1136
    pnu = interpret("no rank", "cellular organisms", null, v);
    n = pnu.getName();
    assertEquals("Cellular organisms", n.getScientificName());
    assertEquals(Rank.UNRANKED, n.getRank());
    assertEquals("Cellular", n.getGenus());
    assertEquals("organisms", n.getSpecificEpithet());
    assertNull(n.getAuthorship());
    assertTrue(n.getCombinationAuthorship().isEmpty());
    assertNull(n.getCombinationAuthorship().getYear());

    // empty/missing rank for informal multi-word names (e.g. ENA DwCA "cellular organisms") must not infer SPECIES
    pnu = interpret(null, "cellular organisms", null, v);
    n = pnu.getName();
    assertEquals(Rank.UNRANKED, n.getRank());

    // infer rank for indet names - otherwise we loose the rank part of the name
    pnu = interpret(null, "Abies sp.", null, v);
    n = pnu.getName();
    assertEquals(Rank.SPECIES, n.getRank());

    // daggers should be removed from name parts, not just entire names
    // https://github.com/CatalogueOfLife/data/issues/417
    pnu = interpret("species", null, "Hamilton, 1990",null,
      null, "Acixiites†", null, "costalis", null, null,
      null, null, null, "original combination, valid: Yes", v);
    n = pnu.getName();
    assertEquals("Acixiites costalis", n.getScientificName());
    assertEquals("Acixiites", n.getGenus());
    assertEquals("costalis", n.getSpecificEpithet());
    assertEquals("Hamilton, 1990", n.getAuthorship());
    assertEquals(Authorship.yearAuthors("1990", "Hamilton"), n.getCombinationAuthorship());
    assertTrue(n.getBasionymAuthorship().isEmpty());
    assertTrue(pnu.isExtinct());

    pnu = interpret("species", null, "Hamilton, 1990",null,
      null, "Acixiites", null, "costalis †", null, v);
    n = pnu.getName();
    assertEquals("Acixiites costalis", n.getScientificName());
    assertEquals("Acixiites", n.getGenus());
    assertEquals("costalis", n.getSpecificEpithet());
    assertEquals("Hamilton, 1990", n.getAuthorship());
    assertEquals(Authorship.yearAuthors("1990", "Hamilton"), n.getCombinationAuthorship());
    assertTrue(n.getBasionymAuthorship().isEmpty());
    assertTrue(pnu.isExtinct());

    pnu = interpret(null, "Leucophyta R. Br.", null, null,
      null, null, null, null, null, null,
      null, null,"botanical", null, v);
    n = pnu.getName();
    assertEquals("Leucophyta", n.getScientificName());
    assertEquals("R.Br.", n.getAuthorship());
    assertEquals("Leucophyta", n.getUninomial());
    assertNull(n.getGenus());
    assertNull(n.getSpecificEpithet());
    assertEquals(Rank.UNRANKED, n.getRank());

    // https://github.com/CatalogueOfLife/testing/issues/195
    ib.settings.enable(Setting.EPITHET_ADD_HYPHEN);
    pnu = interpret(null, null, null, null,
      null,"Cosmopterix", null, "sancti vincentii", null, null,
      null, null,"botanical", null,v);
    n = pnu.getName();
    assertEquals("Cosmopterix sancti-vincentii", n.getScientificName());
    assertNull(n.getAuthorship());
    assertNull(n.getUninomial());
    assertEquals("Cosmopterix", n.getGenus());
    assertEquals("sancti-vincentii", n.getSpecificEpithet());

    // https://github.com/CatalogueOfLife/data/issues/431
    ib.settings.disable(Setting.EPITHET_ADD_HYPHEN);
    pnu = interpret(null, "Asplenium × mitsutae Viane & Reichst.", "Viane & Reichst.", null,
      null, "Asplenium", null, "× mitsutae", null, null,
      null, null, "botanical", null, v);
    n = pnu.getName();
    assertEquals("Asplenium × mitsutae", n.getScientificName());
    assertEquals("Viane & Reichst.", n.getAuthorship());
    assertNull(n.getUninomial());
    assertEquals("Asplenium", n.getGenus());
    assertEquals("mitsutae", n.getSpecificEpithet());
    assertEquals(Set.of(NamePart.SPECIFIC), n.getNotho());

    pnu = interpret("Species", "Cambarus Uhleri", "Faxon, 1884", "1884",
      null, "Cambarus", null, "Uhleri", null, null,
      null, null, "ICZN", null, v
    );
    n = pnu.getName();
    assertEquals("Cambarus uhleri", n.getScientificName());
    assertEquals("Faxon, 1884", n.getAuthorship());
    assertNull(n.getUninomial());
    assertEquals("Cambarus", n.getGenus());
    assertEquals("uhleri", n.getSpecificEpithet());
    assertEquals(Rank.SPECIES, n.getRank());
    assertNull(n.isOriginalSpelling());
    assertTrue(n.getNotho().isEmpty());

    // doubtful genus
    pnu = interpret(null, "[Cambarus] uhleri", "Faxon, 1884", null,
      null, null, null, null, null, v
    );
    n = pnu.getName();
    assertEquals("Cambarus uhleri", n.getScientificName());
    assertEquals("Faxon, 1884", n.getAuthorship());
    assertNull(n.getUninomial());
    assertEquals("Cambarus", n.getGenus());
    assertEquals("uhleri", n.getSpecificEpithet());
    assertEquals(Rank.SPECIES, n.getRank());
    assertTrue(v.contains(Issue.DOUBTFUL_NAME));
    assertTrue(n.getNotho().isEmpty());

    // atomised
    pnu = interpret(null, "[Cambarus] uhleri", "Faxon, 1884", null,
      null, "[Cambarus]", null, "uhleri", null, null,
      null, null, "ICZN", null, v
    );
    n = pnu.getName();
    assertEquals("Cambarus uhleri", n.getScientificName());
    assertEquals("Faxon, 1884", n.getAuthorship());
    assertNull(n.getUninomial());
    assertEquals("Cambarus", n.getGenus());
    assertEquals("uhleri", n.getSpecificEpithet());
    assertEquals(Rank.SPECIES, n.getRank());
    assertTrue(v.contains(Issue.DOUBTFUL_NAME));
    assertTrue(n.getNotho().isEmpty());

    // [sic] and corrig.
    // fully parsed
    pnu = interpret(null, "Cambarus uhleri [sic]", "Faxon, 1884", v);
    n = pnu.getName();
    assertEquals("Cambarus uhleri", n.getScientificName());
    assertEquals("Faxon, 1884", n.getAuthorship());
    assertNull(n.getUninomial());
    assertEquals("Cambarus", n.getGenus());
    assertEquals("uhleri", n.getSpecificEpithet());
    assertEquals(Rank.SPECIES, n.getRank());
    assertTrue(n.isOriginalSpelling());
    assertTrue(n.getNotho().isEmpty());

    // atoms
    pnu = interpret(null, "Cambarus uhleri [sic]", "Faxon, 1884", null,
      null, "Cambarus", null, "uhleri", null, v
    );
    n = pnu.getName();
    assertEquals("Cambarus uhleri", n.getScientificName());
    assertEquals("Faxon, 1884", n.getAuthorship());
    assertNull(n.getUninomial());
    assertEquals("Cambarus", n.getGenus());
    assertEquals("uhleri", n.getSpecificEpithet());
    assertEquals(Rank.SPECIES, n.getRank());
    assertNull(n.isOriginalSpelling()); // not present in atoms
    assertTrue(n.getNotho().isEmpty());

    pnu = interpret(null, "Cambarus uhleri [sic]", "Faxon, 1884", null,
      null, "Cambarus", null, "uhleri", null,
      null,null,"true",null,null, v
    );
    n = pnu.getName();
    assertEquals("Cambarus uhleri", n.getScientificName());
    assertEquals("Faxon, 1884", n.getAuthorship());
    assertNull(n.getUninomial());
    assertEquals("Cambarus", n.getGenus());
    assertEquals("uhleri", n.getSpecificEpithet());
    assertEquals(Rank.SPECIES, n.getRank());
    assertTrue(n.isOriginalSpelling());
    assertTrue(n.getNotho().isEmpty());

    pnu = interpret(null, "Cambarus uhleri", "Faxon, 1884", null,
      null, null, null, null, null,
      null,null,"true",null,null, v
    );
    n = pnu.getName();
    assertEquals("Cambarus uhleri", n.getScientificName());
    assertEquals("Faxon, 1884", n.getAuthorship());
    assertNull(n.getUninomial());
    assertEquals("Cambarus", n.getGenus());
    assertEquals("uhleri", n.getSpecificEpithet());
    assertEquals(Rank.SPECIES, n.getRank());
    assertTrue(n.isOriginalSpelling());
    assertTrue(n.getNotho().isEmpty());

    // various degree of author atomisations for: Abies alba (Bring. ex DC) Miller & TC Jordan, 1849
    pnu = interpret("species", "Picea", "(Bring. ex DC) Miller & TC Jordan, 1849", null,
      null, "Abies", null, "alba", null,null,
      null, null, null, null, null, null,
      null, null, null, null, v
    );
    assertAbiesAlba(pnu, v);

    pnu = interpret("species", null, null, null,
      null, "Abies", null, "alba", null, null,
      "Miller|TC Jordan", null, "1849", "DC", "Bring.", null,
      null, null, null, null, v
    );
    assertAbiesAlba(pnu, v);

    pnu = interpret("species", null, null, null,
      null, "Abies", null, "alba", null, null,
      "Miller | TC  Jordan", null, "1849", "DC", "Bring.", null,
      null, null, null, null, v
    );
    assertAbiesAlba(pnu, v);

    // https://github.com/CatalogueOfLife/backend/issues/1059
    pnu = interpret("subspecies", "Malaraeus arvicolae furkotensis", "Rosicky, 1955", "1955",
      null, "Malaraeus", null, "arvicolae", "furkotensis", null,
      null, null, null, null, null, null,
      null, null, "zoological", null, v
    );
    n = pnu.getName();
    assertEquals("Malaraeus arvicolae furkotensis", n.getScientificName());
    assertEquals("Malaraeus", n.getGenus());
    assertNull(n.getInfragenericEpithet());
    assertEquals("arvicolae", n.getSpecificEpithet());
    assertEquals("furkotensis", n.getInfraspecificEpithet());
    assertEquals("Rosicky, 1955", n.getAuthorship());
    assertEquals(List.of("Rosicky"), n.getCombinationAuthorship().getAuthors());
    assertEquals("1955", n.getCombinationAuthorship().getYear());
    assertFalse(n.getBasionymAuthorship().hasAuthors());
    assertFalse(n.getBasionymAuthorship().hasExAuthors());
    assertNull(n.getBasionymAuthorship().getYear());
    assertFalse(v.hasIssues());

    // https://github.com/CatalogueOfLife/data/issues/630
    pnu = interpret("species", "Sepidium capricorne Desbrochers des Loges, 1881", "Desbrochers des Loges, 1881", null,
      null, "Sepidium", null, null, null, null,
      null, null, null, null, null, null,
      null, null, "zoological", null, v
    );
    n = pnu.getName();
    assertEquals("Sepidium capricorne", n.getScientificName());
    assertEquals("Sepidium", n.getGenus());
    assertNull(n.getInfragenericEpithet());
    assertEquals("capricorne", n.getSpecificEpithet());
    assertNull(n.getInfraspecificEpithet());
    assertEquals("Desbrochers des Loges, 1881", n.getAuthorship());
    assertEquals(List.of("Desbrochers des Loges"), n.getCombinationAuthorship().getAuthors());
    assertEquals("1881", n.getCombinationAuthorship().getYear());
    assertFalse(n.getBasionymAuthorship().hasAuthors());
    assertFalse(n.getBasionymAuthorship().hasExAuthors());
    assertNull(n.getBasionymAuthorship().getYear());
    assertFalse(v.hasIssues());
  }

  /**
   * Author atoms with a year but no author: ColDP records with a combinationAuthorshipYear and no
   * combinationAuthorship. Rendering them threw a NullPointerException, which fails the entire import -
   * found for 90k ColDP records of ChecklistBank by the interpreter corpus.
   */
  @Test
  public void authorAtomsWithYearOnly() throws Exception {
    VerbatimRecord v = new VerbatimRecord();
    var n = interpret("species", "Colobaea beckeri", "(Hendel 1902) 1902", null,
      null, "Colobaea", null, "beckeri", null, null,
      null, null, "1902", "Hendel", null, "1902",
      null, null, "zoological", null, v).getName();
    assertEquals("Colobaea beckeri", n.getScientificName());
    assertEquals(List.of(), n.getCombinationAuthorship().getAuthors());
    assertEquals(List.of(), n.getCombinationAuthorship().getExAuthors());
    assertEquals("1902", n.getCombinationAuthorship().getYear());
    assertEquals(List.of("Hendel"), n.getBasionymAuthorship().getAuthors());
    assertEquals("(Hendel, 1902) 1902", n.getAuthorship());

    // no basionym atoms at all
    n = interpret("species", "Colobaea beckeri", null, null,
      null, "Colobaea", null, "beckeri", null, null,
      "Hendel", null, null, null, null, null,
      null, null, "zoological", null, v).getName();
    assertEquals(List.of(), n.getBasionymAuthorship().getAuthors());
    assertEquals("Hendel", n.getAuthorship());
  }

  /**
   * A year within a published year range is no conflict, see https://github.com/CatalogueOfLife/backend/issues/1397
   */
  @Test
  public void publishedYearRange() throws Exception {
    for (String range : new String[]{"1880-1887", "1880-87"}) {
      VerbatimRecord v = new VerbatimRecord();
      var n = interpret("species", "Abies alba", "Mill., 1885", range, null, null, null, null, null, v).getName();
      assertEquals(1880, (int) n.getPublishedInYear());
      assertFalse(range, v.contains(Issue.PUBLISHED_YEAR_CONFLICT));

      v = new VerbatimRecord();
      interpret("species", "Abies alba", "Mill., 1890", range, null, null, null, null, null, v);
      assertTrue(range, v.contains(Issue.PUBLISHED_YEAR_CONFLICT));
    }

    VerbatimRecord v = new VerbatimRecord();
    interpret("species", "Abies alba", "Mill., 1886", "1885", null, null, null, null, null, v);
    assertTrue(v.contains(Issue.PUBLISHED_YEAR_CONFLICT));
  }

  /**
   * A nothospecies of a nothogenus carries a hybrid marker on both its genus and its epithet atom, and an explicit notho
   * term can only name one of them. Neither may drop the other, see https://github.com/CatalogueOfLife/backend/issues/1398
   */
  @Test
  public void hybridGenusAndEpithetAtoms() throws Exception {
    for (String notho : new String[]{null, "specific", "generic"}) {
      VerbatimRecord v = new VerbatimRecord();
      var n = interpret("species", "× Apseudathyrium × reichsteinii", null, null,
        null, "× Apseudathyrium", null, "× reichsteinii", null, null,
        notho, null, "botanical", null, v).getName();
      assertEquals("Apseudathyrium", n.getGenus());
      assertEquals("reichsteinii", n.getSpecificEpithet());
      assertEquals(Set.of(NamePart.GENERIC, NamePart.SPECIFIC), n.getNotho());
      assertEquals("× Apseudathyrium × reichsteinii", n.getScientificName());
    }
  }

  /**
   * A hybrid marker on a uninomial atom marks the generic name part as the hybrid, as it does on a genus atom.
   */
  @Test
  public void hybridUninomialAtom() throws Exception {
    VerbatimRecord v = new VerbatimRecord();
    var n = interpret("genus", null, "P.Fourn.", null,
      "× Agropogon", null, null, null, null, v).getName();
    assertEquals("Agropogon", n.getUninomial());
    assertEquals(Set.of(NamePart.GENERIC), n.getNotho());
    assertEquals("P.Fourn.", n.getAuthorship());
  }

  /**
   * Only an epithet made of several words is a multi word epithet that gets hyphenated.
   */
  @Test
  public void singleWordEpithetIsNoMultiWordEpithet() throws Exception {
    ib.settings.enable(Setting.EPITHET_ADD_HYPHEN);
    VerbatimRecord v = new VerbatimRecord();
    var n = interpret("species", null, null, null,
      null, "Cosmopterix", null, "pulchrimella", null, v).getName();
    assertEquals("Cosmopterix pulchrimella", n.getScientificName());
    assertFalse(v.contains(Issue.MULTI_WORD_EPITHET));
  }

  /**
   * An epithet atom holding nothing but an extinct dagger must not end the interpretation with an exception.
   */
  @Test
  public void daggerOnlyEpithet() throws Exception {
    VerbatimRecord v = new VerbatimRecord();
    var pnu = interpret("species", null, null, null,
      null, "Abies", null, "†", null, v);
    assertTrue(pnu.isExtinct());
    assertEquals("Abies", pnu.getName().getGenus());
    assertNull(pnu.getName().getSpecificEpithet());
  }

  /**
   * The authorship of an atomised name is parsed together with the name rebuilt from the atoms, like a scientific
   * name with its authorship. Its style implies no nomenclatural code.
   */
  @Test
  public void atomisedNameWithAuthorship() throws Exception {
    VerbatimRecord v = new VerbatimRecord();
    var n = interpret("subspecies", null, "(Huter et al.) P. D. Sell & Whitehead", null,
      null, "Cerastium", null, "ligusticum", "granulatum", v).getName();
    assertNull(n.getCode());
    assertEquals("Cerastium ligusticum subsp. granulatum", n.getScientificName());
    assertEquals("(Huter et al.) P. D. Sell & Whitehead", n.getAuthorship());
    assertEquals(List.of("P.D.Sell", "Whitehead"), n.getCombinationAuthorship().getAuthors());
    assertEquals(List.of("Huter", "al."), n.getBasionymAuthorship().getAuthors());
  }

  /**
   * Abies alba (Bring. ex DC) Miller & TC Jordan, 1849
   */
  void assertAbiesAlba(ParsedNameUsage pnu, IssueContainer v) {
    var n = pnu.getName();
    assertEquals("Abies alba", n.getScientificName());
    assertEquals("Abies", n.getGenus());
    assertNull(n.getInfragenericEpithet());
    assertEquals("alba", n.getSpecificEpithet());
    assertNull(n.getInfraspecificEpithet());

    assertEquals("(Bring. ex DC) Miller & TC Jordan, 1849", n.getAuthorship());
    assertEquals(List.of("Miller", "TC Jordan"), n.getCombinationAuthorship().getAuthors());
    assertEquals("1849", n.getCombinationAuthorship().getYear());
    assertEquals(List.of("DC"), n.getBasionymAuthorship().getAuthors());
    assertEquals(List.of("Bring."), n.getBasionymAuthorship().getExAuthors());
    assertNull(n.getBasionymAuthorship().getYear());

    assertFalse(v.hasIssues());
  }

  /**
   * A code the parser inferred is not marked as given, so the import can still decide it from the final classification.
   * https://github.com/CatalogueOfLife/backend/issues/1624
   */
  @Test
  public void inferredCode() {
    VerbatimRecord v = new VerbatimRecord();
    // a named hybrid is botanical
    var pnu = interpret("species", "Abies ×borisii-regis", "Mattf.", v);
    assertEquals(NomCode.BOTANICAL, pnu.getName().getCode());
    assertFalse(pnu.isCodeGiven());
    assertTrue(v.contains(Issue.NOMENCLATURAL_CODE_INFERRED));

    // a code of the record is given
    v = new VerbatimRecord();
    pnu = interpret("subspecies", "Abies cilicica subsp. isaurica", "Coode & Cullen, 1965", null,
      null, null, null, null, null, null,
      null, null, "botanical", null, v);
    assertEquals(NomCode.BOTANICAL, pnu.getName().getCode());
    assertTrue(pnu.isCodeGiven());
    assertFalse(v.contains(Issue.NOMENCLATURAL_CODE_INFERRED));

    // no code at all is not flagged
    v = new VerbatimRecord();
    pnu = interpret("species", "Abies alba", "Mill.", v);
    assertNull(pnu.getName().getCode());
    assertFalse(v.contains(Issue.NOMENCLATURAL_CODE_INFERRED));

    // so is the code of the dataset settings, also for a copy of the interpreter with another code
    var botIb = ib.withCode(NomCode.BOTANICAL);
    pnu = botIb.interpret("1", "subspecies", null, "Abies cilicica subsp. isaurica", "Coode & Cullen, 1965", null,
      null, null, null, null, null, null,
      null, null, null, null, null, null,
      null, null, null, null,
      null, null, null, null, new VerbatimRecord()).get();
    assertEquals(NomCode.BOTANICAL, pnu.getName().getCode());
    assertEquals("Abies cilicica subsp. isaurica Coode & Cullen, 1965", pnu.getName().getLabel());
    assertTrue(pnu.isCodeGiven());
  }

  ParsedNameUsage interpretDeclared(String rank, String sciname, String authorship, String type, String genus, String species,
                                    VerbatimRecord v) {
    v.setTerms(vmap(ColdpTerm.type, type));
    return ib.interpret("1", rank, null,
      sciname, authorship, null,
      null, genus, null, species, null, null,
      null, null, null, null, null, null,
      null, null, null, null,
      ColdpTerm.type, null, null, null, v
    ).get();
  }

  /**
   * Informal labels a source declares not to be parsed, https://github.com/CatalogueOfLife/checklistbank/issues/1769
   */
  @Test
  public void declaredNameType() throws Exception {
    // parsed as the species Large mammal without a declared type
    var v = new VerbatimRecord();
    var pnu = interpretDeclared("unranked", "Large mammal", null, null, null, null, v);
    assertEquals(NameType.SCIENTIFIC, pnu.getName().getType());
    assertEquals("mammal", pnu.getName().getSpecificEpithet());

    v = new VerbatimRecord();
    pnu = interpretDeclared("unranked", "Large  mammal ", null, "other", null, null, v);
    Name n = pnu.getName();
    assertEquals(NameType.OTHER, n.getType());
    assertEquals(Rank.UNRANKED, n.getRank());
    assertEquals("Large mammal", n.getScientificName());
    assertEquals("Large mammal", n.getLabel());
    assertFalse(n.isParsed());
    assertNull(n.getAuthorship());
    assertTrue(v.getIssues().isEmpty());

    // the given rank stays, the authorship is kept unparsed and so are atoms ignored
    v = new VerbatimRecord();
    pnu = interpretDeclared("species", "Large mammal", "sensu Smith", "unparsed", "Large", "mammal", v);
    n = pnu.getName();
    assertEquals(NameType.OTHER, n.getType());
    assertEquals(Rank.SPECIES, n.getRank());
    assertEquals("Large mammal", n.getScientificName());
    assertEquals("sensu Smith", n.getAuthorship());
    assertFalse(n.isParsed());

    // a declared parsable type leaves it to the parser
    v = new VerbatimRecord();
    pnu = interpretDeclared(null, "Abies alba Mill.", null, "scientific", null, null, v);
    assertEquals(NameType.SCIENTIFIC, pnu.getName().getType());
    assertEquals("alba", pnu.getName().getSpecificEpithet());
    assertEquals(Rank.SPECIES, pnu.getName().getRank());

    // an unreadable type is flagged and ignored
    v = new VerbatimRecord();
    pnu = interpretDeclared(null, "Abies alba Mill.", null, "fancy", null, null, v);
    assertEquals(NameType.SCIENTIFIC, pnu.getName().getType());
    assertTrue(v.contains(Issue.NAME_TYPE_INVALID));
  }
}
