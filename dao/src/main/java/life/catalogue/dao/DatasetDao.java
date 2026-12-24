package life.catalogue.dao;

import life.catalogue.api.event.DatasetChanged;
import life.catalogue.api.event.UserPermissionChanged;
import life.catalogue.api.exception.NotFoundException;
import life.catalogue.api.model.*;
import life.catalogue.api.search.DatasetSearchRequest;
import life.catalogue.api.util.ObjectUtils;
import life.catalogue.api.vocab.*;
import life.catalogue.common.collection.CollectionUtils;
import life.catalogue.common.io.DownloadUtil;
import life.catalogue.config.GbifConfig;
import life.catalogue.config.NormalizerConfig;
import life.catalogue.config.ReleaseConfig;
import life.catalogue.db.DatasetProcessable;
import life.catalogue.db.mapper.*;
import life.catalogue.db.type2.StringCount;
import life.catalogue.doi.service.DoiConfig;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.event.EventBroker;
import life.catalogue.img.ImageService;
import life.catalogue.img.LogoUpdateJob;
import life.catalogue.outbox.DoiAction;
import life.catalogue.outbox.Outbox;

import java.beans.PropertyDescriptor;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import javax.annotation.Nullable;

import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.hc.client5.http.classic.methods.HttpHead;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.HttpStatus;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Objects;
import com.google.common.base.Preconditions;
import com.google.common.collect.Lists;

import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotNull;

import static life.catalogue.common.text.StringUtils.removePunctWS;
import static life.catalogue.metadata.MetadataFactory.stripHtml;

/**
 * A DAO for datasets that orchestrates the needs for partitioning tables and removing dataset remains
 * in other areas, e.g. exports, import metrics, images.
 *
 * The Partitioning of CLB is dataset key based and differs between EXTERNAL datasets that live on the default partition
 * and PROJECT, RELEASE & X_RELEASE datasets that live on their own, dedicated partition.
 * When a new non external dataset is created, new tables need to be created and finally attached to the main tables.
 * Without a pre-existing constraint on the default partition to not include these dataset keys, postgres has to scan all default partiotions
 * which takes several minutes with a fully indexed checklistbank.
 *
 * To avoid this we generate dataset keys in the DAO with a predefined ratio keyProjectMod of datasets living on the dedicated vs default partitions.
 * On startup we load the current max keys from the database.
 */
public class DatasetDao extends DataEntityDao<Integer, Dataset, DatasetMapper> {
  @SuppressWarnings("unused")
  private static final Logger LOG = LoggerFactory.getLogger(DatasetDao.class);
  public static final int TEMP_KEY_START = 100_000_000;
  private final NormalizerConfig nCfg;
  private final ReleaseConfig rCfg;
  private final DoiConfig dCfg;
  private final DownloadUtil downloader;
  private final ImageService imgService;
  private final BiFunction<Integer, String, File> scratchFileFunc;
  private final DatasetImportDao diDao;
  private final DatasetExportDao exportDao;
  private final NameUsageIndexService indexService;
  private final EventBroker bus;
  private final TempIdProvider tempIds;
  private final URI gbifDatasetApi;
  private final int gbifRegistryDelay;
  private final boolean gbifBidirectional;

  /**
   * @param scratchFileFunc function to generate a scrach dir for logo updates
   */
  public DatasetDao(SqlSessionFactory factory,
                    NormalizerConfig nCfg, ReleaseConfig rCfg, GbifConfig gbifCfg, DoiConfig dCfg,
                    DownloadUtil downloader,
                    ImageService imgService,
                    DatasetImportDao diDao,
                    DatasetExportDao exportDao,
                    NameUsageIndexService indexService,
                    BiFunction<Integer, String, File> scratchFileFunc,
                    EventBroker bus,
                    Validator validator) {
    super(true, factory, Dataset.class, DatasetMapper.class, validator);
    this.nCfg = nCfg;
    this.rCfg = rCfg;
    this.dCfg = dCfg;
    this.downloader = downloader;
    this.imgService = imgService;
    this.scratchFileFunc = scratchFileFunc;
    this.diDao = diDao;
    this.exportDao = exportDao;
    this.indexService = indexService;
    this.bus = bus;
    this.tempIds = new TempIdProvider();
    this.gbifDatasetApi = URI.create(gbifCfg.api).resolve("dataset/");
    this.gbifRegistryDelay = Math.max(0, gbifCfg.registryUpdateDelay);
    this.gbifBidirectional = gbifCfg.bidirectional;
  }

  /**
   * @return true if ChecklistBank writes to the GBIF records of datasets it did not register itself, see
   *   {@link GbifConfig#bidirectional}
   */
  public boolean isGbifBidirectional() {
    return gbifBidirectional;
  }

  /**
   * Requests the upload of a dataset's EML to its GBIF record after a successful import, in the session of the import,
   * so the metadata in GBIF and ChecklistBank stay in step. A dataset registered in GBIF from ChecklistBank always gets
   * it, together with a crawl of its new archive. Any other public dataset with a GBIF key, synced from GBIF or
   * registered there by hand, only if ChecklistBank writes back to GBIF.
   *
   * @param bidirectional see {@link GbifConfig#bidirectional}
   */
  public static void gbifMetadataAfterImport(SqlSession session, int key, boolean bidirectional, int user) {
    boolean request;
    if (session.getMapper(GbifRegistrationMapper.class).exists(key)) {
      request = true;
    } else if (bidirectional) {
      Dataset d = session.getMapper(DatasetMapper.class).get(key);
      request = d != null && d.getGbifKey() != null && !d.isPrivat() && !d.hasDeletedDate();
    } else {
      request = false;
    }
    if (request) {
      Outbox.gbifMetadata(session, key, user);
    }
  }

  /**
   * For testing only!!!
   * THis is using mocks and misses real functionality, but simplifies the construction of the core dao.
   */
  @VisibleForTesting
  public DatasetDao(SqlSessionFactory factory, DownloadUtil downloader, DatasetImportDao diDao, Validator validator, EventBroker broker) {
    this(factory, new NormalizerConfig(), new ReleaseConfig(), new GbifConfig(), new DoiConfig(), downloader, ImageService.passThru(), diDao, null, NameUsageIndexService.passThru(), null, broker, validator);
  }

  public static boolean isTempKey(Integer key) {
    return key != null && key >= TEMP_KEY_START;
  }

