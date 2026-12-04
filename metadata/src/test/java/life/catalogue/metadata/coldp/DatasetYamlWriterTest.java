package life.catalogue.metadata.coldp;

import life.catalogue.api.model.Dataset;
import life.catalogue.api.model.DatasetTest;
import life.catalogue.api.vocab.TaxGroup;

import java.io.IOException;
import java.io.StringWriter;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DatasetYamlWriterTest {

  @Test
  public void write() throws IOException {
    Dataset d = DatasetTest.generateTestDataset();
    String yaml = print(d);

    assertTrue(yaml.contains("containerTitle:"));
    assertTrue(yaml.contains("doi: 10.80631"));
    assertTrue(yaml.contains("issued: 2024-11"));
    assertFalse(yaml.contains("orcidAsUrl"));
    assertTrue(yaml.contains("- col:1001"));

    d.setIdentifier(new ArrayList<>());
    // expect no empty object
    yaml = print(d);
    assertFalse(yaml.contains("col:1001"));
    assertFalse(yaml.contains("identifier:"));
  }

  /**
   * Fields ChecklistBank derives itself are no metadata of the dataset, and they change without bumping modified,
   * which dates the metadata for If-Modified-Since.
   */
  @Test
  public void derivedFieldsHidden() throws IOException {
    Dataset d = DatasetTest.generateTestDataset();
    d.setGbifRegistered(LocalDateTime.now());
    d.setTaxonomicGroupScope(EnumSet.of(TaxGroup.Plants));
    d.setSize(1000);
    String yaml = print(d);
    assertFalse(yaml.contains("gbifRegistered"));
    assertFalse(yaml.contains("taxonomicGroupScope"));
    assertFalse(yaml.contains("size:"));
  }

  String print(Dataset d) throws IOException {
    StringWriter writer = new StringWriter();
    DatasetYamlWriter.write(d, writer);
    String yaml = writer.toString();
    System.out.println(yaml);
    return yaml;
  }
}