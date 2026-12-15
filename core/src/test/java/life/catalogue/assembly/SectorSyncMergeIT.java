package life.catalogue.assembly;

import life.catalogue.TestUtils;
import life.catalogue.api.model.*;
import life.catalogue.api.vocab.*;
import life.catalogue.api.vocab.area.Gazetteer;
import life.catalogue.api.vocab.area.GenericArea;
import life.catalogue.common.util.YamlUtils;
import life.catalogue.dao.*;
import life.catalogue.db.mapper.*;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.img.ThumborConfig;
import life.catalogue.img.ThumborService;
import life.catalogue.junit.*;
import life.catalogue.matching.decision.DecisionRematchRequest;
import life.catalogue.matching.decision.DecisionRematcher;
import life.catalogue.matching.decision.SectorRematchRequest;
import life.catalogue.matching.decision.SectorRematcher;
import life.catalogue.matching.nidx.NameIndexFactory;
import life.catalogue.release.XReleaseConfig;

import org.gbif.nameparser.api.Rank;

import java.io.IOException;
import java.net.URI;
import java.util.*;

import org.apache.ibatis.io.Resources;
import org.apache.ibatis.session.SqlSession;
import org.junit.Assume;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;

import jakarta.validation.Validation;
import jakarta.validation.Validator;

import static org.junit.Assert.*;

/**
 * Parameterized SectorSync to test merge sectors with different sources.
 */
@RunWith(Parameterized.class)
public class SectorSyncMergeIT extends SectorSyncTestBase {
  private static final Logger LOG = LoggerFactory.getLogger(SectorSyncMergeIT.class);
  private static final TypeReference<List<EditorialDecision>> decisionListTypeRef = new TypeReference<>() {};
  private static final TypeReference<List<SectorProfile>> profileListTypeRef = new TypeReference<>() {};

  final static SqlSessionFactoryRule pg = new PgSetupRule(); //PgConnectionRule("col", "postgres", "postgres");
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

  int testNum = 0;
  String project;
  List<String> trees;

  ProjectTestInfo info;
  // the imports of the last syncAndCompare, one per sector
  final List<SectorImport> imports = new ArrayList<>();


  @Parameterized.Parameters(name = "{0}")
  public static Collection<Object[]> data() {
    return Arrays.asList(new Object[][] {
      {"exact-dupes", List.of("plazi")},
      {"metopiinae", List.of("taxref", "uksi")},
      {"machaeridia", List.of("pbdb")},
      {"africasia", List.of("systema-dipterorum", "plz20443", "plz37588")},
      {"literature", List.of("bionames", "afd-lit")},
      {"carcharhinus", List.of("worms", "itis", "taxref", "iucn", "dutch")},
      {"abas", List.of("worms", "pbdb")},
      {"doryphora", List.of("worms", "wcvp", "3i", "coleo", "pbdb", "zoobank")},
      {"bolyeriidae", List.of("itis", "reptiledb", "uksi", "pbdb")},
      {"myosotis", List.of("taxref", "uksi", "pbdb", "bavaria")},
      {"tetralobus", List.of("wfo", "bouchard", "plazi")},
      {"cactus", List.of("wfo", "wcvp", "grin", "taxref", "tpl", "pbdb")},
      {"aphanizomenon", List.of("worms","ncbi","dyntaxa")}, // https://github.com/CatalogueOfLife/xcol/issues/146
      {"falcata", List.of("griis")}, // https://github.com/CatalogueOfLife/xcol/issues/183
      {"anas", List.of("worms", "azores")},
      {"author-dupes", List.of("iucn", "beetles", "swiss", "taxref", "taiwan", "plazi1", "fake")},
      {"rankorder", List.of("itis", "wcvp", "wfo", "tpl")},
      {"vernacular", List.of("v1", "v2")}, // extended trees
      {"sector-parents", List.of("none", "subject", "target", "subject-target")},
      {"sic", List.of("millibase")},
      {"protoperidinium", List.of("itis", "worms", "brazil", "taxref", "dyntaxa", "artsnavebasen", "griis")},
      {"clavaria", List.of("unite")},
      {"issues", List.of("bad")},
      {"subgenera", List.of("carabcat", "2021")},
      {"subgenera-fam", List.of("carabcat", "2021")},
      {"proparte", List.of("3i")},
      {"homonyms", List.of("worms", "itis", "wcvp", "taxref", "ala", "ipni", "irmng")},
      {"convulatum", List.of("dyntaxa")},
      {"unranked", List.of("palaeo")},
      {"circular", List.of("src1", "src2", "src3")},
      {"biota2", List.of("ipni")},
      {"biota", List.of("wcvp", "lcvp", "ipni")}, // TODO: should be merged: Biota macrocarpa hort. ex Gordon AND Biota macrocarpa Godr.
      {"saccolomataceae", List.of("orthiopteris")},
      {"protected", List.of("src")}, // XReleaseConfig.protectedGroups shields the Carabus subtree from merges
      {"bareauthorship", List.of("src")}, // bare-name merge candidates must be filtered by authorship, see readme.md
      {"genushomonyms", List.of("src")}, // genus homonyms decided by the lowest shared rank, see readme.md
      {"placementconflict", List.of("article", "species")}, // misplaced source genera and homonyms of disparate groups, see readme.md
      {"environment", List.of("src")}, // merges fill in missing environments & temporal ranges, never extinct, see readme.md
      {"profiles", List.of("src")}, // sector profiles cascade and their blocklists reach the merge, see readme.md
      {"nametypes", List.of("src")}, // a name type filter drops parsed and unparsable names alike, see readme.md
      {"placeholder-anchor", List.of("src")}, // placeholders snap to the taxon they are anchored on, see readme.md
      {"suffixrank", List.of("zoobank", "src", "insects")}, // uninomials with the suffix of another rank snap to that name, see readme.md
      {"numerals", List.of("src", "src2")}, // numerals in zoological epithets written out in Latin, see readme.md
      {"numerals-off", List.of("src", "src2")}, // the same with the correction switched off in the XRelease config
      {"crossstatus", List.of("src")} // a match of another status still adds name facts, never the authorship, see readme.md
    });
  }

  public SectorSyncMergeIT(String project, List<String> trees) {
    this.project = project.toLowerCase();
    this.trees = trees;
  }

  public static TxtTreeDataRule.TreeDataset getProjectDataRule(String project) {
    return new TxtTreeDataRule.TreeDataset(Datasets.COL, "txtree/" + project + "/project.txtree", "COL Checklist", DatasetOrigin.PROJECT);
  }

  public static class ProjectTestInfo {
    public final String project;
    public final List<String> sources;
    public final List<Sector> sectors = new ArrayList<>();
    public final List<EditorialDecision> decisions = new ArrayList<>();
    public final List<SectorProfile> profiles = new ArrayList<>();
    public final List<TxtTreeDataRule.TreeDataset> rules = new ArrayList<>();
    public boolean rematchSectors = false; // do we need to rematch sectors?
    public XReleaseConfig cfg;

