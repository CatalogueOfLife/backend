package life.catalogue.matching;

import life.catalogue.api.model.IssueContainer;
import life.catalogue.matching.nidx.NameIndexImpl;
import life.catalogue.parser.NameParser;

import org.gbif.nameparser.api.Rank;

import java.io.File;
import java.lang.foreign.Arena;
import java.util.*;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

/**
 * The fuzzy candidates of a misspelt name. The good and bad cases are taken from the comparison of GBIF occurrence
 * names matched by GBIF's matching-ws and ChecklistBank, see docs/2026-12-21-gbif-match-parity.md
 */
public class NameLexiconTest {
  static final List<String> NAMES = List.of(
    "Streptopelia orientalis", "Streptopelia decaocto",
    "Papilio machaon",
    "Alburnus alburnus",
    "Duttaphrynus melanostictus",
    "Myoxocephalus octodecemspinosus",
    "Carex halleriana",
    "Cryosophila stauracantha",
    "Euonymus europaeus",
    "Virgularia gracilis", "Ptilosarcus glacialis",
    "Diapriidae", "Polydesmidae", "Apionidae", "Acara", "Saura",
    "Poa annua", "Poa annua var. reptans",
    "Testus abcdefx", "Testus abcdefz",
    "Chrysomelidae"
  );
  static final Map<String, Integer> IDS = new HashMap<>();
  static NameLexicon lex = build();

  @Rule
  public TemporaryFolder folder = new TemporaryFolder();

  static String key(String name) {
    var n = NameParser.PARSER.parse(name, Rank.UNRANKED, null, IssueContainer.VOID).orElseThrow().getName();
    return NameIndexImpl.key(n);
  }

  static List<Map.Entry<Integer, String>> entries() {
    List<Map.Entry<Integer, String>> entries = new ArrayList<>();
    for (String n : NAMES) {
      int id = IDS.computeIfAbsent(n, k -> IDS.size() + 1);
      entries.add(Map.entry(id, key(n)));
    }
    return entries;
  }

  static NameLexicon build() {
    return NameLexicon.heap(entries());
  }

  static void assertHit(NameLexicon lex, String query, String expected, int distance) {
    var hits = lex.fuzzy(key(query));
    assertEquals(query + " [" + key(query) + "] -> " + hits, 1, hits.size());
    assertEquals(query, (int) IDS.get(expected), hits.getFirst().canonicalId());
    assertEquals(query, distance, hits.getFirst().distance());
  }

  static void assertNoHit(NameLexicon lex, String query) {
    var hits = lex.fuzzy(key(query));
    assertTrue(query + " -> " + hits, hits.isEmpty());
  }

  @Test
  public void epithetTypos() {
    assertHit(lex, "Streptopelia orietalis", "Streptopelia orientalis", 1);
    assertHit(lex, "Papilio macahon", "Papilio machaon", 1);
    assertHit(lex, "Alburnus alburus", "Alburnus alburnus", 1);
    assertHit(lex, "Duttaphrynus melanosticus", "Duttaphrynus melanostictus", 1);
    assertHit(lex, "Myoxocephalus octodecemspinosu", "Myoxocephalus octodecemspinosus", 1);
    assertHit(lex, "Cryosophila staurancantha", "Cryosophila stauracantha", 1);
  }

  @Test
  public void genusTypo() {
    assertHit(lex, "Evonymus europaeus", "Euonymus europaeus", 1);
  }

  @Test
  public void knownEpithetsAreNoTypos() {
    // glacialis is an epithet of the dataset, so it is a real word, not a misspelt gracilis
    assertNoHit(lex, "Virgularia glacialis");
  }

  /**
   * Synonyms keep misspellings and orthographic variants, so only the epithets of accepted names are words:
   * Rosa orietalis, a synonym, does not make Streptopelia orietalis a real name.
   */
  @Test
  public void synonymEpithetsAreNoWords() {
    List<Map.Entry<Integer, String>> entries = new ArrayList<>(entries());
    entries.add(Map.entry(1000, key("Rosa orietalis")));
    assertHit(NameLexicon.heap(entries, id -> id != 1000), "Streptopelia orietalis", "Streptopelia orientalis", 1);
    assertNoHit(NameLexicon.heap(entries, id -> true), "Streptopelia orietalis");
  }

  @Test
  public void firstLetterIsFixed() {
    assertNoHit(lex, "Papilio nachaon");
    assertNoHit(lex, "Buonymus europaeus");
  }

  @Test
  public void shortEpithets() {
    // too short to tell a typo from another name
    assertNoHit(lex, "Poa ana");
  }

  @Test
  public void oneWordOnly() {
    assertNoHit(lex, "Evonymus europeaus");
    assertNoHit(lex, "Streptopelia decacto orietalis");
  }

  @Test
  public void infraspecific() {
    assertHit(lex, "Poa annua var. reptan", "Poa annua var. reptans", 1);
  }

  @Test
  public void uninomials() {
    assertHit(lex, "Chrysmelidae", "Chrysomelidae", 1);
    // another rank ending is another taxon
    assertNoHit(lex, "Diapriinae");
    assertNoHit(lex, "Polydesmida");
    assertNoHit(lex, "Apioninae");
    // too short
    assertNoHit(lex, "Acari");
    assertNoHit(lex, "Sauria");
  }

  @Test
  public void severalNamesOfTheSameDistance() {
    // the lexicon gives all of them, it is up to the matcher to refuse a guess
    var hits = lex.fuzzy(key("Testus abcdefy"));
    assertEquals(Set.of(IDS.get("Testus abcdefx"), IDS.get("Testus abcdefz")),
      Set.copyOf(hits.stream().map(NameLexicon.Hit::canonicalId).toList()));
  }

  @Test
  public void exactNamesAreNoHits() {
    assertNoHit(lex, "Papilio machaon");
  }

  @Test
  public void unsupported() {
    assertTrue(lex.fuzzy(null).isEmpty());
    assertTrue(lex.fuzzy("").isEmpty());
    assertTrue(lex.fuzzy("aus * bus").isEmpty());
    assertTrue(lex.fuzzy("aus bus x cus dus").isEmpty());
  }

  @Test
  public void file() throws Exception {
    File f = folder.newFile("fuzzy.bin");
    NameLexicon.write(entries(), id -> true, f);
    try (Arena a = Arena.ofConfined()) {
      var mapped = NameLexicon.open(life.catalogue.matching.mmap.MmapIO.map(f, a, false));
      assertHit(mapped, "Papilio macahon", "Papilio machaon", 1);
      assertHit(mapped, "Evonymus europaeus", "Euonymus europaeus", 1);
      assertNoHit(mapped, "Virgularia glacialis");
      assertEquals(lex.size(), mapped.size());
    }
  }

  @Test
  public void empty() throws Exception {
    var empty = NameLexicon.heap(List.of());
    assertEquals(0, empty.size());
    assertTrue(empty.fuzzy(key("Papilio macahon")).isEmpty());
  }
}
