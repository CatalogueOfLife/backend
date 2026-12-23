package life.catalogue.resources.matching.gbif;

import life.catalogue.api.vocab.Environment;
import life.catalogue.matching.sources.MatchingSourceInfo;
import life.catalogue.matching.sources.MatchingSources;

import java.util.List;
import java.util.Set;

/**
 * What GBIF's species match tells about a matched usage beyond the usage matcher: data of the matched dataset the
 * matcher store does not hold, and the secondary datasets of the matching server that resolve ids and give IUCN
 * categories. Only the matching server has the latter, see {@link MatchingSources}.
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

  /**
   * @return how the id resolves, UNRECOGNISED without sources
   */
  default MatchingSources.IdLookup lookup(String id) {
    return new MatchingSources.IdLookup(MatchingSources.Outcome.UNRECOGNISED, null, null, null);
  }

  /**
   * @return the usages of every source having the id, joined or not
   */
  default List<MatchingSources.IdLookup> lookupAll(String id) {
    return List.of();
  }

  /**
   * @param acceptedId id of an accepted usage
   * @return the IUCN category of the usage in each IUCN source
   */
  default List<MatchingSources.IucnStatus> iucn(String acceptedId) {
    return List.of();
  }

  default List<MatchingSourceInfo> identifierSources() {
    return List.of();
  }

  default List<MatchingSourceInfo> iucnSources() {
    return List.of();
  }

  default long sizeInBytes(MatchingSourceInfo info) {
    return 0;
  }

  /**
   * The sources of a matching server.
   */
  static GbifSources of(MatchingSources sources) {
    return new GbifSources() {
      @Override
      public Set<Environment> environments(String usageId) {
        return sources.environments(usageId);
      }

      @Override
      public MatchingSources.IdLookup lookup(String id) {
        return sources.lookup(id);
      }

      @Override
      public List<MatchingSources.IdLookup> lookupAll(String id) {
        return sources.lookupAll(id);
      }

      @Override
      public List<MatchingSources.IucnStatus> iucn(String acceptedId) {
        return sources.iucn(acceptedId);
      }

      @Override
      public List<MatchingSourceInfo> identifierSources() {
        return sources.identifierSources();
      }

      @Override
      public List<MatchingSourceInfo> iucnSources() {
        return sources.iucnSources();
      }

      @Override
      public long sizeInBytes(MatchingSourceInfo info) {
        return sources.sizeInBytes(info);
      }
    };
  }
}
