package life.catalogue.cache;

import life.catalogue.api.model.Dataset;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.Datasets;
import life.catalogue.cache.LatestDatasetKeyCache.ColSuffix;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.DatasetMapperTest;
import life.catalogue.db.mapper.MapperTestBase;
import life.catalogue.junit.SqlSessionFactoryRule;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * COL swapped its naming with the annual release 2026: the bare alias was the base release before and is the
 * extended release since, which got the suffix Base instead. Existing releases were not renamed, so both conventions
 * have to resolve.
 */
public class LatestDatasetKeyCacheColAliasTest extends MapperTestBase<DatasetMapper> {

  public LatestDatasetKeyCacheColAliasTest() {
    super(DatasetMapper.class);
  }

  private Dataset create(DatasetOrigin origin, String alias, String version) {
    Dataset d = DatasetMapperTest.create();
    d.setOrigin(origin);
    d.setSourceKey(origin == DatasetOrigin.EXTERNAL ? null : Datasets.COL);
    d.setAlias(alias);
    d.setVersion(version);
    mapper().create(d);
    return d;
  }

  @Test
  public void colAliases() {
    // old naming
    var base11 = create(DatasetOrigin.RELEASE, "COL26.11", "2026-11-12");
    var xr11 = create(DatasetOrigin.XRELEASE, "COL26.11 XR", "2026-11-14 XR");
    var annual25 = create(DatasetOrigin.RELEASE, "COL25", "Annual Checklist 2025");
    var annual19 = create(DatasetOrigin.EXTERNAL, "COL19", "Annual Checklist 2019");
    // new naming since the annual release 2026
    var xr26 = create(DatasetOrigin.XRELEASE, "COL26", "2026");
    var base26 = create(DatasetOrigin.RELEASE, "COL26 Base", "2026 Base");
    var xr271 = create(DatasetOrigin.XRELEASE, "COL27.1", "2027-01-23");
    var base271 = create(DatasetOrigin.RELEASE, "COL27.1 Base", "2027-01-16 Base");
    commit();

    var cache = new LatestDatasetKeyCacheImpl(SqlSessionFactoryRule.getSqlSessionFactory());

    // bare aliases are exactly the release carrying them
    assertEquals(base11.getKey(), cache.getColRelease(26, 11, ColSuffix.NONE));
    assertEquals(annual25.getKey(), cache.getColRelease(25, ColSuffix.NONE));
    assertEquals(annual19.getKey(), cache.getColRelease(19, ColSuffix.NONE));
    assertEquals(xr26.getKey(), cache.getColRelease(26, ColSuffix.NONE));
    assertEquals(xr271.getKey(), cache.getColRelease(27, 1, ColSuffix.NONE));

    // XR is always the extended release
    assertEquals(xr11.getKey(), cache.getColRelease(26, 11, ColSuffix.XR));
    assertEquals(xr26.getKey(), cache.getColRelease(26, ColSuffix.XR));
    assertEquals(xr271.getKey(), cache.getColRelease(27, 1, ColSuffix.XR));
    assertNull(cache.getColRelease(25, ColSuffix.XR));

    // Base is always the base release
    assertEquals(base11.getKey(), cache.getColRelease(26, 11, ColSuffix.BASE));
    assertEquals(annual25.getKey(), cache.getColRelease(25, ColSuffix.BASE));
    assertEquals(base26.getKey(), cache.getColRelease(26, ColSuffix.BASE));
    assertEquals(base271.getKey(), cache.getColRelease(27, 1, ColSuffix.BASE));
    // the editions before ChecklistBank are external datasets, neither base nor extended release
    assertNull(cache.getColRelease(19, ColSuffix.BASE));

    // never released
    assertNull(cache.getColRelease(27, 2, ColSuffix.NONE));
    assertNull(cache.getColRelease(27, 2, ColSuffix.XR));
    assertNull(cache.getColRelease(27, 2, ColSuffix.BASE));
  }
}
