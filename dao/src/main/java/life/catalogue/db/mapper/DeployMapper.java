package life.catalogue.db.mapper;

import life.catalogue.api.model.Deploy;

import java.time.LocalDateTime;
import java.util.List;

import javax.annotation.Nullable;

import org.apache.ibatis.annotations.Param;

/**
 * The versions this database was served with, see DeployDao.
 */
public interface DeployMapper {

  /**
   * Records a deploy taking over now, unless the latest deploy already runs that very commit,
   * so restarting an app adds nothing while a rollback does.
   *
   * @return 1 if a deploy was recorded, 0 otherwise
   */
  int insertIfChanged(@Param("commitId") String commitId,
                      @Nullable @Param("commitTime") LocalDateTime commitTime,
                      @Nullable @Param("buildVersion") String buildVersion);

  /**
   * Inserts a deploy with the given start time, for backfills and tests.
   */
  void create(Deploy deploy);

  /**
   * @return all deploys, oldest first
   */
  List<Deploy> list();
}
