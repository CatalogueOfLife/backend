package life.catalogue.dao;

import life.catalogue.api.TestEntityGenerator;
import life.catalogue.api.model.*;
import life.catalogue.api.vocab.NomRelType;
import life.catalogue.api.vocab.Users;
import life.catalogue.db.mapper.NameMapper;
import life.catalogue.db.mapper.NameMatchMapper;
import life.catalogue.db.mapper.NameRelationMapper;
import life.catalogue.db.mapper.TypeMaterialMapper;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.junit.SqlSessionFactoryRule;
import life.catalogue.matching.nidx.NameIndexFactory;

import java.util.*;

import org.apache.ibatis.session.SqlSession;
import org.junit.Assert;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class NameDaoTest extends DaoTestBase {

  static final NameIndexEntry match = new NameIndexEntry();
  static {
    match.setKey(1);
  }
  NameDao dao = new NameDao(SqlSessionFactoryRule.getSqlSessionFactory(), NameUsageIndexService.passThru(), NameIndexFactory.fixed(match.getKey()), validator);
  
  @Test
  public void authorshipNormalization() throws Exception {
    Name n1 = TestEntityGenerator.newName("n2");

    dao.create(n1, Users.IMPORTER);
    Assert.assertNotNull(n1.getAuthorshipNormalized());
  }

  /**
   * Relations can be listed from the related name too, see https://github.com/CatalogueOfLife/backend/issues/1175
   */
  @Test
  public void inverseRelations() throws Exception {
    // apple: name-2 is a spelling correction of name-3
    var rels = dao.relations(DSID.of(11, "name-2"), false);
    assertEquals(1, rels.size());
    assertEquals("name-3", rels.get(0).getRelatedNameId());
    Assert.assertTrue(dao.relations(DSID.of(11, "name-3"), false).isEmpty());

    rels = dao.relations(DSID.of(11, "name-3"), true);
    assertEquals(1, rels.size());
    assertEquals("name-2", rels.get(0).getNameId());
    Assert.assertTrue(dao.relations(DSID.of(11, "name-2"), true).isEmpty());
  }

  @Test
  public void nameMatching() throws Exception {
    Name n = TestEntityGenerator.newName("n2");
    dao.create(n, Users.IMPORTER);

    Name nidx = mapper(NameMapper.class).get(n);
    assertEquals(match.getKey(), nidx.getNamesIndexId());
  }

  @Test
  public void homotypic() throws Exception {
    // n1-n4 are homotypic names via transitive relations, n5+n6 are homotypic and n7 is not homotypic
    Name n = null;
    Map<Integer, Name> names = new HashMap<>();
    for (int i = 1; i<=7; i++) {
      n = TestEntityGenerator.newName("n"+i);
      dao.create(n, Users.IMPORTER);
      names.put(i, n);
    }

    NameRelationMapper nrm = mapper(NameRelationMapper.class);
    NameRelation rel = new NameRelation();
    rel.applyUser(Users.IMPORTER);
    rel.setDatasetKey(n.getDatasetKey());

    rel.setNameId("n1");
    rel.setRelatedNameId("n2");
    rel.setType(NomRelType.HOMOTYPIC);
    nrm.create(rel);

    rel.setType(NomRelType.BASIONYM);
    nrm.create(rel);

    rel.setNameId("n1");
    rel.setRelatedNameId("n3");
    rel.setType(NomRelType.BASED_ON);
    nrm.create(rel);

    rel.setNameId("n3");
    rel.setRelatedNameId("n4");
    rel.setType(NomRelType.HOMOTYPIC);
    nrm.create(rel);

    rel.setNameId("n4");
    rel.setRelatedNameId("n3");
    rel.setType(NomRelType.REPLACEMENT_NAME);
    nrm.create(rel);

    rel.setNameId("n4");
    rel.setRelatedNameId("n3");
    rel.setType(NomRelType.SPELLING_CORRECTION);
    nrm.create(rel);

    // group 5+6
    rel.setNameId("n5");
    rel.setRelatedNameId("n6");
    rel.setType(NomRelType.SPELLING_CORRECTION);
    nrm.create(rel);

    rel.setNameId("n6");
    rel.setRelatedNameId("n5");
    rel.setType(NomRelType.CONSERVED);
    nrm.create(rel);

    // group 7
    rel.setNameId("n7");
    rel.setRelatedNameId("n2");
    rel.setType(NomRelType.LATER_HOMONYM);
    nrm.create(rel);

    commit();

    System.out.println("Prepared");

    assertEquals(Set.of(names.get(2), names.get(3), names.get(4)), Set.copyOf(upMatch(dao.homotypicGroup(DSID.of(n.getDatasetKey(), "n1")))));
    assertEquals(Set.of(names.get(1), names.get(3), names.get(4)), Set.copyOf(upMatch(dao.homotypicGroup(DSID.of(n.getDatasetKey(), "n2")))));
    assertEquals(Set.of(names.get(6)), Set.copyOf(upMatch(dao.homotypicGroup(DSID.of(n.getDatasetKey(), "n5")))));
    assertEquals(Collections.emptySet(), Set.copyOf(upMatch(dao.homotypicGroup(DSID.of(n.getDatasetKey(), "n7")))));
  }

  /**
   * The matches, relations and type material of orphan names are removed before the names,
   * so orphan removal also works with the immediate foreign keys prod had, which failed XRelease 672 of COL.
   */
  @Test
  public void deleteOrphansWithImmediateForeignKeys() throws Exception {
    final Name n1 = TestEntityGenerator.NAME1;
    final int dk = n1.getDatasetKey();
    final int relsBefore = dao.relations(n1, false).size();
    final int inverseRelsBefore = dao.relations(n1, true).size();
    // created with a names index match
    Name o1 = TestEntityGenerator.newName("orphan1");
    dao.create(o1, Users.IMPORTER);
    Name o2 = TestEntityGenerator.newName("orphan2");
    dao.create(o2, Users.IMPORTER);

    NameRelationMapper nrm = mapper(NameRelationMapper.class);
    NameRelation rel = new NameRelation();
    rel.applyUser(Users.IMPORTER);
    rel.setDatasetKey(dk);
    rel.setType(NomRelType.BASIONYM);
    rel.setNameId(n1.getId());
    rel.setRelatedNameId(o1.getId());
    nrm.create(rel);
    rel.setNameId(o2.getId());
    rel.setRelatedNameId(n1.getId());
    nrm.create(rel);
    TypeMaterial tm = TestEntityGenerator.newType(dk, o1.getId());
    mapper(TypeMaterialMapper.class).create(tm);
    commit();
    Assert.assertNotNull(mapper(NameMatchMapper.class).get(o1));
    assertEquals(relsBefore + 1, dao.relations(n1, false).size());
    assertEquals(inverseRelsBefore + 1, dao.relations(n1, true).size());

    try (SqlSession s = SqlSessionFactoryRule.getSqlSessionFactory().openSession(false)) {
      try (var st = s.getConnection().createStatement()) {
        st.execute("SET CONSTRAINTS ALL IMMEDIATE");
      }
      int cnt = NameDao.deleteOrphans(s, dk, null, Set.of(), Users.TESTER);
      s.commit();
      Assert.assertTrue(cnt >= 2);
    }

    var nm = mapper(NameMapper.class);
    Assert.assertNull(nm.get(o1));
    Assert.assertNull(nm.get(o2));
    Assert.assertNotNull(nm.get(n1));
    Assert.assertNull(mapper(NameMatchMapper.class).get(o1));
    Assert.assertNull(mapper(NameMatchMapper.class).get(o2));
    assertEquals(relsBefore, dao.relations(n1, false).size());
    assertEquals(inverseRelsBefore, dao.relations(n1, true).size());
    Assert.assertNull(mapper(TypeMaterialMapper.class).get(tm.getKey()));
  }

  @Test
  public void noEmptyMatches() throws Exception {
    // a name without a match has no match record at all
    NameDao noMatchDao = new NameDao(SqlSessionFactoryRule.getSqlSessionFactory(), NameUsageIndexService.passThru(), NameIndexFactory.passThru(), validator);
    Name n = TestEntityGenerator.newName("n3");
    noMatchDao.create(n, Users.IMPORTER);
    var nmm = mapper(life.catalogue.db.mapper.NameMatchMapper.class);
    Assert.assertNull(nmm.get(n));

    // a match found later on is stored even though no match record existed before
    dao.update(n, Users.IMPORTER);
    assertEquals((Integer) match.getKey(), nmm.get(n).getNidx());
  }

  static List<Name> upMatch(List<Name> names) {
    var nm = NameMatch.match(match.getKey());
    names.forEach(n -> n.applyMatch(nm));
    return names;
  }

}
