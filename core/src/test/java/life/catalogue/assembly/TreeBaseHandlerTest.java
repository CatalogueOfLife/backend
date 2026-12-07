package life.catalogue.assembly;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.EntityType;
import life.catalogue.api.vocab.Environment;
import life.catalogue.api.vocab.IgnoreReason;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.TaxonMapper;
import life.catalogue.db.mapper.VerbatimRecordMapper;
import life.catalogue.db.mapper.VerbatimSourceMapper;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.parser.NameParser;
import life.catalogue.release.UsageIdGen;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.Rank;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.junit.MockitoJUnitRunner;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@RunWith(MockitoJUnitRunner.class)
public class TreeBaseHandlerTest {

  SqlSessionFactory factory;
  VerbatimRecordMapper vrm;

  @Before
  public void setup() throws Exception {
    TaxonMapper tm = mock(TaxonMapper.class);
    DatasetMapper dm = mock(DatasetMapper.class);
    VerbatimSourceMapper vsm = mock(VerbatimSourceMapper.class);
    when(vsm.getMaxID(anyInt())).thenReturn(1);

    SqlSession session = mock(SqlSession.class);
    when(session.getMapper(TaxonMapper.class)).thenReturn(tm);
    when(session.getMapper(DatasetMapper.class)).thenReturn(dm);
    when(session.getMapper(VerbatimSourceMapper.class)).thenReturn(vsm);
    vrm = mock(VerbatimRecordMapper.class);
    when(session.getMapper(VerbatimRecordMapper.class)).thenReturn(vrm);

    factory = mock(SqlSessionFactory.class);
    when(factory.openSession(anyBoolean())).thenReturn(session);
    when(factory.openSession(any(ExecutorType.class), anyBoolean())).thenReturn(session);
  }

  @Test
  public void applyDecision() {
    TreeBaseHandler h = new UselessHandler();
    Name n = Name.newBuilder().build();
    NameUsageBase u = new Synonym(n);
    final var orig = u.copy();

    EditorialDecision d = new EditorialDecision();
    d.setMode(EditorialDecision.Mode.UPDATE);

    assertEquals(orig, h.applyDecision(u, d).usage);

    d.setStatus(TaxonomicStatus.ACCEPTED);
    var updtd = h.applyDecision(u, d);
    assertNotEquals(orig, updtd);
    assertTrue(updtd.usage instanceof Taxon);
    assertEquals(TaxonomicStatus.ACCEPTED, updtd.usage.getStatus());
  }

  /**
   * A decision changing the name parses its scientific name together with its own authorship,
   * and keeps that authorship as the editor wrote it.
   */
  @Test
  public void applyDecisionName() {
    // a changed name is matched again
    TreeBaseHandler h = new UselessHandler(1, null, factory, mock(NameIndex.class), 0, SECTOR, null, null, null, null);
    EditorialDecision d = new EditorialDecision();
    d.setMode(EditorialDecision.Mode.UPDATE);
    d.setName(Name.newBuilder().scientificName("Abies alba").authorship("(L.)  Mill.").build());

    Name n = h.applyDecision(new Taxon(Name.newBuilder().scientificName("Abies albus").authorship("Smith").build()), d).usage.getName();
    assertEquals("Abies alba", n.getScientificName());
    assertEquals("(L.)  Mill.", n.getAuthorship());
    assertEquals(List.of("Mill."), n.getCombinationAuthorship().getAuthors());
    assertEquals(List.of("L."), n.getBasionymAuthorship().getAuthors());
    assertEquals("alba", n.getSpecificEpithet());

    // an authorship that only comes in the name string is kept
    d.setName(Name.newBuilder().scientificName("Abies alba Mill.").build());
    n = h.applyDecision(new Taxon(Name.newBuilder().scientificName("Abies albus").authorship("Smith").build()), d).usage.getName();
    assertEquals("Abies alba", n.getScientificName());
    assertEquals("Mill.", n.getAuthorship());
    assertEquals(List.of("Mill."), n.getCombinationAuthorship().getAuthors());

    // a blank name changes nothing but the authorship
    d.setName(Name.newBuilder().scientificName(" ").authorship("Mill.").build());
    n = h.applyDecision(new Taxon(Name.newBuilder().scientificName("Abies alba").authorship("Smith").build()), d).usage.getName();
    assertEquals("Abies alba", n.getScientificName());
    assertEquals("Mill.", n.getAuthorship());
  }

