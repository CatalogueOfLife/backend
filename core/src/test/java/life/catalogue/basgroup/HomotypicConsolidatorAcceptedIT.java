package life.catalogue.basgroup;

import life.catalogue.api.model.DSID;
import life.catalogue.api.model.SimpleName;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.common.lang.InterruptedRuntimeException;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.db.mapper.VernacularNameMapper;
import life.catalogue.junit.*;

import org.apache.ibatis.session.SqlSession;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

import static org.junit.Assert.*;

/**
 * The most trusted usage of a homotypic group can be a synonym whose accepted name is a less trusted member of the same group.
 * That accepted name is what the group is consolidated to, so it must neither be converted nor deleted.
 * It used to be deleted as a duplicate of itself, with its vernacular names and the like, while its synonyms kept pointing to it.
 */
public class HomotypicConsolidatorAcceptedIT {
  @ClassRule
  public final static PgSetupRule pg = new PgSetupRule();

  final int datasetKey = 100;

  @Rule
  public final TestRule chain = RuleChain
    .outerRule(TestDataRule.empty())
    .around(new TxtTreeDataRule(datasetKey, "txtree/homconsolidation-accepted.txtree"))
    .around(new NameMatchingRule());

  private SimpleName accepted;
  private SimpleName synonym;

  @Before
  public void init() throws Exception {
    accepted = find("Terminalia kleinii");
    synonym = find("Buchenavia kleinii");
    assertEquals(accepted.getId(), synonym.getParent());
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true);
         var st = session.getConnection().createStatement()) {
      st.execute("INSERT INTO vernacular_name (id, dataset_key, taxon_id, name, created_by, modified_by)"
        + " VALUES (1, " + datasetKey + ", '" + accepted.getId() + "', 'amendoeira', 0, 0)");
    }
  }

  @Test
  public void acceptedOfTheMostTrustedSynonymStays() {
    // the synonym is trusted more than its accepted name
    consolidator().consolidate();

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession()) {
      var num = session.getMapper(NameUsageMapper.class);
      var acc = num.getSimple(DSID.of(datasetKey, accepted.getId()));
      assertNotNull("the accepted name was deleted", acc);
      assertEquals(TaxonomicStatus.ACCEPTED, acc.getStatus());
      assertEquals(accepted.getParent(), acc.getParent());
      assertEquals(accepted.getId(), num.getSimple(DSID.of(datasetKey, synonym.getId())).getParent());
      assertEquals(1, session.getMapper(VernacularNameMapper.class).listByTaxon(DSID.of(datasetKey, accepted.getId())).size());
    }
  }

  /**
   * A cancelled job must not go on as if the consolidation was done.
   */
  @Test
  public void cancelled() {
    Thread.currentThread().interrupt();
    try {
      consolidator().consolidate();
      fail("the interrupt was swallowed");
    } catch (InterruptedRuntimeException e) {
      // expected
    } finally {
      assertTrue("the interrupt flag was cleared", Thread.interrupted());
    }
  }

  private HomotypicConsolidator consolidator() {
    return HomotypicConsolidator.entireDataset(SqlSessionFactoryRule.getSqlSessionFactory(), datasetKey,
      lnu -> lnu.getId().equals(synonym.getId()) ? 1 : 2);
  }

  private SimpleName find(String name) {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession()) {
      var found = session.getMapper(NameUsageMapper.class).findSimple(datasetKey, null, null, null, name);
      assertEquals(1, found.size());
      return found.get(0);
    }
  }
}
