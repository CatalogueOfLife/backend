package life.catalogue.matching;

import life.catalogue.api.model.DatasetSettings;
import life.catalogue.api.model.IssueContainer;
import life.catalogue.api.model.SimpleName;
import life.catalogue.api.model.SimpleNameCached;
import life.catalogue.api.vocab.MatchType;
import life.catalogue.api.vocab.MatchingMode;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.interpreter.NameInterpreter;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.matching.nidx.NameIndexFactory;
import life.catalogue.matching.nidx.NamesIndexConfig;

import org.gbif.nameparser.api.Rank;

import java.util.List;
import java.util.Set;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * GBIF's match excludes taxa by key: a candidate that is or sits in an excluded taxon is no candidate, so the next best
 * one can win, also in the higher rank walk.
 */
public class UsageMatcherExcludeTest {
  NameIndex ni;
  MatchingUtils utils;
  UsageMatcher matcher;
  final NameInterpreter interpreter = new NameInterpreter(new DatasetSettings(), true);

  @Before
  public void init() throws Exception {
    ni = NameIndexFactory.build(NamesIndexConfig.memory(512), null, AuthorshipNormalizer.createWithoutAuthormap()).started();
    utils = new MatchingUtils(ni);
    var store = new UsageMatcherMemStore(1);
    add(store, "ani", "Animalia", null, Rank.KINGDOM, null);
    add(store, "fa", "Aidae", null, Rank.FAMILY, "ani");
    add(store, "fb", "Bidae", null, Rank.FAMILY, "ani");
    add(store, "ga", "Aus", "Smith", Rank.GENUS, "fa");
    add(store, "sa", "Aus bus", "Smith", Rank.SPECIES, "ga");
    // a species homonym in two genera of the same name
    add(store, "gx1", "Xus", "Miller", Rank.GENUS, "fa");
    add(store, "gx2", "Xus", "Jones", Rank.GENUS, "fb");
    add(store, "x1", "Xus yus", "Miller", Rank.SPECIES, "gx1");
    add(store, "x2", "Xus yus", "Jones", Rank.SPECIES, "gx2");
    matcher = new UsageMatcher(1, ni, store, false);
  }

  @After
  public void close() throws Exception {
    matcher.close();
    ni.close();
  }

  @Test
  public void nothingExcluded() {
    assertName("sa", match("Aus bus", Set.of()));
    // the homonym cannot be told apart
    assertEquals(MatchType.HIGHERRANK, match("Xus yus", Set.of()).type);
  }

  @Test
  public void excludedUsage() {
    var m = match("Aus bus", Set.of("sa"));
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("ga", m.usage.getId());
  }

  @Test
  public void excludedParent() {
    assertFalse(match("Aus bus", Set.of("fa")).isMatch());
  }

  @Test
  public void excludedHomonym() {
    assertName("x2", match("Xus yus", Set.of("fa")));
  }

  @Test
  public void higherRankWalk() {
    var m = match("Aus zus", Set.of("ga"), new SimpleNameCached(null, "Aidae", Rank.FAMILY));
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("fa", m.usage.getId());
  }

  @Test
  public void classificationOnly() {
    var m = AbstractMatchingJob.interpretAndMatch(SimpleName.sn(null), List.of(new SimpleNameCached(null, "Aus", Rank.GENUS),
      new SimpleNameCached(null, "Aidae", Rank.FAMILY)), new IssueContainer.Simple(), false, MatchingMode.RELAXED,
      Set.of("ga"), interpreter, utils, matcher);
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals("fa", m.usage.getId());
  }

  private static void assertName(String id, UsageMatch m) {
    assertTrue("no match, expected " + id, m.isMatch());
    assertEquals(MatchType.VARIANT, m.type);
    assertEquals(id, m.usage.getId());
  }

  private UsageMatch match(String name, Set<String> exclude, SimpleNameCached... classification) {
    return AbstractMatchingJob.matchQuery(SimpleName.sn(name), List.of(classification), new IssueContainer.Simple(), false,
      MatchingMode.RELAXED, exclude, interpreter, utils, matcher).match();
  }

  private void add(UsageMatcherMemStore store, String id, String name, String authorship, Rank rank, String parent) {
    var sn = new SimpleNameCached(id, name, rank);
    sn.setAuthorship(authorship);
    sn.setParent(parent);
    sn.setStatus(TaxonomicStatus.ACCEPTED);
    sn.applyMatch(ni.match(SimpleName.sn(rank, name, authorship), true, false));
    store.add(sn);
  }
}
