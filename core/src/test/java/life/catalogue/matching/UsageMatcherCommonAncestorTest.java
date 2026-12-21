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

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * Candidates of a name that cannot be told apart, or that all contradict the query's authorship, still share a
 * placement: the deepest usage all of them sit in is a higher rank match whichever of them the query meant.
 * See docs/2026-12-21-homonym-common-ancestor.md
 */
public class UsageMatcherCommonAncestorTest {
  NameIndex ni;
  MatchingUtils utils;
  UsageMatcher matcher;
  final NameInterpreter interpreter = new NameInterpreter(new DatasetSettings(), true);

  @Before
  public void init() throws Exception {
    ni = NameIndexFactory.build(NamesIndexConfig.memory(512), null, AuthorshipNormalizer.createWithoutAuthormap()).started();
    utils = new MatchingUtils(ni);
    var store = new UsageMatcherMemStore(1);
    add(store, "euk", "Eukaryota", null, Rank.DOMAIN, null, TaxonomicStatus.ACCEPTED);
    add(store, "ani", "Animalia", null, Rank.KINGDOM, "euk", TaxonomicStatus.ACCEPTED);
    add(store, "pla", "Plantae", null, Rank.KINGDOM, "euk", TaxonomicStatus.ACCEPTED);
    // a genus with a duplicate, two species of different authors in one of them
    add(store, "bra", "Branchiopoda", null, Rank.CLASS, "ani", TaxonomicStatus.ACCEPTED);
    add(store, "eurf", "Eurycercidae", "Kurz, 1875", Rank.FAMILY, "bra", TaxonomicStatus.ACCEPTED);
    add(store, "eur1", "Eurycercus", "Baird, 1843", Rank.GENUS, "eurf", TaxonomicStatus.ACCEPTED);
    add(store, "eur2", "Eurycercus", "O.F. Müller, 1785", Rank.GENUS, "bra", TaxonomicStatus.ACCEPTED);
    add(store, "el1", "Eurycercus lamellatus", "(O. F. Müller, 1776)", Rank.SPECIES, "eur1", TaxonomicStatus.ACCEPTED);
    add(store, "el2", "Eurycercus lamellatus", "A.F.M.", Rank.SPECIES, "eur1", TaxonomicStatus.ACCEPTED);
    // a plant genus that is also a bird genus, an accepted species and a synonym of the same name in the plant genus
    add(store, "car", "Caryophyllaceae", "Juss.", Rank.FAMILY, "pla", TaxonomicStatus.ACCEPTED);
    add(store, "ar1", "Arenaria", "L.", Rank.GENUS, "car", TaxonomicStatus.ACCEPTED);
    add(store, "as1", "Arenaria serpyllifolia", "L.", Rank.SPECIES, "ar1", TaxonomicStatus.ACCEPTED);
    add(store, "an", "Arenaria nevadensis", "Boiss. & Reut.", Rank.SPECIES, "ar1", TaxonomicStatus.ACCEPTED);
    add(store, "as2", "Arenaria serpyllifolia", "Bourg. ex Willk. & Lange", Rank.SPECIES, "an", TaxonomicStatus.SYNONYM);
    add(store, "sco", "Scolopacidae", "Rafinesque, 1815", Rank.FAMILY, "ani", TaxonomicStatus.ACCEPTED);
    add(store, "ar2", "Arenaria", "Brisson, 1760", Rank.GENUS, "sco", TaxonomicStatus.ACCEPTED);
    // the species homonyms sit in one genus, the query's classification places their genus name elsewhere
    add(store, "ce1", "Cerastium", "L.", Rank.GENUS, "car", TaxonomicStatus.ACCEPTED);
    add(store, "ca1", "Cerastium alpinum", "L.", Rank.SPECIES, "ce1", TaxonomicStatus.ACCEPTED);
    add(store, "ca2", "Cerastium alpinum", "Smith", Rank.SPECIES, "ce1", TaxonomicStatus.ACCEPTED);
    add(store, "bor", "Boraginaceae", "Juss.", Rank.FAMILY, "pla", TaxonomicStatus.ACCEPTED);
    add(store, "ce2", "Cerastium", "Foo", Rank.GENUS, "bor", TaxonomicStatus.ACCEPTED);
    // two synonyms of one accepted species
    add(store, "ona", "Onagraceae", "Juss.", Rank.FAMILY, "pla", TaxonomicStatus.ACCEPTED);
    add(store, "chg", "Chamaenerion", "Ség.", Rank.GENUS, "ona", TaxonomicStatus.ACCEPTED);
    add(store, "cha", "Chamaenerion angustifolium", "(L.) Scop.", Rank.SPECIES, "chg", TaxonomicStatus.ACCEPTED);
    add(store, "ch1", "Chamerion angustifolium", "(L.) Holub", Rank.SPECIES, "cha", TaxonomicStatus.SYNONYM);
    add(store, "ch2", "Chamerion angustifolium", "(L.) Raf.", Rank.SPECIES, "cha", TaxonomicStatus.SYNONYM);
    matcher = new UsageMatcher(1, ni, store, false);
  }

