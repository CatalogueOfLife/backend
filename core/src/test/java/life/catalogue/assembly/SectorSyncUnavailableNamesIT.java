package life.catalogue.assembly;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.*;
import life.catalogue.dao.NameDao;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.NameMapper;
import life.catalogue.db.mapper.NameMatchMapper;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.VerbatimSourceMapper;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.junit.*;
import life.catalogue.matching.nidx.NameIndexFactory;
import life.catalogue.release.XReleaseConfig;

import org.gbif.nameparser.api.Rank;

import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.apache.ibatis.session.SqlSession;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;

import jakarta.validation.Validation;

import static org.junit.Assert.*;

/**
 * Unavailable bare names of sources are copied into the project and block merged names, see txtree/unavailable/readme.md
 * https://github.com/CatalogueOfLife/backend/issues/1604
 */
public class SectorSyncUnavailableNamesIT extends SectorSyncTestBase {
  static final int BASE = 100;
  static final int LOW = 101;
  static final int SRC = 102;
  static final Set<String> BASE_BARE_NAMES = Set.of(
    "Chloriona jegoroviensis Vilbaste, 1980",
    "Funkhouserella bituberculata Yuan, 2002",
    "Megalocentrus Yuan, 2002",
    "Anchonomorpha Menon & Das, 1958",
    "Formosa Yang, 2009",
    "Odontochilus Cao, 2023",
    "Dubia Cao, 2023",
    "Chloriona vilbastei Dlabola, 1960",
    "Tibicen Latreille"
  );

  final static SqlSessionFactoryRule pg = new PgSetupRule();
  final static TreeRepoRule treeRepoRule = new TreeRepoRule();

  @ClassRule
  public final static TestRule classRules = RuleChain
    .outerRule(pg)
    .around(treeRepoRule);

  final TestDataRule dataRule = TestDataRule.empty();
  final NameMatchingRule matchingRule = new NameMatchingRule();
  final SyncFactoryRule syncFactoryRule = new SyncFactoryRule();

  @Rule
  public final TestRule testRules = RuleChain
    .outerRule(dataRule)
    .around(matchingRule)
    .around(syncFactoryRule);

  Sector membracidae;
  Sector aetalionidae;
  Sector low;
  Sector src;

