package life.catalogue.matching;

import life.catalogue.api.vocab.JobPriority;
import life.catalogue.common.lang.Exceptions;
import life.catalogue.concurrent.GlobalBlockingJob;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.event.EventBroker;
import life.catalogue.matching.nidx.NameIndex;

import java.util.ArrayList;
import java.util.List;

import javax.annotation.Nullable;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

/**
 * Matches the names and, for projects, the archived names of every dataset that lack a name match.
 *
 * It goes dataset by dataset. A single query for the names of all datasets without a match is an anti join of the whole
 * name table, which on prod spilled more than temp_file_limit to disk and failed before it even got to the archive
 * (2026-11-24, after the hybrid formula matches had been dropped for checklistbank#1755). One dataset failing must not
 * keep the others from being matched either, so the job carries on and fails at the end, naming the datasets.
 */
public class GlobalMatcherJob extends GlobalBlockingJob {
  private final GlobalMatcher gm;
  public GlobalMatcherJob(int userKey, SqlSessionFactory factory, NameIndex ni, EventBroker bus) {
    super(userKey, JobPriority.HIGH);
    this.gm = new GlobalMatcher(factory, ni, bus, userKey);
  }

  @Override
  public void execute() throws Exception {
    gm.run();
  }

  @VisibleForTesting
  static class GlobalMatcher implements Runnable {
    private static final Logger LOG = LoggerFactory.getLogger(GlobalMatcher.class);
    private final SqlSessionFactory factory;
    private final DatasetMatcher matcher;
    private final int userKey;
    private final List<Integer> failed = new ArrayList<>();
    private int changed = 0;

    GlobalMatcher(SqlSessionFactory factory, NameIndex ni, @Nullable EventBroker bus, int userKey) {
      this(factory, new DatasetMatcher(factory, ni, bus), userKey);
    }

    @VisibleForTesting
    GlobalMatcher(SqlSessionFactory factory, DatasetMatcher matcher, int userKey) {
      this.factory = factory;
      this.matcher = matcher;
      this.userKey = userKey;
    }

    @Override
    public void run() throws RuntimeException {
      final List<Integer> keys;
      try (SqlSession session = factory.openSession(true)) {
        keys = session.getMapper(DatasetMapper.class).keys(false);
      }
      LOG.info("Create missing name matches for all {} datasets, archived names of projects included", keys.size());
      int counter = 0;
      for (int key : keys) {
        Exceptions.runtimeInterruptIfCancelled("Rematching interrupted");
        try {
          if (matcher.match(key, true, true, userKey)) {
            changed++;
          }
        } catch (RuntimeException e) {
          // DatasetMatcher logged it already
          failed.add(key);
        }
        if (++counter % 1000 == 0) {
          LOG.info("Matched missing names of {} of {} datasets: {} changed, {} failed, {} names matched, {} not matching",
            counter, keys.size(), changed, failed.size(), matcher.getTotal(), matcher.getNomatch());
        }
      }
      LOG.info("Matched missing names of {} datasets: {} changed, {} failed, {} names matched, {} not matching",
        keys.size(), changed, failed.size(), matcher.getTotal(), matcher.getNomatch());
      if (!failed.isEmpty()) {
        throw new IllegalStateException("Failed to match the missing names of " + failed.size() + " datasets: "
          + (failed.size() > 100 ? failed.subList(0, 100) + " ..." : failed));
      }
    }

    int getChanged() {
      return changed;
    }

    List<Integer> getFailed() {
      return failed;
    }
  }

}
