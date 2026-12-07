package life.catalogue.resources;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.annotation.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

/**
 * The javadoc of enum constants as plain text descriptions, for enums whose source is bundled as a resource under
 * {@link #RESOURCE_ROOT}. The webservice build unpacks the sources of name-parser-api there, as its enums like Rank
 * or NameType are documented in javadoc only. Any other enum, and any nested enum, has no descriptions.
 *
 * The source is read by a small scanner that only knows enough java to walk the constant list of an enum: comments,
 * string and char literals, annotations and the brackets of constant arguments and bodies. It needs no compiler at
 * runtime.
 */
public final class EnumJavadoc {
  private static final Logger LOG = LoggerFactory.getLogger(EnumJavadoc.class);
  static final String RESOURCE_ROOT = "javadoc/";
  private static final Map<Class<?>, Map<String, String>> CACHE = new ConcurrentHashMap<>();

  private static final Pattern INLINE_TAG = Pattern.compile("\\{@(\\w+)\\s*([^}]*)}");
  private static final Pattern GETTER = Pattern.compile("^(?:get|is|has)([A-Z])(.*)$");
  private static final Pattern PARAGRAPH = Pattern.compile("</?p\\s*/?>|<br\\s*/?>", Pattern.CASE_INSENSITIVE);
  private static final Pattern LIST = Pattern.compile("</?[uo]l\\s*>", Pattern.CASE_INSENSITIVE);
  private static final Pattern LIST_ITEM = Pattern.compile("<li\\s*>", Pattern.CASE_INSENSITIVE);
  private static final Pattern ANCHOR = Pattern.compile("<a\\s[^>]*?href\\s*=\\s*\"([^\"]*)\"[^>]*>(.*?)</a\\s*>",
    Pattern.CASE_INSENSITIVE);
  private static final Pattern TAG = Pattern.compile("</?[a-zA-Z][^>]*>");
  private static final Pattern BLANK_LINES = Pattern.compile("\n{3,}");
  private static final Pattern WHITESPACE = Pattern.compile("\\s");

  private EnumJavadoc() {
  }

  /**
   * @return the descriptions of the documented constants of an enum by their name, empty if its source is not bundled
   */
  public static Map<String, String> descriptions(Class<?> enumClass) {
    return CACHE.computeIfAbsent(enumClass, EnumJavadoc::load);
  }

  private static Map<String, String> load(Class<?> clazz) {
    if (!clazz.isEnum() || clazz.getEnclosingClass() != null) {
      return Map.of();
    }
    String resource = RESOURCE_ROOT + clazz.getName().replace('.', '/') + ".java";
    try (InputStream in = EnumJavadoc.class.getClassLoader().getResourceAsStream(resource)) {
      if (in == null) {
        return Map.of();
      }
      var docs = parse(new String(in.readAllBytes(), StandardCharsets.UTF_8), clazz.getSimpleName());
      LOG.debug("Read javadoc of {} constants of enum {}", docs.size(), clazz.getName());
      return docs;
    } catch (IOException | RuntimeException e) {
      LOG.warn("Failed to read the javadoc of enum {} from {}", clazz.getName(), resource, e);
      return Map.of();
    }
  }

  /**
   * @param source the java source of a compilation unit
   * @param enumName the simple name of the top level enum declared in it
   * @return the rendered javadoc of every documented constant of the enum by its name, in declaration order
   */
  @VisibleForTesting
  static Map<String, String> parse(String source, String enumName) {
    Map<String, String> docs = new LinkedHashMap<>();
    Scanner sc = new Scanner(source);
    // find the enum declaration
    Token t;
    do {
      t = sc.next();
      if (t.kind == Kind.EOF) {
        return docs;
      }
    } while (!(t.is(Kind.IDENT, "enum") && sc.next().is(Kind.IDENT, enumName)));
    // its body
    do {
      t = sc.next();
      if (t.kind == Kind.EOF) {
        return docs;
      }
    } while (!t.isSymbol('{'));

    String doc = null;
    while (true) {
      t = sc.next();
      switch (t.kind) {
        case EOF:
          return docs;
        case DOC:
          doc = t.text;
          break;
        case SYMBOL:
          if (t.isSymbol('@')) {
            sc.skipAnnotation();
          } else if (t.isSymbol(';') || t.isSymbol('}')) {
            // end of the constant list
            return docs;
          }
          break;
        case IDENT:
          if (doc != null) {
            String text = render(doc);
            if (!text.isEmpty()) {
              docs.put(t.text, text);
            }
            doc = null;
          }
          // skip arguments and body of the constant up to the next one
          if (sc.skipToConstantEnd()) {
            return docs;
          }
          break;
        default:
          doc = null;
      }
    }
  }

