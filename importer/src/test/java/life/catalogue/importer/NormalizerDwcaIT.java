package life.catalogue.importer;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.*;
import life.catalogue.api.vocab.area.GenericArea;
import life.catalogue.api.vocab.area.Country;
import life.catalogue.api.vocab.area.Gazetteer;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.importer.store.model.NameData;
import life.catalogue.importer.store.model.UsageData;

import org.gbif.dwc.terms.DwcTerm;
import org.gbif.dwc.terms.GbifTerm;
import org.gbif.nameparser.api.Authorship;
import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.net.URI;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Ignore;
import org.junit.jupiter.api.Disabled;
import org.junit.Test;

import com.google.common.collect.Maps;
import com.google.common.collect.Sets;

import static org.junit.Assert.*;

/**
 *
 */
public class NormalizerDwcaIT extends NormalizerITBase {
  
  
  public NormalizerDwcaIT() {
    super(DataFormat.DWCA);
  }

  /**
   * Implicit higher taxa built from the denormalised classification are parsed like any other name,
   * but the parser issues used to be thrown away. The genus column here reads "Pic?ea", which the
   * parser silently repairs to "Picea" while only reporting it as a QUESTION_MARKS_REMOVED warning,
   * so the created genus must carry that issue on its own verbatim record.
   */
  @Test
  public void denormedClassificationNameIssues() throws Exception {
    normalize(61);

    UsageData g = byName(Rank.GENUS, "Picea");
    assertEquals(Origin.DENORMED_CLASSIFICATION, g.usage.getOrigin());
    Name n = g.usage.getName();
    assertEquals("Picea", n.getScientificName());

    VerbatimRecord v = store.getVerbatim(n.getVerbatimKey());
    assertNotNull("implicit names must have a verbatim record to hold issues", v);
    assertTrue(v.contains(Issue.QUESTION_MARKS_REMOVED));

    // the species itself is untouched and keeps its own real verbatim record
    UsageData sp = byName(Rank.SPECIES, "Picea abies");
    assertEquals(Origin.SOURCE, sp.usage.getOrigin());
    assertFalse(store.getVerbatim(sp.usage.getName().getVerbatimKey()).contains(Issue.QUESTION_MARKS_REMOVED));
  }

  /**
   * The same for an acceptedNameUsage given as a bare name string, which DwcaInserter has to materialize
   * as an implicit usage. "Pic?ea abies" is repaired to "Picea abies" by the parser with nothing but a
   * QUESTION_MARKS_REMOVED warning to show for it.
   */
  @Test
  public void verbatimAcceptedNameIssues() throws Exception {
    normalize(62);

    UsageData acc = byName(Rank.SPECIES, "Picea abies");
    assertEquals(Origin.VERBATIM_ACCEPTED, acc.usage.getOrigin());
    Name n = acc.usage.getName();

    VerbatimRecord v = store.getVerbatim(n.getVerbatimKey());
    assertNotNull("implicit names must have a verbatim record to hold issues", v);
    assertTrue(v.contains(Issue.QUESTION_MARKS_REMOVED));

    // the synonym record itself must not be blamed for the accepted names spelling
    UsageData syn = byName(Rank.SPECIES, "Pinus abies");
    assertFalse(store.getVerbatim(syn.usage.getVerbatimKey()).contains(Issue.QUESTION_MARKS_REMOVED));
  }

  /**
   * IRMNG dwca test data with same references with same identifier for multiple taxa.
   * References should get normalised, but all duplicates be present as foreign keys on the taxa.
   */
  @Test
  public void testIrmngRefDupes() throws Exception {
    normalize(49);

    UsageData u = usageByID("urn:lsid:irmng.org:taxname:6");
    var n = store.name(u);
    assertTrue(u.isTaxon());
    Taxon t = (Taxon)u.usage;

    assertEquals(6, t.getReferenceIds().size());
    var refIds = Set.copyOf(t.getReferenceIds());
    assertEquals(6, refIds.size()); // all unique

    assertTrue(refIds.contains("10.1111/j.1469-185x.1998.tb00030.x"));
    assertTrue(refIds.contains("10.1371/journal.pone.0119248"));
    assertTrue(refIds.contains("10.1073/pnas.87.12.4576"));
    assertTrue(refIds.contains("10.1099/00207713-52-1-7"));

    u = usageByID("urn:lsid:irmng.org:taxname:7");
    n = store.name(u);
    assertEquals("10.1016/0303-2647(81)90050-2", n.getName().getPublishedInId()); // normalised DOI
  }

