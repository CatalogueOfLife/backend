package life.catalogue.basgroup;

import life.catalogue.TestUtils;
import life.catalogue.api.model.LinneanNameUsage;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.dao.DatasetInfoCache;

import org.gbif.nameparser.api.Authorship;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.util.List;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.junit.MockitoJUnitRunner;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@RunWith(MockitoJUnitRunner.class)
public class HomotypicConsolidatorTest {
  private final DatasetInfoCache infoCache = DatasetInfoCache.CACHE;

  /**
   * The mocked info cache replaces the global one. Left in place it answers every later test class of the same JVM
   * with a COL project, which failed IdentifierScopeResolverTest and DoiHandlerTest depending on the forks.
   */
  @After
  public void restoreInfoCache() {
    DatasetInfoCache.CACHE = infoCache;
  }

  @Test
  public void findPrimaryUsage() throws Exception {
    var session = mock(SqlSession.class);
    var factory = mock(SqlSessionFactory.class);

    var infoCache = TestUtils.mockedInfoCache();
    var info = new DatasetInfoCache.DatasetInfo(3, DatasetOrigin.PROJECT,3, null, false);
    when(infoCache.info(anyInt())).thenReturn(info);

    var hc = HomotypicConsolidator.forTaxa(factory, 3, List.of(), u -> 1);

    var bg = new HomotypicGroup<LinneanNameUsage>(null, "sapiens", Authorship.authors("Linnaeus"), NomCode.ZOOLOGICAL);
    bg.setBasionym(lnu("1", Rank.SUBSPECIES, "Nasua olivacea quitensis", "Lönnberg, 1913"));
    bg.addRecombination(lnu("2", Rank.SUBSPECIES, "Nasuella olivacea quitensis", "(Lönnberg, 1913)", TaxonomicStatus.SYNONYM, "1"));
    var primary = hc.findPrimaryUsage(bg, session);
    assertEquals("1", primary.getId());
  }

  public static LinneanNameUsage lnu(String id, Rank rank, String name, String authorship) {
    return lnu(id, rank, name, authorship, TaxonomicStatus.ACCEPTED, null);
  }
  public static LinneanNameUsage lnu(String id, Rank rank, String name, String authorship, TaxonomicStatus status, String parentID) {
    LinneanNameUsage lnu = new LinneanNameUsage();
    lnu.setId(id);
    lnu.setParentId(parentID);
    lnu.setRank(rank);
    lnu.setAuthorship(authorship);
    lnu.setScientificName(name);
    lnu.setStatus(status);
    return lnu;
  }
}