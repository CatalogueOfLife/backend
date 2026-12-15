package life.catalogue.es;

import life.catalogue.api.model.DSID;
import life.catalogue.api.search.NameUsageSearchParameter;
import life.catalogue.api.search.NameUsageWrapper;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.common.lang.InterruptedRuntimeException;
import life.catalogue.config.IndexConfig;
import life.catalogue.es.query.FieldLookup;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.Script;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.CountResponse;
import co.elastic.clients.elasticsearch.core.DeleteByQueryResponse;
import co.elastic.clients.elasticsearch.core.IndexResponse;
import co.elastic.clients.elasticsearch.core.UpdateByQueryResponse;
import co.elastic.clients.elasticsearch.indices.CreateIndexResponse;
import co.elastic.clients.elasticsearch.indices.DeleteIndexResponse;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.transport.ElasticsearchTransport;

/**
 * Utility class for interacting with Elasticsearch using the typed Java client.
 */
public class EsUtil {

  private static final Logger LOG = LoggerFactory.getLogger(EsUtil.class);
  private static final String DATASET_KEY_FIELD = FieldLookup.INSTANCE.lookupSingle(NameUsageSearchParameter.DATASET_KEY);
  private static final String SECTOR_KEY_FIELD = FieldLookup.INSTANCE.lookupSingle(NameUsageSearchParameter.SECTOR_KEY);
  private static final String STATUS_FIELD = FieldLookup.INSTANCE.lookupSingle(NameUsageSearchParameter.STATUS);
  private static final String NOM_STATUS_FIELD = FieldLookup.INSTANCE.lookupSingle(NameUsageSearchParameter.NOM_STATUS);
  private static final String TAXON_ID_FIELD = FieldLookup.INSTANCE.lookupSingle(NameUsageSearchParameter.TAXON_ID);
  private static final String USAGE_ID_FIELD = FieldLookup.INSTANCE.lookupSingle(NameUsageSearchParameter.USAGE_ID);

  static final String SCINAME_DECOMPOUND_PLACEHOLDER = "__SCINAME_DECOMPOUND_PATTERN__";
  static final String SCINAME_DECOMPOUND_PREFIXES_FILE = "sciname-decompound-prefixes.txt";

  /**
   * Creates an index using the static schema JSON file (settings + mappings).
   */
  public static int createIndex(ElasticsearchClient client, IndexConfig config) throws IOException {
    LOG.warn("Creating Elasticsearch index {}", config.name);
    String schemaJson = loadSchemaJson();
    // Inject numShards/numReplicas into the schema JSON before passing to withJson.
    // Calling .settings() before .withJson() doesn't work because withJson replaces
    // the entire settings object when it deserializes the JSON.
    ObjectMapper om = new ObjectMapper();
    ObjectNode schema = (ObjectNode) om.readTree(schemaJson);
    ObjectNode indexSettings = schema.with("settings").with("index");
    indexSettings.put("number_of_shards", config.numShards);
    indexSettings.put("number_of_replicas", config.numReplicas);
    var schemaData = om.writeValueAsBytes(schema);
    CreateIndexResponse response = client.indices().create(c -> c
      .index(config.name)
      .withJson(new ByteArrayInputStream(schemaData))
    );
    return response.acknowledged() ? 200 : 400;
  }

  /**
   * Reads schema.json and substitutes the {@link #SCINAME_DECOMPOUND_PLACEHOLDER} with a regex
   * built from the {@link #SCINAME_DECOMPOUND_PREFIXES_FILE} resource. Entries are sorted by
   * length descending then alphabetically so the regex engine prefers longer prefixes when
   * matching.
   */
  static String loadSchemaJson() throws IOException {
    String schema;
    try (InputStream schemaStream = EsUtil.class.getResourceAsStream("schema.json")) {
      schema = new String(schemaStream.readAllBytes(), StandardCharsets.UTF_8);
    }
    return schema.replace(SCINAME_DECOMPOUND_PLACEHOLDER, buildScinameDecompoundPattern());
  }

