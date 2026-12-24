package life.catalogue.gbifsync;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.model.Dataset;
import life.catalogue.api.model.DatasetGBIF;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.JobStatus;
import life.catalogue.api.vocab.Users;
import life.catalogue.config.GbifConfig;
import life.catalogue.dao.DatasetDao;
import life.catalogue.db.mapper.DatasetMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.glassfish.jersey.client.ClientConfig;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.jakarta.rs.json.JacksonJsonProvider;
import com.sun.net.httpserver.HttpServer;

import jakarta.ws.rs.client.Client;
import jakarta.ws.rs.client.ClientBuilder;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * The full sync deletes the datasets it did not see in GBIF. That must not include those it failed to read:
 * a dataset deleted by mistake is created again by the next sync, but with another key.
 * The registry of this test has 3 pages with a single dataset each, all of which exist in ChecklistBank already.
 * A 4th dataset only exists in ChecklistBank.
 */
public class GbifSyncDeletionTest {
  private static final int PAGE_SIZE = 100;
  private static final int REMOVED = 4;

  private HttpServer server;
  private volatile Integer failingPage;
  private Client client;
  private GbifConfig cfg;
  private DatasetDao dao;
  private SqlSessionFactory factory;

  @Before
  public void init() throws Exception {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/v1/dataset", ex -> {
      String query = ex.getRequestURI().getQuery();
      int status = 200;
      String body;
      if (query.contains("limit=0")) {
        body = "{\"count\":3,\"endOfRecords\":true,\"results\":[]}";
      } else {
        int page = 1 + Integer.parseInt(query.replaceAll("^.*offset=(\\d+).*$", "$1")) / PAGE_SIZE;
        if (failingPage != null && failingPage == page) {
          status = 503;
          body = "{}";
        } else {
          body = "{\"count\":3,\"endOfRecords\":" + (page >= 3) + ",\"results\":[" + (page > 3 ? "" : dataset(page)) + "]}";
        }
      }
      byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
      ex.getResponseHeaders().add("Content-Type", "application/json");
      ex.sendResponseHeaders(status, bytes.length);
      ex.getResponseBody().write(bytes);
      ex.close();
    });
    server.start();

    cfg = new GbifConfig();
    cfg.api = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/";
    client = ClientBuilder.newClient(new ClientConfig(
      new JacksonJsonProvider(ApiModule.MAPPER).configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
    ));

    List<DatasetGBIF> existing = new ArrayList<>();
    DatasetMapper dm = mock(DatasetMapper.class);
    for (int key = 1; key <= REMOVED; key++) {
      var g = new DatasetGBIF();
      g.setKey(key);
      g.setGbifKey(uuid(key));
      g.setGbifModified(LocalDateTime.of(2026, 1, 1, 0, 0));
      g.setDataAccess("http://example.org/" + key + ".zip");
      g.setDataFormat("dwca");
      existing.add(g);
      var d = new Dataset();
      d.setKey(key);
      d.setGbifKey(uuid(key));
      d.setOrigin(DatasetOrigin.EXTERNAL);
      d.setCreated(LocalDateTime.now().minusYears(1));
      when(dm.get(key)).thenReturn(d);
    }
    when(dm.listGBIF()).thenReturn(existing);
    when(dm.listKeysSyncedFromGBIF()).thenReturn(List.of(1, 2, 3, REMOVED));
    SqlSession session = mock(SqlSession.class);
    when(session.getMapper(DatasetMapper.class)).thenReturn(dm);
    factory = mock(SqlSessionFactory.class);
    when(factory.openSession()).thenReturn(session);
    dao = mock(DatasetDao.class);
  }

  @After
  public void destroy() {
    client.close();
    server.stop(0);
  }

  private static UUID uuid(int key) {
    return UUID.fromString("00000000-0000-0000-0000-00000000000" + key);
  }

  private static String dataset(int key) {
    return "{\"key\":\"" + uuid(key) + "\",\"type\":\"CHECKLIST\",\"title\":\"Checklist " + key + "\","
      + "\"license\":\"http://creativecommons.org/licenses/by/4.0/legalcode\",\"modified\":\"2026-01-01T00:00:00.000+00:00\","
      + "\"contacts\":[],\"identifiers\":[],\"comments\":[],\"taxonomicCoverages\":[],\"geographicCoverages\":[],"
      + "\"temporalCoverages\":[],\"bibliographicCitations\":[],"
      + "\"endpoints\":[{\"type\":\"DWC_ARCHIVE\",\"url\":\"http://example.org/" + key + ".zip\"}]}";
  }

  /** retries immediately */
  private DatasetPager pager(LocalDate since) {
    return new DatasetPager(client, cfg, since, new GbifRegistryCache(client, cfg)) {
      @Override
      void backoff(int tries) {
      }
    };
  }

  private void sync() {
    var job = new GbifSyncJob(cfg, client, dao, factory, new GbifRegistryCache(client, cfg), Users.GBIF_SYNC, false) {
      @Override
      DatasetPager buildPager(LocalDate since) {
        return pager(since);
      }
    };
    job.run();
    assertEquals(String.valueOf(job.getError()), JobStatus.FINISHED, job.getStatus());
  }

  @Test
  public void deleteRemoved() {
    sync();
    verify(dao).delete(REMOVED, Users.GBIF_SYNC);
    verify(dao, times(1)).delete(anyInt(), anyInt());
  }

  @Test
  public void keepAllIfPageFails() {
    failingPage = 2;
    sync();
    verify(dao, never()).delete(anyInt(), anyInt());
  }

  @Test
  public void keepAllIfLastPageFails() {
    failingPage = 3;
    sync();
    verify(dao, never()).delete(anyInt(), anyInt());
  }

  @Test
  public void pagerComplete() throws Exception {
    var pager = pager(null);
    assertFalse("nothing was read yet", pager.isComplete());
    while (pager.hasNext()) {
      assertEquals(1, pager.next().size());
    }
    assertTrue(pager.isComplete());

    failingPage = 1;
    pager = pager(null);
    int seen = 0;
    while (pager.hasNext()) {
      seen += pager.next().size();
    }
    assertEquals("the pages after a failing one are still read", 2, seen);
    assertFalse(pager.isComplete());
  }
}
