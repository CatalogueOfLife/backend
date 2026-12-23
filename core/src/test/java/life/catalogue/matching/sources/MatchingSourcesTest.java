package life.catalogue.matching.sources;

import life.catalogue.api.model.DSID;
import life.catalogue.api.model.Distribution;
import life.catalogue.api.model.Name;
import life.catalogue.api.model.Taxon;
import life.catalogue.api.vocab.Origin;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.api.vocab.area.GenericArea;
import life.catalogue.api.vocab.Environment;
import life.catalogue.api.vocab.ThreatStatus;
import life.catalogue.api.vocab.Users;
import life.catalogue.common.io.TempFile;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.config.MatchingConfig;
import life.catalogue.db.mapper.DistributionMapper;
import life.catalogue.db.mapper.NameMapper;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.db.mapper.TaxonMapper;
import life.catalogue.junit.PgSetupRule;
import life.catalogue.junit.SqlSessionFactoryRule;
import life.catalogue.junit.TestDataRule;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.matching.UsageMatcherFactory;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.matching.nidx.NameIndexFactory;
import life.catalogue.matching.nidx.NamesIndexConfig;

import java.io.File;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.Rank;

import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

import static org.junit.Assert.*;

/**
 * Builds the sources of a matching server as matchingServerBuild does and reads them again.
 * Dataset 100 is the main one with Betula pubescens. Dataset 101 holds Betula pubescens accepted and as a synonym of
 * Betula klokovii, which dataset 100 lacks, as the IUCN Red List does, and Betula pubescens once more ranked OTHER, as
 * UKSI ranks microspecies and aggregates.
 */
public class MatchingSourcesTest {
  final static SqlSessionFactoryRule pg = new PgSetupRule();
  final static TestDataRule dataRule = TestDataRule.related();

  @ClassRule
  public final static TestRule classRules = RuleChain.outerRule(pg).around(dataRule);

  static TempFile tmp;
  static NameIndex ni;
  static UsageMatcher main;
  static MatchingSources sources;

  @BeforeClass
  public static void build() throws Exception {
    var factory = SqlSessionFactoryRule.getSqlSessionFactory();
    try (var session = factory.openSession(true)) {
      session.getMapper(NameUsageMapper.class).updateTaxonInfo(DSID.of(100, "u1"), EnumSet.of(Environment.TERRESTRIAL), null, null, Users.TESTER);
      var dm = session.getMapper(DistributionMapper.class);
      dm.create(threat(ThreatStatus.VULNERABLE), "t1");
      dm.create(threat(ThreatStatus.ENDANGERED), "k1");
      createUsage(session, "o1", Rank.OTHER);
    }
    tmp = TempFile.directory();
    ni = NameIndexFactory.build(NamesIndexConfig.memory(64), null, AuthorshipNormalizer.createWithoutAuthormap()).started();
    var cfg = new MatchingConfig();
    cfg.storageDir = tmp.file;
    main = UsageMatcherFactory.buildPersistentMatcher(100, cfg, ni, factory);

    var mainSource = new MatchingSource();
    mainSource.alias = "MAIN";
    mainSource.recognisedPrefixes = List.of("main:");
    mainSource.removePrefixForMatching = true;
    var rl = new MatchingSource();
    rl.key = 101;
    rl.alias = "RL";
    rl.roles = EnumSet.of(MatchingSource.Role.IDENTIFIER, MatchingSource.Role.IUCN);
    rl.recognisedPrefixes = List.of("rl:");
    rl.removePrefixForMatching = true;
    var missing = new MatchingSource();
    missing.key = 999;
    missing.recognisedPrefixes = List.of("nope:");

    File dir = MatchingSources.dir(tmp.file);
    var infos = MatchingSourcesBuilder.build(dir, 100, List.of(mainSource, rl, missing), main, factory, 2);
    assertEquals(2, infos.size()); // the missing dataset is skipped
    sources = MatchingSources.open(dir);
  }

  private static void createUsage(org.apache.ibatis.session.SqlSession session, String id, Rank rank) {
    var n = new Name();
    n.setDatasetKey(101);
    n.setId(id);
    n.setGenus("Betula");
    n.setSpecificEpithet("pubescens");
    n.setScientificName("Betula pubescens");
    n.setAuthorship("Ehrh.");
    n.setRank(rank);
    n.setType(NameType.SCIENTIFIC);
    n.setOrigin(Origin.SOURCE);
    n.applyUser(Users.TESTER);
    session.getMapper(NameMapper.class).create(n);
    var t = new Taxon();
    t.setDatasetKey(101);
    t.setId(id);
    t.setName(n);
    t.setStatus(TaxonomicStatus.ACCEPTED);
    t.setOrigin(Origin.SOURCE);
    t.applyUser(Users.TESTER);
    session.getMapper(TaxonMapper.class).create(t);
  }

