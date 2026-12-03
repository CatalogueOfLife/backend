package life.catalogue.api.jackson;

import life.catalogue.api.model.Dataset;
import life.catalogue.api.search.NameUsageSearchParameter;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.api.vocab.TaxGroup;

import java.util.EnumSet;
import java.util.Map;

import org.junit.Test;

import com.fasterxml.jackson.core.type.TypeReference;

import static org.junit.Assert.assertEquals;

public class PermissiveEnumSerdeTest extends SerdeMapEnumKeyTestBase<NomStatus>{

  public PermissiveEnumSerdeTest() {
    super(NomStatus.class);
  }

  @Test
  public void enumValueName() {
    assertEquals("dataset key", PermissiveEnumSerde.enumValueName(NameUsageSearchParameter.DATASET_KEY));
    assertEquals("extinct", PermissiveEnumSerde.enumValueName(NameUsageSearchParameter.EXTINCT));
  }

  /**
   * A renamed constant is written with its new name, but its old name, declared as @JsonAlias, is still read:
   * as a value, as a map key and within a set.
   */
  @Test
  public void renamedValue() throws Exception {
    var mapper = ApiModule.MAPPER;
    assertEquals("\"crustaceans\"", mapper.writeValueAsString(TaxGroup.Crustaceans));
    for (String x : new String[]{"crustacean", "Crustacean", "CRUSTACEAN", "crustaceans"}) {
      assertEquals(TaxGroup.Crustaceans, mapper.readValue("\"" + x + "\"", TaxGroup.class));
    }
    Map<TaxGroup, Integer> counts = mapper.readValue("{\"crustacean\": 3, \"insects\": 2}", new TypeReference<>() {});
    assertEquals(Map.of(TaxGroup.Crustaceans, 3, TaxGroup.Insects, 2), counts);

    Dataset d = mapper.readValue("{\"taxonomicGroupScope\": [\"Crustacean\", \"molluscs\"]}", Dataset.class);
    assertEquals(EnumSet.of(TaxGroup.Crustaceans, TaxGroup.Molluscs), d.getTaxonomicGroupScope());
  }

}
