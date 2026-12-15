package life.catalogue.db.mapper;

import life.catalogue.api.RandomUtils;
import life.catalogue.api.TestEntityGenerator;
import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.model.Citation;
import life.catalogue.api.model.DSID;
import life.catalogue.api.model.DatasetImport;
import life.catalogue.api.model.JobInfo;
import life.catalogue.api.model.Dataset;
import life.catalogue.api.model.Name;
import life.catalogue.api.model.Page;
import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SectorImport;
import life.catalogue.api.model.SectorProfile;
import life.catalogue.api.model.SectorPublisher;
import life.catalogue.api.model.SectorSelector;
import life.catalogue.api.model.Taxon;
import life.catalogue.api.model.VerbatimSource;
import life.catalogue.api.model.VernacularName;
import life.catalogue.api.search.SectorSearchRequest;
import life.catalogue.api.vocab.*;
import life.catalogue.common.date.FuzzyDate;
import life.catalogue.junit.MybatisTestUtils;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import javax.annotation.Nullable;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.Test;

import static life.catalogue.api.TestEntityGenerator.DATASET11;
import static org.junit.Assert.*;

public class SectorMapperTest extends BaseDecisionMapperTest<Sector, SectorSearchRequest, SectorMapper> {
  
  private static final int targetDatasetKey = Datasets.COL;
  private static final int subjectDatasetKey = DATASET11.getKey();
  private Sector s1;
  private Sector s2;

  public SectorMapperTest() {
    super(SectorMapper.class);
  }


  private void add2Sectors() {
    // create a few draft taxa to attach sectors to
    MybatisTestUtils.populateDraftTree(session());

    s1 = createTestEntity(targetDatasetKey);
    s1.getSubject().setId(TestEntityGenerator.TAXON1.getId());
    s1.getTarget().setId("t4");
    mapper().create(s1);

    s2 = createTestEntity(targetDatasetKey);
    mapper().create(s2);
    commit();
  }

  private void addImport(Sector s, JobStatus status, LocalDateTime finished) {
    SectorImport si = SectorImportMapperTest.create(status, s);
    si.setFinished(finished);
    si.setCreatedBy(Users.TESTER);
    MapperTestBase.createJob(session(), si);
    mapper(SectorImportMapper.class).create(si);

    if (status == JobStatus.FINISHED) {
      mapper().updateLastSync(s, si.getAttempt());
    }
  }

  @Test
  public void listBySubject() {
    add2Sectors();
    final var subject = DSID.of(subjectDatasetKey, TestEntityGenerator.TAXON1.getId());
    assertEquals(List.of(s1.getId()), keys(mapper().listBySubject(targetDatasetKey, subject)));
    assertTrue(mapper().listBySubject(targetDatasetKey, DSID.of(subjectDatasetKey +1, TestEntityGenerator.TAXON1.getId())).isEmpty());
    assertTrue(mapper().listBySubject(targetDatasetKey, DSID.of(subjectDatasetKey, TestEntityGenerator.TAXON1.getId()+"dfrtgzh")).isEmpty());

    // sectors may share a subject, see https://github.com/CatalogueOfLife/backend/issues/1581
    Sector s3 = sector(Sector.Mode.MERGE, subjectDatasetKey, TestEntityGenerator.TAXON1.getId());
    commit();
    assertEquals(List.of(s1.getId(), s3.getId()), keys(mapper().listBySubject(targetDatasetKey, subject)));
  }

  @Test
  public void duplicates() {
    MybatisTestUtils.populateDraftTree(session());
    final String subject = TestEntityGenerator.TAXON1.getId();
    // an attach and a merge sector on the same subject
    Sector attach = sector(Sector.Mode.ATTACH, subjectDatasetKey, subject);
    Sector merge = sector(Sector.Mode.MERGE, subjectDatasetKey, subject);
    // two subject less merge sectors from the same source
    Sector whole1 = sector(Sector.Mode.MERGE, subjectDatasetKey, null);
    Sector whole2 = sector(Sector.Mode.MERGE, subjectDatasetKey, null);
    // no duplicates: another subject and a subject less merge sector from another source
    sector(Sector.Mode.ATTACH, subjectDatasetKey, TestEntityGenerator.TAXON2.getId());
    sector(Sector.Mode.MERGE, 12, null);
    commit();

    // flat search, grouped by subject with subject less sectors first
    var req = SectorSearchRequest.byProject(targetDatasetKey);
    req.setDuplicates(true);
    assertEquals(List.of(whole1.getId(), whole2.getId(), attach.getId(), merge.getId()), keys(mapper().search(req, new Page())));
    assertEquals(4, mapper().countSearch(req));
    assertEquals(List.of(attach.getId(), merge.getId()), keys(mapper().search(req, new Page(2, 10))));

    // groups
    var groups = mapper().duplicates(req, new Page());
    assertEquals(2, groups.size());
    assertEquals(2, mapper().countDuplicates(req));
    assertEquals(targetDatasetKey, groups.get(0).getDatasetKey());
    assertEquals(subjectDatasetKey, groups.get(0).getSubjectDatasetKey());
    assertNull(groups.get(0).getSubjectId());
    assertArrayEquals(new int[]{whole1.getId(), whole2.getId()}, groups.get(0).getKeys());
    assertEquals(subject, groups.get(1).getSubjectId());
    assertArrayEquals(new int[]{attach.getId(), merge.getId()}, groups.get(1).getKeys());
    // the page applies to groups
    groups = mapper().duplicates(req, new Page(1, 10));
    assertEquals(1, groups.size());
    assertEquals(subject, groups.get(0).getSubjectId());

    // filters apply before duplicates are detected
    req.setMode(Set.of(Sector.Mode.MERGE));
    assertEquals(List.of(whole1.getId(), whole2.getId()), keys(mapper().search(req, new Page())));
    assertEquals(2, mapper().countSearch(req));
    assertEquals(1, mapper().countDuplicates(req));

    req.setMode(Set.of(Sector.Mode.ATTACH));
    assertTrue(mapper().search(req, new Page()).isEmpty());
    assertEquals(0, mapper().countSearch(req));
    assertTrue(mapper().duplicates(req, new Page()).isEmpty());
    assertEquals(0, mapper().countDuplicates(req));
  }

