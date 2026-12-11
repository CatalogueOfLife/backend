package life.catalogue.resources;

import life.catalogue.api.model.Dataset;
import life.catalogue.api.model.User;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.DatasetType;
import life.catalogue.api.vocab.License;
import life.catalogue.common.io.UrlPolicy;
import life.catalogue.common.ws.MoreMediaTypes;
import life.catalogue.dao.DatasetDao;
import life.catalogue.importer.ImportManager;

import org.gbif.txtree.Tree;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.dropwizard.auth.Auth;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;

@Path("/validator")
@Produces(MediaType.APPLICATION_JSON)
public class ValidatorResource {

  @SuppressWarnings("unused")
  private static final Logger LOG = LoggerFactory.getLogger(ValidatorResource.class);
  private final ImportManager importManager;
  private final DatasetDao ddao;

  public ValidatorResource(ImportManager importManager, DatasetDao ddao) {
    this.importManager = importManager;
    this.ddao = ddao;
  }


  @POST
  // there are many unofficial mime types around for zip and gzip
  // these can show up via the upload component of the CLB UI if used from Windows for example, so we add them all
  @Consumes({
    MediaType.APPLICATION_OCTET_STREAM,
    MoreMediaTypes.APP_GZIP, MoreMediaTypes.APP_GZIP_ALT1, MoreMediaTypes.APP_GZIP_ALT2, MoreMediaTypes.APP_GZIP_ALT3,
    MoreMediaTypes.APP_ZIP, MoreMediaTypes.APP_ZIP_ALT1, MoreMediaTypes.APP_ZIP_ALT2, MoreMediaTypes.APP_ZIP_ALT3
  })
  public Dataset uploadArchive(@Auth User user, @QueryParam("callback") URI callback, @Context HttpHeaders headers, InputStream archive) throws IOException {
    if (archive == null) throw new IllegalArgumentException("archive required");
    return validate(user, key -> importManager.upload(key, archive, false, ResourceUtils.filenameFromHeaders(headers), null, user, callback));
  }

  /**
   * A single data file, taken like ImporterResource.uploadCsv does. Its name, e.g. NameUsage.csv, tells the importer
   * the ColDP entity, so a file sent without it is of unknown format. See CatalogueOfLife/checklistbank#1771
   */
  @POST
  @Consumes({MediaType.TEXT_PLAIN, MoreMediaTypes.TEXT_CSV, MoreMediaTypes.TEXT_TSV, MoreMediaTypes.TEXT_CSV_ALT2,
      MoreMediaTypes.TEXT_YAML, MoreMediaTypes.APP_YAML,
      MoreMediaTypes.TEXT_WILDCARD})
  public Dataset uploadCsv(@Auth User user, @QueryParam("callback") URI callback, @Context HttpHeaders headers, InputStream data) throws IOException {
    if (data == null) throw new IllegalArgumentException("data file required");
    return validate(user, key -> importManager.upload(key, data, true, ResourceUtils.filenameFromHeaders(headers), ImporterResource.contentType2Suffix(headers), user, callback));
  }

  @POST
  @Consumes({MoreMediaTypes.APP_XLS, MoreMediaTypes.APP_XLSX})
  public Dataset uploadXls(@Auth User user, @QueryParam("callback") URI callback, InputStream spreadsheet) throws IOException {
    if (spreadsheet == null) throw new IllegalArgumentException("spreadsheet required");
    return validate(user, key -> importManager.uploadXls(key, spreadsheet, user, callback));
  }

  /**
   * Uploads data into a new temporary dataset the way ImporterResource uploads it into an existing one.
   */
  @FunctionalInterface
  private interface Upload {
    void to(int datasetKey) throws IOException;
  }

  private Dataset validate(User user, Upload upload) throws IOException {
    // create new temp dataset
    Dataset d = new Dataset();
    d.setTitle("Archive Validation by " + user);
    d.setOrigin(DatasetOrigin.EXTERNAL);
    d.setPrivat(true);
    d.setType(DatasetType.OTHER);
    d.setLicense(License.CC0);
    int key = ddao.createTemp(d, user.getKey());
    // validate uploaded data
    try {
      upload.to(key);
    } catch (RuntimeException | IOException e) {
      // if the importer is offline (503) or the upload otherwise fails, remove the just created temp dataset
      // so it does not stay orphaned. https://github.com/CatalogueOfLife/backend/issues/1552
      ddao.delete(key, user.getKey());
      throw e;
    }
    return d;
  }

  @GET
  @Path("/txtree")
  public Tree.VerificationResult validateTxtTree(@QueryParam("url") URI url, @Auth User user) throws IOException, InterruptedException {
    if (url == null) throw new IllegalArgumentException("URL of text tree document required");

    // only public http(s) urls, see gbif/informatics#85 (A8)
    String content = new String(UrlPolicy.PUBLIC.get(url, UrlPolicy.DEFAULT_MAX_BYTES), StandardCharsets.UTF_8);
    return Tree.verify(new StringReader(content));
  }

  @POST
  @Path("/txtree")
  public Tree.VerificationResult validateTxtTreeDoc(String content) throws IOException {
    return Tree.verify(new StringReader(content));
  }
}
