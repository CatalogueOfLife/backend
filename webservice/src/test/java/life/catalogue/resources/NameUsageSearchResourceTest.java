package life.catalogue.resources;

import life.catalogue.api.model.Page;
import life.catalogue.api.search.NameUsageSearchParameter;
import life.catalogue.api.search.NameUsageSearchRequest;
import life.catalogue.es.search.NameUsageSearchService;

import java.util.Optional;
import java.util.Set;

import org.junit.Test;

import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;

import static life.catalogue.api.search.NameUsageSearchParameter.*;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * The search across datasets refuses the parameters that address a record within one dataset.
 */
public class NameUsageSearchResourceTest {

  static NameUsageSearchRequest filter(NameUsageSearchParameter param, Object value) {
    var req = new NameUsageSearchRequest();
    req.addFilter(param, value);
    return req;
  }

  static NameUsageSearchRequest facet(NameUsageSearchParameter param) {
    var req = new NameUsageSearchRequest();
    req.addFacet(param);
    return req;
  }

  @Test
  public void datasetScopedFilters() {
    for (var p : Set.of(TAXON_ID, SECTOR_KEY, PUBLISHED_IN_ID)) {
      var val = p.type() == Integer.class ? "4" : "x";
      assertThrows(p.name(), IllegalArgumentException.class, () -> NameUsageSearchResource.checkGlobalRequest(filter(p, val)));
      // a single dataset makes no difference, the dataset search is the place for them
      var req = filter(p, val);
      req.setDatasetFilter(3);
      assertThrows(p.name(), IllegalArgumentException.class, () -> NameUsageSearchResource.checkGlobalRequest(req));
    }
  }

  @Test
  public void idFacets() {
    for (var p : Set.of(TAXON_ID, SECTOR_KEY, PUBLISHED_IN_ID, USAGE_ID, NAME_ID)) {
      assertThrows(p.name(), IllegalArgumentException.class, () -> NameUsageSearchResource.checkGlobalRequest(facet(p)));
    }
  }

  @Test
  public void allowed() {
    NameUsageSearchResource.checkGlobalRequest(new NameUsageSearchRequest());
    NameUsageSearchResource.checkGlobalRequest(filter(USAGE_ID, "x"));
    NameUsageSearchResource.checkGlobalRequest(filter(NAME_ID, "x"));
    NameUsageSearchResource.checkGlobalRequest(filter(DATASET_KEY, "3"));
    NameUsageSearchResource.checkGlobalRequest(filter(SECTOR_DATASET_KEY, "3"));
    NameUsageSearchResource.checkGlobalRequest(facet(RANK));
    NameUsageSearchResource.checkGlobalRequest(facet(DATASET_KEY));
  }

  @Test
  public void searchRejectsQueryParam() throws Exception {
    var service = mock(NameUsageSearchService.class);
    var resource = new NameUsageSearchResource(null, service, null);
    var params = new MultivaluedHashMap<String, String>();
    params.add("taxonId", "x");
    var uri = mock(UriInfo.class);
    when(uri.getQueryParameters()).thenReturn(params);

    var e = assertThrows(IllegalArgumentException.class,
      () -> resource.search(new NameUsageSearchRequest(), new Page(), null, uri, Optional.empty())
    );
    // not the IllegalArgumentException of an unknown parameter name
    assertTrue(e.getMessage(), e.getMessage().contains("TAXON_ID"));
    verify(service, never()).search(any(), any());
  }
}
