package life.catalogue.resources;

import life.catalogue.WsServerConfig;
import life.catalogue.api.model.Page;
import life.catalogue.api.model.User;
import life.catalogue.api.search.DatasetSearchRequest;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.Users;
import life.catalogue.common.ws.MoreMediaTypes;
import life.catalogue.config.NormalizerConfig;
import life.catalogue.dao.DatasetDao;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.dw.auth.AuthFilter;
import life.catalogue.dw.auth.Roles;
import life.catalogue.importer.ImportManager;
import life.catalogue.importer.ImportRequest;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.List;

import org.apache.commons.codec.digest.HmacAlgorithms;
import org.apache.commons.codec.digest.HmacUtils;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.Strings;

import io.dropwizard.auth.Auth;
import jakarta.annotation.security.RolesAllowed;
import jakarta.validation.Valid;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;

@Path("/importer")
@Produces(MediaType.APPLICATION_JSON)
public class ImporterResource {
  
  @SuppressWarnings("unused")
  private static final Logger LOG = LoggerFactory.getLogger(ImporterResource.class);
  private final ImportManager importManager;
  private final DatasetDao ddao;
  private final WsServerConfig cfg;
  private final HmacUtils ghSha256;

  public ImporterResource(WsServerConfig cfg, ImportManager importManager, DatasetDao ddao) {
    this.importManager = importManager;
    this.ddao = ddao;
    this.cfg = cfg;
    if (StringUtils.isBlank(cfg.importer.githubHookSecret)) {
      ghSha256 = null;
      LOG.warn("No GitHub hook secret configured. Turn webhooks off");
    } else {
      ghSha256 = new HmacUtils(HmacAlgorithms.HMAC_SHA_256, cfg.importer.githubHookSecret);
    }
  }
  
  @POST
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public ImportRequest schedule(@Auth User user, @Valid ImportRequest request) {
    assertWritable(user, request.datasetKey);
    request.createdBy = user.getKey();
    return importManager.submit(request);
  }

  @POST
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed({Roles.ADMIN})
  @Path("/batch")
  public int scheduleMultipleExternal(@Auth User user,
                                      @QueryParam("force") boolean force,
                                      @Valid @BeanParam DatasetSearchRequest request) {
    // enforce to only schedule external datasets, never projects or releases
    request.setOrigin(List.of(DatasetOrigin.EXTERNAL));
    final List<Integer> keys = ddao.searchKeys(request, DatasetMapper.MAGIC_ADMIN_USER_KEY);
    LOG.info("Scheduling {} dataset imports", keys.size());
    int counter = 0;
    for (int key : keys) {
      try {
        ImportRequest req = ImportRequest.external(key, user.getKey(), force);
        req.createdBy = user.getKey();

        importManager.submit(req);
        counter++;

      } catch (IllegalArgumentException e) {
        LOG.warn("Queue appears to be full ({}). Stop scheduling after {} imports", importManager.queueSize(), counter, e);
        break;
      }
    }
    LOG.info("Scheduled {} datasets for importing", counter);
    return counter;
  }

  @POST
  @Path("{key}/reimport")
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public ImportRequest reimport(@PathParam("key") int datasetKey, @QueryParam("callback") URI callback, @Auth User user) throws IOException {
    assertWritable(user, datasetKey);
    File latest = cfg.normalizer.lastestArchive(datasetKey);
    if (latest == null) {
      throw new IllegalArgumentException("No previous archive existing for dataset "+datasetKey+" to reimport");
    }
    int attempt = NormalizerConfig.attemptFromArchive(latest);
    ImportRequest req = ImportRequest.reimport(datasetKey, attempt, user.getKey());
    req.callback = callback;
    return importManager.submit(req);
  }

  @POST
  @Path("{key}")
  // trigger an import with the existing access url
  @Consumes(MediaType.APPLICATION_JSON)
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public ImportRequest triggerImport(@PathParam("key") int datasetKey, @QueryParam("force") boolean force, @QueryParam("callback") URI callback, @Auth User user) throws IOException {
    assertWritable(user, datasetKey);
    var req = ImportRequest.external(datasetKey, user.getKey(), force);
    req.callback = callback;
    return importManager.submit(req);
  }