  public DatasetSimple getSimple(Integer key) {
    try (SqlSession session = factory.openSession()) {
      return session.getMapper(mapperClass).getSimple(key);
    }
  }

  public List<DatasetSimple> listSimple(List<Integer> keys) {
    List<DatasetSimple> datasets = new ArrayList<>();
    try (SqlSession session = factory.openSession()) {
      for (int key : keys) {
        datasets.add(session.getMapper(mapperClass).getSimple(key));
      }
    }
    return datasets;
  }

  public Dataset get(UUID gbifKey) {
    try (SqlSession session = factory.openSession()) {
      var mapper = session.getMapper(mapperClass);
      return mapper.getByGBIF(gbifKey);
    }
  }

  public DatasetRelease getRelease(Integer key) {
    try (SqlSession session = factory.openSession()) {
      var mapper = session.getMapper(mapperClass);
      return mapper.getRelease(key);
    }
  }

  public DatasetWithSettings getWithSettings(UUID gbifKey) {
    try (SqlSession session = factory.openSession()) {
      var mapper = session.getMapper(mapperClass);
      return addSettings(mapper.getByGBIF(gbifKey), mapper);
    }
  }

  public DatasetWithSettings getWithSettings(Integer key) {
    try (SqlSession session = factory.openSession()) {
      var mapper = session.getMapper(mapperClass);
      return addSettings(mapper.get(key), mapper);
    }
  }

  private DatasetWithSettings addSettings(Dataset d, DatasetMapper mapper) {
    DatasetWithSettings ds = null;
    if (d != null) {
      DatasetSettings s = mapper.getSettings(d.getKey());
      ds = new DatasetWithSettings(d, s);
    }
    return ds;
  }

  public Dataset patchMetadata(DatasetWithSettings ds, Dataset update) {
    return patchMetadata(ds, update, validator);
  }

  /**
   * Updates the given dataset ds with the provided metadata update,
   * retaining managed properties like keys and settings.
   * Mandatory properties like title and license are only changed if not null.
   * @param ds
   * @param update
   */
  public static Dataset patchMetadata(DatasetWithSettings ds, Dataset update, Validator validator) {
    final Dataset d = ds.getDataset();
    final boolean merge = ds.isEnabled(Setting.MERGE_METADATA);
    if (merge) {
      LOG.info("Merge dataset metadata {}: {}", d.getKey(), d.getTitle());
    }

    Set<String> nonNullProps = Set.of("title", "alias", "license", "doi", "versionDoi");
    try {
      for (PropertyDescriptor prop : Dataset.PATCH_PROPS) {
        Object val = prop.getReadMethod().invoke(update);
        // for required property do not allow null
        if (val != null || (!merge && !nonNullProps.contains(prop.getName()))) {
          prop.getWriteMethod().invoke(d, val);
        }
      }
    } catch (IllegalAccessException | InvocationTargetException e) {
      throw new RuntimeException(e);
    }
    ObjectUtils.copyIfNotNull(update::getType, d::setType);
    // verify emails, orcids & rorid as they can break validation on insert
    d.processAllAgents(a -> a.validateAndNullify(validator));
    return d;
  }

  private void sanitize(Dataset d) {
    if (d != null) {
      if (d.getOrigin() == null) {
        throw new IllegalArgumentException("origin is required");
      }
      if (d.getType() == null) {
        d.setType(DatasetType.OTHER);
      }
      // remove null sources & agents
      if (d.getSource() != null && !d.getSource().isEmpty()) {
        try {
          d.getSource().removeIf(java.util.Objects::isNull);
          // remove null CslName entries within each citation's name lists (can come from CrossRef/CSL-JSON with null array entries)
          d.getSource().forEach(cite -> {
            removeNullCslNames(cite.getAuthor());
            removeNullCslNames(cite.getEditor());
            removeNullCslNames(cite.getContainerAuthor());
            removeNullCslNames(cite.getCollectionEditor());
          });
        } catch (UnsupportedOperationException e) {
          // tests use immutable collections sometimes - ignore
        }
        // generate a citation ID if missing
        Set<String> ids = d.getSource().stream()
                           .map(Citation::getId)
                           .filter(java.util.Objects::nonNull)
                           .collect(Collectors.toSet());
        d.getSource().forEach(cite -> {
          if (cite.getId() == null) {
            String id = buildID(cite);
            String prefix = id;
            int x = 1;
            while (ids.contains(id)) {
              id = prefix + "-" + x++;
            }
            cite.setId(id);
          }
        });
      }
      if (d.getCreator() != null) {
        d.setCreator(removeNullOrEmpty(d.getCreator()));
      }
      if (d.getEditor() != null) {
        d.setEditor(removeNullOrEmpty(d.getEditor()));
      }
      if (d.getContributor() != null) {
        d.setContributor(removeNullOrEmpty(d.getContributor()));
      }
      if (d.getDescription() != null) {
        d.setDescription(stripHtml(d.getDescription()));
      }
      if (d.getTitle() != null) {
        d.setTitle(stripHtml(d.getTitle()));
      }
      // dedupe identifiers
      if (d.getIdentifier() != null && d.getIdentifier().size() > 1) {
        d.setIdentifier(d.getIdentifier().stream().distinct().collect(Collectors.toList()));
      }
    }
  }

  /**
   * Returns a new (!) list with all nulls or empty agents removed.
   * We don't change the list in place to allow for immutable input
   */
  private static List<Agent> removeNullOrEmpty(List<Agent> c) {
    if (c == null) return null;
    return c.stream()
            .filter(a -> a != null && !a.isEmpty())
            .collect(Collectors.toList());
  }

  private static void removeNullCslNames(List<CslName> names) {
    if (names != null) {
      names.removeIf(java.util.Objects::isNull);
    }
  }

  private static String buildID(Citation c) {
    StringBuilder sb = new StringBuilder();
    if (c.getAuthor() != null && !c.getAuthor().isEmpty()) {
      sb.append(c.getAuthor().get(0).getFamily());
    }
    if (c.getIssued() != null) {
      sb.append(c.getIssued().getYear());
    }
    return sb.toString();
  }
  public ResultPage<Dataset> list(Page page) {
    return super.list(DatasetMapper.class, page);
  }

