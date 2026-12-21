package life.catalogue.resources.matching;

import life.catalogue.parser.NameParser;

import life.catalogue.matching.nidx.NameIndexImpl;

import life.catalogue.matching.NameLexicon;

import life.catalogue.api.model.IssueContainer;

import life.catalogue.api.model.Classification;
import life.catalogue.api.model.Dataset;
import life.catalogue.api.model.Name;
import life.catalogue.api.model.NameMatch;
import life.catalogue.api.model.SimpleName;
import life.catalogue.api.model.SimpleNameCached;
import life.catalogue.api.vocab.Environment;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.matching.UsageMatcherMemStore;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.resources.matching.gbif.GbifMatchRequest;
import life.catalogue.resources.matching.gbif.GbifSources;
import life.catalogue.resources.matching.gbif.GbifNameUsageMatch;

import org.gbif.nameparser.api.Rank;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class GbifSpeciesMatchResourceTest {
  static final UUID CHECKLIST = UUID.fromString("7ddf754f-d193-4cc9-b351-99906754a03b");
  // canonical names index ids
  static final Map<String, Integer> NIDX = Map.of(
    "Plantae", 1,
    "Pinaceae", 2,
    "Abies", 3,
    "Abies alba", 4,
    "Abies pectinata", 5,
    "Abies alba subsp. apennina", 6
  );
  GbifSpeciesMatchResource resource;

  static SimpleNameCached usage(String id, String parent, Rank rank, TaxonomicStatus status, String name, String authorship) {
    var u = new SimpleNameCached(id, name, rank);
    u.setParent(parent);
    u.setStatus(status);
    u.setAuthorship(authorship);
    u.setNamesIndexId(NIDX.get(name));
    return u;
  }

  @Before
  public void init() {
    var d = new Dataset();
    d.setKey(3);
    d.setTitle("Firs");
    GbifSources sources = new GbifSources() {
      @Override
      public Set<Environment> environments(String usageId) {
        return usageId.equals("S") ? EnumSet.of(Environment.TERRESTRIAL, Environment.FRESHWATER) : Set.of();
      }
    };
    resource = new GbifSpeciesMatchResource(d, firs(), CHECKLIST, sources);
  }

  /**
   * A matcher of dataset 3 with Abies alba (S), its synonym Abies pectinata (SYN), its genus G, family F and
   * kingdom P and its subspecies SSP.
   */
  static UsageMatcher firs() {
    NameIndex nidx = mock(NameIndex.class);
    when(nidx.match(any(Name.class), anyBoolean(), anyBoolean())).thenAnswer(inv -> {
      Name n = inv.getArgument(0);
      Integer id = NIDX.get(n.getScientificName());
      return id == null ? NameMatch.noMatch() : NameMatch.match(id);
    });
    when(nidx.match(any(SimpleName.class), anyBoolean(), anyBoolean())).thenCallRealMethod();

    var store = lexiconStore(3, NIDX);
    store.add(usage("P", null, Rank.KINGDOM, TaxonomicStatus.ACCEPTED, "Plantae", null));
    store.add(usage("F", "P", Rank.FAMILY, TaxonomicStatus.ACCEPTED, "Pinaceae", null));
    store.add(usage("G", "F", Rank.GENUS, TaxonomicStatus.ACCEPTED, "Abies", "Mill."));
    store.add(usage("S", "G", Rank.SPECIES, TaxonomicStatus.ACCEPTED, "Abies alba", "Mill."));
    store.add(usage("SYN", "S", Rank.SPECIES, TaxonomicStatus.SYNONYM, "Abies pectinata", "DC."));
    store.add(usage("SSP", "S", Rank.SUBSPECIES, TaxonomicStatus.ACCEPTED, "Abies alba subsp. apennina", "Brullo et al."));
    return new UsageMatcher(3, nidx, store, true);
  }

  /**
   * A heap store with a lexicon of the given names, as the mocked names index has no store to build one from.
   */
  static UsageMatcherMemStore lexiconStore(int datasetKey, Map<String, Integer> nidx) {
    var keys = nidx.entrySet().stream()
      .map(e -> Map.entry(e.getValue(), NameIndexImpl.key(NameParser.PARSER.parse(e.getKey(), Rank.UNRANKED, null, IssueContainer.VOID)
        .orElseThrow().getName())))
      .toList();
    var lexicon = NameLexicon.heap(keys);
    return new UsageMatcherMemStore(datasetKey) {
      @Override
      public NameLexicon lexicon() {
        return lexicon;
      }
    };
  }

  GbifNameUsageMatch match(String name, boolean strict) {
    return resource.match(null, GbifMatchRequest.builder().scientificName(name).strict(strict).build(), new Classification());
  }

  @Test
  public void exact() {
    var m = match("Abies alba Mill.", false);
    assertEquals("S", m.usage.key);
    assertEquals("EXACT", m.diagnostics.matchType);
    assertEquals(List.of("P", "F", "G", "S"), m.classification.stream().map(rn -> rn.key).toList());
  }

  /**
   * The matching server matches a misspelt name fuzzily unless strict, like matching-ws.
   */
  @Test
  public void fuzzy() {
    var m = match("Abies pectinta", false);
    assertEquals("SYN", m.usage.key);
    assertEquals("S", m.acceptedUsage.key);
    assertEquals("VARIANT", m.diagnostics.matchType);
    assertTrue(m.diagnostics.confidence <= 95);
    assertTrue(m.diagnostics.confidence >= 80);
    assertEquals("fuzzy match of 1 edit", m.diagnostics.note);

    m = match("Abies pectinta", true);
    assertNull(m.usage);
    assertEquals("NONE", m.diagnostics.matchType);
  }

  @Test
  public void synonym() {
    var m = match("Abies pectinata", false);
    assertEquals("SYN", m.usage.key);
    assertTrue(m.synonym);
    assertEquals("S", m.acceptedUsage.key);
  }

  @Test
  public void strict() {
    var m = match("Abies nordmanniana", false);
    assertEquals("G", m.usage.key);
    assertEquals("HIGHERRANK", m.diagnostics.matchType);

    m = match("Abies nordmanniana", true);
    assertNull(m.usage);
    assertEquals("NONE", m.diagnostics.matchType);
  }

  @Test
  public void epithets() {
    var m = resource.match(null, GbifMatchRequest.builder().genericName("Abies").specificEpithet(" alba ").build(), new Classification());
    assertEquals("S", m.usage.key);

    // an abbreviated genus is expanded by the classification
    var cl = new Classification();
    cl.setGenus("Abies");
    m = resource.match(null, GbifMatchRequest.builder().scientificName("A. alba").build(), cl);
    assertEquals("S", m.usage.key);
    assertEquals("EXACT", m.diagnostics.matchType);
  }

  @Test
  public void gbifParamNames() {
    // GBIF's scientificNameAuthorship + taxonRank, the CLB names authorship + rank are aliases
    var m = resource.match(null, GbifMatchRequest.builder().scientificName("Abies alba").scientificNameAuthorship("Mill.").taxonRank("species").build(), new Classification());
    assertEquals("S", m.usage.key);
    assertEquals("EXACT", m.diagnostics.matchType);

    m = resource.match(null, GbifMatchRequest.builder().scientificName("Abies alba").authorship("Mill.").verbatimTaxonRank("species").rank("genus").build(), new Classification());
    assertEquals("S", m.usage.key);
    assertEquals("EXACT", m.diagnostics.matchType);

    // verbatimTaxonRank is used when taxonRank is missing: a genus rank does not fit the species name,
    // so the name is matched again with its parsed rank
    m = resource.match(null, GbifMatchRequest.builder().scientificName("Abies alba").scientificNameAuthorship("Mill.").verbatimTaxonRank("genus").build(), new Classification());
    assertEquals("S", m.usage.key);
    assertTrue(m.diagnostics.note.contains("taxonRank genus ignored"));

    // a strict match keeps the supplied rank
    m = resource.match(null, GbifMatchRequest.builder().scientificName("Abies alba").scientificNameAuthorship("Mill.").verbatimTaxonRank("genus").strict(true).build(), new Classification());
    assertNull(m.usage);
    assertEquals("NONE", m.diagnostics.matchType);
  }

  @Test
  public void usageKey() {
    var m = resource.match(null, GbifMatchRequest.builder().usageKey("SYN").build(), null);
    assertEquals("SYN", m.usage.key);
    assertEquals("EXACT", m.diagnostics.matchType);
    assertEquals("S", m.acceptedUsage.key);

    m = resource.match(null, GbifMatchRequest.builder().taxonID("nope").build(), null);
    assertNull(m.usage);
    assertEquals("NONE", m.diagnostics.matchType);
  }

  @Test
  public void environments() {
    var m = match("Abies alba", false);
    assertEquals(List.of("FRESHWATER", "TERRESTRIAL"), m.environments);
    // a synonym has those of its accepted name
    m = match("Abies pectinata", false);
    assertEquals(List.of("FRESHWATER", "TERRESTRIAL"), m.environments);
    m = match("Abies", false);
    assertNull(m.environments);
  }

  @Test
  public void exclude() {
    var m = resource.match(null, GbifMatchRequest.builder().scientificName("Abies alba").exclude(Set.of("S")).build(), null);
    assertEquals("G", m.usage.key);
    assertEquals("HIGHERRANK", m.diagnostics.matchType);

    // excluding a taxon excludes everything placed within it
    m = resource.match(null, GbifMatchRequest.builder().scientificName("Abies pectinata").exclude(Set.of("G")).build(), null);
    assertNull(m.usage);
    assertEquals("NONE", m.diagnostics.matchType);
  }

  @Test
  public void checklistKey() {
    var m = resource.match(CHECKLIST, GbifMatchRequest.builder().scientificName("Abies").build(), new Classification());
    assertEquals("G", m.usage.key);
    assertThrows(IllegalArgumentException.class,
      () -> resource.match(UUID.randomUUID(), GbifMatchRequest.builder().scientificName("Abies").build(), new Classification())
    );
  }

  GbifNameUsageMatch match(String name, String taxonRank, String specificEpithet, Classification cl) {
    return resource.match(null, GbifMatchRequest.builder().scientificName(name).taxonRank(taxonRank).specificEpithet(specificEpithet).build(), cl);
  }

  @Test
  public void missingName() {
    var m = match(null, false);
    assertNull(m.usage);
    assertEquals("NONE", m.diagnostics.matchType);
  }

  @Test
  public void classificationOnly() {
    // GBIF matches the lowest taxon of the classification when there is no name
    var cl = new Classification();
    cl.setKingdom("Plantae");
    cl.setFamily("Pinaceae");
    var m = match(null, null, null, cl);
    assertEquals("F", m.usage.key);
    assertEquals("EXACT", m.diagnostics.matchType);
  }

  @Test
  public void epithetWithoutGenus() {
    // like GBIF an epithet without any genus only matches the classification, as a higher rank
    var cl = new Classification();
    cl.setKingdom("Plantae");
    cl.setFamily("Pinaceae");
    var m = match(null, null, "Pinaceae", cl);
    assertEquals("F", m.usage.key);
    assertEquals("HIGHERRANK", m.diagnostics.matchType);

    m = resource.match(null, GbifMatchRequest.builder().specificEpithet("Pinaceae").strict(true).build(), cl);
    assertNull(m.usage);
    assertEquals("NONE", m.diagnostics.matchType);
  }

  @Test
  public void kingdomConflict() {
    // like GBIF a plant filed under animals matches unless strict
    var cl = new Classification();
    cl.setKingdom("Animalia");
    var m = match("Abies alba", null, null, cl);
    assertEquals("S", m.usage.key);

    m = resource.match(null, GbifMatchRequest.builder().scientificName("Abies alba").strict(true).build(), cl);
    assertNull(m.usage);
    assertEquals("NONE", m.diagnostics.matchType);
  }

  @Test
  public void epithetWithClassificationGenus() {
    var cl = new Classification();
    cl.setFamily("Pinaceae");
    cl.setGenus("Abies");
    var m = match(null, null, "alba", cl);
    assertEquals("S", m.usage.key);
  }

  @Test
  public void authorlessIsExact() {
    var m = match("Abies alba", false);
    assertEquals("S", m.usage.key);
    assertEquals("EXACT", m.diagnostics.matchType);
    assertEquals(100, (int) m.diagnostics.confidence);
  }

  @Test
  public void contradictingRank() {
    // a subspecies sent as SPECIES, as many GBIF occurrences do
    var m = match("Abies alba subsp. apennina", "species", null, new Classification());
    assertEquals("SSP", m.usage.key);
    assertEquals("EXACT", m.diagnostics.matchType);
    assertTrue(m.diagnostics.note.contains("taxonRank species ignored"));

    // a genus sent as SPECIES
    m = match("Abies", "species", null, new Classification());
    assertEquals("G", m.usage.key);
    assertTrue(m.diagnostics.note.contains("taxonRank species ignored"));

    // a rank the name does not contradict is never retried, e.g. a species with a wrong author stays HIGHERRANK
    m = match("Abies alba Linnaeus", "species", null, new Classification());
    assertEquals("HIGHERRANK", m.diagnostics.matchType);
    assertNull(m.diagnostics.note);

    // a fitting rank is left alone
    m = match("Abies alba", "species", null, new Classification());
    assertEquals("S", m.usage.key);
    assertNull(m.diagnostics.note);
  }

  @Test
  public void metadata() {
    var md = resource.metadata();
    assertEquals("3", md.mainIndex.clbDatasetKey);
    assertEquals(CHECKLIST.toString(), md.mainIndex.datasetKey);
    assertEquals("Firs", md.mainIndex.datasetTitle);
    assertEquals(6, (int) md.mainIndex.nameUsageCount);
  }
}