  /**
   * Merge sectors without a priority come after the prioritised ones, ordered by the newest publication date of their
   * source's citations, the newest first, and those without one last.
   * See https://github.com/CatalogueOfLife/backend/issues/1474
   */
  @Test
  public void listByPriority() {
    MybatisTestUtils.populateDraftTree(session());
    final var cm = mapper(CitationMapper.class);
    int key = 100;
    final int old = MybatisTestUtils.createDataset(session(), key++, DatasetOrigin.EXTERNAL).getKey();
    cm.create(old, citation(FuzzyDate.of(2011, 5, 3)));
    final int recent = MybatisTestUtils.createDataset(session(), key++, DatasetOrigin.EXTERNAL).getKey();
    cm.create(recent, citation(FuzzyDate.of(2016)));
    // the newest citation counts
    cm.create(recent, citation(FuzzyDate.of(2022, 3, 1)));
    final int year = MybatisTestUtils.createDataset(session(), key++, DatasetOrigin.EXTERNAL).getKey();
    cm.create(year, citation(FuzzyDate.of(2016)));
    // a citation without a date and none at all count the same
    final int undated = MybatisTestUtils.createDataset(session(), key++, DatasetOrigin.EXTERNAL).getKey();
    cm.create(undated, citation(null));
    final int none = MybatisTestUtils.createDataset(session(), key, DatasetOrigin.EXTERNAL).getKey();

    Sector sNone = sector(Sector.Mode.MERGE, none, null);
    Sector sOld = sector(Sector.Mode.MERGE, old, null);
    Sector sUndated = sector(Sector.Mode.MERGE, undated, null);
    Sector sYear = sector(Sector.Mode.MERGE, year, null);
    Sector sRecent = sector(Sector.Mode.MERGE, recent, null);
    // an explicit priority comes first, whatever its source
    Sector sPrio = createTestEntity(targetDatasetKey);
    sPrio.setMode(Sector.Mode.MERGE);
    sPrio.setSubjectDatasetKey(none);
    sPrio.setSubject(null);
    sPrio.setPriority(1);
    mapper().create(sPrio);
    Sector attach = sector(Sector.Mode.ATTACH, old, TestEntityGenerator.TAXON1.getId());
    commit();

    assertEquals(List.of(sPrio.getId(), sRecent.getId(), sYear.getId(), sOld.getId(), sNone.getId(), sUndated.getId()),
      keys(mapper().listByPriority(targetDatasetKey, Sector.Mode.MERGE)));
    assertEquals(List.of(attach.getId()), keys(mapper().listByPriority(targetDatasetKey, Sector.Mode.ATTACH)));
  }

  private static Citation citation(@Nullable FuzzyDate issued) {
    Citation c = Citation.create("A new species of Aus");
    c.setId(UUID.randomUUID().toString());
    c.setIssued(issued);
    return c;
  }

  private Sector sector(Sector.Mode mode, int sourceDatasetKey, @Nullable String subjectID) {
    Sector s = createTestEntity(targetDatasetKey);
    s.setMode(mode);
    s.setSubjectDatasetKey(sourceDatasetKey);
    if (subjectID == null) {
      s.setSubject(null);
    } else {
      s.getSubject().setId(subjectID);
    }
    mapper().create(s);
    return s;
  }

  private static List<Integer> keys(List<Sector> sectors) {
    return sectors.stream().map(Sector::getId).toList();
  }

  @Test
  public void exists() {
    add2Sectors();
    assertTrue(mapper().exists(s1));
    assertTrue(mapper().exists(s2));
    var dsid = DSID.copy(s1);
    dsid.setId(56789);
    assertFalse(mapper().exists(dsid));
  }

  @Test
  public void missingSubject() {
    // create a few draft taxa to attach sectors to
    MybatisTestUtils.populateDraftTree(session());

    s1 = createTestEntity(targetDatasetKey);
    s1.setMode(Sector.Mode.MERGE);
    s1.setSubject(null);
    s1.setTarget(null);
    mapper().create(s1);

    var s2 = mapper().get(s1);
    assertNotNull(s2);
    System.out.println(s2.getSubject());
    assertNull(s2.getSubject());
    assertNull(s2.getTarget());
  }
  
  /**
   * A link is stale when its id still resolves, but to a usage carrying a different name than the one
   * stored on the sector - the sector then silently points somewhere else than it claims. That is a
   * different condition from broken, where the id does not resolve at all.
   */
  @Test
  public void listStale() {
    add2Sectors();

    // s1 links to taxa that do exist, but createTestEntity gave it random names, so both sides drifted
    SectorSearchRequest req = SectorSearchRequest.byProject(targetDatasetKey);
    req.setStale(true);
    var res = mapper().search(req, new Page());
    assertEquals(1, res.size());
    assertEquals(s1.getId(), res.get(0).getId());
    assertEquals(TestEntityGenerator.TAXON1.getId(), res.get(0).getSubjectID());
    assertTrue(res.get(0).getSubject().isStale());
    assertTrue(res.get(0).getTarget().isStale());

    // s2 points at ids that resolve to nothing at all: broken, and therefore not stale
    var broken = mapper().get(s2);
    assertTrue(broken.getSubject().isBroken());
    assertFalse(broken.getSubject().isStale());
    assertTrue(broken.getTarget().isBroken());
    assertFalse(broken.getTarget().isStale());

    req.setStale(false);
    assertEquals(2, mapper().search(req, new Page()).size());
  }

