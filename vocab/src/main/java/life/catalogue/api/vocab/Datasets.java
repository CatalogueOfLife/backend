package life.catalogue.api.vocab;

import java.util.regex.Pattern;

/**
 * Constants for dataset keys mostly.
 */
public class Datasets {
  public final static int COL = 3;

  /**
   * The version of an annual COL release. Up to 2025 the annual release was the base release with the version
   * "Annual Checklist 2025". With the annual release 2026 COL swapped its naming: the extended release carries the
   * version "2026", the base release "2026 Base".
   */
  private static final Pattern COL_ANNUAL_VERSION = Pattern.compile("^(?:.*\\bAnnual\\b.*|\\d{4}(?: (?:Base|BR))?)$");

  /**
   * @return true if the version is the one of an annual COL release, the base release and since 2026 also the extended
   * release, false otherwise
   */
  public static boolean isColAnnualVersion(String version) {
    return version != null && COL_ANNUAL_VERSION.matcher(version.trim()).matches();
  }

  private Datasets() {
  }
}
