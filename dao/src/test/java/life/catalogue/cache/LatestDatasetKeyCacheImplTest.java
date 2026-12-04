package life.catalogue.cache;

import life.catalogue.api.model.DatasetSimple;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.cache.LatestDatasetKeyCache.ColSuffix;
import life.catalogue.junit.DatasetInfoCacheMockRule;

import org.junit.Rule;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

public class LatestDatasetKeyCacheImplTest {

  @Rule
  public final DatasetInfoCacheMockRule infoRule = new DatasetInfoCacheMockRule();

  /**
   * The DOI of a deleted release is hidden and pointed back to ChecklistBank, which asks whether it was the latest
   * release. It used to throw NotFoundException for the deleted dataset, so the DOI command failed on every attempt.
   */
  @Test
  public void deletedReleaseIsNotLatest() {
    var d = new DatasetSimple();
    d.setKey(264436);
    d.setOrigin(DatasetOrigin.RELEASE);
    d.setSourceKey(9822);
    d.setDeleted(true);
    infoRule.put(d);
    assertFalse(new LatestDatasetKeyCacheImpl(infoRule.getFactory()).isLatestRelease(264436));
  }

  /**
   * COL releases use the alias convention COLyy[.m][ suffix], e.g. COL00, COL26, COL26.5, COL26 XR, COL27.5 Base.
   * The suffix follows a space - there is never an "XCOL" prefix.
   */
  @Test
  public void colReleaseAlias() {
    // annual
    assertEquals("COL26", LatestDatasetKeyCacheImpl.colReleaseAlias(26, 0, null));
    assertEquals("COL26 XR", LatestDatasetKeyCacheImpl.colReleaseAlias(26, 0, "XR"));
    assertEquals("COL26 Base", LatestDatasetKeyCacheImpl.colReleaseAlias(26, 0, "Base"));
    // monthly
    assertEquals("COL26.5", LatestDatasetKeyCacheImpl.colReleaseAlias(26, 5, null));
    assertEquals("COL26.5 XR", LatestDatasetKeyCacheImpl.colReleaseAlias(26, 5, "XR"));
    assertEquals("COL27.11 Base", LatestDatasetKeyCacheImpl.colReleaseAlias(27, 11, "Base"));
    // earliest possible year keeps two digits
    assertEquals("COL00", LatestDatasetKeyCacheImpl.colReleaseAlias(0, 0, null));
  }

  @Test
  public void colSuffix() {
    assertEquals(ColSuffix.NONE, ColSuffix.parse(null));
    assertEquals(ColSuffix.NONE, ColSuffix.parse(""));
    assertEquals(ColSuffix.XR, ColSuffix.parse("XR"));
    assertEquals(ColSuffix.XR, ColSuffix.parse("xr"));
    assertEquals(ColSuffix.BASE, ColSuffix.parse("Base"));
    assertEquals(ColSuffix.BASE, ColSuffix.parse("BASE"));
    assertEquals(ColSuffix.BASE, ColSuffix.parse("br"));
    assertThrows(IllegalArgumentException.class, () -> ColSuffix.parse("LR"));
  }
}