    public ProjectTestInfo(String project, List<String> sources) {
      this.project = project;
      this.sources = sources;
    }

    public TreeMergeHandlerConfig buildMergeConfig() {
      return new TreeMergeHandlerConfig(PgSetupRule.getSqlSessionFactory(), cfg, Datasets.COL, Users.TESTER);
    }
  }

  public static ProjectTestInfo setupProject(String project, List<String> sources) throws Throwable {
    ProjectTestInfo info = new ProjectTestInfo(project, sources);
    // load text trees & create sectors
    info.rules.add(getProjectDataRule(project));
    int dkey = 100;
    for (String tree : sources) {
      String resource = "txtree/"+project + "/" + tree.toLowerCase();
      boolean nomenclatural = tree.equalsIgnoreCase("ipni") || tree.equalsIgnoreCase("zoobank");
      info.rules.add(
        new TxtTreeDataRule.TreeDataset(dkey, resource, DatasetOrigin.EXTERNAL, nomenclatural ? DatasetType.NOMENCLATURAL : DatasetType.TAXONOMIC)
      );
      Sector s;
      // do we have a sector file?
      try {
        s = YamlUtils.read(Sector.class, Resources.getResourceAsStream(resource + ".yaml"));
        if (s.getSubject() != null || s.getTarget() != null) {
          info.rematchSectors = true;
        }
      } catch (IOException e) {
        s = new Sector(); // use defaults
      }

      s.setDatasetKey(Datasets.COL);
      s.setSubjectDatasetKey(dkey);
      s.setMode(Sector.Mode.MERGE);
      if (s.getSettings().getEntities() == null) {
        // default entities
        s.getSettings().setEntities(Set.of(EntityType.NAME_USAGE, EntityType.VERNACULAR, EntityType.TYPE_MATERIAL));
      }
      s.setPriority(dkey-99);
      s.addNote(tree);
      info.sectors.add(s);

      // do we have a decisions file?
      try {
        var decisions = YamlUtils.read(decisionListTypeRef, Resources.getResourceAsStream(resource + "-decisions.yaml"));
        for (var d : decisions) {
          d.setDatasetKey(Datasets.COL);
          d.setSubjectDatasetKey(dkey);
          info.decisions.add(d);
        }
      } catch (IOException e) {
        // swallow
      }

      dkey++;
    }

    try (TxtTreeDataRule treeRule = new TxtTreeDataRule(info.rules)) {
      treeRule.before();
    }

    // do we have a sector profiles file?
    try {
      info.profiles.addAll(YamlUtils.read(profileListTypeRef, Resources.getResourceAsStream("txtree/" + project + "/profiles.yaml")));
    } catch (IOException e) {
      // only the project defaults then
    }

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      // project defaults
      var defaults = new SectorProfile();
      defaults.setDatasetKey(Datasets.COL);
      defaults.setTitle("Project defaults");
      defaults.getSettings().setRemoveOrdinals(true);
      defaults.applyUser(Users.TESTER);
      session.getMapper(SectorProfileMapper.class).create(defaults);
      for (var p : info.profiles) {
        p.setDatasetKey(Datasets.COL);
        p.applyUser(Users.TESTER);
        session.getMapper(SectorProfileMapper.class).create(p);
      }

      SectorMapper sm = session.getMapper(SectorMapper.class);
      for (var s : info.sectors) {
        s.applyUser(Users.TESTER);
        sm.create(s);
        // bare name hack - if the keyword "bare name" is found in sector notes we will remove all usages!
        if (s.getNote() != null && s.getNote().contains("bare name")) {
          LOG.info("Convert all usages from source {} into bare names", s.getSubjectDatasetKey());
          var num = session.getMapper(NameUsageMapper.class);
          num.deleteByDataset(s.getSubjectDatasetKey());
        }
      }
      var dm = session.getMapper(DecisionMapper.class);
      for (var d : info.decisions) {
        d.applyUser(Users.TESTER);
        dm.create(d);
      }
    }

    // do we have a merge handler config file?
    try {
      info.cfg = YamlUtils.read(XReleaseConfig.class, Resources.getResourceAsStream("txtree/"+project + "/xcfg.yaml"));
    } catch (IOException e) {
      info.cfg = new XReleaseConfig();
    }