  @Test
  public void staleIgnoresCasingAndCoversBothSides() {
    // t4 is Coleoptera in the draft tree, root-1 is Malus sylvestris in the source dataset
    MybatisTestUtils.populateDraftTree(session());

    Sector s = createTestEntity(targetDatasetKey);
    s.getSubject().setId(TestEntityGenerator.TAXON1.getId());
    s.getSubject().setName(TestEntityGenerator.NAME1.getScientificName().toUpperCase());
    s.getTarget().setId("t4");
    s.getTarget().setName("Coleoptera");
    mapper().create(s);
    commit();

    var read = mapper().get(s);
    assertFalse("a casing only difference is importer normalisation, not a moved id", read.getSubject().isStale());
    assertFalse(read.getTarget().isStale());

    SectorSearchRequest req = SectorSearchRequest.byProject(targetDatasetKey);
    req.setStale(true);
    assertEquals(0, mapper().search(req, new Page()).size());

    // now let the target drift for real, leaving the subject alone
    s.getTarget().setName("Lepidoptera");
    mapper().update(s);
    commit();

    read = mapper().get(s);
    assertTrue(read.getTarget().isStale());
    assertFalse(read.getSubject().isStale());

    var res = mapper().search(req, new Page());
    assertEquals("a stale target on its own is enough", 1, res.size());
    assertEquals(s.getId(), res.get(0).getId());
  }

  @Test
  public void list() {
    add2Sectors();
    assertEquals(2, mapper().listByDataset(targetDatasetKey,subjectDatasetKey, null).size());
    assertEquals(0, mapper().listByDataset(targetDatasetKey,-432, null).size());
    assertEquals(2, mapper().listByDataset(targetDatasetKey,subjectDatasetKey, Sector.Mode.ATTACH).size());
    assertEquals(0, mapper().listByDataset(targetDatasetKey,subjectDatasetKey, Sector.Mode.MERGE).size());
    // no results, but make sure sql works
    assertEquals(0, mapper().listByDatasetPublisher(targetDatasetKey,UUID.randomUUID()).size());
  }

  @Test
  public void listOutdatedSectors() {
    add2Sectors();
    assertEquals(0, mapper().listOutdatedSectors(targetDatasetKey,null).size());
    assertEquals(0, mapper().listOutdatedSectors(targetDatasetKey, List.of()).size());
    assertEquals(0, mapper().listOutdatedSectors(targetDatasetKey, List.of(1,2,3)).size());
  }

  /**
   * A sector whose sync_attempt points at a job that did not finish is half synced: nothing rolls a sync
   * back, so it holds whatever the aborted copy committed while its metrics still describe the whole tree.
   * SectorRunnable.pinFailedAttempt is what moves sync_attempt there, and only for a sync that had already
   * deleted the previous content - a sync that failed earlier leaves the last successful pin alone and
   * must not show up here.
   */
  @Test
  public void listUnfinishedSyncs() {
    add2Sectors();
    assertEquals(0, mapper().listUnfinishedSyncs(targetDatasetKey).size());

    // s1 synced cleanly - addImport pins the attempt for a FINISHED job
    addImport(s1, JobStatus.FINISHED, LocalDateTime.now());
    commit();
    assertEquals(0, mapper().listUnfinishedSyncs(targetDatasetKey).size());

    // a later sync of s1 fails before it deleted anything: the pin stays on the successful attempt
    addImport(s1, JobStatus.FAILED, LocalDateTime.now());
    commit();
    assertEquals("a failed attempt nothing points at is not a half synced sector",
      0, mapper().listUnfinishedSyncs(targetDatasetKey).size());

    // s2's sync dies after deleteOld, so pinFailedAttempt moves its pin onto the failed attempt
    SectorImport si = SectorImportMapperTest.create(JobStatus.FAILED, s2);
    si.setFinished(LocalDateTime.now());
    si.setCreatedBy(Users.TESTER);
    MapperTestBase.createJob(session(), si);
    mapper(SectorImportMapper.class).create(si);
    mapper().updateLastSync(s2, si.getAttempt());
    commit();

    var unfinished = mapper().listUnfinishedSyncs(targetDatasetKey);
    assertEquals(1, unfinished.size());
    assertEquals(s2.getId(), unfinished.get(0).getId());
    assertEquals(si.getAttempt(), (int) unfinished.get(0).getSyncAttempt());
  }

  @Test
  public void broken() {
    add2Sectors();
  
    SectorSearchRequest req = SectorSearchRequest.byDataset(targetDatasetKey,subjectDatasetKey);
    req.setBroken(true);
    assertEquals(1, mapper().search(req, new Page()).size());
  
    req.setSubjectDatasetKey(543432);
    assertEquals(0, mapper().search(req, new Page()).size());
  }

