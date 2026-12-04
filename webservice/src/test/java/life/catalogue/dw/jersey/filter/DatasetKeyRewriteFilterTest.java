package life.catalogue.dw.jersey.filter;

import java.util.UUID;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DatasetKeyRewriteFilterTest {

  @Test
  public void filter() {
    var m = DatasetKeyRewriteFilter.GBIF_PATTERN.matcher("gbif-bfb878f3-8a74-46d3-a104-36485c32aaba");
    assertTrue(m.find());
    assertEquals("bfb878f3-8a74-46d3-a104-36485c32aaba", m.group(1));

    m = DatasetKeyRewriteFilter.GBIF_PATTERN.matcher("gbif-BFB878f3-8A74-46D3-A104-36485C32AABA");
    assertTrue(m.find());
    assertEquals(UUID.fromString("bfb878f3-8a74-46d3-a104-36485c32aaba"), UUID.fromString(m.group(1)));
  }

  @Test
  public void colAlias() {
    assertCol("COL2021", "21", null, null);
    assertCol("COL21", "21", null, null);
    assertCol("COL26.5", "26", "5", null);
    assertCol("COL26.11XR", "26", "11", "XR");
    assertCol("COL26XR", "26", null, "XR");
    assertCol("COL26Base", "26", null, "Base");
    assertCol("COL27.1Base", "27", "1", "Base");
    assertCol("col27.1base", "27", "1", "base");
    assertCol("COL27.1BR", "27", "1", "BR");

    assertFalse(DatasetKeyRewriteFilter.COL_PATTERN.matcher("COL27.1 Base").find());
    assertFalse(DatasetKeyRewriteFilter.COL_PATTERN.matcher("COL27.1LR").find());
    assertFalse(DatasetKeyRewriteFilter.COL_PATTERN.matcher("COL27.123").find());
  }

  private static void assertCol(String alias, String year, String month, String suffix) {
    var m = DatasetKeyRewriteFilter.COL_PATTERN.matcher(alias);
    assertTrue(alias, m.find());
    assertEquals(year, m.group(1));
    assertEquals(month, m.group(2));
    assertEquals(suffix, m.group(3));
  }
}