  /**
   * No synonym - pro parte or not - may point at another synonym once the normalizer has run.
   * The proParteAcceptedIDs are taken verbatim from the source and can point at other synonyms.
   * They must be relinked to those synonyms accepted taxa, otherwise supplementary data (distributions etc.)
   * gets moved onto a synonym which validateAndDefaults then rejects, aborting the entire import.
   * See the "no distributions check failed for Synonym" failure on the Brazilian fauna catalogue.
   *
   * Dataset 58: synonyms 200 and 300 reference each other as a pro parte accepted, while their
   * own accepted taxa are 100 and 110 respectively.
   */
  @Test
  public void testProParteSynonymTarget() throws Exception {
    normalize(58);

    // INVARIANT: after normalization no synonym may point at another synonym, neither via its accepted
    // parent nor via a pro parte accepted id.
    store.usages().allSynonyms().forEach(syn -> {
      var p = store.usages().parent(syn);
      if (p != null) {
        assertTrue("synonym " + syn.getId() + " has a synonym as accepted parent " + p.getId(), p.isTaxon());
      }
      for (String accID : syn.proParteAcceptedIDs) {
        var acc = store.usages().objByID(accID);
        assertNotNull("pro parte accepted " + accID + " of synonym " + syn.getId() + " is missing", acc);
        assertTrue("synonym " + syn.getId() + " has a synonym as pro parte accepted " + accID, acc.isTaxon());
      }
      assertTrue("synonym " + syn.getId() + " retained/received distributions", syn.distributions.isEmpty());
    });

    // the pro parte links pointing at the other synonym got relinked to that synonyms accepted taxon
    assertEquals(Set.of("110"), usageByID("200").proParteAcceptedIDs);
    assertEquals(Set.of("100"), usageByID("300").proParteAcceptedIDs);

    // each synonyms distribution moved to all of its accepted taxa (own parent + pro parte)
    assertEquals(2, usageByID("100").distributions.size());
    assertEquals(2, usageByID("110").distributions.size());
  }

  @Test
  public void testFks() throws Exception {
    normalize(43);

    UsageData t3 = usageByID("ns:3");
    assertEquals("Insecta", t3.usage.getName().getLabel());
    assertEquals(1, t3.vernacularNames.size());
    assertEquals("Insects", t3.vernacularNames.get(0).getName());
    assertEquals(List.of(new Identifier("zoobank","1234")), t3.usage.getName().getIdentifier());
    assertEquals(t3.getId(), t3.usage.getName().getId());

    var parents = store.usages().parents(t3);
    assertEquals(2, parents.size());
    assertEquals("Arthropoda", store.nameUsage(parents.get(0)).nd.getName().getLabel());

    UsageData t4 = usageByID("ns:4");
    assertEquals("Rhyniognatha hirsti", t4.usage.getName().getLabel());
    assertEquals(List.of(new Identifier("zoobank","1234567")), t4.usage.getName().getIdentifier());
    assertEquals(t4.getId(), t4.usage.getName().getId());
    assertEquals(0, t4.vernacularNames.size());

    int counter = 0;
    for (var tm : store.typeMaterial().values()) {
      counter++;
      assertEquals(1, tm.getNames().size());
      assertEquals(tm.getNames().get(0).getNameId(), t4.getId());
    }
    assertEquals(2, counter);

    var rels = store.names().relations(t4.nameID);
    assertEquals(1, rels.size());
    for (var rel : rels) {
      assertNotNull(rel.getType());
      assertEquals(rel.getNameId(), t4.getId());
      assertEquals(rel.getRelatedNameId(), t3.getId());
    }

    store.verbatimList(ColdpTerm.NameRelation).forEach(v -> {
      if (v.getRaw(ColdpTerm.relatedNameID).equals("3")) {
        assertTrue(v.contains(Issue.NAME_ID_INVALID));
      } else {
        assertFalse(v.hasIssues());
      }
    });
  }

  /**
   * The GBIF types and specimen extension holds type specimens and type names, #1071
   */
  @Test
  public void typesAndSpecimen() throws Exception {
    normalize(15);

    // holotype of Achillea ptarmica
    UsageData ptarmica = usageByID("2770");
    assertEquals(1, store.typeMaterial().size());
    TypeMaterial tm = store.typeMaterial().values().iterator().next();
    assertEquals(1, tm.getNames().size());
    assertEquals(ptarmica.nameID, tm.getNames().get(0).getNameId());
    assertEquals(TypeStatus.HOLOTYPE, tm.getNames().get(0).getStatus());
    assertEquals("original designation; designated by Mi.Ranke", tm.getRemarks());
    assertNotNull(tm.getReferenceId());
    assertEquals("my beloved text book", store.references().get(tm.getReferenceId()).getCitation());

    // Achillea millefolium is the type species of Achillea
    UsageData achillea = usageByID("770");
    NameData millefolium = nameByID("2768");
    assertEquals("Achillea millefolium", millefolium.getName().getScientificName());
    var rels = store.names().relations(achillea.nameID);
    assertEquals(1, rels.size());
    NameRelation rel = rels.get(0);
    assertEquals(NomRelType.TYPE, rel.getType());
    assertEquals(achillea.nameID, rel.getNameId());
    assertEquals(millefolium.getId(), rel.getRelatedNameId());
    assertEquals("designated by M.Döring", rel.getRemarks());

    // the implicit higher taxa have verbatim records without a row type
    assertEquals(2, store.verbatimList(GbifTerm.TypesAndSpecimen)
      .peek(v -> assertFalse(v.contains(Issue.NOT_INTERPRETED)))
      .count());
  }