  @Test
  public void search() {
    add2Sectors();

    addImport(s1, JobStatus.FINISHED, LocalDateTime.of(2019, 12, 24, 12, 0, 0));
    addImport(s1, JobStatus.FINISHED, LocalDateTime.of(2020, 1, 10, 12, 0, 0));
    addImport(s1, JobStatus.FAILED, LocalDateTime.of(2020, 2, 11, 12, 0, 0));

    addImport(s2, JobStatus.FAILED, LocalDateTime.of(2018, 1, 10, 12, 0, 0));
    addImport(s2, JobStatus.FINISHED, LocalDateTime.of(2020, 1, 21, 12, 0, 0));
    commit();

    SectorSearchRequest req = SectorSearchRequest.byProject(targetDatasetKey);
    req.setLastSync(LocalDate.of(2020, 1, 1));
    assertEquals(0, mapper().search(req, new Page()).size());

    req.setLastSync(LocalDate.of(2020, 1, 15));
    assertEquals(1, mapper().search(req, new Page()).size());

    req.setLastSync(LocalDate.of(2020, 2, 1));
    assertEquals(2, mapper().search(req, new Page()).size());

    req.setLastSync(LocalDate.of(2022, 3, 1));
    assertEquals(2, mapper().search(req, new Page()).size());

    req.setLastSync(LocalDate.of(2019, 1, 1));
    assertEquals(0, mapper().search(req, new Page()).size());

    req = SectorSearchRequest.byProject(targetDatasetKey);
    req.setWithoutData(true);
    assertEquals(2, mapper().search(req, new Page()).size());

    req = SectorSearchRequest.byProject(targetDatasetKey);
    req.setMinSize(10);
    assertEquals(2, mapper().search(req, new Page()).size());

    req.setMode(Set.of(Sector.Mode.ATTACH));
    assertEquals(2, mapper().search(req, new Page()).size());

    req.setMode(Set.of(Sector.Mode.ATTACH, Sector.Mode.MERGE));
    assertEquals(2, mapper().search(req, new Page()).size());

    req.setMode(Set.of(Sector.Mode.UNION, Sector.Mode.MERGE));
    assertEquals(0, mapper().search(req, new Page()).size());

    req.setMode(null);
    req.setPublisherKey(UUID.randomUUID());
    assertEquals(0, mapper().search(req, new Page()).size());

    req = SectorSearchRequest.byProject(targetDatasetKey);
    req.setKey(s2.getId());
    var res = mapper().search(req, new Page());
    assertEquals(1, res.size());
    assertEquals(s2.getId(), res.get(0).getId());
    assertEquals(1, mapper().countSearch(req));

    req.setKey(-1);
    assertEquals(0, mapper().search(req, new Page()).size());
  }

  @Test
  public void searchByProfile() {
    add2Sectors();
    var pm = mapper(SectorProfileMapper.class);
    var onlyS2 = new SectorProfile();
    onlyS2.setDatasetKey(targetDatasetKey);
    onlyS2.setTitle("only s2");
    onlyS2.getSelector().setSectorKeys(Set.of(s2.getId()));
    onlyS2.applyUser(Users.TESTER);
    pm.create(onlyS2);
    var all = new SectorProfile();
    all.setDatasetKey(targetDatasetKey);
    all.setTitle("all");
    all.applyUser(Users.TESTER);
    pm.create(all);
    commit();

    var req = SectorSearchRequest.byProject(targetDatasetKey);
    req.setProfileKey(onlyS2.getId());
    assertEquals(List.of(s2.getId()), keys(mapper().search(req, new Page())));
    assertEquals(1, mapper().countSearch(req));

    req.setProfileKey(all.getId());
    assertEquals(2, mapper().countSearch(req));

    req.setProfileKey(-1);
    assertEquals(0, mapper().countSearch(req));
  }

  @Test
  public void searchBySelector() {
    add2Sectors();
    var req = SectorSearchRequest.byProject(targetDatasetKey);

    // an empty selector selects every sector of the project
    var sel = new SectorSelector();
    req.setSelector(sel);
    assertEquals(2, mapper().countSearch(req));

    sel.setSectorKeys(Set.of(s2.getId()));
    assertEquals(List.of(s2.getId()), keys(mapper().search(req, new Page())));
    assertEquals(1, mapper().countSearch(req));

    // both test sectors are ATTACH
    sel = new SectorSelector();
    sel.setModes(Set.of(Sector.Mode.MERGE));
    req.setSelector(sel);
    assertEquals(0, mapper().countSearch(req));
    sel.setModes(Set.of(Sector.Mode.ATTACH, Sector.Mode.MERGE));
    assertEquals(2, mapper().countSearch(req));

    // exercises the enum, integer and uuid array casts
    sel = new SectorSelector();
    sel.setDatasetTypes(EnumSet.allOf(DatasetType.class));
    sel.setSubjectDatasetKeys(Set.of(subjectDatasetKey));
    req.setSelector(sel);
    assertEquals(2, mapper().countSearch(req));
    sel.setPublisherKeys(Set.of(UUID.randomUUID()));
    assertEquals(0, mapper().countSearch(req));

    // the project has no sector publishers
    sel = new SectorSelector();
    sel.setAnySectorPublisher(true);
    req.setSelector(sel);
    assertEquals(0, mapper().countSearch(req));
  }

  /**
   * A hierarchy sector is configured against a project but synced from one of that projects releases.
   * The project keeps the project as its subject - that is the configuration - but the copy in the release
   * has to name the release that was really read, which we recover from the provenance in verbatim_source.
   */
  @Test
  public void copyDatasetSwapsProjectSubjectForTheSyncedRelease() throws Exception {
    var dm = mapper(DatasetMapper.class);

    // the project the sector is configured against, and the release the sync actually read
    Dataset project = DatasetMapperTest.create();
    project.setOrigin(DatasetOrigin.PROJECT);
    dm.create(project);
    dm.updateLastImport(project.getKey(), 623, null);

    Dataset release = DatasetMapperTest.create();
    release.setOrigin(DatasetOrigin.RELEASE);
    release.setSourceKey(project.getKey());
    dm.create(release);
    dm.updateLastImport(release.getKey(), 607, null);

    // an external source, which needs no swapping
    Dataset external = DatasetMapperTest.create();
    dm.create(external);
    dm.updateLastImport(external.getKey(), 5, null);

    // and the release we copy the projects sectors into
    Dataset target = DatasetMapperTest.create();
    target.setOrigin(DatasetOrigin.RELEASE);
    target.setSourceKey(Datasets.COL);
    dm.create(target);

    Sector hierarchy = createSyncedSector(project.getKey(), release.getKey());
    Sector attached = createSyncedSector(external.getKey(), external.getKey());
    commit();

    mapper().copyDataset(Datasets.COL, target.getKey(), false);
    commit();

    // the project subject is swapped for the release that was read, attempt included
    Sector copied = mapper().get(DSID.of(target.getKey(), hierarchy.getId()));
    assertEquals(release.getKey(), copied.getSubjectDatasetKey());
    assertEquals(Integer.valueOf(607), copied.getDatasetAttempt());
    // ... while the project itself keeps pointing at the project
    Sector live = mapper().get(DSID.of(Datasets.COL, hierarchy.getId()));
    assertEquals(project.getKey(), live.getSubjectDatasetKey());
    assertEquals(Integer.valueOf(623), live.getDatasetAttempt());

    // an external subject is left alone
    Sector copiedAttached = mapper().get(DSID.of(target.getKey(), attached.getId()));
    assertEquals(external.getKey(), copiedAttached.getSubjectDatasetKey());
    assertEquals(Integer.valueOf(5), copiedAttached.getDatasetAttempt());
  }

