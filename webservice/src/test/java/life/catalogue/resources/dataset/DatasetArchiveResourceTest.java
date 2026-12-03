package life.catalogue.resources.dataset;

import life.catalogue.WsServerConfig;
import life.catalogue.config.NormalizerConfig;
import life.catalogue.db.mapper.DatasetImportMapper;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.dw.jersey.exception.NotFoundExceptionMapper;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Date;
import java.util.Locale;

import org.apache.commons.io.FileUtils;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import io.dropwizard.testing.junit5.DropwizardExtensionsSupport;
import io.dropwizard.testing.junit5.ResourceExtension;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Requests real urls, as the Last-Modified header and the 304 come from jersey's evaluation of the request preconditions.
 */
@ExtendWith(DropwizardExtensionsSupport.class)
public class DatasetArchiveResourceTest {
  // imported successfully with attempt 3, attempt 4 is still running and already the latest archive
  static final int KEY = 1001;
  // never imported successfully, the latest archive is attempt 5
  static final int FAILED_KEY = 1002;
  // no archive at all
  static final int EMPTY_KEY = 1003;
  // with millis, which the http date drops
  static final LocalDateTime FINISHED3 = LocalDateTime.of(2026, 11, 20, 14, 5, 7, 123_000_000);
  static final LocalDateTime FINISHED5 = LocalDateTime.of(2026, 11, 21, 9, 0, 0);
  static final DateTimeFormatter HTTP_DATE = DateTimeFormatter.ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);

  static final WsServerConfig CFG = config();
  static final SqlSessionFactory FACTORY = mock(SqlSessionFactory.class);
  static final SqlSession SESSION = mock(SqlSession.class);
  static final DatasetMapper DM = mock(DatasetMapper.class);
  static final DatasetImportMapper DIM = mock(DatasetImportMapper.class);

  static final ResourceExtension EXT = ResourceExtension.builder()
    .addResource(new DatasetArchiveResource(CFG, FACTORY))
    .addProvider(NotFoundExceptionMapper.class)
    .build();

  private static WsServerConfig config() {
    try {
      var cfg = new WsServerConfig();
      cfg.normalizer.archiveDir = Files.createTempDirectory("archives").toFile();
      var n = cfg.normalizer;
      archive(n.archive(KEY, 3), "good");
      archive(n.archive(KEY, 4), "running");
      Files.createSymbolicLink(n.lastestArchiveSymlink(KEY).toPath(), n.archive(KEY, 4).toPath());
      archive(n.archive(FAILED_KEY, 5), "failed");
      Files.createSymbolicLink(n.lastestArchiveSymlink(FAILED_KEY).toPath(), n.archive(FAILED_KEY, 5).toPath());
      return cfg;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void archive(File f, String content) throws IOException {
    f.getParentFile().mkdirs();
    Files.writeString(f.toPath(), content);
  }

  @AfterAll
  static void cleanup() throws IOException {
    FileUtils.deleteDirectory(CFG.normalizer.archiveDir);
  }

  @BeforeEach
  void mockDb() {
    reset(FACTORY, SESSION, DM, DIM);
    when(FACTORY.openSession()).thenReturn(SESSION);
    when(SESSION.getMapper(DatasetMapper.class)).thenReturn(DM);
    when(SESSION.getMapper(DatasetImportMapper.class)).thenReturn(DIM);
    when(DM.lastImportAttempt(KEY)).thenReturn(3);
    when(DM.lastImportAttempt(FAILED_KEY)).thenReturn(null);
    when(DM.lastImportAttempt(EMPTY_KEY)).thenReturn(null);
    when(DIM.finished(KEY, 3)).thenReturn(FINISHED3);
    when(DIM.finished(KEY, 4)).thenReturn(null);
    when(DIM.finished(FAILED_KEY, 5)).thenReturn(FINISHED5);
  }

  private static Date date(LocalDateTime ldt) {
    return Date.from(ldt.withNano(0).atZone(ZoneId.systemDefault()).toInstant());
  }

  private static String httpDate(LocalDateTime ldt) {
    return HTTP_DATE.format(ldt.atZone(ZoneId.systemDefault()).withZoneSameInstant(ZoneOffset.UTC));
  }

  private Response get(String path, String ifModifiedSince) {
    return get(path, null, ifModifiedSince);
  }

  private Response get(String path, Integer attempt, String ifModifiedSince) {
    var target = EXT.target(path);
    if (attempt != null) {
      target = target.queryParam("attempt", attempt);
    }
    var req = target.request();
    if (ifModifiedSince != null) {
      req = req.header(HttpHeaders.IF_MODIFIED_SINCE, ifModifiedSince);
    }
    return req.get();
  }

  /**
   * The archive served without an explicit attempt is the one of the last successful import, not the latest stored one:
   * the latest symlink already moves to a new upload before its import ran, so a broken upload would be served.
   */
  @Test
  public void currentArchive() throws Exception {
    NormalizerConfig n = CFG.normalizer;
    File latest = n.lastestArchiveSymlink(KEY);
    assertEquals(new DatasetArchiveResource.Archive(n.archive(KEY, 3), 3), DatasetArchiveResource.currentArchive(n, KEY, 3));
    // never imported successfully: the latest archive is all there is, the attempt comes from the symlink target
    assertEquals(new DatasetArchiveResource.Archive(latest, 4), DatasetArchiveResource.currentArchive(n, KEY, null));
    // the archive of the current attempt is gone
    assertEquals(new DatasetArchiveResource.Archive(latest, 4), DatasetArchiveResource.currentArchive(n, KEY, 2));
    // no archive at all
    assertEquals(new DatasetArchiveResource.Archive(n.lastestArchiveSymlink(EMPTY_KEY), null),
      DatasetArchiveResource.currentArchive(n, EMPTY_KEY, null));
  }

  @Test
  public void lastModifiedIsImportFinished() {
    try (Response resp = get("/dataset/" + KEY + "/archive", null)) {
      assertEquals(200, resp.getStatus());
      assertEquals(date(FINISHED3), resp.getLastModified());
      assertEquals("good", resp.readEntity(String.class));
    }
  }

  @Test
  public void notModified() {
    String lastModified;
    try (Response resp = get("/dataset/" + KEY + "/archive", null)) {
      lastModified = resp.getHeaderString(HttpHeaders.LAST_MODIFIED);
    }
    try (Response resp = get("/dataset/" + KEY + "/archive", lastModified)) {
      assertEquals(304, resp.getStatus());
      assertEquals(lastModified, resp.getHeaderString(HttpHeaders.LAST_MODIFIED));
      assertFalse(resp.hasEntity());
    }
    // later than the import
    try (Response resp = get("/dataset/" + KEY + "/archive", httpDate(FINISHED3.plusDays(1)))) {
      assertEquals(304, resp.getStatus());
    }
  }

  @Test
  public void modified() {
    try (Response resp = get("/dataset/" + KEY + "/archive", httpDate(FINISHED3.minusSeconds(1)))) {
      assertEquals(200, resp.getStatus());
      assertEquals("good", resp.readEntity(String.class));
    }
    // a malformed date is ignored
    try (Response resp = get("/dataset/" + KEY + "/archive", "yesterday")) {
      assertEquals(200, resp.getStatus());
    }
  }

  /**
   * An attempt whose import has not finished has no date and is always served in full.
   */
  @Test
  public void unfinishedAttempt() {
    try (Response resp = get("/dataset/" + KEY + "/archive", 4, httpDate(FINISHED3.plusDays(1)))) {
      assertEquals(200, resp.getStatus());
      assertNull(resp.getHeaderString(HttpHeaders.LAST_MODIFIED));
      assertEquals("running", resp.readEntity(String.class));
    }
    try (Response resp = get("/dataset/" + KEY + "/archive", 3, httpDate(FINISHED3))) {
      assertEquals(304, resp.getStatus());
    }
  }

  @Test
  public void latestArchiveOfFailedDataset() {
    try (Response resp = get("/dataset/" + FAILED_KEY + "/archive", null)) {
      assertEquals(200, resp.getStatus());
      assertEquals(date(FINISHED5), resp.getLastModified());
      assertEquals("failed", resp.readEntity(String.class));
    }
  }

  @Test
  public void missing() {
    try (Response resp = get("/dataset/" + EMPTY_KEY + "/archive", httpDate(FINISHED3))) {
      assertEquals(404, resp.getStatus());
    }
    try (Response resp = get("/dataset/" + KEY + "/archive", 7, null)) {
      assertEquals(404, resp.getStatus());
    }
    // the 404 comes first
    verify(DIM, never()).finished(KEY, 7);
  }
}
