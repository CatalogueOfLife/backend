package life.catalogue.release;

import life.catalogue.api.model.Dataset;
import life.catalogue.api.model.ExportRequest;
import life.catalogue.api.vocab.DataFormat;
import life.catalogue.api.vocab.DatasetOrigin;
import life.catalogue.api.vocab.ImportState;
import life.catalogue.api.vocab.Setting;
import life.catalogue.cache.VarnishUtils;
import life.catalogue.common.date.DateUtils;
import life.catalogue.common.date.FuzzyDate;
import life.catalogue.common.io.HttpUtils;
import life.catalogue.common.text.CitationUtils;
import life.catalogue.common.util.LoggingUtils;
import life.catalogue.common.util.YamlUtils;
import life.catalogue.concurrent.DatasetBlockedException;
import life.catalogue.concurrent.DatasetLock;
import life.catalogue.config.ReleaseAction;
import life.catalogue.config.ReleaseConfig;
import life.catalogue.dao.*;
import life.catalogue.db.mapper.CitationMapper;
import life.catalogue.db.mapper.DatasetMapper;
import life.catalogue.db.mapper.DatasetSourceContributionMapper;
import life.catalogue.db.mapper.DatasetSourceMapper;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.VerbatimSourceMapper;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.exporter.ExportManager;
import life.catalogue.img.ImageService;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URI;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.commons.io.FileUtils;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

import jakarta.validation.Validator;
import jakarta.ws.rs.core.UriBuilder;

import static life.catalogue.api.util.ObjectUtils.coalesce;
import static life.catalogue.api.util.ObjectUtils.firstNonEmptyList;

public class ProjectRelease extends AbstractProjectCopy {
  private static final Logger LOG = LoggerFactory.getLogger(ProjectRelease.class);
  // the new release dataset has no alias yet, so we use the project's
  private static final String DEFAULT_ALIAS_TEMPLATE = "{proj.aliasOrTitle}-{date}";
  private static final String DEFAULT_VERSION_TEMPLATE = "{date}";

  protected final ReleaseConfig cfg;
  protected final URI apiURI;
  protected final URI clbURI;
  protected final ReferenceDao rDao;
  protected final NameDao nDao;
  protected final SectorDao sDao;
  protected final VerbatimDao vDao;
  private final UriBuilder datasetApiBuilder;
  private final URI portalURI;
  private final CloseableHttpClient client;
  private final ImageService imageService;
  protected Integer prevReleaseKey; // of same origin!
  protected ProjectReleaseConfig prCfg;
  private IdProvider idProvider;

  ProjectRelease(SqlSessionFactory factory, NameUsageIndexService indexService, ImageService imageService,
                 DatasetImportDao diDao, DatasetDao dDao, ReferenceDao rDao, NameDao nDao, SectorDao sDao,
                 int datasetKey, int userKey, ReleaseConfig cfg, URI apiURI, URI clbURI,
                 CloseableHttpClient client, Validator validator) {
    this("releasing", factory, indexService, imageService, diDao, dDao, rDao, nDao, sDao, datasetKey, userKey,
      cfg, apiURI, clbURI, client, validator);
  }

  ProjectRelease(String action, SqlSessionFactory factory, NameUsageIndexService indexService, ImageService imageService,
                 DatasetImportDao diDao, DatasetDao dDao, ReferenceDao rDao, NameDao nDao, SectorDao sDao,
                 int baseReleaseOrProjectKey, int userKey, ReleaseConfig cfg, URI apiURI, URI clbURI,
                 CloseableHttpClient client, Validator validator) {
    // this loads and validates already the project release config
    super(action, factory, diDao, dDao, indexService, validator, userKey, baseReleaseOrProjectKey, true, cfg.deleteOnError);
    this.cfg = cfg;
    this.apiURI = apiURI;
    this.clbURI = clbURI;
    this.imageService = imageService;
    this.rDao = rDao;
    this.nDao = nDao;
    this.sDao = sDao;
    // this also bans the candidate C version of it...
    String latestRelease = String.format("L%sR", getClass().equals(XRelease.class) ? "X" : "");
    this.datasetApiBuilder = apiURI == null ? null : UriBuilder.fromUri(apiURI).path("dataset/{key}"+latestRelease);
    this.portalURI = apiURI == null ? null : UriBuilder.fromUri(apiURI).path("portal").build();
    this.client = client;
    this.vDao = new VerbatimDao(factory);
  }