  static String buildScinameDecompoundPattern() throws IOException {
    List<String> prefixes;
    try (InputStream in = EsUtil.class.getResourceAsStream(SCINAME_DECOMPOUND_PREFIXES_FILE);
         BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      prefixes = r.lines()
        .map(String::trim)
        .filter(line -> !line.isEmpty() && !line.startsWith("#"))
        .sorted(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()))
        .collect(Collectors.toList());
    }
    return "^(?:" + String.join("|", prefixes) + ")([a-z]{4,})$";
  }

  /**
   * Creates the provided alias for the provided index.
   */
  public static void createAlias(ElasticsearchClient client, String index, String alias) {
    try {
      client.indices().putAlias(a -> a.index(index).name(alias));
    } catch (IOException e) {
      throw new EsException(e);
    }
  }

  /**
   * Deletes the index with the provided name. Will silently do nothing if the index did not exist.
   */
  public static int deleteIndex(ElasticsearchClient client, String index) throws IOException {
    LOG.warn("Deleting Elasticsearch Index {}", index);
    try {
      DeleteIndexResponse response = client.indices().delete(d -> d.index(index));
      return response.acknowledged() ? 200 : 400;
    } catch (ElasticsearchException e) {
      if (e.status() == 404) {
        return 404;
      }
      throw new EsException(e.getMessage());
    }
  }

  /**
   * Deletes the index with the provided name or, if the name is an alias, all indices it points to.
   * Elasticsearch refuses to delete an index through its alias.
   * Will silently do nothing if neither exists.
   */
  public static void deleteIndexOrAliasedIndices(ElasticsearchClient client, String indexOrAlias) throws IOException {
    var indices = aliasedIndices(client, indexOrAlias);
    if (indices.isEmpty()) {
      deleteIndex(client, indexOrAlias);
    } else {
      LOG.info("{} is an alias of the indices {}", indexOrAlias, indices);
      for (String idx : indices) {
        deleteIndex(client, idx);
      }
    }
  }

  /**
   * @return the concrete indices the alias points to, empty if there is no such alias
   */
  public static Set<String> aliasedIndices(ElasticsearchClient client, String alias) throws IOException {
    if (!client.indices().existsAlias(a -> a.name(alias)).value()) {
      return Set.of();
    }
    return Set.copyOf(client.indices().getAlias(a -> a.name(alias)).aliases().keySet());
  }

  /**
   * Whether or not an index with the provided name exists.
   */
  public static boolean indexExists(ElasticsearchClient client, String index) throws IOException {
    return client.indices().exists(e -> e.index(index)).value();
  }

  /**
   * Removes the dataset corresponding to the provided key.
   */
  public static int deleteDataset(ElasticsearchClient client, String index, int datasetKey) {
    return deleteByQuery(client, index,
      Query.of(q -> q.term(t -> t.field(DATASET_KEY_FIELD).value(datasetKey))));
  }

  /**
   * Removes bare names for the dataset.
   * @param keepStatus bare names with a sector key and one of these nomenclatural status are kept. Empty removes all
   */
  public static int deleteBareNames(ElasticsearchClient client, String index, int datasetKey, Collection<NomStatus> keepStatus) {
    return deleteByQuery(client, index, bareNamesQuery(datasetKey, keepStatus));
  }

  static Query bareNamesQuery(int datasetKey, Collection<NomStatus> keepStatus) {
    return Query.of(q -> q.bool(b -> {
      b.filter(f -> f.term(t -> t.field(DATASET_KEY_FIELD).value(datasetKey)));
      b.filter(f -> f.term(t -> t.field(STATUS_FIELD).value(TaxonomicStatus.BARE_NAME.name())));
      if (keepStatus != null && !keepStatus.isEmpty()) {
        var status = keepStatus.stream().map(st -> FieldValue.of(st.name())).toList();
        b.mustNot(mn -> mn.bool(k -> k
          .filter(f -> f.exists(e -> e.field(SECTOR_KEY_FIELD)))
          .filter(f -> f.terms(t -> t.field(NOM_STATUS_FIELD).terms(tv -> tv.value(status))))
        ));
      }
      return b;
    }));
  }

  /**
   * Removes the sector corresponding to the provided key.
   */
  public static int deleteSector(ElasticsearchClient client, String index, DSID<Integer> sectorKey) {
    return deleteByQuery(client, index,
      Query.of(q -> q.bool(b -> b
        .filter(f -> f.term(t -> t.field(DATASET_KEY_FIELD).value(sectorKey.getDatasetKey())))
        .filter(f -> f.term(t -> t.field(SECTOR_KEY_FIELD).value(sectorKey.getId())))
      )));
  }

  /**
   * Deletes a taxonomic subtree from a single dataset.
   */
  public static int deleteSubtree(ElasticsearchClient client, String index, DSID<String> root, boolean keepRoot) {
    return deleteByQuery(client, index,
      Query.of(q -> q.bool(b -> {
        b.filter(f -> f.term(t -> t.field(DATASET_KEY_FIELD).value(root.getDatasetKey())))
         .filter(f -> f.term(t -> t.field(TAXON_ID_FIELD).value(root.getId())));
        if (keepRoot) {
          b.mustNot(mn -> mn.term(t -> t.field(USAGE_ID_FIELD).value(root.getId())));
        }
        return b;
      })));
  }

  /**
   * Painless splice applied to every document in a moved subtree. Each classification is ordered from
   * the highest root down to the usage itself, and only the part at or above the moved usage changes -
   * everything below it keeps hanging off the moved usage exactly as before. So we locate the moved
   * usage in the stored classification and replace the head with its new one, which spares us reading
   * a potentially million row subtree back out of Postgres.
   */
  private static final String CLASSIFICATION_SPLICE =
      "def cl = ctx._source.classification;"
    + "if (cl == null) { ctx.op = 'noop'; return; }"
    + "int i = -1;"
    + "for (int j = 0; j < cl.size(); j++) { if (params.rootId.equals(cl.get(j).id)) { i = j; break; } }"
    + "if (i < 0) { ctx.op = 'noop'; return; }"
    + "def spliced = new ArrayList(params.classification);"
    + "for (int j = i + 1; j < cl.size(); j++) { spliced.add(cl.get(j)); }"
    + "ctx._source.classification = spliced;";

  /**
   * Rewrites the denormalised classification of a moved usage and of every descendant below it.
   *
   * <p>Runs as an Elasticsearch task and returns immediately - a subtree can reach a million documents,
   * which is far too long to hold a request open for. The returned task id can be polled via the tasks
   * API. Note that an update rebuilds each document from its {@code _source}, so any field the mapping
   * indexes but {@code _source} does not carry would be lost here.
   *
   * @param root the usage that moved, identifying the subtree via its denormalised classification
   * @param classification the new classification of root, highest root first and including root itself
   * @return the id of the Elasticsearch task doing the work
   */
  public static String updateClassification(ElasticsearchClient client, String index, DSID<String> root,
                                            List<Map<String, Object>> classification) {
    Script script = Script.of(s -> s
      .source(src -> src.scriptString(CLASSIFICATION_SPLICE))
      .params("rootId", JsonData.of(root.getId()))
      .params("classification", JsonData.of(classification))
    );
    try {
      UpdateByQueryResponse response = client.updateByQuery(u -> u
        .index(index)
        .query(q -> q.bool(b -> b
          .filter(f -> f.term(t -> t.field(DATASET_KEY_FIELD).value(root.getDatasetKey())))
          .filter(f -> f.term(t -> t.field(TAXON_ID_FIELD).value(root.getId())))
        ))
        .script(script)
        .conflicts(co.elastic.clients.elasticsearch._types.Conflicts.Proceed)
        .waitForCompletion(false)
        .slices(sl -> sl.computed(co.elastic.clients.elasticsearch._types.SlicesCalculation.Auto))
      );
      return response.task();
    } catch (ElasticsearchException e) {
      throw new EsRequestException(e.getMessage());
    } catch (IOException e) {
      throw new EsException(e);
    }
  }

  /**
   * Delete the documents corresponding to the provided dataset key and usage IDs.
   */
  public static int deleteNameUsages(ElasticsearchClient client, String index, int datasetKey, Collection<String> usageIds) {
    if (usageIds.isEmpty()) {
      return 0;
    }
    List<String> ids = (usageIds instanceof List) ? (List<String>) usageIds : new ArrayList<>(usageIds);
    int from = 0;
    int deleted = 0;
    while (from < ids.size()) {
      int to = Math.min(ids.size(), from + 1024);
      final List<String> batch = ids.subList(from, to);
      deleted += deleteByQuery(client, index,
        Query.of(q -> q.bool(b -> b
          .filter(f -> f.term(t -> t.field(DATASET_KEY_FIELD).value(datasetKey)))
          .filter(f -> f.terms(ts -> ts.field("id").terms(tv -> tv.value(batch.stream().map(co.elastic.clients.elasticsearch._types.FieldValue::of).toList()))))
        )));
      from = to;
    }
    return deleted;
  }

  /**
   * Deletes all documents satisfying the provided query constraint(s).
   */
  public static int deleteByQuery(ElasticsearchClient client, String index, Query query) {
    int attempts = 20;
    for (int i = 0; i < attempts; i++) {
      try {
        DeleteByQueryResponse response = client.deleteByQuery(d -> d
          .index(index)
          .query(query)
          .conflicts(co.elastic.clients.elasticsearch._types.Conflicts.Proceed)
          .waitForCompletion(true)
        );
        Long del = response.deleted();
        return del != null ? del.intValue() : 0;
      } catch (ElasticsearchException e) {
        if (e.status() == 429) {
          LOG.warn("_delete_by_query request rejected by Elasticsearch. Waiting before retry");
          sleep(TooManyRequestsException.WAIT_INTERVAL_MILLIS);
        } else {
          throw new EsRequestException(e.getMessage());
        }
      } catch (IOException e) {
        throw new EsException(e);
      }
    }
    throw new EsRequestException("_delete_by_query request failed to complete after retries");
  }

  /**
   * Makes all index documents become visible to clients.
   */
  public static void refreshIndex(ElasticsearchClient client, String name) {
    try {
      client.indices().refresh(r -> r.index(name));
    } catch (IOException | ElasticsearchException e) {
      throw new EsException(e);
    }
  }

  /**
   * Simple document count.
   */
  public static int count(ElasticsearchClient client, String indexName) throws IOException {
    CountResponse response = client.count(c -> c.index(indexName));
    return (int) response.count();
  }

  /**
   * Inserts the provided object into the provided index and returns the generated document ID.
   */
  public static String insert(ElasticsearchClient client, String index, NameUsageWrapper obj) throws IOException {
    IndexResponse response = client.index(i -> i.index(index).document(obj));
    return response.id();
  }

  /**
   * Closes the underlying transport and REST client.
   */
  public static void close(ElasticsearchClient client) throws IOException {
    if (client != null) {
      ElasticsearchTransport transport = client._transport();
      if (transport instanceof AutoCloseable ac) {
        try {
          ac.close();
        } catch (IOException e) {
          throw e;
        } catch (Exception e) {
          throw new IOException(e);
        }
      }
    }
  }

  /**
   * Sleeps, but ends a cancelled job: the retries wait for up to 20 x 5 minutes, and swallowing the interrupt kept a
   * cancelled job waiting all that time and then let it carry on as if nothing had happened.
   */
  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedRuntimeException("Interrupted while waiting to retry an elasticsearch request", e);
    }
  }

}