  /**
   * Renders the main description of a javadoc comment, block tags dropped, as plain text which also reads as markdown:
   * paragraphs separated by a blank line, list items starting with a dash, html links as markdown links and
   * {@code {@link}} as the label, member or simple class name it points to.
   */
  @VisibleForTesting
  static String render(String javadoc) {
    StringBuilder sb = new StringBuilder();
    for (String line : javadoc.split("\r?\n")) {
      line = line.strip();
      if (line.startsWith("*")) {
        line = line.substring(1).strip();
      }
      if (line.startsWith("@")) {
        // the first block tag ends the main description
        break;
      }
      sb.append(line).append(' ');
    }
    String text = inlineTags(sb.toString()).replaceAll("\\s+", " ");
    text = PARAGRAPH.matcher(text).replaceAll("\n\n");
    text = LIST.matcher(text).replaceAll("\n\n");
    text = LIST_ITEM.matcher(text).replaceAll("\n- ");
    // links keep their url as markdown links
    text = ANCHOR.matcher(text).replaceAll(m -> Matcher.quoteReplacement("[" + m.group(2).strip() + "](" + m.group(1) + ")"));
    text = TAG.matcher(text).replaceAll("");
    text = text.replace("&lt;", "<")
      .replace("&gt;", ">")
      .replace("&quot;", "\"")
      .replace("&nbsp;", " ")
      .replace("&amp;", "&");
    StringBuilder out = new StringBuilder();
    for (String line : text.split("\n", -1)) {
      out.append(line.strip()).append('\n');
    }
    return BLANK_LINES.matcher(out).replaceAll("\n\n").strip();
  }

  private static String inlineTags(String text) {
    Matcher m = INLINE_TAG.matcher(text);
    StringBuilder sb = new StringBuilder();
    while (m.find()) {
      String tag = m.group(1);
      String content = m.group(2).strip();
      String replacement = switch (tag) {
        case "link", "linkplain" -> linkLabel(content);
        case "inheritDoc" -> "";
        default -> content;
      };
      m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
    }
    m.appendTail(sb);
    return sb.toString();
  }

  /**
   * The label of a link if it has one, else the linked member - a getter as its property - or the simple class name.
   */
  private static String linkLabel(String link) {
    // the parameter list of a method may hold blanks, the label starts after it
    int open = link.indexOf('(');
    int close = link.indexOf(')');
    Matcher ws = WHITESPACE.matcher(link);
    int split = ws.find() ? ws.start() : link.length();
    if (open >= 0 && open < split && close > split) {
      split = close + 1;
    }
    String target = link.substring(0, split);
    String label = link.substring(split).strip();
    if (!label.isEmpty()) {
      return label;
    }
    int hash = target.indexOf('#');
    if (hash >= 0) {
      String member = target.substring(hash + 1);
      int paren = member.indexOf('(');
      if (paren >= 0) {
        member = member.substring(0, paren);
        Matcher getter = GETTER.matcher(member);
        if (getter.find()) {
          member = getter.group(1).toLowerCase() + getter.group(2);
        }
      }
      return member;
    }
    return target.substring(target.lastIndexOf('.') + 1);
  }

  private enum Kind {DOC, IDENT, SYMBOL, LITERAL, EOF}