  @Test
  public void testBdjCsv() throws Exception {
    normalize(17);

    UsageData t = usageByID("1099-sp16");
    assertFalse(t.isSynonym());
    assertEquals("Pinus palustris Mill.", t.usage.getName().getLabel());
    assertEquals(URI.create("http://dx.doi.org/10.3897/BDJ.2.e1099"), t.asTaxon().getLink());
  }
  
  @Test
  public void testPublishedIn() throws Exception {
    normalize(0);
    
    for (Reference r : store.references()) {
      System.out.println(r);
    }

    UsageData trametes_modesta = usageByID("324805");
    assertFalse(trametes_modesta.isSynonym());

    Reference pubIn = store.references().get(trametes_modesta.usage.getName().getPublishedInId());
    assertEquals("Norw. Jl Bot. 19: 236 (1972)", pubIn.getCitation());
    assertNotNull(pubIn.getId());

    UsageData Polystictus_substipitatus = usageByID("140283");
    assertTrue(Polystictus_substipitatus.isSynonym());
    assertTrue(Polystictus_substipitatus.asSynonym().getStatus().isSynonym());
    pubIn = store.references().get(Polystictus_substipitatus.usage.getName().getPublishedInId());
    assertEquals("Syll. fung. (Abellini) 21: 318 (1912)", pubIn.getCitation());

    UsageData Polyporus_modestus = usageByID("198666");
    assertTrue(Polyporus_modestus.isSynonym());
    assertTrue(Polyporus_modestus.asSynonym().getStatus().isSynonym());
    pubIn = store.references().get(Polyporus_modestus.usage.getName().getPublishedInId());
    assertEquals("Linnaea 5: 519 (1830)", pubIn.getCitation());
  }
  
  @Test
  public void testSupplementary() throws Exception {
    normalize(24);
    
    // verify results
    // check species name
    UsageData t = usageByID("1000");
    assertEquals("Crepis pulchra", t.usage.getName().getScientificName());

    // check vernaculars
    Map<String, String> expV = Maps.newHashMap();
    expV.put("deu", "Schöner Pippau");
    expV.put("eng", "smallflower hawksbeard");
    assertEquals(expV.size(), t.vernacularNames.size());
    for (VernacularName vn : t.vernacularNames) {
      assertEquals(expV.remove(vn.getLanguage()), vn.getName());
    }
    assertTrue(expV.isEmpty());

    // check distributions
    List<Distribution> expD = PgImportIT.expectedDwca24Distributions();

    assertEquals(expD.size(), t.distributions.size());
    // remove keys before we check equality
    t.distributions.forEach(d -> {
      d.setKey(null);
      d.setVerbatimKey(null);
    });
    Set<Distribution> imported = Sets.newHashSet(t.distributions);
    Set<Distribution> expected = Sets.newHashSet(expD);

    Sets.SetView<Distribution> diff = Sets.difference(expected, imported);
    for (Distribution d : diff) {
      System.out.println(d);
    }
    assertEquals(expected, imported);
  }
  
  @Test
  public void chainedBasionyms() throws Exception {
    normalize(28);

    // verify results
    // 1->2->1
    // should be: 1->2
    NameData t1 = nameByID("1");
    NameData t2 = nameByID("2");

    assertEquals(1, t1.getRelations(NomRelType.BASIONYM).size());
    assertEquals(0, t2.getRelations(NomRelType.BASIONYM).size());
    assertEquals(t2.getId(), t1.getRelation(NomRelType.BASIONYM).getToID());

    NameData t10 = nameByID("10");
    NameData t11 = nameByID("11");
    NameData t12 = nameByID("12");
    NameData t13 = nameByID("13");

    // 10->11->12->10, 13->11->12->10->11
    // expected as we sanitize sorted by id:
    // 12->10, 13->11
    assertEquals(0, t10.getRelations(NomRelType.BASIONYM).size());
    assertEquals(0, t11.getRelations(NomRelType.BASIONYM).size());
    assertEquals(1, t12.getRelations(NomRelType.BASIONYM).size());
    assertEquals(1, t13.getRelations(NomRelType.BASIONYM).size());
    assertEquals(t10.getId(), t12.getRelation(NomRelType.BASIONYM).getToID());
    assertEquals(t11.getId(), t13.getRelation(NomRelType.BASIONYM).getToID());
  }
  
  /**
   * https://github.com/Sp2000/colplus-backend/issues/69
   */
  @Test
  public void testIcznLists() throws Exception {
    normalize(26);
    
    // verify results
    // check species name
    UsageData t = usageByID("10156");
    // a quoted name loses its quotes
    assertEquals("Prosthète", t.usage.getName().getScientificName());
  }
  
  @Test
  public void testIdRels() throws Exception {
    normalize(1);

    UsageData u1 = usageByID("1006");
    UsageData u2 = byName("Leontodon taraxacoides", "(Vill.) Mérat");

    assertEquals(u1, u2);

    UsageData bas = byName("Leonida taraxacoida");

    UsageData syn = byName("Leontodon leysseri");
    assertTrue(syn.asSynonym().getStatus().isSynonym());
  }