  @Test
  public void copyDatasetKeepsProjectSubjectWithoutProvenance() throws Exception {
    var dm = mapper(DatasetMapper.class);

    Dataset project = DatasetMapperTest.create();
    project.setOrigin(DatasetOrigin.PROJECT);
    dm.create(project);
    dm.updateLastImport(project.getKey(), 623, null);

    Dataset target = DatasetMapperTest.create();
    target.setOrigin(DatasetOrigin.RELEASE);
    target.setSourceKey(Datasets.COL);
    dm.create(target);

    // no verbatim_source rows for this sector at all
    Sector s = createSyncedSector(project.getKey(), null);
    commit();

    mapper().copyDataset(Datasets.COL, target.getKey(), false);
    commit();

    Sector copied = mapper().get(DSID.of(target.getKey(), s.getId()));
    assertEquals(project.getKey(), copied.getSubjectDatasetKey());
    assertEquals(Integer.valueOf(623), copied.getDatasetAttempt());
  }

  /**
   * A release keeps the settings of its sectors, so their effective settings can be shown for the release.
   */
  @Test
  public void copyDatasetCarriesSettings() throws Exception {
    var dm = mapper(DatasetMapper.class);
    Dataset target = DatasetMapperTest.create();
    target.setOrigin(DatasetOrigin.RELEASE);
    target.setSourceKey(Datasets.COL);
    dm.create(target);

    Sector s = createSyncedSector(subjectDatasetKey, null);
    commit();
    var stored = mapper().get(s.getKey()).getSettings();
    assertEquals(s.getSettings(), stored);
    assertNotNull(stored.getRanks());
    assertNotNull(stored.getBlockedNames());

    mapper().copyDataset(Datasets.COL, target.getKey(), false);
    commit();

    Sector copied = mapper().get(DSID.of(target.getKey(), s.getId()));
    assertEquals(s.getSettings(), copied.getSettings());
  }

  /**
   * A merge sector that only adds vernacular names to usages of another sector owns no name at all, but it
   * does have data. Releases used to drop it while still copying its vernacular names, which then pointed at a
   * sector the release did not have: https://github.com/CatalogueOfLife/checklistbank/issues/1728
   */
  @Test
  public void copyDatasetKeepsSectorsWithOnlyExtensions() throws Exception {
    var dm = mapper(DatasetMapper.class);

    Dataset external = DatasetMapperTest.create();
    dm.create(external);
    dm.updateLastImport(external.getKey(), 5, null);

    Dataset target = DatasetMapperTest.create();
    target.setOrigin(DatasetOrigin.RELEASE);
    target.setSourceKey(Datasets.COL);
    dm.create(target);

    // an attached sector owning a taxon
    Sector attached = createSyncedSector(external.getKey(), null);
    Taxon t = TestEntityGenerator.newMinimalTaxon(Datasets.COL, "t" + attached.getId(), null, Rank.SPECIES, "Abies alba");
    t.setSectorKey(attached.getId());
    t.getName().setSectorKey(attached.getId());
    insertTaxon(t);

    // a merge sector that only added a vernacular name to that taxon
    Sector merged = create(DSID.colID(UUID.randomUUID().toString()), DSID.of(external.getKey(), UUID.randomUUID().toString()));
    merged.setMode(Sector.Mode.MERGE);
    merged.setTarget(null);
    mapper().create(merged);
    VernacularName vn = TestEntityGenerator.newVernacularName("Weißtanne", "deu");
    vn.setDatasetKey(Datasets.COL);
    vn.setSectorKey(merged.getId());
    TestEntityGenerator.setUser(vn);
    mapper(VernacularNameMapper.class).create(vn, t.getId());

    // and a sector without any data
    Sector empty = create(DSID.colID(UUID.randomUUID().toString()), DSID.of(external.getKey(), UUID.randomUUID().toString()));
    mapper().create(empty);
    commit();

    mapper().copyDataset(Datasets.COL, target.getKey(), false);
    commit();

    assertNotNull(mapper().get(DSID.of(target.getKey(), attached.getId())));
    assertNotNull("a sector with only vernacular names has data", mapper().get(DSID.of(target.getKey(), merged.getId())));
    assertNull(mapper().get(DSID.of(target.getKey(), empty.getId())));

    // the orphan cleanup draws the same line
    mapper().deleteOrphans(Datasets.COL);
    commit();
    assertNotNull(mapper().get(DSID.of(Datasets.COL, attached.getId())));
    assertNotNull(mapper().get(DSID.of(Datasets.COL, merged.getId())));
    assertNull(mapper().get(DSID.of(Datasets.COL, empty.getId())));
  }

