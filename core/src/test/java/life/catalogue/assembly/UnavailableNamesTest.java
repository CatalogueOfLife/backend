package life.catalogue.assembly;

import life.catalogue.api.model.Name;
import life.catalogue.common.util.YamlUtils;
import life.catalogue.release.XReleaseConfig;

import org.gbif.nameparser.api.Authorship;
import org.gbif.nameparser.api.Rank;

import java.io.IOException;

import org.junit.Test;

import static org.junit.Assert.*;

public class UnavailableNamesTest {

  static Name name(int nidx, Rank rank, Authorship comb, Authorship bas) {
    Name n = new Name();
    n.setNamesIndexId(nidx);
    n.setRank(rank);
    if (comb != null) n.setCombinationAuthorship(comb);
    if (bas != null) n.setBasionymAuthorship(bas);
    return n;
  }

  @Test
  public void maxRank() {
    var names = new UnavailableNames(Rank.SPECIES);
    assertTrue(names.accepts(Rank.SPECIES));
    assertTrue(names.accepts(Rank.SUBSPECIES));
    assertTrue(names.accepts(Rank.VARIETY));
    assertFalse(names.accepts(Rank.SPECIES_AGGREGATE));
    assertFalse(names.accepts(Rank.SUBGENUS));
    assertFalse(names.accepts(Rank.GENUS));
    assertFalse(names.accepts(Rank.FAMILY));
    assertFalse(names.accepts(Rank.UNRANKED));
    assertFalse(names.accepts(Rank.OTHER));
    assertFalse(names.accepts(null));

    names.add(name(1, Rank.GENUS, Authorship.yearAuthors("1796", "Latreille"), null));
    names.add(name(2, Rank.SPECIES, Authorship.yearAuthors("1978", "Collingwood"), null));
    names.add(name(3, Rank.SUBSPECIES, Authorship.yearAuthors("1949", "Platt"), null));
    assertEquals(2, names.size());
    assertTrue(names.get(1).isEmpty());
    assertEquals(1, names.get(2).size());
    assertEquals(1, names.get(3).size());
  }

  @Test
  public void allRanks() {
    var names = new UnavailableNames(null);
    assertTrue(names.accepts(Rank.GENUS));
    assertTrue(names.accepts(Rank.UNRANKED));
    assertTrue(names.accepts(null));
    names.add(name(1, Rank.GENUS, Authorship.yearAuthors("1796", "Latreille"), null));
    // without a names index id
    Name n = name(2, Rank.SPECIES, null, null);
    n.setNamesIndexId(null);
    names.add(n);
    assertEquals(1, names.size());
    assertEquals(1, names.get(1).size());
    assertTrue(names.get(null).isEmpty());
  }

  @Test
  public void configMaxRank() throws IOException {
    assertEquals(Rank.SPECIES, new XReleaseConfig().unavailableNamesMaxRank);
    assertEquals(Rank.SPECIES, YamlUtils.readString(XReleaseConfig.class, "baseSourceBareNames: true").unavailableNamesMaxRank);
    assertEquals(Rank.GENUS, YamlUtils.readString(XReleaseConfig.class, "unavailableNamesMaxRank: GENUS").unavailableNamesMaxRank);
    assertNull(YamlUtils.readString(XReleaseConfig.class, "unavailableNamesMaxRank: null").unavailableNamesMaxRank);
  }

  @Test
  public void yearsDiffer() {
    // Ptychodus Agassiz, 1836 is the nomen nudum of Ptychodus Agassiz, 1837
    var nudum = name(1, Rank.GENUS, Authorship.yearAuthors("1836", "Agassiz"), null);
    assertTrue(UnavailableNames.yearsDiffer(nudum, name(1, Rank.GENUS, Authorship.yearAuthors("1837", "Agassiz"), null)));
    assertFalse(UnavailableNames.yearsDiffer(nudum, name(1, Rank.GENUS, Authorship.yearAuthors("1836", "Agassiz"), null)));
    // a missing year tells nothing
    assertFalse(UnavailableNames.yearsDiffer(nudum, name(1, Rank.GENUS, Authorship.authors("Agassiz"), null)));
    assertFalse(UnavailableNames.yearsDiffer(nudum, name(1, Rank.GENUS, null, null)));

    // the basionym authorship of a recombination
    var bas = name(2, Rank.SPECIES, null, Authorship.yearAuthors("1865", "Lowne"));
    assertFalse(UnavailableNames.yearsDiffer(bas, name(2, Rank.SPECIES, null, Authorship.yearAuthors("1865", "Lowne"))));
    assertTrue(UnavailableNames.yearsDiffer(bas, name(2, Rank.SPECIES, null, Authorship.yearAuthors("1866", "Lowne"))));
  }
}