  @Test
  public void testProParte() throws Exception {
    normalize(8);

    UsageData syn = usageByID("1001");
    assertNotNull(syn.asSynonym());

    Map<String, String> expectedAccepted = Maps.newHashMap();
    expectedAccepted.put("1000", "Calendula arvensis");
    expectedAccepted.put("10000", "Calendula incana subsp. incana");
    expectedAccepted.put("10002", "Calendula incana subsp. maderensis");

    for (var acc : store.usages().accepted(syn)) {
      var nu = store.nameUsage(acc);
      assertEquals(expectedAccepted.remove(acc.getId()), nu.nd.getName().getScientificName());
    }
    assertTrue(expectedAccepted.isEmpty());
  }
  
  @Test
  public void testHomotypic() throws Exception {
    normalize(29);

    UsageData annua1 = usageByID("4");
    UsageData annua2 = usageByID("5");
    UsageData reptans1 = usageByID("7");
    UsageData reptans2 = usageByID("8");
  }
  
  @Test
  public void testNameRelations() throws Exception {
    normalize(30);

    UsageData t10 = usageByID("10");
    UsageData t11 = usageByID("11");

    NameData nn = nameByID("11");
    List<NameRelation> rels = store.names().relations(nn.getId());
    assertEquals(1, rels.size());
    assertEquals(NomRelType.BASED_ON, rels.getFirst().getType());
  }
  
  @Test
  public void testIssueFlagging() throws Exception {
    normalize(31);
    debug();
    var t9 = vByUsageAndNameID("9");
    assertTrue(t9.contains(Issue.PUBLISHED_BEFORE_GENUS));
    assertFalse(t9.contains(Issue.PARENT_NAME_MISMATCH));

    VerbatimRecord t11 = vByUsageID("11");
    assertTrue(t11.contains(Issue.PARENT_NAME_MISMATCH));

    VerbatimRecord t103 = vByUsageID("103");
    assertFalse(t103.contains(Issue.PUBLISHED_BEFORE_GENUS));
    assertFalse(t103.contains(Issue.PARENT_NAME_MISMATCH));

    VerbatimRecord t104 = vByUsageID("104");
    assertTrue(t104.contains(Issue.PUBLISHED_BEFORE_GENUS));
  }
  
  @Test
  public void dwc8Nons() throws Exception {
    normalize(34);
    store.usages().all().forEach(ud -> {
      var u = store.nameUsage(ud);
      if (u.nd.getName().getOrigin() == Origin.SOURCE) {
        System.out.println(u.ud.usage.getStatus() + ": " + u.nd.getName().getLabel());
        System.out.println("  " + u.nd.getName().getRemarks());
        System.out.println("  " + u.ud.usage.getAccordingToId());
        assertNotNull(u.ud.usage.getAccordingToId());
      }
    });

    // 8	Phylata	Anthurium lanceum Engl., nom. illeg., non. A. lancea.	Markus
    UsageData u = usageByID("8");
    assertEquals("Anthurium lanceum", u.usage.getName().getScientificName());
    assertEquals("Engl. nom. illeg.", u.usage.getName().getAuthorship());
    assertEquals("nom. illeg.", u.usage.getName().getNomenclaturalNote());
    assertNull(u.usage.getName().getRemarks());

    assertEquals("non. A.lancea.", u.usage.getNamePhrase());
    assertNull(u.usage.getName().getRemarks());
    assertNotNull(u.usage.getAccordingToId());
    Reference sec = accordingTo(u.usage);
    assertEquals("Markus", sec.getCitation());
    assertEquals(NomStatus.UNACCEPTABLE, u.usage.getName().getNomStatus());
    //assertTrue(store.getVerbatim(u.usage.getName().getVerbatimKey()).hasIssue(Issue.PARTIALLY_PARSABLE_NAME));
  }

  @Test
  public void wcvpUnplacedReplacement() throws Exception {
    normalize(44);

    var u = usageByID("1");
    assertEquals("Aa Rchb.f.", u.usage.getLabel());
    assertEquals(Rank.GENUS, u.usage.getRank());
    // check tdwg distributions
    assertEquals(9, u.distributions.size());
    for (var d : u.distributions) {
      assertEquals(Gazetteer.TDWG, d.getArea().getGazetteer());
    }
    // synonym of an unplaced name also becomes a bare name
    var n = nameByID("398576");
    assertEquals("398576", n.getName().getId());
    assertNull(usageByID(n.getId())); // a bare name
    assertEquals("Bambos fax (Lour.) Poir.", n.getName().getLabel());
    assertEquals(Rank.SPECIES, n.getName().getRank());
    assertEquals(1, n.getName().getIdentifier().size());
    assertEquals(new Identifier(Identifier.Scope.IPNI, "77236313-1"), n.getName().getIdentifier().get(0));

    assertEquals(1, n.relations.size());

    n = nameByID("396648");
    assertNull(usageByID(n.getId())); // a bare name
    assertEquals("Arundo fax Lour.", n.getName().getLabel());
    assertEquals(Rank.SPECIES, n.getName().getRank());

    // replacement name rel
    u = usageByID("100200");
    assertEquals("Hormidium uniflorum Heynh.", u.usage.getLabel());
    assertEquals(TaxonomicStatus.SYNONYM, u.usage.getStatus());
    assertEquals(NomStatus.UNACCEPTABLE, u.usage.getName().getNomStatus());
    var rels = store.names().relations(u.nameID);
    assertEquals(1, rels.size());
    var rel = rels.getFirst();
    assertEquals(NomRelType.REPLACEMENT_NAME, rel.getType());
    assertEquals(", nom. superfl.", rel.getRemarks());
    assertEquals("69807", rel.getRelatedNameId());
  }