  /**
   * A merge sector can enrich the records of others without owning a single row. Its credits were copied into the release
   * while the sector was dropped. The articles of a sector publisher are left out on purpose, their sheer number is why.
   * Only an extended release merges though. The merge sectors a base release copies from its project never ran there, so a
   * credit to their source dataset was given by another sector and keeps none of them (#1697).
   */
  @Test
  public void copyDatasetKeepsSectorsOnlyCreditedAsSecondarySource() throws Exception {
    var dm = mapper(DatasetMapper.class);

    Dataset xrelease = DatasetMapperTest.create();
    xrelease.setOrigin(DatasetOrigin.XRELEASE);
    xrelease.setSourceKey(Datasets.COL);
    dm.create(xrelease);

    Dataset release = DatasetMapperTest.create();
    release.setOrigin(DatasetOrigin.RELEASE);
    release.setSourceKey(Datasets.COL);
    dm.create(release);

    UUID publisher = UUID.randomUUID();
    SectorPublisher sp = new SectorPublisher();
    sp.setId(publisher);
    sp.setDatasetKey(Datasets.COL);
    sp.setAlias("Plazi");
    sp.setTitle("Plazi");
    sp.applyUser(Users.TESTER);
    mapper(SectorPublisherMapper.class).create(sp);

    Sector enriching = creditedSector(null, Sector.Mode.MERGE);
    Sector article = creditedSector(publisher, Sector.Mode.MERGE);
    Sector attached = creditedSector(null, Sector.Mode.ATTACH);
    Sector hierarchy = creditedSector(null, Sector.Mode.HIERARCHY);
    commit();

    mapper().copyDataset(Datasets.COL, xrelease.getKey(), false);
    mapper().copyDataset(Datasets.COL, release.getKey(), false);
    commit();

    assertNotNull(mapper().get(DSID.of(xrelease.getKey(), enriching.getId())));
    assertNull("a sector publisher reports its articles", mapper().get(DSID.of(xrelease.getKey(), article.getId())));
    assertNull("this mode gives no credits", mapper().get(DSID.of(xrelease.getKey(), attached.getId())));
    assertNotNull(mapper().get(DSID.of(xrelease.getKey(), hierarchy.getId())));

    assertNull("a base release merges nothing", mapper().get(DSID.of(release.getKey(), enriching.getId())));
    assertNull(mapper().get(DSID.of(release.getKey(), article.getId())));
    assertNull(mapper().get(DSID.of(release.getKey(), attached.getId())));
    assertNotNull("a hierarchy sector syncs in the project", mapper().get(DSID.of(release.getKey(), hierarchy.getId())));

    // the orphan cleanup draws the same line: it reads the credits of the release, which it copied from the project
    for (var s : List.of(enriching, article, attached, hierarchy)) {
      s.setDatasetKey(release.getKey());
      if (!mapper().exists(s)) {
        mapper().createWithID(s);
      }
      s.setDatasetKey(xrelease.getKey());
      if (!mapper().exists(s)) {
        mapper().createWithID(s);
      }
    }
    copyCredits(release.getKey());
    copyCredits(xrelease.getKey());
    commit();

    mapper().deleteOrphans(xrelease.getKey());
    mapper().deleteOrphans(release.getKey());
    commit();
    assertNotNull(mapper().get(DSID.of(xrelease.getKey(), enriching.getId())));
    assertNull(mapper().get(DSID.of(xrelease.getKey(), article.getId())));
    assertNull(mapper().get(DSID.of(xrelease.getKey(), attached.getId())));
    assertNotNull(mapper().get(DSID.of(xrelease.getKey(), hierarchy.getId())));

    assertNull(mapper().get(DSID.of(release.getKey(), enriching.getId())));
    assertNull(mapper().get(DSID.of(release.getKey(), article.getId())));
    assertNull(mapper().get(DSID.of(release.getKey(), attached.getId())));
    assertNotNull(mapper().get(DSID.of(release.getKey(), hierarchy.getId())));
  }

  /**
   * Copies the sector publishers and secondary sources of the COL project into a release, as the release copy does.
   */
  private void copyCredits(int releaseKey) {
    mapper(SectorPublisherMapper.class).copyDataset(Datasets.COL, releaseKey, false);
    mapper(VerbatimSourceMapper.class).copyDataset(Datasets.COL, releaseKey, false);
    mapper(VerbatimSourceSecondaryMapper.class).copyDataset(Datasets.COL, releaseKey, false);
  }

  /**
   * A sector of a new dataset owning nothing in the COL project, with the dataset being credited on a record there.
   */
  private Sector creditedSector(@Nullable UUID publisher, Sector.Mode mode) {
    Dataset src = DatasetMapperTest.create();
    src.setGbifPublisherKey(publisher);
    mapper(DatasetMapper.class).create(src);

    Sector s = create(DSID.colID(UUID.randomUUID().toString()), DSID.of(src.getKey(), UUID.randomUUID().toString()));
    s.setMode(mode);
    s.setTarget(null);
    mapper().create(s);

    var vsm = mapper(VerbatimSourceMapper.class);
    VerbatimSource vs = new VerbatimSource(Datasets.COL, 100000 + s.getId(), null, null, null, null);
    vsm.create(vs);
    vsm.insertSources(vs, DSID.of(src.getKey(), "x"), Set.of(InfoGroup.PUBLISHED_IN_PAGE_LINK));
    return s;
  }

  /**
   * Creates a sector in the COL project with data, as copyDataset only copies sectors that have data.
   * @param sourceDatasetKey the dataset to record as the provenance of the sectors data, or null for none
   */
  private Sector createSyncedSector(int subjectDatasetKey, Integer sourceDatasetKey) {
    Sector s = create(DSID.colID(UUID.randomUUID().toString()), DSID.of(subjectDatasetKey, UUID.randomUUID().toString()));
    mapper().create(s);
    // updateLastSync copies dataset_attempt from the subject dataset
    mapper().updateLastSync(s, 1);

    Name n = TestEntityGenerator.newName(Datasets.COL, "n" + s.getId(), "Abies alba");
    n.setSectorKey(s.getId());
    mapper(NameMapper.class).create(n);

    if (sourceDatasetKey != null) {
      var vs = new VerbatimSource(Datasets.COL, s.getId(), s.getId(), sourceDatasetKey, "x" + s.getId(), EntityType.NAME_USAGE);
      mapper(VerbatimSourceMapper.class).create(vs);
    }
    return s;
  }

  @Override
  Sector createTestEntity(int dkey) {
    return create();
  }

