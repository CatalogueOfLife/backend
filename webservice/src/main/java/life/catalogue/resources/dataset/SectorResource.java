package life.catalogue.resources.dataset;

import life.catalogue.api.exception.NotFoundException;
import life.catalogue.api.model.*;
import life.catalogue.api.search.SectorSearchRequest;
import life.catalogue.api.vocab.JobStatus;
import life.catalogue.assembly.SyncManager;
import life.catalogue.dao.*;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.SectorImportMapper;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.dw.auth.AuthFilter;
import life.catalogue.dw.auth.Roles;
import life.catalogue.dw.jersey.filter.ProjectOnly;
import life.catalogue.matching.decision.RematcherBase;
import life.catalogue.release.review.SectorMetricsComparator;
import life.catalogue.matching.decision.SectorRematchRequest;
import life.catalogue.matching.decision.SectorRematcher;

import org.gbif.nameparser.api.Rank;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import org.apache.ibatis.session.SqlSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.collect.ImmutableList;

import io.dropwizard.auth.Auth;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.annotation.security.RolesAllowed;
import jakarta.validation.Valid;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.UriInfo;

@Path("/dataset/{key}/sector")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@SuppressWarnings("static-method")
public class SectorResource extends AbstractDatasetScopedResource<Integer, Sector, SectorSearchRequest> {
  private static final String PARTIAL_PARAMETER = "partial";

  @SuppressWarnings("unused")
  private static final Logger LOG = LoggerFactory.getLogger(SectorResource.class);
  private final SectorDao dao;
  private final FileMetricsSectorDao fmsDao;
  private final SyncManager assembly;
  private final SectorProfileDao profileDao;

  public SectorResource(SectorDao dao, FileMetricsSectorDao fmsDao, SyncManager assembly, SectorProfileDao profileDao) {
    super(Sector.class, dao);
    this.dao = dao;
    this.fmsDao = fmsDao;
    this.assembly = assembly;
    this.profileDao = profileDao;
  }

  /**
   * The settings a sync of this sector uses, resolved from built-in defaults, the matching sector profiles and the
   * sector itself, with the level every value comes from.
   */
  @GET
  @Path("{id}/settings")
  public EffectiveSectorSettings settings(@PathParam("key") int datasetKey, @PathParam("id") int id) {
    return profileDao.effectiveSettings(DSID.of(datasetKey, id));
  }

  @Override
  ResultPage<Sector> searchImpl(int datasetKey, SectorSearchRequest req, Page page) {
    scope(datasetKey, req);
    return dao.search(req, page);
  }

  /**
   * Groups of sectors sharing the same subject, i.e. potential duplicates.
   * Takes all sector search filters, which apply to the sectors before they are grouped. The page applies to the groups.
   */
  @GET
  @Path("duplicate")
  public ResultPage<SectorDuplicate> duplicates(@PathParam("key") int datasetKey,
                                                @Valid @BeanParam SectorSearchRequest req,
                                                @Valid @BeanParam Page page) {
    scope(datasetKey, req);
    return dao.duplicates(req, page);
  }

  /**
   * The sectors a release was built from which contributed nothing to it and were therefore dropped from the release.
   * They are reconstructed from the project as it is now, ignoring sectors created after the release finished:
   * the merge sectors for an extended release, all other sectors for a base release.
   * Sectors deleted from the project since cannot be listed, and the sectors returned are their current version.
   * See https://github.com/CatalogueOfLife/backend/issues/1708
   */
  @GET
  @Path("noncontributing")
  public List<Sector> nonContributing(@PathParam("key") int releaseKey) {
    return dao.listNotInRelease(releaseKey);
  }

  /**
   * The source datasets of the non contributing sectors of a release which contributed nothing at all to it:
   * no other sector of the release, no source of the release and no secondary source of any of its records.
   */
  @GET
  @Path("noncontributing/source")
  public List<NonContributingSource> nonContributingSources(@PathParam("key") int releaseKey) {
    return dao.listNonContributingSources(releaseKey);
  }

