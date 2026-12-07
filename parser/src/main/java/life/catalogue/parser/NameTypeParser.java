package life.catalogue.parser;

import org.gbif.nameparser.api.NameType;

/**
 * Parses the name type a source declares for a name, e.g. OTHER for an informal label that must not be parsed.
 */
public class NameTypeParser extends EnumParser<NameType> {
  public static final NameTypeParser PARSER = new NameTypeParser();

  public NameTypeParser() {
    super("nametype.csv", NameType.class);
  }

}