  public DatasetSettings getSettings(int key) {
    try (SqlSession session = factory.openSession()) {
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      return dm.getSettings(key);
    }
  }

  public void putSettings(int key, DatasetSettings settings, int userKey) {
    // verify templates
    try (SqlSession session = factory.openSession()) {
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      dm.updateSettings(key, settings, userKey);
      session.commit();
    }
  }

  /**
   * @param userKey optional user key so that the private datasets that user can read are included in the results
   */
  public List<Integer> searchKeys(DatasetSearchRequest req, @Nullable Integer userKey) {
    try (SqlSession session = factory.openSession()){
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      return dm.searchKeys(req, userKey);
    }
  }

  /**
   * Searches for datasets matching the given request.
   * @param simple if true, only information needed for the CLB search interface is included.
   *               i.e. no description, contributors, identifiers, sources, etc
   * @param userKey optional user key so that private datasets for that user will be included in the results.
   *                Use -42 for admins and other roles that should always see all private datasets
   */
  public ResultPage<Dataset> search(@Nullable DatasetSearchRequest nullableRequest, boolean simple, @Nullable Integer userKey, @Nullable Page page) {
    page = page == null ? new Page() : page;
    final DatasetSearchRequest req = nullableRequest == null ? new DatasetSearchRequest() : nullableRequest;
    if (req.getSortBy() == null) {
      if (!StringUtils.isBlank(req.getQ())) {
        req.setSortBy(DatasetSearchRequest.SortBy.RELEVANCE);
      } else {
        req.setSortBy(DatasetSearchRequest.SortBy.KEY);
      }
    } else if (req.getSortBy() == DatasetSearchRequest.SortBy.RELEVANCE && StringUtils.isBlank(req.getQ())) {
      req.setQ(null);
      req.setSortBy(DatasetSearchRequest.SortBy.KEY);
    }
    
    try (SqlSession session = factory.openSession()){
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      List<Dataset> result = simple ? dm.searchSimple(req, userKey, page) : dm.search(req, userKey, page);
      return new ResultPage<>(page, result, () -> dm.count(req, userKey));
    }
  }

  public static final int SUGGEST_MAX_LIMIT = 100;

  /**
   * Type ahead over all datasets the user may see: a numeric query matches the dataset key first, then alias matches
   * come before title matches and full text prefix matches, and articles rank lower.
   * @param req optional filters to apply on top, its own q is ignored and cleared
   * @param userKey optional user key so that private datasets for that user will be included in the results.
   *                Use -42 for admins and other roles that should always see all private datasets
   * @param limit maximum number of datasets to return, between 1 and {@link #SUGGEST_MAX_LIMIT}
   */
  public List<DatasetSimple> suggest(String q, @Nullable DatasetSearchRequest req, @Nullable Integer userKey, int limit) {
    if (StringUtils.isBlank(q)) {
      return List.of();
    }
    q = q.trim();
    if (req == null) {
      req = new DatasetSearchRequest();
    }
    req.setQ(null);
    Integer key = null;
    try {
      key = Integer.parseInt(q);
    } catch (NumberFormatException e) {
      // not a key
    }
    limit = Math.clamp(limit, 1, SUGGEST_MAX_LIMIT);
    try (SqlSession session = factory.openSession()) {
      return session.getMapper(DatasetMapper.class).suggestByQuery(req, q, key, prefixQuery(q), userKey, limit);
    }
  }

  /**
   * Builds a postgres tsquery that requires every word of the query as a prefix, e.g. {@code world:* & flo:*}.
   * Only letters and digits are kept, so the result never carries tsquery syntax of its own.
   * @return the tsquery or null if the query has no letters or digits
   */
  @VisibleForTesting
  public static @Nullable String prefixQuery(@Nullable String q) {
    if (q == null) return null;
    String tsq = Arrays.stream(q.split("[^\\p{L}\\p{N}]+"))
      .filter(t -> !t.isEmpty())
      .map(t -> t + ":*")
      .collect(Collectors.joining(" & "));
    return tsq.isEmpty() ? null : tsq;
  }

  public List<StringCount> suggestPublishers(String q, int limit, @Nullable Integer userKey) {
    try (SqlSession session = factory.openSession()) {
      return session.getMapper(DatasetMapper.class).suggestPublishers(q, limit, userKey);
    }
  }

  public List<Duplicate.IntKeys> listDuplicates(int minCount, @Nullable UUID publisherKey) {
    try (SqlSession session = factory.openSession()){
      return session.getMapper(DatasetMapper.class).duplicates(minCount, publisherKey);
    }
  }

  /**
   * Public external datasets whose latest import flagged at least the given share and number of its accepted genera
   * with a placement conflict. See https://github.com/CatalogueOfLife/backend/issues/1608
   *
   * @param minRatio minimum share of conflicting accepted genera, 0-1
   * @param minConflicts minimum number of conflicting accepted genera, at least 1
   */
  public ResultPage<PlacementConflicts> listPlacementConflicts(double minRatio, int minConflicts, @Nullable DatasetType type, Page page) {
    Preconditions.checkArgument(minRatio >= 0 && minRatio <= 1, "minRatio must be between 0 and 1");
    Preconditions.checkArgument(minConflicts >= 1, "minConflicts must be at least 1");
    try (SqlSession session = factory.openSession()){
      var dm = session.getMapper(DatasetMapper.class);
      var result = dm.listPlacementConflicts(minRatio, minConflicts, type, page);
      return new ResultPage<>(page, result, () -> dm.countPlacementConflicts(minRatio, minConflicts, type));
    }
  }

  /**
   * Private, non temporary projects and external datasets that have not been used in the last given number of months,
   * longest unused first. See {@link DatasetMapper#listUnused}.
   *
   * @param months number of months without use, at least 1
   * @param origin optional origins to list, by default PROJECT and EXTERNAL
   */
  public ResultPage<UnusedDataset> listUnused(int months, @Nullable Collection<DatasetOrigin> origin, Page page) {
    Preconditions.checkArgument(months >= 1, "months must be at least 1");
    final LocalDateTime cutoff = LocalDateTime.now().minusMonths(months);
    try (SqlSession session = factory.openSession()){
      var dm = session.getMapper(DatasetMapper.class);
      var result = dm.listUnused(cutoff, origin, page);
      return new ResultPage<>(page, result, () -> dm.countUnused(cutoff, origin));
    }
  }

