package life.catalogue.assembly;

import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SimpleName;
import life.catalogue.db.PgUtils;
import life.catalogue.db.mapper.SectorImportMapper;
import life.catalogue.db.mapper.SectorMapper;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.annotation.Nullable;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;

/**
 * The order in which the sectors of a project are synced, and what follows from it.
 * <ol>
 *   <li>Attach and union sectors, by the rank and name of their target. A sector attached to a taxon of another
 *   sector has to be synced after it, which the rank of the target gives. Their priority is ignored.</li>
 *   <li>Hierarchy sectors without a priority, by id.</li>
 *   <li>Hierarchy and merge sectors with a priority, by priority.</li>
 *   <li>Merge sectors without a priority, by id. An extended release merges them by the publication date of their
 *   source instead, see {@link life.catalogue.db.mapper.SectorMapper#listByPriority}.</li>
 * </ol>
 * An attach sync copies its usages again with the parents and status of its source and so undoes what a hierarchy
 * sector did to them. The hierarchy sector therefore comes after them by default, and before the merges; a project
 * that wants a merge sector to be synced first gives the hierarchy sector a priority behind it.
 * <p>
 * The executor runs the syncs of a project one at a time in the order they were submitted, so whoever queues several
 * sectors at once submits them in this order. See docs/2026-12-10-sync-order-and-hierarchy-release-guard.md
 */
public class SectorSyncOrder {
  private static final Comparator<Integer> NULLS_LAST = Comparator.nullsLast(Comparator.naturalOrder());

  public static final Comparator<Sector> ORDER = Comparator.comparingInt(SectorSyncOrder::group)
    .thenComparing(SectorSyncOrder::byTarget)
    .thenComparing(SectorSyncOrder::priority, NULLS_LAST)
    .thenComparing(Sector::getId, NULLS_LAST);

  /**
   * A hierarchy sector whose last sync is older than the last sync of a sector that is synced before it.
   *
   * @param hierarchy the hierarchy sector that is out of date
   * @param hierarchySynced when its last sync started, null if it was never synced
   * @param later the sector preceding it that was synced last
   * @param laterSynced when that sync started
   */
  public record Stale(Sector hierarchy, @Nullable LocalDateTime hierarchySynced, Sector later, LocalDateTime laterSynced) {
  }

  private SectorSyncOrder() {
  }

  private static boolean structural(Sector s) {
    return s.getMode() == null || s.getMode() == Sector.Mode.ATTACH || s.getMode() == Sector.Mode.UNION;
  }

  private static int group(Sector s) {
    if (structural(s)) {
      return 0;
    }
    if (s.getPriority() != null) {
      return 2;
    }
    return s.getMode() == Sector.Mode.HIERARCHY ? 1 : 3;
  }

  private static int byTarget(Sector s1, Sector s2) {
    if (!structural(s1) || !structural(s2)) {
      return 0;
    }
    return Comparator.nullsLast(Comparator.<SimpleName>naturalOrder()).compare(s1.getTarget(), s2.getTarget());
  }

  /**
   * @return the priority that counts for the order, which is none for attach and union sectors
   */
  private static @Nullable Integer priority(Sector s) {
    return structural(s) ? null : s.getPriority();
  }

  /**
   * @return a new list with the given sectors in the order they are to be synced
   */
  public static List<Sector> sort(Collection<Sector> sectors) {
    List<Sector> sorted = new ArrayList<>(sectors);
    sorted.sort(ORDER);
    return sorted;
  }

  /**
   * Finds the hierarchy sectors that have not been synced since a sector preceding them was. What such a sector did
   * to the usages of the sectors before it - their parents, promotions and demotions - is gone or was never done.
   *
   * @param sectors all sectors of one project
   * @param synced the time the sync behind the current content of a sector started, by sector id. Sectors that were
   *               never synced are missing
   */
  public static List<Stale> staleHierarchySectors(Collection<Sector> sectors, Map<Integer, LocalDateTime> synced) {
    final List<Stale> stale = new ArrayList<>();
    Sector latest = null;
    LocalDateTime latestSynced = null;
    for (Sector s : sort(sectors)) {
      LocalDateTime time = synced.get(s.getId());
      if (s.getMode() == Sector.Mode.HIERARCHY && latest != null && (time == null || time.isBefore(latestSynced))) {
        stale.add(new Stale(s, time, latest, latestSynced));
      }
      if (time != null && (latestSynced == null || time.isAfter(latestSynced))) {
        latest = s;
        latestSynced = time;
      }
    }
    return stale;
  }

  /**
   * Finds the hierarchy sectors of a project that have not been synced since a sector preceding them was.
   * Reads nothing but the hierarchy sectors for a project without one.
   */
  public static List<Stale> staleHierarchySectors(SqlSessionFactory factory, int projectKey) {
    final List<Sector> sectors = new ArrayList<>();
    final Map<Integer, LocalDateTime> synced = new HashMap<>();
    // autoCommit=false keeps the cursor alive
    try (SqlSession session = factory.openSession(false)) {
      SectorMapper sm = session.getMapper(SectorMapper.class);
      if (sm.listByPriority(projectKey, Sector.Mode.HIERARCHY).isEmpty()) {
        return List.of();
      }
      PgUtils.consume(() -> sm.processDataset(projectKey), sectors::add);
      for (var a : session.getMapper(SectorImportMapper.class).listCurrentAttempts(projectKey)) {
        if (a.getStarted() != null) {
          synced.put(a.getSectorKey(), a.getStarted());
        }
      }
    }
    return staleHierarchySectors(sectors, synced);
  }
}
