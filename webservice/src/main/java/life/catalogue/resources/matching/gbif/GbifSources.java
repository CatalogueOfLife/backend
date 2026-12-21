package life.catalogue.resources.matching.gbif;

import life.catalogue.api.vocab.Environment;

import java.util.Set;

/**
 * What GBIF's species match tells about a matched usage beyond the usage matcher: data of the matched dataset the
 * matcher store does not hold.
 */
public interface GbifSources {
  GbifSources NONE = new GbifSources() {};

  /**
   * @param usageId id of an accepted usage
   * @return the environments of the usage, never null
   */
  default Set<Environment> environments(String usageId) {
    return Set.of();
  }
}
