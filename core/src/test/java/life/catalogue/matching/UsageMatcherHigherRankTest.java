package life.catalogue.matching;

import life.catalogue.api.model.NameMatch;
import life.catalogue.api.model.SimpleName;
import life.catalogue.api.model.SimpleNameCached;
import life.catalogue.api.model.SimpleNameClassified;
import life.catalogue.api.vocab.MatchType;
import life.catalogue.api.vocab.MatchingMode;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.matching.nidx.NameIndex;

import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The higher rank fallback for names the reference lacks, cases from GBIF's matching-ws tests.
 */
public class UsageMatcherHigherRankTest {
  // canonical names index ids
  static final Map<String, Integer> NIDX = Map.ofEntries(Map.entry("Xysticus", 10), Map.entry("Panthera", 20),
    Map.entry("Panthera pardus", 21), Map.entry("Reptilia", 30), Map.entry("Chordata", 31), Map.entry("Myosotis", 40),
    Map.entry("Boraginaceae", 41), Map.entry("Navicula", 50), Map.entry("Gallus", 60), Map.entry("Gallus gallus", 61),
    // the names index stems epithets, the form and the subspecies share one id
    Map.entry("Gallus gallus domestica", 62), Map.entry("Gallus gallus domesticus", 62),
    Map.entry("Nematanthus", 70), Map.entry("Psocodea", 80), Map.entry("Insecta", 81));
  UsageMatcher matcher;

  @Before
  public void init() {
    var store = new UsageMatcherMemStore(1);
    add(store, "an", "Animalia", Rank.KINGDOM, null);
    add(store, "ch", "Chordata", Rank.PHYLUM, "an");
    add(store, "re", "Reptilia", Rank.CLASS, "ch");
    add(store, "ma", "Mammalia", Rank.CLASS, "ch");
    add(store, "pan", "Panthera", Rank.GENUS, "ma");
    add(store, "par", "Panthera pardus", Rank.SPECIES, "pan");
    add(store, "ar", "Arthropoda", Rank.PHYLUM, "an");
    add(store, "xy", "Xysticus", Rank.GENUS, "ar");
    add(store, "pl", "Plantae", Rank.KINGDOM, null);
    add(store, "bo", "Boraginaceae", Rank.FAMILY, "pl");
    add(store, "my", "Myosotis", Rank.GENUS, "bo");
    add(store, "ca", "Caryophyllaceae", Rank.FAMILY, "pl");
    add(store, "ce", "Cerastium", Rank.GENUS, "ca");
    var mill = new SimpleNameCached("my2", "Myosotis", Rank.GENUS);
    mill.setParent("ce");
    mill.setStatus(TaxonomicStatus.SYNONYM);
    mill.setNamesIndexId(NIDX.get("Myosotis"));
    store.add(mill);
    add(store, "na1", "Navicula", Rank.GENUS, "bo");
    add(store, "na2", "Navicula", Rank.GENUS, "bo");
    add(store, "av", "Aves", Rank.CLASS, "ch");
    add(store, "ga", "Gallus", Rank.GENUS, "av");
    add(store, "gg", "Gallus gallus", Rank.SPECIES, "ga");
    add(store, "ggf", "Gallus gallus domestica", Rank.FORM, "gg");
    add(store, "ggs", "Gallus gallus domesticus", Rank.SUBSPECIES, "gg");
    add(store, "ge", "Gesneriaceae", Rank.FAMILY, "pl");
    add(store, "nem", "Nematanthus", Rank.GENUS, "ge").setCode(NomCode.BOTANICAL);
    var nees = add(store, "nem2", "Nematanthus", Rank.GENUS, "ge");
    nees.setCode(NomCode.BOTANICAL);
    nees.setStatus(TaxonomicStatus.SYNONYM);
    add(store, "in", "Insecta", Rank.CLASS, "ar");
    add(store, "pso", "Psocodea", Rank.ORDER, "in");

    var ni = mock(NameIndex.class);
    when(ni.match(any(SimpleName.class), anyBoolean(), anyBoolean())).thenAnswer(inv -> {
      SimpleName sn = inv.getArgument(0);
      var nidx = NIDX.get(sn.getName());
      return nidx == null ? NameMatch.noMatch() : NameMatch.match(nidx);
    });
    matcher = new UsageMatcher(1, ni, store, false);
  }

