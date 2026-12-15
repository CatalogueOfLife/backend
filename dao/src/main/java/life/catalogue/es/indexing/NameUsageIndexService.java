package life.catalogue.es.indexing;

import life.catalogue.api.model.DSID;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.api.search.NameUsageWrapper;
import life.catalogue.common.func.BatchConsumer;

import java.util.Collection;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public interface NameUsageIndexService {

  Logger LOG = LoggerFactory.getLogger(NameUsageIndexService.class);

  class Stats {
    public int usages;
    public int names;

    public int total() {
      return usages + names;
    }

    /**
     * Adds the counts of another stats instance, if there is any.
     * Synchronized, as several indexing threads add to one total.
     */
    public synchronized void add(Stats other) {
      if (other != null) {
        usages += other.usages;
        names += other.names;
      }
    }
  }

  /**
   * Creates an empty name usage index, dropping any potentially existing index under the same name.
   */
  int createEmptyIndex();

  /**
   * Indexes all CoL usages from an entire sector from postgres into ElasticSearch using the bulk API.
   */
  Stats indexSector(DSID<Integer> sectorKey);

  /**
   * Removed all CoL usage docs of the given sector from ElasticSearch, i.e. taxa and synonyms.
   */
  void deleteSector(DSID<Integer> sectorKey);

  /**
   * Remove all bare name documents for the given dataset from the index.
   * @return number of removed bare names
   */
  default int deleteBareNames(int datasetKey) {
    return deleteBareNames(datasetKey, Set.of());
  }

  /**
   * Remove the bare name documents for the given dataset from the index,
   * but keep those with a sector key and one of the given nomenclatural status.
   * @return number of removed bare names
   */
  int deleteBareNames(int datasetKey, Collection<NomStatus> keepStatus);

  /**
   * Removes a given root taxon and all its descendants (taxa & synonyms) from ElasticSearch.
   * @param keepRoot if true only deletes all descendants but keeps the root taxon
   */
  void deleteSubtree(DSID<String> root, boolean keepRoot);

  /**
   * Indexes an entire dataset from postgres into ElasticSearch using the bulk API.
   */
  Stats indexDataset(int datasetKey);

  /**
   * Indexes several datasets, potentially in parallel, not deleting any existing information.
   * Targets building new indices instead.
   * @param clearIndex if true first removes data from the index for the given dataset keys.
   */
  Stats indexDatasets(List<Integer> datasetKeys, boolean clearIndex);

  BatchConsumer<NameUsageWrapper> buildDatasetIndexingHandler(int datasetKey);

  /**
   * Removes an entire dataset from ElasticSearch.
   * @return number of deleted docs
   */
  int deleteDataset(int datasetKey);

  /**
   * Recreates a new search index from scratch
   * and re-indexes all datasets.
   */
  Stats indexAll(int ... excludedDatasetKeys);

  /**
   * Removes a single usage document from ES
   * @param usageId
   */
  void delete(DSID<String> usageId);

  /**
   * Updates Elasticsearch for the provided usage ids.
   * This does not work for bare names!
   * 
   * @param datasetKey
   * @param taxonIds
   */
  void update(int datasetKey, Collection<String> taxonIds);

  default void update(int datasetKey, String taxonId) {
    update(datasetKey, List.of(taxonId));
  }

  /**
   * Adds given usages incl bare names to the index without deleting them beforehand.
   * @return number of successfully added documents
   */
  int add(List<NameUsageWrapper> usages);

  /**
   * Updates the classification for all descendants in the subtree identified by the rootTaxonId. All other information is left as is and no
   * new docs are generated, i.e. all taxa must have been indexed before.
   *
   * <p>The work is handed to Elasticsearch and this returns as soon as it has been accepted - a subtree
   * can hold a million usages. Poll the returned task to find out when it is done.
   *
   * @return the id of the Elasticsearch task doing the work, or null if there was nothing to do
   */
  String updateClassification(int datasetKey, String rootTaxonId);

  /**
   * @return a pass through indexing service that does not do anything. Good for tests
   */
  static NameUsageIndexService passThru() {
    return new NameUsageIndexService() {

      @Override
      public int createEmptyIndex() {
        LOG.info("No Elastic Search configured, pass through index deletion");
        return 204;
      }

      @Override
      public Stats indexSector(DSID<Integer> sectorKey) {
        LOG.info("No Elastic Search configured, pass through sector {}", sectorKey);
        return new Stats();
      }

      @Override
      public void deleteSector(DSID<Integer> sectorKey) {
        LOG.info("No Elastic Search configured, pass through deletion of sector {}", sectorKey);
      }

      @Override
      public void deleteSubtree(DSID<String> root, boolean keepRoot) {
        LOG.info("No Elastic Search configured, pass through deletion of subtree starting with taxon {}", root);
      }

      @Override
      public int deleteBareNames(int datasetKey, Collection<NomStatus> keepStatus) {
        LOG.info("No Elastic Search configured, pass through dataset {}", datasetKey);
        return 0;
      }

      @Override
      public Stats indexDataset(int datasetKey) {
        LOG.info("No Elastic Search configured, pass through dataset {}", datasetKey);
        return new Stats();
      }

      @Override
      public Stats indexDatasets(List<Integer> datasetKeys, boolean clearIndex) {
        LOG.info("No Elastic Search configured, pass through {} datasets", datasetKeys.size());
        return new Stats();
      }

      @Override
      public BatchConsumer<NameUsageWrapper> buildDatasetIndexingHandler(int datasetKey) {
        LOG.info("No Elastic Search configured, pass through dataset {}", datasetKey);
        return new BatchConsumer<>(nuws -> {}, 100);
      }

      @Override
      public int deleteDataset(int datasetKey) {
        LOG.info("No Elastic Search configured, pass through deletion of dataset {}", datasetKey);
        return 0;
      }

      @Override
      public void update(int datasetKey, Collection<String> taxonIds) {
        LOG.info("No Elastic Search configured. Passing through taxa {}", taxonIds);
      }

      @Override
      public int add(List<NameUsageWrapper> usages) {
        LOG.info("No Elastic Search configured, pass through adding of {} usages", usages.size());
        return 0;
      }

      @Override
      public Stats indexAll(int ... excludedDatasetKeys) {
        LOG.info("No Elastic Search configured. Passing through");
        return new Stats();
      }

      @Override
      public void delete(DSID<String> usageId) {
        LOG.info("No Elastic Search configured, pass through deleting of usage {}", usageId);
      }

      @Override
      public String updateClassification(int datasetKey, String rootTaxonId) {
        LOG.info("No Elastic Search configured. Passing through");
        return null;
      }

    };
  }
}