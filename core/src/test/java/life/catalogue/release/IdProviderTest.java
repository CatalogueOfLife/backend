package life.catalogue.release;

import life.catalogue.TestConfigs;
import life.catalogue.api.model.DSID;
import life.catalogue.api.model.SimpleNameCached;
import life.catalogue.api.model.SimpleNameWithNidx;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.common.id.IdConverter;
import life.catalogue.config.ReleaseConfig;
import life.catalogue.db.mapper.ArchivedNameUsageMapper;
import life.catalogue.db.mapper.DatasetPartitionMapper;
import life.catalogue.db.mapper.IdMapMapper;
import life.catalogue.junit.PgSetupRule;
import life.catalogue.junit.SqlSessionFactoryRule;
import life.catalogue.junit.TestDataRule;
import life.catalogue.matching.UsageMatcherMemStore;
import life.catalogue.matching.UsageMatcherStore;

import org.gbif.nameparser.api.Rank;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.util.*;

import org.apache.commons.lang3.ArrayUtils;
import org.apache.ibatis.session.SqlSession;
import org.junit.*;
import org.junit.Ignore;
import org.junit.jupiter.api.Disabled;

import static life.catalogue.api.vocab.TaxonomicStatus.*;
import static org.gbif.nameparser.api.Rank.*;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class IdProviderTest {

  @ClassRule
  public final static PgSetupRule pgSetupRule = new PgSetupRule();

  @Rule
  public final TestDataRule dataRule = TestDataRule.draft();
  final int projectKey = dataRule.testData.key;

  ReleaseConfig cfg;
  ProjectReleaseConfig prCfg;
  Map<Integer, List<ArchivedNameUsageMapper.ArchivedSimpleName>> prevIdsByAttempt = new TreeMap<>();
  // attempts not listed are base releases
  Map<Integer, DatasetOrigin> originByAttempt = new HashMap<>();
  List<SimpleNameCached> testNames = new ArrayList<>();

  @Before
  public void init() throws IOException {
    cfg = TestConfigs.releaseConfig();
    prCfg = new ProjectReleaseConfig();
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

  class IdTestProvider extends IdProvider {

    public IdTestProvider() {
      super(projectKey, projectKey, DatasetOrigin.RELEASE,
        prevIdsByAttempt.isEmpty() ? 1 : Collections.max(prevIdsByAttempt.keySet())+1,
        prevIdsByAttempt.isEmpty() ? -1 : Collections.max(prevIdsByAttempt.keySet())+1000,
        cfg, prCfg, SqlSessionFactoryRule.getSqlSessionFactory()
      );
    }

    @Override
    protected void report() {
      // dont report
    }

    @Override
    protected void mapAllIds() {
      mapIds(testStore(), false);
    }

    @Override
    protected void mapTempIds() {
      mapIds(testStore(), true);
    }

    /**
     * map ids from test, not from DB
     */
    private UsageMatcherStore testStore() {
      UsageMatcherStore store = new UsageMatcherMemStore(projectKey);
      for (var sn : testNames) {
        store.add(sn);
      }
      return store;
    }

    private int datasetKey(int attempt) {
      return 1000 + attempt;
    }

    @Override
    protected void loadPreviousReleaseIds() {
      // dont do anything. load release ids manually
      final LoadStats stats = new LoadStats();
      // go through all names and aggregate them on their id
      Map<String, ArchivedNameUsageMapper.ArchivedSimpleName> names = new  HashMap<>();
      for (Map.Entry<Integer, List<ArchivedNameUsageMapper.ArchivedSimpleName>> rel : prevIdsByAttempt.entrySet()) {
        int attempt = rel.getKey();
        int datasetKey = datasetKey(attempt);
        addRelease(new Release(datasetKey, originByAttempt.getOrDefault(attempt, DatasetOrigin.RELEASE), attempt));
        for (var sn : rel.getValue()) {
          if (names.containsKey(sn.getId())) {
            // like the archive we keep the latest version of an id, together with every release that carried it.
            // Attempts are iterated in ascending order, so this release is the newest one seen so far
            var previous = names.get(sn.getId());
            sn.setReleaseKeys(ArrayUtils.add(previous.getReleaseKeys(), datasetKey));
            names.put(sn.getId(), sn);
          } else {
            sn.setReleaseKeys(new int[] {datasetKey});
            names.put(sn.getId(), sn);
          }
        }
      }
      // finally add
      for (var sn : names.values()) {
        addReleaseId(sn, stats);
      }
    }

    @Override
    protected Integer loadReleaseAttempts() {
      int attempt = prevIdsByAttempt.isEmpty() ? 0 : prevIdsByAttempt.keySet().stream().mapToInt(Integer::intValue).max().getAsInt();
      int lastReleaseKey = datasetKey(attempt);
      addRelease(new Release(lastReleaseKey, DatasetOrigin.RELEASE, attempt)); // we add the max attempt as the last release
      super.loadReleaseAttempts();
      return lastReleaseKey;
    }
  }

  @Test
  public void nothing() throws Exception {
    IdProvider provider = new IdTestProvider();
    provider.mapAllIds();

    IdProvider.IdReport report = provider.getReport();
    assertTrue(report.created.isEmpty());
    assertTrue(report.deleted.isEmpty());
    assertTrue(report.resurrected.isEmpty());
  }

  /**
   * The report of usages without a match is written while the ids are assigned. If that fails the ids are incomplete,
   * so the release has to fail instead of being published with temporary ids.
   */
  @Test
  public void failedReport() throws Exception {
    testNames = new ArrayList<>(List.of(
      sn(1, SPECIES, "Abies alba", "Mill.", ACCEPTED)
    ));
    IdProvider provider = new IdTestProvider() {
      @Override
      protected Writer buildNomatchWriter() throws IOException {
        throw new IOException("No space left on device");
      }
    };
    assertThrows(UncheckedIOException.class, provider::mapAllIds);
  }

  @Test
  public void basic() throws Exception {
    // 1st attempt
    prevIdsByAttempt.put(1, List.of(
      sn(2, 0, GENUS, "Abies", null, ACCEPTED),
      sn(10, 1, SPECIES, "Abies alba", null, PROVISIONALLY_ACCEPTED),
      sn(11, 1, SPECIES, "Abies alba", "Mill.", ACCEPTED),
      sn(12, 2, SPECIES, "Picea alba ", null, SYNONYM, "Abies alba")
    ));
    // 2nd attempt
    prevIdsByAttempt.put(2, List.of(
      sn(20, 1, SPECIES, "Abies alba", "Mill", ACCEPTED),
      sn(13, 2, SPECIES, "Picea alba ", "DC.", SYNONYM, "Abies alba")
    ));

    // test names
    testNames = new ArrayList<>(List.of(
      sn(1, SPECIES, "Abies alba", null, PROVISIONALLY_ACCEPTED),
      sn(1, SPECIES, "Abies alba", "Mill.", ACCEPTED),
      sn(1, SPECIES, "Abies alba", "Mill", SYNONYM, "Abies albi")
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(0, report.created.size());
    assertEquals(1, report.deleted.size());
    assertEquals(2, report.resurrected.size());

    assertID(10, testNames.get(0)); // resurrected, no id of the last release fits it
    assertID(20, testNames.get(1)); // keeps the id the last release published rather than resurrecting 11
    assertID(11, testNames.get(2)); // resurrected: same authorship, and 20 is taken
  }

  @Test
  public void currentIdWinsOverBetterEvidencedResurrection() throws Exception {
    // COL26.9 (attempt 629) put Lycaenidae, published as C98 without authorship since COL21, onto PR9JG - an id from
    // a release deleted since, carrying the authorship the name has meanwhile acquired. Nothing contradicts either
    // pairing, and an added authorship is missing information turning into information, not a different name. So the
    // id the last release published stays with the name and the better corroborated resurrection does not take it.
    prevIdsByAttempt.put(1, List.of(
      sn(80, 9, FAMILY, "Lycaenidae", null, ACCEPTED),
      sn(81, 9, FAMILY, "Lycaenidae", "Leach, 1815", ACCEPTED)
    ));
    prevIdsByAttempt.put(2, List.of(
      sn(80, 9, FAMILY, "Lycaenidae", null, ACCEPTED),
      sn(81, 9, FAMILY, "Lycaenidae", "Leach, 1815", ACCEPTED)
    ));
    // the last release has only 80 left, so 81 would have to be resurrected
    prevIdsByAttempt.put(3, List.of(
      sn(80, 9, FAMILY, "Lycaenidae", null, ACCEPTED)
    ));

    testNames = new ArrayList<>(List.of(
      sn(9, FAMILY, "Lycaenidae", "Leach, 1815", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(0, report.created.size());
    assertEquals(0, report.resurrected.size());
    assertEquals(0, report.deleted.size());

    assertID(80, testNames.get(0));
  }

  @Test
  public void idOfAVanishedReleaseIsNotTheOldest() throws Exception {
    // deleted releases are loaded like any other, so their ids keep their real attempt. A release whose
    // dataset row is gone for good used to resolve to attempt 0 through the primitive map - older than every real
    // attempt, which made such an id the most senior candidate of its canonical group. It ranks last instead.
    IdTestProvider provider = new IdTestProvider();
    provider.addRelease(new IdProvider.Release(1001, DatasetOrigin.RELEASE, 1));

    assertEquals(1, provider.attemptOf(1001));
    assertEquals(Integer.MAX_VALUE, provider.attemptOf(4711));
  }

  @Test
  @Disabled @Ignore("work in progress")
  public void misappliedAndUnparsable() throws Exception {
    // 1st attempt
    prevIdsByAttempt.put(1, List.of(
      sn(2, 0, GENUS, "Abies", null, ACCEPTED),
      sn(10, 1, SPECIES, "Abies alba", null, PROVISIONALLY_ACCEPTED),
      sn(11, 1, SPECIES, "Abies alba", "Mill.", ACCEPTED),
      sn(12, 2, SPECIES, "Picea alba ", null, SYNONYM, "Abies alba")
    ));

    // test names
    testNames = new ArrayList<>(List.of(
      sn(1, SPECIES, "Abies alba", null, PROVISIONALLY_ACCEPTED),
      sn(1, SPECIES, "Abies alba", "Mill.", ACCEPTED),
      sn(1, SPECIES, "Abies alba", "Mill", SYNONYM, "Abies albi")
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(1, report.created.size());
    assertEquals(2, report.deleted.size());
    assertEquals(2, report.resurrected.size());

    assertID(10, testNames.get(0)); // resurrected
    assertID(11, testNames.get(1)); // resurrected
    assertID(21, testNames.get(2)); // different synonym parent
  }

  @Test
  public void sameCanonicalIdDifferentAuthorsKeepDistinctIds() throws Exception {
    // Under the canonical-only names index, every usage in a canonical group shares one
    // namesIndexId, so the names index cannot discriminate between the candidate pairings
    // below. Only authorship (+ rank) can - this pins that.
    prevIdsByAttempt.put(1, List.of(
      sn(30, 5, SPECIES, "Abies alba", "Mill.", ACCEPTED),
      sn(31, 5, SPECIES, "Abies alba", "L.", ACCEPTED)
    ));

    // test names: same canonical id/nidx (5/5) for both, only authorship differs
    testNames = new ArrayList<>(List.of(
      sn(5, SPECIES, "Abies alba", "Mill.", ACCEPTED),
      sn(5, SPECIES, "Abies alba", "L.", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(0, report.created.size());
    assertEquals(0, report.deleted.size());
    assertEquals(0, report.resurrected.size());

    assertID(30, testNames.get(0)); // matches by authorship "Mill."
    assertID(31, testNames.get(1)); // matches by authorship "L."
  }

  @Test
  public void baseReleaseKeepsItsIdOverXrOnlyId() throws Exception {
    // Cedrus deodara in COL26.7: id 40 changed its authorship over the base releases. An extended release gave a
    // provisionally accepted duplicate from another source id 41 with today's authorship.
    // The archive used to keep the first version of id 40, and the old flat score let authorship (+6) outweigh
    // status (+5), so the base release took the extended release id. The archive now keeps the latest version, both
    // ids carry the very same authorship, and the base release id wins because an id only ever issued in an extended
    // release is junior to one a base release used.
    prevIdsByAttempt.put(1, List.of(
      sn(40, 3, SPECIES, "Cedrus deodara", "(Lamb.) G.Don", ACCEPTED)
    ));
    prevIdsByAttempt.put(2, List.of(
      sn(40, 3, SPECIES, "Cedrus deodara", "(Roxb. ex D.Don) G.Don", ACCEPTED),
      sn(41, 3, SPECIES, "Cedrus deodara", "(Roxb. ex D.Don) G.Don", PROVISIONALLY_ACCEPTED)
    ));
    originByAttempt.put(2, DatasetOrigin.XRELEASE);
    prevIdsByAttempt.put(3, List.of(
      sn(40, 3, SPECIES, "Cedrus deodara", "(Roxb. ex D.Don) G.Don", ACCEPTED)
    ));

    testNames = new ArrayList<>(List.of(
      sn(3, SPECIES, "Cedrus deodara", "(Roxb. ex D.Don) G.Don", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(0, report.created.size());
    assertEquals(0, report.deleted.size());
    assertEquals(0, report.resurrected.size());

    assertID(40, testNames.get(0));
  }

  @Test
  public void xrOnlyIdReusedWithoutBaseCandidate() throws Exception {
    // a name moving from the extended release into the base release keeps its extended release id.
    // Provisionally accepted becoming accepted is the normal way that move looks, and is not a difference:
    // both are taxa, so only the authorship and the rank decide, and both agree.
    prevIdsByAttempt.put(1, List.of());
    prevIdsByAttempt.put(2, List.of(
      sn(41, 3, SPECIES, "Cedrus deodara", "(Roxb. ex D.Don) G.Don", PROVISIONALLY_ACCEPTED)
    ));
    originByAttempt.put(2, DatasetOrigin.XRELEASE);
    prevIdsByAttempt.put(3, List.of());

    testNames = new ArrayList<>(List.of(
      sn(3, SPECIES, "Cedrus deodara", "(Roxb. ex D.Don) G.Don", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(0, report.created.size());
    assertEquals(1, report.resurrected.size());

    assertID(41, testNames.get(0));
  }

  @Test
  public void contradictedRankNeverTakesAnId() throws Exception {
    // the only archived id of the canonical group sits at a different, concrete rank.
    // Nothing else can make that the same name, so a new id is minted rather than the old one handed over.
    prevIdsByAttempt.put(1, List.of(
      sn(41, 3, SPECIES, "Cedrus deodara", "(Roxb. ex D.Don) G.Don", ACCEPTED)
    ));

    testNames = new ArrayList<>(List.of(
      sn(3, GENUS, "Cedrus deodara", null, ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(1, report.created.size());
    assertEquals(1, report.deleted.size());
    assertEquals(0, report.resurrected.size());
  }

  @Test
  public void authorshipAddedKeepsTheId() throws Exception {
    // https://github.com/CatalogueOfLife/backend/issues/1326 - an unqualified genus that gains its authorship is
    // missing information turning into information, not a different name.
    prevIdsByAttempt.put(1, List.of(
      sn(60, 9, GENUS, "Cedrus", null, ACCEPTED)
    ));

    testNames = new ArrayList<>(List.of(
      sn(9, GENUS, "Cedrus", "Trew", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(0, report.created.size());
    assertEquals(0, report.deleted.size());

    assertID(60, testNames.get(0));
  }

  @Test
  public void authorshipSpelledOutKeepsTheId() throws Exception {
    // a mere spelling difference in the authorship is the same author. The old exact string comparison minted a new
    // id for every one of these.
    prevIdsByAttempt.put(1, List.of(
      sn(61, 9, SPECIES, "Abies alba", "Mill.", ACCEPTED)
    ));

    testNames = new ArrayList<>(List.of(
      sn(9, SPECIES, "Abies alba", "Miller", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(0, report.created.size());
    assertEquals(0, report.deleted.size());

    assertID(61, testNames.get(0));
  }

  @Test
  public void changedAuthorshipGetsANewId() throws Exception {
    // ... but a genuinely different author is a different name and must be advertised as such, see #1326.
    prevIdsByAttempt.put(1, List.of(
      sn(62, 9, SPECIES, "Abies alba", "Mill.", ACCEPTED)
    ));

    testNames = new ArrayList<>(List.of(
      sn(9, SPECIES, "Abies alba", "DC.", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(1, report.created.size());
    assertEquals(1, report.deleted.size());
    // the unstable report tells why
    assertEquals("contradicted authorship different author", provider.dropReason(IdConverter.LATIN29.encode(62)));
  }

  @Test
  public void unstableReportShowsTheArchivedNidx() throws Exception {
    // XR 670: the archive kept the names index id of the old key while the release matched the new one, data#1916
    prevIdsByAttempt.put(1, List.of(
      sn(66, 21268, SPECIES, "Abaphospora suecica", "Kirschst.", ACCEPTED)
    ));

    testNames = new ArrayList<>(List.of(
      sn(15338716, SPECIES, "Abaphospora suecica", "Kirschst.", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(1, report.created.size());
    assertEquals(1, report.deleted.size());
    // the dropped id shows the names index id this release compared, the one of the archive
    var dropped = new IdProvider.InstableName(true, DSID.of(1001, IdConverter.LATIN29.encode(66)), testNames.get(0));
    assertEquals((Integer) 21268, provider.instableNidx(dropped));
    // a temporary id was never archived
    var temp = new IdProvider.InstableName(true, DSID.of(1001, "x-1"), testNames.get(0));
    assertNull(provider.instableNidx(temp));
  }

  @Test
  public void differentAuthorAcrossBracketsGetsANewId() throws Exception {
    // an author without brackets is the original author: a zoological catalogue citing a later user of the name
    // as its author is a different name, see docs/2026-11-10-author-brackets.md
    prevIdsByAttempt.put(1, List.of(
      sn(63, 9, SPECIES, "Monohammus confusor", "Saunders, 1881", ACCEPTED)
    ));

    testNames = new ArrayList<>(List.of(
      sn(9, SPECIES, "Monohammus confusor", "(Kirby, 1837)", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(1, report.created.size());
    assertEquals(1, report.deleted.size());
    assertEquals("contradicted authorship different author across brackets",
      provider.dropReason(IdConverter.LATIN29.encode(63)));
  }

  @Test
  public void sameOriginalAuthorKeepsTheId() throws Exception {
    // the original author cited without brackets, the combination author added later: Stellaria media L.
    prevIdsByAttempt.put(1, List.of(
      sn(64, 9, SPECIES, "Stellaria media", "L.", ACCEPTED),
      sn(65, 10, SPECIES, "Agrochola pauli", "Staudinger, 1891", ACCEPTED)
    ));

    testNames = new ArrayList<>(List.of(
      sn(9, SPECIES, "Stellaria media", "(L.) Vill.", ACCEPTED),
      sn(10, SPECIES, "Agrochola pauli", "(Staudinger, 1892)", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(0, report.created.size());
    assertEquals(0, report.deleted.size());
    assertID(64, testNames.get(0));
    assertID(65, testNames.get(1));
  }

  /**
   * An original name and a later transfer of a basionym of the same author from another genus, both in COL26.10 like
   * 1,582 other such pairs. Every usage pairs with both ids without a contradiction, but only its own one is
   * confirmed by the exact authorship, so the two never swap ids - not even when the other id is more senior.
   */
  @Test
  public void basionymAuthorCitedNeverSwapsIds() throws Exception {
    prevIdsByAttempt.put(1, List.of(
      sn(66, 9, SPECIES, "Aechmea blanchetii", "(Baker) Mez", SYNONYM)
    ));
    prevIdsByAttempt.put(2, List.of(
      sn(66, 9, SPECIES, "Aechmea blanchetii", "(Baker) Mez", SYNONYM),
      sn(67, 9, SPECIES, "Aechmea blanchetii", "Baker", SYNONYM)
    ));

    testNames = new ArrayList<>(List.of(
      sn(9, SPECIES, "Aechmea blanchetii", "Baker", SYNONYM),
      sn(9, SPECIES, "Aechmea blanchetii", "(Baker) Mez", SYNONYM)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(0, report.created.size());
    assertEquals(0, report.deleted.size());
    assertID(67, testNames.get(0));
    assertID(66, testNames.get(1));
  }

  @Test
  public void longLivedIdSurvivesTheRemovedDuplicate() throws Exception {
    // the erroneous duplicate case: one name ends up in the release twice, one of them removed again later.
    // The id that served every release so far must be the survivor, not the one minted last month.
    for (int attempt = 1; attempt <= 4; attempt++) {
      prevIdsByAttempt.put(attempt, List.of(
        sn(70, 9, SPECIES, "Abies alba", "Mill.", ACCEPTED)
      ));
    }
    // the duplicate appears in the last two releases only
    prevIdsByAttempt.put(4, List.of(
      sn(70, 9, SPECIES, "Abies alba", "Mill.", ACCEPTED),
      sn(71, 9, SPECIES, "Abies alba", "Mill.", PROVISIONALLY_ACCEPTED)
    ));
    prevIdsByAttempt.put(5, List.of(
      sn(70, 9, SPECIES, "Abies alba", "Mill.", ACCEPTED),
      sn(71, 9, SPECIES, "Abies alba", "Mill.", PROVISIONALLY_ACCEPTED)
    ));

    // the duplicate is spotted and removed - a single usage is left
    testNames = new ArrayList<>(List.of(
      sn(9, SPECIES, "Abies alba", "Mill.", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(0, report.created.size());
    assertEquals(1, report.deleted.size()); // the junior duplicate

    assertID(70, testNames.get(0));

    // and the dead duplicate points at the survivor, so an old link still resolves
    assertEquals(1, report.superseded.size());
    assertEquals(70, report.superseded.get(71));
  }

  @Test
  public void xrDuplicateRedirectsToTheBaseUsage() throws Exception {
    // COL XR attempt 632: Mirococcus sera was in the base release and, from another source, in the extended release
    // as well. The merge no longer adds the duplicate, so only the base usage is left, keeping its stable id - and the
    // extended release id of the duplicate has to point at it although no usage of the group gets an id in this run
    prevIdsByAttempt.put(1, List.of(
      sn(50, 7, SPECIES, "Mirococcus sera", "(Borchsenius, 1958)", SYNONYM)
    ));
    prevIdsByAttempt.put(2, List.of(
      sn(50, 7, SPECIES, "Mirococcus sera", "(Borchsenius, 1958)", SYNONYM),
      sn(51, 7, SPECIES, "Mirococcus sera", "(Borchsenius, 1958)", SYNONYM)
    ));
    originByAttempt.put(2, DatasetOrigin.XRELEASE);

    testNames = new ArrayList<>(List.of(
      sn(IdProvider.encode(50), 7, SPECIES, "Mirococcus sera", "(Borchsenius, 1958)", SYNONYM, null)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapTempIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(0, report.created.size());
    assertEquals(0, report.resurrected.size());
    assertEquals(1, report.superseded.size());
    assertEquals(50, report.superseded.get(51));
  }

  @Test
  public void synonymsScoredByTheirAcceptedName() throws Exception {
    // two archived synonyms of the very same canonical name that differ only in their accepted name.
    // The archive keeps the accepted names scientific name, the matcher store keys the parent by usage id,
    // so the id can only be picked correctly if we resolve that id into a name first.
    prevIdsByAttempt.put(1, List.of(
      sn(50, 7, SPECIES, "Picea alba", "DC.", SYNONYM, "Abies alba"),
      sn(51, 7, SPECIES, "Picea alba", "DC.", SYNONYM, "Larix alba")
    ));

    // just like the real store, the synonym points at its accepted name by usage id
    testNames = new ArrayList<>(List.of(
      sn("acc", 8, SPECIES, "Larix alba", "Mill.", ACCEPTED, null),
      sn("syn", 7, SPECIES, "Picea alba", "DC.", SYNONYM, "acc")
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();

    assertID(51, testNames.get(1)); // the synonym of Larix alba, not the one of Abies alba
  }

  @Test
  public void idOfAnIgnoredReleaseIsNeverIssuedAgain() throws Exception {
    // id 1 was only ever published in a release the project config ignores. It is no candidate for any name, but the
    // id sequence still has to start above it, or a new name is handed an id that already was published.
    prevIdsByAttempt.put(1, List.of(
      sn(1, 3, SPECIES, "Cedrus deodara", "(Roxb. ex D.Don) G.Don", ACCEPTED)
    ));
    prCfg.ignoredReleases = new ArrayList<>(List.of(1001));

    testNames = new ArrayList<>(List.of(
      sn(9, SPECIES, "Abies alba", "Mill.", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(1, report.created.size());
    assertID(2, testNames.get(0));
  }

  @Test
  public void unmatched() throws Exception {
    // 1st attempt
    prevIdsByAttempt.put(1, List.of(
      sn(1, SPECIES_AGGREGATE, "Abies alba", null, ACCEPTED),
      sn(1, SPECIES, "Abies alba", null, PROVISIONALLY_ACCEPTED),
      sn(1, SPECIES, "Abies alba", "Mill.", ACCEPTED),
      sn(100, 1, SPECIES, "Abies alba", "Mill.", PROVISIONALLY_ACCEPTED)
    ));

    // test names
    testNames = new ArrayList<>(List.of(
      sn(1, SPECIES, "Abies alba", null, ACCEPTED),
      sn(1, SPECIES, "Abies alba", "Mill.", ACCEPTED)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();
    IdProvider.IdReport report = provider.getReport();
    assertEquals(1, report.created.size());
    assertEquals(0, report.deleted.size());
    assertEquals(0, report.resurrected.size());

    assertID(101, testNames.get(0)); // new
    assertID(100, testNames.get(1)); // existing
  }

  @Test
  public void mapTempIdsOnly() throws Exception {
    // a stable release id next to two temporary ShortUUIDs from the COL XR.
    // About 1 in 16000 ShortUUIDs is 19 characters or shorter, like the first one
    testNames = new ArrayList<>(List.of(
      sn("B2", 5, SPECIES, "Abies alba", "Mill.", ACCEPTED, null),
      sn("vYOrvZV81KuK9xP9V-W", 5, SPECIES, "Abies alba", "L.", ACCEPTED, null),
      sn("TPwerYqrAWQc-trIorzzc2", 5, SPECIES, "Abies alba", "DC.", ACCEPTED, null)
    ));

    IdTestProvider provider = new IdTestProvider();
    provider.mapTempIds();

    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      var idm = session.getMapper(life.catalogue.db.mapper.IdMapMapper.class);
      Assert.assertNull(idm.getUsage(projectKey, "B2")); // stable ids stay as they are
      Assert.assertNotNull(idm.getUsage(projectKey, "vYOrvZV81KuK9xP9V-W"));
      Assert.assertNotNull(idm.getUsage(projectKey, "TPwerYqrAWQc-trIorzzc2"));
    }
  }

  @Test
  public void reportTemporaryIds() throws Exception {
    // the store maps none of the 21 usages of the draft project, so all of them keep their original id
    IdTestProvider provider = new IdTestProvider();
    provider.mapAllIds();

    java.io.File report = new java.io.File(cfg.reportDir(projectKey, 1), "temporary.tsv");
    assertTrue(report.exists());
    List<String> lines = java.nio.file.Files.readAllLines(report.toPath());
    assertEquals(21, lines.size());
    assertTrue(lines.stream().anyMatch(l -> l.startsWith("b\t")));
  }

  /**
   * Asserts the id mapping persisted for a test name.
   */
  void assertID(int id, SimpleNameWithNidx n){
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true)) {
      assertEquals(IdProvider.encode(id), session.getMapper(IdMapMapper.class).getUsage(projectKey, n.getId()));
    }
  }

  static ArchivedNameUsageMapper.ArchivedSimpleName sn(int id, Integer nidx, Rank rank, String name, String authorship, TaxonomicStatus status){
    return sn(id, nidx, rank, name, authorship, status, null);
  }
  static ArchivedNameUsageMapper.ArchivedSimpleName sn(int id, Integer nidx, Rank rank, String name, String authorship, TaxonomicStatus status, String parent){
    return sn(IdConverter.LATIN29.encode(id), nidx, rank, name, authorship, status, parent);
  }
  static ArchivedNameUsageMapper.ArchivedSimpleName sn(Integer nidx, Rank rank, String name, String authorship, TaxonomicStatus status){
    return sn(UUID.randomUUID().toString(), nidx, rank, name, authorship, status, null);
  }
  static ArchivedNameUsageMapper.ArchivedSimpleName sn(Integer nidx, Rank rank, String name, String authorship, TaxonomicStatus status, String parent){
    return sn(UUID.randomUUID().toString(), nidx, rank, name, authorship, status, parent);
  }
  static ArchivedNameUsageMapper.ArchivedSimpleName sn(String id, Integer nidx, Rank rank, String name, String authorship, TaxonomicStatus status, String parent){
    var sn = new ArchivedNameUsageMapper.ArchivedSimpleName();
    sn.setNamesIndexId(nidx);
    // simple name
    sn.setId(id);
    sn.setRank(rank);
    sn.setStatus(status);
    sn.setName(name);
    sn.setAuthorship(authorship);
    sn.setParent(parent);
    return sn;
  }
}