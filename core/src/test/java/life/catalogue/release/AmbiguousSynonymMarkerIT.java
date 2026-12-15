package life.catalogue.release;

import life.catalogue.api.model.DSID;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.junit.*;

import java.util.Map;
import java.util.TreeMap;

import org.apache.ibatis.session.SqlSession;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

import static life.catalogue.api.vocab.TaxonomicStatus.AMBIGUOUS_SYNONYM;
import static life.catalogue.api.vocab.TaxonomicStatus.SYNONYM;
import static org.junit.Assert.assertEquals;

/**
 * https://github.com/CatalogueOfLife/backend/issues/1378
 */
public class AmbiguousSynonymMarkerIT {
  private static final String DIR = "txtree/ambiguous-1378/";

  @ClassRule
  public final static PgSetupRule pg = new PgSetupRule();

  final int datasetKey = 100;
  final TestDataRule dataRule = TestDataRule.empty();
  final NameMatchingRule matchingRule = new NameMatchingRule();

  @Rule
  public final TestRule chain = RuleChain
    .outerRule(dataRule)
    .around(new TxtTreeDataRule(datasetKey, DIR + "tree.txtree"))
    .around(matchingRule);

  @Test
  public void mark() throws Exception {
    var factory = SqlSessionFactoryRule.getSqlSessionFactory();
    // a source that marked one copy as ambiguous already, the other copy is a plain synonym
    try (SqlSession session = factory.openSession(true)) {
      session.getMapper(NameUsageMapper.class).updateStatus(DSID.of(datasetKey, "spon1"), AMBIGUOUS_SYNONYM, TestDataRule.TEST_USER.getKey());
    }
    assertEquals(5, new AmbiguousSynonymMarker(factory, datasetKey, TestDataRule.TEST_USER.getKey()).mark());

    Map<String, TaxonomicStatus> expected = new TreeMap<>();
    // the same name and authorship under two accepted names
    expected.put("blep1", AMBIGUOUS_SYNONYM);
    expected.put("blep2", AMBIGUOUS_SYNONYM);
    // both without authorship, but not the copy with an author
    expected.put("amyr1", AMBIGUOUS_SYNONYM);
    expected.put("amyr2", AMBIGUOUS_SYNONYM);
    expected.put("amyr3", SYNONYM);
    // the plain copy of a name that is ambiguous already
    expected.put("spon1", AMBIGUOUS_SYNONYM);
    expected.put("spon2", AMBIGUOUS_SYNONYM);
    // homonyms by other authors
    expected.put("aura1", SYNONYM);
    expected.put("aura2", SYNONYM);
    // another rank and another code
    expected.put("acer1", SYNONYM);
    expected.put("acer2", SYNONYM);
    expected.put("acer3", SYNONYM);
    assertEquals(expected, statuses(expected));

    // nothing left to do
    assertEquals(0, new AmbiguousSynonymMarker(factory, datasetKey, TestDataRule.TEST_USER.getKey()).mark());
  }

  private Map<String, TaxonomicStatus> statuses(Map<String, TaxonomicStatus> ids) {
    Map<String, TaxonomicStatus> statuses = new TreeMap<>();
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession()) {
      var num = session.getMapper(NameUsageMapper.class);
      for (var id : ids.keySet()) {
        statuses.put(id, num.getSimple(DSID.of(datasetKey, id)).getStatus());
      }
    }
    return statuses;
  }
}