  private static final Object[] PLACEMENT_CONFLICT_HEADERS = {"datasetKey", "title", "type", "attempt", "genera", "conflicts", "ratio"};

  /**
   * All rows of {@link #listPlacementConflicts} unpaged, with a header row first, for a CSV or TSV download.
   */
  public Stream<Object[]> streamPlacementConflicts(double minRatio, int minConflicts, @Nullable DatasetType type) {
    Preconditions.checkArgument(minRatio >= 0 && minRatio <= 1, "minRatio must be between 0 and 1");
    Preconditions.checkArgument(minConflicts >= 1, "minConflicts must be at least 1");
    List<PlacementConflicts> result;
    try (SqlSession session = factory.openSession()){
      result = session.getMapper(DatasetMapper.class).listPlacementConflicts(minRatio, minConflicts, type, null);
    }
    return Stream.concat(
      Stream.<Object[]>of(PLACEMENT_CONFLICT_HEADERS),
      result.stream().map(p -> new Object[]{p.getDatasetKey(), p.getTitle(), p.getType(), p.getAttempt(), p.getGenera(), p.getConflicts(), p.getRatio()})
    );
  }

  /**
   * Requests the deletion of the source DOIs releases minted until December 2025, d{release}-{source}.
   * Releases made since record the source dataset's own DOI instead, which must stay as long as that dataset exists.
   */
  private void postDoiDeletionForSources(SqlSession session, DatasetSourceMapper psm, int datasetKey, int user){
    psm.listReleaseSourcesSimple(datasetKey, false).stream()
      .filter(d -> d.getDoi() != null && d.getDoi().isCOL() && d.getDoi().isDatasetSource())
      .forEach(d -> Outbox.doi(session, dCfg, d.getDoi(), DoiAction.DELETE, user));
  }

  /**
   * Method to completely delete all information related to a dataset.
   * Should be used only to completely delete all releases when a project gets deleted.
   * @param key
   * @param user
   */
  private void deleteEntirely(int key, int user) {
    delete(key, user);
    // now also delete things we usually keep for published releases
    try (SqlSession session = factory.openSession(true)) {
      deleteKeptReleaseData(key, session);
    }
  }

  /**
   * Remove the data we keep for deleted, public releases
   */
  private void deleteKeptReleaseData(int key, SqlSession session) {
    session.getMapper(SectorMapper.class).deleteByDataset(key);
    session.getMapper(SectorPublisherMapper.class).deleteByDataset(key);
    session.getMapper(SectorProfileMapper.class).deleteByDataset(key);
    session.getMapper(CitationMapper.class).deleteByRelease(key);
    session.getMapper(DatasetSourceMapper.class).deleteByRelease(key);
    session.getMapper(DatasetSourceContributionMapper.class).deleteByRelease(key);
  }

  @Override
  protected void deleteBefore(Integer key, Dataset old, int user, DatasetMapper mapper, SqlSession session) {
    if (Datasets.COL == key) {
      throw new IllegalArgumentException("You cannot delete the COL project");
    }

    // old is null as we have set offerChangeHook to false - we only need it here so lets call it manually
    old = mapper.get(key);

    // avoid deletions of annual releases of COL
    if (old != null
        && old.getOrigin().isRelease()
        && java.util.Objects.equals(old.getSourceKey(), Datasets.COL)
        && !old.isPrivat()
        && Datasets.isColAnnualVersion(old.getVersion())
    ) {
      throw new IllegalArgumentException("You cannot delete public annual releases of the COL project");
    }

    DatasetSourceMapper dsm = session.getMapper(DatasetSourceMapper.class);
    if (old != null && old.getOrigin() == DatasetOrigin.PROJECT) {
      // This is a recursive project delete.
      var releases = mapper.listReleasesQuick(key, true, true);
      LOG.warn("Deleting project {} with all its {} releases and source information!", key, releases.size());

      // Simplify the DOI updates by deleting ALL DOIs for ALL releases and ALL sources at the beginning
      LOG.warn("Request deletion of all DOIs from project {}", key);
      postDoiDeletionForSources(session, dsm, key, user);
      for (var d : releases) {
        postDoiDeletionForSources(session, dsm, d.getKey(), user);
      }
      // Each release is deleted in a session of its own that writes outbox commands too.
      // Uncommitted, our requests could make it wait forever for this session, which waits for it.
      session.commit();
      // cascade to releases first before we remove the mother project dataset
      for (var d : releases) {
        LOG.info("Deleting release {} of project {}", d.getKey(), key);
        deleteEntirely(d.getKey(), user);
      }
    } else if (old != null) {
      LOG.info("Delete {} dataset {}: {}", old.getOrigin(), key, old.getTitle());
    } else {
      LOG.info("Delete dataset {}", key);
    }

    // remove source citations
    var cm = session.getMapper(CitationMapper.class);
    cm.delete(key);
    // remove decisions, estimates, dataset patches, archived usages, name matches,
    // but NOT sectors, sector_publisher or sector_profile which we want to keep for public release
    for (Class<DatasetProcessable<?>> mClass : new Class[]{
      DecisionMapper.class, EstimateMapper.class, DatasetPatchMapper.class, ArchivedNameUsageMapper.class, NameMatchMapper.class
    }) {
      LOG.info("Delete {}s for dataset {}", mClass.getSimpleName().substring(0, mClass.getSimpleName().length() - 6), key);
      session.getMapper(mClass).deleteByDataset(key);
      session.commit();
    }
    // The DOIs of the sources are left alone: a source dataset's own DOI does not depend on the release,
    // and the source DOIs releases minted until December 2025 are not maintained any longer, see DoiHandler.
    // remove dataset archive & its citations
    LOG.info("Delete dataset archive for dataset {}", key);
    session.getMapper(DatasetArchiveMapper.class).deleteByDataset(key);
    cm.deleteArchive(key);
    // remove import & sync history - we keep them with projects, so deleting a single release will not have any impact on them
    LOG.info("Delete sector sync history for dataset {}", key);
    session.getMapper(SectorImportMapper.class).deleteByDataset(key);
    LOG.info("Delete dataset import history for dataset {}", key);
    session.getMapper(DatasetImportMapper.class).deleteByDataset(key);
    // delete all partitioned data
    deleteData(key, session);
    session.commit();
    // now also remove sectors, unless it was a published release.
    // We want to keep the sector, sector_publisher and sector_profile entries for deleted, public release !!!
    if (old == null || old.isPrivat() || old.getOrigin() == DatasetOrigin.PROJECT) {
      session.getMapper(SectorMapper.class).deleteByDataset(key);
      session.getMapper(SectorPublisherMapper.class).deleteByDataset(key);
      session.getMapper(SectorProfileMapper.class).deleteByDataset(key);
    }
    // now also clear filesystem - again release metrics are stored with the project so this is safe
    diDao.removeMetrics(key);
    FileUtils.deleteQuietly(nCfg.scratchDir(key));
    FileUtils.deleteQuietly(nCfg.archiveDir(key));
    FileUtils.deleteQuietly(rCfg.reportDir(key));
    // remove stored logos
    imgService.delete(key);
    // remove exports & project sources if dataset was private
    if (old != null && old.isPrivat()) {
      // project source dataset archives & its citations
      LOG.info("Delete archived sources for private dataset {}", key);
      dsm.deleteByRelease(key);
      session.getMapper(DatasetSourceContributionMapper.class).deleteByRelease(key);
      cm.deleteByRelease(key);
      // exports
      if (exportDao == null) {
        LOG.warn("No export dao configured. Cannot delete exports for private dataset {}", key);
      } else {
        LOG.info("Delete exports for private dataset {}", key);
        exportDao.deleteByDataset(key, user);
      }
      // remove file metrics for private releases
      if (old.getOrigin().isRelease() && old.getAttempt() != null) {
        var projKey = old.getSourceKey();
        var attempt = old.getAttempt();
        LOG.info("Delete name & tree files for release attempt {} of project {}", attempt, projKey);
        diDao.getFileMetricsDao().deleteAttempt(projKey, attempt);
      }
    }
  }

