package life.catalogue.common.tax;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

import com.google.common.primitives.Ints;

/**
 * Writes out the numeral of a compound epithet in Latin, as ICZN Art. 32.5.2.6 requires for zoological names:
 * 4-maculata → quadrimaculata, 10-lineata → decemlineata, 22-punctata → vigintiduopunctata.
 * See https://github.com/CatalogueOfLife/data/issues/1916
 * <p>
 * Numerals are written out from 1 to 39. The spellings are the ones COL uses most: quatuordecim (88 times in COL26.11
 * XR against 36 times quattuordecim) and the tens followed by uno, duo, tres, quatuor and so on.
 */
public class LatinNumerals {
  private static final String[] UNITS = {
    null, "uni", "bi", "tri", "quadri", "quinque", "sex", "septem", "octo", "novem",
    "decem", "undecim", "duodecim", "tredecim", "quatuordecim", "quindecim", "sedecim", "septemdecim", "octodecim", "novemdecim"
  };
  // units following a ten, as in vigintiduo or vigintiquatuor, which are the forms used in COL
  private static final String[] TEN_UNITS = {
    "", "uno", "duo", "tres", "quatuor", "quinque", "sex", "septem", "octo", "novem"
  };
  private static final String[] TENS = {null, null, "viginti", "triginta"};

  /**
   * An epithet made of a numeral, an optional hyphen and a word of at least 3 letters, e.g. 4-maculata or 6punctata.
   * Strain or morphotype like labels such as 2a are no compound epithets. Its number can be of any length: strain
   * labels like 12345678901abc match too.
   */
  public static final Pattern NUMERAL_EPITHET = Pattern.compile("^(\\d+)[-‐‑]?(\\p{L}{3}.*)$");

  private LatinNumerals() {
  }

  /**
   * @return the Latin prefix for a numeral from 1 to 39 as used in compound epithets, or null
   */
  @Nullable
  public static String latinNumeral(int x) {
    if (x < 1 || x > 39) {
      return null;
    }
    if (x < UNITS.length) {
      return UNITS[x];
    }
    return TENS[x / 10] + TEN_UNITS[x % 10];
  }

  /**
   * @return true if the epithet starts with a numeral followed by letters, whether it can be written out or not
   */
  public static boolean isNumeralEpithet(@Nullable String epithet) {
    return epithet != null && NUMERAL_EPITHET.matcher(epithet).find();
  }

  /**
   * @return the epithet with its leading numeral written out in Latin, or empty if it starts with no numeral followed
   *         by letters or with one outside 1 to 39, a number too long for an int included. The rest of the epithet is
   *         kept as it is.
   */
  public static Optional<String> latinize(@Nullable String epithet) {
    if (epithet != null) {
      Matcher m = NUMERAL_EPITHET.matcher(epithet);
      if (m.find()) {
        // null if too long for an int, which threw and failed the matching of whole datasets with strain labels
        Integer x = Ints.tryParse(m.group(1));
        String prefix = x == null ? null : latinNumeral(x);
        if (prefix != null) {
          return Optional.of(prefix + m.group(2));
        }
      }
    }
    return Optional.empty();
  }
}
