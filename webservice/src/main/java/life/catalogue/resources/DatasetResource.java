package life.catalogue.resources;

import life.catalogue.api.exception.NotFoundException;
import life.catalogue.api.model.*;
import life.catalogue.api.search.DatasetSearchRequest;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.DatasetType;
import life.catalogue.common.ws.MoreMediaTypes;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.dao.DatasetDao;
import life.catalogue.dao.DatasetImportDao;
import life.catalogue.dao.job.DeleteDatasetJob;
import life.catalogue.db.mapper.DatasetImportMapper;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.NameMatchMapper;
import life.catalogue.db.type2.StringCount;
import life.catalogue.dw.auth.AuthFilter;
import life.catalogue.dw.auth.Roles;
import life.catalogue.dw.jersey.LastModified;
import life.catalogue.dw.jersey.filter.VaryAccept;

import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;

import io.dropwizard.auth.Auth;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.annotation.security.RolesAllowed;
import jakarta.validation.Valid;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;

import static life.catalogue.api.model.User.userkey;

@Path("/dataset")
@SuppressWarnings("static-method")
public class DatasetResource extends AbstractGlobalResource<Dataset> {
  private final DatasetDao dao;
  private final JobExecutor exec;

  public DatasetResource(SqlSessionFactory factory, JobExecutor exec, DatasetDao dao) {
    super(Dataset.class, dao, factory);
    this.exec = exec;
    this.dao = dao;
  }

  /**
   * @return the primary key of the object. Together with the CreatedResponseFilter will return a 201 location
   */
  @POST
  @Consumes({MediaType.APPLICATION_XML, MediaType.TEXT_XML, MoreMediaTypes.APP_YAML, MoreMediaTypes.APP_X_YAML, MoreMediaTypes.TEXT_YAML})
  public Integer createAlt(Dataset obj, @Auth User user) {
    return this.create(obj, user);
  }

  /**
   * Require only an authenticated user to create new datasets
   */
  @POST
  @Override
  public Integer create(Dataset obj, @Auth User user) {
    assertCreatable(obj, user);
    return super.create(obj, user);
  }

  /**
   * Releases are created by the release jobs only, and the GBIF registry sync assigns GBIF keys.
   * A user created dataset claiming either would be picked up by the release aliases like 3LXR or gbif-{uuid}.
   * See gbif/informatics#85 (B7).
   */
  @VisibleForTesting
  static void assertCreatable(Dataset obj, User user) {
    if (obj == null || user.isAdmin()) return;
    if (obj.getOrigin() != null && obj.getOrigin() != DatasetOrigin.EXTERNAL && obj.getOrigin() != DatasetOrigin.PROJECT) {
      throw new IllegalArgumentException("Only external datasets and projects can be created, not " + obj.getOrigin());
    }
    if (obj.getSourceKey() != null) {
      throw new IllegalArgumentException("A new dataset cannot have a sourceKey");
    }
    if (obj.getGbifKey() != null || obj.getGbifPublisherKey() != null) {
      throw new IllegalArgumentException("GBIF keys are assigned by the GBIF registry sync only");
    }
  }

  @Override
  public void update(Integer key, Dataset obj, User user) {
    keepManagedFields(key, obj, user);
    super.update(key, obj, user);
  }

  /**
   * The GBIF keys, the DOIs and the deletion of a dataset are managed by the GBIF registry sync and registration, the
   * imports and releases and the delete endpoint.
   * A dataset sent by anyone but an admin keeps the stored values, whatever it says or leaves out.
   */
  private void keepManagedFields(Integer key, Dataset obj, User user) {
    if (obj == null || user.isAdmin()) return;
    Dataset old = dao.get(key);
    if (old == null) return; // the update answers with a 404
    obj.setGbifKey(old.getGbifKey());
    obj.setGbifPublisherKey(old.getGbifPublisherKey());
    obj.setDoi(old.getDoi());
    obj.setVersionDoi(old.getVersionDoi());
    obj.setDeleted(old.getDeleted());
  }

  @GET
  @VaryAccept
  public ResultPage<Dataset> search(@Valid @BeanParam Page page,
                                    @QueryParam("full") @DefaultValue("false") boolean full,
                                    @BeanParam DatasetSearchRequest req,
                                    @Auth Optional<User> user) {
    return dao.search(req, !full, userkey(user), page);
  }

