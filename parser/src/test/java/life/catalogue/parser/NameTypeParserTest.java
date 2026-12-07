package life.catalogue.parser;

import org.gbif.nameparser.api.NameType;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

public class NameTypeParserTest extends ParserTestBase<NameType> {

  public NameTypeParserTest() {
    super(NameTypeParser.PARSER);
  }

  @Test
  public void parse() throws Exception {
    for (NameType t : NameType.values()) {
      assertParse(t, t.name());
      assertParse(t, t.name().toLowerCase());
    }
    assertParse(NameType.OTHER, "unparsed");
    assertParse(NameType.OTHER, "not parsed");
    assertParse(NameType.OTHER, "free text");
    assertParse(NameType.OTHER, "Label");
    assertParse(NameType.FORMULA, "hybrid formula");
    assertParse(NameType.INFORMAL, "informal name");
    assertParse(NameType.IDENTIFIER, "OTU");
    assertParse(NameType.PLACEHOLDER, "incertae sedis");
    assertParse(NameType.SCIENTIFIC, "scientific name");
  }

  @Override
  List<String> unparsableValues() {
    return new ArrayList<>(List.of("fancy", "vernacular"));
  }
}
