package life.catalogue.matching.sources;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * The id prefix rules of matching-ws, see its IDMatchingTest.
 */
public class MatchingSourceTest {

  static MatchingSource source(String indexedPrefix, boolean removePrefix, String... prefixes) {
    var s = new MatchingSource();
    s.key = 1;
    s.indexedPrefix = indexedPrefix;
    s.removePrefixForMatching = removePrefix;
    s.recognisedPrefixes = List.of(prefixes);
    return s;
  }

  @Test
  public void withoutPrefix() {
    assertEquals(Optional.of("1"), source("", true, "urn:lsid:ipni.org:names:", "ipni:").idForSearch("ipni:1"));
    assertEquals(Optional.of("1"), source("", true, "gbif:").idForSearch("gbif:1"));
  }

  @Test
  public void withIndexedPrefix() {
    assertEquals(Optional.of("urn:lsid:marinespecies.org:taxname:1"),
      source("urn:lsid:marinespecies.org:taxname:", true, "worms:").idForSearch("worms:1"));
  }

  @Test
  public void unrecognised() {
    var s = source("urn:lsid:marinespecies.org:taxname:", false, "worms:");
    assertEquals(Optional.empty(), s.idForSearch("nonsense:1"));
    assertEquals(Optional.empty(), s.idForSearch("1"));
    assertEquals(Optional.empty(), s.idForSearch(null));
    assertEquals(Optional.empty(), s.idForSearch(""));
  }

  /**
   * A prefix kept for matching, as UKSI and Wikidata ids carry theirs.
   */
  @Test
  public void keptPrefix() {
    assertEquals(Optional.of("NHMSYS0000530537"), source("", false, "NHMSYS", "NBNSYS").idForSearch("NHMSYS0000530537"));
    assertEquals(Optional.of("Q106976267"), source("", false, "Q").idForSearch("Q106976267"));
  }

  /**
   * Only the leading prefix is removed, matching-ws replaced it anywhere in the id.
   */
  @Test
  public void onlyLeadingPrefix() {
    assertEquals(Optional.of("1ipni:"), source("", true, "ipni:").idForSearch("ipni:1ipni:"));
    // the longest of several matching prefixes wins
    assertEquals(Optional.of("105838"), source("", true, "http://marinespecies.org/", "http://marinespecies.org/data.php?id=")
      .idForSearch("http://marinespecies.org/data.php?id=105838"));
  }

  @Test
  public void output() {
    var s = source("", true, "urn:lsid:ipni.org:names:", "ipni:");
    s.prefixToAddToOutput = "urn:lsid:ipni.org:names:";
    assertEquals("urn:lsid:ipni.org:names:2006-1", s.output("2006-1"));
    assertEquals(List.of("urn:lsid:ipni.org:names:2006-1", "ipni:2006-1"), s.variants("2006-1"));

    s = source("urn:lsid:marinespecies.org:taxname:", true, "urn:lsid:marinespecies.org:taxname:", "worms:");
    assertEquals("urn:lsid:marinespecies.org:taxname:105838", s.output("urn:lsid:marinespecies.org:taxname:105838"));
    assertEquals(List.of("urn:lsid:marinespecies.org:taxname:105838", "worms:105838"),
      s.variants("urn:lsid:marinespecies.org:taxname:105838"));
  }

  @Test
  public void roles() {
    var s = source("", true, "iucn:");
    assertTrue(s.isIdentifier());
    assertFalse(s.isIucn());
    s.roles = Set.of(MatchingSource.Role.IDENTIFIER, MatchingSource.Role.IUCN);
    assertTrue(s.isIucn());
    assertFalse(s.isMain());
    s.key = null;
    assertTrue(s.isMain());
  }

  /**
   * The default list ported from matching-ws reads and every entry recognises its own examples.
   */
  @Test
  public void defaults() throws Exception {
    var sources = MatchingSource.defaults();
    assertEquals(9, sources.size());
    assertEquals(1, sources.stream().filter(MatchingSource::isMain).count());
    assertEquals(1, sources.stream().filter(MatchingSource::isIucn).count());
    for (var s : sources) {
      assertFalse(s.recognisedPrefixes.isEmpty());
      assertFalse(s.alias, s.examples.isEmpty());
      for (var ex : s.examples) {
        assertTrue(s.alias + " " + ex, s.idForSearch(ex).isPresent());
      }
    }
  }
}