  /**
   * Deletes all data from partitioned tables, clears the usage counter and removed sequences if existing.
   *
   * Every foreign key into a partitioned table comes from another partitioned table of the same dataset,
   * so deleting a dataset from all of them cannot leave a dangling reference and their per row checks are skipped
   * if the session may. They are not only redundant but can be fatal: once a child is deleted, its dead rows make the
   * planner pick any index leading with dataset_key for the check of the parent, which then walks all of them for
   * every parent row. Deleting the references of WFO took 44h that way, the verbatim records of Wikidata 2 weeks.
   * Skipping triggers also skips the usage counter trigger, which has nothing to update since the counter is gone.
   */
  public void deleteData(int key, SqlSession session) {
    var dpm = session.getMapper(DatasetPartitionMapper.class);
    // delete usage counter record
    dpm.deleteUsageCounter(key);
    // delete data from partitions
    LOG.info("Delete partitioned data for dataset {}", key);
    final boolean skipChecks = dpm.canSkipTriggers();
    if (skipChecks) {
      dpm.skipTriggers();
    } else {
      LOG.warn("Delete dataset {} with foreign key checks, grant SET ON PARAMETER session_replication_role to skip them", key);
    }
    try {
      Lists.reverse(DatasetPartitionMapper.PARTITIONED_TABLES).forEach(t -> dpm.deleteData(t, key));
    } finally {
      if (skipChecks) {
        try {
          dpm.restoreTriggers();
        } catch (RuntimeException e) {
          // an aborted transaction rejects the reset, but its rollback reverts the setting anyway
          LOG.error("Failed to restore session_replication_role after deleting dataset {}", key, e);
        }
      }
    }
    DatasetPartitionMapper.IDMAP_TABLES.forEach(t -> dpm.dropTable(t, key));
    // drop id sequences
    dpm.deleteSequences(key);
  }

  @Override
  protected boolean deleteAfter(Integer key, Dataset old, int user, DatasetMapper mapper, SqlSession session) {
    // deletion event to post later
    var delEvent = DatasetChanged.deleted(old, user);
    // remember all ACL users in the deletion event so we can properly invalidate user caches
    UserMapper um = session.getMapper(UserMapper.class);
    for (var u : um.datasetEditors(key)) {
      delEvent.usernamesToInvalidate.add(u.getUsername());
    }
    for (var u : um.datasetReviewer(key)) {
      delEvent.usernamesToInvalidate.add(u.getUsername());
    }
    // track who did the deletion in modified_by and remove all access rights
    mapper.clearACL(key, user);

    // physically delete dataset if its temporary
    if (key >= TEMP_KEY_START) {
      LOG.info("Physically delete temporary dataset {}", key);
      deleteKeptReleaseData(key, session);
      mapper.deletePhysically(key);
    }
    // the DOI is removed or hidden at DataCite by the outbox, committed with the deletion
    if (old.getDoi() != null) {
      Outbox.doi(session, dCfg, old.getDoi(), DoiAction.DELETE, user);
    }
    // a dataset registered in GBIF from ChecklistBank is deleted in GBIF too, its registration still holds the GBIF key
    if (session.getMapper(GbifRegistrationMapper.class).exists(key)) {
      Outbox.gbifRegistry(session, key, 0, user);
    }
    session.commit();
    session.close();

    // clear search index asynchroneously
    CompletableFuture.supplyAsync(() -> indexService.deleteDataset(key))
      .exceptionally(e -> {
        LOG.error("Failed to delete ES docs for dataset {}", key, e.getCause());
        return 0;
      });
    // notify event bus
    bus.publish(delEvent);
    return false;
  }

  @Override
  public Integer create(Dataset obj, int user) {
    // apply some defaults for required fields
    sanitize(obj);
    // move DOI to identifiers to make space for the CLB generated DOI in createAfter (it needs the new datasetKey)
    if (obj.getDoi() != null) {
      obj.addIdentifier(obj.getDoi());
      obj.setDoi(null);
    }
    return super.create(obj, user);
  }

  public Integer create(DatasetWithSettings obj, int user) {
    return create(obj.getDataset(), obj.getSettings(), user);
  }

  public Integer create(Dataset d, DatasetSettings settings, int user) {
    var key = create(d, user);
    if (settings != null) {
      try (SqlSession session = factory.openSession(true)) {
        var dm = session.getMapper(mapperClass);
        dm.updateSettings(key, settings, user);
      }
    }
    return key;
  }

