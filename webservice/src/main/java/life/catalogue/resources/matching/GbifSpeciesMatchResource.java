package life.catalogue.resources.matching;

import life.catalogue.api.model.*;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.resources.matching.gbif.GbifMatchRequest;
import life.catalogue.resources.matching.gbif.GbifNameUsageMatch;
import life.catalogue.resources.matching.gbif.GbifSources;
import life.catalogue.resources.matching.gbif.GbifSpeciesMatcher;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import javax.annotation.Nullable;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;

/**
 * A GBIF compatible species match service, mimicking the v2 API of https://github.com/gbif/matching-ws
 * on top of the single persistent usage matcher of a matching server. It is served below /match/gbif like the
 * dataset scoped variant, GBIF's own /v2/species/match path is left to a proxy should CLB ever replace it.
 * Not supported are fuzzy matching, the scientificNameID and taxonConceptID parameters,
 * IUCN additionalStatus and the nested set left/right values.
 * The main and the bundle server offer the same per dataset under {@link DatasetGbifMatchResource}.
 */
@Path("/match/gbif")
@Produces(MediaType.APPLICATION_JSON)
public class GbifSpeciesMatchResource {
  private final Dataset dataset;
  private final UsageMatcher matcher;
  @Nullable
  private final UUID checklistKey;
  private final LocalDateTime created = LocalDateTime.now();
  private final GbifSpeciesMatcher gbif;
  private final GbifSources sources;

  /**
   * @param checklistKey the GBIF dataset key requests are allowed to address, falls back to the dataset's gbifKey
   */
  public GbifSpeciesMatchResource(Dataset dataset, UsageMatcher matcher, @Nullable UUID checklistKey) {
    this(dataset, matcher, checklistKey, GbifSources.NONE);
  }

  /**
   * @param checklistKey the GBIF dataset key requests are allowed to address, falls back to the dataset's gbifKey
   * @param sources what the matcher store does not hold about the dataset's usages
   */
  public GbifSpeciesMatchResource(Dataset dataset, UsageMatcher matcher, @Nullable UUID checklistKey, GbifSources sources) {
    this.dataset = dataset;
    this.matcher = matcher;
    this.checklistKey = checklistKey != null ? checklistKey : dataset.getGbifKey();
    // the matching server serves a whole COL release, large enough to tell a typo from a real name
    this.gbif = new GbifSpeciesMatcher(matcher.getNameIndex(), true);
    this.sources = sources;
  }

  @GET
  public GbifNameUsageMatch match(@QueryParam("checklistKey") UUID checklistKey,
                                  @BeanParam GbifMatchRequest req,
                                  @BeanParam Classification classification
  ) {
    if (checklistKey != null && !checklistKey.equals(this.checklistKey)) {
      throw new IllegalArgumentException("This service only matches against checklist " + this.checklistKey);
    }
    return gbif.match(matcher, sources, req, classification);
  }

  @GET
  @Path("metadata")
  public GbifNameUsageMatch.Metadata metadata() {
    return GbifSpeciesMatcher.metadata(dataset, matcher, checklistKey, created, sources);
  }

  /**
   * The usages of the identifier sources having an id, joined to the dataset or not, as matching-ws' id lookup.
   */
  @GET
  @Path("id/{identifier: .+}")
  public List<GbifNameUsageMatch.ExternalID> id(@PathParam("identifier") String identifier) {
    return GbifSpeciesMatcher.ids(sources, identifier);
  }
}
