package life.catalogue.db.mapper;

import java.util.Set;
import life.catalogue.api.RandomUtils;
import life.catalogue.api.TestEntityGenerator;
import life.catalogue.api.model.*;
import life.catalogue.api.vocab.Environment;
import life.catalogue.api.vocab.NomRelType;
import life.catalogue.api.vocab.Origin;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.api.vocab.Users;
import life.catalogue.dao.NameDao;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.junit.SqlSessionFactoryRule;
import life.catalogue.junit.TestDataRule;
import life.catalogue.matching.nidx.NameIndexFactory;

import org.gbif.nameparser.api.Rank;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.ibatis.cursor.Cursor;
import org.junit.Before;
import org.junit.Test;

import static life.catalogue.api.TestEntityGenerator.DATASET11;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class NameUsageMapperTest extends MapperTestBase<NameUsageMapper> {
  
  TaxonMapper tm;
  SynonymMapper sm;
  NameMapper nm;
  int idGen = 1;
  int datasetKey = TestDataRule.APPLE.key;

  public NameUsageMapperTest() {
    super(NameUsageMapper.class, TestDataRule.apple());
  }
  
  @Before
  public void init() {
    tm = mapper(TaxonMapper.class);
    sm = mapper(SynonymMapper.class);
    nm = mapper(NameMapper.class);
  }

  @Test
  public void copyDataset() throws Exception {
    // we also need other entities to not validate constraints
    CopyDatasetTestComponent.copy(mapper(VerbatimRecordMapper.class), testDataRule.testData.key, false);
    CopyDatasetTestComponent.copy(mapper(VerbatimSourceMapper.class), testDataRule.testData.key, false);
    CopyDatasetTestComponent.copy(mapper(ReferenceMapper.class), testDataRule.testData.key, false);
    CopyDatasetTestComponent.copy(mapper(NameMapper.class), testDataRule.testData.key, false);
    // now do the real copy
    CopyDatasetTestComponent.copy(mapper(), testDataRule.testData.key, true);
  }

  @Test
  public void processDatasetWithClassification() throws Exception {
    assertSize(mapper().processDatasetWithClassification(testDataRule.testData.key, null, null), 4);
    assertSize(mapper().processDatasetWithClassification(testDataRule.testData.key, Rank.SPECIES, Rank.GENUS), 4);
    assertSize(mapper().processDatasetWithClassification(testDataRule.testData.key, Rank.SUBGENUS, Rank.GENUS), 0);
    assertSize(mapper().processDatasetWithClassification(testDataRule.testData.key, Rank.VARIETY, Rank.SPECIES), 4);
    // the archive exporters ask for the joined in reference citations - a different SQL shape
    assertSize(mapper().processDatasetWithClassification(testDataRule.testData.key, null, null, null, true), 4);
    // accepted names and synonyms on their own, the synonyms one without the taxon_metrics join
    assertSize(mapper().processDatasetWithClassification(testDataRule.testData.key, null, null, false, true), 2);
    assertSize(mapper().processDatasetWithClassification(testDataRule.testData.key, null, null, true, true), 2);
    mapper().processDatasetWithClassification(testDataRule.testData.key, null, null, true, false)
      .forEach(u -> assertTrue(u.isSynonym()));
    mapper().processDatasetWithClassification(testDataRule.testData.key, null, null, false, false)
      .forEach(u -> assertTrue(u.isTaxon()));
    // synonyms alone carry the classification of their accepted taxon root-2, root first, followed by root-2 itself
    var syns = new ArrayList<NameUsageBase>();
    mapper().processDatasetWithClassification(testDataRule.testData.key, null, null, true, false).forEach(syns::add);
    assertEquals(2, syns.size());
    for (var u : syns) {
      var cl = ((SynonymWithClassification) u).getClassification();
      assertEquals(2, cl.size());
      assertEquals(List.of("1", "root-2"), cl.stream().map(SimpleName::getId).toList());
      assertEquals(List.of("Animalia", "Larus fuscus"), cl.stream().map(SimpleName::getName).toList());
      assertEquals(List.of(Rank.KINGDOM, Rank.SPECIES), cl.stream().map(SimpleName::getRank).toList());
    }
  }

  @Test
  public void processDataset() throws Exception {
    assertSize(mapper().processDataset(testDataRule.testData.key, null, null), 4);
    assertSize(mapper().processDataset(testDataRule.testData.key, Rank.SPECIES, Rank.GENUS), 4);
    assertSize(mapper().processDataset(testDataRule.testData.key, Rank.SUBGENUS, Rank.GENUS), 0);
    assertSize(mapper().processDataset(testDataRule.testData.key, Rank.VARIETY, Rank.SPECIES), 4);
  }

  @Test
  public void processTreeConsolidationName() throws Exception {
    assertSize(mapper().processTreeConsolidationName(DSID.of(testDataRule.testData.key, "swedrftgzhuj")), 0);
    assertSize(mapper().processTreeConsolidationName(DSID.of(testDataRule.testData.key, "root-1")), 1);
    assertSize(mapper().processTreeConsolidationName(DSID.of(testDataRule.testData.key, "root-2")), 1);
  }

  @Test
  public void pageIds() throws Exception {
    assertEquals(4, mapper().pageIds(testDataRule.testData.key, true, null, new Page()).size());
    assertEquals(4, mapper().pageIds(testDataRule.testData.key, true, null, new Page(0,5)).size());
    assertEquals(2, mapper().pageIds(testDataRule.testData.key, false, null, new Page(0,10)).size());
    assertEquals(2, mapper().pageIds(testDataRule.testData.key, true, null, new Page(0,2)).size());
    assertEquals(0, mapper().pageIds(testDataRule.testData.key, true, null, new Page(10, 10)).size());
    assertEquals(2, mapper().pageIds(testDataRule.testData.key, true, 2, new Page()).size());
  }

  @Test
  public void countIds() throws Exception {
    assertEquals(4, mapper().countIds(testDataRule.testData.key, true, null));
    assertEquals(2, mapper().countIds(testDataRule.testData.key, false, null));
    assertEquals(4, mapper().countIds(testDataRule.testData.key, true, 100));
    assertEquals(2, mapper().countIds(testDataRule.testData.key, true, 2));
    assertEquals(0, mapper().countIds(testDataRule.testData.key, true, 1));
  }

  @Test
  public void getSimpleInDataset() throws Exception {
    var t = TestEntityGenerator.TAXON1;
    var sn = mapper().getSimpleInDataset(DSID.of(t.getDatasetKey(), t.getId()));
    assertEquals(t.getId(), sn.getId());
    assertEquals((int) t.getDatasetKey(), sn.getDatasetKey());
    assertEquals(t.getName().getScientificName(), sn.getName());
  }

  @Test
  public void getVerbatim() throws Exception {
    mapper().getSimpleVerbatim(DSID.of(TestEntityGenerator.TAXON1.getDatasetKey(), TestEntityGenerator.TAXON1.getId()));
    mapper().getSimpleParent(DSID.of(TestEntityGenerator.TAXON1.getDatasetKey(), TestEntityGenerator.TAXON1.getId()));
  }

  @Test
  public void taxonInfo() throws Exception {
    var key = DSID.of(TestEntityGenerator.TAXON1.getDatasetKey(), TestEntityGenerator.TAXON1.getId());
    assertNull(mapper().getTaxonInfo(DSID.of(key.getDatasetKey(), "nonExisting")));

    mapper().updateTaxonInfo(key, EnumSet.of(Environment.MARINE, Environment.BRACKISH), "Cambrian", null, Users.TESTER);
    var t = mapper().getTaxonInfo(key);
    assertEquals(EnumSet.of(Environment.MARINE, Environment.BRACKISH), t.getEnvironments());
    assertEquals("Cambrian", t.getTemporalRangeStart());
    assertNull(t.getTemporalRangeEnd());
    // the update never touches the extinct flag
    assertEquals(tm.get(key).isExtinct(), t.isExtinct());

    mapper().updateTaxonInfo(key, EnumSet.noneOf(Environment.class), null, null, Users.TESTER);
    t = mapper().getTaxonInfo(key);
    assertTrue(t.getEnvironments().isEmpty());
    assertNull(t.getTemporalRangeStart());
  }

  /**
   * Only usages with an environment are streamed, with nothing but their id and environments.
   */
  @Test
  public void processEnvironments() throws Exception {
    var key = DSID.of(TestEntityGenerator.TAXON1.getDatasetKey(), TestEntityGenerator.TAXON1.getId());
    mapper().updateTaxonInfo(key, EnumSet.of(Environment.MARINE), null, null, Users.TESTER);
    var key2 = DSID.of(TestEntityGenerator.TAXON2.getDatasetKey(), TestEntityGenerator.TAXON2.getId());
    mapper().updateTaxonInfo(key2, EnumSet.noneOf(Environment.class), null, null, Users.TESTER);
    commit();

    Map<String, Set<Environment>> found = new HashMap<>();
    mapper().processEnvironments(key.getDatasetKey()).forEach(t -> found.put(t.getId(), t.getEnvironments()));
    assertEquals(EnumSet.of(Environment.MARINE), found.get(key.getId()));
    assertFalse(found.containsKey(key2.getId()));
    for (var envs : found.values()) {
      assertFalse(envs.isEmpty());
    }
  }

  /**
   * A parent cycle must not make the classification walks loop forever - the same bad data that took
   * the rw server down with an OOM in Sept 2026 also reaches these two mapper defaults.
   */
  @Test
  public void classificationStopsAtParentCycle() throws Exception {
    Name n1 = TestEntityGenerator.newName(datasetKey, "cyc-n1", "Prunus domestica insititia", Rank.SPECIES);
    nm.create(n1);
    Name n2 = TestEntityGenerator.newName(datasetKey, "cyc-n2", "Prunus domestica subsp. insititia", Rank.SUBSPECIES);
    nm.create(n2);
    Taxon t1 = TestEntityGenerator.newTaxon(n1, "cyc-t1", null);
    tm.create(t1);
    Taxon t2 = TestEntityGenerator.newTaxon(n2, "cyc-t2", t1.getId());
    tm.create(t2);
    // close the loop. The (dataset_key, parent_id) FK only ever allows this as an update, which is
    // exactly how HierarchySync produced one in production.
    mapper().updateParentId(DSID.of(datasetKey, t1.getId()), t2.getId(), Users.TESTER);
    commit();

    var cl = mapper().getClassification(DSID.of(datasetKey, t1.getId()));
    assertEquals(List.of("cyc-t2", "cyc-t1"), cl.stream().map(NameUsageBase::getId).toList());

    var sn = mapper().getClassificationSN(DSID.of(datasetKey, t1.getId()));
    assertEquals(List.of("cyc-t2", "cyc-t1"), sn.stream().map(SimpleNameCached::getId).toList());
  }

  @Test
  public void processDatasetBareNames() throws Exception {
    assertSize(mapper().processDatasetBareNames(testDataRule.testData.key, null, null), 1);
    assertSize(mapper().processDatasetBareNames(testDataRule.testData.key, Rank.SPECIES, Rank.GENUS), 1);
    assertSize(mapper().processDatasetBareNames(testDataRule.testData.key, Rank.SUBGENUS, Rank.GENUS), 0);
    assertSize(mapper().processDatasetBareNames(testDataRule.testData.key, Rank.VARIETY, Rank.SPECIES), 1);
  }

  /**
   * The archive exporters resolve the basionym of a bare name per row, see BASIONYM_JOIN_LATERAL.
   * It has to pick the relation BASIONYM_JOIN picks: the lowest usage id, a basionym without a usage last.
   */
  @Test
  public void processDatasetBareNamesBasionym() throws Exception {
    // name-2 has the usage root-2, name-3 the usage s1
    nm.create(TestEntityGenerator.newName(datasetKey, "bn-1", "Larus argentatus", Rank.SPECIES));
    nm.create(TestEntityGenerator.newName(datasetKey, "bn-2", "Larus argentata", Rank.SPECIES));
    nm.create(TestEntityGenerator.newName(datasetKey, "bn-3", "Larus argenteus", Rank.SPECIES));
    var nrm = mapper(NameRelationMapper.class);
    basionym(nrm, "bn-1", "name-2");
    basionym(nrm, "bn-2", "bn-1");
    basionym(nrm, "bn-3", "bn-1");
    basionym(nrm, "bn-3", "name-3");
    commit();

    Map<String, Name> names = new HashMap<>();
    mapper().processDatasetBareNames(datasetKey, null, null, true, false).forEach(bn -> names.put(bn.getName().getId(), bn.getName()));
    // one row per bare name, the apple one without a relation included
    assertEquals(4, names.size());
    // a basionym with a usage
    assertEquals("name-2", names.get("bn-1").getBasionymNameId());
    assertEquals("root-2", names.get("bn-1").getBasionymUsageId());
    // a basionym that is a bare name itself
    assertEquals("bn-1", names.get("bn-2").getBasionymNameId());
    assertNull(names.get("bn-2").getBasionymUsageId());
    // two basionyms, a data error: the one with a usage wins
    assertEquals("name-3", names.get("bn-3").getBasionymNameId());
    assertEquals("s1", names.get("bn-3").getBasionymUsageId());
    // no relation
    names.values().stream()
      .filter(n -> !n.getId().startsWith("bn-"))
      .forEach(n -> {
        assertNull(n.getBasionymNameId());
        assertNull(n.getBasionymUsageId());
      });
  }

  private void basionym(NameRelationMapper nrm, String nameId, String relatedNameId) {
    var rel = new NameRelation();
    rel.applyUser(Users.IMPORTER);
    rel.setDatasetKey(datasetKey);
    rel.setNameId(nameId);
    rel.setRelatedNameId(relatedNameId);
    rel.setType(NomRelType.BASIONYM);
    nrm.create(rel);
  }

  /**
   * The usages the importer generated an id for itself, see #1189.
   */
  @Test
  public void processDatasetGeneratedUsages() throws Exception {
    // apple only holds records read straight from a source
    assertSize(mapper().processDatasetGeneratedUsages(datasetKey, false), 0);
    assertSize(mapper().processDatasetGeneratedUsages(datasetKey, true), 4);

    // add a taxon as the normalizer would create it for a denormalised classification
    Taxon parent = TestEntityGenerator.TAXON1;
    Name n = TestEntityGenerator.newName(datasetKey, "implicit-name", "Aster", Rank.GENUS);
    // the generator decorates the name, we want the plain canonical the normalizer would create
    n.setScientificName("Aster");
    n.setUninomial("Aster");
    n.setAuthorship("L.");
    n.setOrigin(Origin.DENORMED_CLASSIFICATION);
    nm.create(n);

    Taxon t = TestEntityGenerator.newTaxon(n, "implicit-usage", parent.getId());
    t.setOrigin(Origin.DENORMED_CLASSIFICATION);
    tm.create(t);
    commit();

    List<NameUsageMapper.GeneratedUsage> generated = new ArrayList<>();
    mapper().processDatasetGeneratedUsages(datasetKey, false).forEach(generated::add);
    assertEquals(1, generated.size());
    var g = generated.get(0);
    assertEquals("implicit-usage", g.usageId);
    assertEquals("implicit-name", g.nameId);
    assertEquals(Rank.GENUS, g.rank);
    assertEquals("Aster", g.scientificName);
    assertEquals("L.", g.authorship);
    assertEquals(parent.getName().getScientificName(), g.parent);

    assertSize(mapper().processDatasetGeneratedUsages(datasetKey, true), 5);
    // and nothing leaks across datasets
    assertSize(mapper().processDatasetGeneratedUsages(999, true), 0);
  }

  static void assertSize(Cursor<?> cursor, int size) {
    final AtomicInteger cnt = new AtomicInteger(0);
    cursor.forEach(u -> {
      cnt.incrementAndGet();
    });
    assertEquals(size, cnt.get());
  }

  @Test
  public void sectorProcessable() throws Exception {
    SectorProcessableTestComponent.test(mapper(), DSID.of(testDataRule.testData.key, 1));
  }

  @Test
  public void getSimple() throws Exception {
    Taxon t = TestEntityGenerator.TAXON1;
    SimpleName sn = mapper().getSimple(t);
    assertEquals(t.getId(), sn.getId());
    assertEquals(t.getParentId(), sn.getParent());
    assertEquals(t.getStatus(), sn.getStatus());
    assertEquals(t.getName().getRank(), sn.getRank());
    assertEquals(t.getName().getScientificName(), sn.getName());
    assertEquals(t.getName().getAuthorship(), sn.getAuthorship());
  }

  @Test
  public void findSimple() throws Exception {
    var results = mapper().findSimple(testDataRule.testData.key, null, TaxonomicStatus.ACCEPTED, Rank.SPECIES, "Malus sylvestris");
    assertEquals(1, results.size());

    assertTrue(mapper().findSimple(testDataRule.testData.key, 13, TaxonomicStatus.ACCEPTED, Rank.SPECIES, "Malus sylvestris").isEmpty());
    assertTrue(mapper().findSimple(199, null, TaxonomicStatus.ACCEPTED, Rank.SPECIES, "Malus sylvestris").isEmpty());
    assertTrue(mapper().findSimple(testDataRule.testData.key, null, TaxonomicStatus.ACCEPTED, Rank.GENUS, "Malus sylvestris").isEmpty());
  }

  @Test
  public void testByNidx() throws Exception {
    // does not do proper test but run the query to make sure the SQL is not wrong
    var res = mapper().listByNamesIndexOrCanonicalID(testDataRule.testData.key, 3, new Page());
    res = mapper().listByNamesIndexIDGlobal(3, new Page());
  }
  @Test
  public void listByIdGlobal() throws Exception {
    var res = mapper().listByUsageID("root-1", new Page());
    assertEquals(1, res.size());
    assertEquals("root-1", res.get(0).getId());
  }

  // the related usage lookup moved to NameUsageDao.related, which orchestrates the two mapper phases.
  // covered by NameUsageDaoTest

  @Test
  public void listByRegex() throws Exception {
    List<SimpleNameWithDecision> res = mapper().listByRegex(testDataRule.testData.key, null,".", null, null, null, null, new Page());
    assertEquals(4, res.size());

    res = mapper().listByRegex(testDataRule.testData.key, null,".", TaxonomicStatus.ACCEPTED, null, null, null, new Page());
    assertEquals(2, res.size());

    res = mapper().listByRegex(testDataRule.testData.key, null,".", TaxonomicStatus.ACCEPTED, Rank.GENUS, null, null, new Page());
    assertEquals(0, res.size());

    res = mapper().listByRegex(testDataRule.testData.key, null,".*fu[ns]", null, null, null, null, new Page());
    assertEquals(3, res.size());

    res = mapper().listByRegex(testDataRule.testData.key, null,".*fus", null, null, null, null, new Page());
    assertEquals(2, res.size());

    res = mapper().listByRegex(testDataRule.testData.key, null,"La", null, null, null, null, new Page());
    assertEquals(3, res.size());

    res = mapper().listByRegex(testDataRule.testData.key, null,".+ .+tris$", null, null, null, null, new Page());
    assertEquals(1, res.size());

    res = mapper().listByRegex(testDataRule.testData.key, null,"[A-Za-z]+\\s", null, null, null, null, new Page());
    assertEquals(4, res.size());

    // no decisions, so should be the same but tests decision sql query
    res = mapper().listByRegex(testDataRule.testData.key, 3,"[A-Za-z]+\\s", null, null, null, null, new Page());
    assertEquals(4, res.size());

    res = mapper().listByRegex(testDataRule.testData.key, 3,"[A-Za-z]+\\s", null, null, false, null, new Page());
    assertEquals(4, res.size());

    res = mapper().listByRegex(testDataRule.testData.key, 3,"[A-Za-z]+\\s", null, null, true, null, new Page());
    assertEquals(0, res.size());

    res = mapper().listByRegex(testDataRule.testData.key, 3,"[A-Za-z]+\\s", null, null, null, EditorialDecision.Mode.UPDATE, new Page());
    assertEquals(0, res.size());
  }


  @Test
  public void addIdentifier() throws Exception {
    NameUsageBase t = TestEntityGenerator.TAXON1.copy();

    mapper().addIdentifier(t, List.of());
    var n2 = mapper().get(t);
    assertEquals(t.getIdentifier(), n2.getIdentifier());

    final var id = new Identifier(Identifier.Scope.IPNI, "2345678uio");
    mapper().addIdentifier(t, List.of(id));
    n2 = mapper().get(t);
    t.setIdentifier(List.of(id));
    assertEquals(t.getIdentifier(), n2.getIdentifier());
  }

  @Test
  public void list() throws Exception {
    NameDao nameDao = new NameDao(SqlSessionFactoryRule.getSqlSessionFactory(), NameUsageIndexService.passThru(), NameIndexFactory.passThru(), validator);
  
    List<Taxon> taxa = new ArrayList<>();
    taxa.add(TestEntityGenerator.newTaxon("t1"));
    taxa.add(TestEntityGenerator.newTaxon("t2"));
    taxa.add(TestEntityGenerator.newTaxon("t3"));
    taxa.add(TestEntityGenerator.newTaxon("t4"));
    taxa.add(TestEntityGenerator.newTaxon("t5"));
    taxa.add(TestEntityGenerator.newTaxon("t6"));
    taxa.add(TestEntityGenerator.newTaxon("t7"));
    taxa.add(TestEntityGenerator.newTaxon("t8"));
    taxa.add(TestEntityGenerator.newTaxon("t9"));
    for (Taxon t : taxa) {
      tm.create(t);
    }
  
    List<Synonym> syns = new ArrayList<>();
    syns.add(TestEntityGenerator.newSynonym(taxa.get(2)));
    syns.add(TestEntityGenerator.newSynonym(taxa.get(2)));
    syns.add(TestEntityGenerator.newSynonym(taxa.get(5)));
    for (Synonym s : syns) {
      nameDao.create(s.getName(), Users.TESTER);
      sm.create(s);
    }
    commit();
    
    // get first page
    Page p = new Page(0, 3);
    
    List<NameUsageBase> res = mapper().list(DATASET11.getKey(), p);
    assertEquals(3, res.size());
    // First 2 taxa in dataset 11 are pre-inserted taxa
    // next 2 are preinserted synonyms
    // then our 3 created syns
    // finally 9 new taxa
    assertIdClassEquals(TestEntityGenerator.TAXON1, res.get(0));
    assertIdClassEquals(TestEntityGenerator.TAXON2, res.get(1));
    assertIdClassEquals(TestEntityGenerator.SYN1, res.get(2));

    p.next();
    res = mapper().list(DATASET11.getKey(), p);
    assertEquals(3, res.size());
    assertIdClassEquals(TestEntityGenerator.SYN2, res.get(0));
    assertIdClassEquals(syns.get(0), res.get(1));
    assertIdClassEquals(syns.get(1), res.get(2));
  
    p.next();
    res = mapper().list(DATASET11.getKey(), p);
    assertEquals(3, res.size());
    assertIdClassEquals(syns.get(2), res.get(0));
    assertIdClassEquals(taxa.get(0), res.get(1));
    assertIdClassEquals(taxa.get(1), res.get(2));
  }


  private Name createName(Rank rank, DSID<Integer> sectorKey) {
    Name n = TestEntityGenerator.newName(sectorKey.getDatasetKey(), "n-" + idGen++,
      rank.isSpeciesOrBelow() ? RandomUtils.randomSpecies() : RandomUtils.randomGenus(), rank);
    n.setSectorKey(sectorKey.getId());
    nm.create(n);
    return n;
  }

  private Taxon createTaxon(Rank rank, String parentID, DSID<Integer> sectorKey){
    Name n = createName(rank, sectorKey);
    Taxon t = TestEntityGenerator.newTaxon(n, "t-"+idGen++, parentID);
    t.setSectorKey(sectorKey.getId());
    t.setDatasetKey(sectorKey.getDatasetKey());
    tm.create(t);
    return t;
  }

  private Synonym createSynonym(Taxon acc, Rank rank){
    DSID<Integer> secKey = DSID.of(acc.getDatasetKey(), acc.getSectorKey());
    return createSynonym(rank, acc.getId(), secKey);
  }

  private Synonym createSynonym(Rank rank, String accID, DSID<Integer> secKey){
    Name n = createName(rank, secKey);
    Synonym s = TestEntityGenerator.newSynonym(n, accID);
    s.setSectorKey(secKey.getId());
    sm.create(s);
    return s;
  }

  @Test
  public void moveSynonymOfSynonym() throws Exception {
    final DSID<Integer> secKey = DSID.root(testDataRule.testData.key);
    Taxon t = createTaxon(Rank.SPECIES, TestEntityGenerator.TAXON1.getId(), secKey);
    Synonym s1 = createSynonym(t, Rank.SPECIES);
    Synonym s2 = createSynonym(Rank.SPECIES, s1.getId(), secKey);
    Synonym s2b = createSynonym(Rank.SPECIES, s1.getId(), secKey);
    Synonym s3 = createSynonym(Rank.SPECIES, s2.getId(), secKey);

    int cnt = mapper().moveSynonymOfSynonym(testDataRule.testData.key);
    assertEquals(3, cnt);

    cnt = mapper().moveSynonymOfSynonym(testDataRule.testData.key);
    assertEquals(1, cnt);

    cnt = mapper().moveSynonymOfSynonym(testDataRule.testData.key);
    assertEquals(0, cnt);

    cnt = mapper().moveSynonymOfSynonym(testDataRule.testData.key);
    assertEquals(0, cnt);
  }

  @Test
  public void deleteBySectorAndRank() throws Exception {
    // no real data to delete but tests valid SQL
    mapper().createTempTable();
    mapper().addSectorBelowRankToTemp(DSID.of(datasetKey, 1), Rank.GENUS);
    mapper().addSectorBelowRankToTemp(DSID.of(datasetKey, 1), Rank.SUPERSECTION_BOTANY);
    mapper().addSectorBelowRankToTemp(DSID.of(datasetKey, 1), Rank.FAMILY);
  }

  @Test
  public void deleteUsages() throws Exception {
    // attach taxa with sector to
    final var s1 = SectorMapperTest.create(DSID.of(datasetKey, "aha"), DSID.of(datasetKey, "bha"));
    mapper(SectorMapper.class).create(s1);
    commit();
    for (int sp = 1; sp < 10; sp++) {
      Taxon species = createTaxon(Rank.SPECIES, "root-1", s1);
      createTaxon(Rank.UNRANKED, species.getId(), s1);
      createTaxon(Rank.VARIETY, species.getId(), s1);
      createSynonym(species, Rank.SPECIES_AGGREGATE);
      for (int ssp = 1; ssp < 5; ssp++) {
        Taxon subspecies = createTaxon(Rank.SUBSPECIES, species.getId(), s1);
        createTaxon(Rank.UNRANKED, subspecies.getId(), s1);
        for (int var = 1; var < 3; var++) {
          Taxon variety = createTaxon(Rank.VARIETY, species.getId(), s1);
          createTaxon(Rank.CHEMOFORM, variety.getId(), s1);
        }
        createTaxon(Rank.VARIETY, subspecies.getId(), s1);
        createSynonym(subspecies, Rank.UNRANKED);
        for (int syn = 1; syn < 5; syn++) {
          createSynonym(subspecies, Rank.VARIETY);
        }
      }
    }
    commit();

    final AtomicInteger count = new AtomicInteger(0);
    mapper().processSector(s1).forEach(n -> count.incrementAndGet());
    int left = 468;
    assertEquals(left, count.get());
    count.set(0);
    mapper().processSectorSimple(s1).forEach(n -> count.incrementAndGet());
    assertEquals(left, count.get());

    // delete
    mapper().createTempTable();
    mapper().addSectorSynonymsToTemp(s1);
    int dels = mapper().deleteByTemp(s1.getDatasetKey());
    assertEquals(189, dels);
    left = left-dels;

    mapper().addSectorBelowRankToTemp(s1, Rank.SUBSPECIES);
    dels = mapper().deleteByTemp(s1.getDatasetKey());
    assertEquals(234, dels);
    left = left-dels;

    count.set(0);
    mapper().processSector(s1).forEach(n -> count.incrementAndGet());
    assertEquals(left, count.get());
  }

  void assertIdClassEquals(NameUsageBase o1, NameUsageBase o2) {
    assertEquals(o1.getId(), o2.getId());
    assertEquals(o1.getClass(), o2.getClass());
  }
}