  /**
   * Create a temporary dataset which will be fully deleted and does not use the id sequence of postgresql for its key.
   * Instead we assign a free key in the higher range manually.
   */
  public Integer createTemp(Dataset d, int user) {
    d.applyUser(user);
    d.setKey(tempIds.newKey());

    String creatorName = null;
    try (SqlSession session = factory.openSession(true)) {
      var dm = session.getMapper(mapperClass);
      dm.createWithID(d);
      // createWithID grants the human creator editor access through the acl_editor column (see the aclEditor SQL fragment).
      // Resolve their username while the session is open so we can invalidate their cached auth User below.
      if (d.getSourceKey() == null && !Users.isBot(user)) {
        User u = session.getMapper(UserMapper.class).get(user);
        if (u != null) {
          creatorName = u.getUsername();
        }
      }
    }
    // Unlike the regular create() path, temp datasets publish no DatasetChanged event, so AuthBundle never patches the
    // creator's cached User.editor set to include this dataset. Without this the creator gets a 403 on their own private
    // temp dataset until the 60min password cache expires and forces a fresh DB reload. Invalidate their auth cache
    // explicitly so the acl_editor grant is picked up on the very next request.
    if (creatorName != null) {
      bus.publish(new UserPermissionChanged(creatorName));
    }
    return d.getKey();
  }
  @Override
  protected boolean createAfter(Dataset obj, int user, DatasetMapper mapper, SqlSession session) {
    // assign a new concept DOI
    obj.setDoi(dCfg.datasetDOI(obj.getKey()));
    // update alias for ARTICLE datasets: https://github.com/CatalogueOfLife/backend/issues/1421
    if (obj.getAlias() == null && obj.getType() == DatasetType.ARTICLE) {
      obj.setAlias(articleAlias(obj));
    }
    // update
    mapper.update(obj);

    // persist source citations
    if (obj.getSource() != null) {
      var cm = session.getMapper(CitationMapper.class);
      for (var c : obj.getSource()) {
        cm.create(obj.getKey(), c);
      }
    }

    // sequences for mutable projects - releases and external datasets do not need persistent sequences. Imports generate them on the fly temporarily
    if (obj.getOrigin() == DatasetOrigin.PROJECT) {
      session.getMapper(DatasetPartitionMapper.class).createSequences(obj.getKey());
    }
    // the DOI is registered at DataCite by the outbox, committed with the new DOI
    Outbox.doi(session, dCfg, obj.getDoi(), DoiAction.CREATE, user);
    session.commit();
    session.close();
    // other non pg stuff
    pullLogo(obj, null, user);
    bus.publish(DatasetChanged.created(obj, user));
    return false;
  }

  public void update(DatasetWithSettings obj, int user) {
    super.update(obj.getDataset(), user);
    putSettings(obj.getKey(), obj.getSettings(), user);
  }

  /**
   * @param old never null as updateHook is enabled!
   */
  @Override
  protected void updateBefore(Dataset obj, @NotNull Dataset old, int user, DatasetMapper mapper, SqlSession session) {
    // changing a private to a public release is only allowed if there is no newer public release already!
    if (obj.getSourceKey() != null && obj.getOrigin().isRelease()
        && old.isPrivat() // was private before
        && !obj.isPrivat() // but now is public
    ) {
      var lr = mapper.latestRelease(obj.getSourceKey(), true, obj.getOrigin());
      // we make use of the fact that datasetKeys are sequential numbers
      if (lr != null && lr > obj.getKey()) {
        throw new IllegalArgumentException("A newer public release already exists. You cannot turn this private release public");
      }
    }
    // copy all required fields which are not patch fields from old copy if missing
    ObjectUtils.setIfNull(obj.getType(), obj::setType, old.getType());
    ObjectUtils.setIfNull(obj.getTitle(), obj::setTitle, old.getTitle());
    ObjectUtils.setIfNull(obj.getLicense(), obj::setLicense, old.getLicense());
    ObjectUtils.setIfNull(obj.getOrigin(), obj::setOrigin, old.getOrigin());
    if (!java.util.Objects.equals(obj.getOrigin(), old.getOrigin())) {
      throw new IllegalArgumentException("origin is immutable and must remain " + old.getOrigin());
    }
    final boolean gbifRegistered = session.getMapper(GbifRegistrationMapper.class).exists(obj.getKey());
    if (gbifRegistered) {
      guardGbifRegistration(obj, old);
    }
    // update alias for ARTICLE datasets when none existed: https://github.com/CatalogueOfLife/backend/issues/1421
    if (obj.getAlias() == null && obj.getType() == DatasetType.ARTICLE) {
      obj.setAlias(articleAlias(obj));
    }
    sanitize(obj);
    // A release appends the source authors to the project creators, but only the project's own creators should be
    // container authors of its sources. So the max container authors follow the number of project creators -
    // unless the setting was changed manually, i.e. it differs from the old creator count, which then sticks.
    if (obj.getOrigin() == DatasetOrigin.PROJECT && CollectionUtils.size(obj.getCreator()) != CollectionUtils.size(old.getCreator())) {
      var ds = getSettings(obj.getKey());
      Integer max = ds.getInt(Setting.SOURCE_MAX_CONTAINER_AUTHORS);
      if (max == null || max == CollectionUtils.size(old.getCreator())) {
        ds.put(Setting.SOURCE_MAX_CONTAINER_AUTHORS, CollectionUtils.size(obj.getCreator()));
        putSettings(obj.getKey(), ds, user);
      }
    }
    super.updateBefore(obj, old, user, mapper, session);
    // everything below is written in the transaction of the update, so it happens exactly once and only if it commits
    enqueueUpdateCommands(obj, old, user, session);
    if (gbifRegistered) {
      // GBIF reads the metadata from our EML endpoint when it crawls the dataset
      Outbox.gbifRegistry(session, obj.getKey(), gbifRegistryDelay, user);
    }
    if (!java.util.Objects.equals(old.getGbifPublisherKey(), obj.getGbifPublisherKey())) {
      addChangedPublisherToProjects(obj, old.getGbifPublisherKey(), obj.getGbifPublisherKey(), user, session);
    }
  }