  public static Sector create() {
    return create(DSID.colID(UUID.randomUUID().toString()), DSID.of(subjectDatasetKey, UUID.randomUUID().toString()));
  }

  public static Sector create(DSID<String> target, DSID<String> subject) {
    Sector d = new Sector();

    d.setDatasetKey(target.getDatasetKey());
    d.setTarget(TestEntityGenerator.newSimpleNameWithoutStatusParent());
    d.getTarget().setId(target.getId());

    d.setSubjectDatasetKey(subject.getDatasetKey());
    d.setSubject(TestEntityGenerator.newSimpleName());
    d.getSubject().setId(subject.getId());
    d.setOriginalSubjectId("12345678");

    // syncAttempt and datasetImportAttempt is only set separately not via create!

    d.setMode(Sector.Mode.ATTACH);
    d.getSettings().setCode(NomCode.ZOOLOGICAL);
    d.setPlaceholderRank(Rank.FAMILY);
    d.getSettings().setRanks(Set.copyOf(Rank.LINNEAN_RANKS));
    d.getSettings().setEntities(Set.of(EntityType.NAME, EntityType.NAME_USAGE, EntityType.NAME_RELATION));
    d.getSettings().setNameTypes(Set.of(NameType.SCIENTIFIC, NameType.OTHER));
    d.getSettings().setNameStatusExclusion(Set.of(NomStatus.CHRESONYM));
    d.getSettings().setTaxonomicStatusExclusion(Set.of(TaxonomicStatus.MISAPPLIED, TaxonomicStatus.PROVISIONALLY_ACCEPTED));
    d.getSettings().setNameFilter("BOLD:.*");
    d.getSettings().setCopyAccordingTo(true);
    d.getSettings().setRemoveOrdinals(false);
    d.getSettings().setCreateImplicitNames(false);
    d.getSettings().setAuthorshipUpdate(Sector.AuthorshipUpdate.MISSING);
    d.getSettings().setIssueExclusion(EnumSet.of(Issue.DOUBTFUL_NAME, Issue.UNPARSABLE_NAME));
    d.getSettings().setBlockedNames(Set.of("Aus bus", "Cus"));
    d.getSettings().setBlockedNamePatterns(Set.of("^Incertae"));
    d.setNote(RandomUtils.randomUnicodeString(1024));
    d.setCreatedBy(TestEntityGenerator.USER_EDITOR.getKey());
    d.setModifiedBy(TestEntityGenerator.USER_EDITOR.getKey());
    return d;
  }
  
  @Override
  Sector removeDbCreatedProps(Sector s) {
    // remove newly set property
    s.setOriginalSubjectId(null);
    s.getTarget().setBroken(false);
    s.getSubject().setBroken(false);
    s.getTarget().setStale(false);
    s.getSubject().setStale(false);
    return s;
  }
  
  @Override
  void updateTestObj(Sector s) {
    s.setNote("not my thing");
  }
  
  /**
   * A null among the blocked names must not make every read of the sector throw.
   * It is read back as it was stored, the NameBlocklist of a sync skips it.
   */
  @Test
  public void nullBlockedNameReads() {
    Sector s = create();
    s.getSettings().setBlockedNames(new java.util.HashSet<>(java.util.Arrays.asList("Aus", null)));
    mapper().create(s);
    commit();
    var names = mapper().get(s.getKey()).getSettings().getBlockedNames();
    assertTrue(names.contains("Aus"));
    assertEquals(2, names.size());
  }

  /**
   * A setting the sector does not set must come back unset, so it can be inherited from a profile.
   */
  @Test
  public void unsetSettingsRoundTripAsNull() {
    Sector s = create();
    s.getSettings().setCopyAccordingTo(null);
    s.getSettings().setRemoveOrdinals(null);
    s.getSettings().setCreateImplicitNames(null);
    s.getSettings().setAuthorshipUpdate(null);
    mapper().create(s);
    commit();

    Sector s2 = mapper().get(s.getKey());
    assertNull(s2.getSettings().getCopyAccordingTo());
    assertNull(s2.getSettings().getRemoveOrdinals());
    assertNull(s2.getSettings().getCreateImplicitNames());
    assertNull(s2.getSettings().getAuthorshipUpdate());
  }

  /**
   * Sectors may share a subject, see https://github.com/CatalogueOfLife/backend/issues/1581
   */
  @Test
  public void sharedSubject() throws Exception {
    Sector d1 = create();
    mapper().create(d1);
    commit();
    final int key1 = d1.getId();

    // the same subject again gets a new key
    mapper().create(d1);
    commit();
    assertNotEquals(key1, (int) d1.getId());
    assertEquals(2, mapper().listBySubject(targetDatasetKey, d1.getSubjectAsDSID()).size());
  }
  
