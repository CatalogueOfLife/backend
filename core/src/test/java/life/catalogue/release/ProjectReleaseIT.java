package life.catalogue.release;

import life.catalogue.TestConfigs;
import life.catalogue.api.model.*;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.DatasetType;
import life.catalogue.api.vocab.EntityType;
import life.catalogue.api.vocab.ImportState;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.JobStatus;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.api.vocab.Origin;
import life.catalogue.api.vocab.Setting;
import life.catalogue.api.vocab.Users;
import life.catalogue.assembly.SectorSyncIT;
import life.catalogue.assembly.SyncFactoryRule;
import life.catalogue.common.io.Resources;
import life.catalogue.concurrent.BackgroundJob;
import life.catalogue.concurrent.DatasetBlockedException;
import life.catalogue.concurrent.DatasetLock;
import life.catalogue.concurrent.EmailNotificationTemplateTest;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.config.MatchingConfig;
import life.catalogue.config.ReleaseConfig;
import life.catalogue.dao.DatasetImportDao;
import life.catalogue.dao.DatasetInfoCache;
import life.catalogue.dao.NameUsageArchiver;
import life.catalogue.dao.ReferenceDao;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.DatasetSourceMapper;
import life.catalogue.db.mapper.NameMapper;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.VerbatimSourceMapper;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.img.ImageService;
import life.catalogue.jobs.SectorImportRetentionJob;
import life.catalogue.junit.NameMatchingRule;
import life.catalogue.junit.SqlSessionFactoryRule;
import life.catalogue.junit.TestDataRule;
import life.catalogue.matching.UsageMatcherFactory;
import life.catalogue.printer.PrinterFactory;
import life.catalogue.printer.TextTreePrinter;

import java.io.File;
import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.net.URI;
import java.sql.Connection;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.apache.ibatis.session.SqlSession;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.RuleChain;
import org.junit.rules.TestRule;
import org.mockito.ArgumentCaptor;

import static org.junit.Assert.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

public class ProjectReleaseIT extends ProjectBaseIT {

  @Rule
  public final TestRule chain = RuleChain
    .outerRule(new TestDataRule(IdProviderIT.PROJECT_DATA))
    .around(new ArchivingRule())
    .around(matchingRule);

  final int projectKey = IdProviderIT.PROJECT_DATA.key;

  @Test
  public void releaseMetadata() throws Exception {
    try(SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(false)) {
      DatasetMapper dm = session.getMapper(DatasetMapper.class);

      Dataset d = dm.get(projectKey);
      d.setTitle("Catalogue of Life");
      d.setContributor(Agent.parse("Species 2000", "ITIS"));
      d.setEditor(List.of(
        new Agent("Yuri","Roskov"),
        new Agent("Geoff", "Ower"),
        new Agent("Thomas", "Orrell"),
        new Agent("David", "Nicolson")
      ));

      dm.update(d);
      session.commit();

      // update created to a fixed point in time for testing - needs JDBC
      Connection c = session.getConnection();
      var st = c.createStatement();
      st.execute("UPDATE dataset SET created = '2020-10-06 01:01:00' WHERE key = " + d.getKey());
      c.commit();
    }

    ProjectRelease pr = buildRelease();
    pr.prCfg.metadata.alias = "CoL{created,yy.M}";
    pr.initJob();
    assertEquals("CoL20.10", pr.newDataset.getAlias());
    assertEquals("Catalogue of Life", pr.newDataset.getTitle());
  }

  /**
   * https://github.com/CatalogueOfLife/backend/issues/1681
   */
  @Test
  public void defaultReleaseAlias() throws Exception {
    try(SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      Dataset d = dm.get(projectKey);
      d.setTitle("Harmonized species names used under the EU nature directives");
      d.setAlias("EEACOL");
      dm.update(d);
    }

    ProjectRelease pr = buildRelease();
    pr.prCfg.metadata.alias = null;
    pr.initJob();
    assertEquals("EEACOL-" + LocalDate.now(), pr.newDataset.getAlias());
    assertEquals("Harmonized species names used under the EU nature directives", pr.newDataset.getTitle());
  }