  /**
   * A dataset ChecklistBank registered in GBIF must stay public and openly licensed as GBIF requires,
   * and its GBIF key and organisation are only changed through {@link #updateGbif}.
   */
  private static void guardGbifRegistration(Dataset obj, Dataset old) {
    if (obj.isPrivat()) {
      throw new IllegalArgumentException("Dataset " + obj.getKey() + " is registered in GBIF and cannot be made private."
        + " Note that a dataset is private unless it says otherwise.");
    }
    if (obj.getLicense() == null || !obj.getLicense().isCreativeCommons()) {
      throw new IllegalArgumentException("Dataset " + obj.getKey() + " is registered in GBIF and requires one of the licenses "
        + License.CC0 + ", " + License.CC_BY + " or " + License.CC_BY_NC);
    }
    obj.setGbifKey(old.getGbifKey());
    obj.setGbifPublisherKey(old.getGbifPublisherKey());
  }

  /**
   * Changes the GBIF registration of a dataset ChecklistBank registers in GBIF itself, together with the dataset's GBIF
   * key and organisation, and requests the GBIF registry update through the outbox, all in one transaction.
   * Use it to record a new registration, to move a registered dataset to another organisation and to deregister it.
   *
   * @param registration the new registration, null to keep or remove the existing one depending on gbifKey
   * @param gbifKey the dataset's GBIF key, null to deregister it
   * @param publisherKey the GBIF publishing organisation, null to deregister it
   * @throws NotFoundException if the dataset does not exist
   * @throws IllegalArgumentException if a dataset that is not registered is to be changed or deregistered
   */
  public void updateGbif(int key, @Nullable GbifRegistration registration, @Nullable UUID gbifKey, @Nullable UUID publisherKey, int user) {
    Dataset old;
    Dataset changed;
    try (SqlSession session = factory.openSession(false)) {
      var dm = session.getMapper(DatasetMapper.class);
      var rm = session.getMapper(GbifRegistrationMapper.class);
      old = dm.get(key);
      if (old == null) {
        throw NotFoundException.notFound(Dataset.class, key);
      }
      if (registration != null) {
        rm.create(registration);
        Outbox.gbifMetadata(session, key, user);
      } else {
        // never touch the GBIF keys of a dataset the GBIF registry sync owns
        var existing = rm.get(key);
        if (existing == null) {
          throw new IllegalArgumentException("Dataset " + key + " is not registered in GBIF from ChecklistBank");
        }
        if (gbifKey == null) {
          rm.delete(key);
          Outbox.gbifDeregister(session, key, existing.getGbifKey(), user);
        } else {
          Outbox.gbifRegistry(session, key, 0, user);
        }
      }
      dm.updateGbif(key, gbifKey, publisherKey, user);
      changed = dm.get(key);
      session.commit();
    }
    bus.publish(DatasetChanged.changed(changed, old, user));
  }

  /**
   * Requests the outbox commands that follow a dataset update.
   * The DOI is never changed by an update, so the persisted one of the old version is the one to update.
   */
  private void enqueueUpdateCommands(Dataset obj, Dataset old, int user, SqlSession session) {
    final boolean madePublic = old.isPrivat() && !obj.isPrivat();
    if (old.getDoi() != null) {
      Outbox.doi(session, dCfg, old.getDoi(), DoiAction.UPDATE, user);
      if (madePublic) {
        Outbox.doi(session, dCfg, old.getDoi(), DoiAction.PUBLISH, user);
      }
    }
    if (madePublic && obj.getOrigin().isRelease()) {
      Outbox.releasePublished(session, obj.getKey(), user);
    }
  }

  /**
   * If the GBIF publisher of a dataset changed, every project that lists the former publisher as a sector publisher
   * and has merge sectors from this dataset gets the new publisher added too.
   * See https://github.com/CatalogueOfLife/backend/issues/1423
   */
  private static void addChangedPublisherToProjects(Dataset d, @Nullable UUID oldPublisher, @Nullable UUID newPublisher,
                                                    int user, SqlSession session) {
    if (oldPublisher == null || newPublisher == null) return;
    LOG.info("Publisher of dataset {} has changed from {} to {}", d.getKey(), oldPublisher, newPublisher);
    var dm = session.getMapper(DatasetMapper.class);
    var pm = session.getMapper(SectorPublisherMapper.class);
    var sm = session.getMapper(SectorMapper.class);
    for (var pkey : dm.listProjectKeys()) {
      var curr = pm.listAllKeys(pkey);
      if (curr.contains(oldPublisher) && !curr.contains(newPublisher)
          && !sm.listByDataset(pkey, d.getKey(), Sector.Mode.MERGE).isEmpty()) {
        LOG.warn("Project {} has merge sectors from dataset {} of publisher {}, which changed to {}. Add the new publisher to the project",
          pkey, d.getKey(), oldPublisher, newPublisher);
        var p = new SectorPublisher();
        p.setDatasetKey(pkey);
        p.setId(newPublisher);
        //TODO: query GBIF API
        p.setTitle("New publisher " + newPublisher);
        p.setAlias(newPublisher.toString().substring(0, 8));
        p.applyUser(user);
        pm.create(p);
      }
    }
  }

  static String articleAlias(Dataset d) {
    StringBuilder sb = new StringBuilder();
    if (d.getSource() != null && d.getSource().size() == 1 &&
      d.getSource().get(0).getAuthor() != null && !d.getSource().get(0).getAuthor().isEmpty() && !StringUtils.isBlank(d.getSource().get(0).getAuthor().get(0).getFamily())) {
      var src = d.getSource().get(0);
      var author = src.getAuthor().get(0);
      if (!StringUtils.isBlank(author.getNonDroppingParticle())) {
        sb.append((author.getNonDroppingParticle()));
      }
      sb.append(author.getFamily());
      if (src.getIssued() != null) {
        sb.append(src.getIssued().getYear());
      }

    } else if (d.getCreator() != null && !d.getCreator().isEmpty()) {
      var author = d.getCreator().get(0);
      var name = ObjectUtils.coalesce(author.getFamily(), author.getOrganisation(), author.getName());
      if (!StringUtils.isBlank(name)) {
        sb.append(name);
      }
      if (d.getIssued() != null) {
        sb.append(d.getIssued().getYear());
      }
    }
    return sb.length() > 2 ? removePunctWS(sb.toString()) : null;
  }