  @Test
  public void infragenerics() throws Exception {
    normalize(46);

    store.usages().allIds().forEach( id -> {
      var u = store.usageWithName(id);
      var n = store.name(u).getName();
      if (u.getId().startsWith("10")) {
        assertEquals(Rank.GENUS, n.getRank());
        assertEquals("Abies", n.getScientificName());
        assertEquals("Mill.", n.getAuthorship());
        assertEquals("Abies", n.getUninomial());
        assertEquals(Authorship.authors("Mill."), n.getCombinationAuthorship());
        assertNull(n.getGenus());
        assertNull(n.getInfragenericEpithet());

      } else if (u.getId().startsWith("11")) {
        assertEquals(Rank.SUBGENUS, n.getRank());
        assertEquals("Mill.", n.getAuthorship());
        assertEquals("Ferox", n.getInfragenericEpithet());
        assertEquals(Authorship.authors("Mill."), n.getCombinationAuthorship());
        assertNull(n.getUninomial());
        if (u.getId().endsWith("3") || u.getId().endsWith("4")) {
          // no genus
          assertNull(n.getGenus());
          assertEquals("Ferox", n.getScientificName());

        } else {
          // with genus
          assertEquals("Abies", n.getGenus());
          assertEquals("Abies (Ferox)", n.getScientificName());
        }

      } else if (u.getId().startsWith("12")) {
        assertEquals(Rank.SECTION_BOTANY, n.getRank());
        assertEquals("Mill.", n.getAuthorship());
        assertEquals("Ferox", n.getInfragenericEpithet());
        assertEquals(Authorship.authors("Mill."), n.getCombinationAuthorship());
        assertNull(n.getUninomial());
        if (u.getId().endsWith("3") || u.getId().endsWith("4")) {
          // no genus
          assertNull(n.getGenus());
          assertEquals("sect. Ferox", n.getScientificName());

        } else {
          // with genus
          assertEquals("Abies", n.getGenus());
          assertEquals("Abies sect. Ferox", n.getScientificName());
        }
      } else if (u.usage.getOrigin() == Origin.DENORMED_CLASSIFICATION) {
        // ignore
      } else {
        throw new IllegalStateException("Should not have usages with origin="+u.usage.getOrigin()+" and ID="+u.getId());
      }
    });
  }

  @Test
  public void nomYear() throws Exception {
    normalize(47);

    store.usages().allIds().forEach( x -> {
      System.out.println(x);
      var nu = store.nameUsage(x);
      var u = nu.ud;
      var n = nu.nd.getName();
      var v = store.getVerbatim(u.getVerbatimKey());
      int id = Integer.parseInt(u.getId());
      assertEquals("Lipolexis peregrinus", n.getScientificName());
      if (id < 10) {
        assertTrue(v.getIssues().contains(Issue.PARENT_GENUS_MISSING));
        if (id==3) {
          assertEquals("Tomanovic & Kavallieratos", n.getAuthorship());
          assertEquals(Authorship.authors("Tomanovic", "Kavallieratos"), n.getCombinationAuthorship());
          assertEquals((Integer)2020, n.getPublishedInYear());
          assertEquals(2, v.getIssues().size());
          assertTrue(v.getIssues().contains(Issue.CITATION_UNPARSED));
        } else if (id==4) {
          assertEquals("Tomanovic & Kavallieratos, 2020", n.getAuthorship());
          assertEquals(Authorship.yearAuthors("2020", "Tomanovic", "Kavallieratos"), n.getCombinationAuthorship());
          assertTrue(v.getIssues().contains(Issue.PUBLISHED_YEAR_CONFLICT));
          assertTrue(v.getIssues().contains(Issue.CITATION_UNPARSED));
          assertEquals(3, v.getIssues().size());
          assertEquals((Integer)2021, n.getPublishedInYear());
        } else {
          assertEquals("Tomanovic & Kavallieratos, 2020", n.getAuthorship());
          assertEquals(Authorship.yearAuthors("2020", "Tomanovic", "Kavallieratos"), n.getCombinationAuthorship());
          assertEquals((Integer)2020, n.getPublishedInYear());
          assertTrue(v.getIssues().contains(Issue.CITATION_UNPARSED));
          assertEquals(2, v.getIssues().size());
        }

      } else if (id < 20 || id == 23){
        assertNull(n.getPublishedInYear());
        assertEquals("Tomanovic & Kavallieratos", n.getAuthorship());
        assertEquals(Authorship.authors("Tomanovic", "Kavallieratos"), n.getCombinationAuthorship());
        assertTrue(v.getIssues().contains(Issue.UNLIKELY_YEAR));
        assertTrue(v.getIssues().contains(Issue.CITATION_UNPARSED));
        assertEquals(3, v.getIssues().size());
      } else {
        assertNull(n.getPublishedInYear());
        assertEquals("Tomanovic & Kavallieratos", n.getAuthorship());
        assertEquals(Authorship.authors("Tomanovic", "Kavallieratos"), n.getCombinationAuthorship());
        assertTrue(v.getIssues().contains(Issue.UNPARSABLE_YEAR));
        assertTrue(v.getIssues().contains(Issue.CITATION_UNPARSED));
        assertEquals(3, v.getIssues().size());
      }
    });
  }