  @Override
  void initJob() throws Exception {
    super.initJob();
    assertReleasesArchived();
    // point to release in CLB - this requires the datasetKey to exist already
    newDataset.setUrl(UriBuilder.fromUri(clbURI)
      .path("dataset")
      .path(newDataset.getKey().toString())
      .build());
    dDao.update(newDataset, user);
  }

  /**
   * A release started right after another one of the project was published waits for its archiving instead of failing
   * on it in assertReleasesArchived(): the PublishReleaseJob holds a lock on the release from its submission until it is
   * archived, and the executor parks this job, holding no worker, until that lock is released.
   * It runs before this job locks or creates anything, as a blocked run gets no onFinish to clean up.
   */
  @Override
  protected void beforeLock() {
    for (int key : new NameUsageArchiver(factory).unarchivedReleases(projectKey)) {
      var holders = DatasetLock.holders(key);
      if (!holders.isEmpty()) {
        LOG.info("Wait for published release {} of project {} to be archived by job {}", key, projectKey, holders);
        setStep("waiting for release " + key + " to be archived");
        throw new DatasetBlockedException(holders.iterator().next(), key);
      }
    }
  }

  /**
   * Every public release of the project has to be in the name usage archive before ids are mapped: the id sequence starts
   * above the highest archived id, so the ids only an unarchived release carries could be issued again to other names.
   * Publishing archives a release, and beforeLock() waits while that happens; this catches the ones whose archiving
   * failed or never happened. It runs once the release dataset and its import metrics exist, which the error handling
   * of a failed job expects.
   */
  private void assertReleasesArchived() {
    var missing = new NameUsageArchiver(factory).unarchivedReleases(projectKey);
    if (!missing.isEmpty()) {
      throw new IllegalStateException(String.format("Public releases %s of project %s are missing from the name usage archive, "
          + "so their identifiers could be issued again. No job is archiving them, archive them first with "
          + "POST /admin/archive/refresh?projectKey=%s",
        missing, projectKey, projectKey));
    }
  }

  @Override
  protected void loadConfigs() {
    prCfg = loadConfig(ProjectReleaseConfig.class, settings.getURI(Setting.RELEASE_CONFIG), true);
    verifyConfigTemplates();
  }

  @VisibleForTesting
  public void setPrCfg(ProjectReleaseConfig prCfg) {
    this.prCfg = prCfg;
  }

  /**
   * Verifies settings values, in particular the freemarker citation templates
   */
  protected void verifyConfigTemplates() throws IllegalArgumentException {
    Dataset d = new Dataset();
    d.setKey(1);
    d.setAlias("alias");
    d.setTitle("title");
    d.setOrigin(DatasetOrigin.PROJECT);
    d.setIssued(FuzzyDate.now());
    d.setLogo(URI.create("https://gbif.org"));
    d.setUrl(d.getLogo());
    d.setCreated(LocalDateTime.now());
    d.setModified(LocalDateTime.now());
    d.setImported(LocalDateTime.now());

    var dw = metadataTemplateData(new CitationUtils.ReleaseWrapper(d,d,d));

    // verify all templates and throw early otherwise
    verifyTemplate("alias", prCfg.metadata.alias, dw);
    verifyTemplate("title", prCfg.metadata.title, dw);
    verifyTemplate("version", prCfg.metadata.version, dw);
    verifyTemplate("description", prCfg.metadata.description, dw);
  }

  /**
   * Override to allow more complex data wrappers in subclasses to be used in metadata templates
   * @param data template data as created from the regular ProjectRelease
   * @return the same or new instance to be used in generating metadata
   */
  protected CitationUtils.ReleaseWrapper metadataTemplateData(CitationUtils.ReleaseWrapper data) {
    return data;
  }

