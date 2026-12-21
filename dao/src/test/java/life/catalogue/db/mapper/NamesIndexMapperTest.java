package life.catalogue.db.mapper;

import life.catalogue.api.TestEntityGenerator;
import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.model.NameIndexEntry;
import life.catalogue.api.model.SimpleName;
import life.catalogue.common.tax.SciNameNormalizer;
import life.catalogue.junit.TestDataRule;

import org.gbif.nameparser.util.UnicodeUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.fasterxml.jackson.core.type.TypeReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

public class NamesIndexMapperTest extends CRUDTestBase<Integer, NameIndexEntry, NamesIndexMapper> {

  public NamesIndexMapperTest() {
    super(NamesIndexMapper.class, TestDataRule.NIDX);
  }

  @Test
  public void processAll() {
    final AtomicInteger counter = new AtomicInteger();
    mapper().processAll().forEach(n -> {
      counter.incrementAndGet();
      assertNotNullProps(n);
    });
    // single-tier fixture: 2 canonical rows (Abies, Abies alba)
    assertEquals(2, counter.get());
  }

  private void assertNotNullProps(Iterable<NameIndexEntry> ns){
    for (var n : ns) {
      assertNotNullProps(n);
    }
  }

  private void assertNotNullProps(NameIndexEntry n){
    assertNotNull(n.getKey());
    assertNotNull(n.getScientificName());
    assertNotNull(n.getNormalized());
  }

  /**
   * The entries a dataset's names are matched to, each once however many names share it.
   */
  @Test
  public void processDataset() {
    var entries = new java.util.ArrayList<NameIndexEntry>();
    mapper().processDataset(102).forEach(entries::add);
    assertEquals(1, entries.size());
    assertEquals(2, (int) entries.getFirst().getKey());
    assertEquals("abies alb", entries.getFirst().getNormalized());

    var none = new java.util.ArrayList<NameIndexEntry>();
    mapper().processDataset(999).forEach(none::add);
    assertEquals(0, none.size());
  }

  @Test
  public void processDatasets() throws Exception {
    final AtomicInteger counter = new AtomicInteger();
    final var ref = new TypeReference<Map<Integer, String>>() {};
    for (SimpleName n : mapper().processDatasets(List.copyOf(testDataRule.testData.datasetKeys), 1)) {
      counter.incrementAndGet();
      System.out.println(n);
      var map = ApiModule.MAPPER.readValue(n.getId(), ref);
      System.out.println(map);
    }
    // single-tier fixture: all usages match the one canonical "Abies alba" -> a single group
    assertEquals(1, counter.get());

    counter.set(0);
    for (SimpleName n : mapper().processDatasets(List.copyOf(testDataRule.testData.datasetKeys), 2)) {
      counter.incrementAndGet();
      System.out.println(n);
      var map = ApiModule.MAPPER.readValue(n.getId(), ref);
      System.out.println(map);
    }
    assertEquals(1, counter.get());
  }

  @Test
  public void regex() {
    // single-tier fixture: 2 canonical rows (Abies, Abies alba), only the species contains "alb"
    var res = mapper().listByRegex(".", null);
    assertEquals(2, res.size());
    assertNotNullProps(res);

    res = mapper().listByRegex("Abi", null);
    assertEquals(2, res.size());
    assertNotNullProps(res);

    res = mapper().listByRegex(".*alb", null);
    assertEquals(1, res.size());
    assertNotNullProps(res);

    res = mapper().listByRegex(".*ba[[:>:]]", null);
    assertEquals(1, res.size());
    assertNotNullProps(res);

    res = mapper().listByRegex(".*a\\M", null);
    assertEquals(1, res.size());
    assertNotNullProps(res);
  }

  @Test
  public void count() {
    // single-tier fixture: 2 canonical rows
    assertEquals(2, mapper().count());
  }

  @Test
  public void normalizedPersisted() {
    NameIndexEntry n = new NameIndexEntry();
    n.setScientificName("Abies alba");
    // NOTE: the real key() of "Abies alba" is "abies alb", but that value is already taken by the
    // NIDX fixture's own canonical "Abies alba" row (id=2) - the unique index would reject a second
    // row with the same value. Use a distinct fixed literal here since this test only verifies
    // write/read round-tripping of the column, not the key() derivation itself.
    n.setNormalized("abies alba-roundtrip");
    mapper().create(n);
    commit();
    NameIndexEntry got = mapper().get(n.getKey());
    assertEquals("abies alba-roundtrip", got.getNormalized());
  }

  @Test
  public void truncate() {
    mapper().truncate();
    assertEquals(0, mapper().count());

    NameIndexEntry n = createTestEntity();
    mapper().create(n);
    assertEquals(1, (int) n.getKey());
  }

  /**
   * The names index is single-tier: canonical_id is no longer a column and every created row is its
   * own canonical. Just verify that canonical entries round-trip through the trimmed column set.
   */
  @Test
  public void create() {
    NameIndexEntry n1 = createTestEntity();
    mapper().create(n1);

    NameIndexEntry n = mapper().get(n1.getKey());
    assertEquals(n1.getKey(), n.getKey());
    assertNotNullProps(n);

    NameIndexEntry n2 = createTestEntity();
    mapper().create(n2);

    n = mapper().get(n2.getKey());
    assertEquals(n2.getKey(), n.getKey());
    assertNotNullProps(n);
  }

  @Override
  NameIndexEntry createTestEntity() {
    var n = TestEntityGenerator.newName();
    NameIndexEntry ni = new NameIndexEntry();
    ni.setScientificName(n.getScientificName());
    // the normalized column is NOT NULL & unique - derive a value from the scientific name via
    // SciNameNormalizer so fixtures satisfy the constraint. This is NOT guaranteed to equal
    // NameIndexImpl.key(), which normalizes NameFormatter.canonicalName(n) rather than
    // n.getScientificName() directly; no test here asserts key() derivation, only round-trip
    // persistence of the column is being tested.
    ni.setNormalized(UnicodeUtils.replaceNonAscii(
      SciNameNormalizer.normalize(UnicodeUtils.decompose(n.getScientificName())).toLowerCase(), '*'
    ));
    return ni;
  }

  @Override
  void updateTestObj(NameIndexEntry obj) {
    obj.setScientificName("Abies updata");
  }
}
