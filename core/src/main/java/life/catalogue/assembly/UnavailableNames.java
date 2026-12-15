package life.catalogue.assembly;

import life.catalogue.api.model.BareName;
import life.catalogue.api.model.Name;
import life.catalogue.db.PgUtils;
import life.catalogue.db.mapper.NameMapper;

import java.util.ArrayList;
import java.util.List;

import javax.annotation.Nullable;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

/**
 * The unavailable bare names sector syncs copied into a dataset, by their names index id:
 * names without a usage that have a sector key and a nomenclatural status of {@link BareName#UNAVAILABLE_STATUS}.
 * A merge looks a name up here before it creates a new taxon, see TreeMergeHandler.
 *
 * It is loaded once from the dataset and every merge adds the bare names it copies, so an extended release
 * that shares one instance between all its merges never queries the database for it again.
 * See https://github.com/CatalogueOfLife/backend/issues/1604
 */
public class UnavailableNames {
  private static final Logger LOG = LoggerFactory.getLogger(UnavailableNames.class);
  private final Int2ObjectMap<List<Name>> byNidx = new Int2ObjectOpenHashMap<>();
  private int size;

  /**
   * Loads all unavailable bare names of sectors from the given dataset.
   */
  public static UnavailableNames load(SqlSessionFactory factory, int datasetKey) {
    var names = new UnavailableNames();
    try (SqlSession session = factory.openSession(false)) {
      PgUtils.consume(
        () -> session.getMapper(NameMapper.class).processSectorBareNames(datasetKey, BareName.UNAVAILABLE_STATUS),
        names::add
      );
    }
    LOG.info("Loaded {} unavailable bare names from dataset {}", names.size, datasetKey);
    return names;
  }

  /**
   * @param n a bare name with a sector key. Ignored if it has no names index id
   */
  public synchronized void add(Name n) {
    if (n.getNamesIndexId() != null) {
      byNidx.computeIfAbsent((int) n.getNamesIndexId(), k -> new ArrayList<>(1)).add(n);
      size++;
    }
  }

  /**
   * @return the unavailable bare names with the given names index id, never null
   */
  public synchronized List<Name> get(@Nullable Integer nidx) {
    if (nidx == null) return List.of();
    var names = byNidx.get((int) nidx);
    return names == null ? List.of() : List.copyOf(names);
  }

  public synchronized int size() {
    return size;
  }
}
