package life.catalogue.common.tax;

import java.util.regex.Pattern;

import static org.apache.commons.lang3.StringUtils.trimToNull;
import static org.gbif.nameparser.util.UnicodeUtils.foldToAscii;


/**
 * A scientific name normalizer that replaces common misspellings and epithet gender changes by stemming.
 *
 * Articles on nomenclature
 * https://code.iczn.org/formation-and-treatment-of-names/article-31-species-group-names/
 * http://dx.doi.org/10.11646/zootaxa.3710.5.1
 *
 * Latin resources
 * https://www.nationalarchives.gov.uk/latin/stage-1-latin/resources/stage-1-latin-grammar-resource/adjectives/
 * http://people.hsc.edu/drjclassics/Latin/general_info_about_grammar/agreement.shtm
 */
public class SciNameNormalizer {
  // honorifics: -i/-ae/-orum, see https://code.iczn.org/formation-and-treatment-of-names/article-26-assumption-of-greek-or-latin-in-scientific-names/?frame=1
  // singular: us/er/i/o/um, a/ae/am
  // plural: i/orum/is/os, ae/arum/is/as
  private static final Pattern suffix_a = Pattern.compile("(?:arum|orum|us|um|ae|am|is|os|as|[iey]?i|o|a|e)$");
  // most adjectives lose the ‘e’ when declined, some don't though, eg. liber
  // pulcher, pulchra, pulchrum BUT liber, libera, liberum
  private static final Pattern suffix_ra = Pattern.compile("(?<=[a-z][^aeiou])r(?:a|um)$");
  // tor/trix, e.g. viator / viatrix
  private static final Pattern suffix_tor = Pattern.compile("trix$");
  private static final Pattern suffix_gou = Pattern.compile("gou[sm]$");
  private static final Pattern i = Pattern.compile("(?<!\\b)[jyi]+");
  private static final Pattern trh = Pattern.compile("([gtr])h", Pattern.CASE_INSENSITIVE);
  private static final Pattern removeRepeatedLetter = Pattern.compile("(\\p{L})\\1+");
  // An epithet formed from a personal name (ICZN Art. 31.1.2, ICN Art. 60.8: -i, -ii, -ae, -orum, -arum, adjectival
  // -(i)anus) or from a place name (ICN Rec. 60D.1: -ensis, -anus, -inus, -icus). Only these get their umlaut
  // transcriptions folded, see https://github.com/CatalogueOfLife/data/issues/1916
  private static final Pattern EPONYM_OR_PLACE = Pattern.compile("(?:i|ae|orum|arum|an(?:us|a|um)|ens(?:is|e)|ic(?:us|a|um)|in(?:us|a|um))$",
    Pattern.CASE_INSENSITIVE);
  private static final Pattern UMLAUT_TRANSCRIPTION = Pattern.compile("([uo])e", Pattern.CASE_INSENSITIVE);
  public static final Pattern removeHybridSignGenus = Pattern.compile("^\\s*[×xX]\\s*([A-Z])");
  public static final Pattern removeHybridSignEpithet = Pattern.compile("(?:^|\\s)(?:×\\s*|[xX]\\s+)([^A-Z])");
  // the cross between the parents of a hybrid formula: "Corvus corone x cornix", "Acer nigrum × Acer saccharum".
  // A leading × is the marker of a nothogenus, not a cross
  private static final Pattern FORMULA_CROSS = Pattern.compile("\\s+[xX]\\s+|(?<=\\S)\\s*×\\s*");
  private static final String EPITHET_CARRIER = "Genus ";
  private static final Pattern SPACES = Pattern.compile(" +");
  // ††️‡
  public final static Pattern dagger = Pattern.compile("[\\u2020\\u2021\\u271D]");

  // dont use guava or commons so we dont have to bundle it for the solr cloud plugin ...
  public static boolean hasContent(String s) {
    return s != null && !(s.trim().isEmpty());
  }

  /**
   * Removes the dagger symbol from a name string
   */
  public static String removeDagger(String name) {
    if (name == null) return null;
    return trimToNull(dagger.matcher(name).replaceAll(""));
  }

  /**
   * Removes a hybrid cross, or a likely hybrid cross.
   */
  public static String removeHybridMarker(String name) {
    if (name == null) return null;
    name = removeHybridSignGenus.matcher(name).replaceAll("$1");
    name = removeHybridSignEpithet.matcher(name).replaceAll(" $1");

    return name;
  }

