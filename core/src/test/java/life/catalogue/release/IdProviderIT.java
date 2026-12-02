package life.catalogue.release;

import life.catalogue.TestConfigs;
import life.catalogue.api.TestEntityGenerator;
import life.catalogue.api.model.DSID;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.area.Gazetteer;
import life.catalogue.common.id.IdConverter;
import life.catalogue.config.ReleaseConfig;
import life.catalogue.db.mapper.*;
import life.catalogue.junit.NameMatchingRule;
import life.catalogue.junit.PgSetupRule;
import life.catalogue.junit.SqlSessionFactoryRule;
import life.catalogue.junit.TestDataRule;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.Rank;

import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import javax.annotation.Nullable;

import org.apache.ibatis.session.SqlSession;
import org.junit.After;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

import static org.junit.Assert.*;

public class IdProviderIT {

  public final static TestDataRule.TestData PROJECT_DATA = new TestDataRule.TestData("project", 3,
    Map.of(
    "distribution", Map.of("gazetteer", Gazetteer.ISO, "reference_id", "Flade2008"),
      "sector", Map.of("created_by", 100, "modified_by", 100),
      "name", Map.of("type", NameType.SCIENTIFIC)
    ), Set.of(3,11,12,13), false);
  final int projectKey = PROJECT_DATA.key;

  @ClassRule
  public static SqlSessionFactoryRule pgSetupRule = new PgSetupRule();
  //public static SqlSessionFactoryRule pgRule = new PgConnectionRule("clb", "postgres", "postgres");

  IdProvider provider;
  NameMatchingRule matchingRule = new NameMatchingRule();

  @Rule
  public final TestRule chain = RuleChain
    .outerRule(new TestDataRule(PROJECT_DATA))
    .around(new ArchivingRule())
    .around(matchingRule);
  private ReleaseConfig cfg;


