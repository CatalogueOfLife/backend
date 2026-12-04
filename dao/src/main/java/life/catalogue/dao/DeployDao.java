package life.catalogue.dao;

import life.catalogue.api.model.Deploy;
import life.catalogue.api.model.DeployPeriod;
import life.catalogue.db.mapper.DeployMapper;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Properties;

import javax.annotation.Nullable;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The versions a ChecklistBank database was served with.
 * The rw server records itself at the blue-green switch of a deploy, its start-all of the components, and
 * GET /version/history serves the list, so clients and the API changelog can tell when a change went live.
 * See docs/2026-12-04-deploy-history.md.
 */
public class DeployDao {
  private static final Logger LOG = LoggerFactory.getLogger(DeployDao.class);
  static final String COMMIT_ID = "git.commit.id";
  static final String COMMIT_TIME = "git.commit.time";
  static final String BUILD_VERSION = "git.build.version";

  private final SqlSessionFactory factory;

  public DeployDao(SqlSessionFactory factory) {
    this.factory = factory;
  }

  /**
   * Records the version of this app as a new deploy, unless the latest deploy already runs its commit.
   * Never throws: the deploy goes live whether or not it can be recorded, e.g. before the table exists.
   *
   * @param git the properties of version/git.properties, null when running without them, e.g. from an IDE
   * @return true if a new deploy was recorded
   */
  public boolean record(@Nullable Properties git) {
    String commitId = git == null ? null : git.getProperty(COMMIT_ID);
    if (commitId == null) {
      LOG.info("No git properties, deploy not recorded");
      return false;
    }
    try (SqlSession session = factory.openSession(true)) {
      int n = session.getMapper(DeployMapper.class).insertIfChanged(commitId, utc(git.getProperty(COMMIT_TIME)),
        git.getProperty(BUILD_VERSION));
      if (n > 0) {
        LOG.info("Recorded deploy of commit {}", commitId);
        return true;
      }
      LOG.debug("Commit {} is deployed already", commitId);

    } catch (Exception e) {
      LOG.warn("Failed to record the deploy of commit {}", commitId, e);
    }
    return false;
  }

  /**
   * @param git a git.commit.time value like 2026-12-03T13:32:59+01:00
   * @return the same instant in UTC, null if missing or not parsable
   */
  @Nullable
  static LocalDateTime utc(@Nullable String git) {
    if (git == null) return null;
    try {
      return OffsetDateTime.parse(git).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
    } catch (DateTimeParseException e) {
      LOG.debug("Cannot parse git time {}", git);
      return null;
    }
  }

  /**
   * @param minHours deploys live for less than this many hours are folded into the one that followed them, 0 lists every deploy
   * @return the periods the versions were live, newest first
   */
  public List<DeployPeriod> history(int minHours) {
    try (SqlSession session = factory.openSession()) {
      return squash(session.getMapper(DeployMapper.class).list(), Duration.ofHours(minHours));
    }
  }

  /**
   * Turns deploys into the periods their versions were live.
   * A deploy live for less than min is folded into its successor: the period keeps the start of the first deploy it
   * stands for and the commit of the last, as its changes have been live since then. The current deploy is never
   * folded away. Neighbouring periods of the same commit are merged afterwards, so a version that was replaced only
   * briefly, A then B for an hour then A again, is one period of A. A replacement that lasted keeps all three.
   *
   * @param deploys oldest first
   * @param min the shortest period that stands on its own, zero to keep every deploy
   * @return newest first
   */
  static List<DeployPeriod> squash(List<Deploy> deploys, Duration min) {
    List<DeployPeriod> periods = new ArrayList<>();
    LocalDateTime carriedSince = null;
    int carried = 0;
    for (int i = 0; i < deploys.size(); i++) {
      Deploy d = deploys.get(i);
      LocalDateTime until = i + 1 < deploys.size() ? deploys.get(i + 1).getStarted() : null;
      if (until != null && Duration.between(d.getStarted(), until).compareTo(min) < 0) {
        if (carriedSince == null) {
          carriedSince = d.getStarted();
        }
        carried++;
        continue;
      }
      LocalDateTime since = carriedSince == null ? d.getStarted() : carriedSince;
      DeployPeriod p = new DeployPeriod(d.getCommitId(), offset(d.getCommitTime()), d.getBuildVersion(),
        offset(since), offset(until), carried + 1);
      DeployPeriod prev = periods.isEmpty() ? null : periods.getLast();
      if (prev != null && Objects.equals(prev.getCommitId(), p.getCommitId())) {
        prev.setLiveUntil(p.getLiveUntil());
        prev.setDeploys(prev.getDeploys() + p.getDeploys());
      } else {
        periods.add(p);
      }
      carriedSince = null;
      carried = 0;
    }
    Collections.reverse(periods);
    return periods;
  }

  private static OffsetDateTime offset(@Nullable LocalDateTime utc) {
    return utc == null ? null : utc.atOffset(ZoneOffset.UTC);
  }
}
