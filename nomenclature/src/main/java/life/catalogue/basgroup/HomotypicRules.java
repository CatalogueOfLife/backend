package life.catalogue.basgroup;

import life.catalogue.api.model.ConsolidationName;
import life.catalogue.api.model.FormattableName;
import life.catalogue.api.model.Name;
import life.catalogue.api.model.ScientificName;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.common.tax.NameFormatter;
import life.catalogue.matching.Equality;
import life.catalogue.matching.authorship.AuthorComparator;
import life.catalogue.matching.similarity.ModifiedDamerauLevenshtein;
import life.catalogue.parser.NameParser;

import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

/**
 * Decides how two names of the homotypic grouping relate by their spelling alone:
 * the same name, an orthographic variant or a duplicate.
 */
public class HomotypicRules {
  private static final int MAX_NAME_DIFF = 1;
  private static final AuthorComparator AUTHOR_COMPARATOR = new AuthorComparator(AuthorshipNormalizer.INSTANCE);
  // a subgenus in brackets following the genus of a species name
  private static final Pattern SUBGENUS = Pattern.compile(" \\([A-Z][^ )]*\\)(?= )");
  private static final int MAX_GENUS_DIFF = 1;
  private static final ModifiedDamerauLevenshtein GENUS_DISTANCE = new ModifiedDamerauLevenshtein();

  private HomotypicRules() {
  }

  /**
   * The misspelling consolidation of extended releases takes two names as the same name if they have the same rank,
   * both have an authorship with the same years that compares equal with the {@link AuthorComparator},
   * e.g. Erichson, 1840 and ERICHSON, 1840,
   * and their names without a subgenus differ by a single edit at most, see {@link #withoutSubgenus(String)}.
   * Names without authorship are never the same name: one letter apart they are too often distinct species.
   * See https://github.com/CatalogueOfLife/backend/issues/1492
   */
  public static boolean isSameName(ConsolidationName n1, ConsolidationName n2, ModifiedDamerauLevenshtein mdl) {
    if (n1.getRank() != n2.getRank() || !n1.hasAuthorship() || !n2.hasAuthorship()) {
      return false;
    }
    String name1 = withoutSubgenus(n1.getName());
    String name2 = withoutSubgenus(n2.getName());
    return Math.abs(name1.length() - name2.length()) <= MAX_NAME_DIFF
      && mdl.getEditDistance(name1, name2) <= MAX_NAME_DIFF
      && sameAuthorship(n1.getAuthorship(), n2.getAuthorship());
  }

  private static boolean sameAuthorship(String a1, String a2) {
    if (a1.equals(a2)) {
      return true;
    }
    // an authorship that does not parse into authors would compare as equal to any other: only identical strings then
    var sn1 = authorship(a1);
    var sn2 = authorship(a2);
    // the author comparator ignores years, but one author often describes similar epithets of a genus in other years
    return sn1 != null && sn2 != null
      && years(sn1).equals(years(sn2))
      && AUTHOR_COMPARATOR.compare(sn1, sn2) == Equality.EQUAL;
  }

  /**
   * @return the years of the basionym and combination authorship, so a bracket differently placed does not matter
   */
  private static Set<String> years(ScientificName sn) {
    Set<String> years = new HashSet<>();
    if (sn.getBasionymAuthorship().getYear() != null) years.add(sn.getBasionymAuthorship().getYear().trim());
    if (sn.getCombinationAuthorship().getYear() != null) years.add(sn.getCombinationAuthorship().getYear().trim());
    return years;
  }

  /**
   * @return the name without a subgenus in brackets, as a subgenus is not part of a species name:
   *   Acrotona (Acrotona) guangdongensis becomes Acrotona guangdongensis.
   */
  public static String withoutSubgenus(String name) {
    return name == null ? null : SUBGENUS.matcher(name).replaceFirst("");
  }

  /**
   * @return the parsed authorship, or null if it does not parse into any author
   */
  @Nullable
  private static ScientificName authorship(String authorship) {
    var parsed = NameParser.PARSER.parseAuthorship(authorship).orElse(null);
    if (parsed == null || !parsed.getCombinationAuthorship().hasAuthors() && !parsed.getBasionymAuthorship().hasAuthors()) {
      return null;
    }
    Name n = new Name();
    n.setCombinationAuthorship(parsed.getCombinationAuthorship());
    n.setBasionymAuthorship(parsed.getBasionymAuthorship());
    return n;
  }

  /**
   * @return true if both names are the same name and rank spelled differently either in their terminal epithet,
   *   e.g. Trachelosiphon colombianum and T. columbianum or Aus albus and Aus alba,
   *   or in their genus by a single edit, e.g. Coriphaena hippurus and Coryphaena hippurus.
   *   A subgenus is not part of the name and is ignored.
   */
  public static boolean isOrthographicVariant(FormattableName n1, FormattableName n2) {
    if (n1.getRank() != n2.getRank()
      || n1.getGenus() == null || n2.getGenus() == null
      || n1.getTerminalEpithet() == null || n2.getTerminalEpithet() == null
      || n1.getInfraspecificEpithet() != null && !equalsIgnoreCase(n1.getSpecificEpithet(), n2.getSpecificEpithet())
    ) {
      return false;
    }
    boolean sameEpithet = n1.getTerminalEpithet().equalsIgnoreCase(n2.getTerminalEpithet());
    if (n1.getGenus().equalsIgnoreCase(n2.getGenus())) {
      return !sameEpithet;
    }
    return sameEpithet && GENUS_DISTANCE.getEditDistance(n1.getGenus().toLowerCase(), n2.getGenus().toLowerCase()) <= MAX_GENUS_DIFF;
  }

  /**
   * @return true if both names are the same name, i.e. the same rank and canonical name.
   *   A subgenus is not part of a species name, so Machimus erevanensis and Machimus (Machimus) erevanensis are duplicates.
   */
  public static boolean isDuplicate(FormattableName n1, FormattableName n2) {
    return n1.getRank() == n2.getRank() && equalsIgnoreCase(NameFormatter.canonicalName(n1), NameFormatter.canonicalName(n2));
  }

  private static boolean equalsIgnoreCase(@Nullable String s1, @Nullable String s2) {
    return s1 == null ? s2 == null : s1.equalsIgnoreCase(s2);
  }
}
