package life.catalogue.matching.sources;

import life.catalogue.common.util.YamlUtils;

import java.io.IOException;
import java.util.*;

import javax.annotation.Nullable;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.type.TypeReference;

/**
 * A secondary dataset the matching server joins to its main dataset by matching its names, to resolve the ids of the
 * source (IDENTIFIER) or to give the IUCN Red List category of the taxa it joins (IUCN). Configured by its ChecklistBank
 * dataset key; the entry without a key stands for the main dataset itself, whose ids need no join.
 * The id prefix rules are those of GBIF's matching-ws.
 * See docs/2026-12-21-gbif-match-parity.md
 */
public class MatchingSource {
  private static final String DEFAULTS = "life/catalogue/matching/sources/gbif-sources.yaml";

  public enum Role {
    IDENTIFIER,
    IUCN
  }

  /**
   * The ChecklistBank dataset key, null for the main dataset.
   */
  @Nullable
  public Integer key;
  /**
   * For logs and as a fallback, the alias of the dataset is read when the server is built.
   */
  @Nullable
  public String alias;
  public Set<Role> roles = EnumSet.of(Role.IDENTIFIER);
  /**
   * An id starting with one of them belongs to the source.
   */
  public List<String> recognisedPrefixes = new ArrayList<>();
  /**
   * If true the recognised prefix is removed before the id is looked up.
   */
  public boolean removePrefixForMatching;
  /**
   * Put before an id once its recognised prefix was removed, as the source holds its ids with it.
   */
  public String indexedPrefix = "";
  /**
   * Put before an id of the source in responses.
   */
  public String prefixToAddToOutput = "";
  /**
   * Ids of the source, for the documentation only.
   */
  public List<String> examples = new ArrayList<>();

  /**
   * @return the sources ported from matching-ws, bundled as gbif-sources.yaml
   */
  public static List<MatchingSource> defaults() throws IOException {
    try (var in = MatchingSource.class.getClassLoader().getResourceAsStream(DEFAULTS)) {
      if (in == null) {
        throw new IOException("Missing resource " + DEFAULTS);
      }
      return YamlUtils.read(new TypeReference<List<MatchingSource>>() {}, in);
    }
  }

  @JsonIgnore
  public boolean isMain() {
    return key == null;
  }

  @JsonIgnore
  public boolean isIdentifier() {
    return roles != null && roles.contains(Role.IDENTIFIER);
  }

  @JsonIgnore
  public boolean isIucn() {
    return roles != null && roles.contains(Role.IUCN);
  }

  /**
   * @return the longest recognised prefix the id starts with, null if there is none
   */
  @Nullable
  String prefix(@Nullable String id) {
    String found = null;
    if (id != null && recognisedPrefixes != null) {
      for (String p : recognisedPrefixes) {
        if (p != null && !p.isEmpty() && id.startsWith(p) && (found == null || p.length() > found.length())) {
          found = p;
        }
      }
    }
    return found;
  }

  /**
   * @return true if the id belongs to this source
   */
  public boolean recognises(@Nullable String id) {
    return prefix(id) != null;
  }

  /**
   * @return the id as the source holds it, empty if the id does not belong to the source
   */
  public Optional<String> idForSearch(@Nullable String id) {
    String p = prefix(id);
    if (p == null) {
      return Optional.empty();
    }
    if (removePrefixForMatching) {
      return Optional.of(Objects.toString(indexedPrefix, "") + id.substring(p.length()));
    }
    return Optional.of(id);
  }

  /**
   * @param sourceId an id as the source holds it
   * @return the id as responses give it
   */
  public String output(String sourceId) {
    return Objects.toString(prefixToAddToOutput, "") + sourceId;
  }

  /**
   * @param sourceId an id as the source holds it
   * @return the id with each recognised prefix, all the forms it is found by
   */
  public List<String> variants(String sourceId) {
    String bare = sourceId;
    String p = prefix(sourceId);
    if (p != null) {
      bare = sourceId.substring(p.length());
    } else if (indexedPrefix != null && !indexedPrefix.isEmpty() && sourceId.startsWith(indexedPrefix)) {
      bare = sourceId.substring(indexedPrefix.length());
    }
    List<String> variants = new ArrayList<>();
    for (String rp : recognisedPrefixes) {
      variants.add(removePrefixForMatching ? rp + bare : sourceId);
    }
    return variants.stream().distinct().toList();
  }

  @Override
  public String toString() {
    return (alias == null ? "" : alias + " ") + (key == null ? "main" : key);
  }
}
