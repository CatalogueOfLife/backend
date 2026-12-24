package life.catalogue.assembly;

import life.catalogue.api.model.DSID;
import life.catalogue.api.vocab.Datasets;
import life.catalogue.api.vocab.JobStatus;
import life.catalogue.api.vocab.Users;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.config.MatchingConfig;
import life.catalogue.dao.CopyUtil;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.junit.*;
import life.catalogue.matching.UsageMatcherFactory;
import life.catalogue.release.UsageIdGen;
import life.catalogue.release.XReleaseConfig;

import org.gbif.nameparser.api.Rank;

import java.util.List;

import org.apache.ibatis.session.SqlSession;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.mockito.Mockito.mock;

/**
 * All merges of an extended release share one in memory matcher store, which has to stay in sync with the database:
 * every following sector is matched against it.
 */
public class MergeStoreIT extends SectorSyncTestBase {
  @ClassRule
  public final static TestRule classRules = RuleChain
    .outerRule(new PgSetupRule())
    .around(new TreeRepoRule());

  final NameMatchingRule matchingRule = new NameMatchingRule();

  @Rule
  public final TestRule testRules = RuleChain
    .outerRule(TestDataRule.empty())
    .around(matchingRule)
    .around(new SyncFactoryRule());

  /**
   * The source places the genus Carabus, which the project has directly below the order, in a family and also knows its
   * authorship. The update of the name used to put the genus back into the store below its previous parent.
   */
  @Test
  public void parentAndNameUpdate() throws Throwable {
    var info = SectorSyncMergeIT.setupProject("closer-parent", List.of("src"));
    matchingRule.rematchAll();

    var factory = SqlSessionFactoryRule.getSqlSessionFactory();
    var matcher = new UsageMatcherFactory(new MatchingConfig(), NameMatchingRule.getIndex(), factory, mock(JobExecutor.class)).memory(Datasets.COL);
    matcher.store().load(factory);
    var sync = SyncFactoryRule.getFactory().release(DSID.of(Datasets.COL, info.sectors.get(0).getId()), Datasets.COL,
      new TreeMergeHandlerConfig(factory, new XReleaseConfig(), Datasets.COL, Users.TESTER), matcher,
      CopyUtil.ID_GENERATOR, CopyUtil.ID_GENERATOR, UsageIdGen.RANDOM_SHORT_UUID, Users.TESTER);
    sync.run();
    assertEquals(JobStatus.FINISHED, sync.getStatus());

    try (SqlSession session = factory.openSession()) {
      var num = session.getMapper(NameUsageMapper.class);
      var genus = num.findSimple(Datasets.COL, null, null, Rank.GENUS, "Carabus").get(0);
      var family = num.findSimple(Datasets.COL, null, null, Rank.FAMILY, "Carabidae").get(0);
      assertEquals("Linnaeus, 1758", genus.getAuthorship());
      assertEquals(family.getId(), genus.getParent());

      var stored = matcher.store().get(genus.getId());
      assertEquals("Linnaeus, 1758", stored.getAuthorship());
      assertEquals(family.getId(), stored.getParentId());

      assertEquals(num.count(Datasets.COL), matcher.store().size());
      for (var sn : matcher.store().all()) {
        var u = num.getSimple(DSID.of(Datasets.COL, sn.getId()));
        assertNotNull(sn + " is not in the database", u);
        assertEquals("Parent of " + sn, u.getParent(), sn.getParentId());
      }
    }
  }
}
