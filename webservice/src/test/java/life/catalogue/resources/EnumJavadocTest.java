package life.catalogue.resources;

import java.util.List;
import java.util.Map;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.Rank;
import org.gbif.nameparser.api.RankGroup;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class EnumJavadocTest {

  private static final String SOURCE = """
    package org.example;

    import java.util.List;

    /**
     * The enum itself, not a constant.
     */
    @SuppressWarnings("unused")
    public enum Colour {
      /**
       * Plain red.
       * @see "https://example.org"
       */
      RED("r", List.of('}', ';')),
      // a line comment with an enum Colour { in it
      GREEN("g", List.of()), /* a plain comment */ BLUE("b", List.of()),

      /**
       * A <em>darker</em> shade, see {@link #BLUE} and {@link Colour#getCode()},
       * {@link org.example.Other the other one} and {@code a < b}.
       * <p>
       * Used for:
       * <ul>
       *   <li>deep sea &amp; sky</li>
       *   <li>{@link Colour#mix(Colour, Colour)}</li>
       * </ul>
       * See <a href="https://example.org/navy">the
       * navy page</a>.
       */
      @Deprecated(since = "1.0")
      @com.example.Alias({"navy"})
      NAVY("n", List.of()) {
        @Override
        public String toString() { return "navy"; }
      };

      /**
       * Javadoc of a field, not a constant.
       */
      private final String code;

      Colour(String code, List<Character> chars) {
        this.code = code;
      }
    }
    """;

  @Test
  public void parse() {
    Map<String, String> docs = EnumJavadoc.parse(SOURCE, "Colour");
    assertEquals(List.of("RED", "NAVY"), List.copyOf(docs.keySet()));
    assertEquals("Plain red.", docs.get("RED"));
    assertEquals("""
      A darker shade, see BLUE and code, the other one and a < b.

      Used for:

      - deep sea & sky
      - mix

      See [the navy page](https://example.org/navy).""", docs.get("NAVY"));
  }

  @Test
  public void parseOtherEnum() {
    assertTrue(EnumJavadoc.parse(SOURCE, "Other").isEmpty());
    assertTrue(EnumJavadoc.parse("", "Colour").isEmpty());
    assertTrue(EnumJavadoc.parse("enum Colour { /** unterminated", "Colour").isEmpty());
  }

  @Test
  public void render() {
    assertEquals("A b c", EnumJavadoc.render(" * A\n *  b\n   c\n"));
    assertEquals("x", EnumJavadoc.render("\n * {@literal x}\n * @return nothing\n * more"));
    assertEquals("", EnumJavadoc.render(" * @deprecated"));
  }

  @Test
  public void nameParserEnums() {
    var types = EnumJavadoc.descriptions(NameType.class);
    for (NameType t : NameType.values()) {
      assertTrue(t.name(), types.containsKey(t.name()));
    }
    assertTrue(types.get("OTHER").contains("\n- a virus, phage or viroid, which carries the code VIRUS"));

    var groups = EnumJavadoc.descriptions(RankGroup.class);
    assertEquals(RankGroup.values().length, groups.size());

    var ranks = EnumJavadoc.descriptions(Rank.class);
    assertEquals("Used for any other unspecific rank above genera.", ranks.get("SUPRAGENERIC_NAME"));
    assertNull(ranks.get("GENUS"));
    assertTrue(ranks.get("FORMA_SPECIALIS").contains("See [Forma specialis](https://en.wikipedia.org/wiki/Forma_specialis)."));

    for (var docs : List.of(types, groups, ranks)) {
      for (var d : docs.values()) {
        assertFalse(d, d.contains("{@"));
        assertFalse(d, d.contains("<"));
        assertFalse(d, d.contains(" * "));
        assertFalse(d, d.isBlank());
      }
    }
  }

  @Test
  public void undocumentedEnums() {
    // no sources bundled
    assertTrue(EnumJavadoc.descriptions(life.catalogue.api.vocab.TaxonomicStatus.class).isEmpty());
    // not an enum
    assertTrue(EnumJavadoc.descriptions(String.class).isEmpty());
  }
}
