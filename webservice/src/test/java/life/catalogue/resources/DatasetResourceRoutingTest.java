package life.catalogue.resources;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.model.Dataset;
import life.catalogue.api.model.User;
import life.catalogue.common.ws.MoreMediaTypes;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.dao.DatasetDao;
import life.catalogue.dw.jersey.exception.NotFoundExceptionMapper;
import life.catalogue.dw.jersey.filter.SuffixAcceptRequestFilter;
import life.catalogue.dw.jersey.filter.VaryAcceptResponseFilter;
import life.catalogue.dw.jersey.writers.DatasetYamlBodyWriter;
import life.catalogue.dw.jersey.writers.EMLBodyWriter;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;

import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import io.dropwizard.auth.AuthValueFactoryProvider;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.testing.junit5.DropwizardExtensionsSupport;
import io.dropwizard.testing.junit5.ResourceExtension;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Requests real urls: the JSON and the metadata formats of a dataset are served by two methods, which jersey picks by the
 * Accept header that SuffixAcceptRequestFilter derives from the url suffix.
 * Only the metadata formats have a Last-Modified date and answer If-Modified-Since.
 */
@ExtendWith(DropwizardExtensionsSupport.class)
public class DatasetResourceRoutingTest {
  static final int KEY = 1;
  static final LocalDateTime CREATED = LocalDateTime.of(2020, 1, 1, 12, 0);
  static final LocalDateTime IMPORTED = LocalDateTime.of(2026, 11, 1, 8, 30);
  static final LocalDateTime MODIFIED = LocalDateTime.of(2026, 11, 20, 14, 5, 7, 123_000_000);
  static final String BROWSER = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";

  static final DatasetDao DAO = dao();

  static final ResourceExtension EXT = ResourceExtension.builder()
    .setMapper(ApiModule.configureMapper(Jackson.newMinimalObjectMapper()))
    .addResource(new DatasetResource(mock(SqlSessionFactory.class), mock(JobExecutor.class), DAO))
    // the write methods of the resource take an @Auth user
    .addProvider(new AuthValueFactoryProvider.Binder<>(User.class))
    .addProvider(SuffixAcceptRequestFilter.class)
    .addProvider(VaryAcceptResponseFilter.class)
    .addProvider(EMLBodyWriter.class)
    .addProvider(DatasetYamlBodyWriter.class)
    .addProvider(NotFoundExceptionMapper.class)
    .build();

  private static DatasetDao dao() {
    var d = new Dataset();
    d.setKey(KEY);
    d.setTitle("Lepidoptera of the world");
    d.setCreated(CREATED);
    d.setImported(IMPORTED);
    d.setModified(MODIFIED);
    DatasetDao dao = mock(DatasetDao.class);
    when(dao.get(KEY)).thenReturn(d);
    return dao;
  }

  private static Date date(LocalDateTime ldt) {
    return Date.from(ldt.withNano(0).atZone(ZoneId.systemDefault()).toInstant());
  }

  private Response get(String path, String accept, String ifModifiedSince) {
    var req = EXT.target(path).request();
    if (accept != null) {
      req = req.header(HttpHeaders.ACCEPT, accept);
    }
    if (ifModifiedSince != null) {
      req = req.header(HttpHeaders.IF_MODIFIED_SINCE, ifModifiedSince);
    }
    return req.get();
  }

  @Test
  public void lastModified() {
    var d = new Dataset();
    assertNull(DatasetResource.lastModified(d));
    d.setCreated(CREATED);
    d.setModified(IMPORTED);
    // an import sets the version DOI without touching modified
    d.setImported(MODIFIED);
    assertEquals(date(MODIFIED).getTime(), DatasetResource.lastModified(d).getTime() / 1000 * 1000);
    d.setModified(MODIFIED.plusDays(1));
    assertEquals(date(MODIFIED.plusDays(1)).getTime(), DatasetResource.lastModified(d).getTime() / 1000 * 1000);
  }

  @Test
  public void metadataNotModified() {
    for (String path : new String[]{"/dataset/" + KEY + ".xml", "/dataset/" + KEY + ".yaml"}) {
      String lastModified;
      try (Response resp = get(path, null, null)) {
        assertEquals(200, resp.getStatus(), path);
        assertEquals(date(MODIFIED), resp.getLastModified(), path);
        assertTrue(resp.readEntity(String.class).contains("Lepidoptera of the world"), path);
        lastModified = resp.getHeaderString(HttpHeaders.LAST_MODIFIED);
      }
      try (Response resp = get(path, null, lastModified)) {
        assertEquals(304, resp.getStatus(), path);
        assertEquals(lastModified, resp.getHeaderString(HttpHeaders.LAST_MODIFIED), path);
        assertEquals(HttpHeaders.ACCEPT, resp.getHeaderString(HttpHeaders.VARY), path);
        assertFalse(resp.hasEntity(), path);
      }
    }
  }

  @Test
  public void metadataFormats() {
    try (Response resp = get("/dataset/" + KEY + ".xml", null, null)) {
      assertEquals(MediaType.APPLICATION_XML_TYPE, resp.getMediaType());
    }
    try (Response resp = get("/dataset/" + KEY + ".yaml", null, null)) {
      assertEquals(MoreMediaTypes.TEXT_YAML, resp.getMediaType().toString());
    }
    // browsers prefer xml over anything else
    try (Response resp = get("/dataset/" + KEY, BROWSER, null)) {
      assertEquals(200, resp.getStatus());
      assertEquals(MediaType.APPLICATION_XML_TYPE, resp.getMediaType());
      assertNotNull(resp.getLastModified());
    }
  }

  /**
   * The JSON carries values that change without a timestamp, like the size of a project, so it is always served in full.
   */
  @Test
  public void jsonHasNoDate() {
    // no Accept is rewritten to application/json,*/* just like */*, which the in memory connector cannot rewrite:
    // it hands the filter a read only view of the headers the client did send
    for (String accept : new String[]{null, MediaType.APPLICATION_JSON}) {
      try (Response resp = get("/dataset/" + KEY, accept, "Fri, 31 Dec 2100 23:59:59 GMT")) {
        assertEquals(200, resp.getStatus(), accept);
        assertEquals(MediaType.APPLICATION_JSON_TYPE, resp.getMediaType(), accept);
        assertNull(resp.getHeaderString(HttpHeaders.LAST_MODIFIED), accept);
        assertEquals(KEY, resp.readEntity(Dataset.class).getKey(), accept);
      }
    }
    try (Response resp = get("/dataset/" + KEY + ".json", null, null)) {
      assertEquals(MediaType.APPLICATION_JSON_TYPE, resp.getMediaType());
    }
  }

  @Test
  public void unknownDataset() {
    try (Response resp = get("/dataset/99.xml", null, "Fri, 31 Dec 2100 23:59:59 GMT")) {
      assertEquals(404, resp.getStatus());
    }
    try (Response resp = get("/dataset/99", null, null)) {
      assertEquals(404, resp.getStatus());
    }
  }
}