  private void verifyTemplate(String field, String template, CitationUtils.ReleaseWrapper d) throws IllegalArgumentException {
    if (template != null) {
      try {
        CitationUtils.fromTemplate(d, template);
      } catch (RuntimeException e) {
        throw new IllegalArgumentException("Bad template for " + field + ": " + e.getMessage(), e);
      }
    }
  }

  @VisibleForTesting
  public static <T> T loadConfig(Class<T> configClass, URI url, boolean logContent) {
    if (url == null) {
      LOG.warn("No {} config supplied, use defaults", configClass.getSimpleName());
      try {
        return configClass.getDeclaredConstructor().newInstance();
      } catch (InstantiationException | IllegalAccessException | InvocationTargetException | NoSuchMethodException e) {
        throw new RuntimeException(e);
      }

    } else {
      try (var http = new HttpUtils()) {
        String yaml = http.get(url);
        if (logContent) {
          System.out.println("yaml content found under " + url);
          System.out.println("----------");
          System.out.println(yaml);
          System.out.println("----------");
        }
        return YamlUtils.readString(configClass, yaml);
      } catch (IOException | InterruptedException e) {
        throw new IllegalArgumentException("Invalid release configuration at "+ url, e);
      }
    }
  }

  @Override
  public String getEmailTemplatePrefix() {
    return "release";
  }

  public URI getReportURI() {
    return cfg.reportURI(projectKey, attempt);
  }

  @Override
  protected void modifyDataset(Dataset d) {
    super.modifyDataset(d);
    d.setOrigin(DatasetOrigin.RELEASE);

    final FuzzyDate today = FuzzyDate.now();
    d.setIssued(today);

    var data = metadataTemplateData(new CitationUtils.ReleaseWrapper(d, base, dataset));
    d.setAlias( CitationUtils.fromTemplate(data, coalesce(prCfg.metadata.alias, DEFAULT_ALIAS_TEMPLATE)) );
    d.setTitle( CitationUtils.fromTemplate(data, coalesce(prCfg.metadata.title, d.getTitle())) );
    d.setVersion( CitationUtils.fromTemplate(data, coalesce(prCfg.metadata.version, DEFAULT_VERSION_TEMPLATE)) );
    d.setDescription( CitationUtils.fromTemplate(data, coalesce(prCfg.metadata.description, d.getDescription())) );
    d.setKeyword( firstNonEmptyList(prCfg.metadata.keyword, d.getKeyword()) );

    d.setContact( coalesce(prCfg.metadata.contact, d.getContact()) );
    d.setPublisher( coalesce(prCfg.metadata.publisher, d.getPublisher()) );
    d.setCreator( firstNonEmptyList(prCfg.metadata.creator, d.getCreator()) );
    d.setEditor( firstNonEmptyList(prCfg.metadata.editor, d.getEditor()) );
    d.setContributor( firstNonEmptyList(prCfg.metadata.contributor, d.getContributor()) );

    d.setConversion( coalesce(prCfg.metadata.conversion, d.getConversion()) );
    d.setConfidence( coalesce(prCfg.metadata.confidence, d.getConfidence()) );
    d.setCompleteness( coalesce(prCfg.metadata.completeness, d.getCompleteness()) );
    d.setGeographicScope( coalesce(prCfg.metadata.geographicScope, d.getGeographicScope()) );
    d.setTaxonomicScope( coalesce(prCfg.metadata.taxonomicScope, d.getTaxonomicScope()) );
    d.setTemporalScope( coalesce(prCfg.metadata.temporalScope, d.getTemporalScope()) );

    // all releases are private candidate releases first
    d.setPrivat(true);
  }

  /**
   * Removes names without a usage and the references and verbatim sources nothing refers to anymore.
   * The unavailable bare names sector syncs copied stay if the project has Setting.UNAVAILABLE_BARE_NAMES on:
   * they are published, and an extended release reads them from its base release to block merged names.
   *
   * @param dKey datasetKey to remove name & reference orphans from.
   */
  void removeOrphans(int dKey) throws InterruptedException {
    checkIfCancelled();
    final LocalDateTime start = LocalDateTime.now();
    nDao.deleteOrphans(dKey, null, user, settings.isEnabled(Setting.UNAVAILABLE_BARE_NAMES));
    rDao.deleteOrphans(dKey, null, user);
    vDao.deleteOrphans(dKey, user);
    DateUtils.logDuration(LOG, "Removing orphans", start);
  }