  private void assertSameTree(int datasetKey, String resourceName) throws IOException {
    String tree = readTree(datasetKey);
    System.out.println(tree);
    String expected = Resources.toString("assembly-trees/" + resourceName);
    assertEquals(expected.trim(), tree.trim());
  }

  public static String readTree(int datasetKey) throws IOException {
    Writer writer = new StringWriter();
    TreeTraversalParameter ttp = TreeTraversalParameter.dataset(datasetKey);
    var printer = PrinterFactory.dataset(TextTreePrinter.class, ttp, SqlSessionFactoryRule.getSqlSessionFactory(), writer);
    printer.showIDs();
    printer.print();
    String tree = writer.toString().trim();
    assertFalse("Empty tree, probably no root node found", tree.isEmpty());
    return tree;
  }

  @Test
  public void release() throws Exception {
    ProjectRelease release = buildRelease();
    release.run();
    assertEquals(JobStatus.FINISHED, release.getStatus());
    assertSameTree(release.newDatasetKey, "release-expected.tree");

    DSID<String> key = DSID.root(release.newDatasetKey);
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      NameUsageMapper num = session.getMapper(NameUsageMapper.class);
      // canonical match
      NameUsageBase u = num.get(key.id("R"));
      assertEquals("Canis aureus", u.getLabel());

      // TODO: check more outcomes

      // baileyi -> baileii
      u = num.get(key.id("F"));
      assertEquals("Lynx rufus baileii", u.getLabel());

      // all taxon related data is copied, not only what sector profiles sync, #1677
      var st = session.getConnection().createStatement();
      var rs = st.executeQuery("SELECT n.scientific_name, p.property FROM taxon_property p" +
        " JOIN name_usage u ON u.dataset_key=p.dataset_key AND u.id=p.taxon_id" +
        " JOIN name n ON n.dataset_key=u.dataset_key AND n.id=u.name_id" +
        " WHERE p.dataset_key=" + release.newDatasetKey + " ORDER BY n.scientific_name, p.ordinal");
      List<String> props = new ArrayList<>();
      while (rs.next()) {
        props.add(rs.getString(1) + ":" + rs.getString(2));
      }
      assertEquals(List.of("Lynx lynx:size", "Lynx lynx:weight", "Lynx rufus baileii:size"), props);

      rs = st.executeQuery("SELECT n.scientific_name, coalesce(rn.scientific_name, si.related_taxon_scientific_name) FROM species_interaction si" +
        " JOIN name_usage u ON u.dataset_key=si.dataset_key AND u.id=si.taxon_id" +
        " JOIN name n ON n.dataset_key=u.dataset_key AND n.id=u.name_id" +
        " LEFT JOIN name_usage ru ON ru.dataset_key=si.dataset_key AND ru.id=si.related_taxon_id" +
        " LEFT JOIN name rn ON rn.dataset_key=ru.dataset_key AND rn.id=ru.name_id" +
        " WHERE si.dataset_key=" + release.newDatasetKey + " ORDER BY 2");
      List<String> interactions = new ArrayList<>();
      while (rs.next()) {
        interactions.add(rs.getString(1) + ">" + rs.getString(2));
      }
      assertEquals(List.of("Lynx lynx>Capreolus capreolus", "Lynx lynx>Lynx rufus baileii"), interactions);

      // check metrics
      DatasetImportDao diDao = new DatasetImportDao(release.factory, new File("/tmp"));
      DatasetImport imp = diDao.getLast(projectKey);
      assertEquals(25, imp.getUsagesCount());

      // also test publishing the release
      var rel = session.getMapper(DatasetMapper.class).get(release.newDatasetKey);
      assertTrue(rel.isPrivat());
    }

