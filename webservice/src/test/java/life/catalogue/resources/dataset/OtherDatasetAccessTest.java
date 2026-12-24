package life.catalogue.resources.dataset;

import life.catalogue.api.model.User;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.config.MatchingConfig;
import life.catalogue.junit.DatasetInfoCacheMockRule;
import life.catalogue.matching.MatchingRequest;
import life.catalogue.matching.UsageMatcherFactory;
import life.catalogue.printer.DatasetDiffService;

import java.util.List;
import java.util.Set;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import jakarta.ws.rs.ForbiddenException;

import static org.junit.Assert.assertThrows;
import static org.mockito.Mockito.*;

/**
 * Resources that read a second dataset next to the one in their path must not hand out a private one.
 */
public class OtherDatasetAccessTest {
  static final int PUBLIC = 10;
  static final int PRIVATE = 11;

  @Rule
  public final DatasetInfoCacheMockRule infoCache = new DatasetInfoCacheMockRule()
    .put(PUBLIC, DatasetOrigin.EXTERNAL, null)
    .putPrivate(PRIVATE, DatasetOrigin.EXTERNAL, null);

  final SqlSessionFactory factory = mock(SqlSessionFactory.class);
  final JobExecutor exec = mock(JobExecutor.class);
  User stranger;
  User reviewer;

  @Before
  public void setup() {
    stranger = new User();
    stranger.setKey(100);
    reviewer = new User();
    reviewer.setKey(101);
    reviewer.addDatasetRole(User.Role.REVIEWER, PRIVATE);
  }

  @Test
  public void namesDiff() {
    var service = mock(DatasetDiffService.class);
    var resource = new DatasetDiffResource(service);
    assertThrows(ForbiddenException.class, () ->
      resource.diffNames(PUBLIC, PRIVATE, List.of(), List.of(), null, true, true, false, null, Set.of(), stranger));
    verifyNoInteractions(service);

    resource.diffNames(PUBLIC, PRIVATE, List.of(), List.of(), null, true, true, false, null, Set.of(), reviewer);
    verify(service).datasetNamesDiff(101, PUBLIC, List.of(), PRIVATE, List.of(), null, true, true, false, null, Set.of());
  }

  @Test
  public void taxonomicAlignment() {
    var resource = new DatasetTaxDiffResource(exec, factory, null, null);
    assertThrows(ForbiddenException.class, () -> resource.taxdiff(PUBLIC, PRIVATE, null, null, stranger));
    verifyNoInteractions(exec);
  }

  @Test
  public void matching() {
    var resource = new NameUsageMatchingResource(new MatchingConfig(), exec, factory, mock(UsageMatcherFactory.class));
    var req = new MatchingRequest();
    req.setSourceDatasetKey(PRIVATE);
    assertThrows(ForbiddenException.class, () -> resource.matchSourceJob(PUBLIC, req, stranger));
    verifyNoInteractions(exec);
  }

  @Test
  public void sectorMetrics() {
    var resource = new SectorResource(null, null, null, null);
    assertThrows(ForbiddenException.class, () -> resource.compareSyncMetrics(PUBLIC, PRIVATE, 0.1, stranger, mock(SqlSession.class)));
  }
}
