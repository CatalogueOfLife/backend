package life.catalogue.common.text;

import java.beans.BeanInfo;
import java.beans.IntrospectionException;
import java.beans.Introspector;
import java.beans.PropertyDescriptor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.DateFormatSymbols;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoField;
import java.time.temporal.TemporalAccessor;
import java.util.Arrays;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.google.common.base.Preconditions;

/**
 * Simple String formatting using property names in curly brackets.
 * For dates an optional format can be given following the {@link DateTimeFormatter} syntax.
 * If provided, the format should follow the property name and be separated by a comma.
 * The current time is available in a special "date" property.
 *
 * Numbers take an optional {@link DecimalFormat} pattern the same way, with english symbols,
 * e.g. {count,#,##0} renders 13729 as 13,729.
 *
 * Nested properties are separated by dots and also reach into maps by their keys, e.g. {metrics.taxaByRankCount.species}.
 *
 * Variable values can be URL encoded to be suitable for URLs
 * by putting % right after the opening curly bracket before the actual var name.
 * For example: "?alias={%alias}"
 *
 * We extend the regular date formatting patterns {@link DateFormatSymbols.patternChars} with
 * a custom entry "ddd" to format the day of the month with an english suffix, e.g. 1st, 2nd, 3rd, 4th.
 *
 * Examples: "Hello {name}! Today is {date,EEE}"
 * produces "Hello Jim! Today is Tuesday"
 *
 */
public class SimpleTemplate {
  private final static Pattern ARG_PATTERN = Pattern.compile("\\{(%)?([a-zA-Z_0-9]+(?:\\.[a-zA-Z_0-9]+)*)(?:,([^}]+))?}");

  /**
   *
   * @param template
   * @param arg
   * @return
   * @throws IllegalArgumentException when the argument does not have the properties listed in the template or the template is invalid
   */
  public static String render(String template, Object arg) throws IllegalArgumentException {
    Preconditions.checkNotNull(template);
    try {
      boolean isMap = arg instanceof Map;
      BeanInfo info = null;
      Map<?,?> map = null;
      if (isMap) {
        map = (Map<?,?>) arg;
      } else {
        info = getInfo(arg);
      }
      Matcher matcher = ARG_PATTERN.matcher(template);
      StringBuffer buffer = new StringBuffer();
      while (matcher.find()) {
        String value = isMap ?
          mapValue(matcher.group(2), matcher.group(3), map) :
          propertyValue(matcher.group(2), matcher.group(3), info, arg);
        // url encode?
        if (matcher.group(1) != null && value != null) {
          value = URLEncoder.encode(value, StandardCharsets.UTF_8);
        }
        // the value is text, a $ or backslash in it is no group reference
        matcher.appendReplacement(buffer, value == null ? null : Matcher.quoteReplacement(value));
      }
      matcher.appendTail(buffer);
      return buffer.toString();

    } catch (IllegalArgumentException e) {
      throw e;

    } catch (RuntimeException e) {
      throw new IllegalArgumentException(e);
    }
  }

  /**
   * We extend the regular date formatting patterns {@link DateFormatSymbols.patternChars} with
   * a custom entry ddd to format the day of the month with an english suffix, e.g. 1st, 2nd, 3rd, 4th.
   *
   * @param arg
   * @param format
   * @return
   */
  private static String temporalValue(TemporalAccessor arg, String format) {
    final Pattern DAY_SUFFIX = Pattern.compile("(?<!d)ddd");
    final String PLACEHOLDER = "@€§&";

    if (StringUtils.hasContent(format)) {
      // looks for special "ddd" date pattern
      Matcher m = DAY_SUFFIX.matcher(format);
      String placeholderValue = null;
      if (m.find()) {
        int day = arg.get(ChronoField.DAY_OF_MONTH);
        placeholderValue = day+dayOfMonthSuffix(day);
        format = DAY_SUFFIX.matcher(format).replaceAll(PLACEHOLDER);
      }
      DateTimeFormatter df = DateTimeFormatter.ofPattern(format);
      if (placeholderValue != null) {
        return df.format(arg).replaceAll(PLACEHOLDER, placeholderValue);
      }
      return df.format(arg);
    } else {
      return DateTimeFormatter.ISO_DATE.format(arg);
    }
  }

  /**
   * WARN: no support for nested properties!
   */
  private static String mapValue(String key, String format, Map<?, ?> arg) {
    if (key.equalsIgnoreCase("date")) {
      return temporalValue(LocalDate.now(), format);
    }
    if (arg.containsKey(key)) {
      return str(arg.get(key), format);
    }
    throw new IllegalArgumentException("No key "+key+" exists in map argument of size " + arg.size());
  }