  /**
   * Type ahead for datasets: a numeric query matches the dataset key first, then the exact alias, an alias prefix,
   * a title prefix, alias or title containing the query and finally every word as a prefix in the full text.
   * Articles rank lower unless their key or alias was given exactly.
   * All filters of the regular search apply on top, sorting parameters are ignored.
   */
  @GET
  @Path("suggest")
  public List<DatasetSimple> suggest(@QueryParam("q") String q,
                                     @QueryParam("limit") @DefaultValue("20") int limit,
                                     @BeanParam DatasetSearchRequest req,
                                     @Auth Optional<User> user) {
    return dao.suggest(q, req, userkey(user), limit);
  }

  @GET
  @Path("keys")
  public List<Integer> listAllKeys(@BeanParam DatasetSearchRequest req, @Auth Optional<User> user) {
    return dao.searchKeys(req, userkey(user));
  }

  @GET
  @Path("duplicates")
  public List<Duplicate.IntKeys> listDuplicates(@QueryParam("minCount") @DefaultValue("2") int minCount,  @QueryParam("gbifPublisherKey") UUID gbifPublisherKey) {
    Preconditions.checkArgument(minCount>1, "minCount parameter must be greater than 1");
    return dao.listDuplicates(minCount, gbifPublisherKey);
  }

  /**
   * Lists datasets whose latest import placed at least minRatio and at least minConflicts of its accepted genera in a
   * taxonomic group the reference checklist does not know them in, flagged as PLACEMENT_CONFLICT. See
   * https://github.com/CatalogueOfLife/backend/issues/1608
   */
  @GET
  @VaryAccept
  @Path("placementConflict")
  public ResultPage<PlacementConflicts> listPlacementConflicts(@QueryParam("minRatio") @DefaultValue("0.1") double minRatio,
                                                               @QueryParam("minConflicts") @DefaultValue("1") int minConflicts,
                                                               @QueryParam("type") DatasetType type,
                                                               @Valid @BeanParam Page page) {
    return dao.listPlacementConflicts(minRatio, minConflicts, type, page);
  }

  /**
   * The same report as a CSV or TSV download of all rows with a header, unpaged.
   */
  @GET
  @VaryAccept
  @Path("placementConflict")
  @Produces({MoreMediaTypes.TEXT_CSV, MoreMediaTypes.TEXT_TSV})
  public Stream<Object[]> downloadPlacementConflicts(@QueryParam("minRatio") @DefaultValue("0.1") double minRatio,
                                                     @QueryParam("minConflicts") @DefaultValue("1") int minConflicts,
                                                     @QueryParam("type") DatasetType type) {
    return dao.streamPlacementConflicts(minRatio, minConflicts, type);
  }

  /**
   * Lists private datasets of the given origins, by default projects and external datasets, temporary ones excluded,
   * that have not been used for the given number of months, longest unused first. Used means the dataset was created, changed its metadata, was imported
   * or, for a project, synced a sector.
   * Edits of the data records themselves are not seen.
   */
  @GET
  @Path("unused")
  @RolesAllowed({Roles.ADMIN})
  public ResultPage<UnusedDataset> listUnused(@QueryParam("months") @DefaultValue("12") int months,
                                              @QueryParam("origin") List<DatasetOrigin> origin,
                                              @Valid @BeanParam Page page) {
    return dao.listUnused(months, origin, page);
  }

  @GET
  @Path("publishers")
  public List<StringCount> suggestPublishers(@QueryParam("q") String q,
                                             @QueryParam("limit") @DefaultValue("25") int limit,
                                             @Auth Optional<User> user) {
    return dao.suggestPublishers(q, limit, userkey(user));
  }

  @GET
  @Path("simple")
  public List<DatasetSimple> projectSourceSimple(@QueryParam("id") List<Integer> keys, @Auth Optional<User> user) {
    // a private dataset the user cannot read gets a null entry, just like an unknown key, see #1643
    return dao.listSimple(keys).stream()
      .map(d -> d == null || !d.isPrivat() || user.map(u -> AuthFilter.hasReadAccess(u, d.getKey())).orElse(false) ? d : null)
      .toList();
  }

  /**
   * The dataset as JSON. It has no Last-Modified date, as it also carries values that change without any timestamp
   * being touched, like the size of a project or the state of the last import.
   */
  @GET
  @Path("{key}")
  @Override
  @VaryAccept
  @Produces(MediaType.APPLICATION_JSON)
  public Dataset get(@PathParam("key") Integer key) {
    return super.get(key);
  }

