package life.catalogue.resources;

import life.catalogue.api.model.DeployPeriod;
import life.catalogue.dao.DeployDao;

import java.time.LocalDateTime;
import java.util.List;

import javax.annotation.Nullable;

import jakarta.validation.constraints.Min;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;

/**
 * The version of the running app and the history of the versions deployed before it.
 */
@Path("/version")
public class VersionResource {
  private final String version;
  private final LocalDateTime startup;
  @Nullable
  private final DeployDao deployDao;

  /**
   * For servers without a database of their own, which have no deploy history.
   */
  public VersionResource(String version, LocalDateTime startup) {
    this(version, startup, null);
  }

  public VersionResource(String version, LocalDateTime startup, @Nullable DeployDao deployDao) {
    this.version = version;
    this.startup = startup;
    this.deployDao = deployDao;
  }

  @GET
  @Produces(MediaType.TEXT_PLAIN)
  public String version() {
    return version;
  }

  @GET
  @Path("/startup")
  @Produces(MediaType.TEXT_PLAIN)
  public String startup() {
    return startup.toString();
  }

  /**
   * The versions deployed to this server, newest first, with the times they were live in UTC.
   * The changelog of the API, docs/API-CHANGELOG.md, is organised by the same periods.
   *
   * @param minHours deploys live for less than this many hours are folded into the one that followed them,
   *                 0 lists every deploy. The changelog uses 24.
   */
  @GET
  @Path("/history")
  @Produces(MediaType.APPLICATION_JSON)
  public List<DeployPeriod> history(@QueryParam("minHours") @DefaultValue("0") @Min(0) int minHours,
                                    @Context ContainerRequestContext ctx) {
    if (deployDao == null) {
      throw new NotFoundException("This server keeps no deploy history");
    }
    // /version is cached as static and purged by the deploy, but only its exact url
    ResourceUtils.dontCache(ctx);
    return deployDao.history(minHours);
  }
}
