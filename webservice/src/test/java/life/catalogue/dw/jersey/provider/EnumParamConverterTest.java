package life.catalogue.dw.jersey.provider;

import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.TaxGroup;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 *
 */
public class EnumParamConverterTest {

  EnumParamConverterProvider.EnumParamConverter<Issue> converter = new EnumParamConverterProvider.EnumParamConverter<Issue>(Issue.class);

  @Test
  public void rountrip() throws Exception {
    for (Issue value : Issue.values()) {
      String param = converter.toString(value);
      System.out.println(param);
      assertFalse(param.contains("\""));
      assertEquals(value, converter.fromString(param));
    }
  }

  /**
   * The old name of a renamed constant is still accepted as a request parameter
   */
  @Test
  public void renamed() throws Exception {
    var tg = new EnumParamConverterProvider.EnumParamConverter<TaxGroup>(TaxGroup.class);
    for (String x : new String[]{"Crustacean", "crustacean", "Crustaceans", "crustaceans"}) {
      assertEquals(TaxGroup.Crustaceans, tg.fromString(x));
    }
    assertEquals("crustaceans", tg.toString(TaxGroup.Crustaceans));
  }

}