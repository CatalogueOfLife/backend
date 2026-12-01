package life.catalogue.basgroup;

import life.catalogue.assembly.SectorSyncIT;
import life.catalogue.junit.*;

import java.io.IOException;

import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

import static life.catalogue.basgroup.HomotypicConsolidatorIT.assertGrouperRelations;
import static life.catalogue.basgroup.HomotypicConsolidatorIT.assertNoLoop;

/**
 * Autonyms of homotypic species placed next to each other, https://github.com/CatalogueOfLife/data/issues/1895
 */
public class HomotypicConsolidatorAutonymIT {
  @ClassRule
  public final static PgSetupRule pg = new PgSetupRule();

  final int datasetKey = 100;
  final TestDataRule dataRule = TestDataRule.empty();
  final NameMatchingRule matchingRule = new NameMatchingRule();

  @Rule
  public final TestRule chain = RuleChain
    .outerRule(dataRule)
    .around(new TxtTreeDataRule(datasetKey, "txtree/homconsolidation-autonym.txtree")) // loads prio values into sector keys - lower is better
    .around(matchingRule);

  /**
   * - Lamiastrum galeobdolon subsp. galeobdolon, merged under Lamium galeobdolon, becomes a synonym of Lamium galeobdolon subsp. galeobdolon
   * - Galeobdolon amplexicaule from a lower priority becomes a synonym of Lamium amplexicaule, its autonym one of Lamium amplexicaule subsp. amplexicaule
   * - the zoological Emblema ruficauda ruficauda becomes a synonym of Neochmia ruficauda ruficauda
   * Kept as they are:
   * - Lamiastrum galeobdolon var. montanum, no autonym
   * - Ophrys eleonorae subsp. eleonorae, a heterotypic species with another epithet
   * - Arachnites apifera subsp. apifera, Ophrys apifera has no autonym to synonymise it with
   * - Serapias laxiflora subsp. laxiflora, its species shares the epithet but is heterotypic
   * - Habenaria bifolia subsp. bifolia, Habenaria has species in two homotypic groups of bifolia
   */
  @Test
  public void autonyms() throws IOException {
    var hc = HomotypicConsolidator.entireDataset(SqlSessionFactoryRule.getSqlSessionFactory(), datasetKey,
      lnu -> lnu.getSectorKey() == null ? Integer.MAX_VALUE : lnu.getSectorKey()
    );
    hc.consolidate();
    assertNoLoop(datasetKey);
    assertGrouperRelations(datasetKey);
    SectorSyncIT.assertTree("homconsolidation-autonym-expected.txtree", datasetKey, null,
      getClass().getResourceAsStream("/txtree/homconsolidation-autonym-expected.txtree"));
  }
}