  /**
   * https://github.com/CatalogueOfLife/xcol/issues/63
   */
  @Test
  public void uppperCaseEpithet() throws Exception {
    var settings = new DatasetSettings();
    settings.put(Setting.PREFER_NAME_ATOMS, true); // required to lower case epithets

    normalize(48, settings);

    var nu = store.nameUsage("urn:lsid:marinespecies.org:taxname:887642");
    var u = nu.ud;
    var n = nu.nd.getName();
    var v = store.getVerbatim(u.getVerbatimKey());

    assertEquals("Cambarus uhleri", n.getScientificName());
    assertEquals(Rank.SPECIES, n.getRank());
    assertNull(n.getUninomial());
    assertEquals("Cambarus", n.getGenus());
    assertEquals("uhleri", n.getSpecificEpithet());
    assertTrue(n.getNotho().isEmpty());

    assertEquals("Faxon, 1884", n.getAuthorship());
    assertEquals(Authorship.yearAuthors("1884", "Faxon"), n.getCombinationAuthorship());
    assertEquals(1884, (int) n.getPublishedInYear());

    assertTrue(v.getIssues().contains(Issue.UPPERCASE_EPITHET));
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1335
   */
  @Test
  public void subgenera() throws Exception {
    var settings = new DatasetSettings();

    normalize(51, settings);

    store.usages().all().forEach( u -> {
      var n = store.name(u).getName();
      if (n.getRank().isInfragenericStrictly()) {
        assertNotNull(n.getInfragenericEpithet());
        assertNull(n.getUninomial());
        assertNull(n.getSpecificEpithet());
      }
    });
  }

  /**
   * https://github.com/CatalogueOfLife/data/issues/785
   * @throws Exception
   */
  @Test
  public void unite() throws Exception {
    var settings = new DatasetSettings();

    normalize(52, settings);
    assertEquals(11, store.usages().all().count());
  }

  /**
   * https://github.com/CatalogueOfLife/testing/issues/141
   */
  @Test
  public void wormsCircularTree() throws Exception {
    normalize(54);
    assertTree();
  }

  /**
   * Interpret as bare names, ignore accordingTo
   * See https://github.com/CatalogueOfLife/data/issues/1468
   */
  @Test
  public void wormsUncertain() throws Exception {
    normalize(55);
    assertTree();
  }

  /**
   * The taxon group of the final classification, here built from the kingdom column, decides the code, and so does the
   * code of the dataset. A flat record without any classification has none, an authorship with a year implies no code.
   * https://github.com/CatalogueOfLife/backend/issues/1624
   */
  @Test
  public void denormedClassificationDecidesCode() throws Exception {
    normalize(64);
    assertNull(store.names().objByID("1").getName().getCode());
    var n = store.names().objByID("2").getName();
    assertEquals(NomCode.BOTANICAL, n.getCode());
    assertEquals("Abies cilicica subsp. pindrow Coode & Cullen, 1965", n.getLabel());
  }

  /**
   * https://github.com/CatalogueOfLife/checklistbank/issues/1769
   */
  @Test
  public void declaredNameType() throws Exception {
    normalize(66);
    var n = store.names().objByID("2").getName();
    assertEquals(NameType.OTHER, n.getType());
    assertEquals(Rank.UNRANKED, n.getRank());
    assertEquals("Large mammal", n.getLabel());
    assertFalse(n.isParsed());

    n = store.names().objByID("3").getName();
    assertEquals(NameType.SCIENTIFIC, n.getType());
    assertEquals("rodent", n.getSpecificEpithet());
  }

  @Test
  public void datasetCodeBeatsInferredCode() throws Exception {
    normalize(64, NomCode.BOTANICAL);
    var n = store.names().objByID("1").getName();
    assertEquals(NomCode.BOTANICAL, n.getCode());
    assertEquals("Abies cilicica subsp. isaurica Coode & Cullen, 1965", n.getLabel());
    assertFalse(vByNameID("1").contains(Issue.NOMENCLATURAL_CODE_INFERRED));
  }

  /**
   * A parent-child hierarchy without classification columns: the taxon group of the final tree decides the code,
   * and a name is interpreted again as if that code had been given.
   * https://github.com/CatalogueOfLife/backend/issues/1624
   */
  @Test
  public void treeDecidesCode() throws Exception {
    normalize(65);

    // a plant with a year in its authorship
    var n = store.names().objByID("4").getName();
    assertEquals(NomCode.BOTANICAL, n.getCode());
    assertEquals(Rank.SUBSPECIES, n.getRank());
    assertEquals("Abies cilicica subsp. isaurica Coode & Cullen, 1965", n.getLabel());
    assertFalse(vByNameID("4").contains(Issue.NOMENCLATURAL_CODE_DIFFERS));
    // decided by the classification
    assertTrue(vByNameID("4").contains(Issue.NOMENCLATURAL_CODE_INFERRED));
    assertTrue(vByNameID("1").contains(Issue.NOMENCLATURAL_CODE_INFERRED));
    // its synonym
    assertEquals(NomCode.BOTANICAL, store.names().objByID("5").getName().getCode());
    // a code of the record wins
    assertEquals(NomCode.ZOOLOGICAL, store.names().objByID("6").getName().getCode());
    assertFalse(vByNameID("6").contains(Issue.NOMENCLATURAL_CODE_INFERRED));

    // a zoological parse made Urban a subgenus, a botanical one makes it the basionym author of the record without rank
    n = store.names().objByID("8").getName();
    assertEquals(NomCode.BOTANICAL, n.getCode());
    assertEquals(Rank.UNRANKED, n.getRank());
    assertEquals("Humiriastrum", n.getUninomial());
    assertNull(n.getInfragenericEpithet());
    assertEquals(List.of("Urban"), n.getBasionymAuthorship().getAuthors());

    // diatoms are algae, which follow two codes: the classification decides none, and an authorship with a year
    // makes no guess either. A bacterial guess is not kept
    assertNull(store.names().objByID("13").getName().getCode());
    assertFalse(vByNameID("13").contains(Issue.NOMENCLATURAL_CODE_INFERRED));
    assertNull(store.names().objByID("14").getName().getCode());
    assertFalse(vByNameID("14").contains(Issue.NOMENCLATURAL_CODE_INFERRED));
  }

  /**
   * WoRMS marks misspellings in the authorship, "[auct. misspelling]" or "[auct. lapsus]". They stay synonyms
   * without an accordingTo reference "misspelling", while a plain "[auct.]" is still misapplied.
   * See https://github.com/CatalogueOfLife/backend/issues/1618
   */
  @Test
  public void wormsMisspellings() throws Exception {
    normalize(63);

    for (String id : new String[]{"2", "3", "4"}) {
      var u = store.nameUsage(id).ud;
      assertEquals(id, TaxonomicStatus.SYNONYM, u.usage.getStatus());
      assertNull(id, u.usage.getAccordingToId());
      assertEquals("1", accepted(u).ud.getId());
      assertFalse(id, u.usage.getLabel().contains("sensu"));
    }
    assertEquals(TaxonomicStatus.MISAPPLIED, store.nameUsage("5").ud.usage.getStatus());
  }

  /**
   * WoRMS style status values that carry a nomenclatural rather than a taxonomic statement.
   * See https://github.com/CatalogueOfLife/backend/issues/1571
   */
  @Test
  public void wormsNomenclaturalStatusValues() throws Exception {
    normalize(60);

    // 4: a bare name state with a foreign acceptedNameUsageID becomes a synonym of 3
    var u4 = store.nameUsage("4").ud;
    assertTrue(u4.isSynonym());
    assertEquals("3", accepted(u4).ud.getId());
    assertEquals(NomStatus.NOT_ESTABLISHED, store.names().objByID("4").getName().getNomStatus());
    assertTrue(vByNameID("4").contains(Issue.DERIVED_NOMENCLATURAL_STATUS));

    // 5 self reference, 6 no link at all: both stay bare names without complaint
    for (String id : new String[]{"5", "6"}) {
      assertNull(id, store.usages().objByID(id));
      assertFalse(id, vByNameID(id).contains(Issue.ACCEPTED_NAME_MISSING));
    }

    // 7 points at an id that does not exist. It is upgraded to a synonym first, then demoted
    // back to a bare name by removeOrphanSynonyms - which is honest, the record does point nowhere.
    assertNull(store.usages().objByID("7"));
    assertTrue(vByNameID("7").contains(Issue.ACCEPTED_NAME_MISSING));

    // bare names keep the derived nomenclatural status
    assertEquals(NomStatus.NOT_ESTABLISHED, store.names().objByID("5").getName().getNomStatus());
    assertEquals(NomStatus.MANUSCRIPT, store.names().objByID("6").getName().getNomStatus());

    // 8: a plain synonym which also derives its nomenclatural status
    assertTrue(store.nameUsage("8").ud.isSynonym());
    assertEquals(NomStatus.NOT_ESTABLISHED, store.names().objByID("8").getName().getNomStatus());

    // 9: "valid" is a taxonomic verdict, it must not derive NomStatus ACCEPTABLE
    assertTrue(store.nameUsage("9").ud.usage.isTaxon());
    assertNull(store.names().objByID("9").getName().getNomStatus());
    assertFalse(vByNameID("9").contains(Issue.DERIVED_NOMENCLATURAL_STATUS));

    // 10: an explicit dwc:nomenclaturalStatus wins over the derived one
    assertEquals(NomStatus.UNACCEPTABLE, store.names().objByID("10").getName().getNomStatus());
    assertFalse(vByNameID("10").contains(Issue.DERIVED_NOMENCLATURAL_STATUS));

    // 11: a superseded combination is homotypic, so it gets a name relation
    assertTrue(store.nameUsage("11").ud.isSynonym());
    List<NameRelation> rels = store.names().relations("11");
    assertEquals(1, rels.size());
    assertEquals(NomRelType.HOMOTYPIC, rels.getFirst().getType());

    assertTree();
  }

  @Test
  public void griisDistributions() throws Exception {
    normalize(56);

    var data = store.nameUsage("https://www.gbif.org/species/10071055");
    var u = data.ud;
    var p = u.properties;
    assertEquals("dwc:habitat", p.getFirst().getProperty());
    assertEquals("terrestrial", p.getFirst().getValue());
    var v = store.getVerbatim(p.getFirst().getVerbatimKey());
    assertNotNull(v);

    data = store.nameUsage("https://www.gbif.org/species/8894817");
    u = data.ud;
    assertTrue(u.properties.isEmpty());

    assertEquals(2, u.distributions.size());
    for (var d : u.distributions) {
      assertEquals(EstablishmentMeans.INTRODUCED, d.getEstablishmentMeans());
      if (d.getArea().getId().endsWith("-VLG")) {
        assertEquals(new GenericArea(Gazetteer.ISO,"BE-VLG","Flemish Region"), d.getArea());

      } else {
        assertEquals("BE", d.getArea().getId());
        assertEquals(Country.BELGIUM.getName(), d.getArea().getName());
      }
      assertEquals((Integer)2023, d.getYear());
    }
    // the absent Walloon record is no distribution, but flagged
    var absent = store.verbatimList(GbifTerm.Distribution)
      .filter(r -> "absent".equals(r.get(DwcTerm.occurrenceStatus)))
      .toList();
    assertEquals(1, absent.size());
    assertTrue(absent.getFirst().contains(Issue.DISTRIBUTION_ABSENT));
    v = store.getVerbatim(p.getFirst().getVerbatimKey());
    assertNotNull(v);
  }

  /**
   * WoRMS uses its custom Invasiveness term instead of dwc:degreeOfEstablishment.
   * https://github.com/CatalogueOfLife/backend/issues/1511
   */
  @Test
  public void wormsInvasiveness() throws Exception {
    normalize(57);

    var data = store.nameUsage("1");
    var u = data.ud;
    assertEquals(3, u.distributions.size());
    for (var d : u.distributions) {
      assertEquals(Gazetteer.TEXT, d.getArea().getGazetteer());
      switch (d.getArea().getName()) {
        case "Mediterranean Sea":
          // WoRMS Invasiveness "Invasive" interpreted as degree of establishment
          assertEquals(DegreeOfEstablishment.INVASIVE, d.getDegreeOfEstablishment());
          assertEquals(EstablishmentMeans.INTRODUCED, d.getEstablishmentMeans());
          break;
        case "North Sea":
          // "Uncertain" is a WoRMS Invasiveness value without a TDWG degree of establishment, accepted as empty
          assertNull(d.getDegreeOfEstablishment());
          assertEquals(EstablishmentMeans.NATIVE, d.getEstablishmentMeans());
          break;
        case "Baltic Sea":
          // no establishmentMeans given and occurrenceStatus=present is no establishment: the Invasiveness degree stays alone
          assertEquals(DegreeOfEstablishment.INVASIVE, d.getDegreeOfEstablishment());
          assertNull(d.getEstablishmentMeans());
          break;
        default:
          fail("unexpected area " + d.getArea().getName());
      }
    }
  }

  @Test
  @Disabled @Ignore
  public void testExternal() throws Exception {

    normalize(Paths.get("/Users/markus/Downloads/dataset-2011"));
    //normalize(URI.create("https://ipt.laji.fi/archive.do?r=cfs"));
    //normalize(URI.create("http://sftp.kew.org/pub/data_collaborations/Fabaceae/DwCA/wcvp_fabaceae_DwCA.zip"));
    //normalize(URI.create("http://www.marinespecies.org/dwca/WoRMS_DwC-A.zip"));
    //normalize(Paths.get("/Users/markus/code/col+/data-world-plants/dwca"));
    //normalize(URI.create("https://raw.githubusercontent.com/mdoering/ion-taxonomic-hierarchy/master/classification.tsv"));
    // print("Diversity", GraphFormat.TEXT, false);
  }

}