  private record Token(Kind kind, String text) {
    boolean is(Kind k, String txt) {
      return kind == k && text.equals(txt);
    }

    boolean isSymbol(char c) {
      return kind == Kind.SYMBOL && text.charAt(0) == c;
    }
  }

  private static final Token EOF = new Token(Kind.EOF, "");

  /**
   * Splits java source into the few kinds of tokens the enum walk needs. Plain comments are skipped, javadoc comments
   * are tokens of their own.
   */
  private static class Scanner {
    private final String src;
    private int pos = 0;
    @Nullable
    private Token pushed;

    Scanner(String src) {
      this.src = src;
    }

    void pushBack(Token t) {
      pushed = t;
    }

    Token next() {
      if (pushed != null) {
        Token t = pushed;
        pushed = null;
        return t;
      }
      while (pos < src.length()) {
        char c = src.charAt(pos);
        if (Character.isWhitespace(c)) {
          pos++;
        } else if (src.startsWith("//", pos)) {
          int eol = src.indexOf('\n', pos);
          pos = eol < 0 ? src.length() : eol + 1;
        } else if (src.startsWith("/*", pos)) {
          int end = src.indexOf("*/", pos + 2);
          int start = pos;
          pos = end < 0 ? src.length() : end + 2;
          // a javadoc comment, but not the empty comment /**/
          if (src.startsWith("/**", start) && end > start + 2) {
            return new Token(Kind.DOC, src.substring(start + 3, end));
          }
        } else if (src.startsWith("\"\"\"", pos)) {
          int end = src.indexOf("\"\"\"", pos + 3);
          pos = end < 0 ? src.length() : end + 3;
          return new Token(Kind.LITERAL, "");
        } else if (c == '"' || c == '\'') {
          pos++;
          while (pos < src.length() && src.charAt(pos) != c) {
            pos += src.charAt(pos) == '\\' ? 2 : 1;
          }
          pos++;
          return new Token(Kind.LITERAL, "");
        } else if (Character.isJavaIdentifierStart(c)) {
          int start = pos;
          while (pos < src.length() && Character.isJavaIdentifierPart(src.charAt(pos))) {
            pos++;
          }
          return new Token(Kind.IDENT, src.substring(start, pos));
        } else if (Character.isDigit(c)) {
          while (pos < src.length() && (Character.isJavaIdentifierPart(src.charAt(pos)) || src.charAt(pos) == '.')) {
            pos++;
          }
          return new Token(Kind.LITERAL, "");
        } else {
          pos++;
          return new Token(Kind.SYMBOL, String.valueOf(c));
        }
      }
      return EOF;
    }

    /**
     * Skips the rest of an annotation once its @ was read: a qualified name and optional arguments.
     */
    void skipAnnotation() {
      Token t = next();
      while (t.kind == Kind.IDENT) {
        t = next();
        if (t.isSymbol('.')) {
          t = next();
        } else {
          break;
        }
      }
      if (t.isSymbol('(')) {
        skipBalanced();
      } else {
        pushBack(t);
      }
    }

    /**
     * Skips the arguments and body of an enum constant whose name was read.
     * @return true if the constant list ends with it
     */
    boolean skipToConstantEnd() {
      while (true) {
        Token t = next();
        if (t.kind == Kind.EOF) {
          return true;
        } else if (t.isSymbol('(') || t.isSymbol('{')) {
          skipBalanced();
        } else if (t.isSymbol(',')) {
          return false;
        } else if (t.isSymbol(';') || t.isSymbol('}')) {
          return true;
        }
      }
    }

    /**
     * Skips to the bracket closing the one just read, nested ones included.
     */
    private void skipBalanced() {
      int depth = 1;
      while (depth > 0) {
        Token t = next();
        if (t.kind == Kind.EOF) {
          return;
        } else if (t.isSymbol('(') || t.isSymbol('{') || t.isSymbol('[')) {
          depth++;
        } else if (t.isSymbol(')') || t.isSymbol('}') || t.isSymbol(']')) {
          depth--;
        }
      }
    }
  }
}