  private static Distribution threat(ThreatStatus status) {
    var d = new Distribution();
    d.setDatasetKey(101);
    d.copyArea(new GenericArea("World"));
    d.setThreatStatus(status);
    d.applyUser(Users.TESTER);
    return d;
  }

  @AfterClass
  public static void close() throws Exception {
    if (sources != null) sources.close();
    if (main != null) main.close();
    if (ni != null) ni.close();
    if (tmp != null) tmp.close();
  }

  @Test
  public void infos() {
    assertEquals(100, (int) sources.main().clbDatasetKey);
    assertEquals("Checklist", sources.main().datasetTitle);
    var ids = sources.identifierSources();
    assertEquals(1, ids.size());
    var rl = ids.getFirst();
    assertEquals(101, (int) rl.clbDatasetKey);
    assertEquals("Red List", rl.datasetTitle);
    assertEquals("RL", rl.datasetAlias); // the dataset has none
    assertEquals(4, rl.nameUsageCount);
    // the synonym, the accepted and the OTHER ranked Betula pubescens, not Betula klokovii
    assertEquals(3, rl.matchesToMain);
    assertEquals(List.of(rl), sources.iucnSources());
    assertTrue(sources.sizeInBytes(rl) > 0);
  }

  @Test
  public void lookup() {
    var l = sources.lookup("rl:t1");
    assertEquals(MatchingSources.Outcome.FOUND, l.outcome());
    assertEquals("u1", l.usage().mainId());
    assertEquals("t1", l.usage().id());
    assertEquals("Betula pubescens", l.usage().name());
    assertEquals("Ehrh.", l.usage().authorship());
    assertEquals("ACCEPTED", l.usage().status());

    l = sources.lookup("rl:s1");
    assertEquals(MatchingSources.Outcome.FOUND, l.outcome());
    assertEquals("u1", l.usage().mainId());
    assertEquals("SYNONYM", l.usage().status());
    assertEquals("k1", l.usage().parentId());

    l = sources.lookup("rl:k1");
    assertEquals(MatchingSources.Outcome.NOT_JOINED, l.outcome());
    assertEquals("Betula klokovii", l.usage().name());
    assertNull(l.usage().mainId());

    // a rank of OTHER is no rank to join by
    l = sources.lookup("rl:o1");
    assertEquals(MatchingSources.Outcome.FOUND, l.outcome());
    assertEquals("u1", l.usage().mainId());
    assertEquals("OTHER", l.usage().rank());

    assertEquals(MatchingSources.Outcome.NOT_FOUND, sources.lookup("rl:x9").outcome());
    assertEquals(MatchingSources.Outcome.UNRECOGNISED, sources.lookup("ipni:1").outcome());
    assertEquals(MatchingSources.Outcome.UNRECOGNISED, sources.lookup(null).outcome());

    l = sources.lookup("main:u1");
    assertEquals(MatchingSources.Outcome.MAIN, l.outcome());
    assertEquals("u1", l.searchId());
  }

  @Test
  public void lookupAll() {
    assertEquals(1, sources.lookupAll("rl:t1").size());
    assertEquals(0, sources.lookupAll("rl:x9").size());
  }

  @Test
  public void iucn() {
    var st = sources.iucn("u1");
    assertEquals(1, st.size());
    assertEquals(ThreatStatus.VULNERABLE, st.getFirst().status());
    assertEquals("t1", st.getFirst().sourceId());
    // a taxon without a status of the source is not evaluated
    st = sources.iucn("nope");
    assertEquals(1, st.size());
    assertEquals(ThreatStatus.NOT_EVALUATED, st.getFirst().status());
    assertNull(st.getFirst().sourceId());
  }

  @Test
  public void environments() {
    assertEquals(Set.of(Environment.TERRESTRIAL), sources.environments("u1"));
    assertEquals(Set.of(), sources.environments("nope"));
  }

  @Test
  public void none() throws Exception {
    try (var empty = TempFile.directory(); var none = MatchingSources.open(empty.file)) {
      assertNull(none.main());
      assertTrue(none.identifierSources().isEmpty());
      assertEquals(MatchingSources.Outcome.UNRECOGNISED, none.lookup("rl:t1").outcome());
      assertTrue(none.iucn("u1").isEmpty());
    }
  }
}
