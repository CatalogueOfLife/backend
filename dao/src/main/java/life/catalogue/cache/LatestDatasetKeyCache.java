package life.catalogue.cache;

import java.util.List;
import java.util.UUID;

import org.apache.ibatis.session.SqlSessionFactory;
import org.jspecify.annotations.Nullable;

public interface LatestDatasetKeyCache {
  void setSqlSessionFactory(SqlSessionFactory factory);

  @Nullable Integer getLatestRelease(int projectKey, boolean extended);

  @Nullable Integer getLatestReleaseCandidate(int projectKey, boolean extended);

  @Nullable Integer getReleaseByAttempt(int projectKey, int attempt);

  /**
   * The suffix of a COL alias like COL26.5, COL26.5XR or COL27.1Base, which names the alias of the release without
   * the space before the suffix. COL swapped its naming with the annual release 2026: before, a bare alias was a base
   * release and the extended release was suffixed XR, since then the bare alias is the extended release and the base
   * release is suffixed Base. Existing releases were not renamed.
   */
  enum ColSuffix {
    /**
     * Exactly the given alias, whatever release carries it: the base release up to COL26.11, the extended release
     * since the annual release 2026.
     */
    NONE(),
    /**
     * The extended release: one with an alias suffixed XR, or the bare alias of an extended release.
     */
    XR("XR"),
    /**
     * The base release: one with an alias suffixed Base (or BR), or the bare alias of a base release.
     */
    BASE("Base", "BR");

    /**
     * The suffixes of the alias this kind accepts, preferred first, none for NONE.
     */
    public final List<String> suffixes;

    ColSuffix(String... suffixes) {
      this.suffixes = List.of(suffixes);
    }

    /**
     * @param suffix as given in a URL alias, case insensitive, null or empty for none
     * @throws IllegalArgumentException for an unknown suffix
     */
    public static ColSuffix parse(@Nullable String suffix) {
      if (suffix == null || suffix.isEmpty()) {
        return NONE;
      }
      for (var s : values()) {
        for (var x : s.suffixes) {
          if (x.equalsIgnoreCase(suffix)) {
            return s;
          }
        }
      }
      throw new IllegalArgumentException("Unknown COL alias suffix " + suffix);
    }
  }

  default @Nullable Integer getColRelease(int year, ColSuffix suffix) {
    return getColRelease(year, 0, suffix);
  }

  /**
   * @param year 2 digits only after 2000, e.g. 24 for 2024
   * @param month 0 for annual release
   * @param suffix the suffix of the alias
   * @return the key of the public COL release with that alias, or null if there is none
   */
  @Nullable Integer getColRelease(int year, int month, ColSuffix suffix);

  @Nullable Integer getDatasetKeyByGbif(UUID gbif);

  boolean isLatestRelease(int datasetKey);

  void refresh(int projectKey);

  /**
   * Clears the entire cache
   */
  void clear();

  static LatestDatasetKeyCache passThru() {
    return new LatestDatasetKeyCache() {
      @Override
      public void setSqlSessionFactory(SqlSessionFactory factory) {

      }

      @Override
      public @Nullable Integer getLatestRelease(int projectKey, boolean extended) {
        return null;
      }

      @Override
      public @Nullable Integer getLatestReleaseCandidate(int projectKey, boolean extended) {
        return null;
      }

      @Override
      public @Nullable Integer getReleaseByAttempt(int projectKey, int attempt) {
        return null;
      }

      @Override
      public @Nullable Integer getColRelease(int year, int month, ColSuffix suffix) {
        return null;
      }

      @Override
      public @Nullable Integer getDatasetKeyByGbif(UUID gbif) {
        return null;
      }

      @Override
      public boolean isLatestRelease(int datasetKey) {
        return false;
      }

      @Override
      public void refresh(int projectKey) {

      }

      @Override
      public void clear() {

      }
    };
  }

  }
