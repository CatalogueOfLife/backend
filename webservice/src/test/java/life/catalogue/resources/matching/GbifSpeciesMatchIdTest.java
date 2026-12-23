package life.catalogue.resources.matching;

import life.catalogue.api.model.Classification;
import life.catalogue.api.model.Dataset;
import life.catalogue.api.vocab.ThreatStatus;
import life.catalogue.matching.sources.MatchingSource;
import life.catalogue.matching.sources.MatchingSourceInfo;
import life.catalogue.matching.sources.MatchingSources;
import life.catalogue.matching.sources.MatchingSources.IdLookup;
import life.catalogue.matching.sources.MatchingSources.Outcome;
import life.catalogue.matching.sources.SourceUsage;
import life.catalogue.resources.matching.gbif.GbifMatchRequest;
import life.catalogue.resources.matching.gbif.GbifNameUsageMatch;
import life.catalogue.resources.matching.gbif.GbifSources;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * The id lookups and IUCN categories of the matching server's GBIF species match, against sources that resolve
 * IPNI ids to the firs of {@link GbifSpeciesMatchResourceTest#firs()}.
 */
public class GbifSpeciesMatchIdTest {
  static final UUID IUCN_KEY = UUID.fromString("19491596-35ae-4a91-9a98-85cf505f1bd3");
  static final MatchingSourceInfo MAIN = info(null, 3, null, "COL", "col:");
  static final MatchingSourceInfo IPNI = info(MatchingSource.Role.IDENTIFIER, 2006, null, "IPNI", "ipni:");
  static final MatchingSourceInfo IUCN = info(MatchingSource.Role.IUCN, 53131, IUCN_KEY, "IUCN", "iucn:");
  static {
    IUCN.iucnCount = 3;
    IPNI.source.prefixToAddToOutput = "urn:lsid:ipni.org:names:";
    IPNI.datasetTitle = "International Plant Names Index";
  }
  static final Map<String, IdLookup> IDS = Map.of(
    "ipni:1", found("1", "S", "Abies alba", "Mill.", "ACCEPTED", null),
    "ipni:2", found("2", "SYN", "Abies pectinata", "DC.", "SYNONYM", "1"),
    "ipni:3", new IdLookup(Outcome.NOT_JOINED, IPNI, "3", new SourceUsage("3", null, "Abies nebrodensis", null, "SPECIES", "ACCEPTED", null)),
    "ipni:4", new IdLookup(Outcome.NOT_UNIQUE, IPNI, "4", null),
    "ipni:9", new IdLookup(Outcome.NOT_FOUND, IPNI, "9", null),
    "col:G", new IdLookup(Outcome.MAIN, MAIN, "G", null),
    "col:nope", new IdLookup(Outcome.MAIN, MAIN, "nope", null)
  );

  GbifSpeciesMatchResource resource;

  static MatchingSourceInfo info(MatchingSource.Role role, int key, UUID gbifKey, String alias, String prefix) {
    var src = new MatchingSource();
    src.key = role == null ? null : key;
    src.roles = role == null ? EnumSet.of(MatchingSource.Role.IDENTIFIER) : EnumSet.of(role);
    src.alias = alias;
    src.recognisedPrefixes = List.of(prefix);
    src.removePrefixForMatching = true;
    var i = new MatchingSourceInfo();
    i.source = src;
    i.clbDatasetKey = key;
    i.datasetKey = gbifKey;
    i.datasetAlias = alias;
    i.nameUsageCount = 10;
    i.matchesToMain = 5;
    return i;
  }

  static IdLookup found(String id, String mainId, String name, String authorship, String status, String parent) {
    return new IdLookup(Outcome.FOUND, IPNI, id, new SourceUsage(id, mainId, name, authorship, "SPECIES", status, parent));
  }

  @Before
  public void init() {
    var d = new Dataset();
    d.setKey(3);
    d.setTitle("Firs");
    GbifSources sources = new GbifSources() {
      @Override
      public IdLookup lookup(String id) {
        return IDS.getOrDefault(id, new IdLookup(Outcome.UNRECOGNISED, null, null, null));
      }

      @Override
      public List<IdLookup> lookupAll(String id) {
        var l = IDS.get(id);
        return l != null && l.usage() != null ? List.of(l) : List.of();
      }

      @Override
      public List<MatchingSources.IucnStatus> iucn(String acceptedId) {
        return acceptedId.equals("S")
          ? List.of(new MatchingSources.IucnStatus(IUCN, ThreatStatus.VULNERABLE, "123"))
          : List.of(new MatchingSources.IucnStatus(IUCN, ThreatStatus.NOT_EVALUATED, null));
      }

      @Override
      public List<MatchingSourceInfo> identifierSources() {
        return List.of(IPNI);
      }

      @Override
      public List<MatchingSourceInfo> iucnSources() {
        return List.of(IUCN);
      }

      @Override
      public long sizeInBytes(MatchingSourceInfo info) {
        return 3 * 1024 * 1024;
      }
    };
    resource = new GbifSpeciesMatchResource(d, GbifSpeciesMatchResourceTest.firs(), GbifSpeciesMatchResourceTest.CHECKLIST, sources);
  }

  GbifNameUsageMatch match(GbifMatchRequest.Builder req) {
    return resource.match(null, req.build(), new Classification());
  }

  static GbifMatchRequest.Builder req() {
    return GbifMatchRequest.builder();
  }

  @Test
  public void taxonID() {
    var m = match(req().taxonID("ipni:1"));
    assertEquals("S", m.usage.key);
    assertEquals("EXACT", m.diagnostics.matchType);
    assertEquals(100, (int) m.diagnostics.confidence);
    assertNull(m.diagnostics.issues);
    var id = m.diagnostics.matchedID;
    assertEquals("urn:lsid:ipni.org:names:1", id.id);
    assertEquals("S", id.mainIndexID);
    assertEquals("2006", id.clbDatasetKey);
    assertEquals("International Plant Names Index", id.datasetTitle);
    assertEquals("Abies alba Mill.", id.scientificName);
    assertEquals("SPECIES", id.rank);
    assertEquals("ACCEPTED", id.status);
    assertEquals(List.of("ipni:1"), id.recognizedVariants);

    // the name agrees
    m = match(req().scientificName("Abies alba").taxonID("ipni:1"));
    assertEquals("S", m.usage.key);
    assertNull(m.diagnostics.issues);
  }

  @Test
  public void synonymIdWithAcceptedName() {
    // a synonym id may come with its accepted name
    var m = match(req().scientificName("Abies alba").taxonID("ipni:2"));
    assertEquals("SYN", m.usage.key);
    assertEquals("S", m.acceptedUsage.key);
    assertNull(m.diagnostics.issues);
  }

  @Test
  public void inconsistent() {
    var m = match(req().scientificName("Pinaceae").taxonID("ipni:1"));
    assertEquals("S", m.usage.key);
    assertEquals(List.of("SCIENTIFIC_NAME_AND_ID_INCONSISTENT", "TAXON_MATCH_NAME_AND_ID_AMBIGUOUS"), m.diagnostics.issues);
  }

  @Test
  public void notFound() {
    var m = match(req().scientificName("Abies alba").taxonID("ipni:9"));
    assertEquals("S", m.usage.key);
    assertNull(m.diagnostics.matchedID);
    assertEquals(List.of("TAXON_ID_NOT_FOUND"), m.diagnostics.issues);

    m = match(req().scientificName("Abies alba").scientificNameID("col:nope"));
    assertEquals("S", m.usage.key);
    assertEquals(List.of("SCIENTIFIC_NAME_ID_NOT_FOUND"), m.diagnostics.issues);
  }

  @Test
  public void ignored() {
    // no source knows the pattern
    var m = match(req().scientificName("Abies alba").taxonID("zzz:1"));
    assertEquals("S", m.usage.key);
    assertEquals(List.of("TAXON_MATCH_TAXON_ID_IGNORED"), m.diagnostics.issues);

    // a bare CLB usage id is no longer taken
    m = match(req().taxonID("S"));
    assertNull(m.usage);
    assertEquals("NONE", m.diagnostics.matchType);
    assertEquals(List.of("TAXON_MATCH_TAXON_ID_IGNORED"), m.diagnostics.issues);

    // not unique in its source
    m = match(req().scientificName("Abies alba").taxonConceptID("ipni:4"));
    assertEquals(List.of("TAXON_MATCH_TAXON_CONCEPT_ID_IGNORED"), m.diagnostics.issues);

    // joined to no usage of the main dataset: the next id is tried and the issue of the first one kept
    m = match(req().scientificName("Abies").taxonID("ipni:3").scientificNameID("ipni:1"));
    assertEquals("S", m.usage.key);
    assertEquals("urn:lsid:ipni.org:names:1", m.diagnostics.matchedID.id);
    assertEquals(List.of("TAXON_MATCH_TAXON_ID_IGNORED", "SCIENTIFIC_NAME_AND_ID_INCONSISTENT", "TAXON_MATCH_NAME_AND_ID_AMBIGUOUS"),
      m.diagnostics.issues);
  }

  @Test
  public void excluded() {
    // an id leading into an excluded taxon is no match
    var m = match(req().taxonID("ipni:1").exclude(Set.of("G")));
    assertNull(m.usage);
    assertEquals(List.of("TAXON_MATCH_TAXON_ID_IGNORED"), m.diagnostics.issues);
  }

  @Test
  public void mainId() {
    var m = match(req().taxonID("col:G"));
    assertEquals("G", m.usage.key);
    assertEquals("EXACT", m.diagnostics.matchType);
    assertEquals("G", m.diagnostics.matchedID.mainIndexID);
    assertEquals("3", m.diagnostics.matchedID.clbDatasetKey);
  }

  @Test
  public void usageKey() {
    // a usageKey wins over everything else
    var m = match(req().usageKey("SYN").scientificName("Pinaceae").taxonID("ipni:1"));
    assertEquals("SYN", m.usage.key);
    assertNull(m.diagnostics.issues);
  }

  @Test
  public void additionalStatus() {
    var m = match(req().scientificName("Abies alba"));
    assertEquals(1, m.additionalStatus.size());
    var st = m.additionalStatus.getFirst();
    assertEquals("53131", st.clbDatasetKey);
    assertEquals(IUCN_KEY.toString(), st.datasetKey);
    assertEquals("IUCN", st.datasetAlias);
    assertEquals("VULNERABLE", st.status);
    assertEquals("VU", st.statusCode);
    assertEquals("123", st.sourceId);

    // a synonym has the category of its accepted name
    m = match(req().scientificName("Abies pectinata"));
    assertEquals("VULNERABLE", m.additionalStatus.getFirst().status);

    m = match(req().scientificName("Abies"));
    st = m.additionalStatus.getFirst();
    assertEquals("NOT_EVALUATED", st.status);
    assertEquals("NE", st.statusCode);
    assertNull(st.sourceId);

    m = match(req().scientificName("Nonsensia"));
    assertNull(m.additionalStatus);
  }

  @Test
  public void metadata() {
    var md = resource.metadata();
    assertEquals(1, md.identifierIndexes.size());
    var ipni = md.identifierIndexes.getFirst();
    assertEquals("2006", ipni.clbDatasetKey);
    assertEquals("IPNI", ipni.datasetAlias);
    assertEquals(3L, (long) ipni.sizeInMB);
    assertEquals(10, (int) ipni.nameUsageCount);
    assertEquals(5L, (long) ipni.matchesToMain);
    assertEquals(1, md.ancillaryIndexes.size());
    var iucn = md.ancillaryIndexes.getFirst();
    assertEquals(IUCN_KEY.toString(), iucn.datasetKey);
    // the taxa given a category, not all usages joined
    assertEquals(3L, (long) iucn.matchesToMain);
  }

  @Test
  public void idEndpoint() {
    var ids = resource.id("ipni:1");
    assertEquals(1, ids.size());
    assertEquals("S", ids.getFirst().mainIndexID);
    assertEquals("urn:lsid:ipni.org:names:1", ids.getFirst().id);
    // not joined, still listed
    ids = resource.id("ipni:3");
    assertEquals(1, ids.size());
    assertNull(ids.getFirst().mainIndexID);
    assertTrue(resource.id("zzz:1").isEmpty());
  }
}