  /**
   * Folds a name into its ASCII equivalent,
   * replaces all punctuation with space
   * removes hyphens and apostrophes
   * and finally trims and normalizes whitespace to a single ASCII space.
   */
  public static String normalizedAscii(String s) {
    if (s == null) return null;
    
    // Normalize letters and ligatures to their ASCII equivalent
    s = foldToAscii(s);
    
    // normalize hyphens, apostrophes, punctuation and whitespace
    return normalizePunctuation(s, true);
  }

  /**
   * Replaces all punctuation with space and trims and normalizes whitespace to a single ASCII space.
   */
  public static String normalizeWhitespaceAndPunctuation(String s) {
    if (s == null) return null;
    return normalizePunctuation(s, false);
  }

  /**
   * A single pass doing what used to be three regex replacements, in this order:
   * removing the characters [?!"'`_-] if dropQuotesAndHyphens is true, replacing [,.:;] with a space and
   * replacing runs of two or more whitespace characters (the regex \s, so [ \t\n\x0B\f\r]) with a single space.
   * A single whitespace character is kept as it is. The result is finally trimmed.
   */
  private static String normalizePunctuation(String s, boolean dropQuotesAndHyphens) {
    final char[] out = new char[s.length()];
    int len = 0;
    int whitespace = 0; // length of the current whitespace run
    char firstWhitespace = ' ';
    for (int idx = 0; idx < s.length(); idx++) {
      char c = s.charAt(idx);
      switch (c) {
        case '?', '!', '"', '\'', '`', '_', '-':
          if (dropQuotesAndHyphens) {
            continue; // removed before whitespace is collapsed, so it does not interrupt a whitespace run
          }
          break;
        case ',', '.', ':', ';':
          c = ' ';
          break;
        default:
      }
      if (c == ' ' || c == '\t' || c == '\n' || c == '\u000B' || c == '\f' || c == '\r') {
        if (whitespace++ == 0) {
          firstWhitespace = c;
        }
        continue;
      }
      if (whitespace > 0) {
        out[len++] = whitespace == 1 ? firstWhitespace : ' ';
        whitespace = 0;
      }
      out[len++] = c;
    }
    if (whitespace > 0) {
      out[len++] = whitespace == 1 ? firstWhitespace : ' ';
    }
    return new String(out, 0, len).trim();
  }

  /**
   * Normalizes the entire scientific name, keeping monomials or the first genus part rather unchanged,
   * applying the more drastic normalization incl stemming to the remainder of the name only.
   * The return will be a strictly ASCII encoded string.
   */
  public static String normalize(String s) {
    return normalize(s, false, true);
  }

  /**
   * Normalizes a hybrid formula like {@link #normalize(String)} does with each of its parents, but keeps the cross
   * between them as a lower case x. Removing it, as {@link #normalize(String)} does with the hybrid marker of a
   * nothotaxon, turns the formula "Corvus corone x cornix" into the trinomial "Corvus corone cornix",
   * see https://github.com/CatalogueOfLife/checklistbank/issues/1755
   * A parent given as a bare epithet, "cornix" above, is normalized as the epithet it is, i.e. stemmed.
   */
  public static String normalizeFormula(String s) {
    if (!hasContent(s)) return "";
    StringBuilder sb = new StringBuilder();
    for (String parent : FORMULA_CROSS.split(s.trim())) {
      if (parent.isEmpty()) continue;
      String norm;
      if (Character.isLowerCase(parent.codePointAt(0))) {
        // normalize() leaves the first word of a name alone, so give the epithet a genus to stand behind
        norm = normalize(EPITHET_CARRIER + parent);
        norm = norm.startsWith(EPITHET_CARRIER) ? norm.substring(EPITHET_CARRIER.length()) : norm;
      } else {
        norm = normalize(parent);
      }
      if (!norm.isEmpty()) {
        if (!sb.isEmpty()) {
          sb.append(" x ");
        }
        sb.append(norm);
      }
    }
    return sb.toString();
  }

  /**
   * Normalizes an entire name string including monomials and genus parts of a name.
   */
  public static String normalizeAll(String s) {
    return normalize(s, true, true);
  }
  