  @Override
  void prepWork() throws Exception {
    super.prepWork();

    LocalDateTime start;

    if (prCfg.removeBareNames) {
      start = LocalDateTime.now();
      removeOrphans(projectKey);
      DateUtils.logDuration(LOG, "Remove orphans", start);
    }

    try (SqlSession session = factory.openSession(true)) {
      prevReleaseKey = session.getMapper(DatasetMapper.class).previousRelease(newDatasetKey);
    }

    // the id provider walks every classification and aborts on a parent that no longer exists,
    // which a sector re-sync can leave behind in the project
    try (SqlSession session = factory.openSession(false)) {
      var repaired = TreeRepair.fixMissingParents(session, projectKey, null, user);
      session.commit();
      if (!repaired.isEmpty()) {
        LOG.warn("Moved {} usages of project {} with a parent that no longer exists to the root", repaired.size(), projectKey);
      }
    }

    // map ids
    start = LocalDateTime.now();
    updateState(ImportState.MATCHING);
    idProvider = new IdProvider(projectKey, projectKey, DatasetOrigin.RELEASE, attempt, newDatasetKey, cfg, prCfg, factory);
    idProvider.setPrevReleaseKey(prevReleaseKey);
    idProvider.mapAllIds();
    DateUtils.logDuration(LOG, "ID provider", start);
  }

  @Override
  protected void onLogAppenderClose() {
    // set MDC again just to make sure we copy the logs correctly in case some other code has changed the MDC wrongly
    LoggingUtils.setDatasetMDC(projectKey, attempt, getClass());
    LOG.info(LoggingUtils.COPY_RELEASE_LOGS_MARKER, "Copy release logs for {} {}", getJobName(), getKey());
    super.onLogAppenderClose();
  }

  /**
   * Validates the copied release data, replacing all issues that came with the project.
   * Sector syncs keep no validation issues and projects are rarely validated, so a release that only copied them
   * carried hardly any issues at all. A failing validation fails the release.
   */
  protected void validateRelease() throws InterruptedException {
    checkIfCancelled();
    new AmbiguousSynonymMarker(factory, newDatasetKey, user).mark();
    checkIfCancelled();
    LOG.info("Remove copied issues and validate release {}", newDatasetKey);
    final LocalDateTime start = LocalDateTime.now();
    // the tree streams through its own session: with autocommit on the postgres driver buffers the whole release
    try (SqlSession session = factory.openSession(true);
         SqlSession sessionRO = factory.openSession(false)
    ) {
      session.getMapper(VerbatimSourceMapper.class).removeAllIssues(newDatasetKey);
      var consumer = new TreeCleanerAndValidator(session, newDatasetKey, false);
      consumer.validate(sessionRO);
      LOG.info("{} usages out of {} flagged with issues during validation of release {}", consumer.getFlagged(), consumer.getCounter(), newDatasetKey);
    }
    DateUtils.logDuration(LOG, TreeCleanerAndValidator.class, start);
  }

