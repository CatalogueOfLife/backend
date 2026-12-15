package life.catalogue.es;

import life.catalogue.api.model.BareName;
import life.catalogue.api.model.Name;
import life.catalogue.api.search.NameUsageWrapper;
import life.catalogue.api.vocab.NomStatus;

import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.util.Set;

import org.junit.Test;

import static org.junit.Assert.*;

public class EsUtilIT extends EsTestBase {

  /**
   * Elasticsearch refuses to delete an index through its alias, as init did with the configured index name
   */
  @Test
  public void deleteAliasedIndices() throws Exception {
    final String alias = indexName + "-alias";
    EsUtil.createAlias(client, indexName, alias);
    assertTrue(EsUtil.indexExists(client, alias));
    assertEquals(Set.of(indexName), EsUtil.aliasedIndices(client, alias));
    assertTrue(EsUtil.aliasedIndices(client, indexName).isEmpty());

    EsUtil.deleteIndexOrAliasedIndices(client, alias);
    assertFalse(EsUtil.indexExists(client, alias));
    assertFalse(EsUtil.indexExists(client, indexName));
    assertTrue(EsUtil.aliasedIndices(client, alias).isEmpty());

    // a concrete index and a missing one
    EsUtil.createIndex(client, cfg.index);
    EsUtil.deleteIndexOrAliasedIndices(client, indexName);
    assertFalse(EsUtil.indexExists(client, indexName));
    EsUtil.deleteIndexOrAliasedIndices(client, indexName);
  }

  /**
   * Releases of projects that keep the unavailable bare names of their sources remove all other bare names
   */
  @Test
  public void deleteBareNamesKeepsSectorNames() throws Exception {
    final int datasetKey = 1000;
    insert(bareName(datasetKey, "kept", "Chloriona jegoroviensis", 12, NomStatus.NOT_ESTABLISHED));
    insert(bareName(datasetKey, "rejected", "Formosa", 12, NomStatus.REJECTED));
    insert(bareName(datasetKey, "nosector", "Megalocentrus", null, NomStatus.NOT_ESTABLISHED));
    insert(bareName(datasetKey, "manuscript", "Manuscripta prima", 12, NomStatus.MANUSCRIPT));
    insert(bareName(datasetKey, "nostatus", "Microcentrini", 12, null));
    insert(bareName(datasetKey + 1, "other", "Chloriona jegoroviensis", null, null));
    insert(TestIndexUtils.taxon("taxon", "Chloriona unicolor", "(Herrich-Schäffer, 1835)", Rank.SPECIES, NomCode.ZOOLOGICAL,
      datasetKey, 12, null));
    EsUtil.refreshIndex(client, indexName);
    assertEquals(7, EsUtil.count(client, indexName));

    assertEquals(3, EsUtil.deleteBareNames(client, indexName, datasetKey, BareName.UNAVAILABLE_STATUS));
    EsUtil.refreshIndex(client, indexName);
    assertEquals(4, EsUtil.count(client, indexName));

    // nothing to keep removes the remaining ones of the dataset
    assertEquals(2, EsUtil.deleteBareNames(client, indexName, datasetKey, Set.of()));
    EsUtil.refreshIndex(client, indexName);
    assertEquals(2, EsUtil.count(client, indexName));
  }

  private void insert(NameUsageWrapper nuw) throws Exception {
    TestIndexUtils.insert(client, cfg.index, nuw);
  }

  private static NameUsageWrapper bareName(int datasetKey, String id, String name, Integer sectorKey, NomStatus status)
    throws Exception {
    Name n = TestIndexUtils.parseName(name, null, Rank.UNRANKED, NomCode.ZOOLOGICAL);
    n.setDatasetKey(datasetKey);
    n.setId(id);
    n.setSectorKey(sectorKey);
    n.setNomStatus(status);
    return new NameUsageWrapper(new BareName(n));
  }

}