  public void init(ReleaseConfig cfg, ProjectReleaseConfig prCfg) throws IOException {
    this.cfg = cfg;
    provider = new IdProvider(projectKey, projectKey, DatasetOrigin.RELEASE, 1, -1, cfg, prCfg, SqlSessionFactoryRule.getSqlSessionFactory());
    System.out.println("Create id mapping tables for project " + projectKey);
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      DatasetPartitionMapper dmp = session.getMapper(DatasetPartitionMapper.class);
      DatasetPartitionMapper.IDMAP_TABLES.forEach(t -> dmp.createIdMapTable(t, projectKey));
    }
  }

  @After
  public void destroy() {
    System.out.println("Remove id mapping tables for project " + projectKey);
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      DatasetPartitionMapper dmp = session.getMapper(DatasetPartitionMapper.class);
      DatasetPartitionMapper.IDMAP_TABLES.forEach(t -> dmp.dropTable(t, projectKey));
    }
    org.apache.commons.io.FileUtils.deleteQuietly(cfg.reportDir);
  }

  @Test
  public void mapIds() throws Exception {
    init(TestConfigs.releaseConfig(), new ProjectReleaseConfig());
    // verify archived names got loaded
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      assertNotNull( session.getMapper(ArchivedNameUsageMapper.class).get(DSID.of(projectKey, "M")));
    }

    provider.mapAllIds();
    //provider.report();
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      IdMapMapper idm = session.getMapper(IdMapMapper.class);
      NameUsageMapper num = session.getMapper(NameUsageMapper.class);
      NameMatchMapper nmm = session.getMapper(NameMatchMapper.class);
      // report
      AtomicInteger maxID = new AtomicInteger();
      num.processDataset(projectKey, null, null).forEach(nu -> {
        System.out.print(nu);
        var ni = nmm.get(nu).getNidx();
        var id = idm.getUsage(projectKey, nu.getId());
        System.out.println("  -> " + id + " nidx:" + ni);
        int val = IdConverter.LATIN29.decode(id);
        maxID.set(Math.max(val, maxID.get()));
      });
      // largest id issued is:
      assertEquals("B5", IdConverter.LATIN29.encode(maxID.get()));

      // assert
      assertEquals(25, idm.countUsage(projectKey));
      assertEquals("R", idm.getUsage(projectKey, "25"));
      // rufus -> rufa
      // current 14 is synonym Felis rufa with parent Lynx rufus (13):
      // release 13 contains Felis rufus as synonym B2 with parent Lynx rufus (D)
      assertEquals("B2", idm.getUsage(projectKey, "14"));
      // baileyi -> baileii
      assertEquals("F", idm.getUsage(projectKey, "15"));
    }
  }

  @Test
  public void ignoreLastRelease() throws Exception {
    var cfg = TestConfigs.releaseConfig();
    var prCfg = new ProjectReleaseConfig();
    prCfg.ignoredReleases = List.of(13);
    init(cfg, prCfg);

    provider.mapAllIds();
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      IdMapMapper idm = session.getMapper(IdMapMapper.class);
      NameUsageMapper num = session.getMapper(NameUsageMapper.class);
      NameMatchMapper nmm = session.getMapper(NameMatchMapper.class);
      // report
      AtomicInteger maxID = new AtomicInteger();
      num.processDataset(projectKey, null, null).forEach(nu -> {
        System.out.print(nu);
        var ni = nmm.get(nu).getNidx();
        var id = idm.getUsage(projectKey, nu.getId());
        System.out.println("  -> " + id + " nidx:" + ni);
        int val = IdConverter.LATIN29.decode(id);
        maxID.set(Math.max(val, maxID.get()));
      });
      // largest id issued is the 13th new one above B2: the ids the ignored release 13 published are never issued again
      assertEquals("BH", IdConverter.LATIN29.encode(maxID.get()));

      // assert existing ids
      assertEquals(25, idm.countUsage(projectKey));
      assertEquals("M", idm.getUsage(projectKey, "21"));
      assertEquals("D", idm.getUsage(projectKey, "13"));
      assertEquals("3", idm.getUsage(projectKey, "2"));
      assertEquals("4", idm.getUsage(projectKey, "3"));
      assertEquals("L", idm.getUsage(projectKey, "20"));
      assertEquals("33", idm.getUsage(projectKey, "12")); // canonical match!
      // assert new ids - which exactly is not deterministic
      assertNew("11", idm); // Lynx, B1 is not a proper stable ID - 1 is a reserved character!
      assertNew("10", idm); // Lynx lynx (Linnaeus, 1758)
    }
  }

  /**
   * Names have no identity of their own: each one takes the stable id of one of its own usages.
   * Asserted as that invariant rather than as concrete ids, because which usage of a name wins follows from the
   * usage id mapping and is not interesting in itself.
   */
  @Test
  public void mapNameIds() throws Exception {
    var prCfg = new ProjectReleaseConfig();
    prCfg.stableNameIds = true;
    init(TestConfigs.releaseConfig(), prCfg);

    provider.mapAllIds();
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      IdMapMapper idm = session.getMapper(IdMapMapper.class);
      NameUsageMapper num = session.getMapper(NameUsageMapper.class);

      // the released id of every usage, grouped by the name it carries
      Map<String, Set<String>> usageIdsByName = new HashMap<>();
      num.processDataset(projectKey, null, null).forEach(nu -> {
        var mapped = idm.getUsage(projectKey, nu.getId());
        usageIdsByName.computeIfAbsent(nu.getName().getId(), k -> new HashSet<>())
                      .add(mapped == null ? nu.getId() : mapped);
      });
      assertFalse(usageIdsByName.isEmpty());

      for (var entry : usageIdsByName.entrySet()) {
        String nameID = idm.getName(projectKey, entry.getKey());
        assertNotNull("name " + entry.getKey() + " was not mapped", nameID);
        assertTrue("name id " + nameID + " is not the id of any of its own usages " + entry.getValue(),
          entry.getValue().contains(nameID));
      }
      // every name with a usage is mapped exactly once, and nothing else is
      assertEquals(usageIdsByName.size(), idm.countName(projectKey));
    }
  }

  @Test
  public void nameIdsAreOffByDefault() throws Exception {
    init(TestConfigs.releaseConfig(), new ProjectReleaseConfig());
    provider.mapAllIds();
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      assertEquals(0, session.getMapper(IdMapMapper.class).countName(projectKey));
    }
  }

  /**
   * An extended release maps temporary usage ids only, so the usages it copied from its base release keep their stable
   * ids and have no id mapping. A name has to keep the id it already carries from one of those usages - the name id
   * of the base release - instead of taking the id just issued to one of its merged usages.
   */
  @Test
  public void mapNameIdsKeepsStableIds() throws Exception {
    var prCfg = new ProjectReleaseConfig();
    prCfg.stableNameIds = true;
    init(TestConfigs.releaseConfig(), prCfg);

    // a base release name with the id of its kept synonym, and a merged accepted usage that got a new stable id
    insertName("B2");
    insertUsage("B2", "B2", null);
    insertUsage("tmp1", "B2", null);
    // a merged name with a kept accepted usage and a merged synonym that got a new stable id
    insertName("nm2");
    insertUsage("F7", "nm2", null);
    insertUsage("tmp2", "nm2", "F7");
    // a name whose own id is also the id of its unmapped, temporary usage
    insertName("x1");
    insertUsage("x1", "x1", null);
    insertUsage("tmp3", "x1", "x1");
    // the same with an OTU code, a stable id that is not LATIN29
    insertName("x2");
    insertUsage("x2", "x2", null);
    insertUsage("tmp4", "x2", "x2");

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      IdMapMapper idm = session.getMapper(IdMapMapper.class);
      idm.mapUsage(projectKey, "tmp1", "C3");
      idm.mapUsage(projectKey, "tmp2", "G8");
      idm.mapUsage(projectKey, "tmp3", "H9");
      idm.mapUsage(projectKey, "tmp4", "BOLD.AAA3374");

      idm.mapNamesFromUsages(projectKey, null);

      assertEquals("B2", idm.getName(projectKey, "B2")); // the id it already has
      assertEquals("F7", idm.getName(projectKey, "nm2")); // a kept stable id is as stable as a new one, accepted first
      assertEquals("H9", idm.getName(projectKey, "x1")); // a stable id beats the name's own temporary one
      assertEquals("BOLD.AAA3374", idm.getName(projectKey, "x2")); // every mapped id is stable
    }
  }

  private void insertName(String id) {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var n = TestEntityGenerator.newMinimalName(projectKey, id, "Abies alba", Rank.SPECIES);
      session.getMapper(NameMapper.class).create(n);
    }
  }

  /**
   * @param acceptedId null for an accepted usage, otherwise the id of the accepted usage of a synonym
   */
  private void insertUsage(String id, String nameId, @Nullable String acceptedId) {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var n = session.getMapper(NameMapper.class).get(DSID.of(projectKey, nameId));
      if (acceptedId == null) {
        var t = TestEntityGenerator.newMinimalTaxon(projectKey, id, null, Rank.SPECIES, "Abies alba");
        t.setName(n);
        session.getMapper(TaxonMapper.class).create(t);
      } else {
        var s = TestEntityGenerator.newSynonym(n, acceptedId);
        s.setId(id);
        session.getMapper(SynonymMapper.class).create(s);
      }
    }
  }

  private void assertNew(String originalID, IdMapMapper idm) {
    var mappedID = idm.getUsage(projectKey, originalID);
    System.out.println(mappedID);
    assertTrue("34".compareTo(mappedID) < 0);
  }
}