  private static void scope(int datasetKey, SectorSearchRequest req) {
    if (req.isSubject()) {
      req.setSubjectDatasetKey(datasetKey);
    } else {
      req.setDatasetKey(datasetKey);
    }
  }

  @DELETE
  @ProjectOnly
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public void deleteByDataset(@PathParam("key") int projectKey,
                              @QueryParam("datasetKey") int datasetKey,
                              @QueryParam("mode") Sector.Mode mode,
                              @DefaultValue("false") @QueryParam(PARTIAL_PARAMETER) boolean partial,
                              @Context SqlSession session, @Auth User user) {
    SectorMapper sm = session.getMapper(SectorMapper.class);
    int counter = 0;
    for (Sector s : sm.listByDataset(projectKey, datasetKey, mode)) {
      assembly.deleteSector(s, !partial, user.getKey());
      counter++;
    }
    LOG.info("Scheduled deletion of all {} sectors for dataset {} in catalogue {}", counter, datasetKey, projectKey);
  }

  @GET
  @Path("sync")
  public ResultPage<SectorImport> list(@PathParam("key") int datasetKey,
                                       @QueryParam("sectorKey") Integer sectorKey,
                                       @QueryParam("datasetKey") Integer subjectDatasetKey,
                                       @QueryParam("status") List<JobStatus> states,
                                       @QueryParam("mode") List<Sector.Mode> modes,
                                       @QueryParam("running") Boolean running,
                                       @Valid @BeanParam Page page,
                                       @Context SqlSession session) {
    if (running != null) {
      states = running
        ? List.of(JobStatus.WAITING, JobStatus.BLOCKED, JobStatus.RUNNING)
        : List.of(JobStatus.FINISHED, JobStatus.CANCELED, JobStatus.FAILED);
    }
    final List<JobStatus> immutableStates = ImmutableList.copyOf(states);
    SectorImportMapper sim = session.getMapper(SectorImportMapper.class);
    List<SectorImport> imports = sim.list(sectorKey, datasetKey, subjectDatasetKey, states, modes, null, page);
    return new ResultPage<>(page, imports, () -> sim.count(sectorKey, datasetKey, subjectDatasetKey, immutableStates, modes));
  }