  static SimpleNameCached add(UsageMatcherMemStore store, String id, String name, Rank rank, String parent) {
    var sn = new SimpleNameCached(id, name, rank);
    sn.setParent(parent);
    sn.setStatus(TaxonomicStatus.ACCEPTED);
    sn.setNamesIndexId(NIDX.get(name));
    store.add(sn);
    return sn;
  }

  UsageMatch match(String name, Rank rank, SimpleNameCached... classification) throws Exception {
    return match(name, rank, null, classification);
  }

  UsageMatch match(String name, Rank rank, NomCode code, SimpleNameCached... classification) throws Exception {
    var q = new SimpleNameCached(null, name, rank);
    q.setCode(code);
    q.setStatus(TaxonomicStatus.ACCEPTED);
    var snc = new SimpleNameClassified<SimpleNameCached>(q);
    snc.setClassification(Arrays.asList(classification));
    return matcher.match(snc, false, false, true);
  }

  static void assertHigher(String id, UsageMatch m) {
    assertTrue(m.isMatch());
    assertEquals(id, m.usage.getId());
    assertEquals(MatchType.HIGHERRANK, m.type);
  }

  @Test
  public void indetermined() throws Exception {
    assertHigher("xy", match("Xysticus sp.", null));
    assertHigher("xy", match("Xysticus spec.", null));
    assertHigher("par", match("Panthera pardus ssp.", null));
  }

  /**
   * Alternatives are parsed as an informal name anchored on what they share. They are no identification of the first one.
   */
  @Test
  public void informalAlternatives() throws Exception {
    assertHigher("pan", match("Panthera pardus/leo", null));
    assertHigher("pan", match("Panthera pardus or leo", null));
    assertHigher("par", match("Panthera pardus orientalis/japonensis", null));
    // alternatives of two genera share nothing
    assertFalse(match("Panthera pardus / Xysticus cristatus", null).isMatch());
  }

  /**
   * The names index key of an informal name can be the one of its anchor, which does not make it a variant of it.
   */
  @Test
  public void informalAnchorSharesNamesIndexId() throws Exception {
    assertHigher("par", matchIndexed("Panthera pardus orientalis/japonensis", "Panthera pardus", MatchingMode.RELAXED));
    // a higher rank match, which STRICT never does
    assertFalse(matchIndexed("Panthera pardus orientalis/japonensis", "Panthera pardus", MatchingMode.STRICT).isMatch());
    // the name itself is still the name itself
    var m = matchIndexed("Panthera pardus", "Panthera pardus", MatchingMode.STRICT);
    assertEquals("par", m.usage.getId());
    assertEquals(MatchType.EXACT, m.type);
    // a phrase without alternatives can be the taxon itself, this one is a broken year
    m = matchIndexed("Panthera pardus Linnaeus, 175", "Panthera pardus", MatchingMode.RELAXED);
    assertEquals("par", m.usage.getId());
    assertEquals(MatchType.VARIANT, m.type);
  }

  /**
   * The classification tells Myosotis L. from the synonym Myosotis Mill., as it does for the bare genus.
   */
  @Test
  public void genusToldApartByClassification() throws Exception {
    var family = new SimpleNameCached(null, "Boraginaceae", Rank.FAMILY);
    assertHigher("my", match("Myosotis laxa/scorpioides", null, family));
    assertHigher("my", match("Myosotis sp.", null, family));
    assertHigher("my", match("Myosotis xxyyzz", null, family));
    // real homonyms stay unresolved and the walk goes on
    assertHigher("bo", match("Navicula xxyyzz", null, family));
  }

  UsageMatch matchIndexed(String name, String anchor, MatchingMode mode) throws Exception {
    var q = new SimpleNameCached(null, name, Rank.UNRANKED);
    q.setStatus(TaxonomicStatus.ACCEPTED);
    q.setNamesIndexId(NIDX.get(anchor));
    return matcher.match(new SimpleNameClassified<>(q), mode, false);
  }

