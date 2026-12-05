package life.catalogue.matching;

import life.catalogue.api.event.DatasetDataChanged;
import life.catalogue.api.event.Event;
import life.catalogue.api.event.Listener;
import life.catalogue.api.vocab.Users;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.event.EventBroker;
import life.catalogue.junit.PgSetupRule;
import life.catalogue.junit.SqlSessionFactoryRule;
import life.catalogue.junit.TestDataRule;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.matching.nidx.NameIndexFactory;
import life.catalogue.matching.nidx.NamesIndexConfig;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.apache.ibatis.session.SqlSession;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * The archive fixture has a project 3 whose 4 archived usages have no match at all, and releases 12, 13 and 14 whose
 * names are all matched. Dropping the matches of release 13 mirrors the hybrid formula rematch of checklistbank#1755.
 */
public class GlobalMatcherJobTest {

  @ClassRule
  public static PgSetupRule pgSetupRule = new PgSetupRule();

  @Rule
  public TestDataRule testDataRule = TestDataRule.archive();

  private NameIndex nidx;
  private RecordingBroker bus;

  @Before
  public void init() throws Exception {
    nidx = NameIndexFactory.build(NamesIndexConfig.memory(512), SqlSessionFactoryRule.getSqlSessionFactory(),
      AuthorshipNormalizer.createWithoutAuthormap()).started();
    bus = new RecordingBroker();
    execute("DELETE FROM name_match WHERE dataset_key = 13");
  }

  @Test
  public void matchMissing() throws Exception {
    assertEquals(4, count("SELECT count(*) FROM name_usage_archive WHERE dataset_key = 3"));
    assertEquals(4, unmatchedArchive());
    assertEquals(4, unmatchedNames(13));

    var gm = new GlobalMatcherJob.GlobalMatcher(SqlSessionFactoryRule.getSqlSessionFactory(), nidx, bus, Users.TESTER);
    gm.run();

    assertEquals(0, unmatchedArchive());
    assertEquals(0, unmatchedNames(12));
    assertEquals(0, unmatchedNames(13));
    assertEquals(0, unmatchedNames(14));
    assertTrue(gm.getFailed().isEmpty());
    assertEquals(2, gm.getChanged());
    // only the project with its archive and the release that lost its matches changed, the others publish nothing
    assertEquals(Set.of(3, 13), bus.changedDatasets());
    assertEquals(2, bus.events.size());

    // a second run finds nothing to do and publishes nothing
    bus.events.clear();
    gm = new GlobalMatcherJob.GlobalMatcher(SqlSessionFactoryRule.getSqlSessionFactory(), nidx, bus, Users.TESTER);
    gm.run();
    assertEquals(0, gm.getChanged());
    assertTrue(bus.events.isEmpty());
  }

  /**
   * A failing dataset must not keep the others, and above all the archive, from being matched.
   */
  @Test
  public void carryOnAfterFailure() throws Exception {
    var matcher = new DatasetMatcher(SqlSessionFactoryRule.getSqlSessionFactory(), nidx, bus) {
      @Override
      public boolean match(int datasetKey, boolean allowInserts, boolean onlyMissingMatches, int userKey) {
        if (datasetKey == 12) {
          throw new IllegalStateException("temporary file size exceeds temp_file_limit");
        }
        return super.match(datasetKey, allowInserts, onlyMissingMatches, userKey);
      }
    };
    var gm = new GlobalMatcherJob.GlobalMatcher(SqlSessionFactoryRule.getSqlSessionFactory(), matcher, Users.TESTER);
    var e = assertThrows(IllegalStateException.class, gm::run);
    assertTrue(e.getMessage(), e.getMessage().contains("[12]"));
    assertEquals(List.of(12), gm.getFailed());

    // datasets after the failed one were matched all the same
    assertEquals(0, unmatchedArchive());
    assertEquals(0, unmatchedNames(13));
    assertEquals(Set.of(3, 13), bus.changedDatasets());
  }

  private static int unmatchedArchive() throws SQLException {
    return count("SELECT count(*) FROM name_usage_archive a WHERE a.dataset_key = 3 AND NOT EXISTS ("
      + "SELECT 1 FROM name_usage_archive_match m WHERE m.dataset_key = a.dataset_key AND m.usage_id = a.id)");
  }

  private static int unmatchedNames(int datasetKey) throws SQLException {
    return count("SELECT count(*) FROM name n WHERE n.dataset_key = " + datasetKey + " AND NOT EXISTS ("
      + "SELECT 1 FROM name_match m WHERE m.dataset_key = n.dataset_key AND m.name_id = n.id)");
  }

  private static void execute(String sql) throws SQLException {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true);
         Statement st = session.getConnection().createStatement()
    ) {
      st.execute(sql);
    }
  }

  private static int count(String sql) throws SQLException {
    try (SqlSession session = SqlSessionFactoryRule.getSqlSessionFactory().openSession(true);
         Statement st = session.getConnection().createStatement();
         ResultSet rs = st.executeQuery(sql)
    ) {
      rs.next();
      return rs.getInt(1);
    }
  }

  static class RecordingBroker implements EventBroker {
    final List<Event> events = new ArrayList<>();

    Set<Integer> changedDatasets() {
      Set<Integer> keys = new TreeSet<>();
      for (Event e : events) {
        if (e instanceof DatasetDataChanged dc) {
          keys.add(dc.datasetKey);
        }
      }
      return keys;
    }

    @Override
    public void register(Listener listener) {
    }

    @Override
    public void publish(Event event) {
      events.add(event);
    }

    @Override
    public boolean isHealthy() {
      return true;
    }

    @Override
    public String status() {
      return "recording";
    }

    @Override
    public List<String> recent() {
      return List.of();
    }

    @Override
    public void start() {
    }

    @Override
    public void stop() {
    }

    @Override
    public boolean hasStarted() {
      return true;
    }
  }
}