    //dumpNidx();
    if (info.rematchSectors || !info.decisions.isEmpty()) {
      // rematch sector subject/target
      final Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
      if (info.rematchSectors) {
        var nDao = new NameDao(SqlSessionFactoryRule.getSqlSessionFactory(), NameUsageIndexService.passThru(), NameIndexFactory.passThru(), validator);
        var tdao = new TaxonDao(SqlSessionFactoryRule.getSqlSessionFactory(), nDao, null, new ThumborService(new ThumborConfig()), NameUsageIndexService.passThru(), null, validator);
        SectorDao dao = new SectorDao(SqlSessionFactoryRule.getSqlSessionFactory(), NameUsageIndexService.passThru(), tdao, validator);
        var req = new SectorRematchRequest();
        req.setTarget(true);
        req.setSubject(true);
        req.setDatasetKey(Datasets.COL);
        SectorRematcher.match(dao, req, Users.TESTER);
      }
      if (!info.decisions.isEmpty()) {
        var dao = new DecisionDao(SqlSessionFactoryRule.getSqlSessionFactory(), NameUsageIndexService.passThru(), validator);
        var req = new DecisionRematchRequest();
        req.setDatasetKey(Datasets.COL);
        DecisionRematcher.match(dao, req, Users.TESTER);
      }
    }
    return info;
  }

  @Before
  public void init () throws Throwable {
    System.out.printf("\n\n*** Project %s ***\n\n", project);
    LOG.info("Project {}. Trees: {}", project, trees);
    testNum++;
    // load text trees & create sectors
    this.info = setupProject(project, trees);
    // rematch all names
    matchingRule.rematchAll();
  }

  static void dumpNidx() {
    System.out.println("\nNames Index from postgres:");
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      session.getMapper(NamesIndexMapper.class).processAll().forEach(System.out::println);
    }
  }

  private NameUsageBase getOneUsage(NameUsageMapper num, Name n) {
    var usages = num.listByNameID(n.getDatasetKey(), n.getId(), new Page());
    assertEquals(1, usages.size());
    return usages.get(0);
  }

  /**
   * Placeholders, informal and other names are dropped for their type, whether parsed or not
   */
  public void nametypesValidate() {
    var ignored = imports.get(0).getIgnoredByReasonCount();
    assertEquals(2, (int) ignored.get(IgnoreReason.NAME_PLACEHOLDER));
    assertEquals(2, (int) ignored.get(IgnoreReason.NAME_INFORMAL));
    assertEquals(2, (int) ignored.get(IgnoreReason.NAME_OTHER));
    assertEquals(3, ignored.size());
  }

  public void literatureValidate() {
    // check if reference were copied - cant be done with text tree easily
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var num = session.getMapper(NameUsageMapper.class);
      var nm = session.getMapper(NameMapper.class);
      var rm = session.getMapper(ReferenceMapper.class);
      var vsm = session.getMapper(VerbatimSourceMapper.class);

      for (Name n : nm.list(Datasets.COL, new Page(100))) {
        Reference ref;
        LOG.debug(n.getScientificName());
        switch (n.getScientificName()) {
          case "Aacanthocnema":
            // from bionames
            assertNotNull(n.getPublishedInId());
            ref = rm.get(DSID.of(Datasets.COL, n.getPublishedInId()));
            assertNotNull(ref);
            assertEquals("Tuthill, L. D., & Taylor, K. L. (1955). Australian genera of the Family Psyllidae (Hemiptera, Homoptera). Australian Journal of Zoology, 227–257. https://doi.org/10.1071/zo9550227", ref.getCitation());
            assertEquals("10.1071/zo9550227", ref.getCsl().getDOI());
            assertEquals("Australian genera of the Family Psyllidae (Hemiptera, Homoptera)", ref.getCsl().getTitle());
            break;

          case "Aacanthocnema burckhardti":
            // from bionames
            assertNotNull(n.getPublishedInId());
            ref = rm.get(DSID.of(Datasets.COL, n.getPublishedInId()));
            assertNotNull(ref);
            assertEquals("A new genus and ten new species of jumping plant lice (Hemiptera: Triozidae) from Allocasuarina (Casuarinaceae) in Australia. (2011). Zootaxa, 3009, 1–45. https://doi.org/10.11646/zootaxa.3009.1.1", ref.getCitation());
            assertEquals("10.11646/zootaxa.3009.1.1", ref.getCsl().getDOI());
            assertEquals("https://bionames.org/references/08f3a09b1eb3a4e3c8a83c26b7911de9", ref.getCsl().getURL());
            assertEquals("A new genus and ten new species of jumping plant lice (Hemiptera: Triozidae) from Allocasuarina (Casuarinaceae) in Australia", ref.getCsl().getTitle());
            var u = getOneUsage(num, n);
            var vs = vsm.getByName(u.getName());
            var v = vsm.addSources(vs);
            assertNotNull(v);
            assertEquals(1, v.getSecondarySources().size());
            break;

          case "Aacanthocnema dobsoni":
            // from afd
            assertNotNull(n.getPublishedInId());
            ref = rm.get(DSID.of(Datasets.COL, n.getPublishedInId()));
            assertNotNull(ref);
            assertEquals("Froggatt, W. W. (1903). Australian Psyllidae. Part III. Proceedings of the Linnean Society of New South Wales, 315–337 (+ 2). https://biodiversity.org.au/afd/publication/c55e5de7-a0e1-4287-b023-547032310e04", ref.getCitation());
            assertNull(ref.getCsl().getDOI());
            assertEquals("https://biodiversity.org.au/afd/publication/c55e5de7-a0e1-4287-b023-547032310e04", ref.getCsl().getURL());
            assertEquals("Australian Psyllidae. Part III", ref.getCsl().getTitle());
            break;

          default:
            assertNull(n.getPublishedInId());
        }
        assertNull(n.getPublishedInPage());
        assertNull(n.getPublishedInPageLink());
      }
    }
  }

  @Test
  public void syncAndCompare() throws Throwable {
    var mcfg = info.buildMergeConfig();
    imports.clear();
    for (var s : info.sectors) {
      imports.add(sync(s, mcfg));
    }
    assertTree(project, Datasets.COL, null, getClass().getResourceAsStream("/txtree/" + project + "/expected.txtree"));

    try {
      var method = SectorSyncMergeIT.class.getMethod(project+"Validate");
      LOG.info("Validate results with specific validation method");
      method.invoke(this);

    } catch (NoSuchMethodException e) {
      // fine
    }

    // do once more with decisions?
    var decRes = getClass().getResourceAsStream("/txtree/" + project + "/decisions.yaml");
    if (decRes != null) {
      LOG.info("Test project {} again with decisions!", project);
      // reset project
      DatasetDao ddao = new DatasetDao(null, null, null, null, TestUtils.mockedBroker());
      try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(false)) {
        ddao.deleteData(Datasets.COL, session);
        session.commit();
      }
      try (TxtTreeDataRule treeRule = new TxtTreeDataRule(List.of(getProjectDataRule(project)))) {
        treeRule.before();
      }
      matchingRule.rematch(Datasets.COL);

      // create decisions
      final var ref = new TypeReference<List<EditorialDecision>>() {};
      List<EditorialDecision> decisions = YamlUtils.read(ref, decRes);
      // update subject & source keys
      Map<String, Integer> sourceKeys = new HashMap<>();
      for (var s : info.sectors) {
        if (s.getNote() != null) {
          sourceKeys.put(s.getNote().trim().toLowerCase(), s.getSubjectDatasetKey());
        }
      }
      try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
        DecisionMapper dm = session.getMapper(DecisionMapper.class);
        for (var d : decisions) {
          String tree = d.getNote().trim().toLowerCase();
          if (!sourceKeys.containsKey(tree)) {
            throw new IllegalStateException("Could not find decision subject dataset " + d.getNote());
          }
          d.setDatasetKey(Datasets.COL);
          d.setSubjectDatasetKey(sourceKeys.get(tree));
          d.setOriginalSubjectId(d.getSubject().getId());
          d.applyUser(Users.TESTER);
          dm.create(d);
        }
      }

      // sync and verify
      syncAll(null, mcfg);
      assertTree(project, Datasets.COL, getClass().getResourceAsStream("/txtree/" + project + "/expected-with-decisions.txtree"));
    }

    switch (project) {
      case "vernacular":
        validateVernacular(); break;
    }
  }

  /**
   * A merge sector also enriches usages it does not own, e.g. with vernacular names which are part of the search documents.
   * Reindexing only the usages the sector owns leaves those documents stale, so the sync must reindex the enriched ones too.
   */
  @Test
  public void reindexEnrichedUsages() throws Throwable {
    Assume.assumeTrue("vernacular".equals(project));
    var index = Mockito.spy(NameUsageIndexService.passThru());
    var factory = syncFactoryRule.factory(index);
    var mcfg = info.buildMergeConfig();
    // v1 adds a german name to the project's own Arthropoda, which no sector owns
    assertReindexed(index, factory, info.sectors.get(0), mcfg, Rank.PHYLUM, "Arthropoda");
    // v2 adds german names to Aedes albopictus, which was created by v1
    assertReindexed(index, factory, info.sectors.get(1), mcfg, Rank.SPECIES, "Aedes albopictus");
  }

  /**
   * v2 adds german names to Aedes albopictus, a usage created by v1. Syncing v1 again deletes that usage,
   * which the foreign vernacular names must not block. https://github.com/CatalogueOfLife/backend/issues/1585
   */
  @Test
  public void resyncSectorWhoseUsagesCarryAnotherSectorsVernaculars() throws Throwable {
    Assume.assumeTrue("vernacular".equals(project));
    var factory = syncFactoryRule.factory(NameUsageIndexService.passThru());
    var mcfg = info.buildMergeConfig();
    for (Sector s : List.of(info.sectors.get(0), info.sectors.get(1), info.sectors.get(0))) {
      SectorSync ss = factory.project(s, null, TestDataRule.TEST_USER.getKey());
      ss.setMergeCfg(mcfg);
      ss.run();
      assertEquals("sync of sector " + s.getId() + " failed: " + ss.getState().getError(), JobStatus.FINISHED, ss.getStatus());
    }
    // the names v2 added to usages of v1 are attached to their new usages again
    validateVernacular();
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var vnames = session.getMapper(VernacularNameMapper.class).listByTaxon(getByName(Datasets.COL, Rank.SPECIES, "Aedes albopictus"));
      assertEquals(2, vnames.size());
      vnames.forEach(vn -> assertEquals(info.sectors.get(1).getId(), vn.getSectorKey()));
    }
  }

  /**
   * Editors can attach any extension to a usage of a sector, and a relation of another sector can point into it.
   * A resync of the sector deletes its usages and copies them again under their previous ids, and must take all of
   * them along, while the taxon properties the sector owns itself are deleted with it.
   * https://github.com/CatalogueOfLife/backend/issues/1585
   */
  @Test
  public void resyncSectorWhoseUsagesCarryForeignEntities() throws Throwable {
    Assume.assumeTrue("vernacular".equals(project));
    var factory = syncFactoryRule.factory(NameUsageIndexService.passThru());
    var mcfg = info.buildMergeConfig();
    final Sector v1 = info.sectors.get(0);
    final int user = TestDataRule.TEST_USER.getKey();
    sync(factory, mcfg, v1);

    final var aedes = getByName(Datasets.COL, Rank.SPECIES, "Aedes albopictus");
    final var musca = getByName(Datasets.COL, Rank.SPECIES, "Musca domestica");
    // the project's own phylum, which no sector owns
    final var arthropoda = getByName(Datasets.COL, Rank.PHYLUM, "Arthropoda");
    assertEquals(v1.getId(), aedes.getSectorKey());
    assertNull(arthropoda.getSectorKey());
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var d = new Distribution();
      d.copyArea(new GenericArea("Europe"));
      session.getMapper(DistributionMapper.class).create(withUser(d, user), aedes.getId());

      var m = new Media();
      m.setUrl(URI.create("https://example.org/aedes.jpg"));
      session.getMapper(MediaMapper.class).create(withUser(m, user), aedes.getId());

      var pm = session.getMapper(TaxonPropertyMapper.class);
      pm.create(withUser(property("habitat", "urban", null), user), aedes.getId());
      // a property the sector owns itself is deleted with it
      pm.create(withUser(property("habitat", "copied", v1.getId()), user), aedes.getId());

      var t = new Treatment();
      t.setDatasetKey(Datasets.COL);
      t.setId(aedes.getId());
      t.setDocument("Bites in daylight");
      t.setFormat(TreatmentFormat.PLAIN_TEXT);
      session.getMapper(TreatmentMapper.class).create(withUser(t, user));

      // only the related end is in the sector
      var si = new SpeciesInteraction();
      si.setDatasetKey(Datasets.COL);
      si.setType(SpeciesInteractionType.EATS);
      si.setTaxonId(arthropoda.getId());
      si.setRelatedTaxonId(aedes.getId());
      session.getMapper(SpeciesInteractionMapper.class).create(withUser(si, user));

      // both ends are in the sector
      var tc = new TaxonConceptRelation();
      tc.setDatasetKey(Datasets.COL);
      tc.setType(TaxonConceptRelType.OVERLAPS);
      tc.setTaxonId(aedes.getId());
      tc.setRelatedTaxonId(musca.getId());
      session.getMapper(TaxonConceptRelationMapper.class).create(withUser(tc, user));
    }

    sync(factory, mcfg, v1);

    final var aedes2 = getByName(Datasets.COL, Rank.SPECIES, "Aedes albopictus");
    final var musca2 = getByName(Datasets.COL, Rank.SPECIES, "Musca domestica");
    assertEquals("the copy of a source usage keeps its id", aedes.getId(), aedes2.getId());
    assertEquals(musca.getId(), musca2.getId());
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      assertEquals(1, session.getMapper(DistributionMapper.class).listByTaxon(aedes2).size());
      assertEquals(1, session.getMapper(MediaMapper.class).listByTaxon(aedes2).size());
      var props = session.getMapper(TaxonPropertyMapper.class).listByTaxon(aedes2);
      assertEquals(1, props.size());
      assertEquals("urban", props.getFirst().getValue());
      assertNotNull(session.getMapper(TreatmentMapper.class).get(aedes2));

      var sis = session.getMapper(SpeciesInteractionMapper.class).listByRelatedTaxon(aedes2);
      assertEquals(1, sis.size());
      assertEquals(arthropoda.getId(), sis.getFirst().getTaxonId());

      var tcs = session.getMapper(TaxonConceptRelationMapper.class).listByTaxon(aedes2);
      assertEquals(1, tcs.size());
      assertEquals(musca2.getId(), tcs.getFirst().getRelatedTaxonId());
    }
  }

  /**
   * A merge adds distributions, media and taxon properties to existing usages,
   * but skips distributions of an existing area and properties of an existing key, even if their values differ.
   */
  @Test
  public void mergeExtensionsIntoExistingUsages() throws Throwable {
    Assume.assumeTrue("vernacular".equals(project));
    var factory = syncFactoryRule.factory(NameUsageIndexService.passThru());
    var mcfg = info.buildMergeConfig();
    final Sector v1 = info.sectors.get(0);
    final int srcKey = v1.getSubjectDatasetKey();
    final int user = TestDataRule.TEST_USER.getKey();

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      v1.getSettings().setEntities(Set.of(EntityType.NAME_USAGE, EntityType.DISTRIBUTION, EntityType.MEDIA, EntityType.TAXON_PROPERTY));
      session.getMapper(SectorMapper.class).update(v1);
      // external source datasets have no id sequences
      session.getMapper(DatasetPartitionMapper.class).createSequences(srcKey);

      var dm = session.getMapper(DistributionMapper.class);
      var pm = session.getMapper(TaxonPropertyMapper.class);
      // the project's own usage
      final var musca = getByName(Datasets.COL, Rank.SPECIES, "Musca domestica");
      assertNull(musca.getSectorKey());
      dm.create(withUser(distribution(Gazetteer.TDWG, "BZL", EstablishmentMeans.NATIVE), user), musca.getId());
      pm.create(withUser(property("habitat", "houses", null), user), musca.getId());

      // the source usage
      final var src = getByName(srcKey, Rank.SPECIES, "Musca domestica");
      dm.create(inDataset(distribution(Gazetteer.TDWG, "bzl", EstablishmentMeans.INTRODUCED), srcKey, user), src.getId());
      dm.create(inDataset(distribution(Gazetteer.TDWG, "EUR", EstablishmentMeans.NATIVE), srcKey, user), src.getId());
      pm.create(inDataset(property("habitat", "urban", null), srcKey, user), src.getId());
      pm.create(inDataset(property("size", "7mm", null), srcKey, user), src.getId());
      var m = new Media();
      m.setUrl(URI.create("https://example.org/musca.jpg"));
      session.getMapper(MediaMapper.class).create(inDataset(m, srcKey, user), src.getId());
    }

    // a resync replaces what the sector added before and must not duplicate anything
    for (int x = 0; x < 2; x++) {
      sync(factory, mcfg, v1);
      try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
        final var musca = getByName(Datasets.COL, Rank.SPECIES, "Musca domestica");
        var dists = session.getMapper(DistributionMapper.class).listByTaxon(musca);
        assertEquals(2, dists.size());
        for (var d : dists) {
          if (d.getArea().getId().equals("BZL")) {
            assertEquals(EstablishmentMeans.NATIVE, d.getEstablishmentMeans());
            assertNull(d.getSectorKey());
          } else {
            assertEquals("EUR", d.getArea().getId());
            assertEquals(v1.getId(), d.getSectorKey());
          }
        }

        var props = session.getMapper(TaxonPropertyMapper.class).listByTaxon(musca);
        assertEquals(2, props.size());
        for (var p : props) {
          if (p.getProperty().equals("habitat")) {
            assertEquals("houses", p.getValue());
          } else {
            assertEquals("size", p.getProperty());
            assertEquals("7mm", p.getValue());
            assertEquals(v1.getId(), p.getSectorKey());
          }
        }

        var media = session.getMapper(MediaMapper.class).listByTaxon(musca);
        assertEquals(1, media.size());
        assertEquals(v1.getId(), media.getFirst().getSectorKey());
        assertNotNull(media.getFirst().getVerbatimSourceKey());
      }
    }
  }

  /**
   * A merge copies name relations and species interactions of both created and matched usages,
   * skipping those existing already in the project or copied already, and those relating a target name to itself.
   */
  @Test
  public void mergeRelations() throws Throwable {
    Assume.assumeTrue("vernacular".equals(project));
    var factory = syncFactoryRule.factory(NameUsageIndexService.passThru());
    var mcfg = info.buildMergeConfig();
    final Sector v1 = info.sectors.get(0);
    final int srcKey = v1.getSubjectDatasetKey();
    final int user = TestDataRule.TEST_USER.getKey();

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      v1.getSettings().setEntities(Set.of(EntityType.NAME_USAGE, EntityType.NAME_RELATION, EntityType.SPECIES_INTERACTION));
      session.getMapper(SectorMapper.class).update(v1);
      // external source datasets have no id sequences
      session.getMapper(DatasetPartitionMapper.class).createSequences(srcKey);

      // both exist in the project already, Drosophila does not
      final var musca = getByName(Datasets.COL, Rank.SPECIES, "Musca domestica");
      final var diptera = getByName(Datasets.COL, Rank.ORDER, "Diptera");
      var nrm = session.getMapper(NameRelationMapper.class);
      nrm.create(withUser(nameRel(musca, diptera, NomRelType.HOMOTYPIC), user));
      var sim = session.getMapper(SpeciesInteractionMapper.class);
      sim.create(withUser(interaction(SpeciesInteractionType.EATS, musca, diptera), user));

      final var sMusca = getByName(srcKey, Rank.SPECIES, "Musca domestica");
      final var sDiptera = getByName(srcKey, Rank.ORDER, "Diptera");
      final var sDroso = getByName(srcKey, Rank.SPECIES, "Drosophila melanogaster");
      // existing ones
      nrm.create(inDataset(nameRel(sMusca, sDiptera, NomRelType.HOMOTYPIC), srcKey, user));
      sim.create(inDataset(interaction(SpeciesInteractionType.EATS, sMusca, sDiptera), srcKey, user));
      // new ones between a matched and a created usage
      nrm.create(inDataset(nameRel(sDroso, sMusca, NomRelType.SPELLING_CORRECTION), srcKey, user));
      sim.create(inDataset(interaction(SpeciesInteractionType.EATS, sMusca, sDroso), srcKey, user));
      // the same relation again must be copied only once, as the earlier one is not committed yet
      nrm.create(inDataset(nameRel(sDroso, sMusca, NomRelType.SPELLING_CORRECTION), srcKey, user));
      // two source names merged onto one target name relate it to itself, e.g. the genus Trionyx in XR 317037
      nrm.create(inDataset(nameRel(sMusca, sMusca, NomRelType.BASIONYM), srcKey, user));
    }

    // a resync replaces what the sector added before and must not duplicate anything
    for (int x = 0; x < 2; x++) {
      sync(factory, mcfg, v1);
      try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
        final var musca = getByName(Datasets.COL, Rank.SPECIES, "Musca domestica");
        final var diptera = getByName(Datasets.COL, Rank.ORDER, "Diptera");
        final var droso = getByName(Datasets.COL, Rank.SPECIES, "Drosophila melanogaster");
        assertEquals(v1.getId(), droso.getSectorKey());

        var rels = session.getMapper(NameRelationMapper.class).listByName(musca.getName());
        assertEquals(1, rels.size());
        assertEquals(diptera.getName().getId(), rels.getFirst().getRelatedNameId());
        assertNull(rels.getFirst().getSectorKey());

        rels = session.getMapper(NameRelationMapper.class).listByName(droso.getName());
        assertEquals(1, rels.size());
        assertEquals(NomRelType.SPELLING_CORRECTION, rels.getFirst().getType());
        assertEquals(musca.getName().getId(), rels.getFirst().getRelatedNameId());
        assertEquals(v1.getId(), rels.getFirst().getSectorKey());

        var sis = session.getMapper(SpeciesInteractionMapper.class).listByTaxon(musca);
        assertEquals(2, sis.size());
        for (var si : sis) {
          if (si.getRelatedTaxonId().equals(diptera.getId())) {
            assertNull(si.getSectorKey());
          } else {
            assertEquals(droso.getId(), si.getRelatedTaxonId());
            assertEquals(v1.getId(), si.getSectorKey());
          }
        }
      }
    }
  }

  private static NameRelation nameRel(NameUsageBase from, NameUsageBase to, NomRelType type) {
    var nr = new NameRelation();
    nr.setType(type);
    nr.setNameId(from.getName().getId());
    nr.setRelatedNameId(to.getName().getId());
    return nr;
  }

  private static SpeciesInteraction interaction(SpeciesInteractionType type, NameUsageBase taxon, NameUsageBase related) {
    var si = new SpeciesInteraction();
    si.setType(type);
    si.setTaxonId(taxon.getId());
    si.setRelatedTaxonId(related.getId());
    return si;
  }

  private static Distribution distribution(Gazetteer gazetteer, String areaId, EstablishmentMeans means) {
    var d = new Distribution();
    d.setArea(new GenericArea(gazetteer, areaId));
    d.setEstablishmentMeans(means);
    return d;
  }

  private static <T extends DatasetScopedEntity<?>> T inDataset(T obj, int datasetKey, int user) {
    withUser(obj, user);
    obj.setDatasetKey(datasetKey);
    return obj;
  }

  private static void sync(SyncFactory factory, TreeMergeHandlerConfig mcfg, Sector s) {
    SectorSync ss = factory.project(s, null, TestDataRule.TEST_USER.getKey());
    ss.setMergeCfg(mcfg);
    ss.run();
    assertEquals("sync of sector " + s.getId() + " failed: " + ss.getState().getError(), JobStatus.FINISHED, ss.getStatus());
  }

  private static TaxonProperty property(String property, String value, Integer sectorKey) {
    var p = new TaxonProperty();
    p.setDatasetKey(Datasets.COL);
    p.setSectorKey(sectorKey);
    p.setProperty(property);
    p.setValue(value);
    return p;
  }

  private static <T extends DatasetScopedEntity<?>> T withUser(T obj, int user) {
    obj.setDatasetKey(Datasets.COL);
    obj.setCreatedBy(user);
    obj.setModifiedBy(user);
    return obj;
  }

  private static void assertReindexed(NameUsageIndexService index, SyncFactory factory, Sector s, TreeMergeHandlerConfig mcfg,
                                      Rank rank, String name) {
    Mockito.clearInvocations(index);
    SectorSync ss = factory.project(s, null, TestDataRule.TEST_USER.getKey());
    ss.setMergeCfg(mcfg);
    ss.run();
    assertEquals(JobStatus.FINISHED, ss.getStatus());

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Collection<String>> ids = ArgumentCaptor.forClass(Collection.class);
    Mockito.verify(index).update(Mockito.eq(Datasets.COL), ids.capture());
    var u = getByName(Datasets.COL, rank, name);
    assertNotNull(u);
    assertTrue(name + " was enriched by sector " + s.getId() + " but not reindexed: " + ids.getValue(), ids.getValue().contains(u.getId()));
  }

  /**
   * Invoked by reflection from {@link #syncAndCompare()} for the "protected" project.
   * Asserts that the protected Carabus genus and its subtree received no merge changes,
   * while a sibling genus outside the protected group was merged normally.
   */
  public void protectedValidate() {
    // a new source species inside the protected genus must not be inserted
    assertNull("New source species must not be inserted into the protected Carabus subtree",
      getByName(Datasets.COL, Rank.SPECIES, "Carabus nemoralis"));

    // an existing member of the protected subtree must not receive updates (no authorship added)
    var auratus = getByName(Datasets.COL, Rank.SPECIES, "Carabus auratus");
    assertNotNull(auratus);
    assertNull("Authorship must not be merged into a taxon within a protected group", auratus.getName().getAuthorship());

    // a new species under a sibling genus outside the protected group must be merged normally
    assertNotNull("New species outside the protected group must be merged",
      getByName(Datasets.COL, Rank.SPECIES, "Bembidion properans"));
  }

  /**
   * Invoked by reflection from {@link #syncAndCompare()} for the "bareauthorship" project.
   * Note: the reflection lookup in syncAndCompare is {@code project + "Validate"} where
   * {@code project} has been lower-cased in the constructor, so this method name must stay an
   * all-lowercase prefix ("bareauthorship") plus "Validate" - no camelCase, no hyphen (project
   * names with a hyphen, like "author-dupes", cannot use this mechanism at all since it would
   * not be a legal Java identifier).
   * <p>
   * Asserts the strict bare-name merge gate: a bare name is only merged onto a target candidate
   * when it has authorship AND exactly one candidate sharing the matched canonical has identical
   * rank and {@code AuthorComparator.compare(incoming, candidate) == Equality.EQUAL}. See
   * txtree/bareauthorship/readme.md for the full scenario writeup.
   */
  public void bareauthorshipValidate() {
    // canonical "Aus bus" is ambiguous in the target (two authorship variants). The incoming bare,
    // unauthored "Aus bus" from the source has no authorship at all, so it is skipped outright and
    // both variants must remain untouched.
    var busVariants = listByName(Datasets.COL, Rank.SPECIES, "Aus bus");
    assertEquals(2, busVariants.size());
    var busAuthors = new HashSet<String>();
    for (var u : busVariants) {
      busAuthors.add(u.getName().getAuthorship());
    }
    assertEquals(Set.of("Mill.", "Linn."), busAuthors);

    // canonical "Aus cus" has an unauthored candidate plus an unrelated authored decoy "Aus cus Linn."
    // sharing the same canonical id. The incoming bare, authored "Aus cus Mill." cannot resolve against
    // either: compare(Mill., <unauthored>) is UNKNOWN (not EQUAL), compare(Mill., Linn.) is DIFFERENT.
    // Zero candidates survive the filter, so the merge is skipped and "Aus cus" stays unauthored.
    var cusVariants = listByName(Datasets.COL, Rank.SPECIES, "Aus cus");
    assertEquals(2, cusVariants.size());
    var cusAuthors = new HashSet<String>();
    for (var u : cusVariants) {
      cusAuthors.add(u.getName().getAuthorship());
    }
    var expectedCusAuthors = new HashSet<String>();
    expectedCusAuthors.add(null);
    expectedCusAuthors.add("Linn.");
    assertEquals(expectedCusAuthors, cusAuthors);

    // canonical "Aus dus" has a single candidate "Aus dus Mill." with no publishedInId. The incoming
    // bare, authored "Aus dus Mill." has identical rank and EQUAL authorship, so it is the one genuine
    // merge case (a): the merge fires and copies the incoming PUB reference onto the target name. The
    // enrichment isn't tree-visible (references aren't printed in the text tree), so assert it directly.
    var dus = getByName(Datasets.COL, Rank.SPECIES, "Aus dus");
    assertNotNull(dus);
    assertEquals("Mill.", dus.getName().getAuthorship());
    assertNotNull("Merge must have copied the incoming PUB reference", dus.getName().getPublishedInId());
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var rm = session.getMapper(ReferenceMapper.class);
      var ref = rm.get(DSID.of(Datasets.COL, dus.getName().getPublishedInId()));
      assertNotNull(ref);
      assertEquals("A revision of the genus Aus", ref.getCsl().getTitle());
    }

    // canonical "Aus eus" has a single candidate "Aus eus Linn.". The incoming bare, authored
    // "Aus eus Mill." has identical rank but DIFFERENT authorship (case c), so the one candidate is
    // filtered out, zero remain, and the merge is skipped - authorship must stay "Linn.". The incoming
    // name also carries a PUB reference (eusRef) that the target lacks; if the authorship-EQUAL clause
    // were ever loosened (e.g. to != DIFFERENT, letting UNKNOWN through) this candidate would still be
    // filtered out here since compare(Mill., Linn.) is strictly DIFFERENT - the PUB is there so that a
    // *different* regression, an accidental widening of the whole gate, would show up as an unwanted
    // publishedInId on the target.
    var eus = getByName(Datasets.COL, Rank.SPECIES, "Aus eus");
    assertNotNull(eus);
    assertEquals("Linn.", eus.getName().getAuthorship());
    assertNull("Authorship mismatch must not enrich the target with the incoming PUB reference",
      eus.getName().getPublishedInId());

    // canonical "Aus fus" has a single candidate "Aus fus Mill." at rank SPECIES. The incoming bare
    // name is also "Aus fus Mill." (identical genus/specificEpithet -> same canonical nidx bucket,
    // rank is not part of the canonical form) but tagged rank SPECIES_AGGREGATE ("Aus fus agg."),
    // and EQUAL authorship. Since the ranks differ, the `c.getRank() == n.getRank()` clause excludes
    // the candidate, zero remain, and the merge is skipped - the incoming PUB reference (fusRef) must
    // not be copied onto the target, proving the rank clause is load-bearing.
    var fus = getByName(Datasets.COL, Rank.SPECIES, "Aus fus");
    assertNotNull(fus);
    assertEquals("Mill.", fus.getName().getAuthorship());
    assertNull("Rank mismatch must not enrich the target with the incoming PUB reference",
      fus.getName().getPublishedInId());
  }

  private void validateVernacular() {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var vnm = session.getMapper(VernacularNameMapper.class);

      var u = getByName(Datasets.COL, Rank.ORDER, "Diptera");
      assertVNames(u, 3, vnm);

      u = getByName(Datasets.COL, Rank.SPECIES, "Aedes albopictus");
      assertVNames(u, 2, vnm);

      u = getByName(Datasets.COL, Rank.SPECIES, "Drosophila melanogaster");
      assertVNames(u, 5, vnm);

      u = getByName(Datasets.COL, Rank.SPECIES, "Musca domestica");
      assertVNames(u, 2, vnm);

      u = getByName(Datasets.COL, Rank.PHYLUM, "Arthropoda");
      assertVNames(u, 2, vnm);
    }
  }

  /**
   * Invoked by reflection from {@link #syncAndCompare()} for the "genushomonyms" project.
   * See txtree/genushomonyms/readme.md for the full scenario writeup and data#1718.
   * <p>
   * Two usages sharing a canonical genus name but carrying different authorship are compared at the
   * lowest rank present in both classifications, within a window from FAMILY up to ORDER. This asserts
   * all three verdicts, including the two things the tree diff alone cannot show: that the surviving
   * genus kept its own authorship, and that the undecided genus was skipped rather than duplicated.
   */
  public void environmentValidate() {
    final int srcKey = info.sectors.get(0).getSubjectDatasetKey();
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var num = session.getMapper(NameUsageMapper.class);
      var vsm = session.getMapper(VerbatimSourceMapper.class);

      // missing environments are taken from the source, also for higher taxa
      var abra = taxonInfo(num, Rank.GENUS, "Abra");
      assertEquals(EnumSet.of(Environment.MARINE), abra.getEnvironments());

      // both environments and temporal range taken over, each recorded as a secondary source
      var albaKey = getByName(Datasets.COL, Rank.SPECIES, "Abra alba");
      var alba = taxonInfo(num, Rank.SPECIES, "Abra alba");
      assertEquals(EnumSet.of(Environment.MARINE, Environment.BRACKISH), alba.getEnvironments());
      assertEquals("Pliocene", alba.getTemporalRangeStart());
      assertEquals("Holocene", alba.getTemporalRangeEnd());
      var sources = vsm.getSources(DSID.of(Datasets.COL, albaKey.getVerbatimSourceKey()));
      assertEquals(srcKey, (int) sources.get(InfoGroup.ENVIRONMENT).getDatasetKey());
      assertEquals(srcKey, (int) sources.get(InfoGroup.TEMPORAL_RANGE).getDatasetKey());

      // an existing temporal range is kept, only the missing environment is added
      var nitida = taxonInfo(num, Rank.SPECIES, "Abra nitida");
      assertEquals(EnumSet.of(Environment.MARINE), nitida.getEnvironments());
      assertEquals("Miocene", nitida.getTemporalRangeStart());
      assertEquals("Miocene", nitida.getTemporalRangeEnd());

      // existing environments are never overridden
      var prismatica = taxonInfo(num, Rank.SPECIES, "Abra prismatica");
      assertEquals(EnumSet.of(Environment.FRESHWATER), prismatica.getEnvironments());

      // new taxa are created with their environments
      var segmentum = taxonInfo(num, Rank.SPECIES, "Abra segmentum");
      assertEquals(EnumSet.of(Environment.MARINE), segmentum.getEnvironments());

      // the extinct flag is never merged, only flagged for review
      var tenuisKey = getByName(Datasets.COL, Rank.SPECIES, "Abra tenuis");
      var tenuis = taxonInfo(num, Rank.SPECIES, "Abra tenuis");
      assertNotEquals(Boolean.TRUE, tenuis.isExtinct());
      var vs = vsm.getIssues(DSID.of(Datasets.COL, tenuisKey.getVerbatimSourceKey()));
      assertTrue(vs.getIssues().contains(Issue.POTENTIALLY_EXTINCT));
      // ... and only there
      for (var name : List.of("Abra alba", "Abra nitida", "Abra prismatica", "Abra segmentum")) {
        var u = getByName(Datasets.COL, Rank.SPECIES, name);
        var vs2 = vsm.getIssues(DSID.of(Datasets.COL, u.getVerbatimSourceKey()));
        assertFalse(name, vs2 != null && vs2.getIssues().contains(Issue.POTENTIALLY_EXTINCT));
      }
    }
  }

  /**
   * A source usage matching a project usage of another status adds the published in reference and type material of the
   * shared name, but not its authorship. See https://github.com/CatalogueOfLife/backend/issues/1429
   */
  public void crossstatusValidate() {
    final int srcKey = info.sectors.get(0).getSubjectDatasetKey();
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var nm = session.getMapper(NameMapper.class);
      var rm = session.getMapper(ReferenceMapper.class);
      var tmm = session.getMapper(TypeMaterialMapper.class);
      var vsm = session.getMapper(VerbatimSourceMapper.class);

      // a project synonym gets the published in reference and holotype of the accepted source name
      var pomaria = getByName(Datasets.COL, Rank.SPECIES, "Helix pomaria");
      assertTrue(pomaria.isSynonym());
      Name n = nm.get(pomaria.getName());
      assertTrue(citation(rm, n).startsWith("Müller, O. F. (1774). Vermium terrestrium et fluviatilium."));
      var types = tmm.listDesignations(n);
      assertEquals(1, types.size());
      assertEquals(TypeStatus.HOLOTYPE, types.get(0).getStatus());
      assertEquals("ZMUC GAS-1774", types.get(0).getTypeMaterial().getCitation());
      var sources = vsm.getSources(DSID.of(Datasets.COL, n.getVerbatimSourceKey()));
      assertEquals(srcKey, (int) sources.get(InfoGroup.PUBLISHED_IN).getDatasetKey());

      // an accepted project name gets the published in reference of the source synonym
      var lucorum = getByName(Datasets.COL, Rank.SPECIES, "Helix lucorum");
      assertTrue(lucorum.isTaxon());
      assertTrue(citation(rm, nm.get(lucorum.getName())).startsWith("Linnaeus, C. (1758). Systema naturae"));

      // the published in reference, but never the authorship, which would make it another name
      var sylvatica = getByName(Datasets.COL, Rank.SPECIES, "Helix sylvatica");
      n = nm.get(sylvatica.getName());
      assertNull(n.getAuthorship());
      assertTrue(citation(rm, n).startsWith("Draparnaud, J. (1801). Tableau des mollusques"));
    }
  }

  private static String citation(ReferenceMapper rm, Name n) {
    assertNotNull(n.getScientificName() + " has no published in reference", n.getPublishedInId());
    return rm.get(DSID.of(n.getDatasetKey(), n.getPublishedInId())).getCitation();
  }

  /**
   * Only the names created with their numerals written out carry the issue, every other spelling stays as it came in.
   * See https://github.com/CatalogueOfLife/data/issues/1916
   */
  public void numeralsValidate() {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var vsm = session.getMapper(VerbatimSourceMapper.class);
      for (var name : List.of("Hister quadrimaculatus", "Hister quadripunctatus")) {
        var u = getByName(Datasets.COL, Rank.SPECIES, name);
        assertNotNull(name, u);
        var vs = vsm.getIssues(DSID.of(Datasets.COL, u.getVerbatimSourceKey()));
        assertTrue(name, vs.getIssues().contains(Issue.NUMERAL_EPITHET_CORRECTED));
      }
      for (var name : List.of("Helix 45-maculata", "Helix mülleri", "Pecten striato-radiatus", "Polygonia c-album", "Capsella bursa-pastoris")) {
        var u = getByName(Datasets.COL, Rank.SPECIES, name);
        assertNotNull(name, u);
        var vs = vsm.getIssues(DSID.of(Datasets.COL, u.getVerbatimSourceKey()));
        assertFalse(name, vs != null && vs.getIssues().contains(Issue.NUMERAL_EPITHET_CORRECTED));
      }
    }
  }

  private static Taxon taxonInfo(NameUsageMapper num, Rank rank, String name) {
    var u = getByName(Datasets.COL, rank, name);
    assertNotNull(name, u);
    return num.getTaxonInfo(DSID.of(Datasets.COL, u.getId()));
  }

  public void genushomonymsValidate() {
    // SAME: the source Amanita has no family at all, but both agree at ORDER (Agaricales), so the
    // target genus is reused. It must stay single, and must NOT adopt the incoming "Pers." - the keep
    // path snaps to the existing usage and never updates it.
    var amanita = listByName(Datasets.COL, Rank.GENUS, "Amanita");
    assertEquals("A genus agreeing at order level must not be duplicated", 1, amanita.size());
    assertEquals("Dill. ex Boehm., 1760", amanita.get(0).getName().getAuthorship());

    // ... and the source species merged underneath that very genus
    var caesarea = getByName(Datasets.COL, Rank.SPECIES, "Amanita caesarea");
    assertNotNull("The source species must be merged under the existing genus", caesarea);
    assertEquals(amanita.get(0).getId(), caesarea.getParentId());

    // CONFLICT: both Bus usages carry a family and the families differ, so they stay separate genera.
    // They do agree at ORDER (Coleoptera) - if the check used the lowest *agreeing* rank instead of the
    // lowest *shared* one, that agreement would mask the family conflict and collapse them into one.
    var bus = listByName(Datasets.COL, Rank.GENUS, "Bus");
    assertEquals("Genera conflicting at family level must stay separate", 2, bus.size());
    var busAuthors = new HashSet<String>();
    for (var u : bus) {
      busAuthors.add(u.getName().getAuthorship());
    }
    assertEquals(Set.of("Cameron, 1939", "Berthold, 1827"), busAuthors);

    // CONFLICT by taxonomic group: neither Dus offers a rank between family and order, but one is a
    // vascular plant and the other a beetle. A disparate group decides it even when the ranks cannot.
    var dus = listByName(Datasets.COL, Rank.GENUS, "Dus");
    assertEquals("Genera in disparate taxonomic groups must stay separate", 2, dus.size());
    assertNotNull("The plant Dus must be created rather than skipped",
      getByName(Datasets.COL, Rank.SPECIES, "Dus secundus"));

    // UNDECIDED: the source Cus sits straight under the phylum, so the two share no rank between
    // family and order. Unlike Dus its group does not contradict the target's, so nothing decides it ...
    var cus = listByName(Datasets.COL, Rank.GENUS, "Cus");
    assertEquals("An undecidable genus must not be created", 1, cus.size());
    assertEquals("Mill.", cus.get(0).getName().getAuthorship());

    // ... and so is its whole subtree, which is the part that distinguishes this from a plain skip:
    // a skipped genus must not leave its species orphaned under the nearest matched parent.
    assertNull("The descendants of a skipped genus must be skipped too",
      getByName(Datasets.COL, Rank.SPECIES, "Cus secundus"));
  }

  public void placementconflictValidate() {
    // the article filed the fungus Curvularia under the grass family of its host. Its genus was flagged with a
    // placement conflict, so it joins the single project Curvularia instead of creating a grass genus of that name
    var curvularia = listByName(Datasets.COL, Rank.GENUS, "Curvularia");
    assertEquals("A misplaced genus must not be duplicated under its host", 1, curvularia.size());
    assertEquals("Boedijn, 1933", curvularia.get(0).getName().getAuthorship());
    var nanningensis = getByName(Datasets.COL, Rank.SPECIES, "Curvularia nanningensis");
    assertNotNull(nanningensis);
    assertEquals(curvularia.get(0).getId(), nanningensis.getParentId());

    // species that came with nothing but their genus name, which exists in disparate groups: skipped, not guessed
    assertNull("A species must not be placed in a homonym genus of another order",
      getByName(Datasets.COL, Rank.SPECIES, "Platygaster mayi"));
    assertNull("A species must not be placed in a homonym genus of another kingdom",
      getByName(Datasets.COL, Rank.SPECIES, "Paracoccus rhizosphaerae"));
    assertEquals(2, listByName(Datasets.COL, Rank.GENUS, "Platygaster").size());
    assertEquals(2, listByName(Datasets.COL, Rank.GENUS, "Paracoccus").size());

    // the bacterial code alone tells the bacterium from the scale insect
    var aestuarii = getByName(Datasets.COL, Rank.SPECIES, "Paracoccus aestuarii");
    assertNotNull(aestuarii);
    assertEquals("Davis, 1969", getByID(aestuarii.getParentId()).getName().getAuthorship());

    // the accepted mite genus wins over the moth synonym of the same name
    var badius = getByName(Datasets.COL, Rank.SPECIES, "Oribates badius");
    assertNotNull(badius);
    assertEquals(TaxonomicStatus.ACCEPTED, badius.getStatus());
    assertEquals("Latreille, 1802", getByID(badius.getParentId()).getName().getAuthorship());
  }

  void assertVNames(DSID<String> key, int num, VernacularNameMapper vnm) {
    var vnames = vnm.listByTaxon(key);
    assertEquals(num, vnames.size());
    vnames.forEach(v -> {
      if (v.getId() != 2) {
        assertNotNull(v.getSectorKey());
        assertNotNull(v.getLatin());
      }
      assertNotNull(v.getLanguage());
      assertNotNull(v.getName());
    });
  }

}