package life.catalogue.dao;

import life.catalogue.api.TestEntityGenerator;
import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.model.DSID;
import life.catalogue.api.model.Dataset;
import life.catalogue.api.model.Page;
import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SectorPublisher;
import life.catalogue.api.search.SectorSearchRequest;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.Datasets;
import life.catalogue.api.vocab.EntityType;
import life.catalogue.api.vocab.Users;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.SectorProfileMapper;
import life.catalogue.db.mapper.SectorPublisherMapper;
import life.catalogue.db.mapper.SectorMapperTest;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.img.ThumborConfig;
import life.catalogue.img.ThumborService;
import life.catalogue.junit.MybatisTestUtils;
import life.catalogue.junit.SqlSessionFactoryRule;
import life.catalogue.matching.nidx.NameIndexFactory;

import org.gbif.nameparser.api.Rank;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import javax.annotation.Nullable;

import org.apache.ibatis.session.SqlSession;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class SectorDaoTest extends DaoTestBase {
  static int user = TestEntityGenerator.USER_EDITOR.getKey();

  final int subjectDatasetKey = TestEntityGenerator.DATASET11.getKey();

  SectorDao dao;

  @Before
  public void init(){
    NameDao nDao = new NameDao(SqlSessionFactoryRule.getSqlSessionFactory(), NameUsageIndexService.passThru(), NameIndexFactory.passThru(), validator);
    TaxonDao tDao = new TaxonDao(SqlSessionFactoryRule.getSqlSessionFactory(), nDao, null, new ThumborService(new ThumborConfig()), NameUsageIndexService.passThru(), null, validator);
    dao = new SectorDao(factory(), NameUsageIndexService.passThru(), tDao, validator);
  }

  /**
   * The "Publisher sectors" profile supplies the ranks, so a new publisher sector must not freeze a copy of them.
   */
  @Test
  public void publisherSectorsCarryNoRanks() throws Exception {
    final UUID publisher = UUID.randomUUID();
    try (SqlSession session = factory().openSession(true); var st = session.getConnection().createStatement()) {
      st.execute("UPDATE dataset SET gbif_publisher_key='" + publisher + "', attempt=1,"
        + " license=(SELECT license FROM dataset WHERE key=" + Datasets.COL + ") WHERE key=" + subjectDatasetKey);
      // XRelease only ever creates sectors for the sector publishers of the project
      var sp = new SectorPublisher();
      sp.setId(publisher);
      sp.setDatasetKey(Datasets.COL);
      sp.setAlias("P");
      sp.setTitle("Publisher");
      sp.applyUser(Users.TESTER);
      session.getMapper(SectorPublisherMapper.class).create(sp);
    }
    assertEquals(1, dao.createMissingMergeSectorsFromPublisher(Datasets.COL, user, publisher, null));
    Sector s;
    try (SqlSession session = factory().openSession()) {
      var sectors = session.getMapper(SectorMapper.class).listByDataset(Datasets.COL, subjectDatasetKey, Sector.Mode.MERGE);
      assertEquals(1, sectors.size());
      s = sectors.get(0);
      // not set, so the profiles apply
      assertNull(s.getSettings().getRanks());
    }
    // a project without the migrated profile gets one, so its publisher sectors keep merging genera and below
    var pdao = new SectorProfileDao(factory(), validator);
    var eff = pdao.effectiveSettings(s.getKey());
    assertEquals(EnumSet.of(Rank.GENUS, Rank.SPECIES, Rank.SUBSPECIES, Rank.VARIETY, Rank.FORM), eff.getSettings().getRanks());
    assertTrue(eff.getSources().get("ranks").startsWith("profile:"));
    // ... once only
    dao.createMissingMergeSectorsFromPublisher(Datasets.COL, user, publisher, null);
    try (SqlSession session = factory().openSession()) {
      assertEquals(1, session.getMapper(SectorProfileMapper.class).listAll(Datasets.COL).size());
    }
  }

  /**
   * A sector with a broken regex must be rejected when saved, not silently skip the pattern at every sync.
   */
  @Test
  public void invalidPatternsAreRejected() {
    try (SqlSession session = factory().openSession(true)) {
      MybatisTestUtils.populateDraftTree(session);
      MybatisTestUtils.populateTestTree(12, session);
    }
    Sector ok = SectorMapperTest.create();
    ok.getSubject().setId("root-1");
    ok.getTarget().setId("t4");
    ok.getSettings().setBlockedNamePatterns(Set.of("^Incertae"));
    dao.create(ok, user);

    Sector badPattern = SectorMapperTest.create();
    badPattern.getSubject().setId("root-1");
    badPattern.getTarget().setId("t4");
    badPattern.getSettings().setBlockedNamePatterns(Set.of("Aus (bus"));
    assertThrows(IllegalArgumentException.class, () -> dao.create(badPattern, user));

    Sector badFilter = SectorMapperTest.create();
    badFilter.getSubject().setId("root-1");
    badFilter.getTarget().setId("t4");
    badFilter.getSettings().setNameFilter("[A-Z");
    assertThrows(IllegalArgumentException.class, () -> dao.create(badFilter, user));
  }

  /**
   * A client still sending the sync settings at the top level of the sector, the shape before they were nested, must be
   * refused instead of storing empty settings.
   */
  @Test
  public void flatSettingsAreRejected() throws Exception {
    try (SqlSession session = factory().openSession(true)) {
      MybatisTestUtils.populateDraftTree(session);
      MybatisTestUtils.populateTestTree(12, session);
    }
    Sector s = SectorMapperTest.create();
    s.getSubject().setId("root-1");
    s.getTarget().setId("t4");
    s.getSettings().setRanks(EnumSet.of(Rank.GENUS, Rank.SPECIES));
    dao.create(s, user);
    final int id = s.getId();

    // the old flat shape on create
    var flat = ApiModule.MAPPER.readValue("{\"subjectDatasetKey\":" + s.getSubjectDatasetKey()
      + ",\"mode\":\"" + s.getMode().name().toLowerCase() + "\",\"ranks\":[\"family\"]}", Sector.class);
    flat.setDatasetKey(s.getDatasetKey());
    var e = assertThrows(IllegalArgumentException.class, () -> dao.create(flat, user));
    assertTrue(e.getMessage(), e.getMessage().contains("ranks"));

    // the old flat shape on update keeps the stored settings
    String json = ApiModule.MAPPER.writeValueAsString(dao.get(s));
    var tree = (ObjectNode) ApiModule.MAPPER.readTree(json);
    tree.remove("settings");
    tree.putArray("ranks").add("species");
    tree.put("code", "zoological");
    var old = ApiModule.MAPPER.treeToValue(tree, Sector.class);
    e = assertThrows(IllegalArgumentException.class, () -> dao.update(old, user));
    assertTrue(e.getMessage(), e.getMessage().contains("code, ranks"));
    assertEquals(EnumSet.of(Rank.GENUS, Rank.SPECIES), dao.get(DSID.of(s.getDatasetKey(), id)).getSettings().getRanks());

    // the nested shape updates
    tree = (ObjectNode) ApiModule.MAPPER.readTree(json);
    ((ObjectNode) tree.get("settings")).putArray("ranks").add("species");
    dao.update(ApiModule.MAPPER.treeToValue(tree, Sector.class), user);
    assertEquals(EnumSet.of(Rank.SPECIES), dao.get(DSID.of(s.getDatasetKey(), id)).getSettings().getRanks());
  }

  /**
   * A source whose license is not compatible with the project's can never be synced, so the sector is refused on creation.
   */
  @Test
  public void incompatibleLicenseIsRejected() throws Exception {
    try (SqlSession session = factory().openSession(true); var st = session.getConnection().createStatement()) {
      MybatisTestUtils.populateDraftTree(session);
      MybatisTestUtils.populateTestTree(12, session);
      st.execute("UPDATE dataset SET license='CC_BY' WHERE key=" + Datasets.COL);
      st.execute("UPDATE dataset SET license='CC_BY_NC' WHERE key=" + subjectDatasetKey);
    }
    Sector s = SectorMapperTest.create();
    s.getSubject().setId("root-1");
    s.getTarget().setId("t4");
    var e = assertThrows(IllegalArgumentException.class, () -> dao.create(s, user));
    assertTrue(e.getMessage().contains("not compatible"));

    // a compatible license is fine
    try (SqlSession session = factory().openSession(true); var st = session.getConnection().createStatement()) {
      st.execute("UPDATE dataset SET license='CC0' WHERE key=" + subjectDatasetKey);
    }
    dao.create(s, user);
  }

  @Test
  public void resetCreate() {

    try (SqlSession session = factory().openSession(true)) {
      MybatisTestUtils.populateDraftTree(session);
      MybatisTestUtils.populateTestTree(12, session);
    }

    setupSectors(dao);
  }

  @Test
  public void updateRedoPrios() {

    try (SqlSession session = factory().openSession(true)) {
      MybatisTestUtils.populateDraftTree(session);
      MybatisTestUtils.populateTestTree(12, session);
    }

    Sector s = SectorMapperTest.create();
    s.getSubject().setId("root-1");
    s.getTarget().setId("t4"); // Coleoptera
    dao.create(s, user);

    var s2 = dao.get(s);
    assertNull(s.getPriority());

    s.setPriority(100);
    dao.update(s,user);
    assertEquals(100, (int) s.getPriority());


    s2 = SectorMapperTest.create();
    s2.setSubjectDatasetKey(12);
    s2.getSubject().setId("t2");
    s2.getTarget().setId("t1"); // Animalia
    dao.create(s2, user);
    s2.setPriority(100);
    dao.update(s2,user);

    var s3 = dao.get(s2);
    assertEquals(100, (int) s3.getPriority());
    s3 = dao.get(s);
    assertEquals(101, (int) s3.getPriority());

  }

  /**
   * Subject and target are a copy of their linked usages. A client can change the linked id, but never the stored
   * name - the sector form used to send the full label with authorship as the name.
   */
  @Test
  public void updateCopiesLinkedNames() {

    try (SqlSession session = factory().openSession(true)) {
      MybatisTestUtils.populateDraftTree(session);
      MybatisTestUtils.populateTestTree(12, session);
    }

    Sector s = SectorMapperTest.create();
    s.getSubject().setId("root-1");
    s.getTarget().setId("t4"); // Coleoptera
    dao.create(s, user);
    final String subjectName = dao.get(s).getSubject().getName();

    // a new target id sent with a label as its name
    s = dao.get(s);
    s.getSubject().setName(subjectName + " Mill.");
    s.getTarget().setId("t1"); // Animalia
    s.getTarget().setName("Animalia Linnaeus, 1758");
    s.getTarget().setAuthorship(null);
    dao.update(s, user);

    var read = dao.get(s);
    assertEquals("an unchanged id keeps the stored name", subjectName, read.getSubject().getName());
    assertEquals("t1", read.getTarget().getId());
    assertEquals("a new id copies the name from its usage", "Animalia", read.getTarget().getName());
  }

  /**
   * Sectors may share a subject, including several subject less merge sectors from the same source.
   * They are reported as potential duplicates instead. Only the hierarchy sector must remain the only one in a project.
   * See https://github.com/CatalogueOfLife/backend/issues/1560 and https://github.com/CatalogueOfLife/backend/issues/1581
   */
  @Test
  public void createSectorsSharingSubject() {

    try (SqlSession session = factory().openSession(true)) {
      MybatisTestUtils.populateDraftTree(session);
      MybatisTestUtils.populateTestTree(12, session);
    }

    // an attach sector and a vernacular only merge sector on the same subject
    Sector attach = SectorMapperTest.create();
    attach.setSubjectDatasetKey(12);
    attach.getSubject().setId("t2");
    attach.getTarget().setId("t1"); // Animalia
    attach.setMode(Sector.Mode.ATTACH);
    dao.create(attach, user);

    Sector vernacular = mergeSector(12, "t2");
    vernacular.getSettings().setEntities(Set.of(EntityType.VERNACULAR));
    dao.create(vernacular, user);

    // merge sectors with another subject are no duplicates
    dao.create(mergeSector(12, "t3"), user);

    // several subject less merge sectors from the same source
    dao.create(mergeSector(12, null), user);
    dao.create(mergeSector(12, null), user);
    // another source dataset can have its own subject less merge sector
    dao.create(mergeSector(11, null), user);

    var req = SectorSearchRequest.byProject(Datasets.COL);
    req.setDuplicates(true);
    assertEquals(4, dao.search(req, new Page()).getTotal());
    var groups = dao.duplicates(req, new Page());
    assertEquals(2, groups.getTotal());
    assertNull(groups.getResult().get(0).getSubjectId());
    assertEquals(2, groups.getResult().get(0).getSectors().size());
    assertEquals("t2", groups.getResult().get(1).getSubjectId());
    assertEquals(List.of(attach.getId(), vernacular.getId()), groups.getResult().get(1).getSectors().stream().map(Sector::getId).toList());

    // there is only one hierarchy sector per project
    dao.create(hierarchySector(), user);
    try {
      dao.create(hierarchySector(), user);
      fail("A second hierarchy sector must not be allowed");
    } catch (IllegalArgumentException e) {
      // expected
    }
  }

  /**
   * Nested sectors are paged after the regular hits. A page starting beyond the regular hits used to fail with an
   * IndexOutOfBoundsException, an unknown id with a NullPointerException, and the sectors attached to the queried
   * taxon itself were listed twice.
   */
  @Test
  public void nestedSearch() {
    try (SqlSession session = factory().openSession(true)) {
      MybatisTestUtils.populateDraftTree(session);
      MybatisTestUtils.populateTestTree(12, session);
    }
    // t1 > t2 > t3 > t4, t5 in the project
    int regular = attachSector("t2", "t2");
    int n3 = attachSector("t3", "t3");
    int n4 = attachSector("t4", "t4");
    int n5 = attachSector("t5", "t5");

    var req = SectorSearchRequest.byProject(Datasets.COL);
    req.setId("t2");
    req.setNested(true);

    var resp = dao.search(req, new Page(0, 10));
    assertEquals(4, resp.getTotal());
    assertEquals(List.of(regular, n3, n4, n5), resp.getResult().stream().map(Sector::getId).toList());

    // the first page ends within the nested sectors
    resp = dao.search(req, new Page(0, 2));
    assertEquals(List.of(regular, n3), resp.getResult().stream().map(Sector::getId).toList());

    // a page beyond the regular hits
    resp = dao.search(req, new Page(2, 2));
    assertEquals(4, resp.getTotal());
    assertEquals(List.of(n4, n5), resp.getResult().stream().map(Sector::getId).toList());

    resp = dao.search(req, new Page(3, 5));
    assertEquals(List.of(n5), resp.getResult().stream().map(Sector::getId).toList());

    // an id that does not exist
    req.setId("nope");
    resp = dao.search(req, new Page());
    assertEquals(0, resp.getTotal());
    assertTrue(resp.getResult().isEmpty());
  }

  private int attachSector(String subjectID, String targetID) {
    Sector s = SectorMapperTest.create();
    s.setSubjectDatasetKey(12);
    s.getSubject().setId(subjectID);
    s.getTarget().setId(targetID);
    s.setMode(Sector.Mode.ATTACH);
    return dao.create(s, user).getId();
  }

  static Sector hierarchySector() {
    Sector s = mergeSector(12, null);
    s.setMode(Sector.Mode.HIERARCHY);
    return s;
  }

  static Sector mergeSector(int subjectDatasetKey, @Nullable String subjectID) {
    Sector s = SectorMapperTest.create();
    s.setMode(Sector.Mode.MERGE);
    s.setPriority(null);
    s.setTarget(null);
    s.setSubjectDatasetKey(subjectDatasetKey);
    if (subjectID == null) {
      s.setSubject(null);
    } else {
      s.getSubject().setId(subjectID);
    }
    return s;
  }

  /**
   * 3 sectors, 2 from source 12, 1 from 11
   */
  static void setupSectors(SectorDao dao) {
    // now create some sectors and test again
    Sector s = SectorMapperTest.create();
    s.setSubjectDatasetKey(11);
    s.getSubject().setId("root-1");
    s.getTarget().setId("t4"); // Coleoptera
    s.setMode(Sector.Mode.ATTACH);
    dao.create(s, user);

    s = SectorMapperTest.create();
    s.setSubjectDatasetKey(12);
    s.getSubject().setId("t2");
    s.getTarget().setId("t1"); // Animalia
    s.setMode(Sector.Mode.UNION);
    dao.create(s, user);

    s = SectorMapperTest.create();
    s.setSubjectDatasetKey(12);
    s.getSubject().setId("t3");
    s.getTarget().setId("t3"); // Insecta
    s.setMode(Sector.Mode.ATTACH);
    dao.create(s, user);
  }

  @Test(expected = IllegalArgumentException.class)
  public void validate() {
    SectorSearchRequest req = new SectorSearchRequest();
    req.setWithoutData(true);
    dao.search(req, new Page()).size();
  }

  @Test(expected = IllegalArgumentException.class)
  public void failNotManaged() {
    Dataset d = TestEntityGenerator.newDataset("grr");
    try (SqlSession session = factory().openSession(true)) {
      // create a dataset which is not managed
      d.setKey(999);
      d.setOrigin(DatasetOrigin.EXTERNAL);
      d.applyUser(Users.TESTER);
      session.getMapper(DatasetMapper.class).create(d);
    }

    Sector s = new Sector();
    s.setDatasetKey(d.getKey());
    s.setTarget(TestEntityGenerator.newSimpleName("x"));
    s.setSubjectDatasetKey(subjectDatasetKey);
    s.setSubject(TestEntityGenerator.newSimpleName("root-1"));
    // this should fail with IAE!
    dao.create(s, Users.TESTER);
  }

  @Test(expected = IllegalArgumentException.class)
  public void failBadTarget() {
    Sector s = new Sector();
    s.setDatasetKey(Datasets.COL);
    s.setTarget(TestEntityGenerator.newSimpleName("x"));
    s.setSubjectDatasetKey(subjectDatasetKey);
    s.setSubject(TestEntityGenerator.newSimpleName("x"));
    // this should fail with IAE!
    dao.create(s, Users.TESTER);
  }

  @Test(expected = UnsupportedOperationException.class)
  public void delete() {
    dao.delete(SectorMapperTest.create(), Users.TESTER);
  }

  @Test
  public void deleteSector() {

    try (SqlSession session = factory().openSession(true)) {
      MybatisTestUtils.populateDraftTree(session);
      MybatisTestUtils.populateTestTree(12, session);
    }

    Sector s = SectorMapperTest.create();
    s.setSubjectDatasetKey(11);
    s.getSubject().setId("root-1");
    s.getTarget().setId("t4");
    dao.create(s, user);

    dao.deleteSector(s, false);
  }

}