  @Override
  void finalWork() throws Exception {
    validateRelease();

    // write id reports - XRelease has its own and idProvider will be null
    checkIfCancelled();
    if (idProvider != null) {
      idProvider.report();
    }

    // remove orphan sectors and decisions not used in the data, e.g. merge sectors from the XCOL
    checkIfCancelled();
    try (SqlSession session = factory.openSession(true)) {
      int del = session.getMapper(SectorMapper.class).deleteOrphans(newDatasetKey);
      LOG.info("Removed {} sectors without data in release {}", del, newDatasetKey);
      // a release does not change anymore, so count once what reading source metrics must not have to count
      int contributions = session.getMapper(DatasetSourceContributionMapper.class).createForRelease(newDatasetKey);
      LOG.info("Recorded the contributions of {} source datasets to release {}", contributions, newDatasetKey);
    }

    updateState(ImportState.ARCHIVING);
    LocalDateTime start = LocalDateTime.now();
    try (SqlSession session = factory.openSession(true)) {
      final AtomicInteger counter = new AtomicInteger(0);
      // treat source. Archive dataset metadata & logos
      DatasetSourceMapper psm = session.getMapper(DatasetSourceMapper.class);
      var cm = session.getMapper(CitationMapper.class);
      // create fixed source dataset records for this release.
      // This DOES create source dataset records for aggregated publishers.
      // It does not create source records for merge sectors without data in the release itself,
      // and neither for sources of aggregated publishers which only enrich the records of others.
      for (var d : srcDao.listSectorBasedSources(projectKey, newDatasetKey, true)) {
        if (d.getKey() == null) {
          // a source we cannot identify has no business in dataset_source - it would fail the insert on the not null
          // key. The mapper should never hand one out, so say so instead of dying on a constraint violation.
          LOG.error("Skip unidentifiable source dataset for release {} of project {}", newDatasetKey, projectKey);
          continue;
        }
        LOG.info("Archive dataset {}#{} for release {}: {}", d.getKey(), attempt, newDatasetKey, d.getAliasOrTitle());
        psm.create(newDatasetKey, d);
        cm.createRelease(d.getKey(), newDatasetKey, attempt);
        // archive logos
        try {
          imageService.datasetLogoArchived(newDatasetKey, d.getKey());
        } catch (IOException e) {
          LOG.warn("Failed to archive logo for source dataset {} of release {}", d.getKey(), newDatasetKey, e);
        }
        counter.incrementAndGet();
        checkIfCancelled();
      }
      LOG.info("Archived metadata for {} source datasets of release {}", counter.get(), newDatasetKey);
    }
    DateUtils.logDuration(LOG, "Archiving sources", start);

    // aggregate authors for release from sources
    checkIfCancelled();
    var authGen = new AuthorlistGenerator(validator, srcDao);
    if (authGen.appendSourceAuthors(newDataset, prCfg.metadata)) {
      dDao.update(newDataset, user);
    }

    // update both the projects and release datasets import attempt pointer
    checkIfCancelled();
    try (SqlSession session = factory.openSession(true)) {
      DatasetMapper dm = session.getMapper(DatasetMapper.class);
      dm.updateLastImport(projectKey, attempt, null);
      dm.updateLastImport(newDatasetKey, attempt, null);
    }
    // flush varnish cache for dataset/3LR and LRC (or LXR & LXRC)
    if (client != null && datasetApiBuilder != null) {
      URI api = datasetApiBuilder.build(projectKey);
      VarnishUtils.ban(client, api);
      VarnishUtils.ban(client, portalURI); // flush also /colseo which also points to latest releases
    }
  }

  /**
   * Renders the configured description template a second time, now that the import metrics of the release exist,
   * so it can quote them as {metrics.*}. The first rendering when the release dataset is created only sees empty metrics.
   */
  private void updateDescription() {
    if (prCfg.metadata.description != null) {
      try (SqlSession session = factory.openSession(true)) {
        DatasetMapper dm = session.getMapper(DatasetMapper.class);
        Dataset d = dm.get(newDatasetKey);
        var data = metadataTemplateData(new CitationUtils.ReleaseWrapper(d, base, dataset, metrics));
        d.setDescription( CitationUtils.fromTemplate(data, prCfg.metadata.description) );
        dm.update(d);
        newDataset.setDescription(d.getDescription());
      }
    }
  }

  @Override
  protected void postMetrics() {
    updateDescription();
    // generic hooks
    if (prCfg.actions != null) {
      LOG.info("{} post release actions to execute on release {}", prCfg.actions.size(), newDatasetKey);
      // reload dataset metadata
      final Dataset d;
      try (SqlSession session = factory.openSession(true)) {
        d = session.getMapper(DatasetMapper.class).get(newDatasetKey);
      }
      ReleaseAction.callAll(prCfg.actions, client, d, "post release actions");
    }
  }

  @Override
  protected void onError(Throwable e) {
    super.onError(e);
    // remove reports
    File dir = cfg.reportDir(projectKey, attempt);
    if (dir.exists() && deleteOnError) {
      LOG.info("Remove release report {}-{} for failed dataset {}", projectKey, metrics.attempt(), newDatasetKey);
      FileUtils.deleteQuietly(dir);
    }
  }

}
