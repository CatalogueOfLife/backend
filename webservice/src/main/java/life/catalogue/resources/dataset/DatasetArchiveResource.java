package life.catalogue.resources.dataset;

import life.catalogue.WsServerConfig;
import life.catalogue.api.exception.NotFoundException;
import life.catalogue.common.ws.MoreMediaTypes;
import life.catalogue.config.NormalizerConfig;
import life.catalogue.db.mapper.DatasetImportMapper;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.dw.jersey.FileStreamingOutput;
import life.catalogue.dw.jersey.LastModified;
import life.catalogue.dw.jersey.MoreHttpHeaders;
import life.catalogue.resources.ResourceUtils;

import java.io.File;
import java.io.IOException;
import java.util.Date;

import javax.annotation.Nullable;

import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;

import com.google.common.annotations.VisibleForTesting;

import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Request;
import jakarta.ws.rs.core.Response;

/**
 * Serves the original source archive of a dataset as it was uploaded or downloaded for an import.
 * Without an explicit attempt it is the archive of the last successful import, the one the dataset's data comes from.
 * Datasets ChecklistBank registered in GBIF use this as their GBIF data endpoint, so a broken upload never reaches GBIF.
 *
 * The archive was last modified when its import attempt finished, which If-Modified-Since requests are answered with.
 * The file's own modification time is no use: the importer sets it to the date the source server claimed.
 * An attempt that has not finished yet has no date and is always served in full: a dataset switches to its new attempt
 * before the import has been indexed and finished.
 */
@Path("/dataset/{key}/archive")
// there are many unofficial mime types around for zip
@Produces({
  MediaType.APPLICATION_OCTET_STREAM,
  MoreMediaTypes.APP_ZIP, MoreMediaTypes.APP_ZIP_ALT1, MoreMediaTypes.APP_ZIP_ALT2, MoreMediaTypes.APP_ZIP_ALT3
})
public class DatasetArchiveResource {
  private final WsServerConfig cfg;
  private final SqlSessionFactory factory;

  public DatasetArchiveResource(WsServerConfig cfg, SqlSessionFactory factory) {
    this.cfg = cfg;
    this.factory = factory;
  }

  @GET
  public Response archive(@PathParam("key") int key, @QueryParam("attempt") Integer attempt, @Context Request request) {
    final Archive archive;
    final Date lastModified;
    try (SqlSession session = factory.openSession()) {
      if (attempt == null) {
        Integer current = session.getMapper(DatasetMapper.class).lastImportAttempt(key);
        archive = currentArchive(cfg.normalizer, key, current);
      } else {
        archive = new Archive(cfg.normalizer.archive(key, attempt), attempt);
      }
      if (!archive.file().exists()) {
        String msg = attempt == null ? "Archive for dataset " + key + " not found" : "Archive for import attempt " + attempt + " of dataset " + key + " not found";
        throw new NotFoundException(key, msg);
      }
      lastModified = archive.attempt() == null ? null
        : LastModified.latest(session.getMapper(DatasetImportMapper.class).finished(key, archive.attempt()));
    }

    return LastModified.respond(request, lastModified, () -> Response.ok(new FileStreamingOutput(archive.file()))
      .type(MoreMediaTypes.APP_ZIP)
      .header(MoreHttpHeaders.CONTENT_DISPOSITION, ResourceUtils.fileAttachment("dataset-" + key + ".zip"))
    );
  }

  /**
   * An archive file and the import attempt it belongs to, null if that is unknown.
   */
  @VisibleForTesting
  record Archive(File file, @Nullable Integer attempt) {}

  /**
   * @param currentAttempt the attempt of the last successful import, i.e. dataset.attempt
   * @return the archive of the last successful import, or the latest stored archive if there is none,
   *   e.g. for a dataset whose imports all failed or whose archive is gone
   */
  @VisibleForTesting
  static Archive currentArchive(NormalizerConfig cfg, int key, @Nullable Integer currentAttempt) {
    if (currentAttempt != null) {
      File f = cfg.archive(key, currentAttempt);
      if (f.exists()) {
        return new Archive(f, currentAttempt);
      }
    }
    return new Archive(cfg.lastestArchiveSymlink(key), latestAttempt(cfg, key));
  }

  /**
   * @return the attempt the latest symlink points to, null if there is no symlink
   */
  @Nullable
  private static Integer latestAttempt(NormalizerConfig cfg, int key) {
    try {
      File target = cfg.lastestArchive(key);
      return target == null ? null : NormalizerConfig.attemptFromArchive(target);
    } catch (IOException | IllegalArgumentException e) {
      return null;
    }
  }
}
