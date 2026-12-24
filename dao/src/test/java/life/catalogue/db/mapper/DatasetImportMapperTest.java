package life.catalogue.db.mapper;

import life.catalogue.api.model.DatasetImport;
import life.catalogue.api.model.JobInfo;
import life.catalogue.api.model.ImportMetrics;
import life.catalogue.api.model.Page;
import life.catalogue.api.model.User;
import life.catalogue.api.search.JobSearchRequest;
import life.catalogue.api.vocab.*;
import life.catalogue.api.vocab.area.Gazetteer;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.common.text.StringUtils;
import life.catalogue.db.type2.StringCount;

import org.gbif.dwc.terms.AcefTerm;
import org.gbif.dwc.terms.Term;
import org.gbif.dwc.terms.UnknownTerm;
import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.net.URI;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;

import org.junit.Test;

import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Maps;

import static life.catalogue.api.TestEntityGenerator.DATASET11;
import static life.catalogue.api.TestEntityGenerator.DATASET12;
import static org.junit.Assert.*;


/**
 *
 */
public class DatasetImportMapperTest extends MapperTestBase<DatasetImportMapper> {
  private static Random rnd = new Random();
  
  public DatasetImportMapperTest() {
    super(DatasetImportMapper.class);
  }

  static void fill(ImportMetrics m, JobStatus status) {
    m.setDatasetKey(DATASET11.getKey());
    m.setCreatedBy(Users.TESTER);
    m.setJobKey(UUID.randomUUID());
    m.setJob(DatasetImportMapperTest.class.getSimpleName());
    m.setError("no error");
    m.setStatus(status);
    m.setStarted(LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS));
    m.setFinished(LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS));
    m.setAppliedDecisionCount(83);
    m.setBareNameCount(13);
    m.setDistributionCount(12345);
    m.setMediaCount(936);
    m.setNameCount(65432);
    m.setNameMatchesCount(54321);
    m.setReferenceCount(9781);
    m.setSynonymCount(137);
    m.setTaxonCount(5748329);
    m.setTaxonPropertyCount(87);
    m.setTreatmentCount(432);
    m.setTypeMaterialCount(432);
    m.setVernacularCount(432);
    m.setDistributionsByGazetteerCount(mockCount(Gazetteer.class));
    m.setExtinctTaxaByRankCount(mockCount(Rank.class));
    m.setIgnoredByReasonCount(mockCount(IgnoreReason.class));
    m.setIssuesCount(mockCount(Issue.class));
    m.setMediaByTypeCount(mockCount(MediaType.class));
    m.setMergedSynonymsByRankCount(mockCount(Rank.class));
    m.setMergedTaxaByRankCount(mockCount(Rank.class));
    m.setNameRelationsByTypeCount(mockCount(NomRelType.class));
    m.setNamesByCodeCount(mockCount(NomCode.class));
    m.setNamesByRankCount(mockCount(Rank.class));
    m.setNamesByStatusCount(mockCount(NomStatus.class));
    m.setNamesByTypeCount(mockCount(NameType.class));
    m.setSecondarySourceByInfoCount(mockCount(InfoGroup.class));
    m.setSpeciesInteractionsByTypeCount(mockCount(SpeciesInteractionType.class));
    m.setSynonymsByRankCount(mockCount(Rank.class));
    m.setTaxaByRankCount(mockCount(Rank.class));
    m.setTaxonConceptRelationsByTypeCount(mockCount(TaxonConceptRelType.class));
    m.setTypeMaterialByStatusCount(mockCount(TypeStatus.class));
    m.setUsagesByOriginCount(mockCount(Origin.class));
    m.setUsagesByStatusCount(mockCount(TaxonomicStatus.class));
    m.setVernacularsByLanguageCount(mockCount());
  }

  private DatasetImport create(JobStatus status) throws Exception {
    DatasetImport d = new DatasetImport();
    fill(d, status);
    d.setFormat(DataFormat.COLDP);
    d.setOrigin(DatasetOrigin.EXTERNAL);
    d.setDownloadUri(URI.create("http://rs.gbif.org/datasets/nub.zip"));
    d.setDownload(LocalDateTime.now().truncatedTo(ChronoUnit.MILLIS));
    d.setVerbatimCount(5748923);
    d.setMaxClassificationDepth(31);
    Map<Term, Integer> vcnt = new HashMap<>();
    vcnt.put(AcefTerm.AcceptedSpecies, 10);
    d.setVerbatimByTermCount(vcnt);
    Map<Term, Integer> terms = new HashMap<>();
    terms.put(AcefTerm.SpeciesEpithet, 10);
    terms.put(AcefTerm.Genus, 10);
    terms.put(AcefTerm.AcceptedTaxonID, 10);
    terms.put(AcefTerm.SubGenusName, 7);
    for (Term rt : d.getVerbatimByTermCount().keySet()) {
      d.getVerbatimByRowTypeCount().put(rt, terms);
    }
    return d;
  }
  
  private DatasetImport create() throws Exception {
    return create(JobStatus.RUNNING);
  }

  /**
   * Persists the import and a matching job record so status, step, job and error can be joined.
   */
  private DatasetImport createBoth(JobStatus status) throws Exception {
    DatasetImport d = create(status);
    createJob(session(), d);
    mapper().create(d);
    return d;
  }
  
  private static Map<String, Integer> mockCount() {
    Map<String, Integer> cnt = Maps.newHashMap();
    for (String x = "abc"; !x.equalsIgnoreCase("aca"); x=StringUtils.increase(x)) {
      cnt.put(x, rnd.nextInt(Integer.MAX_VALUE));
    }
    return cnt;
  }
  
  private static <T extends Enum> Map<T, Integer> mockCount(Class<T> clazz) {
    Map<T, Integer> cnt = Maps.newHashMap();
    for (T val : clazz.getEnumConstants()) {
      cnt.put(val, rnd.nextInt(Integer.MAX_VALUE));
    }
    return cnt;
  }
  
  @Test
  public void roundtrip() throws Exception {
    DatasetImport d1 = createBoth(JobStatus.RUNNING);
    commit();
    assertEquals(1, d1.getAttempt());

    DatasetImport d2 = mapper().get(d1.getDatasetKey(), d1.getAttempt());

    if (!d1.equals(d2)) {
      d1.setVerbatimByRowTypeCount(null);
      d2.setVerbatimByRowTypeCount(null);
    }
    //printDiff(d1, d2);
    assertEquals(d1, d2);

    // status, step and error now live on the job record
    d1.setStatus(JobStatus.FINISHED);
    d1.setError("no error at all");
    updateJob(d1);
    mapper().update(d1);
    assertNotEquals(d1, d2);

    d2 = mapper().get(d1.getDatasetKey(), d1.getAttempt());
    assertEquals(d1, d2);
    commit();
  }

  /**
   * The finish time of an attempt is the Last-Modified date of its source archive, null while the import still runs.
   */
  @Test
  public void finished() throws Exception {
    DatasetImport done = createBoth(JobStatus.FINISHED);
    DatasetImport running = create(JobStatus.RUNNING);
    running.setFinished(null);
    createJob(session(), running);
    mapper().create(running);
    commit();

    assertEquals(done.getFinished(), mapper().finished(done.getDatasetKey(), done.getAttempt()));
    assertNull(mapper().finished(running.getDatasetKey(), running.getAttempt()));
    assertNull(mapper().finished(done.getDatasetKey(), 999));
  }

  /**
   * A release writes its import metrics against the project and the release dataset carries the same attempt.
   * Project duplications write project metrics too, but produce no release.
   */
  @Test
  public void releaseKey() throws Exception {
    DatasetImport rel = createBoth(JobStatus.FINISHED);
    int releaseKey = createDataset(DatasetOrigin.RELEASE, rel.getDatasetKey(), rel.getAttempt());
    DatasetImport dup = createBoth(JobStatus.FINISHED);
    createDataset(DatasetOrigin.PROJECT, dup.getDatasetKey(), dup.getAttempt());
    DatasetImport failed = createBoth(JobStatus.FAILED);
    commit();

    assertEquals(releaseKey, (int) mapper().get(rel.getDatasetKey(), rel.getAttempt()).getReleaseKey());
    assertNull(mapper().get(dup.getDatasetKey(), dup.getAttempt()).getReleaseKey());
    assertNull(mapper().get(failed.getDatasetKey(), failed.getAttempt()).getReleaseKey());

    var req = new JobSearchRequest();
    req.setDatasetKey(rel.getDatasetKey());
    var imports = mapper().list(req, new Page());
    assertEquals(3, imports.size());
    for (var di : imports) {
      assertEquals(di.getAttempt() == rel.getAttempt() ? (Integer) releaseKey : null, di.getReleaseKey());
    }
  }

  private int createDataset(DatasetOrigin origin, int sourceKey, int attempt) {
    var d = DatasetMapperTest.create();
    d.setOrigin(origin);
    d.setSourceKey(sourceKey);
    var dm = mapper(DatasetMapper.class);
    dm.create(d);
    dm.updateLastImport(d.getKey(), attempt, null);
    return d.getKey();
  }

  /**
   * Mirrors the generic job fields of the metrics into its existing job record.
   */
  private void updateJob(ImportMetrics m) {
    var jm = mapper(JobMapper.class);
    var j = jm.get(m.getJobKey());
    j.setStatus(m.getStatus());
    j.setStep(m.getStep());
    j.setError(m.getError());
    jm.update(j);
  }
  
  /**
   * The format filter of the generic job search reaches an imports source archive format
   * through the dataset_import satellite table.
   */
  @Test
  public void searchJobsByFormat() throws Exception {
    createBoth(JobStatus.FINISHED); // COLDP
    var dwca = create(JobStatus.FINISHED);
    dwca.setFormat(DataFormat.DWCA);
    createJob(session(), dwca);
    mapper().create(dwca);
    commit();

    JobMapper jm = session().getMapper(JobMapper.class);
    var req = new JobSearchRequest();
    assertEquals(2, jm.count(req, User.ADMIN_MAGIC_KEY));

    req.setFormat(DataFormat.COLDP);
    assertEquals(1, jm.count(req, User.ADMIN_MAGIC_KEY));

    req.setFormat(DataFormat.DWCA);
    var res = jm.search(req, User.ADMIN_MAGIC_KEY, new Page());
    assertEquals(1, res.size());
    assertEquals(dwca.getJobKey(), res.get(0).getKey());

    req.setFormat(DataFormat.ACEF);
    assertEquals(0, jm.count(req, User.ADMIN_MAGIC_KEY));
  }

  private DatasetImport createWithoutFormat(String md5) throws Exception {
    var di = create(JobStatus.FINISHED);
    di.setFormat(null);
    di.setMd5(md5);
    createJob(session(), di);
    mapper().create(di);
    return di;
  }

  @Test
  public void hasStartedBetween() throws Exception {
    var a = createWithoutFormat("aaa");
    var b = createWithoutFormat(null); // never got its archive
    var c = createWithoutFormat("ccc");
    var d = createWithoutFormat(null);
    commit();

    final int key = DATASET11.getKey();
    assertFalse(mapper().hasStartedBetween(key, a.getAttempt(), b.getAttempt()));
    assertFalse(mapper().hasStartedBetween(key, a.getAttempt(), c.getAttempt()));
    assertTrue(mapper().hasStartedBetween(key, a.getAttempt(), d.getAttempt()));
    assertFalse(mapper().hasStartedBetween(key, c.getAttempt(), d.getAttempt() + 1));
    assertFalse(mapper().hasStartedBetween(key + 1, a.getAttempt(), d.getAttempt()));
  }

  /**
   * Imports of datasets with a configured data format used to record none, the backfill finds and fills them.
   */
  @Test
  public void missingFormat() throws Exception {
    var dm = mapper(DatasetMapper.class);
    var settings = Optional.ofNullable(dm.getSettings(DATASET11.getKey())).orElseGet(life.catalogue.api.model.DatasetSettings::new);
    settings.put(Setting.DATA_FORMAT, DataFormat.TEXT_TREE);
    dm.updateSettings(DATASET11.getKey(), settings, Users.TESTER);

    var coldp = createBoth(JobStatus.FINISHED); // COLDP
    var a = createWithoutFormat("aaa");
    var b = createWithoutFormat("bbb");
    var b2 = createWithoutFormat("bbb");
    var c = createWithoutFormat(null);
    commit();

    var missing = mapper().listMissingFormat();
    assertEquals(List.of(a.getAttempt(), b.getAttempt(), b2.getAttempt(), c.getAttempt()),
      missing.stream().map(DatasetImportMapper.MissingFormat::getAttempt).toList());
    assertEquals(DATASET11.getKey(), (Integer) missing.get(0).getDatasetKey());
    assertEquals("text tree", missing.get(0).getSetting());

    assertEquals(1, mapper().updateFormat(DATASET11.getKey(), b.getAttempt(), DataFormat.DWCA));
    // never overwrites a recorded format
    assertEquals(0, mapper().updateFormat(DATASET11.getKey(), coldp.getAttempt(), DataFormat.DWCA));
    assertEquals(DataFormat.COLDP, mapper().get(DATASET11.getKey(), coldp.getAttempt()).getFormat());

    // b2 has the same source files as b
    assertEquals(1, mapper().updateFormatFromSameSource());
    commit();
    assertEquals(DataFormat.DWCA, mapper().get(DATASET11.getKey(), b2.getAttempt()).getFormat());
    assertEquals(List.of(a.getAttempt(), c.getAttempt()),
      mapper().listMissingFormat().stream().map(DatasetImportMapper.MissingFormat::getAttempt).toList());
  }

  /**
   * An import that found its source unchanged deletes its own dataset_import row again, so an IMPORT
   * lane job that finished without leaving one is exactly that. The step is deliberately not what
   * identifies them: it has rendered the same outcome as 'unchanged', 'downloading' and null over time.
   */
  @Test
  public void searchJobsByUnchanged() throws Exception {
    // a real import keeps the metrics row it wrote
    var real = create(JobStatus.FINISHED);
    createImportJob(real.getJobKey(), null);
    mapper().create(real);

    // two no-ops, under both renderings the step ever had for them
    var current = createImportJob(UUID.randomUUID(), "unchanged");
    var legacy = createImportJob(UUID.randomUUID(), "downloading");
    commit();

    JobMapper jm = session().getMapper(JobMapper.class);
    var req = new JobSearchRequest();
    req.setLane(Set.of(JobLane.IMPORT));
    // unset by default, so nothing is hidden
    assertEquals(3, jm.count(req, User.ADMIN_MAGIC_KEY));

    req.setUnchanged(true);
    assertEquals(2, jm.count(req, User.ADMIN_MAGIC_KEY));
    assertEquals(Set.of(current, legacy),
      jm.search(req, User.ADMIN_MAGIC_KEY, new Page()).stream().map(JobInfo::getKey).collect(Collectors.toSet()));

    req.setUnchanged(false);
    var imports = jm.search(req, User.ADMIN_MAGIC_KEY, new Page());
    assertEquals(1, imports.size());
    assertEquals(real.getJobKey(), imports.get(0).getKey());
  }

  /**
   * A job row as ImportJob writes it, i.e. in the IMPORT lane. MapperTestBase.createJob cannot serve
   * here: it puts dataset imports in the DEFAULT lane and the lane is not updatable afterwards.
   */
  private UUID createImportJob(UUID key, String step) {
    JobInfo j = new JobInfo();
    j.setKey(key);
    j.setJob("ImportJob");
    j.setLane(JobLane.IMPORT);
    j.setStatus(JobStatus.FINISHED);
    j.setStep(step);
    j.setPriority(JobPriority.MEDIUM);
    j.setDatasetKey(DATASET11.getKey());
    j.setCreatedBy(Users.TESTER);
    j.setCreated(LocalDateTime.now());
    j.setStarted(LocalDateTime.now());
    j.setFinished(LocalDateTime.now());
    session().getMapper(JobMapper.class).create(j);
    return key;
  }

  /**
   * JobCleanup must never remove a job record some import metrics point at - the metrics read their
   * status, step, job class and error from it.
   */
  @Test
  public void jobCleanupKeepsImportJobs() throws Exception {
    var di = createBoth(JobStatus.FINISHED);
    JobMapper jm = session().getMapper(JobMapper.class);
    // created is deliberately not updatable, so re-insert the record under the same key to age it
    var j = jm.get(di.getJobKey());
    jm.delete(j.getKey());
    j.setCreated(LocalDateTime.now().minusYears(5).truncatedTo(ChronoUnit.MILLIS));
    jm.create(j);
    commit();

    // ancient, finished and outside any per class floor - only the dataset_import row protects it
    assertTrue(jm.deleteOld(1, Map.of(), 0, 100).isEmpty());
    commit();
    assertNotNull(jm.get(di.getJobKey()));
  }

  @Test
  public void lastSuccessful() throws Exception {
    JobSearchRequest req = new JobSearchRequest();
    req.setStatus(ImmutableSet.of(JobStatus.FINISHED));
    Page page = new Page();

    DatasetImport d = createBoth(JobStatus.RUNNING);
    req.setDatasetKey(d.getDatasetKey());
    assertTrue(mapper().list(req, page).isEmpty());

    d.setStatus(JobStatus.FAILED);
    d.setError("damn error");
    updateJob(d);
    assertTrue(mapper().list(req, page).isEmpty());

    d = createBoth(JobStatus.RUNNING);
    req.setDatasetKey(d.getDatasetKey());
    assertTrue(mapper().list(req, page).isEmpty());

    d.setStatus(JobStatus.FINISHED);
    updateJob(d);
    assertFalse(mapper().list(req, page).isEmpty());

    d = createBoth(JobStatus.CANCELED);
    req.setDatasetKey(d.getDatasetKey());
    assertFalse(mapper().list(req, page).isEmpty());
    commit();
  }


  /**
   * GET /importer/{key} used last(), GET /dataset/{key}/import uses list() with limit 1, and the former
   * was dropped as a duplicate of the latter. Neither filters by status, so a failed newest attempt is
   * what both return. The "last successful" notion is current(), which no endpoint exposes.
   */
  @Test
  public void lastMatchesListOfOne() throws Exception {
    DatasetImport ok = createBoth(JobStatus.FINISHED);
    final int datasetKey = ok.getDatasetKey();
    mapper(DatasetMapper.class).updateLastImport(datasetKey, ok.getAttempt(), null);

    DatasetImport failed = create(JobStatus.FAILED);
    failed.setError("damn error");
    createJob(session(), failed);
    mapper().create(failed);
    commit();

    JobSearchRequest req = new JobSearchRequest();
    req.setDatasetKey(datasetKey);
    var listed = mapper().list(req, new Page(0, 1));

    // both return the failed attempt, so the two endpoints agreed
    assertEquals(failed.getAttempt(), mapper().last(datasetKey).getAttempt());
    assertEquals(1, listed.size());
    assertEquals(failed.getAttempt(), listed.get(0).getAttempt());

    // while the dataset still points at the last one that worked
    assertEquals(ok.getAttempt(), mapper().current(datasetKey).getAttempt());
  }

  /**
   * GET /dataset/{key}/import pages through the attempts with an offset instead of an ever growing limit.
   * See https://github.com/CatalogueOfLife/backend/issues/1647
   */
  @Test
  public void pageByOffset() throws Exception {
    final int datasetKey = createBoth(JobStatus.FINISHED).getDatasetKey();
    createBoth(JobStatus.FAILED);
    createBoth(JobStatus.FINISHED);
    commit();

    JobSearchRequest req = new JobSearchRequest();
    req.setDatasetKey(datasetKey);
    var all = mapper().list(req, new Page(0, 3));
    assertEquals(3, all.size());

    for (int offset = 0; offset < 3; offset++) {
      var page = mapper().list(req, new Page(offset, 1));
      assertEquals(1, page.size());
      assertEquals(all.get(offset).getAttempt(), page.get(0).getAttempt());
    }
    assertTrue(mapper().count(req) >= 3);
  }

  /**
   * The placement conflict report divides the flagged by the accepted genera of a dataset's latest import.
   * See https://github.com/CatalogueOfLife/backend/issues/1608
   */
  @Test
  public void placementConflicts() throws Exception {
    DatasetImport d = create(JobStatus.FINISHED);
    // the report only lists external datasets, DATASET11 is a project
    d.setDatasetKey(DATASET12.getKey());
    d.setTaxaByRankCount(Map.of(Rank.GENUS, 10, Rank.SPECIES, 100));
    d.setIssuesCount(Map.of(Issue.PLACEMENT_CONFLICT, 3, Issue.MISSING_AUTHORSHIP, 50));
    createJob(session(), d);
    mapper().create(d);
    final int datasetKey = d.getDatasetKey();
    var dm = mapper(DatasetMapper.class);
    // not the latest import of the dataset yet
    assertTrue(dm.listPlacementConflicts(0.1, 1, null, new Page()).isEmpty());

    dm.updateLastImport(datasetKey, d.getAttempt(), null);
    commit();
    var list = dm.listPlacementConflicts(0.1, 1, null, new Page());
    assertEquals(1, list.size());
    assertEquals(1, dm.countPlacementConflicts(0.1, 1, null));
    // unpaged, as used by the CSV download
    assertEquals(1, dm.listPlacementConflicts(0.1, 1, null, null).size());
    var pc = list.get(0);
    assertEquals(datasetKey, (int) pc.getDatasetKey());
    assertEquals(d.getAttempt(), (int) pc.getAttempt());
    assertEquals(10, pc.getGenera());
    assertEquals(3, pc.getConflicts());
    assertEquals(0.3, pc.getRatio(), 0.0001);
    assertEquals(DatasetType.OTHER, pc.getType());
    assertEquals(1, dm.listPlacementConflicts(0.3, 1, DatasetType.OTHER, new Page()).size());
    assertTrue(dm.listPlacementConflicts(0.3, 1, DatasetType.ARTICLE, new Page()).isEmpty());
    assertTrue(dm.listPlacementConflicts(0.31, 1, null, new Page()).isEmpty());
    assertEquals(0, dm.countPlacementConflicts(0.31, 1, null));
    // at least that many conflicting genera
    assertEquals(1, dm.countPlacementConflicts(0.1, 3, null));
    assertTrue(dm.listPlacementConflicts(0.1, 4, null, new Page()).isEmpty());
    assertEquals(0, dm.countPlacementConflicts(0.1, 4, null));

    // a placement check job recounts the issues of that very import
    mapper().updateIssuesCount(datasetKey, d.getAttempt(), Map.of(Issue.PLACEMENT_CONFLICT, 6));
    commit();
    assertEquals(0.6, dm.listPlacementConflicts(0.5, 1, null, new Page()).get(0).getRatio(), 0.0001);
    assertEquals(Map.of(Issue.PLACEMENT_CONFLICT, 6), mapper().get(datasetKey, d.getAttempt()).getIssuesCount());

    // and without conflicts the dataset drops off the report
    mapper().updateIssuesCount(datasetKey, d.getAttempt(), Map.of());
    commit();
    assertTrue(dm.listPlacementConflicts(0, 1, null, new Page()).isEmpty());
  }

  @Test
  public void current() throws Exception {
    DatasetImport d1 = createBoth(JobStatus.RUNNING);
    final int datasetKey = d1.getDatasetKey();

    // nothing on dataset yet
    assertNull(mapper().current(datasetKey));

    DatasetImport d2 = create(JobStatus.FAILED);
    d2.setError("damn error");
    createJob(session(), d2);
    mapper().create(d2);
    assertNull(mapper().current(datasetKey));

    mapper(DatasetMapper.class).updateLastImport(datasetKey, d1.getAttempt(), null);
    var curr = mapper().current(datasetKey);
    assertNotNull(curr);
    assertEquals(d1.getAttempt(), curr.getAttempt());
  }

  @Test
  public void listCount() throws Exception {
    createBoth(JobStatus.FAILED);
    createBoth(JobStatus.FINISHED);
    createBoth(JobStatus.RUNNING);
    createBoth(JobStatus.FINISHED);
    createBoth(JobStatus.CANCELED);
    createBoth(JobStatus.WAITING);
    createBoth(JobStatus.FINISHED);

    JobSearchRequest req = new JobSearchRequest();
    assertEquals(7, mapper().count(null));
    assertEquals(7, mapper().count(req));
    req.setStatus(Set.of(JobStatus.FAILED));
    assertEquals(1, mapper().count(req));
    req.setStatus(Set.of(JobStatus.FINISHED));
    assertEquals(3, mapper().count(req));
    req.setStatus(Set.of(JobStatus.RUNNING, JobStatus.WAITING));
    assertEquals(2, mapper().count(req));
    req.setDatasetKey(null);
    req.setStatus(Set.of(JobStatus.RUNNING, JobStatus.WAITING));
    assertEquals(2, mapper().list(req, new Page()).size());
  }
  
  @Test
  public void counts() throws Exception {
    assertEquals((Integer) 1, mapper().countBareName(DATASET11.getKey()));
    assertEquals((Integer) 5, mapper().countDistribution(DATASET11.getKey()));
    assertEquals((Integer) 0, mapper().countMedia(DATASET11.getKey()));
    assertEquals((Integer) 5, mapper().countName(DATASET11.getKey()));
    assertEquals((Integer) 5, mapper().countNameMatches(DATASET11.getKey()));
    assertEquals((Integer) 3, mapper().countReference(DATASET11.getKey()));
    assertEquals((Integer) 2, mapper().countSynonym(DATASET11.getKey()));
    assertEquals((Integer) 2, mapper().countTaxon(DATASET11.getKey()));
    assertEquals((Integer) 0, mapper().countTreatment(DATASET11.getKey()));
    assertEquals((Integer) 0, mapper().countTypeMaterial(DATASET11.getKey()));
    assertEquals((Integer) 3, mapper().countVernacular(DATASET11.getKey()));
    assertEquals((Integer) 5, mapper().countVerbatim(DATASET11.getKey()));
  }

  @Test
  public void countByMaps() throws Exception {
    assertEquals(3, mapper().countDistributionsByGazetteer(DATASET11.getKey()).size());
    assertEquals(1, mapper().countExtinctTaxaByRank(DATASET11.getKey()).size());
    assertEquals(6, mapper().countIssues(DATASET11.getKey()).size());
    assertEquals(0, mapper().countMediaByType(DATASET11.getKey()).size());
    assertEquals(1, mapper().countNameRelationsByType(DATASET11.getKey()).size());
    assertEquals(1, mapper().countNamesByCode(DATASET11.getKey()).size());
    assertEquals(1, mapper().countNamesByRank(DATASET11.getKey()).size());
    assertEquals(1, mapper().countNamesByStatus(DATASET11.getKey()).size());
    assertEquals(1, mapper().countNamesByType(DATASET11.getKey()).size());
    assertEquals(0, mapper().countSpeciesInteractionsByType(DATASET11.getKey()).size());
    assertEquals(1, mapper().countSynonymsByRank(DATASET11.getKey()).size());
    assertEquals(1, mapper().countTaxaByRank(DATASET11.getKey()).size());
    assertEquals(0, mapper().countTaxonConceptRelationsByType(DATASET11.getKey()).size());
    assertEquals(0, mapper().countTypeMaterialByStatus(DATASET11.getKey()).size());
    assertEquals(1, mapper().countUsagesByOrigin(DATASET11.getKey()).size());
    assertEquals(2, mapper().countUsagesByStatus(DATASET11.getKey()).size());
    assertEquals(3, mapper().countVernacularsByLanguage(DATASET11.getKey()).size());
  }

  @Test
  public void countVerbatimTerms() throws Exception {
    assertEquals(0, mapper().countVerbatimTerms(DATASET11.getKey(), ColdpTerm.scientificName).size());
    assertEquals(0, mapper().countVerbatimTerms(DATASET11.getKey(), UnknownTerm.build("scientificName", false)).size());
  }

  @Test
  public void deleteByDataset() throws Exception {
    mapper().deleteByDataset(Datasets.COL);
  }

  @Test
  public void countMaps() throws Exception {
    Set<StringCount> expected = new HashSet<>();
    expected.add(new StringCount(Issue.ESCAPED_CHARACTERS, 1));
    expected.add(new StringCount(Issue.REFERENCE_ID_INVALID, 2));
    expected.add(new StringCount(Issue.ID_NOT_UNIQUE, 1));
    expected.add(new StringCount(Issue.URL_INVALID, 1));
    expected.add(new StringCount(Issue.INCONSISTENT_AUTHORSHIP, 1));
    expected.add(new StringCount(Issue.UNUSUAL_NAME_CHARACTERS, 1));
    assertCounts(expected, mapper().countIssues(DATASET11.getKey()));
  
    expected.clear();
    expected.add(new StringCount(Rank.SPECIES.name(), 5));
    assertCounts(expected, mapper().countNamesByRank(DATASET11.getKey()));
    
    expected.clear();
    expected.add(new StringCount(Rank.SPECIES.name(), 2));
    assertCounts(expected, mapper().countTaxaByRank(DATASET11.getKey()));
    
    expected.clear();
    expected.add(new StringCount(Origin.SOURCE, 4));
    assertCounts(expected, mapper().countUsagesByOrigin(DATASET11.getKey()));
    
    expected.clear();
    expected.add(new StringCount(NameType.SCIENTIFIC, 5));
    assertCounts(expected, mapper().countNamesByType(DATASET11.getKey()));
    
    expected.clear();
    expected.add(new StringCount(Gazetteer.TEXT, 3));
    expected.add(new StringCount(Gazetteer.TDWG, 1));
    expected.add(new StringCount(Gazetteer.ISO, 1));
    assertCounts(expected, mapper().countDistributionsByGazetteer(DATASET11.getKey()));
    
    expected.clear();
    expected.add(new StringCount("nld", 1));
    expected.add(new StringCount("eng", 1));
    expected.add(new StringCount("deu", 1));
    assertCounts(expected, mapper().countVernacularsByLanguage(DATASET11.getKey()));
    
    expected.clear();
    expected.add(new StringCount(TaxonomicStatus.ACCEPTED, 2));
    expected.add(new StringCount(TaxonomicStatus.SYNONYM, 2));
    assertCounts(expected, mapper().countUsagesByStatus(DATASET11.getKey()));
    
    assertEmpty(mapper().countNamesByStatus(DATASET11.getKey()));
    
    expected.clear();
    expected.add(new StringCount(NomRelType.SPELLING_CORRECTION, 1));
    assertCounts(expected, mapper().countNameRelationsByType(DATASET11.getKey()));
    
    expected.clear();
    expected.add(new StringCount(AcefTerm.AcceptedSpecies.prefixedName(), 3));
    expected.add(new StringCount(AcefTerm.Synonyms.prefixedName(), 2));
    assertCounts(expected, mapper().countVerbatimByType(DATASET11.getKey()));
  }
  
  private static <T> void assertCounts(Set<T> expected, List<T> actual) {
    assertEquals(expected, new HashSet<>(actual));
  }
  
  private static <T> void assertEmpty(List<StringCount> actual) {
    if (actual.isEmpty()) return;
    for (StringCount cnt : actual) {
      assertNull(cnt.getKey());
    }
  }
  
}