  @Override
  protected boolean updateAfter(Dataset obj, Dataset old, int user, DatasetMapper mapper, SqlSession session, boolean keepSessionOpen) {
    // persist source citations if they changed
    if (!java.util.Objects.equals(old.getSource(), obj.getSource())) {
      var cm = session.getMapper(CitationMapper.class);
      // erase and recreate
      cm.delete(obj.getKey());
      if (obj.getSource() != null) {
        for (var c : obj.getSource()) {
          cm.create(obj.getKey(), c);
        }
      }
    }
    session.commit();
    session.close();
    // other non pg stuff
    pullLogo(obj, old, user);
    bus.publish(DatasetChanged.changed(obj, old, user));
    return false;
  }

  private void pullLogo(Dataset d, Dataset old, int user) {
    if (old == null || !Objects.equal(d.getLogo(), old.getLogo())) {
      LogoUpdateJob.updateDatasetAsync(d, factory, downloader, scratchFileFunc, imgService, user);
    }
  }

  public Dataset copy(int datasetKey, int userKey, Consumer<Dataset> modifier){
    Dataset copy;

    try (SqlSession session = factory.openSession(true)) {
      DatasetMapper dm = session.getMapper(DatasetMapper.class);

      copy = dm.get(datasetKey);
      // create new dataset based on current metadata
      copy.setSourceKey(datasetKey);
      copy.setGbifKey(null);
      copy.setGbifPublisherKey(null);
      copy.setModifiedBy(userKey);
      copy.setCreatedBy(userKey);

      if (modifier != null) {
        modifier.accept(copy);
      }
      copy.setKey(null); // make sure we have no key so we create
    }

    create(copy, userKey);

    // copy logo files
    try {
      imgService.copyDatasetLogo(datasetKey, copy.getKey());
    } catch (IOException e) {
      LOG.error("Failed to copy logos from dataset {} to dataset {}", datasetKey, copy.getKey(), e);
    }

    return copy;
  }

  public NameUsageIndexService getIndexService() {
    return indexService;
  }

  /**
   * Reads a specific copy by its attempt from the dataset metadata archive.
   */
  public Dataset getArchive(Integer key, Integer attempt) {
    try (SqlSession session = factory.openSession()){
      DatasetArchiveMapper dam = session.getMapper(DatasetArchiveMapper.class);
      return dam.get(key, attempt);
    }
  }

  /**
   * Convenience method to publish a dataset.
   * Internally this loads the dataset instance, changes its private value and calls an update which does trigger the publication procedures.
   * @return true if the private flag has changed and the dataset was published
   */
  public boolean publish(int key, User user) {
    var d = getNotDeleted(key);
    if (d.isPrivat()) {
      d.setPrivat(false);
      // the update publishes the DOI and, for a release, triggers the publishing of the release
      update(d, user.getKey());
      return true;
    }
    return false;
  }

  /**
   * Convenience method to make a dataset private again. Note this does not revert the already published DOI(s)!
   * Internally this loads the dataset instance, changes its private value and calls an update which does trigger the publication procedures.
   * @return true if the private flag has changed and the dataset was unpublished
   */
  public boolean unpublish(int key, User user) {
    var d = getNotDeleted(key);
    if (!d.isPrivat()) {
      d.setPrivat(true);
      update(d, user.getKey());
      return true;
    }
    return false;
  }

  private Dataset getNotDeleted(int key) {
    try (SqlSession session = factory.openSession(true)){
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      var d = dm.get(key);
      if (d == null || d.hasDeletedDate()) {
        throw NotFoundException.notFound(Dataset.class, key);
      }
      return d;
    }
  }

  public int deleteTempDatasets(@Nullable LocalDateTime expiryDate) {
    List<Integer> toDelete;
    LOG.info("Looking for temporary datasets to be removed and created before {}", expiryDate);
    try (SqlSession session = factory.openSession(true)) {
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      toDelete = dm.keysAbove(TEMP_KEY_START, expiryDate);
    }
    LOG.info("Deleting {} expired temporary datasets...", toDelete.size());
    for (var key : toDelete) {
      delete(key, Users.IMPORTER);
    }
    LOG.info("Deleted {} expired temporary datasets", toDelete.size());
    return toDelete.size();
  }

  public Stream<Object[]> listDeletedInGBIF() {
    List<DatasetGBIF> ds;
    try (SqlSession session = factory.openSession(true)) {
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      ds = dm.listGBIF();
    }
    return ds.stream()
      .filter(d -> deletedInGBIF(d))
      .map(this::map2Rows);
  }

  private Object[] map2Rows(DatasetGBIF d) {
    return new Object[]{d.getKey(), d.getGbifKey(), d.getGbifPublisherKey(), d.getAlias(), d.getTitle()};
  }

  private boolean deletedInGBIF(DatasetGBIF d) {
    // skip all plazi datasets as there are far too many
    // Plazi also registers first with CLB, so it is more difficult to evaluate if a dataset was truely deleted in GBIF
    if (java.util.Objects.equals(d.getGbifPublisherKey(), Publishers.PLAZI)) {
      return false;
    }
    try {
      var req = new HttpHead(gbifDatasetApi.resolve(d.getGbifKey().toString()));
      int code = downloader.getClient().execute(req, HttpResponse::getCode);
      if (code != 200) {
        LOG.info("GBIF Dataset {} with non OK API response: {}", d.getGbifKey(), code);
      }
      return code == HttpStatus.SC_NOT_FOUND;

    } catch (IOException e) {
      LOG.warn("Unable to lookup GBIF dataset {}", d, e);
      // we rather report this dataset as existing to not remove sth because of API outages
      throw new RuntimeException("Unable to lookup GBIF dataset " + d, e);
    }
  }


  private class TempIdProvider {
    private static final int fetchSize = 100;
    private final IntSet keys = new IntOpenHashSet();

    private void loadKeys() {
      LOG.info("Fetching {} unused temporary dataset keys...", fetchSize);
      IntSet used = new IntOpenHashSet();
      try (SqlSession session = factory.openSession(true)) {
        DatasetMapper dm = session.getMapper(DatasetMapper.class);
        for (var k : dm.keysAbove(TEMP_KEY_START, null)) {
          used.add(k);
        }
      }
      int idx = TEMP_KEY_START;
      while (keys.size() < fetchSize) {
        if (!used.contains(idx)) {
          keys.add(idx);
        }
        idx++;
      }
    }

    private synchronized int newKey() {
      if (keys.isEmpty()) {
        loadKeys();
      }
      int k = keys.intIterator().nextInt();
      keys.remove(k);
      return k;
    }
  }
}