  /**
   * Dinosauria is no class in the reference, but the query places it in class Reptilia.
   */
  @Test
  public void sameRankClassification() throws Exception {
    assertHigher("re", match("Dinosauria", Rank.CLASS,
      new SimpleNameCached(null, "Reptilia", Rank.CLASS), new SimpleNameCached(null, "Chordata", Rank.PHYLUM)));
    // the name itself at its own rank is no higher taxon
    assertHigher("ch", match("Dinosauria", Rank.CLASS,
      new SimpleNameCached(null, "Dinosauria", Rank.CLASS), new SimpleNameCached(null, "Chordata", Rank.PHYLUM)));
  }

  /**
   * A query without a usable name, like epithets without any genus, can still match its classification.
   */
  @Test
  public void classificationOnly() throws Exception {
    var chordata = new SimpleNameCached(null, "Chordata", Rank.PHYLUM);
    assertHigher("re", matcher.matchClassification(
      List.of(new SimpleNameCached(null, "Reptilia", Rank.CLASS), chordata), MatchingMode.RELAXED, false));
    // unknown lower taxa are skipped
    assertHigher("ch", matcher.matchClassification(
      List.of(new SimpleNameCached(null, "Dinosauria", Rank.ORDER), chordata), MatchingMode.RELAXED, false));
    assertFalse(matcher.matchClassification(List.of(), MatchingMode.RELAXED, false).isMatch());
    assertFalse(matcher.matchClassification(null, MatchingMode.RELAXED, false).isMatch());
    // a classification only gives a higher rank match, which STRICT never does
    var reptiles = List.of(new SimpleNameCached(null, "Reptilia", Rank.CLASS));
    assertFalse(matcher.matchClassification(reptiles, MatchingMode.STRICT, false).isMatch());
  }

  /**
   * A cultivar or breed has no usage of its own, its higher rank is the infraspecific taxon it is a cultivar of.
   * The parser keeps no rank marker next to the cultivar rank, so f. and subsp. are unknown.
   * See https://github.com/gbif/checklistbank/issues/326
   */
  @Test
  public void cultivarOfInfraspecificTaxon() throws Exception {
    assertHigher("ggf", match("Gallus gallus f. domestica (Linnaeus, 1758) 'Sumavanka'", null));
    assertHigher("ggf", match("Gallus gallus f. domestica 'Sumavanka'", null));
    assertHigher("ggf", match("Gallus gallus domestica 'Sumavanka'", null));
    assertHigher("ggs", match("Gallus gallus subsp. domesticus 'Jersey'", null));
    // a cultivar of a species or a genus
    assertHigher("gg", match("Gallus gallus 'Jersey'", null));
    assertHigher("ga", match("Gallus 'Kiese'", null));
    // an unknown infraspecific taxon falls back to the species
    assertHigher("gg", match("Gallus gallus f. xxyyzz 'Sumavanka'", null));
  }

  /**
   * The parser infers the cultivar code for a cultivar, which governs the cultivar epithet only. The genus it derives
   * is a botanical name, so the code must not remove its candidates: Nematanthus Schrad. and Nematanthus Nees.
   * A uninomial of a cultivar is not always a genus either: the parser reads any quoted phrase as a cultivar epithet,
   * also an identification note behind an order.
   * See https://github.com/gbif/checklistbank/issues/326#issuecomment-7613209548
   */
  @Test
  public void cultivarOfUninomial() throws Exception {
    assertHigher("nem", match("Nematanthus 'Carnival'", null, NomCode.CULTIVARS));
    assertHigher("nem", match("Nematanthus 'Carnival'", Rank.CULTIVAR, NomCode.CULTIVARS));
    assertHigher("nem", match("Nematanthus 'Carnival'", null));
    assertHigher("pso", match("Psocodea \"Psocoptera hairy wings\"", null, NomCode.CULTIVARS));
    assertHigher("pso", match("Psocodea 'Psocoptera hairy wings'", null));
  }
}
