package life.catalogue.importer;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.*;
import life.catalogue.api.vocab.area.Gazetteer;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.img.ImageService;
import life.catalogue.importer.store.model.NameData;
import life.catalogue.importer.store.model.UsageData;
import life.catalogue.matching.nidx.NameIndexFactory;
import life.catalogue.parser.NameParser;

import org.apache.commons.lang3.StringUtils;
import org.gbif.nameparser.api.Authorship;
import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.net.URL;
import java.nio.file.Paths;
import java.util.List;
import java.util.Set;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import org.junit.Ignore;
import org.junit.jupiter.api.Disabled;
import org.junit.Test;



import life.catalogue.api.model.CSLType;
import jakarta.validation.Validation;
import jakarta.validation.Validator;



import static org.junit.Assert.*;

/**
 *
 */
public class NormalizerColdpIT extends NormalizerITBase {
  
  public NormalizerColdpIT() {
    super(DataFormat.COLDP);
  }

  @Test
  public void testSpecs() throws Exception {
    normalize(0);
    store.debug();
    UsageData t = usageByID("1000");
    assertFalse(t.isSynonym());
    assertEquals("Platycarpha glomerata (Thunberg) A. P. de Candolle", t.usage.getName().getLabel());

    t = byNameID("1006-s3");
    assertTrue(t.isSynonym());
    assertEquals("1006-1006-s3", t.getId());
    assertEquals("1006-s3", t.usage.getName().getId());
    assertEquals("Leonida taraxacoida Vill.", t.usage.getName().getLabel());

    List<NameRelation> rels = store.names().relations(t.nameID);
    assertEquals(0, rels.size());

    var acc = accepted(t);
    assertFalse(acc.ud.isSynonym());
    assertEquals("1006", acc.ud.getId());
    assertEquals(1, acc.nd.relations.size());
    assertEquals(NomRelType.BASIONYM, acc.nd.relations.get(0).getType());

    var tnu = accepted(t);
    assertFalse(tnu.ud.isSynonym());
    assertEquals("1006", tnu.ud.getId());
    assertEquals("Leontodon taraxacoides (Vill.) Mérat", tnu.nd.getName().getLabel());

    parents(tnu.ud, "102", "30", "20", "10", "1");

    store.usages().all().forEach(u -> {
      VerbatimRecord v = store.getVerbatim(u.getVerbatimKey());
      assertNotNull(v);
      var n = store.name(u);
      if (u.getId().equals("fake")) {
        assertEquals(3, v.getIssues().size());
        assertTrue(v.contains(Issue.PARTIAL_DATE));
        assertTrue(v.contains(Issue.PARENT_SPECIES_MISSING));
        // homotypic relations to hybrid, a separate taxon
        assertTrue(v.contains(Issue.HOMOTYPIC_NAME_OUTSIDE_SYNONYMY));
      } else if (u.getId().equals("hybrid")){
        assertEquals(2, v.getIssues().size());
        assertTrue(v.contains(Issue.MISSING_AUTHORSHIP));
        assertTrue(v.contains(Issue.HOMOTYPIC_NAME_OUTSIDE_SYNONYMY));
      } else if (u.getId().equals("cult")){
        assertEquals(1, v.getIssues().size());
        assertTrue(v.contains(Issue.INCONSISTENT_NAME));
      } else if (u.getId().equals("1-2")){ // Viridae
        assertEquals(2, v.getIssues().size());
        assertTrue(v.contains(Issue.RANK_NAME_SUFFIX_CONFLICT));
        assertTrue(v.contains(Issue.MISSING_AUTHORSHIP));
      } else if (u.getId().equals("1001a")){ // botanical autonym without authorship #1632
        assertTrue(v.getIssues().isEmpty());
      } else if (n.getName().getRank().isSuprageneric() ||
        Set.of("1006-s1", "1006-s2", "100", "102", "hybrid", "1005").contains(n.getId())
      ) {
        assertEquals(1, v.getIssues().size());
        assertTrue(v.contains(Issue.MISSING_AUTHORSHIP));
      } else {
        assertTrue(v.getIssues().isEmpty());
      }
    });

    store.references().forEach(r -> {
      assertNotNull(r.getId());
      assertNotNull(r.getCitation());
      if (r.getId().equals("greene1895")) {
        assertNull(r.getCsl().getTitle());
        assertNotNull(r.getCsl().getContainerTitle());
      } else if (r.getId().equals("rel")) {
        assertNull(r.getCsl().getTitle());
        assertNull(r.getCsl().getContainerTitle());
      } else {
        assertNotNull(r.getCsl().getTitle());
      }
      if (r.getCsl().getType() == CSLType.ARTICLE_JOURNAL) {
        assertNotNull(r.getCsl().getContainerTitle());
      }
    });

    t = byNameID("1001c");
    assertFalse(t.isSynonym());
    assertEquals("1001c", t.getId());

    assertEquals(3, store.typeMaterial().size());

    t = usageByID("10");
    assertEquals(2, t.estimates.size());
  }