  /**
   * A decision declaring a name not to be parsed drops the atoms of the parsed source name,
   * https://github.com/CatalogueOfLife/checklistbank/issues/1769
   */
  @Test
  public void applyDecisionUnparsedType() {
    TreeBaseHandler h = new UselessHandler(1, null, factory, mock(NameIndex.class), 0, SECTOR, null, null, null, null);
    EditorialDecision d = new EditorialDecision();
    d.setMode(EditorialDecision.Mode.UPDATE);
    d.setName(Name.newBuilder().type(NameType.OTHER).rank(Rank.UNRANKED).build());

    Name src = NameParser.PARSER.parse("Large mammal", null, Rank.UNRANKED, null, IssueContainer.VOID).get().getName();
    assertEquals("Large", src.getGenus());
    Name n = h.applyDecision(new Taxon(src), d).usage.getName();
    assertEquals(NameType.OTHER, n.getType());
    assertEquals(Rank.UNRANKED, n.getRank());
    assertEquals("Large mammal", n.getScientificName());
    assertEquals("Large mammal", n.getLabel());
    assertFalse(n.isParsed());

    // a new name declared other is not parsed either
    d.setName(Name.newBuilder().scientificName("Medium mammal").type(NameType.OTHER).build());
    n = h.applyDecision(new Taxon(src), d).usage.getName();
    assertEquals(NameType.OTHER, n.getType());
    assertEquals("Medium mammal", n.getScientificName());
    assertFalse(n.isParsed());
  }

  /**
   * A decision always carries an environment set, empty unless it changes environments.
   * Changing only the status must keep the environments of the taxon.
   */
  @Test
  public void applyDecisionEnvironments() {
    TreeBaseHandler h = new UselessHandler();
    Taxon t = new Taxon(Name.newBuilder().build());
    t.setStatus(TaxonomicStatus.ACCEPTED);
    t.setEnvironments(EnumSet.of(Environment.MARINE));

    EditorialDecision d = new EditorialDecision();
    d.setMode(EditorialDecision.Mode.UPDATE);
    d.setStatus(TaxonomicStatus.PROVISIONALLY_ACCEPTED);
    var updtd = (Taxon) h.applyDecision(t, d).usage;
    assertEquals(TaxonomicStatus.PROVISIONALLY_ACCEPTED, updtd.getStatus());
    assertEquals(EnumSet.of(Environment.MARINE), updtd.getEnvironments());

    d.setEnvironments(EnumSet.of(Environment.FRESHWATER));
    updtd = (Taxon) h.applyDecision(t, d).usage;
    assertEquals(EnumSet.of(Environment.FRESHWATER), updtd.getEnvironments());
  }

  private static final int SOURCE = 1000;

  private static Sector blockingSector() {
    var s = Sector.newBuilder()
      .id(11)
      .datasetKey(3)
      .subjectDatasetKey(SOURCE)
      .entities(Set.of(EntityType.ANY))
      .ranks(Set.of())
      .build();
    s.getSettings().setBlockedNames(Set.of("Aus bus"));
    s.getSettings().setBlockedNamePatterns(Set.of("^Incertae"));
    s.getSettings().setIssueExclusion(EnumSet.of(Issue.DOUBTFUL_NAME));
    return s;
  }

  private UselessHandler blockingHandler() {
    return new UselessHandler(1, Map.of(), factory, null, 0, blockingSector(), null, null, null, null);
  }

  private static Taxon taxon(String id, String sciname, Integer verbatimKey) {
    Name n = Name.newBuilder()
      .scientificName(sciname)
      .rank(Rank.SPECIES)
      .type(NameType.SCIENTIFIC)
      .verbatimKey(verbatimKey)
      .build();
    Taxon t = new Taxon(n);
    t.setId(id);
    t.setStatus(TaxonomicStatus.ACCEPTED);
    return t;
  }

  /**
   * Blocked names apply to every tree sync, not only merges, and count like any other filter:
   * a blocked accepted name takes its synonyms with it.
   */
  @Test
  public void blockedNamesAreIgnoredAndCounted() {
    var h = blockingHandler();
    assertTrue(h.ignoreUsage(taxon("t1", "Aus bus", null), null, IssueContainer.VOID, false));
    assertTrue(h.ignoreUsage(taxon("t2", "Incertae sedis", null), null, IssueContainer.VOID, false));
    assertFalse(h.ignoreUsage(taxon("t3", "Aus cus", null), null, IssueContainer.VOID, false));
    assertEquals(2, (int) h.ignoredCounter.get(IgnoreReason.BLOCKED_NAME));

    Synonym syn = new Synonym(Name.newBuilder().scientificName("Aus bes").rank(Rank.SPECIES).type(NameType.SCIENTIFIC).build());
    syn.setId("s1");
    syn.setParentId("t1");
    syn.setStatus(TaxonomicStatus.SYNONYM);
    assertTrue(h.ignoreUsage(syn, null, IssueContainer.VOID, false));
    assertEquals(1, (int) h.ignoredCounter.get(IgnoreReason.IGNORED_PARENT));
  }

