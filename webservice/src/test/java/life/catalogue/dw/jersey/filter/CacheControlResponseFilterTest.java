package life.catalogue.dw.jersey.filter;

import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.junit.DatasetInfoCacheMockRule;

import org.junit.Rule;
import org.junit.Test;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class CacheControlResponseFilterTest {
  static final int PROJECT = 3;
  static final int RELEASE = 10;
  static final int PRIVATE_RELEASE = 11;
  static final int EXTERNAL = 12;
  static final int PRIVATE_EXTERNAL = 13;

  @Rule
  public final DatasetInfoCacheMockRule infoCache = new DatasetInfoCacheMockRule()
    .put(PROJECT, DatasetOrigin.PROJECT, null)
    .put(RELEASE, DatasetOrigin.RELEASE, PROJECT)
    .putPrivate(PRIVATE_RELEASE, DatasetOrigin.RELEASE, PROJECT)
    .put(EXTERNAL, DatasetOrigin.EXTERNAL, null)
    .putPrivate(PRIVATE_EXTERNAL, DatasetOrigin.EXTERNAL, null);

  @Test
  public void privateDatasetsAreNotCached() throws Exception {
    assertTrue(cacheControl(RELEASE).startsWith("public, max-age=604800"));
    assertTrue(cacheControl(EXTERNAL).startsWith("public, max-age=3600"));

    final String none = "must-revalidate,no-cache,no-store";
    assertEquals(none, cacheControl(PROJECT));
    assertEquals(none, cacheControl(PRIVATE_RELEASE));
    assertEquals(none, cacheControl(PRIVATE_EXTERNAL));
  }

  private static String cacheControl(int datasetKey) throws Exception {
    var uri = mock(UriInfo.class);
    when(uri.getPath()).thenReturn("dataset/" + datasetKey + "/taxon/1");
    MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
    params.putSingle("key", String.valueOf(datasetKey));
    when(uri.getPathParameters()).thenReturn(params);
    var req = mock(ContainerRequestContext.class);
    when(req.getMethod()).thenReturn("GET");
    when(req.getUriInfo()).thenReturn(uri);
    MultivaluedMap<String, Object> headers = new MultivaluedHashMap<>();
    var resp = mock(ContainerResponseContext.class);
    when(resp.getStatus()).thenReturn(200);
    when(resp.getHeaders()).thenReturn(headers);
    new CacheControlResponseFilter().filter(req, resp);
    return (String) headers.getFirst(HttpHeaders.CACHE_CONTROL);
  }
}
