package life.catalogue.importer.txttree;

import life.catalogue.api.model.DatasetSettings;
import life.catalogue.api.model.VerbatimRecord;
import life.catalogue.api.vocab.Environment;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.terms.TxtTreeTerm;
import life.catalogue.common.collection.CountMap;
import life.catalogue.dao.ReferenceFactory;
import life.catalogue.importer.InserterBaseTest;
import life.catalogue.importer.DataInserter;
import life.catalogue.importer.store.model.UsageData;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.Rank;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.Test;


import static org.junit.Assert.*;

public class TxtTreeInserterTest extends InserterBaseTest {

  @Override
  public DataInserter newInserter(Path resource, DatasetSettings settings) throws IOException {
    refFactory = new ReferenceFactory(d.getKey(), store.references(), null);
    return new TxtTreeInserter(store, resource, settings, refFactory);
  }

  @Test
  public void badRanks() throws Exception {
    DataInserter ins = setup("/txtree/4");
    ins.insertAll();
    CountMap<Issue> issues = new CountMap<>();
    for (var v : store.verbatimList()) {
      for (var iss : v.getIssues()) {
        issues.inc(iss);
      }
    }
    assertEquals(2, issues.size());
    assertEquals(1, (int) issues.get(Issue.GEOTIME_INVALID));
    assertEquals(1, (int) issues.get(Issue.RANK_INVALID));
  }

  @Test
  public void uniqueIDs() throws Exception {
    DataInserter ins = setup("/txtree/5");
    ins.insertAll();
    CountMap<Issue> issues = new CountMap<>();
    for (var v : store.verbatimList()) {
      for (var iss : v.getIssues()) {
        issues.inc(iss);
      }
    }
    assertEquals(2, issues.size());
    assertEquals(2, (int) issues.get(Issue.ID_NOT_UNIQUE));
    assertEquals(1, (int) issues.get(Issue.RANK_INVALID));
  }

  @Test
  public void test2() throws Exception {
    DataInserter ins = setup("/txtree/2");
    ins.insertAll();

    UsageData u = store.usageWithName("13");
    assertNotNull(u.getVerbatimKey());
    VerbatimRecord v = store.getVerbatim(u.getVerbatimKey());
    assertEquals("6", v.get(TxtTreeTerm.indent));
    assertEquals("Acer negundo var. californicum (Torr. & Gray) Sarg. [variety]", v.get(TxtTreeTerm.content));
    assertEquals("Acer negundo var. californicum", u.usage.getName().getScientificName());
    assertEquals("Acer", u.usage.getName().getGenus());
    assertEquals("negundo", u.usage.getName().getSpecificEpithet());
    assertEquals("californicum", u.usage.getName().getInfraspecificEpithet());
    assertEquals(Rank.VARIETY, u.usage.getName().getRank());
    assertEquals("(Torr. & Gray) Sarg.", u.usage.getName().getAuthorship());
    assertEquals("Sarg.", u.usage.getName().getCombinationAuthorship().getAuthors().get(0));

    u = store.usageWithName("6");
    assertEquals("Acer negundo", u.usage.getName().getScientificName());
    assertEquals(3, u.vernacularNames.size());
    assertEquals("eng", u.vernacularNames.get(1).getLanguage());
    assertEquals("Box elder", u.vernacularNames.get(1).getName());
    assertEquals(Set.of(Environment.TERRESTRIAL), u.asTaxon().getEnvironments());

    u = store.usageWithName("20");
    assertEquals("Negundo aceroides subsp. violaceum", u.usage.getName().getScientificName());
    assertEquals("do we need to capture both?", u.usage.getRemarks());
  }

  /**
   * https://github.com/CatalogueOfLife/checklistbank/issues/1769
   */
  @Test
  public void declaredNameTypes() throws Exception {
    DataInserter ins = setup("/txtree/11");
    ins.insertAll();

    for (String id : List.of("2", "3")) {
      var n = store.usageWithName(id).usage.getName();
      assertEquals(NameType.OTHER, n.getType());
      assertEquals(Rank.UNRANKED, n.getRank());
      assertFalse(n.isParsed());
      assertNull(n.getAuthorship());
    }
    assertEquals("Large mammal", store.usageWithName("2").usage.getName().getScientificName());
    assertEquals("Medium mammal", store.usageWithName("3").usage.getName().getScientificName());

    // without a declared type the label is a species
    var n = store.usageWithName("4").usage.getName();
    assertEquals(NameType.SCIENTIFIC, n.getType());
    assertEquals("rodent", n.getSpecificEpithet());

    n = store.usageWithName("5").usage.getName();
    assertEquals(NameType.SCIENTIFIC, n.getType());
    assertEquals(Rank.ORDER, n.getRank());

    var u = store.usageWithName("6");
    assertEquals(NameType.SCIENTIFIC, u.usage.getName().getType());
    assertTrue(store.getVerbatim(u.getVerbatimKey()).contains(Issue.NAME_TYPE_INVALID));
    // the type is no taxon property
    assertTrue(u.properties.isEmpty());
  }
}