package life.catalogue.assembly;

import life.catalogue.api.model.Sector;
import life.catalogue.api.model.SimpleNameVerbatim;
import life.catalogue.api.model.VerbatimSource;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.db.mapper.VerbatimSourceMapper;

import org.gbif.nameparser.api.Rank;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

import javax.annotation.Nullable;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;

/**
 * The ids the usages of a sector have in the project, read before a sync deletes them, so the copy of the same source
 * usage gets the id of the previous copy again. A sync used to give every usage a new random id, and whatever referred
 * to a usage of the sector by id - the children and synonyms other sectors or editors placed below it, the targets of
 * other sectors, estimates, the imports of a hierarchy sector - had to be found again by name.
 * <p>
 * A copy is known by the id of its source usage, which every copied usage keeps in its verbatim source. Implicit names
 * have none and are known by their rank and name. Every id is handed out once.
 */
class PreviousUsageIds {
  private final Map<String, String> bySourceId = new HashMap<>();
  private final Map<String, String> implicits = new HashMap<>();

  /**
   * Reads the ids of all usages of the sector as they are in the project now.
   */
  static PreviousUsageIds read(SqlSessionFactory factory, Sector sector) {
    final PreviousUsageIds ids = new PreviousUsageIds();
    final Map<Integer, String> sourceIdsByVSKey = new HashMap<>();
    // autoCommit=false keeps the cursors alive
    try (SqlSession session = factory.openSession(false)) {
      try (var cursor = session.getMapper(VerbatimSourceMapper.class).processSector(sector)) {
        for (VerbatimSource v : cursor) {
          if (v.getSourceId() != null) {
            sourceIdsByVSKey.put(v.getId(), v.getSourceId());
          }
        }
      }
      try (var cursor = session.getMapper(NameUsageMapper.class).processSectorSimple(sector)) {
        for (SimpleNameVerbatim u : cursor) {
          if (u.getVerbatimSourceKey() == null) {
            ids.implicits.putIfAbsent(implicitKey(u.getRank(), u.getName()), u.getId());
          } else {
            String sourceId = sourceIdsByVSKey.get(u.getVerbatimSourceKey());
            if (sourceId != null) {
              ids.bySourceId.putIfAbsent(sourceId, u.getId());
            }
          }
        }
      }
    } catch (IOException e) {
      throw new RuntimeException("Failed to read the usage ids of sector " + sector.getKey(), e);
    }
    return ids;
  }

  private static String implicitKey(@Nullable Rank rank, String name) {
    return rank + " " + name;
  }

  /**
   * @return the id the previous copy of the given source usage had, null if there was none or it was handed out already
   */
  @Nullable String take(@Nullable String sourceId) {
    return sourceId == null ? null : bySourceId.remove(sourceId);
  }

  /**
   * @return the id the implicit name had in the previous sync, null if there was none or it was handed out already
   */
  @Nullable String takeImplicit(@Nullable Rank rank, String name) {
    return implicits.remove(implicitKey(rank, name));
  }

  int size() {
    return bySourceId.size() + implicits.size();
  }
}