  /**
   * The dataset metadata as EML, YAML, CSL-JSON or BibTeX, which the GBIF crawler and others poll.
   * Answers If-Modified-Since with 304 Not Modified.
   */
  @GET
  @Path("{key}")
  @VaryAccept
  @Produces({MediaType.APPLICATION_XML, MediaType.TEXT_XML,
    MoreMediaTypes.APP_YAML, MoreMediaTypes.APP_X_YAML, MoreMediaTypes.TEXT_YAML,
    MoreMediaTypes.APP_JSON_CSL,
    MoreMediaTypes.APP_BIBTEX
  })
  public Response metadata(@PathParam("key") Integer key, @Context Request request) {
    Dataset d = get(key);
    return LastModified.respond(request, lastModified(d), () -> Response.ok(d));
  }

  /**
   * The metadata formats only hold fields that a dataset update writes, which bumps modified. The exception is the
   * version DOI: an import sets it without touching modified, and with locked metadata it updates nothing else either.
   * The import finishes after setting it, so the imported date covers it.
   */
  @VisibleForTesting
  static Date lastModified(Dataset d) {
    return LastModified.latest(d.getCreated(), d.getModified(), d.getImported(), d.getDeleted());
  }

  @GET
  @Path("{key}/simple")
  public DatasetSimple getSimple(@PathParam("key") Integer key) {
    DatasetSimple obj = dao.getSimple(key);
    if (obj == null) {
      throw NotFoundException.notFound(Dataset.class, key);
    }
    return obj;
  }

  @PUT
  @Path("{key}")
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  @Consumes({MediaType.APPLICATION_XML, MediaType.TEXT_XML, MoreMediaTypes.APP_YAML, MoreMediaTypes.APP_X_YAML, MoreMediaTypes.TEXT_YAML})
  public void updateAlt(@PathParam("key") Integer key, Dataset obj, @Auth User user) {
    // merge metadata?
    Dataset old;
    try (SqlSession session = factory.openSession(true)){
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      var settings = dm.getSettings(key);
      old = dm.get(key);
      if (settings == null || old == null) {
        throw NotFoundException.notFound(Dataset.class, key);
      }
      dao.patchMetadata(new DatasetWithSettings(old,settings), obj);
    }
    this.update(key, old, user);
  }


  @Override
  public void delete(Integer key, boolean async, User user) {
    if (async) {
      // the constructor already makes sure the dataset exists
      var job = new DeleteDatasetJob(key, user.getKey(), dao);
      exec.submit(job);
    } else {
      super.delete(key, async, user);
    }
  }

  @PUT
  @Path("{key}/publish")
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public boolean publish(@PathParam("key") int key, @Auth User user) {
    return dao.publish(key, user);
  }

  @DELETE
  @Path("{key}/publish")
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public boolean unpublish(@PathParam("key") int key, @Auth User user) {
    return dao.unpublish(key, user);
  }

  @GET
  @Path("{key}/{attempt}")
  @VaryAccept
  @Produces({MediaType.APPLICATION_JSON,
    MediaType.APPLICATION_XML, MediaType.TEXT_XML,
    MoreMediaTypes.APP_YAML, MoreMediaTypes.APP_X_YAML, MoreMediaTypes.TEXT_YAML,
    MoreMediaTypes.APP_JSON_CSL,
    MoreMediaTypes.APP_BIBTEX
  })
  public Dataset getMetadataArchive(@PathParam("key") Integer key, @PathParam("attempt") Integer attempt) {
    return dao.getArchive(key, attempt);
  }

  @GET
  @Path("{key}/settings")
  public DatasetSettings getSettings(@PathParam("key") int key) {
    return dao.getSettings(key);
  }

  @PUT
  @Path("{key}/settings")
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public void putSettings(@PathParam("key") int key, DatasetSettings settings, @Auth User user) {
    dao.putSettings(key, settings, user.getKey());
  }

  @GET
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  @Path("{key}/matches/count")
  public int count(@PathParam("key") int datasetKey) {
    try (SqlSession session = factory.openSession()) {
      return session.getMapper(NameMatchMapper.class).countByDataset(datasetKey);
    }
  }

  @GET
  @Hidden
  @Path("{key}/scrutinizer")
  public Map<String, Integer> scrutinizer(@PathParam("key") int key, @Context SqlSession session) {
    var dim = session.getMapper(DatasetImportMapper.class);
    var list = dim.countTaxaByScrutinizer(key);
    return DatasetImportDao.countMap(list);
  }
}
