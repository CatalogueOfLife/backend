package life.catalogue.api.vocab;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DatasetsTest {

  @Test
  public void isColAnnualVersion() {
    // up to 2025 the annual release was the base release
    assertTrue(Datasets.isColAnnualVersion("Annual Checklist 2025"));
    assertTrue(Datasets.isColAnnualVersion("Annual Checklist 2021"));
    // since 2026 the extended release is the annual one, with its base release
    assertTrue(Datasets.isColAnnualVersion("2026"));
    assertTrue(Datasets.isColAnnualVersion("2026 Base"));
    assertTrue(Datasets.isColAnnualVersion("2026 BR"));

    // monthly releases, old and new naming
    assertFalse(Datasets.isColAnnualVersion("2026-11-12"));
    assertFalse(Datasets.isColAnnualVersion("2026-11-14 XR"));
    assertFalse(Datasets.isColAnnualVersion("2027-01-16 Base"));
    assertFalse(Datasets.isColAnnualVersion("2026 XR"));
    assertFalse(Datasets.isColAnnualVersion("Annually updated"));
    assertFalse(Datasets.isColAnnualVersion(""));
    assertFalse(Datasets.isColAnnualVersion(null));
  }
}