  @After
  public void close() throws Exception {
    matcher.close();
    ni.close();
  }

  @Test
  public void unresolvedHomonymGetsCommonGenus() {
    // the genus name is ambiguous itself and the query has no classification, so the name walk finds nothing
    assertHigherRank("eur1", match("Eurycercus lamellatus"));
  }

  @Test
  public void contradictedCandidatesGetCommonGenus() {
    // (Groupe) is read as a basionym author, which contradicts L. and the synonym's authorship alike
    assertHigherRank("ar1", match("Arenaria serpyllifolia (Groupe)"));
  }

  @Test
  public void acceptedTaxonIsNoAncestor() {
    // a synonym stands for its accepted taxon, which is no higher rank of the name: the genus of it is
    assertHigherRank("chg", match("Chamerion angustifolium Smith"));
  }

  @Test
  public void conflictWalkWins() {
    // the candidates share Cerastium L., the walk follows the classification to the genus Cerastium in Boraginaceae
    assertHigherRank("ce2", match("Cerastium alpinum", new SimpleNameCached(null, "Boraginaceae", Rank.FAMILY)));
  }

  @Test
  public void noAncestorAcrossKingdoms() {
    // the plant and the bird genus only share Eukaryota
    var m = match("Arenaria");
    assertFalse(m.isMatch());
  }

  @Test
  public void groupConflictDropsCandidates() {
    // the plant candidates conflict with Animalia, so only the walk is left
    assertHigherRank("ar2", match("Arenaria serpyllifolia (Groupe)", new SimpleNameCached(null, "Animalia", Rank.KINGDOM)));
  }

  @Test
  public void internalUnchanged() throws Exception {
    // ChecklistBank's own matching keeps refusing what it cannot tell apart
    var snc = AbstractMatchingJob.interpret(SimpleName.sn("Eurycercus lamellatus"), List.of(), new IssueContainer.Simple(),
      interpreter, utils).orElseThrow();
    var m = matcher.match(snc, false, false, true);
    assertFalse(m.isMatch());
  }

  @Test
  public void strictUnchanged() {
    var m = AbstractMatchingJob.matchQuery(SimpleName.sn("Eurycercus lamellatus"), List.of(), new IssueContainer.Simple(),
      false, MatchingMode.STRICT, interpreter, utils, matcher).match();
    assertFalse(m.isMatch());
  }

  private static void assertHigherRank(String id, UsageMatch m) {
    assertTrue("no match, expected " + id, m.isMatch());
    assertEquals(MatchType.HIGHERRANK, m.type);
    assertEquals(id, m.usage.getId());
  }

  private UsageMatch match(String name, SimpleNameCached... classification) {
    return AbstractMatchingJob.matchQuery(SimpleName.sn(name), List.of(classification), new IssueContainer.Simple(), false,
      MatchingMode.RELAXED, interpreter, utils, matcher).match();
  }

  private void add(UsageMatcherMemStore store, String id, String name, String authorship, Rank rank, String parent,
                   TaxonomicStatus status) {
    var sn = new SimpleNameCached(id, name, rank);
    sn.setAuthorship(authorship);
    sn.setParent(parent);
    sn.setStatus(status);
    sn.applyMatch(ni.match(SimpleName.sn(rank, name, authorship), true, false));
    store.add(sn);
  }
}
