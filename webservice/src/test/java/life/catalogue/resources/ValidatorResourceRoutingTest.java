package life.catalogue.resources;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.model.Dataset;
import life.catalogue.api.model.User;
import life.catalogue.common.ws.MoreMediaTypes;
import life.catalogue.dao.DatasetDao;
import life.catalogue.dw.jersey.MoreHttpHeaders;
import life.catalogue.importer.ImportManager;

import java.io.IOException;
import java.io.InputStream;
import java.security.Principal;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import io.dropwizard.auth.AuthValueFactoryProvider;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.testing.junit5.DropwizardExtensionsSupport;
import io.dropwizard.testing.junit5.ResourceExtension;
import jakarta.ws.rs.client.Entity;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.SecurityContext;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Posts files to the validator the way the archive validator of the UI does: a single data file goes by its content
 * type to the method that zips it and keeps its name, which tells the importer the ColDP entity of a lone NameUsage.csv.
 * See CatalogueOfLife/checklistbank#1771
 */
@ExtendWith(DropwizardExtensionsSupport.class)
public class ValidatorResourceRoutingTest {
  static final int KEY = 1000;
  static final User USER = user();
  static final ImportManager MANAGER = mock(ImportManager.class);
  static final DatasetDao DAO = mock(DatasetDao.class);

  static final ResourceExtension EXT = ResourceExtension.builder()
    .setMapper(ApiModule.configureMapper(Jackson.newMinimalObjectMapper()))
    .addResource(new ValidatorResource(MANAGER, DAO))
    .addProvider(new AuthValueFactoryProvider.Binder<>(User.class))
    .addProvider(new LoggedIn())
    .build();

  private static User user() {
    var u = new User();
    u.setKey(100);
    u.setUsername("tester");
    return u;
  }

  /**
   * Logs every request in as USER, for the @Auth parameter of the resource.
   */
  static class LoggedIn implements ContainerRequestFilter {
    @Override
    public void filter(ContainerRequestContext req) {
      req.setSecurityContext(new SecurityContext() {
        @Override
        public Principal getUserPrincipal() {
          return USER;
        }

        @Override
        public boolean isUserInRole(String role) {
          return false;
        }

        @Override
        public boolean isSecure() {
          return false;
        }

        @Override
        public String getAuthenticationScheme() {
          return SecurityContext.BASIC_AUTH;
        }
      });
    }
  }

  @BeforeEach
  public void init() {
    reset(MANAGER, DAO);
    when(DAO.createTemp(any(Dataset.class), eq(USER.getKey()))).thenReturn(KEY);
  }

  private Response post(String filename, String contentType) {
    var req = EXT.target("/validator").request(MediaType.APPLICATION_JSON);
    if (filename != null) {
      req = req.header(MoreHttpHeaders.FILENAME, filename);
    }
    return req.post(Entity.entity("ID,parentID,scientificName,rank\n1,,Abies,genus\n", contentType));
  }

  @Test
  public void csv() throws IOException {
    try (Response resp = post("NameUsage.csv", MoreMediaTypes.TEXT_CSV)) {
      assertEquals(200, resp.getStatus());
    }
    verify(MANAGER).upload(eq(KEY), any(InputStream.class), eq(true), eq("NameUsage.csv"), eq("csv"), any(User.class), isNull());
  }

  @Test
  public void textTree() throws IOException {
    try (Response resp = post("Abies.txtree", MediaType.TEXT_PLAIN)) {
      assertEquals(200, resp.getStatus());
    }
    verify(MANAGER).upload(eq(KEY), any(InputStream.class), eq(true), eq("Abies.txtree"), eq("txt"), any(User.class), isNull());
  }

  @Test
  public void archive() throws IOException {
    try (Response resp = post("coldp.zip", MoreMediaTypes.APP_ZIP)) {
      assertEquals(200, resp.getStatus());
    }
    verify(MANAGER).upload(eq(KEY), any(InputStream.class), eq(false), eq("coldp.zip"), isNull(), any(User.class), isNull());
    // as the UI sent archives before, without a name
    try (Response resp = post(null, MediaType.APPLICATION_OCTET_STREAM)) {
      assertEquals(200, resp.getStatus());
    }
    verify(MANAGER).upload(eq(KEY), any(InputStream.class), eq(false), isNull(), isNull(), any(User.class), isNull());
  }

  @Test
  public void spreadsheet() throws IOException {
    try (Response resp = post("checklist.xlsx", MoreMediaTypes.APP_XLSX)) {
      assertEquals(200, resp.getStatus());
    }
    verify(MANAGER).uploadXls(eq(KEY), any(InputStream.class), any(User.class), isNull());
  }

  /**
   * A failed upload removes the temporary dataset again.
   */
  @Test
  public void failedUpload() throws IOException {
    when(MANAGER.upload(anyInt(), any(), anyBoolean(), any(), any(), any(), any())).thenThrow(new IOException("importer offline"));
    try (Response resp = post("NameUsage.csv", MoreMediaTypes.TEXT_CSV)) {
      assertEquals(500, resp.getStatus());
    }
    verify(DAO).delete(KEY, USER.getKey());
  }
}