    // test email templates
    EmailNotificationTemplateTest.testTemplates(release);
  }

  /**
   * A release validates its own copy of the data. Issues copied from the project are dropped first,
   * so stale flags go away and the release carries validation issues even if the project was never validated.
   */
  @Test
  public void releaseValidates() throws Exception {
    var adustus = SectorSyncIT.getByName(projectKey, org.gbif.nameparser.api.Rank.SPECIES, "Canis adustus");
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      // a stale issue in the project that does not apply to the name
      new life.catalogue.dao.IssueAdder(projectKey, session).addIssue(adustus.getId(), Issue.WRONG_MONOMIAL_CASE);
    }

    ProjectRelease release = buildRelease();
    release.run();
    assertEquals(JobStatus.FINISHED, release.getStatus());

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      // Canis adustus has no authorship, released as P
      var v = session.getMapper(VerbatimSourceMapper.class).getByUsage(DSID.of(release.newDatasetKey, "P"));
      assertNotNull(v);
      assertTrue(v.getIssues().contains(Issue.MISSING_AUTHORSHIP));
      assertFalse(v.getIssues().contains(Issue.WRONG_MONOMIAL_CASE));
    }
    DatasetImport imp = new DatasetImportDao(release.factory, new File("/tmp")).getLast(projectKey);
    assertTrue(imp.getIssuesCount().getOrDefault(Issue.MISSING_AUTHORSHIP, 0) > 0);
    assertFalse(imp.getIssuesCount().containsKey(Issue.WRONG_MONOMIAL_CASE));
  }

  /**
   * The bare names a sector copied because its source lists them as unavailable are not removed with the other
   * orphans if the project uses them.
   * https://github.com/CatalogueOfLife/backend/issues/1604
   */
  @Test
  public void removeOrphansKeepsUnavailableBareNames() throws Exception {
    createBareNames();
    setUnavailableBareNames(true);
    // the settings are read when the release is built
    buildRelease().removeOrphans(projectKey);
    assertEquals(List.of("nudum"), bareNameIds(projectKey));

    setUnavailableBareNames(false);
    buildRelease().removeOrphans(projectKey);
    assertTrue(bareNameIds(projectKey).isEmpty());
  }

  /**
   * ... and they are published with the release.
   */
  @Test
  public void releaseKeepsUnavailableBareNames() throws Exception {
    createBareNames();
    setUnavailableBareNames(true);

    ProjectRelease release = buildRelease();
    release.run();
    assertEquals("release failed: " + release.getError(), JobStatus.FINISHED, release.getStatus());

    assertEquals(List.of("nudum"), bareNameIds(projectKey));
    assertEquals(List.of("nudum"), bareNameIds(release.newDatasetKey));
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      Name n = session.getMapper(NameMapper.class).get(DSID.of(release.newDatasetKey, "nudum"));
      assertEquals(NomStatus.NOT_ESTABLISHED, n.getNomStatus());
      assertEquals(Integer.valueOf(1), n.getSectorKey());
      assertEquals("Vilbaste, 1980", n.getAuthorship());
    }
  }

  /**
   * Creates 3 bare names in the project: a nomen nudum of sector 1, one without a sector and a sector name without status.
   */
  private void createBareNames() {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var nm = session.getMapper(NameMapper.class);
      nm.create(bareName("nudum", "Chloriona jegoroviensis", "Vilbaste, 1980", 1, NomStatus.NOT_ESTABLISHED));
      nm.create(bareName("orphan", "Chloriona orphana", "Vilbaste, 1981", null, NomStatus.NOT_ESTABLISHED));
      nm.create(bareName("plain", "Chloriona plana", "Vilbaste, 1982", 1, null));
    }
    assertEquals(List.of("nudum", "orphan", "plain"), bareNameIds(projectKey));
  }

  private Name bareName(String id, String name, String authorship, Integer sectorKey, NomStatus status) {
    Name n = new Name();
    n.setDatasetKey(projectKey);
    n.setId(id);
    n.setScientificName(name);
    n.setAuthorship(authorship);
    n.setRank(org.gbif.nameparser.api.Rank.SPECIES);
    n.setType(org.gbif.nameparser.api.NameType.SCIENTIFIC);
    n.setOrigin(Origin.SOURCE);
    n.setSectorKey(sectorKey);
    n.setNomStatus(status);
    n.applyUser(Users.TESTER);
    return n;
  }

  private static List<String> bareNameIds(int datasetKey) {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      return session.getMapper(NameMapper.class).listOrphans(datasetKey, null, new Page(0, 100)).stream()
        .map(Name::getId)
        .sorted()
        .toList();
    }
  }

  private void setUnavailableBareNames(boolean value) {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var dm = session.getMapper(DatasetMapper.class);
      var settings = dm.getSettings(projectKey);
      settings.put(Setting.UNAVAILABLE_BARE_NAMES, value);
      dm.updateSettings(projectKey, settings, Users.TESTER);
    }
  }

  private ProjectRelease buildRelease() {
    ReleaseConfig cfg = new ReleaseConfig();
    cfg.restart = null;
    return projectCopyFactory.buildRelease(projectKey, Users.TESTER);
  }

  /**
   * The default {@link #projectCopyFactory} inherited from {@link ProjectBaseIT} is wired with a null
   * JobExecutor, so it never exercises the retention trigger in {@link AbstractProjectCopy#runWithLock}.
   * Builds a fresh factory identical to {@link ProjectBaseIT#init()}, but with a Mockito mock JobExecutor
   * instead - never a real one, which would actually prune the test database.
   */
  private ProjectCopyFactory buildFactoryWithMockExecutor(JobExecutor jobExecutor) {
    TestConfigs cfg = TestConfigs.build();
    cfg.apiURI = null;
    cfg.clbURI = URI.create("https://www.dev.checklistbank.org");
    var rdao = mock(ReferenceDao.class);
    var matcherFactory = new UsageMatcherFactory(new MatchingConfig(), NameMatchingRule.getIndex(),
      SqlSessionFactoryRule.getSqlSessionFactory(), jobExecutor);
    return new ProjectCopyFactory(null, NameMatchingRule.getIndex(), SyncFactoryRule.getFactory(), matcherFactory,
      syncFactoryRule.getDiDao(), dDao, syncFactoryRule.getSiDao(), rdao, syncFactoryRule.getnDao(), syncFactoryRule.getSdao(),
      NameUsageIndexService.passThru(), ImageService.passThru(), SqlSessionFactoryRule.getSqlSessionFactory(), validator,
      cfg.release, cfg.apiURI, cfg.clbURI, jobExecutor
    );
  }

  /**
   * The whole point of wiring a retention job to a release: a finished release must submit exactly one
   * real (non dry run) {@link SectorImportRetentionJob} for the project it released, to the job executor.
   */
  @Test
  public void releaseSubmitsRetentionJob() throws Exception {
    var jobExecutor = mock(JobExecutor.class);
    ProjectRelease release = buildFactoryWithMockExecutor(jobExecutor).buildRelease(projectKey, Users.TESTER);
    release.run();
    assertEquals(JobStatus.FINISHED, release.getStatus());

    var captor = ArgumentCaptor.forClass(BackgroundJob.class);
    verify(jobExecutor, times(1)).submit(captor.capture());
    var rj = (SectorImportRetentionJob) captor.getValue();
    assertFalse("the release trigger must prune for real, not dry run", rj.isDryRun());
    assertEquals(projectKey, rj.getDatasetKey());
  }

  /**
   * A duplication is not a release: {@link ProjectCopyFactory#buildDuplication} never wires retention at
   * all, so running one to completion must never touch the job executor.
   */
  /**
   * A hierarchy sector is configured against a project but reads one of that projects releases, which is what the
   * release has to archive as its source - the project has no archived metadata for the attempt that was synced,
   * and used to yield a source dataset with a null key that killed the release on the not null constraint.
   */
  @Test
  public void releaseArchivesTheResolvedReleaseAsSource() throws Exception {
    final int sourceProjectKey = 100;
    final Integer sourceReleaseKey;

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(false)) {
      var dm = session.getMapper(DatasetMapper.class);

      // the release of the source project that the sync really read
      Dataset rel = new Dataset();
      rel.setTitle("Source #1, release");
      rel.setType(DatasetType.OTHER);
      rel.setOrigin(DatasetOrigin.RELEASE);
      rel.setSourceKey(sourceProjectKey);
      rel.applyUser(Users.TESTER);
      dm.create(rel);
      dm.updateLastImport(rel.getKey(), 7, null);
      sourceReleaseKey = rel.getKey();

      // the provenance the sync wrote: the sectors data came from that release
      session.getMapper(VerbatimSourceMapper.class)
             .create(new VerbatimSource(projectKey, 1, 1, sourceReleaseKey, "x1", EntityType.NAME_USAGE));

      // the sector is configured against the project and synced its attempt 1, which has since moved on to 2 -
      // so the source metadata is looked for in dataset_archive, where a project never has any
      Connection c = session.getConnection();
      var st = c.createStatement();
      st.execute("UPDATE dataset SET origin='PROJECT' WHERE key = " + sourceProjectKey);
      st.execute("UPDATE sector SET sync_attempt=1, dataset_attempt=1 WHERE dataset_key=" + projectKey + " AND id=1");
      st.execute("UPDATE dataset SET attempt=2 WHERE key = " + sourceProjectKey);
      session.commit();
      c.commit();
    }
    DatasetInfoCache.CACHE.clear();

    ProjectRelease release = buildRelease();
    release.run();
    assertEquals(JobStatus.FINISHED, release.getStatus());

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      // the sector copied into the release points at the release that was read, not at the project
      Sector s = session.getMapper(SectorMapper.class).get(DSID.of(release.newDatasetKey, 1));
      assertEquals(sourceReleaseKey, s.getSubjectDatasetKey());
      assertEquals(Integer.valueOf(7), s.getDatasetAttempt());
      // ... while the project keeps its configuration
      assertEquals(Integer.valueOf(sourceProjectKey),
        session.getMapper(SectorMapper.class).get(DSID.of(projectKey, 1)).getSubjectDatasetKey());

      var sources = session.getMapper(DatasetSourceMapper.class).listReleaseSources(release.newDatasetKey, true);
      assertEquals(1, sources.size());
      assertEquals(sourceReleaseKey, sources.get(0).getKey());
    }
  }

  /**
   * A project usage whose parent no longer exists - what a hierarchy sector re-sync can leave behind - used to abort
   * the release in the id provider. It is repaired in the project and flagged instead.
   */
  @Test
  public void releaseRepairsMissingParents() throws Exception {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      // 13 is the parent of the accepted 15 and 16 and of the synonym 14. Its vernacular name is enforced by a
      // foreign key, the parent_id self reference is not.
      session.getConnection().createStatement().execute("DELETE FROM vernacular_name WHERE dataset_key=" + projectKey + " AND taxon_id='13'");
      var num = session.getMapper(NameUsageMapper.class);
      num.delete(DSID.of(projectKey, "13"));
      assertEquals(List.of("14", "15", "16"), num.listMissingParentIds(projectKey).stream().sorted().toList());
    }

    ProjectRelease release = buildRelease();
    release.run();
    assertEquals("release failed: " + release.getError(), JobStatus.FINISHED, release.getStatus());

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var num = session.getMapper(NameUsageMapper.class);
      assertTrue("the project must be repaired", num.listMissingParentIds(projectKey).isEmpty());
      assertNull(num.get(DSID.of(projectKey, "15")).getParentId());
      assertNull(num.get(DSID.of(projectKey, "14")).getParentId());
      var vsm = session.getMapper(VerbatimSourceMapper.class);
      assertTrue(vsm.getIssues(DSID.of(projectKey, vsm.getVSKeyByUsage(DSID.of(projectKey, "15"))))
                    .getIssues().contains(life.catalogue.api.vocab.Issue.PARENT_ID_INVALID));
      assertTrue(vsm.getIssues(DSID.of(projectKey, vsm.getVSKeyByUsage(DSID.of(projectKey, "14"))))
                    .getIssues().contains(life.catalogue.api.vocab.Issue.ACCEPTED_ID_INVALID));
    }
  }

  @Test
  public void duplicationSubmitsNoRetentionJob() throws Exception {
    var jobExecutor = mock(JobExecutor.class);
    ProjectDuplication dupl = buildFactoryWithMockExecutor(jobExecutor).buildDuplication(projectKey, Users.TESTER);
    dupl.run();
    assertEquals(JobStatus.FINISHED, dupl.getStatus());
    verifyNoInteractions(jobExecutor);
  }

  /**
   * A public release missing from the name usage archive, e.g. because archiving it on publish failed, would let the id
   * provider issue its identifiers again. The release refuses to start instead.
   */
  @Test
  public void releaseRefusesUnarchivedPublicRelease() throws Exception {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      session.getConnection().createStatement().execute(
        "UPDATE name_usage_archive SET release_keys = array_remove(release_keys, 13) WHERE dataset_key=" + projectKey);
    }
    ProjectRelease release = buildRelease();
    release.run();
    assertEquals(JobStatus.FAILED, release.getStatus());
    assertTrue(release.getError().getMessage(), release.getError().getMessage().contains("[13]"));
  }

  /**
   * A release started while another one of the project is still being archived on publish waits for it instead of
   * failing: the PublishReleaseJob locks the release it archives, and the release job blocks on that lock before it locks
   * or creates anything, so the executor can park it and run it again once the archiving is done.
   */
  @Test
  public void releaseWaitsForArchiving() throws Exception {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      session.getConnection().createStatement().execute(
        "UPDATE name_usage_archive SET release_keys = array_remove(release_keys, 13) WHERE dataset_key=" + projectKey);
    }
    final int releasesBefore = countReleases();
    // a PublishReleaseJob archiving release 13
    final UUID publishing = UUID.randomUUID();
    assertNull(DatasetLock.tryLock(13, publishing, DatasetLock.Mode.SHARED));
    ProjectRelease release = buildRelease();
    try {
      var e = assertThrows(DatasetBlockedException.class, release::run);
      assertEquals(13, e.datasetKey);
      assertEquals(publishing, e.blockedBy);
      assertEquals(JobStatus.BLOCKED, release.getStatus());
      // a blocked run gets no onFinish, so it must leave nothing behind
      assertEquals(releasesBefore, countReleases());
      assertTrue(DatasetLock.holders(release.datasetKey()).isEmpty());

      new NameUsageArchiver(SqlSessionFactoryRule.getSqlSessionFactory()).archiveRelease(13);
    } finally {
      DatasetLock.unlock(13, publishing);
    }

    // the executor runs the parked job again once release 13 got unlocked
    release.run();
    assertEquals("release failed: " + release.getError(), JobStatus.FINISHED, release.getStatus());
    assertEquals(releasesBefore + 1, countReleases());
  }

  private int countReleases() throws Exception {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true);
         var rs = session.getConnection().createStatement().executeQuery(
           "SELECT count(*) FROM dataset WHERE deleted IS NULL AND source_key=" + projectKey)
    ) {
      rs.next();
      return rs.getInt(1);
    }
  }

}