  @POST
  @Path("{key}")
  // there are many unofficial mime types around for zip and gzip
  // these can show up via the upload component of the CLB UI if used from Windows for example, so we add them all
  @Consumes({
    MediaType.APPLICATION_OCTET_STREAM,
    MoreMediaTypes.APP_GZIP, MoreMediaTypes.APP_GZIP_ALT1, MoreMediaTypes.APP_GZIP_ALT2, MoreMediaTypes.APP_GZIP_ALT3,
    MoreMediaTypes.APP_ZIP, MoreMediaTypes.APP_ZIP_ALT1, MoreMediaTypes.APP_ZIP_ALT2, MoreMediaTypes.APP_ZIP_ALT3
  })
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public ImportRequest uploadArchive(@PathParam("key") int datasetKey, @QueryParam("callback") URI callback, @Auth User user, @Context HttpHeaders headers, InputStream archive) throws IOException {
    assertWritable(user, datasetKey);
    return importManager.upload(datasetKey, archive, false, ResourceUtils.filenameFromHeaders(headers), null, user, callback);
  }

  @POST
  @Path("{key}")
  @Consumes({MediaType.TEXT_PLAIN, MoreMediaTypes.TEXT_CSV, MoreMediaTypes.TEXT_TSV, MoreMediaTypes.TEXT_CSV_ALT2,
      MoreMediaTypes.TEXT_YAML, MoreMediaTypes.APP_YAML,
      MoreMediaTypes.TEXT_WILDCARD})
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public ImportRequest uploadCsv(@PathParam("key") int datasetKey, @QueryParam("callback") URI callback, @Auth User user, @Context HttpHeaders headers, InputStream archive) throws IOException {
    assertWritable(user, datasetKey);
    return importManager.upload(datasetKey, archive, true, ResourceUtils.filenameFromHeaders(headers), contentType2Suffix(headers), user, callback);
  }

  @POST
  @Path("{key}")
  @Consumes({MoreMediaTypes.APP_XLS, MoreMediaTypes.APP_XLSX})
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public ImportRequest uploadXls(@PathParam("key") int datasetKey, @QueryParam("callback") URI callback, @Auth User user, @Context HttpHeaders headers, InputStream spreadsheet) throws IOException {
    assertWritable(user, datasetKey);
    return importManager.uploadXls(datasetKey, spreadsheet, user, callback);
  }
  
  @DELETE
  @Path("{key}")
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public void cancel(@PathParam("key") int datasetKey, @Auth User user) {
    assertWritable(user, datasetKey);
    importManager.cancel(datasetKey, user.getKey());
  }

  /**
   * The importer is not a /dataset/{key} resource, so AuthFilter.isUserInRole cannot scope the EDITOR role to the
   * dataset and @RolesAllowed(EDITOR) lets an editor of any dataset through. See gbif/informatics#85 (B2).
   */
  private static void assertWritable(User user, Integer datasetKey) {
    if (datasetKey == null || !AuthFilter.hasWriteAccess(user, datasetKey)) {
      throw new ForbiddenException("You are not authorized to import dataset " + datasetKey);
    }
  }

  public static String contentType2Suffix(HttpHeaders h) {
    if (h != null && h.getRequestHeaders() != null) {
      String ctype = Strings.nullToEmpty(h.getRequestHeaders().getFirst(HttpHeaders.CONTENT_TYPE)).toLowerCase();
      switch (ctype) {
        case MoreMediaTypes.TEXT_CSV:
        case MoreMediaTypes.TEXT_CSV_ALT1:
        case MoreMediaTypes.TEXT_CSV_ALT2:
          return "csv";
        case MoreMediaTypes.TEXT_TSV:
        case MoreMediaTypes.TEXT_TSV_ALT1:
          return "tsv";
        case MoreMediaTypes.TEXT_YAML:
        case MoreMediaTypes.APP_YAML:
          return "yaml";
        case MediaType.TEXT_PLAIN:
        case MoreMediaTypes.TEXT_WILDCARD:
          return "txt";
        case MoreMediaTypes.APP_GZIP:
          return "gzip";
        case MoreMediaTypes.APP_ZIP:
        case MediaType.APPLICATION_OCTET_STREAM:
          return "zip";
      }
      // text wildcard
      if (ctype.startsWith("text/")){
        return "txt";
      }
    }
    return null;
  }

  @POST
  @Path("{key}/github")
  @Consumes(MediaType.APPLICATION_JSON)
  public ImportRequest githubWebhook(@PathParam("key") int datasetKey, @Context HttpHeaders headers, String payload) {
    // sha256=4eed68333c53cbf583400f11eec7eb4b8f1aee19f476da4e49be833762d159d7
    String signature256 = headers.getHeaderString("X-Hub-Signature-256");
    LOG.info("Github signature256: {}", signature256 );
    LOG.info("Github webhook received: {}", payload);

    String signed = "sha256=" + ghSha256.hmacHex(payload);
    LOG.info("Github payload signed: {}", signed);

    if (signed.equals(signature256)) {
      return importManager.submit(ImportRequest.external(datasetKey, Users.IMPORTER));
    }
    throw new NotAuthorizedException("Valid github token is required to schedule import of dataset {}", datasetKey);
  }

}
