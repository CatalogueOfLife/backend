package life.catalogue.api.vocab;

import life.catalogue.api.util.VocabularyUtils;

import org.gbif.dwc.terms.AcefTerm;
import org.gbif.dwc.terms.DwcTerm;

import java.util.List;
import java.util.Optional;

import org.junit.Test;

import com.fasterxml.jackson.annotation.JsonAlias;

import static org.junit.Assert.assertEquals;

/**
 *
 */
public class VocabularyUtilsTest {

  enum Renamed {
    CURRENT,
    @JsonAlias({"OLD_NAME", "Older"})
    RENAMED,
    // an alias never shadows the name of another constant
    @JsonAlias("CURRENT")
    SHADOWING
  }

  @Test
  public void factory() throws Exception {
    assertEquals(AcefTerm.Details, VocabularyUtils.TF.findTerm("acef:source"));
    assertEquals(DwcTerm.family, VocabularyUtils.TF.findTerm("dwc:family"));
    assertEquals(DwcTerm.family, VocabularyUtils.TF.findTerm("family"));
    assertEquals(AcefTerm.Family, VocabularyUtils.TF.findTerm("acef:family"));
  }

  @Test
  public void aliases() {
    assertEquals(List.of("Crustacean"), VocabularyUtils.aliases(TaxGroup.Crustaceans));
    assertEquals(List.of(), VocabularyUtils.aliases(TaxGroup.Insects));
    assertEquals(List.of("OLD_NAME", "Older"), VocabularyUtils.aliases(Renamed.RENAMED));
  }

  @Test
  public void lookupAlias() {
    for (String x : List.of("Crustaceans", "crustaceans", "Crustacean", "crustacean", "CRUSTACEAN")) {
      assertEquals(x, TaxGroup.Crustaceans, VocabularyUtils.lookupEnum(x, TaxGroup.class));
    }
    assertEquals(Renamed.RENAMED, VocabularyUtils.lookupEnum("old-name", Renamed.class));
    assertEquals(Renamed.RENAMED, VocabularyUtils.lookupEnum("older", Renamed.class));
    assertEquals(Renamed.RENAMED, VocabularyUtils.lookupEnum("renamed", Renamed.class));
    assertEquals(Renamed.CURRENT, VocabularyUtils.lookupEnum("current", Renamed.class));
    assertEquals(Renamed.SHADOWING, VocabularyUtils.lookupEnum("shadowing", Renamed.class));
    assertEquals(Optional.empty(), VocabularyUtils.lookup("Crustaceanss", TaxGroup.class));
  }
}
