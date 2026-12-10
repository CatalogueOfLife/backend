package life.catalogue.db.mapper;

import life.catalogue.api.RandomUtils;
import life.catalogue.api.TestEntityGenerator;
import life.catalogue.api.model.DSID;
import life.catalogue.api.model.Distribution;
import life.catalogue.api.model.Media;
import life.catalogue.api.model.NameRelation;
import life.catalogue.api.model.Page;
import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SectorImport;
import life.catalogue.api.model.SectorMetrics;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.Datasets;
import life.catalogue.api.vocab.JobStatus;
import life.catalogue.api.vocab.MediaType;
import life.catalogue.api.vocab.NomRelType;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.api.vocab.area.GenericArea;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.junit.Before;
import org.junit.Test;

import static life.catalogue.api.TestEntityGenerator.*;
import static life.catalogue.api.vocab.Datasets.COL;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SectorImportMapperTest extends MapperTestBase<SectorImportMapper> {
  static int attempts = 1;
  
  Sector s;
  Sector s2;

  @Before
  public void prepare() {
    attempts = 1;
    s = new Sector();
    s.setDatasetKey(COL);
    s.setSubjectDatasetKey(DATASET11.getKey());
    s.setMode(Sector.Mode.ATTACH);
    s.setSubject(newSimpleName());
    s.setTarget(newSimpleName());
    s.setNote(RandomUtils.randomUnicodeString(1024));
    s.setCreatedBy(TestEntityGenerator.USER_EDITOR.getKey());
    s.setModifiedBy(TestEntityGenerator.USER_EDITOR.getKey());
    
    mapper(SectorMapper.class).create(s);
  
    s2 = new Sector();
    s2.setDatasetKey(COL);
    s2.setSubjectDatasetKey(DATASET12.getKey());
    s2.setMode(Sector.Mode.ATTACH);
    s2.setSubject(newSimpleName());
    s2.setTarget(newSimpleName());
    s2.setNote(RandomUtils.randomUnicodeString(1024));
    s2.setCreatedBy(TestEntityGenerator.USER_EDITOR.getKey());
    s2.setModifiedBy(TestEntityGenerator.USER_EDITOR.getKey());
  
    mapper(SectorMapper.class).create(s2);
  }
  
  public static SectorImport create(JobStatus status, Sector s) {
    SectorImport d = new SectorImport();
    DatasetImportMapperTest.fill(d, status);
    d.setJob("SectorImportTest");
    d.setDatasetKey(s.getDatasetKey());
    d.setSectorKey(s.getId());
    d.setAttempt(attempts++);
    d.setDatasetAttempt(73);
    d.addWarning("warning 1");
    d.addWarning("warning 2");
    return d;
  }

  public SectorImportMapperTest() {
    super(SectorImportMapper.class);
  }

  /**
   * Persists the sector import and a matching job record so status, step, job and error can be joined.
   */
  private SectorImport createBoth(JobStatus status, Sector sec) {
    SectorImport d = create(status, sec);
    createJob(session(), d);
    mapper().create(d);
    return d;
  }
  
  
  /**
   * A sync's job record carries the status, step and error its metrics row reads, so JobCleanup must
   * leave it alone however old it is.
   */
  @Test
  public void jobCleanupKeepsSyncJobs() throws Exception {
    SectorImport si = createBoth(JobStatus.FINISHED, s);
    JobMapper jm = session().getMapper(JobMapper.class);
    // created is deliberately not updatable, so re-insert the record under the same key to age it
    var j = jm.get(si.getJobKey());
    jm.delete(j.getKey());
    j.setCreated(java.time.LocalDateTime.now().minusYears(5));
    jm.create(j);
    // deliberately not committed - these COL scoped sector_import rows are not part of the apple
    // fixture the test data rule reloads, so a commit here would leak into the next test

    assertTrue(jm.deleteOld(1, java.util.Map.of(), 0, 100).isEmpty());
    assertNotNull(jm.get(si.getJobKey()));
  }

  @Test
  public void roundtrip() throws Exception {
    SectorImport d1 = createBoth(JobStatus.FINISHED, s);
    commit();
    assertEquals(1, d1.getAttempt());
  
    SectorImport d2 = mapper().get(d1.getSectorDSID(), d1.getAttempt());
    assertEquals(d1, d2);
  }
  
  /**
   * Only the attempt a sector points at counts, with the time it started. A sector that was never synced is missing.
   */
  @Test
  public void listCurrentAttempts() throws Exception {
    // sector_import has no foreign key, so the test data rule leaves the attempts of earlier tests behind
    mapper().delete(s);
    mapper().delete(s2);
    assertTrue(mapper().listCurrentAttempts(COL).isEmpty());

    SectorImport first = createBoth(JobStatus.FINISHED, s);
    SectorImport second = createBoth(JobStatus.FINISHED, s);
    // a later attempt that failed before it deleted anything leaves the sector as it was
    createBoth(JobStatus.FAILED, s);
    mapper(SectorMapper.class).updateLastSync(s, second.getAttempt());
    commit();

    var current = mapper().listCurrentAttempts(COL);
    assertEquals(1, current.size());
    assertEquals((int) s.getId(), current.get(0).getSectorKey());
    assertEquals(second.getAttempt(), current.get(0).getAttempt());
    assertEquals(second.getStarted(), current.get(0).getStarted());
    assertTrue(first.getAttempt() < second.getAttempt());
  }

  @Test
  public void listCount() throws Exception {
    createBoth(JobStatus.FAILED, s);
    createBoth(JobStatus.FINISHED, s);
    createBoth(JobStatus.WAITING, s);
    createBoth(JobStatus.FINISHED, s);
    createBoth(JobStatus.CANCELED, s);
    createBoth(JobStatus.RUNNING, s2);
    createBoth(JobStatus.FINISHED, s2);
    
    assertEquals(7, mapper().count(null, null, null, null, null));
    assertEquals(7, mapper().count(null, null,null, new ArrayList<>(), null));
    assertEquals(1, mapper().count(null, null,null, List.of(JobStatus.FAILED), null));
    assertEquals(3, mapper().count(null, null,null, List.of(JobStatus.FINISHED), null));
    assertEquals(2, mapper().count(null, null,null, List.of(JobStatus.RUNNING, JobStatus.WAITING), null));

    assertEquals(2, mapper().list(null, null,null, List.of(JobStatus.RUNNING, JobStatus.WAITING), null,null, new Page()).size());
    assertEquals(0, mapper().list(null, 100,null, List.of(JobStatus.RUNNING, JobStatus.WAITING), null, false, new Page()).size());
    assertEquals(0, mapper().list(null, null,null, List.of(JobStatus.RUNNING, JobStatus.WAITING), null, true, new Page()).size());

    assertEquals(5, mapper().count(s.getId(), null, null, null, null));
    assertEquals(5, mapper().count(s.getId(), null, s.getSubjectDatasetKey(), null, null));
    assertEquals(5, mapper().count(s.getId(), COL, s.getSubjectDatasetKey(), null, null));
    assertEquals(0, mapper().count(s2.getId(), COL, s.getSubjectDatasetKey(), null, null));
    assertEquals(5, mapper().count(null, COL, s.getSubjectDatasetKey(), null, null));
    assertEquals(2, mapper().count(null, COL, s2.getSubjectDatasetKey(), null, null));
    assertEquals(2, mapper().count(s2.getId(), COL, null, null, null));
    
    assertEquals(0, mapper().count(99999, null, null, null, null));
    assertEquals(0, mapper().count(99999, null, 789, null, null));
    assertEquals(0, mapper().count(null, 456789876, null, null, null));
    
  }

  @Test
  public void deleteByDataset() throws Exception {
    mapper().deleteByDataset(Datasets.COL);
  }

  /**
   * listMetrics exists because list() cannot answer for a release at all: it joins the sector to the metrics on
   * a single dataset key, and a release keeps its sectors under its own key while the sector_import rows stay
   * under the project. The release half of this test is therefore the whole point - a project-only assertion
   * would pass just as well against the broken single-key join.
   *
   * Nothing here is committed: these COL scoped rows are not part of the apple fixture the test data rule
   * reloads, so a commit would leak into the next test (see jobCleanupKeepsSyncJobs above).
   */
  @Test
  public void listMetrics() throws Exception {
    mapper().deleteByDataset(COL);

    // s gets a sync the sector points at, with deliberately small, deterministic usage counts - the shared
    // fill() fixture uses random ints near Integer.MAX_VALUE, which no sum over an hstore could be asserted on
    SectorImport si = create(JobStatus.FINISHED, s);
    si.setTaxonCount(100);
    si.setSynonymCount(40);
    si.setUsagesByStatusCount(Map.of(TaxonomicStatus.ACCEPTED, 100, TaxonomicStatus.SYNONYM, 40));
    createJob(session(), si);
    mapper().create(si);
    mapper(SectorMapper.class).updateLastSync(DSID.of(COL, s.getId()), si.getAttempt());

    // an attempt nobody points at must be ignored - the join is on sync_attempt, not on the newest row
    SectorImport stale = create(JobStatus.FINISHED, s);
    stale.setUsagesByStatusCount(Map.of(TaxonomicStatus.ACCEPTED, 999999));
    createJob(session(), stale);
    mapper().create(stale);

    // s2 is never synced at all
    var byKey = mapper().listMetrics(COL, COL).stream()
      .collect(Collectors.toMap(SectorMetrics::getSectorKey, Function.identity()));
    assertEquals(2, byKey.size());

    var m = byKey.get(s.getId());
    assertNotNull(m);
    assertEquals((Integer) si.getAttempt(), m.getAttempt());
    assertEquals(140, m.getUsagesCount());
    assertEquals((Integer) 100, m.getTaxonCount());
    assertEquals((Integer) 40, m.getSynonymCount());
    assertEquals(Sector.Mode.ATTACH, m.getMode());
    assertEquals(s.getSubjectDatasetKey(), m.getSubjectDatasetKey());
    assertEquals(s.getSubject().getName(), m.getSubjectName());
    assertEquals(s.getTarget().getName(), m.getTargetName());

    // a sector without metrics is listed with a null attempt, not dropped - "unknown" must be visible
    var m2 = byKey.get(s2.getId());
    assertNotNull(m2);
    assertNull(m2.getAttempt());
    assertEquals(0, m2.getUsagesCount());

    // now the release: sector rows copied under the release key with the same ids and sync_attempt, exactly
    // as SectorMapper.copyDataset does, while every sector_import row stays under the project key
    final int releaseKey = createRelease();
    try (var st = connection().createStatement()) {
      st.execute("INSERT INTO sector (id, dataset_key, subject_dataset_key, mode, sync_attempt, subject_name, target_name, target_rank, created_by, modified_by)"
        + " SELECT id, " + releaseKey + ", subject_dataset_key, mode, sync_attempt, subject_name, target_name, target_rank, created_by, modified_by"
        + " FROM sector WHERE dataset_key=" + COL);
    }

    var relByKey = mapper().listMetrics(releaseKey, COL).stream()
      .collect(Collectors.toMap(SectorMetrics::getSectorKey, Function.identity()));
    assertEquals(2, relByKey.size());
    var rm = relByKey.get(s.getId());
    assertNotNull(rm);
    assertEquals((Integer) si.getAttempt(), rm.getAttempt());
    assertEquals(140, rm.getUsagesCount());
    assertEquals((Integer) 100, rm.getTaxonCount());
    assertEquals(s.getSubject().getName(), rm.getSubjectName());
    assertNull(relByKey.get(s2.getId()).getAttempt());

    // and the project key really is what resolves the metrics - reading them under the release key finds none
    for (var none : mapper().listMetrics(releaseKey, releaseKey)) {
      assertNull(none.getAttempt());
      assertEquals(0, none.getUsagesCount());
    }
  }

  private int createRelease() {
    var d = DatasetMapperTest.create();
    d.setOrigin(DatasetOrigin.RELEASE);
    d.setSourceKey(COL);
    d.setAttempt(1);
    d.setPrivat(false);
    mapper(DatasetMapper.class).create(d);
    return d.getKey();
  }

  @Test
  public void counts() throws Exception {
    assertEquals((Integer) 0, mapper().countBareName(DATASET11.getKey(), 1));
    assertEquals((Integer) 0, mapper().countDistribution(DATASET11.getKey(), 1));
    assertEquals((Integer) 0, mapper().countMedia(DATASET11.getKey(), 1));
    assertEquals((Integer) 0, mapper().countName(DATASET11.getKey(), 1));
    assertEquals((Integer) 0, mapper().countNameMatches(DATASET11.getKey(), 1));
    assertEquals((Integer) 0, mapper().countReference(DATASET11.getKey(), 1));
    assertEquals((Integer) 0, mapper().countSynonym(DATASET11.getKey(), 1));
    assertEquals((Integer) 0, mapper().countTaxon(DATASET11.getKey(), 1));
    assertEquals((Integer) 0, mapper().countTreatment(DATASET11.getKey(), 1));
    assertEquals((Integer) 0, mapper().countTypeMaterial(DATASET11.getKey(), 1));
    assertEquals((Integer) 0, mapper().countVernacular(DATASET11.getKey(), 1));
  }

  @Test
  public void countByMaps() throws Exception {
    assertEquals(0, mapper().countDistributionsByGazetteer(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countExtinctTaxaByRank(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countIssues(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countMediaByType(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countNameRelationsByType(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countUsagesByOrigin(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countNamesByRank(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countNamesByStatus(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countNamesByType(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countSpeciesInteractionsByType(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countSynonymsByRank(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countTaxaByRank(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countTaxonConceptRelationsByType(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countTypeMaterialByStatus(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countUsagesByStatus(DATASET11.getKey(), 1).size());
    assertEquals(0, mapper().countVernacularsByLanguage(DATASET11.getKey(), 1).size());
  }

  /**
   * A merge sector adds vernacular names and other records onto usages owned by another sector, or by none at all.
   * Those records carry the merge sector's key and must be counted for it, not for the owner of the usage.
   */
  @Test
  public void countsForeignUsage() throws Exception {
    // a project usage no sector owns
    var t = newTaxon(COL);
    mapper(NameMapper.class).create(t.getName());
    mapper(TaxonMapper.class).create(t);

    var vn = setUserDate(newVernacularName("Aalbes", "nld"));
    vn.setDatasetKey(COL);
    vn.setSectorKey(s.getId());
    mapper(VernacularNameMapper.class).create(vn, t.getId());

    var d = setUserDate(new Distribution());
    d.copyArea(new GenericArea("Europe"));
    d.setDatasetKey(COL);
    d.setSectorKey(s.getId());
    mapper(DistributionMapper.class).create(d, t.getId());

    var m = setUserDate(new Media());
    m.setType(MediaType.IMAGE);
    m.setDatasetKey(COL);
    m.setSectorKey(s.getId());
    mapper(MediaMapper.class).create(m, t.getId());

    var nr = setUserDate(new NameRelation());
    nr.setType(NomRelType.SPELLING_CORRECTION);
    nr.setDatasetKey(COL);
    nr.setSectorKey(s.getId());
    nr.setNameId(t.getName().getId());
    mapper(NameRelationMapper.class).create(nr);

    assertEquals((Integer) 1, mapper().countVernacular(COL, s.getId()));
    assertEquals(1, mapper().countVernacularsByLanguage(COL, s.getId()).size());
    assertEquals((Integer) 1, mapper().countDistribution(COL, s.getId()));
    assertEquals(1, mapper().countDistributionsByGazetteer(COL, s.getId()).size());
    assertEquals((Integer) 1, mapper().countMedia(COL, s.getId()));
    assertEquals(1, mapper().countMediaByType(COL, s.getId()).size());
    assertEquals(1, mapper().countNameRelationsByType(COL, s.getId()).size());
    // and nothing is attributed to another sector
    assertEquals((Integer) 0, mapper().countVernacular(COL, s2.getId()));
    assertEquals((Integer) 0, mapper().countMedia(COL, s2.getId()));
  }

  @Test
  public void attemptsAndBatchDelete() throws Exception {
    // sector ids for COL are recycled to the same small numbers by every test in this class (their per-dataset
    // sequence gets dropped and reset on each @Rule teardown/setup), while sector_import itself is never truncated
    // between tests. roundtrip() commits one row at (COL, s.id, attempt=1), which otherwise collides with the
    // first insert below whenever JUnit happens to run this test after it.
    mapper().deleteByDataset(COL);

    final int attemptA = 10;
    final int attemptB = 20;

    // Both sectors get a row at attempt A and a row at attempt B. The delete batch is the crossed
    // pair (s, A) and (s2, B), so (s, B) and (s2, A) must survive. This is the only shape that can
    // tell a true row-value tuple match "(sector_key, attempt) IN ((?,?),(?,?))" apart from a buggy
    // independent-filter "sector_key IN (...) AND attempt IN (...)": the buggy form collapses to
    // sector_key IN (s, s2) AND attempt IN (A, B), a cross product that also matches (s, B) and
    // (s2, A) even though neither pair is in the batch.
    SectorImport siSA = create(JobStatus.FINISHED, s);
    siSA.setAttempt(attemptA);
    mapper().create(siSA);
    SectorImport siSB = create(JobStatus.FINISHED, s);
    siSB.setAttempt(attemptB);
    mapper().create(siSB);
    SectorImport si2A = create(JobStatus.FINISHED, s2);
    si2A.setAttempt(attemptA);
    mapper().create(si2A);
    SectorImport si2B = create(JobStatus.FINISHED, s2);
    si2B.setAttempt(attemptB);
    mapper().create(si2B);
    commit();

    List<SectorImportMapper.AttemptInfo> all = mapper().listAttempts(COL, null, null, 1000);
    assertEquals(4, all.size());
    // the projection must carry what the retention rule needs
    for (var a : all) {
      assertNotNull(a.getStarted());
      assertTrue(a.getSectorKey() == s.getId() || a.getSectorKey() == s2.getId());
    }

    // delete batch = [(s, A), (s2, B)] - deliberately crossed with (s, B) and (s2, A)
    var doomed = all.stream()
        .filter(a -> (a.getSectorKey() == s.getId() && a.getAttempt() == attemptA)
            || (a.getSectorKey() == s2.getId() && a.getAttempt() == attemptB))
        .toList();
    assertEquals(2, doomed.size());
    // deleteAttempts now takes two parallel int[] arrays instead of the AttemptInfo list - built here in
    // the same order as `doomed`, so index i of each array still reconstructs exactly the same crossed
    // pair as doomed.get(i); the fixture and its assertions below are otherwise unchanged.
    int[] doomedSectorKeys = doomed.stream().mapToInt(SectorImportMapper.AttemptInfo::getSectorKey).toArray();
    int[] doomedAttempts = doomed.stream().mapToInt(SectorImportMapper.AttemptInfo::getAttempt).toArray();
    assertEquals(2, mapper().deleteAttempts(COL, doomedSectorKeys, doomedAttempts));
    commit();

    List<SectorImportMapper.AttemptInfo> left = mapper().listAttempts(COL, null, null, 1000);
    assertEquals(2, left.size());
    assertTrue(left.stream().anyMatch(a -> a.getSectorKey() == s.getId() && a.getAttempt() == attemptB));
    assertTrue(left.stream().anyMatch(a -> a.getSectorKey() == s2.getId() && a.getAttempt() == attemptA));

    // (s, B) and (s2, A) survive
    assertNotNull(mapper().get(siSB.getSectorDSID(), attemptB));
    assertNotNull(mapper().get(si2A.getSectorDSID(), attemptA));
    // (s, A) and (s2, B) are gone
    assertNull(mapper().get(siSA.getSectorDSID(), attemptA));
    assertNull(mapper().get(si2B.getSectorDSID(), attemptB));
  }

  /**
   * deleteAttempts must never remove a row the project's sector currently pins, even when the caller
   * explicitly asks for it - the retention job's in-memory pinned set is a snapshot and a sector sync
   * can commit a new pin mid-scan.
   */
  @Test
  public void deleteAttemptsRefusesPinnedRow() throws Exception {
    mapper().deleteByDataset(COL);

    // one sector import, then pin exactly that attempt on the project's sector row
    SectorImport pinned = create(JobStatus.FINISHED, s);
    mapper().create(pinned);
    commit();

    mapper(SectorMapper.class).updateLastSync(DSID.of(COL, s.getId()), pinned.getAttempt());
    // the fixture is only meaningful if the pin actually persisted
    assertEquals((Integer) pinned.getAttempt(), mapper(SectorMapper.class).get(DSID.of(COL, s.getId())).getSyncAttempt());

    // deleteAttempts is asked to delete the pinned attempt anyway - the guard must refuse
    assertEquals(0, mapper().deleteAttempts(COL, new int[]{s.getId()}, new int[]{pinned.getAttempt()}));
    commit();
    assertNotNull(mapper().get(DSID.of(COL, s.getId()), pinned.getAttempt()));

    // contrast: a second, unpinned attempt on the same sector is deleted normally, so a guard that
    // always returns 0 (e.g. from a malformed array) cannot pass this test
    SectorImport unpinned = create(JobStatus.FINISHED, s);
    mapper().create(unpinned);
    commit();

    assertEquals(1, mapper().deleteAttempts(COL, new int[]{s.getId()}, new int[]{unpinned.getAttempt()}));
    commit();
    assertNull(mapper().get(DSID.of(COL, s.getId()), unpinned.getAttempt()));
  }

  @Test
  public void deleteAttemptsEmptyList() throws Exception {
    mapper().deleteByDataset(COL);

    SectorImport si1 = create(JobStatus.FINISHED, s);
    mapper().create(si1);
    commit();

    // must delete nothing and must not throw - an empty IN() list is a Postgres syntax error
    assertEquals(0, mapper().deleteAttempts(COL, new int[0], new int[0]));
    commit();

    List<SectorImportMapper.AttemptInfo> left = mapper().listAttempts(COL, null, null, 1000);
    assertEquals(1, left.size());
  }
}