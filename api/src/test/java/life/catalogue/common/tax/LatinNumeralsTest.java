package life.catalogue.common.tax;

import java.util.Optional;

import org.junit.Test;

import static org.junit.Assert.*;

/**
 * https://github.com/CatalogueOfLife/data/issues/1916
 */
public class LatinNumeralsTest {

  @Test
  public void latinize() {
    assertEquals(Optional.of("quadrimaculata"), LatinNumerals.latinize("4-maculata"));
    assertEquals(Optional.of("decemlineata"), LatinNumerals.latinize("10-lineata"));
    assertEquals(Optional.of("sexpunctata"), LatinNumerals.latinize("6punctata"));
    assertEquals(Optional.of("unipunctata"), LatinNumerals.latinize("1-punctata"));
    assertEquals(Optional.of("bipunctata"), LatinNumerals.latinize("2‐punctata"));
    assertEquals(Optional.of("quatuordecimpunctata"), LatinNumerals.latinize("14-punctata"));
    assertEquals(Optional.of("vigintiduopunctata"), LatinNumerals.latinize("22-punctata"));
    assertEquals(Optional.of("vigintitresmaculatus"), LatinNumerals.latinize("23-maculatus"));
    assertEquals(Optional.of("vigintipunctata"), LatinNumerals.latinize("20-punctata"));
    assertEquals(Optional.of("trigintapunctata"), LatinNumerals.latinize("30-punctata"));
    // typos are kept, only the numeral is written out
    assertEquals(Optional.of("quadrimaoulatum"), LatinNumerals.latinize("4-maoulatum"));

    // numbers without a Latin prefix, numerals on their own and anything else are left alone
    assertTrue(LatinNumerals.latinize("45-maculata").isEmpty());
    assertTrue(LatinNumerals.latinize("0-maculata").isEmpty());
    assertTrue(LatinNumerals.latinize("11").isEmpty());
    assertTrue(LatinNumerals.latinize("maculata4").isEmpty());
    assertTrue(LatinNumerals.latinize("maculata").isEmpty());
    assertTrue(LatinNumerals.latinize(null).isEmpty());
    // leading zeros are still read as the numeral they are
    assertEquals(Optional.of("quadrimaculata"), LatinNumerals.latinize("004-maculata"));
    // strain labels of NCBI derived datasets have numbers too long for an int, which used to throw
    assertTrue(LatinNumerals.latinize("12345678901abc").isEmpty());
    assertTrue(LatinNumerals.latinize("201503170001abc").isEmpty());
    assertTrue(LatinNumerals.latinize("99999999999999999999-maculata").isEmpty());

    assertTrue(LatinNumerals.isNumeralEpithet("45-maculata"));
    assertFalse(LatinNumerals.isNumeralEpithet("11"));
  }

  @Test
  public void latinNumeral() {
    assertNull(LatinNumerals.latinNumeral(0));
    assertEquals("quadri", LatinNumerals.latinNumeral(4));
    assertEquals("novemdecim", LatinNumerals.latinNumeral(19));
    assertEquals("viginti", LatinNumerals.latinNumeral(20));
    assertEquals("vigintiuno", LatinNumerals.latinNumeral(21));
    assertEquals("vigintiquatuor", LatinNumerals.latinNumeral(24));
    assertEquals("trigintanovem", LatinNumerals.latinNumeral(39));
    assertNull(LatinNumerals.latinNumeral(40));
  }
}