  private static String normalize(String s, boolean normMonomials, boolean stemming) {
    if (!hasContent(s)) return "";
    
    s = normalizedAscii(s);
    
    // Remove a hybrid cross, or a likely hybrid cross.
    s = removeHybridMarker(s);
    
    // by default only for bi/trinomials, otherwise we mix up ranks.
    if (s.indexOf(' ') > 2) {
      String[] parts = SPACES.split(s);
      StringBuilder sb = new StringBuilder();
      if (normMonomials) {
        sb.append(normStrongly(parts[0], stemming));
      } else {
        sb.append(parts[0]);
      }
      for (int i = 1; i < parts.length; i++) {
        sb.append(" ");
        if (Character.isLowerCase(parts[i].charAt(0)) || LatinNumerals.isNumeralEpithet(parts[i])) {
          sb.append(normEpithet(parts[i], stemming));
        } else {
          sb.append(parts[i]);
        }
      }
      s = sb.toString();
    } else if (normMonomials) {
      s = normStrongly(s, stemming);
    }
    
    return s.trim();
  }
  
  private static String normStrongly(String s, boolean stemming) {
    if (stemming) {
      s = stemEpithet(s);
    }
    return normLetters(s);
  }

  /**
   * Normalizes an epithet like {@link #normStrongly(String, boolean)} does with any other word, and on top of that
   * <ul>
   *   <li>writes out a leading numeral in Latin, as ICZN Art. 32.5.2.6 corrects it: 4-maculata = quadrimaculata</li>
   *   <li>reads ue and oe as u and o in epithets formed from a personal or place name, so that the transcription of a
   *   German umlaut (ICZN Art. 32.5.2.1 before 1985, ICN Art. 60.7) and its plain vowel give the same key:
   *   muelleri = mülleri = mulleri, groenlandicus = grönlandicus. Only these endings are folded: in a COL sample of
   *   5.7 million names nearly every other ue or oe that merged two names was a Latin word, puella and pullus or
   *   amoenus and ammon. The ae of ä is never folded, it is a Latin diphthong far too often: laetus and latus.</li>
   * </ul>
   * Genus names are no epithets and are not folded: Boea and Boa, Bothus and Boethus are different genera.
   */
  private static String normEpithet(String s, boolean stemming) {
    if (!hasContent(s)) return "";
    s = LatinNumerals.latinize(s).orElse(s);
    final boolean eponym = EPONYM_OR_PLACE.matcher(s).find();
    if (stemming) {
      s = stemEpithet(s);
    }
    if (eponym) {
      s = UMLAUT_TRANSCRIPTION.matcher(s).replaceAll("$1");
    }
    return normLetters(s);
  }

  private static String normLetters(String s) {
    // normalize frequent variations of i
    s = i.matcher(s).replaceAll("i");
    // remove repeated letters→leters in binomials
    s = removeRepeatedLetter.matcher(s).replaceAll("$1");
    // normalize frequent variations of t/r sometimes followed by an 'h'
    return trh.matcher(s).replaceAll("$1");
  }

  /**
   * Stems and normalizes some few, but frequent misspellings
   */
  public static String normalizeEpithet(String epithet) {
    return normEpithet(epithet, true);
  }

  /**
   * Does a stemming of a latin epithet removing any gender carrying suffix.
   * See https://www.iapt-taxon.org/nomen/pages/main/art_62.html
   *
   * For generic latin stemming see the Schinke Latin stemming algorithm is described in:
   * Schinke R, Greengrass M, Robertson AM and Willett P (1996) A stemming algorithm for Latin text databases. Journal of Documentation, 52: 172-187.
   *
   * http://snowballstem.org/otherapps/schinke/
   * http://caio.ueberalles.net/a_stemming_algorithm_for_latin_text_databases-schinke_et_al.pdf
   *
   * See also https://github.com/gnames/gnparser/blob/master/ent/stemmer/stemmer.go
   */
  public static String stemEpithet(String epithet) {
    if (!hasContent(epithet)) return "";
    epithet = suffix_gou.matcher(epithet).replaceFirst("g");
    epithet = suffix_tor.matcher(epithet).replaceFirst("tor");
    epithet = suffix_ra.matcher(epithet).replaceFirst("er"); // there are some cases (e.g. liber) that do not lose the "e" - but we rather catch the majority of cases
    return suffix_a.matcher(epithet).replaceFirst("");
  }
  
}
