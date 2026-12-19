package life.catalogue.assembly;

import life.catalogue.api.model.BareName;
import life.catalogue.api.model.Name;
import life.catalogue.db.PgUtils;
import life.catalogue.db.mapper.NameMapper;
import life.catalogue.matching.Equality;
import life.catalogue.matching.authorship.YearComparator;

import org.gbif.nameparser.api.Authorship;
import org.gbif.nameparser.api.Rank;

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
 *
 * Only names at or below an optional maximum rank are kept, see XReleaseConfig.unavailableNamesMaxRank:
 * the names a source flags as unavailable most often are uninomials, nomina nuda of a genus that was validated later,
 * and a blocked genus takes all its species with it.
 * See https://github.com/CatalogueOfLife/backend/issues/1604
 */
public class UnavailableNames {
  private static final Logger LOG = LoggerFactory.getLogger(UnavailableNames.class);
  private final Int2ObjectMap<List<Name>> byNidx = new Int2ObjectOpenHashMap<>();
  private final @Nullable Rank maxRank;
  private int size;

  /**
   * @param maxRank the highest rank of names that are kept, all ranks if null
   */
  public UnavailableNames(@Nullable Rank maxRank) {
    this.maxRank = maxRank;
  }

  /**
   * Loads all unavailable bare names of sectors from the given dataset.
   */
  public static UnavailableNames load(SqlSessionFactory factory, int datasetKey) {
    return load(factory, datasetKey, null);
  }

  /**
   * Loads the unavailable bare names of sectors from the given dataset that are not ranked above maxRank.
   * @param maxRank the highest rank of names that are kept, all ranks if null
   */
  public static UnavailableNames load(SqlSessionFactory factory, int datasetKey, @Nullable Rank maxRank) {
    var names = new UnavailableNames(maxRank);
    try (SqlSession session = factory.openSession(false)) {
      PgUtils.consume(
        () -> session.getMapper(NameMapper.class).processSectorBareNames(datasetKey, BareName.UNAVAILABLE_STATUS),
        names::add
      );
    }
    LOG.info("Loaded {} unavailable bare names {}from dataset {}", names.size,
      maxRank == null ? "" : "of rank " + maxRank + " or below ", datasetKey);
    return names;
  }

  /**
   * @return true if the rank is within the maximum rank, which excludes OTHER and UNRANKED once there is one.
   */
  boolean accepts(@Nullable Rank rank) {
    return maxRank == null || rank != null && (rank == maxRank || rank.lowerThan(maxRank));
  }

  /**
   * @param n a bare name with a sector key. Ignored if it has no names index id or is ranked above the maximum rank
   */
  public synchronized void add(Name n) {
    if (n.getNamesIndexId() != null && accepts(n.getRank())) {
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

  /**
   * An author often published a name as a nomen nudum first and validated it a year or more later, so the same
   * author does not make a bare name the merged name when the years tell them apart:
   * Ptychodus Agassiz, 1836 is the nomen nudum of the valid Ptychodus Agassiz, 1837.
   * The author comparison alone accepts years that differ a little.
   *
   * @return true if the combination or the basionym authorships of both names have a year and the years differ
   */
  static boolean yearsDiffer(Name n1, Name n2) {
    return yearsDiffer(n1.getCombinationAuthorship(), n2.getCombinationAuthorship())
      || yearsDiffer(n1.getBasionymAuthorship(), n2.getBasionymAuthorship());
  }

  private static boolean yearsDiffer(@Nullable Authorship a1, @Nullable Authorship a2) {
    if (a1 == null || a2 == null || a1.getYear() == null || a2.getYear() == null) {
      return false;
    }
    return new YearComparator(0, a1.getYear(), a2.getYear()).compare() == Equality.DIFFERENT;
  }
}
