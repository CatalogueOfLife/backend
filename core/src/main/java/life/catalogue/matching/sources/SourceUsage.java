package life.catalogue.matching.sources;

import javax.annotation.Nullable;

import org.apache.commons.lang3.StringUtils;

/**
 * A usage of a source dataset as the matching server keeps it to resolve its id.
 *
 * @param id the id as the source holds it
 * @param mainId the usage of the main dataset it is joined to, null if there is none
 */
public record SourceUsage(String id, @Nullable String mainId, @Nullable String name, @Nullable String authorship,
                          @Nullable String rank, @Nullable String status, @Nullable String parentId) {
  private static final char SEP = '\t';

  /**
   * @return the usage without its id, as the value of its id
   */
  String encode() {
    return String.join(String.valueOf(SEP), clean(mainId), clean(name), clean(authorship), clean(rank), clean(status),
      clean(parentId));
  }

  static SourceUsage decode(String id, String value) {
    String[] v = StringUtils.splitPreserveAllTokens(value, SEP);
    return new SourceUsage(id, field(v, 0), field(v, 1), field(v, 2), field(v, 3), field(v, 4), field(v, 5));
  }

  private static String clean(@Nullable String x) {
    return x == null ? "" : x.replace(SEP, ' ').replace('\n', ' ');
  }

  @Nullable
  private static String field(String[] v, int idx) {
    return idx < v.length && !v[idx].isEmpty() ? v[idx] : null;
  }
}