  @Before
  public void init() throws Throwable {
    try (TxtTreeDataRule treeRule = new TxtTreeDataRule(List.of(
      new TxtTreeDataRule.TreeDataset(Datasets.COL, "txtree/unavailable/project.txtree", "COL Checklist", DatasetOrigin.PROJECT),
      new TxtTreeDataRule.TreeDataset(BASE, "txtree/unavailable/base", DatasetOrigin.EXTERNAL, DatasetType.TAXONOMIC),
      new TxtTreeDataRule.TreeDataset(LOW, "txtree/unavailable/low", DatasetOrigin.EXTERNAL, DatasetType.TAXONOMIC),
      new TxtTreeDataRule.TreeDataset(SRC, "txtree/unavailable/src", DatasetOrigin.EXTERNAL, DatasetType.TAXONOMIC)
    ))) {
      treeRule.before();
    }
    // text trees have no bare names: remove the usages of all names below the unranked Nomina of a source
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true);
         var st = session.getConnection().createStatement()
    ) {
      st.execute("DELETE FROM name_usage u USING name_usage p, name pn "
        + "WHERE u.dataset_key IN (" + BASE + "," + LOW + ") AND p.dataset_key=u.dataset_key AND p.id=u.parent_id "
        + "AND pn.dataset_key=p.dataset_key AND pn.id=p.name_id AND pn.scientific_name='Nomina'");
    }
    matchingRule.rematchAll();

    NameUsageBase hemiptera = getByName(Datasets.COL, Rank.ORDER, "Hemiptera");
    membracidae = sector(createSector(Sector.Mode.ATTACH, getByName(BASE, Rank.FAMILY, "Membracidae"), hemiptera));
    aetalionidae = sector(createSector(Sector.Mode.ATTACH, getByName(BASE, Rank.FAMILY, "Aetalionidae"), hemiptera));
    low = sector(createSector(Sector.Mode.MERGE, 2, LOW, null, null, null));
    src = sector(createSector(Sector.Mode.MERGE, 1, SRC, null, null, null));
  }

  static void enable() {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var dm = session.getMapper(DatasetMapper.class);
      var settings = dm.getSettings(Datasets.COL);
      settings.enable(Setting.UNAVAILABLE_BARE_NAMES);
      dm.updateSettings(Datasets.COL, settings, Users.TESTER);
    }
  }

  static List<Name> bareNames() {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      return session.getMapper(NameMapper.class).listOrphans(Datasets.COL, new Page(0, 100));
    }
  }

  static Set<String> labels(List<Name> names) {
    return names.stream().map(Name::getLabel).collect(Collectors.toCollection(TreeSet::new));
  }

  static void assertBaseBareNames(Sector owner) {
    var names = bareNames();
    assertEquals(new TreeSet<>(BASE_BARE_NAMES), labels(names));
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var nmm = session.getMapper(NameMatchMapper.class);
      var vsm = session.getMapper(VerbatimSourceMapper.class);
      for (Name n : names) {
        assertEquals(n.getLabel(), owner.getId(), n.getSectorKey());
        assertNotNull(n.getLabel(), n.getNomStatus());
        assertNotNull(n.getLabel() + " lacks a names index match", nmm.get(n));
        var v = vsm.getByName(n);
        assertNotNull(n.getLabel() + " lacks a verbatim source", v);
        assertEquals((Integer) BASE, v.getSourceDatasetKey());
      }
    }
  }

  @Test
  public void firstSectorOwnsBareNames() {
    enable();
    sync(membracidae);
    assertBaseBareNames(membracidae);

    // the other sector of the same source finds them
    sync(aetalionidae);
    assertBaseBareNames(membracidae);

    // a repeated sync deletes and copies them again
    sync(membracidae);
    assertBaseBareNames(membracidae);

    // without the owning sector the next sync of another sector of the source copies them
    deleteFull(membracidae);
    assertTrue(bareNames().isEmpty());
    sync(aetalionidae);
    assertBaseBareNames(aetalionidae);

    // a deletion that keeps the higher taxa of a sector does not keep its bare names
    delete(aetalionidae);
    assertTrue(bareNames().isEmpty());
  }

  @Test
  public void off() {
    sync(membracidae);
    sync(aetalionidae);
    sync(low);
    var imp = sync(src);
    assertTrue(bareNames().isEmpty());
    assertNotNull(getByName(Datasets.COL, Rank.SPECIES, "Chloriona jegoroviensis"));
    assertNotNull(getByName(Datasets.COL, Rank.GENUS, "Megalocentrus"));
    assertNull(imp.getIgnoredByReasonCount().get(IgnoreReason.UNAVAILABLE_NAME));
  }

  @Test
  public void mergeBlocked() {
    enable();
    sync(membracidae);
    sync(aetalionidae);
    sync(low);
    assertBlocked(sync(src));
  }

  /**
   * An extended release shares one merge config between all its sectors, so the names are loaded once
   * and every merge adds the ones it copied.
   */
  @Test
  public void mergeBlockedSharedConfig() {
    enable();
    var xcfg = new XReleaseConfig();
    xcfg.unavailableNamesMaxRank = null;
    var cfg = new TreeMergeHandlerConfig(SqlSessionFactoryRule.getSqlSessionFactory(), xcfg, Datasets.COL, Users.TESTER);
    sync(membracidae);
    sync(aetalionidae);
    sync(low, cfg);
    assertBlocked(sync(src, cfg));
  }

  /**
   * By default an extended release only uses the bare names of species and below to block merged names.
   */
  @Test
  public void mergeBlockedSharedConfigRankCutoff() {
    enable();
    var cfg = new TreeMergeHandlerConfig(SqlSessionFactoryRule.getSqlSessionFactory(), new XReleaseConfig(), Datasets.COL, Users.TESTER);
    sync(membracidae);
    sync(aetalionidae);
    sync(low, cfg);
    var imp = sync(src, cfg);
    assertNull(getByName(Datasets.COL, Rank.SPECIES, "Chloriona jegoroviensis"));
    assertNull(getByName(Datasets.COL, Rank.SPECIES, "Funkhouserella bituberculata"));
    // the genus nomen nudum does not count
    assertNotNull(getByName(Datasets.COL, Rank.GENUS, "Megalocentrus"));
    assertNotNull(getByName(Datasets.COL, Rank.SPECIES, "Megalocentrus niger"));
    assertEquals(2, (int) imp.getIgnoredByReasonCount().get(IgnoreReason.UNAVAILABLE_NAME));
    assertNull(imp.getIgnoredByReasonCount().get(IgnoreReason.IGNORED_PARENT));
  }

  /**
   * The one-off for the extended release on a base release that was built before the setting existed:
   * the unavailable bare names of the base sources are read into the dataset directly, without any sync.
   */
  @Test
  public void baseSourceBareNames() throws Exception {
    enable();
    final var factory = SqlSessionFactoryRule.getSqlSessionFactory();
    var sectors = BaseSourceBareNames.sectors(factory, Datasets.COL);
    // attach and union sectors only, in the order of their keys
    assertEquals(List.of(membracidae.getId(), aetalionidae.getId()), sectors.stream().map(Sector::getId).toList());

    int copied = 0;
    for (Sector s : sectors) {
      copied += BaseSourceBareNames.copy(factory, NameMatchingRule.getIndex(), s, Users.TESTER);
    }
    assertEquals(BASE_BARE_NAMES.size(), copied);
    // the first sector of the source owns them and nothing else was copied
    assertBaseBareNames(membracidae);
    assertNull(getByName(Datasets.COL, Rank.FAMILY, "Membracidae"));

    // a second run finds them
    for (Sector s : sectors) {
      assertEquals(0, BaseSourceBareNames.copy(factory, NameMatchingRule.getIndex(), s, Users.TESTER));
    }
    assertBaseBareNames(membracidae);

    // and the species among them block merges
    var cfg = new TreeMergeHandlerConfig(factory, new XReleaseConfig(), Datasets.COL, Users.TESTER);
    sync(low, cfg);
    var imp = sync(src, cfg);
    assertNull(getByName(Datasets.COL, Rank.SPECIES, "Chloriona jegoroviensis"));
    assertNotNull(getByName(Datasets.COL, Rank.GENUS, "Megalocentrus"));
    assertEquals(2, (int) imp.getIgnoredByReasonCount().get(IgnoreReason.UNAVAILABLE_NAME));
  }

  private void assertBlocked(SectorImport imp) {
    // equal authorship
    assertNull(getByName(Datasets.COL, Rank.SPECIES, "Chloriona jegoroviensis"));
    assertNull(getByName(Datasets.COL, Rank.SPECIES, "Funkhouserella bituberculata"));
    // no authorship, and its children go with it
    assertNull(getByName(Datasets.COL, Rank.GENUS, "Megalocentrus"));
    assertNull(getByName(Datasets.COL, Rank.SPECIES, "Megalocentrus niger"));
    assertEquals(3, (int) imp.getIgnoredByReasonCount().get(IgnoreReason.UNAVAILABLE_NAME));
    assertEquals(1, (int) imp.getIgnoredByReasonCount().get(IgnoreReason.IGNORED_PARENT));

    // homonyms by other authors
    assertEquals("Champion, 1902", getByName(Datasets.COL, Rank.GENUS, "Anchonomorpha").getName().getAuthorship());
    assertEquals("Ivanova, 2004", getByName(Datasets.COL, Rank.GENUS, "Formosa").getName().getAuthorship());
    // another rank
    assertNotNull(getByName(Datasets.COL, Rank.GENUS, "Odontochilus"));
    // no authorship, but the source of the nomen nudum has an available homonym
    assertNotNull(getByName(Datasets.COL, Rank.GENUS, "Dubia"));
    // the same author, but the nomen nudum is of another year
    assertEquals("Dlabola, 1961", getByName(Datasets.COL, Rank.SPECIES, "Chloriona vilbastei").getName().getAuthorship());
    // the same author, but the source of the nomen nudum also lists the name as available
    assertEquals("Latreille, 1825", getByName(Datasets.COL, Rank.GENUS, "Tibicen").getName().getAuthorship());
    // the nomen nudum of a less trusted source
    assertNotNull(getByName(Datasets.COL, Rank.SPECIES, "Chloriona glaucescens"));
    assertNotNull(getByName(Datasets.COL, Rank.GENUS, "Funkhouserella"));

    // the bare names of both sources stay
    var expected = new TreeSet<>(BASE_BARE_NAMES);
    expected.add("Chloriona glaucescens Fieber, 1866");
    assertEquals(expected, labels(bareNames()));
  }

  @Test
  public void orphanRemovalKeepsThem() throws SQLException {
    enable();
    sync(membracidae);
    // any other bare name of the project
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Name n = new Name();
      n.setDatasetKey(Datasets.COL);
      n.setId("orphan");
      n.setScientificName("Orphanus solus");
      n.setRank(Rank.SPECIES);
      n.setType(org.gbif.nameparser.api.NameType.SCIENTIFIC);
      n.setOrigin(Origin.USER);
      n.setNomStatus(NomStatus.NOT_ESTABLISHED);
      n.applyUser(Users.TESTER);
      session.getMapper(NameMapper.class).create(n);
    }
    assertEquals(BASE_BARE_NAMES.size() + 1, bareNames().size());

    var nDao = new NameDao(SqlSessionFactoryRule.getSqlSessionFactory(), NameUsageIndexService.passThru(), NameIndexFactory.passThru(),
      Validation.buildDefaultValidatorFactory().getValidator());
    assertEquals(1, nDao.deleteOrphans(Datasets.COL, Users.TESTER, true));
    assertBaseBareNames(membracidae);
    // the editor API passes no flag: the setting of the dataset decides
    assertEquals(0, nDao.deleteOrphans(Datasets.COL, Users.TESTER));
    assertBaseBareNames(membracidae);

    assertEquals(BASE_BARE_NAMES.size(), nDao.deleteOrphans(Datasets.COL, Users.TESTER, false));
    assertTrue(bareNames().isEmpty());
    // no match is left behind
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true);
         var st = session.getConnection().createStatement();
         var rs = st.executeQuery("SELECT count(*) FROM name_match m WHERE m.dataset_key=" + Datasets.COL
           + " AND NOT EXISTS (SELECT 1 FROM name n WHERE n.dataset_key=m.dataset_key AND n.id=m.name_id)")
    ) {
      rs.next();
      assertEquals(0, rs.getInt(1));
    }
  }
}
