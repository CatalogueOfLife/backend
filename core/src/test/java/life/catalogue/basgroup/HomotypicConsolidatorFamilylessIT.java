package life.catalogue.basgroup;

import life.catalogue.api.model.DSID;
import life.catalogue.api.model.SimpleName;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.db.mapper.VerbatimSourceMapper;
import life.catalogue.junit.*;

import org.gbif.nameparser.api.Rank;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.apache.ibatis.session.SqlSession;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The highest taxon ranked from family down to genus is a consolidation group of its own, also outside any family.
 * Systema Dipterorum places Trichobius directly in Diptera, so the per family consolidation never saw it and
 * Trichobius jonhsonae Wenzel, 1966 from TAXREF stayed accepted next to Trichobius johnsonae Wenzel, 1966 in COL26.11 XR.
 * Trichobius tugesii is a misspelling only the misspelling pass catches, as the orthographic variant detection
 * of the homotypic pass only compares epithets with the same initial.
 * The tribe Streblini outside any family is a single group, so the basionym in Strebla is found for the recombination
 * in Aspidoptera. Calyptratae is a suprageneric name of no particular rank and no group.
 */
public class HomotypicConsolidatorFamilylessIT {
  private static final String DIR = "txtree/familyless-genus/";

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
  public void groups() throws Exception {
    var factory = SqlSessionFactoryRule.getSqlSessionFactory();
    try (SqlSession session = factory.openSession()) {
      var num = session.getMapper(NameUsageMapper.class);
      assertEquals(Rank.SUPRAGENERIC_NAME, num.get(DSID.of(datasetKey, "cal")).getName().getRank());
      assertEquals(Rank.SUBFAMILY, num.get(DSID.of(datasetKey, "hin")).getName().getRank());
    }
    // passes through the unranked Brachycera and the suprageneric Calyptratae,
    // stops at the genus Trichobius, the tribe Streblini and the family Hippoboscidae
    assertEquals(Set.of("tri", "stb", "nyc", "hip"), ids(HomotypicConsolidator.groups(factory, datasetKey, null)));
    assertEquals(Set.of("stb", "nyc", "hip"), ids(HomotypicConsolidator.groups(factory, datasetKey, "bra")));
    assertEquals(Set.of("nyc"), ids(HomotypicConsolidator.groups(factory, datasetKey, "cal")));
    // a root ranked from family down to genus is a group of its own, inside a family too
    for (var id : new String[]{"tri", "stb", "asp", "hip", "hin", "hib"}) {
      assertEquals(Set.of(id), ids(HomotypicConsolidator.groups(factory, datasetKey, id)));
    }
    // nothing below a species
    assertEquals(Set.of(), ids(HomotypicConsolidator.groups(factory, datasetKey, "joh")));
  }

  private static Set<String> ids(List<SimpleName> groups) {
    return groups.stream().map(SimpleName::getId).collect(Collectors.toSet());
  }

  @Test
  public void familylessGenus() throws Exception {
    var hc = HomotypicConsolidator.entireDataset(SqlSessionFactoryRule.getSqlSessionFactory(), datasetKey,
      lnu -> lnu.getSectorKey() == null ? 0 : lnu.getSectorKey()
    );
    hc.consolidateMisspellings();
    hc.consolidate();
    HomotypicConsolidatorIT.assertNoLoop(datasetKey);

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession()) {
      var num = session.getMapper(NameUsageMapper.class);
      var vsm = session.getMapper(VerbatimSourceMapper.class);

      // the transposed misspelling, whichever pass catches it
      assertEquals(TaxonomicStatus.ACCEPTED, num.get(DSID.of(datasetKey, "joh")).getStatus());
      var jon = num.get(DSID.of(datasetKey, "jon"));
      assertEquals(TaxonomicStatus.SYNONYM, jon.getStatus());
      assertEquals("joh", jon.getParentId());

      // the misspelling pass
      assertEquals(TaxonomicStatus.ACCEPTED, num.get(DSID.of(datasetKey, "dug")).getStatus());
      var tug = num.get(DSID.of(datasetKey, "tug"));
      assertEquals(TaxonomicStatus.SYNONYM, tug.getStatus());
      assertEquals("dug", tug.getParentId());
      assertTrue(vsm.getByUsage(DSID.of(datasetKey, "tug")).getIssues().contains(Issue.MISSPELLING_CONSOLIDATION));

      // the basionym in another genus of the tribe
      assertEquals(TaxonomicStatus.ACCEPTED, num.get(DSID.of(datasetKey, "aph")).getStatus());
      var sph = num.get(DSID.of(datasetKey, "sph"));
      assertEquals(TaxonomicStatus.SYNONYM, sph.getStatus());
      assertEquals("aph", sph.getParentId());
      assertTrue(vsm.getByUsage(DSID.of(datasetKey, "sph")).getIssues().contains(Issue.HOMOTYPIC_CONSOLIDATION));

      // untouched
      for (var id : new String[]{"tri", "stb", "asp", "str", "nyc", "nyp", "hip", "hin", "hib", "heq"}) {
        assertEquals(id, TaxonomicStatus.ACCEPTED, num.get(DSID.of(datasetKey, id)).getStatus());
      }
    }
  }
}