  /**
   * A release keeps no sector that contributed nothing, so they are reconstructed from the project, ignoring sectors
   * created after the release finished, and for an extended release also from its base release.
   * https://github.com/CatalogueOfLife/backend/issues/1708
   */
  @Test
  public void listNotInRelease() throws Exception {
    final LocalDateTime cutoff = LocalDateTime.now().plusHours(1).truncatedTo(ChronoUnit.SECONDS);
    Dataset base = createRelease(DatasetOrigin.RELEASE, cutoff, null);
    Dataset xr = createRelease(DatasetOrigin.XRELEASE, cutoff, base.getKey());

    // the base release
    Sector a1 = projectSector(Sector.Mode.ATTACH, null, base, xr);  // contributed to both releases
    Sector a2 = projectSector(Sector.Mode.ATTACH, null);            // contributed to none
    Sector a3 = projectSector(Sector.Mode.ATTACH, null);            // created after the releases
    Sector a4 = projectSector(Sector.Mode.UNION, null, base);       // only in the base release, gone in the XR
    // a4 was deleted from the project since, the base release still knows it
    mapper().delete(DSID.of(Datasets.COL, a4.getId()));
    // the extended release
    Sector m1 = projectSector(Sector.Mode.MERGE, null, xr);         // contributed
    Sector m2 = projectSector(Sector.Mode.MERGE, null);             // contributed nothing
    Sector m3 = projectSector(Sector.Mode.MERGE, null);             // created after the release
    Sector m4 = projectSector(Sector.Mode.MERGE, m1.getSubjectDatasetKey()); // its source contributed through m1
    Sector m6 = projectSector(Sector.Mode.MERGE, null);             // its source enriched records of the release
    try (var st = connection().createStatement()) {
      st.execute("UPDATE sector SET created = '" + cutoff.plusHours(1) + "' WHERE dataset_key = " + Datasets.COL
        + " AND id IN (" + a3.getId() + "," + m3.getId() + ")");
      st.execute("INSERT INTO dataset_source_contribution (dataset_key, source_dataset_key, enriched, by_info) VALUES ("
        + xr.getKey() + "," + m6.getSubjectDatasetKey() + ", 3, ''::hstore)");
    }
    commit();

    assertEquals(List.of(a2.getId()), keys(mapper().listNotInRelease(base.getKey())));
    assertEquals(sorted(m2, m4, m6, a4), sorted(mapper().listNotInRelease(xr.getKey())));
    // the base release sector is returned as it is in the base release
    var a4x = mapper().listNotInRelease(xr.getKey()).stream().filter(s -> s.getId().equals(a4.getId())).findFirst().orElseThrow();
    assertEquals(base.getKey(), a4x.getDatasetKey());

    var sources = mapper().listNonContributingSources(base.getKey());
    assertEquals(1, sources.size());
    assertEquals(a2.getSubjectDatasetKey(), sources.get(0).getKey());
    assertEquals(Set.of(a2.getId()), sources.get(0).getSectorKeys());

    sources = mapper().listNonContributingSources(xr.getKey());
    assertEquals(2, sources.size());
    var bySrc = new java.util.HashMap<Integer, Set<Integer>>();
    sources.forEach(src -> bySrc.put(src.getKey(), src.getSectorKeys()));
    assertEquals(Set.of(m2.getId()), bySrc.get(m2.getSubjectDatasetKey()));
    assertEquals(Set.of(a4.getId()), bySrc.get(a4.getSubjectDatasetKey()));

    // no release, no sectors
    assertTrue(mapper().listNotInRelease(Datasets.COL).isEmpty());
    assertTrue(mapper().listNonContributingSources(Datasets.COL).isEmpty());
  }

  private static List<Integer> sorted(List<Sector> sectors) {
    return keys(sectors).stream().sorted().toList();
  }

  private static List<Integer> sorted(Sector... sectors) {
    return java.util.Arrays.stream(sectors).map(Sector::getId).sorted().toList();
  }

  /**
   * A release of the COL project whose metrics record says it finished at the given time.
   * @param baseReleaseKey the base release the job of an extended release records
   */
  private Dataset createRelease(DatasetOrigin origin, LocalDateTime finished, @Nullable Integer baseReleaseKey) {
    var dm = mapper(DatasetMapper.class);
    Dataset d = DatasetMapperTest.create();
    d.setOrigin(origin);
    d.setSourceKey(Datasets.COL);
    dm.create(d);

    JobInfo j = new JobInfo();
    j.setKey(UUID.randomUUID());
    j.setJob(origin == DatasetOrigin.XRELEASE ? "XRelease" : "ProjectRelease");
    j.setLane(JobLane.DEFAULT);
    j.setStatus(JobStatus.FINISHED);
    j.setPriority(JobPriority.MEDIUM);
    j.setDatasetKey(Datasets.COL);
    j.setCreatedBy(Users.TESTER);
    j.setCreated(finished.minusMinutes(10));
    j.setFinished(finished);
    ObjectNode params = ApiModule.MAPPER.createObjectNode();
    params.put("projectKey", Datasets.COL);
    if (baseReleaseKey != null) {
      params.put("baseReleaseKey", baseReleaseKey);
    }
    params.put("newDatasetKey", d.getKey());
    j.setParams(params);
    mapper(JobMapper.class).create(j);

    DatasetImport di = new DatasetImport();
    di.setDatasetKey(Datasets.COL);
    di.setJobKey(j.getKey());
    di.setOrigin(origin);
    di.setCreatedBy(Users.TESTER);
    di.setStarted(finished.minusMinutes(10));
    di.setFinished(finished);
    mapper(DatasetImportMapper.class).create(di);
    dm.updateLastImport(d.getKey(), di.getAttempt(), null);
    return d;
  }

  /**
   * Creates a sector in the COL project and copies it into the given releases.
   * @param subjectDatasetKey the subject dataset, a new one if null
   */
  private Sector projectSector(Sector.Mode mode, @Nullable Integer subjectDatasetKey, Dataset... releases) {
    if (subjectDatasetKey == null) {
      Dataset src = DatasetMapperTest.create();
      mapper(DatasetMapper.class).create(src);
      subjectDatasetKey = src.getKey();
    }
    Sector s = create(DSID.colID(UUID.randomUUID().toString()), DSID.of(subjectDatasetKey, UUID.randomUUID().toString()));
    s.setMode(mode);
    s.setTarget(null);
    mapper().create(s);
    final int key = s.getId();
    for (Dataset r : releases) {
      s.setDatasetKey(r.getKey());
      mapper().createWithID(s);
    }
    s.setDatasetKey(Datasets.COL);
    s.setId(key);
    return s;
  }

  @Test
  public void process(){
    // processing
    DecisionMapperTest.CountHandler handler = new DecisionMapperTest.CountHandler();
    mapper().processDataset(Datasets.COL).forEach(handler);
    assertEquals(0, handler.counter.size());
  }

  @Test
  public void listProjectKeys(){
    // just test valid sql rather than expected outcomes
    mapper().listProjectKeys(appleKey);
  }

}