  private static String str(Object value, String format){
    if (value == null) {
      return "";
    } else if (value instanceof TemporalAccessor) {
      return temporalValue((TemporalAccessor)value, format);
    } else if (value instanceof Number n && StringUtils.hasContent(format)) {
      return new DecimalFormat(format, DecimalFormatSymbols.getInstance(Locale.ENGLISH)).format(n);
    } else if (value instanceof Collection) {
      return ((Collection<?>)value).stream()
        .map(item -> str(item, format))
        .collect(Collectors.joining(", "));
    } else {
      return value.toString();
    }
  }

  /**
   * Resolves a property path with nested properties separated by dots.
   * Beans are read through their getters, maps by their keys: an enum key by its constant name, any other key by its
   * string form, both case insensitive. A key the generic type of a map rules out, an unknown enum constant, fails like
   * an unknown property. A key that is merely absent counts as 0 in a map of numbers, which is what a count map means
   * by it, and as an empty value otherwise, like a missing intermediate value.
   */
  private static String propertyValue(String prop, String format, BeanInfo info, Object arg) {
    if (prop.equalsIgnoreCase("date")) {
      return temporalValue(LocalDate.now(), format);
    }
    Object obj = arg;
    Type type = arg.getClass();
    for (String p : prop.split("\\.")) {
      if (obj == null) {
        return str(null, format);
      }
      if (obj instanceof Map<?,?> map) {
        Type[] kv = mapTypes(type);
        obj = mapEntry(p, map, kv);
        type = kv != null ? kv[1] : Object.class;
      } else {
        PropertyDescriptor pd = descriptor(p, obj == arg ? info : getInfo(obj));
        type = pd.getReadMethod().getGenericReturnType();
        obj = read(pd, obj);
      }
    }
    return str(obj, format);
  }

  private static Type[] mapTypes(Type type) {
    if (type instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 2) {
      return pt.getActualTypeArguments();
    }
    return null;
  }

  private static Class<?> rawClass(Type type) {
    if (type instanceof Class<?> c) {
      return c;
    } else if (type instanceof ParameterizedType pt && pt.getRawType() instanceof Class<?> c) {
      return c;
    }
    return null;
  }

  private static Object mapEntry(String key, Map<?,?> map, Type[] kv) {
    for (var e : map.entrySet()) {
      Object k = e.getKey();
      String name = k instanceof Enum<?> en ? en.name() : String.valueOf(k);
      if (name.equalsIgnoreCase(key)) {
        return e.getValue();
      }
    }
    Class<?> keyClass = kv == null ? null : rawClass(kv[0]);
    if (keyClass != null && keyClass.isEnum()
        && Arrays.stream(keyClass.getEnumConstants()).noneMatch(c -> ((Enum<?>) c).name().equalsIgnoreCase(key))) {
      throw new IllegalArgumentException("No value " + key + " exists in " + keyClass.getSimpleName());
    }
    Class<?> valueClass = kv == null ? null : rawClass(kv[1]);
    return valueClass != null && Number.class.isAssignableFrom(valueClass) ? 0 : null;
  }

  private static BeanInfo getInfo(Object obj) {
    try {
      return Introspector.getBeanInfo(obj.getClass());
    } catch (IntrospectionException e) {
      throw new RuntimeException(e);
    }
  }

  private static PropertyDescriptor descriptor(String prop, BeanInfo info) {
    for (PropertyDescriptor pd : info.getPropertyDescriptors()) {
      if (pd.getName().equalsIgnoreCase(prop) && pd.getReadMethod() != null) {
        return pd;
      }
    }
    throw new IllegalArgumentException("No property "+prop+" exists in argument of type "+info.getBeanDescriptor().getBeanClass().getSimpleName());
  }

  private static Object read(PropertyDescriptor pd, Object arg) {
    try {
      return pd.getReadMethod().invoke(arg);
    } catch (IllegalAccessException | InvocationTargetException e) {
      return null;
    }
  }

  public static String dayOfMonthSuffix(final int n) {
    Preconditions.checkArgument(n >= 1 && n <= 31, "illegal day of month: " + n);
    if (n >= 11 && n <= 13) {
      return "th";
    }
    switch (n % 10) {
      case 1:  return "st";
      case 2:  return "nd";
      case 3:  return "rd";
      default: return "th";
    }
  }
}