  /**
   * Excluded issues are looked up on the source name's verbatim record and never leak into the caller's issues,
   * which a kept usage would persist.
   */
  @Test
  public void excludedSourceIssues() {
    when(vrm.getIssues(any())).thenAnswer(inv -> {
      DSID<Integer> key = inv.getArgument(0);
      assertEquals(SOURCE, (int) key.getDatasetKey());
      var ic = IssueContainer.simple();
      ic.add(key.getId() == 7 ? Issue.DOUBTFUL_NAME : Issue.PARTIALLY_PARSABLE_NAME);
      return ic;
    });
    var h = blockingHandler();
    var issues = IssueContainer.simple();
    assertTrue(h.ignoreUsage(taxon("t1", "Cus dus", 7), null, issues, false));
    assertFalse(h.ignoreUsage(taxon("t2", "Dus eus", 8), null, issues, false));
    assertFalse(h.ignoreUsage(taxon("t3", "Eus fus", null), null, issues, false));
    assertFalse(issues.hasIssues());
    assertEquals(1, (int) h.ignoredCounter.get(IgnoreReason.ISSUE_EXCLUSION));
  }

  @Test
  public void reviewedDecisionOverridesExclusions() {
    var d = new EditorialDecision();
    d.setMode(EditorialDecision.Mode.REVIEWED);
    var h = blockingHandler();
    assertFalse(h.ignoreUsage(taxon("t1", "Aus bus", 7), d, IssueContainer.VOID, false));
    verifyNoInteractions(vrm);
  }

  /**
   * Usages with an excluded taxonomic status are skipped and counted, an excluded taxon takes its synonyms along.
   * https://github.com/CatalogueOfLife/checklistbank/issues/1685
   */
  @Test
  public void excludedTaxonomicStatus() {
    var s = blockingSector();
    s.getSettings().setTaxonomicStatusExclusion(EnumSet.of(TaxonomicStatus.PROVISIONALLY_ACCEPTED, TaxonomicStatus.MISAPPLIED));
    var h = new UselessHandler(1, Map.of(), factory, null, 0, s, null, null, null, null);

    var prov = taxon("t1", "Cus dus", null);
    prov.setStatus(TaxonomicStatus.PROVISIONALLY_ACCEPTED);
    assertTrue(h.ignoreUsage(prov, null, IssueContainer.VOID, false));
    assertFalse(h.ignoreUsage(taxon("t2", "Dus eus", null), null, IssueContainer.VOID, false));

    assertTrue(h.ignoreUsage(synonym("s1", "Cus des", "t1", TaxonomicStatus.SYNONYM), null, IssueContainer.VOID, false));
    assertTrue(h.ignoreUsage(synonym("s2", "Dus fus", "t2", TaxonomicStatus.MISAPPLIED), null, IssueContainer.VOID, false));
    assertFalse(h.ignoreUsage(synonym("s3", "Dus gus", "t2", TaxonomicStatus.SYNONYM), null, IssueContainer.VOID, false));

    var d = new EditorialDecision();
    d.setMode(EditorialDecision.Mode.REVIEWED);
    assertFalse(h.ignoreUsage(synonym("s4", "Dus hus", "t2", TaxonomicStatus.MISAPPLIED), d, IssueContainer.VOID, false));

    assertEquals(2, (int) h.ignoredCounter.get(IgnoreReason.TAXONOMIC_STATUS));
    assertEquals(1, (int) h.ignoredCounter.get(IgnoreReason.IGNORED_PARENT));
  }

  private static Synonym synonym(String id, String sciname, String parentId, TaxonomicStatus status) {
    Synonym syn = new Synonym(Name.newBuilder().scientificName(sciname).rank(Rank.SPECIES).type(NameType.SCIENTIFIC).build());
    syn.setId(id);
    syn.setParentId(parentId);
    syn.setStatus(status);
    return syn;
  }

  private static final Sector SECTOR = Sector.newBuilder()
    .id(10)
    .entities(Set.of(EntityType.ANY))
    .ranks(Set.copyOf(Rank.DWC_RANKS))
    .build();
  class UselessHandler extends TreeBaseHandler {

    public UselessHandler() {
      super(1, null, factory, null, 0, SECTOR, null, null, null, null);
    }

    public UselessHandler(int targetDatasetKey, Map<String, EditorialDecision> decisions, SqlSessionFactory factory, NameIndex nameIndex, int user, Sector sector, SectorImport state, Supplier<String> nameIdGen, Supplier<String> typeMaterialIdGen, UsageIdGen usageIdGen) {
      super(targetDatasetKey, decisions, factory, nameIndex, user, sector, state, nameIdGen, typeMaterialIdGen, usageIdGen);
    }

    @Override
    protected List<EditorialDecision> findParentDecisions(String taxonID) {
      return Collections.emptyList();
    }

    @Override
    protected Usage findExisting(Name n, Usage parent) {
      return null;
    }

    @Override
    protected void cacheImplicit(Taxon t) {

    }

    @Override
    public void acceptThrows(NameUsageBase obj) throws InterruptedException {

    }

    @Override
    public boolean hasThrown() {
      return false;
    }

    @Override
    public void copyRelations() {

    }

    @Override
    public Map<IgnoreReason, Integer> getIgnoredCounter() {
      return null;
    }

    @Override
    public int getDecisionCounter() {
      return 0;
    }
  }
}