  @Test
  public void infragenerics() throws Exception {
    normalize(31);

    store.usages().allIds().forEach( id -> {
      var nu = store.nameUsage(id);
      var n = nu.nd.getName();
      var u = nu.ud;
      System.out.println("\n" + u.getId());
      System.out.println(n);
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
        assertEquals("Abies (Ferox)", n.getScientificName());
        assertEquals("Mill.", n.getAuthorship());
        assertEquals("Abies", n.getGenus());
        assertEquals("Ferox", n.getInfragenericEpithet());
        assertEquals(Authorship.authors("Mill."), n.getCombinationAuthorship());
        assertNull(n.getUninomial());

      } else if (u.getId().startsWith("12")) {
        assertEquals(Rank.SUBGENUS, n.getRank());
        assertEquals("Ferox", n.getScientificName());
        assertEquals("Mill.", n.getAuthorship());
        assertNull(n.getGenus());
        assertEquals("Ferox", n.getInfragenericEpithet());
        assertEquals(Authorship.authors("Mill."), n.getCombinationAuthorship());
        assertNull(n.getUninomial());

      } else if (u.getId().startsWith("13")) {
        assertEquals(Rank.SECTION_BOTANY, n.getRank());
        assertEquals("Abies sect. Ferox", n.getScientificName());
        assertEquals("Mill.", n.getAuthorship());
        assertEquals("Abies", n.getGenus());
        assertEquals("Ferox", n.getInfragenericEpithet());
        assertEquals(Authorship.authors("Mill."), n.getCombinationAuthorship());
        assertNull(n.getUninomial());

      } else if (u.getId().startsWith("14")) {
        assertEquals(Rank.SECTION_BOTANY, n.getRank());
        assertEquals("sect. Ferox", n.getScientificName());
        assertEquals("Mill.", n.getAuthorship());
        assertNull(n.getGenus());
        assertEquals("Ferox", n.getInfragenericEpithet());
        assertEquals(Authorship.authors("Mill."), n.getCombinationAuthorship());
        assertNull(n.getUninomial());

      } else if (u.usage.getOrigin() == Origin.DENORMED_CLASSIFICATION) {
        // ignore
      } else {
        throw new IllegalStateException("Should not have usages with origin="+u.usage.getOrigin()+" and ID="+u.getId());
      }
    });
  }

  @Test
  public void testWscRefs() throws Exception {
    normalize(23);
    store.debug();
    UsageData t = usageByID("urn:lsid:nmbe.ch:spidersp:000002");
    assertFalse(t.isSynonym());
    assertEquals("Heptathela amamiensis Haupt, 1983", t.usage.getName().getLabel());
    assertEquals("1938232063", t.usage.getName().getPublishedInId());
    assertEquals("283", t.usage.getName().getPublishedInPage());

    var r = refByID("1938232063");
    assertEquals("1938232063", r.getId());
    assertFalse(r.getCitation().startsWith("(n.d.)"));
  }

  @Test
  @Disabled @Ignore("work in progress")
  public void testExcelMites() throws Exception {
    normalizeExcel("Torotrogla_villosa.xlsx", NomCode.ZOOLOGICAL);
    store.debug();
    UsageData t = usageByID("1922");
    assertFalse(t.isSynonym());
    assertEquals("Picobia villosa Hancock, 1895", t.usage.getName().getLabel());
    assertEquals(1895, (int) t.usage.getName().getPublishedInYear());
    assertEquals("384", t.usage.getName().getPublishedInPage());
    assertEquals("Angaben zu locality, deposition und host entnommen 97000593", t.usage.getRemarks());
    assertEquals("Angaben zu locality, deposition und host entnommen 97000593", t.usage.getRemarks());


    t = byNameID("1006-s3");
    assertTrue(t.isSynonym());
    assertEquals("1006-1006-s3", t.getId());
    assertEquals("1006-s3", t.usage.getName().getId());
    assertEquals("Leonida taraxacoida Vill.", t.usage.getName().getLabel());

    List<NameRelation> rels = store.names().relations(t.nameID);
    assertEquals(1, rels.size());
    assertEquals(NomRelType.BASIONYM, rels.get(0).getType());

    var tnu = accepted(t);
    assertFalse(tnu.ud.isSynonym());
    assertEquals("1006", tnu.ud.getId());
    assertEquals("Leontodon taraxacoides (Vill.) Mérat", tnu.nd.getName().getLabel());

    parents(tnu.ud, "102", "30", "20", "10", "1");

    store.names().all().forEach(n -> {
      VerbatimRecord v = store.getVerbatim(n.getVerbatimKey());
      assertNotNull(v);
      if (n.getName().getId().equals("cult")){
        assertEquals(1, v.getIssues().size());
        assertTrue(v.contains(Issue.INCONSISTENT_NAME));
      } else if (n.getName().getId().equals("fake")){
        assertEquals(1, v.getIssues().size());
        assertTrue(v.contains(Issue.PARENT_SPECIES_MISSING));
      } else {
        assertEquals(0, v.getIssues().size());
      }
    });

    store.usages().all().forEach(u -> {
      VerbatimRecord v = store.getVerbatim(u.getVerbatimKey());
      assertNotNull(v);
      if (u.getId().equals("fake")) {
        assertEquals(1, v.getIssues().size());
        assertTrue(v.contains(Issue.PARTIAL_DATE));
      } else {
        assertTrue(v.getIssues().isEmpty());
      }
    });

    store.references().forEach(r -> {
      assertNotNull(r.getId());
      assertNotNull(r.getCitation());
      if (r.getId().equals("greene1895")) {
        assertNull(r.getCsl().getTitle());
        assertNotNull(r.getCsl().getContainerTitle());
      } else if (r.getId().equals("rel")) {
        assertNull(r.getCsl().getTitle());
        assertNull(r.getCsl().getContainerTitle());
      } else {
        assertNotNull(r.getCsl().getTitle());
      }
      if (r.getCsl().getType() == CSLType.ARTICLE_JOURNAL) {
        assertNotNull(r.getCsl().getContainerTitle());
      }
    });

    t = byNameID("1001c");
    assertFalse(t.isSynonym());
    assertEquals("1001c", t.getId());

    assertEquals(3, store.typeMaterial().size());

    t = usageByID("10");
    assertEquals(2, t.estimates.size());
  }

  /**
   * https://github.com/Sp2000/colplus-backend/issues/307
   */
  @Test
  public void testSelfRels() throws Exception {
    normalize(2);
    store.debug();
    UsageData t = usageByID("10");
    assertFalse(t.isSynonym());
    assertTrue(synonyms(t).isEmpty());

    t = usageByID("11");
    assertFalse(t.isSynonym());
    synonyms(t, "12");
  }
  
  /**
   * https://github.com/Sp2000/colplus-backend/issues/433
   */
  @Test
  public void testNullRel() throws Exception {
    normalize(3);
    store.debug();
    UsageData t = usageByID("13");
    assertFalse(t.isSynonym());
    assertTrue(synonyms(t).isEmpty());
    assertBasionym(t, null);

    t = usageByID("11");
    assertFalse(t.isSynonym());
    assertBasionym(t, "12");
  }

  @Ignore("name-parser v4 removed runtime parser configs; re-enable when configs are reapplied to the parser")
  @Test
  public void aspilota() throws Exception {
    normalize(5);
    store.debug();
    UsageData u = usageByID("1");
    assertFalse(u.isSynonym());
    assertEquals("Aspilota vector Belokobylskij, 2007", u.usage.getName().getLabel());
    assertEquals(NameType.SCIENTIFIC, u.usage.getName().getType());
    assertEquals("Aspilota", u.usage.getName().getGenus());
    assertEquals("vector", u.usage.getName().getSpecificEpithet());

    VerbatimRecord v = store.getVerbatim(u.getVerbatimKey());
    assertEquals(1, v.getIssues().size());
    assertEquals(Issue.PARENT_GENUS_MISSING, v.getIssues().iterator().next());
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/760
   *
   * And testing uninomial vs scientificName as sole name input
   */
  @Test
  public void nomStatus() throws Exception {
    normalize(6);
    store.debug();
    assertRosanae("846548");
    assertRosanae("846548b");
    assertRosanae("846548c");
  }

  private void assertRosanae(String id) throws Exception {
    NameData n = nameByID(id);
    assertEquals("Rosanae", n.getName().getLabel());
    assertEquals("Rosanae", n.getName().getUninomial());
    assertEquals("Rosanae", n.getName().getScientificName());
    assertEquals(NameType.SCIENTIFIC, n.getName().getType());
    assertEquals(Rank.SUPERORDER, n.getName().getRank());
    assertEquals("http://purl.obolibrary.org/obo/NOMEN_0000383", n.getName().getRemarks());
    assertNull(n.getName().getNomenclaturalNote());
    assertNull(n.getName().getUnparsed());
    assertNull(n.getName().getGenus());
    assertNull(n.getName().getAuthorship());
  }

  @Test
  public void testSpecsNameUsage() throws Exception {
    normalize(7);
    store.debug();
    UsageData t = usageByID("1000");
    assertFalse(t.isSynonym());
    assertEquals("Platycarpha glomerata (Thunberg) A. P. de Candolle", t.usage.getName().getLabel());

    t = usageByID("1006-s3");
    assertTrue(t.isSynonym());
    assertEquals("1006-s3", t.getId());
    assertEquals("1006-s3", t.usage.getName().getId());
    assertEquals("Leonida taraxacoida Vill.", t.usage.getName().getLabel());

    List<NameRelation> rels = store.names().relations(t.nameID);
    assertEquals(0, rels.size()); // this is the basionym - relations are bound to the new combinations!

    var newComb = usageByID("1006"); // this is the new comb with 2 redundant basionym relations (originalNameID & NameRel) - they should become just one!
    rels = store.names().relations(newComb.nameID);
    assertEquals(1, rels.size());
    assertEquals(NomRelType.BASIONYM, rels.get(0).getType());

    var tnu = accepted(t);
    assertFalse(tnu.ud.isSynonym());
    assertEquals("1006", tnu.ud.getId());
    assertEquals("Leontodon taraxacoides (Vill.) Mérat", tnu.nd.getName().getLabel());

    parents(tnu.ud, "102", "30", "20", "10", "1");

    store.usages().all().forEach(u -> {
      VerbatimRecord v = store.getVerbatim(u.getVerbatimKey());
      assertNotNull(v);
      System.out.println(u.getId()+" "+v.getIssues());
      var n = store.names().objByID(u.nameID);
      if (u.getId().equals("fake")) {
        assertEquals(3, v.getIssues().size());
        assertTrue(v.contains(Issue.PARTIAL_DATE));
        assertTrue(v.contains(Issue.PARENT_SPECIES_MISSING));
        // homotypic relations to hybrid, a separate taxon
        assertTrue(v.contains(Issue.HOMOTYPIC_NAME_OUTSIDE_SYNONYMY));

      } else if(u.getId().equals("hybrid")) {
        assertEquals(2, v.getIssues().size());
        assertTrue(v.contains(Issue.MISSING_AUTHORSHIP));
        assertTrue(v.contains(Issue.HOMOTYPIC_NAME_OUTSIDE_SYNONYMY));

      } else if(u.getId().equals("cult")) {
        assertEquals(4, v.getIssues().size());
        assertTrue(v.contains(Issue.NOMENCLATURAL_CODE_INFERRED));
        assertTrue(v.contains(Issue.INCONSISTENT_NAME));
        assertTrue(v.contains(Issue.PARENT_GENUS_MISSING));
        assertTrue(v.contains(Issue.MISSING_AUTHORSHIP));

      } else if (u.getId().equals("2")){
        assertEquals(2, v.getIssues().size());
        assertTrue(v.contains(Issue.RANK_NAME_SUFFIX_CONFLICT));
        assertTrue(v.contains(Issue.MISSING_AUTHORSHIP));

      } else if (u.getId().equals("1001a")){ // botanical autonym without authorship #1632
        assertTrue(v.getIssues().isEmpty());
      } else if (n.getName().getRank().isSuprageneric() ||
        Set.of("1006-s1", "1006-s2", "100", "102", "hybrid", "1005").contains(n.getId())
      ) {
        assertEquals(1, v.getIssues().size());
        assertTrue(v.contains(Issue.MISSING_AUTHORSHIP));
      } else {
        assertEquals(0, v.getIssues().size());
      }
    });

    store.references().forEach(r -> {
      assertNotNull(r.getCitation());
      assertNotNull(r.getCsl().getTitle());
    });

    t = byNameID("1001c");
    assertFalse(t.isSynonym());
    assertEquals("1001c", t.getId());

    assertEquals(3, store.typeMaterial().size());
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/841
   */
  @Test
  public void misapplied() throws Exception {
    normalize(8);
    store.debug();
    UsageData t = usageByID("1225-3");
    assertTrue(t.isSynonym());
    assertEquals(TaxonomicStatus.MISAPPLIED, t.usage.getStatus());
    assertEquals("auct. nec Zeller, 1877", t.usage.getNamePhrase());
    assertEquals("Platyptilia fuscicornis", t.usage.getName().getLabel());
    assertEquals("Platyptilia fuscicornis auct. nec Zeller, 1877", t.usage.getLabel());

    t = usageByID("778");
    assertFalse(t.isSynonym());
    assertEquals(TaxonomicStatus.ACCEPTED, t.usage.getStatus());
    Taxon tt = t.asTaxon();
    assertTrue(tt.isExtinct());
    assertNull(tt.getNamePhrase());
    assertEquals("†Anstenoptilia marmarodactyla Dyar, 1902", tt.getLabel());
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/941
   */
  @Test
  public void basionymIdEqualsTaxonID() throws Exception {
    normalize(9);

    final String key = "urn:lsid:marinespecies.org:taxname:1252865";
    NameData nn = nameByID(key);
    assertEquals("Paludina longispira", nn.getName().getScientificName());
    assertEquals("E.A. Smith, 1886", nn.getName().getAuthorship());

    VerbatimRecord v = vByNameID(key);
    // the dataset has no code, the year makes it zoological
    assertEquals(Set.of(Issue.NOMENCLATURAL_CODE_INFERRED), v.getIssues());


    var rels = nn.getRelations(NomRelType.BASIONYM);
    assertEquals(0, rels.size());

    for (VerbatimRecord vr : store.verbatimList()) {
      if (vr.getType() == ColdpTerm.NameRelation) {
        if (vr.getRaw(ColdpTerm.nameID).equals(key)) {
          assertTrue(vr.contains(Issue.SELF_REFERENCED_RELATION));
        } else {
          assertTrue(vr.getIssues().isEmpty());
        }
      }
    }

    nn = nameByID("urn:lsid:marinespecies.org:taxname:1252864");
    v = vByNameID(key);
    assertEquals(Set.of(Issue.NOMENCLATURAL_CODE_INFERRED), v.getIssues());
    rels = nn.getRelations(NomRelType.BASIONYM);
    assertEquals(1, rels.size());
    assertEquals(key, rels.getFirst().getToID());
  }

  @Test
  public void excelFabaceae() throws Exception {
    normalize(10);

    final String key = "331502";
    NameData nn = nameByID(key);
    assertEquals("Jupunba abbottii", nn.getName().getScientificName());
    assertEquals("(Rose & Leonard) Britton & Rose", nn.getName().getAuthorship());

    var nu = usageByID(key);
    assertTrue(nu.isSynonym());
    var rels = nn.relations;
    assertEquals(0, rels.size());
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1035
   */
  @Test
  public void badlyNestedRanks() throws Exception {
    normalize(11);

    // 10 is an unranked trinomial under a subspecies. Its classification makes it zoological and so a subspecies itself
    var n10 = store.names().objByID("10").getName();
    assertEquals(NomCode.ZOOLOGICAL, n10.getCode());
    assertEquals(Rank.SUBSPECIES, n10.getRank());
    for (String id : List.of("3","4","7","10")) {
      var t = usageByID(id);
      assertTrue("Missing issue for "+id, hasIssues(t, Issue.CLASSIFICATION_RANK_ORDER_INVALID));
    }
    for (String id : List.of("1","2","8a","8","9","11","12","13","14")) {
      var t = usageByID(id);
      assertFalse("Wrong issue for "+id, hasIssues(t, Issue.CLASSIFICATION_RANK_ORDER_INVALID));
    }
  }

  /**
   * https://github.com/CatalogueOfLife/testing/issues/141
   */
  @Test
  public void zooSectionParentID() throws Exception {
    normalize(12);
    printTree();
    assertTree();
  }

  /**
   * https://github.com/CatalogueOfLife/testing/issues/141
   */
  @Test
  public void zooSectionFlat() throws Exception {
    normalize(-12);
    printTree();
    assertTree();
  }

  @Test
  public void bareNameUsages() throws Exception {
    normalize(15);

    //125,,Species,bare name,,Jupunba bara,L.,,,,,
    NameData nn = nameByID("125");
    assertEquals("Jupunba bara", nn.getName().getScientificName());
    assertEquals("L.", nn.getName().getAuthorship());
    var nu = usageByID("125");
    assertNull(nu);

    //124,,Species,unplaced,unavailable,Jupunba nuduta,L.,,,,nom.nud.,
    nn = nameByID("124");
    assertEquals("Jupunba nuduta", nn.getName().getScientificName());
    assertEquals("L.", nn.getName().getAuthorship());
    //assertEquals("nom.nud.; unavailable", nn.getName().getRemarks());
    assertEquals(NomStatus.NOT_ESTABLISHED, nn.getName().getNomStatus());
    nu = usageByID(nn.getId());
    assertNull(nu);

    // 331502,609287,Species,Synonym,,Jupunba abbottii,(Rose & Leonard) Britton & Rose,R2,1928,R2,nom.illeg.,
    nn = nameByID("331502");
    assertEquals("Jupunba abbottii", nn.getName().getScientificName());
    assertEquals("(Rose & Leonard) Britton & Rose", nn.getName().getAuthorship());
    assertEquals("nom.illeg.", nn.getName().getRemarks());
    assertEquals((Integer)1928, nn.getName().getPublishedInYear());
    assertEquals("R2", nn.getName().getPublishedInId());
    //TODO: derive status from remarks!
    //assertEquals(NomStatus.UNACCEPTABLE, nn.getName().getNomStatus());
    nu = usageByID(nn.getId());
    assertNotNull(nu);
    assertEquals(TaxonomicStatus.SYNONYM, nu.usage.getStatus());

    // test reference
    // R2,Barneby & J.W.Grimes,N. Amer. Fl.,1928,23,,27
    Reference r2 = refByID("R2");
    assertEquals("Barneby, & Grimes, J. W. (1928). N. Amer. Fl., 23, 27.", r2.getCitation());
    assertEquals("Barneby; Grimes,J.W.", CslName.toColdpString(r2.getCsl().getAuthor()));
    assertEquals("N. Amer. Fl.", r2.getCsl().getContainerTitle());
    assertEquals("23", r2.getCsl().getVolume());
    assertNull(r2.getCsl().getIssue());
    assertEquals("27", r2.getCsl().getPage());
  }

  /**
   * https://github.com/CatalogueOfLife/testing/issues/177
   * Also mark WCVP synonyms, illegitimate & invalid names with no parent accepted name as “bare names”
   */
  @Test
  public void hybridGeneraWcvp() throws Exception {
    normalize(18);
    //printTree();

    // a synonym with no parent!
    // 704264-az			synonym	Orthographic	Species	Cassine congonha	A.St.-Hil.			orth. var.	R300753
    assertNull(usageByID("704264-az"));
    var nn = nameByID("704264-az");
    var n = nn.getName();
    assertEquals(NomStatus.ORTHOGRAPHIC_VARIANT, n.getNomStatus());
    assertEquals("Cassine congonha", n.getScientificName());
    assertTree();
  }

  @Test
  public void testBatchIserterInterruptCleanup() throws Exception {
    String resourceDir = resourceDir(1, DataFormat.COLDP);
    URL url = getClass().getResource(resourceDir);

    store = importStoreFactory.create(1, 1);
    dws = new DatasetWithSettings();
    dws.setKey(store.getDatasetKey());
    dws.setDataFormat(DataFormat.COLDP);
    Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
    Normalizer norm = new Normalizer(dws, store, Paths.get(url.toURI()), NameIndexFactory.passThru(), ImageService.passThru(), validator, null);

    var t = new Thread(new FutureTask<>(norm));
    t.start();

    TimeUnit.MILLISECONDS.sleep(100);
    t.interrupt();
    TimeUnit.MILLISECONDS.sleep(500);
    System.out.println("Test FINISHED");
  }

  @Test
  public void literatureOnly() throws Exception {
    normalize(32);

    assertEquals(11, store.references().size());
    assertEquals(0, store.names().size());
    assertEquals(0, store.typeMaterial().size());
  }

  @Test
  public void latlon() throws Exception {
    normalize(33);

    NameData nn = nameByID("S110070040");
    assertEquals("Caloptilia acerifoliella", nn.getName().getScientificName());
    assertEquals("(Chambers, 1875)", nn.getName().getAuthorship());

    var nu = usageByID("S110070040");
    var v = store.getVerbatim(nu.getVerbatimKey());
    assertFalse(v.getIssues().contains(Issue.LAT_LON_INVALID));

    for (TypeMaterial tm : store.typeMaterial()) {
      v = store.getVerbatim(tm.getVerbatimKey());
      assertFalse(v.getIssues().contains(Issue.LAT_LON_INVALID));
    }
  }


  /**
   * SpeciesInteraction records flagged as Taxon ID Invalid if relatedTaxonID is missing
   * https://github.com/CatalogueOfLife/backend/issues/1488
   */
  @Test
  public void speciesInteractions() throws Exception {
    normalize(42);

    var un = usageByID("46577");
    assertEquals(1, un.getSpiRelations().size());
    var v = store.getVerbatim(un.getSpiRelations().getFirst().getVerbatimKey());
    assertTrue(v.getIssues().isEmpty());
  }

  /**
   * Name relations that contradict each other or repeat another one are kept as delivered, but flagged.
   * https://github.com/CatalogueOfLife/data/issues/1815
   */
  @Test
  public void relationConflicts() throws Exception {
    normalize(49);
    assertRelation("tsp1", NomRelType.BASIONYM, "spar", Issue.NAME_RELATION_CONFLICT);
    assertRelation("spar", NomRelType.SPELLING_CORRECTION, "tsp1");
    assertRelation("spar", NomRelType.SPELLING_CORRECTION, "csp2", Issue.SPELLING_CORRECTION_IMPLAUSIBLE);
    assertRelation("csp2", NomRelType.BASIONYM, "spar");
    assertRelation("eup2", NomRelType.HOMOTYPIC, "eup", Issue.NAME_RELATION_CONFLICT);
    assertRelation("eup2", NomRelType.LATER_HOMONYM, "eup");
    assertRelation("neq", NomRelType.HOMOTYPIC, "neqa", Issue.NAME_RELATION_REDUNDANT);
    assertRelation("neqa", NomRelType.REPLACEMENT_NAME, "neq");
  }

  /**
   * https://github.com/CatalogueOfLife/checklistbank/issues/1763
   */
  @Test
  public void infragenericGenus() throws Exception {
    normalize(50);
    // ITIS style uninomial
    assertInfrageneric("sg1", "Ctenobelba", "Ctenobelba (Ctenobelba)", true);
    // bare scientific name
    assertInfrageneric("sg2", "Ctenobelba", "Ctenobelba (Aokibelba)", true);
    // botanical section
    assertInfrageneric("sec", "Vicia", "Vicia sect. Cracca", true);
    assertEquals(Rank.SECTION_BOTANY, nameByID("sec").getName().getRank());
    // synonyms keep what they have
    assertInfrageneric("syn", null, "Oribella", false);
    // no genus in the classification
    assertInfrageneric("ifa", null, "Ifasina", false);
    // a given genus is never replaced, but flagged if it is not the parent genus
    assertInfrageneric("mis", "Cicindela", "Cicindela (Cicindelina)", false);
    assertTrue(vByUsageAndNameID("mis").contains(Issue.PARENT_NAME_MISMATCH));
    assertInfrageneric("ok", "Cylindera", "Cylindera (Cylindera)", false);
    for (String id : List.of("sg1", "sg2", "sec", "ok")) {
      assertFalse(id, vByUsageAndNameID(id).contains(Issue.PARENT_NAME_MISMATCH));
    }
  }

  private void assertInfrageneric(String id, @Nullable String genus, String scientificName, boolean fromClassification) {
    Name n = nameByID(id).getName();
    assertEquals(id, genus, n.getGenus());
    assertEquals(id, scientificName, n.getScientificName());
    assertEquals(id, fromClassification, vByUsageAndNameID(id).contains(Issue.GENUS_FROM_CLASSIFICATION));
  }

  private void assertRelation(String nameID, NomRelType type, String relatedID, Issue... expected) {
    var rels = nameByID(nameID).getRelations(type).stream().filter(r -> relatedID.equals(r.getToID())).toList();
    assertEquals(nameID + " " + type + " " + relatedID, 1, rels.size());
    var issues = store.getVerbatim(rels.getFirst().getVerbatimKey()).getIssues().stream()
      .filter(i -> i == Issue.NAME_RELATION_CONFLICT || i == Issue.NAME_RELATION_REDUNDANT || i == Issue.SPELLING_CORRECTION_IMPLAUSIBLE)
      .collect(Collectors.toSet());
    assertEquals(nameID + " " + type + " " + relatedID, Set.of(expected), issues);
  }

  /**
   * Taxon concept relations and species interactions must only ever reference accepted taxa.
   * A relation pointing at a synonym gets relinked to the synonyms accepted taxon and flagged.
   */
  @Test
  public void relationSynonymPartner() throws Exception {
    normalize(44);
    store.debug();

    var u = usageByID("1");
    assertFalse(u.isSynonym());

    // the related synonym s3 must have been relinked to its accepted taxon 2
    assertEquals(1, u.getTcRelations().size());
    var tc = u.getTcRelations().getFirst();
    assertEquals("1", tc.getFromID());
    assertEquals("2", tc.getToID());
    assertTrue(store.getVerbatim(tc.getVerbatimKey()).getIssues().contains(Issue.RELATION_SYNONYM));

    assertEquals(1, u.getSpiRelations().size());
    var spi = u.getSpiRelations().getFirst();
    assertEquals("1", spi.getFromID());
    assertEquals("2", spi.getToID());
    assertTrue(store.getVerbatim(spi.getVerbatimKey()).getIssues().contains(Issue.RELATION_SYNONYM));
  }

  /**
   * Structured ISO distributions not interpreted properly ending up as TEXT before.
   */
  /**
   * A denormalised species column with the epithet only must not create a fake genus.
   * https://github.com/CatalogueOfLife/backend/issues/1626
   */
  @Test
  public void speciesEpithetColumn() throws Exception {
    normalize(45);
    store.debug();

    var u = usageByID("1");
    var sp = store.usages().parent(u);
    assertEquals("Chalcionellus blanchii", store.name(sp).getName().getScientificName());
    assertEquals(Rank.SPECIES, store.name(sp).getName().getRank());
    var gen = store.usages().parent(sp);
    assertEquals("Chalcionellus", store.name(gen).getName().getScientificName());

    // no genus to go with the epithet: skip the species
    u = usageByID("2");
    var fam = store.usages().parent(u);
    assertEquals("Poaceae", store.name(fam).getName().getScientificName());
    assertTrue(store.getVerbatim(u.usage.getVerbatimKey()).contains(Issue.CLASSIFICATION_NOT_APPLIED));
  }

  @Test
  public void donaldDistributions() throws Exception {
    normalize(43);

    store.usages().all().forEach(u -> {
      if (u.isSynonym()) {
        assertTrue(u.distributions.isEmpty());
      } else {
        for (var d : u.distributions) {
          assertNotNull(d.getArea());
          assertEquals(Gazetteer.ISO, d.getArea().getGazetteer());
          assertNotNull(d.getArea().getId());
          assertTrue(StringUtils.isAllUpperCase(d.getArea().getId()));
          assertEquals(EstablishmentMeans.NATIVE, d.getEstablishmentMeans());
          assertEquals(DegreeOfEstablishment.NATIVE, d.getDegreeOfEstablishment());
        }
      }
    });
  }


  /**
   * The taxon group of the final tree decides the code of names without one, and ColDP names are interpreted again
   * with it. https://github.com/CatalogueOfLife/backend/issues/1624
   */
  @Test
  public void treeDecidesCode() throws Exception {
    normalize(46);
    var n = store.names().objByID("3").getName();
    assertEquals(NomCode.BOTANICAL, n.getCode());
    assertEquals("Abies cilicica subsp. isaurica Coode & Cullen, 1965", n.getLabel());

    n = store.names().objByID("4").getName();
    assertEquals(NomCode.BOTANICAL, n.getCode());
    assertEquals("Humiriastrum", n.getUninomial());
    assertNull(n.getInfragenericEpithet());
    assertEquals(List.of("Urban"), n.getBasionymAuthorship().getAuthors());
  }

  /**
   * A type specimen typifying several names through comma concatenated nameID and status values
   * https://github.com/CatalogueOfLife/backend/issues/1645
   */
  /**
   * https://github.com/CatalogueOfLife/checklistbank/issues/1769
   */
  @Test
  public void declaredNameType() throws Exception {
    normalize(51);
    for (String id : List.of("2", "3")) {
      var n = store.names().objByID(id).getName();
      assertEquals(NameType.OTHER, n.getType());
      assertEquals(Rank.UNRANKED, n.getRank());
      assertFalse(n.isParsed());
    }
    assertEquals("Large mammal", store.names().objByID("2").getName().getLabel());
    assertEquals("Medium mammal", store.names().objByID("3").getName().getLabel());

    var n = store.names().objByID("4").getName();
    assertEquals(NameType.SCIENTIFIC, n.getType());
    assertEquals(Rank.SPECIES, n.getRank());

    n = store.names().objByID("5").getName();
    assertEquals(NameType.SCIENTIFIC, n.getType());
    assertEquals("Rodentia", n.getUninomial());
    assertTrue(vByNameID("5").contains(Issue.NAME_TYPE_INVALID));
  }

  @Test
  public void typeMaterialNames() throws Exception {
    normalize(47);

    // tm8 has no existing name at all, the one without ID gets a generated one
    assertEquals(7, store.typeMaterial().size());
    assertNull(store.typeMaterial().get("tm8"));

    assertNames(store.typeMaterial().get("tm1"), "n1", TypeStatus.HOLOTYPE, "n2", TypeStatus.HOLOTYPE);
    assertNames(store.typeMaterial().get("tm2"), "n1", TypeStatus.HOLOTYPE, "n3", TypeStatus.ISOTYPE);
    assertNames(store.typeMaterial().get("tm3"), "n1", TypeStatus.LECTOTYPE, "n3", TypeStatus.LECTOTYPE);
    assertNames(store.typeMaterial().get("tm4"), "n3", TypeStatus.HOLOTYPE);
    assertNames(store.typeMaterial().get("tm5"), "n1", TypeStatus.HOLOTYPE, "n2", TypeStatus.ISOTYPE, "n3", TypeStatus.OTHER);
    assertNames(store.typeMaterial().get("tm7"), "n,4", TypeStatus.HOLOTYPE);
    var noID = store.typeMaterial().values().stream().filter(tm -> "6".equals(tm.getCatalogNumber())).findFirst().get();
    assertNames(noID, "n2", TypeStatus.PARATYPE);

    // issues
    for (var v : (Iterable<VerbatimRecord>) store.verbatimList(ColdpTerm.TypeMaterial)::iterator) {
      String id = v.getRaw(ColdpTerm.ID);
      switch (id == null ? "" : id) {
        case "tm4" -> assertEquals(Set.of(Issue.NAME_ID_INVALID), v.getIssues());
        case "tm5" -> assertEquals(Set.of(Issue.TYPE_STATUS_INVALID), v.getIssues());
        case "tm8" -> assertEquals(Set.of(Issue.NAME_ID_INVALID, Issue.NOT_INTERPRETED), v.getIssues());
        default -> assertTrue(id + " " + v.getIssues(), v.getIssues().isEmpty());
      }
    }
  }

  private static void assertNames(TypeMaterial tm, Object... nameStatus) {
    List<TypifiedName> expected = new java.util.ArrayList<>();
    for (int i = 0; i < nameStatus.length; i = i + 2) {
      expected.add(new TypifiedName((String) nameStatus[i], (TypeStatus) nameStatus[i + 1]));
    }
    assertEquals(expected, tm.getNames());
  }
}