  /**
   * Compares the sector sync metrics of this dataset with another one, by default the previous public release
   * of the same kind. Answers only the sectors worth a look during a release review.
   *
   * Editor rights, because it's potentially expensive.
   */
  @GET
  @Path("sync/compare")
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR, Roles.REVIEWER})
  public List<SectorMetricsDiff> compareSyncMetrics(@PathParam("key") int datasetKey,
                                                    @QueryParam("to") Integer otherKey,
                                                    @QueryParam("minChange") @DefaultValue("0.1") double minChange,
                                                    @Auth User user,
                                                    @Context SqlSession session) {
    if (otherKey == null) {
      otherKey = session.getMapper(DatasetMapper.class).previousRelease(datasetKey);
      if (otherKey == null) {
        throw new IllegalArgumentException("Dataset " + datasetKey + " has no previous public release to compare with. Use the to parameter.");
      }
    }
    AuthFilter.assertReadAccess(user, otherKey);
    if (otherKey == datasetKey) {
      throw new IllegalArgumentException("Cannot compare dataset " + datasetKey + " with itself");
    }
    return SectorMetricsComparator.compare(session, datasetKey, otherKey, minChange);
  }

  @POST
  @Path("sync")
  @ProjectOnly
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public void sync(@PathParam("key") int datasetKey, RequestScope request, @Auth User user) {
    DaoUtils.requireProject(datasetKey);
    assembly.sync(datasetKey, request, user.getKey());
  }

  @GET
  @Hidden
  @Path("{id}/scrutinizer")
  public Map<String, Integer> scrutinizer(@PathParam("key") int datasetKey, @PathParam("id") Integer id, @Context SqlSession session) {
    var sm = session.getMapper(SectorImportMapper.class);
    var list = sm.countTaxaByScrutinizer(datasetKey, id);
    return DatasetImportDao.countMap(list);
  }

  @DELETE
  @Override
  @Path("{id}")
  @ProjectOnly
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public void delete(@PathParam("key") int datasetKey, @PathParam("id") Integer id, @Context UriInfo uri, @Auth User user) {
    // an asynchroneous sector deletion will be triggered which also removes catalogue data
    boolean partial = Boolean.parseBoolean(uri.getQueryParameters().getFirst(PARTIAL_PARAMETER));
    assembly.deleteSector(DSID.of(datasetKey, id), !partial, user.getKey());
  }

  @POST
  @Path("{id}/sync")
  @ProjectOnly
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public void runSync(@PathParam("key") int datasetKey, @PathParam("id") int id, @Auth User user) {
    RequestScope req = RequestScope.sector(DSID.of(datasetKey, id));
    sync(datasetKey, req, user);
  }

  @DELETE
  @Path("{id}/sync")
  @ProjectOnly
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public void deleteSync(@PathParam("key") int datasetKey, @PathParam("id") int id, @Auth User user) {
    DaoUtils.requireProject(datasetKey);
    assembly.cancel(DSID.of(datasetKey, id), user.getKey());
  }

  @GET
  @Path("{id}/sync")
  public SectorImport getLastSyncAttempt(@PathParam("key") int datasetKey, @PathParam("id") int id,
                                     @Context SqlSession session) {
    // a release? use mother project in that case
    // this also checks for presence & deletion of the dataset key
    var info = DatasetInfoCache.CACHE.info(datasetKey);
    DSID<Integer> skey = DSID.of(datasetKey, id);
    Sector s = session.getMapper(SectorMapper.class).get(skey);
    if (s == null) {
      throw NotFoundException.notFound(Sector.class, skey);
    } else if (s.getSyncAttempt() == null) {
      throw new NotFoundException(skey, "Sector " + skey + " was never synced");
    }
    if (info.origin.isRelease()) {
      Integer projectKey = info.sourceKey;
      skey = DSID.of(projectKey, id);
    }

    return session.getMapper(SectorImportMapper.class).get(skey, s.getSyncAttempt());
  }

  @GET
  @Path("{id}/sync/{attempt}")
  public SectorImport getSyncAttempt(@PathParam("key") int datasetKey, @PathParam("id") int id,
                                       @PathParam("attempt") int attempt,
                                       @Context SqlSession session) {
    DaoUtils.requireProject(datasetKey);
    return session.getMapper(SectorImportMapper.class).get(DSID.of(datasetKey, id), attempt);
  }

  @GET
  @Path("{id}/sync/{attempt}/names")
  @Produces({MediaType.TEXT_PLAIN})
  public Stream<String> getSyncAttemptNames(@PathParam("key") int datasetKey,
                                            @PathParam("id") int id,
                                            @PathParam("attempt") int attempt) {
    return fmsDao.getNames(DSID.of(datasetKey, id), attempt);
  }

  @POST
  @Path("/rematch")
  @ProjectOnly
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public RematcherBase.MatchCounter rematch(@PathParam("key") int projectKey, SectorRematchRequest req, @Auth User user) {
    req.setDatasetKey(projectKey);
    return SectorRematcher.match(dao, req, user.getKey());
  }

  @POST
  @ProjectOnly
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  @Path("/createFromPublisher")
  public int createFromPublisher(@PathParam("key") int projectKey, @QueryParam("publisherKey") UUID publisherKey, @QueryParam("ranks") Set<Rank> ranks, @Auth User user) throws Exception {
    return dao.createMissingMergeSectorsFromPublisher(projectKey, user.getKey(), ranks, publisherKey, Set.of());
  }

}
