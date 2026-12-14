package life.catalogue.resources;

import com.google.common.base.Preconditions;
import io.dropwizard.auth.Auth;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.validation.Valid;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import life.catalogue.WsServerConfig;
import life.catalogue.api.model.DOI;
import life.catalogue.api.model.DSID;
import life.catalogue.api.model.OutboxEntry;
import life.catalogue.api.model.Page;
import life.catalogue.api.model.ResultPage;
import life.catalogue.api.model.RequestScope;
import life.catalogue.api.model.User;
import life.catalogue.assembly.SyncManager;
import life.catalogue.assembly.SyncState;
import life.catalogue.common.collection.IterUtils;
import life.catalogue.common.io.DownloadUtil;
import life.catalogue.common.io.LineReader;
import life.catalogue.common.text.StringUtils;
import life.catalogue.api.model.JobInfo;
import life.catalogue.concurrent.BackgroundJob;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.api.vocab.DatasetType;
import life.catalogue.api.vocab.JobPriority;
import life.catalogue.api.vocab.OutboxStatus;
import life.catalogue.api.vocab.OutboxType;
import life.catalogue.dao.DatasetDao;
import life.catalogue.dao.DatasetImportDao;
import life.catalogue.dao.DeployDao;
import life.catalogue.dao.JobDao;
import life.catalogue.dao.SectorImportDao;
import life.catalogue.dao.SettingsCheck;
import life.catalogue.dao.SettingsReport;
import life.catalogue.db.mapper.OutboxMapper;
import life.catalogue.dw.auth.Roles;
import life.catalogue.dw.managed.Component;
import life.catalogue.dw.managed.Maintenance;
import life.catalogue.dw.managed.ManagedService;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.es.search.NameUsageSearchService;
import life.catalogue.event.EventBroker;
import life.catalogue.feedback.EmailEncryption;
import life.catalogue.gbifsync.GbifSyncJob;
import life.catalogue.gbifsync.GbifSyncManager;
import life.catalogue.gbifsync.PublisherSyncJob;
import life.catalogue.img.ImageService;
import life.catalogue.img.LogoUpdateJob;
import life.catalogue.importer.ImportManager;
import life.catalogue.jobs.*;
import life.catalogue.matching.GlobalMatcherJob;
import life.catalogue.matching.RematchArchiveJob;
import life.catalogue.matching.RematchJob;
import life.catalogue.matching.UsageMatcherFactory;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.outbox.DoiAction;
import life.catalogue.outbox.Outbox;
import life.catalogue.release.LegacyIdMapJob;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static life.catalogue.common.ws.MoreMediaTypes.TEXT_CSV;
import static life.catalogue.common.ws.MoreMediaTypes.TEXT_TSV;

@Path("/admin")
@Hidden
@Produces(MediaType.APPLICATION_JSON)
@RolesAllowed({Roles.ADMIN})
public class AdminResource {
  
  @SuppressWarnings("unused")
  private static final Logger LOG = LoggerFactory.getLogger(AdminResource.class);
  private final SqlSessionFactory factory;
  private final DownloadUtil downloader;
  private final WsServerConfig cfg;
  private final ImageService imgService;
  private final NameUsageIndexService indexService;
  private final NameUsageSearchService searchService;
  private final Maintenance maintenance;
  private final DatasetDao ddao;
  private final SectorImportDao siDao;
  private final DatasetImportDao diDao;
  private final SyncManager assembly;
  private final ImportManager importManager;
  private final GbifSyncManager gbifSync;
  private final NameIndex namesIndex;
  private final JobExecutor exec;
  private final SettingsCheck settingsCheck;
  private final ManagedService componedService;
  private final EventBroker bus;
  private final EmailEncryption encryption;
  private final UsageMatcherFactory matcherFactory;
  private final DeployDao deployDao;

  public AdminResource(SqlSessionFactory factory, ManagedService managedService, SyncManager assembly, DownloadUtil downloader,
                       WsServerConfig cfg, ImageService imgService, NameIndex ni,
                       NameUsageIndexService indexService, NameUsageSearchService searchService,
                       ImportManager importManager, DatasetDao ddao, SectorImportDao siDao, DatasetImportDao diDao, GbifSyncManager gbifSync,
                       JobExecutor executor, EventBroker bus, EmailEncryption encryption,
                       UsageMatcherFactory matcherFactory, SettingsCheck settingsCheck) {
    this.factory = factory;
    this.diDao = diDao;
    this.matcherFactory = matcherFactory;
    this.encryption = encryption;
    this.bus = bus;
    this.componedService = managedService;
    this.ddao = ddao;
    this.siDao = siDao;
    this.assembly = assembly;
    this.imgService = imgService;
    this.namesIndex = ni;
    this.cfg = cfg;
    this.downloader = downloader;
    this.indexService = indexService;
    this.searchService = searchService;
    this.gbifSync = gbifSync;
    this.importManager = importManager;
    this.exec = executor;
    this.settingsCheck = settingsCheck;
    this.maintenance = new Maintenance(cfg.statusFile);
    this.deployDao = new DeployDao(factory);
  }

  @GET
  @Path("/assembly")
  public SyncState globalState() {
    return assembly.getState();
  }

  /**
   * Sets (or toggles) maintenance mode and an optional custom banner message,
   * written to the public status file the UI polls.
   *
   * @param on      explicit on/off; if null the current state is toggled (back-compat)
   * @param message optional custom banner message; blank/absent clears it (UI shows a default)
   */
  @POST
  @Path("/maintenance")
  public Map<String, Object> setMaintenance(@QueryParam("on") Boolean on,
                                            @QueryParam("message") String message) {
    return maintenance.set(on, message);
  }

  /**
   * @return the managed components with their running state and whether start-all starts them, plus the two server
   *         wide flags a UI shows next to them. Components that are off for this environment are absent.
   */
  @GET
  @PermitAll
  @Path("/component")
  public Map<String, Object> componentState() {
    Map<String, Object> state = new HashMap<>();
    state.put("idle", componedService.isIdle());
    state.put("quiesced", exec.isQuiesced());
    state.put("components", componedService.state());
    return state;
  }

  /**
   * Pauses the job executor: the running jobs are left to finish, nothing new is started and the queue is
   * kept. This is the maintenance verb - use it before swapping the names index or any other resource jobs
   * read, and resume once the swap is done. Stopping the JobExecutor component instead is the blue-green
   * verb: it rejects submissions, interrupts what runs and discards the queue.
   *
   * @param await optional seconds to wait for the running jobs to end before answering
   * @return 200 once no job is running, or 409 if some job outlived the await deadline
   */
  @POST
  @Path("/jobs/pause")
  public Response pauseJobs(@QueryParam("await") Integer await, @Auth User user) throws InterruptedException {
    LOG.warn("Pausing the job executor by {}", user);
    exec.pause();
    if (await != null && await > 0 && !exec.awaitQuiesced(await, TimeUnit.SECONDS)) {
      LOG.warn("Job executor still had jobs running after {}s", await);
      return Response.status(Response.Status.CONFLICT).entity(jobsState()).build();
    }
    return Response.ok(jobsState()).build();
  }

  @POST
  @Path("/jobs/resume")
  public Map<String, Object> resumeJobs(@Auth User user) {
    LOG.warn("Resuming the job executor by {}", user);
    exec.resume();
    return jobsState();
  }

  /**
   * @return the report of the last check of all stored settings against the current code, 204 if none has finished yet
   */
  @GET
  @Path("/settings/check")
  public SettingsReport settingsReport() {
    return settingsCheck.last();
  }

  /**
   * Checks all stored settings of sectors, sector profiles and datasets against the current code,
   * e.g. after a migration of stored settings, and answers the new report, which replaces the last one.
   */
  @POST
  @Path("/settings/check")
  public SettingsReport checkSettings() {
    return settingsCheck.run();
  }

  @GET
  @Path("/jobs/state")
  public Map<String, Object> jobsState() {
    Map<String, Object> state = new HashMap<>();
    state.put("started", exec.hasStarted());
    state.put("paused", exec.isPaused());
    // no job is executing, so a resource the jobs read may now be swapped underneath them
    state.put("quiesced", exec.isQuiesced());
    state.put("idle", exec.isIdle());
    state.put("queued", exec.queueSize());
    state.put("running", exec.getQueue().stream().filter(BackgroundJob::isRunning).map(BackgroundJob::getKey).toList());
    return state;
  }

  @POST
  @Path("/component/start")
  public boolean start(@QueryParam("comp") List<Component> components, @Auth User user) throws Exception {
    for (var comp : components) {
      componedService.start(comp);
    }
    return true;
  }

  @POST
  @Path("/component/stop")
  public boolean stop(@QueryParam("comp") List<Component> components, @Auth User user) throws Exception {
    for (var comp : components) {
      componedService.stop(comp);
    }
    return true;
  }

  @POST
  @Path("/component/restart")
  public boolean restart(@QueryParam("comp") List<Component> components, @Auth User user) throws Exception {
    LOG.warn("Restarting components {} by {}", StringUtils.concat(", ", components), user);
    for (var comp : components) {
      componedService.stop(comp);
      componedService.start(comp);
    }
    return true;
  }

  /**
   * Starting all components is the blue-green switch of a deploy, so this is where the new app records itself in the
   * deploy history. It does so even when a component failed to start, as the deploy goes live regardless. A restart of
   * the same commit records nothing.
   */
  @POST
  @Path("/component/start-all")
  public boolean startAll() throws Exception {
    try {
      componedService.startAll();
    } finally {
      deployDao.record(cfg.version);
    }
    return true;
  }

  /**
   * @param await seconds to wait for the running jobs to finish before the components go down regardless.
   *              Stopping never used to wait at all, which is how a deploy pulled the names index out from
   *              under a running sector sync and left it half synced, see ManagedService.stopAll.
   */
  @POST
  @Path("/component/stop-all")
  public boolean stopAll(@QueryParam("await") @DefaultValue("" + ManagedService.DEFAULT_QUIESCE_SECONDS) int await) throws Exception {
    componedService.stopAll(await);
    return true;
  }

  @POST
  @Path("/component/restart-all")
  public boolean restartAll(@QueryParam("await") @DefaultValue("" + ManagedService.DEFAULT_QUIESCE_SECONDS) int await) throws Exception {
    componedService.stopAll(await);
    try {
      componedService.startAll();
    } finally {
      deployDao.record(cfg.version);
    }
    return true;
  }

  @POST
  @Path("/logo-update")
  public JobInfo updateAllLogos(@Auth User user) {
    return runJob(LogoUpdateJob.updateAllAsync(factory, downloader, cfg.normalizer::scratchFile, imgService, user.getKey()));
  }

  @POST
  @Path("/counter-update")
  public JobInfo updateCounter(@Auth User user) {
    return runJob(new UsageCountJob(user.getKey(), JobPriority.HIGH, factory));
  }

  @POST
  @Path("/gbif-sync")
  @Consumes(MediaType.APPLICATION_JSON)
  public JobInfo syncGBIF(List<UUID> keys, @Auth User user) {
    // explicitly requested datasets are always processed, never skipped by the delta gate
    GbifSyncJob job = new GbifSyncJob(cfg.gbif, gbifSync.getClient(), ddao, factory, gbifSync.getRegistryCache(), user.getKey(), Set.copyOf(keys), false, true);
    return runJob(job);
  }

  @POST
  @Path("/gbif-sync")
  @Consumes(MediaType.TEXT_PLAIN)
  public JobInfo syncGBIFText(InputStream keysAsText, @Auth User user) {
    try (var lr = new LineReader(keysAsText)) {
      var keys = IterUtils.setOf(lr, UUID::fromString);
      GbifSyncJob job = new GbifSyncJob(cfg.gbif, gbifSync.getClient(), ddao, factory, gbifSync.getRegistryCache(), user.getKey(), keys, false, true);
      return runJob(job);
    }
  }

  @POST
  @Path("/publisher-sync")
  public JobInfo publisherSync(@Auth User user) {
    PublisherSyncJob job = new PublisherSyncJob(gbifSync.getRegistryCache(), factory, user.getKey());
    return runJob(job);
  }

  /**
   * Maps the identifiers of a retired COL edition configured in release.legacyIdMaps to the given release.
   * Each release gets its own dated file next to the monthly exports, which is never overwritten.
   * With latest=true the stable latest symlink, e.g. xr_latest_col19-idmap.tsv.gz, is pointed at it,
   * also when the file exists already.
   */
  @POST
  @Path("/legacy-idmap/{name}")
  public Response legacyIdMap(@PathParam("name") String name,
                              @QueryParam("release") Integer releaseKey,
                              @QueryParam("latest") boolean latest,
                              @Auth User user) {
    if (releaseKey == null) {
      throw new IllegalArgumentException("Request parameter release must be provided");
    }
    var map = cfg.release.legacyIdMaps.stream()
      .filter(m -> m.name.equals(name))
      .findFirst()
      .orElseThrow(() -> new NotFoundException("No legacy id map " + name + " configured"));
    var job = new LegacyIdMapJob(map, releaseKey, user.getKey(), cfg.release.colDownloadDir, latest, factory, matcherFactory);
    if (job.file().exists() && !latest) {
      return Response.status(Response.Status.CONFLICT).entity(name + " id mapping exists already at " + job.file().getName()).build();
    }
    return Response.ok(runJob(job)).build();
  }

  @GET
  @Path("/gbif-deleted")
  @Produces({TEXT_TSV, TEXT_CSV})
  public Stream<Object[]> listDeletedInGBIF() {
    return ddao.listDeletedInGBIF();
  }

  @POST
  @Path("/reindex")
  public JobInfo reindex(@QueryParam("datasetKey") Integer datasetKey, @QueryParam("prio") JobPriority priority, @Auth User user) {
    if (datasetKey == null) {
      throw new IllegalArgumentException("Request parameter datasetKey must be provided");
    }
    var req = new RequestScope();
    req.setDatasetKey(datasetKey);
    return runJob(new IndexJob(req, user.getKey(), priority, indexService, bus));
  }

  @GET
  @Path("/reindex/scheduler/preview")
  public Response reindexPreview(@Auth User user, @QueryParam("threshold") @DefaultValue("0") double threshold) {
    var job = new ReindexSchedulerJob(user.getKey(), threshold, factory, exec, searchService, indexService, null);
    StreamingOutput stream = os -> {
      Writer writer = new BufferedWriter(new OutputStreamWriter(os));
      job.write(writer);
      writer.flush();
    };
    return Response.ok(stream).build();
  }

  @POST
  @Path("/reindex/scheduler")
  /**
   * Reindex all datasets which have not been fully indexed before.
   */
  public JobInfo reindexBroken(@Auth User user, @QueryParam("threshold") @DefaultValue("0.98") double threshold) {
    return runJob(new ReindexSchedulerJob(user.getKey(), threshold, factory, exec, searchService, indexService, bus));
  }


  @POST
  @Path("/rematch")
  public JobInfo rematch(@QueryParam("datasetKey") List<Integer> datasetKeys,
                               @QueryParam("sectorKey") List<String> sectorKeys,
                               @QueryParam("missingOnly") boolean missingOnly,
                               @Auth User user
  ) {
    if (datasetKeys != null && !datasetKeys.isEmpty()) {
      var keys = datasetKeys.stream().mapToInt(i -> i).toArray();
      return runJob(RematchJob.some(user.getKey(), factory, namesIndex, bus, missingOnly, keys));

    } if (sectorKeys != null && !sectorKeys.isEmpty()) {
      var keys = sectorKeys.stream().map(DSID::ofInt).collect(Collectors.toList());
      return runJob(RematchJob.sector(user.getKey(),factory, namesIndex, keys));

    } else {
      throw new IllegalArgumentException("At least one datasetKey or sectorKey parameter is required");
    }
  }

  @POST
  @Path("/rematch/archive")
  public JobInfo rematch(@Auth User user) {
    return runJob(new RematchArchiveJob(user.getKey(),factory, namesIndex));
  }

  @POST
  @Path("/archive/refresh")
  public JobInfo refreshArchive(@QueryParam("projectKey") Integer projectKey,
                                @QueryParam("dryRun") boolean dryRun,
                                @Auth User user) {
    Preconditions.checkArgument(projectKey != null, "A projectKey parameter must be given");
    return runJob(new ArchiveRefreshJob(user.getKey(), factory, namesIndex, projectKey, dryRun));
  }

  /**
   * Backfills the missing superseded redirects of the archived ids of a project, see ArchiveRedirectJob.
   * @param since optional release key; only ids carried by this release or a later one get a redirect
   */
  @POST
  @Path("/archive/redirects")
  public JobInfo archiveRedirects(@QueryParam("projectKey") Integer projectKey,
                                  @QueryParam("since") Integer since,
                                  @QueryParam("dryRun") boolean dryRun,
                                  @Auth User user) {
    Preconditions.checkArgument(projectKey != null, "A projectKey parameter must be given");
    return runJob(new ArchiveRedirectJob(user.getKey(), factory, projectKey, since, dryRun));
  }

  @GET
  @Path("/rematch/scheduler/preview")
  public Response rematchPreview(@Auth User user, @QueryParam("threshold") @DefaultValue("0") double threshold) {
    var job = new RematchSchedulerJob(user.getKey(), threshold, factory, namesIndex, exec, null);
    StreamingOutput stream = os -> {
      Writer writer = new BufferedWriter(new OutputStreamWriter(os));
      job.write(writer);
      writer.flush();
    };
    return Response.ok(stream).build();
  }

  /**
   * Rematch all datasets which have not been fully matched before.
   */
  @POST
  @Path("/rematch/scheduler")
  public JobInfo rematchIncomplete(@Auth User user, @QueryParam("threshold") @DefaultValue("0") double threshold) {
    return runJob(new RematchSchedulerJob(user.getKey(), threshold, factory, namesIndex, exec, bus));
  }

  @POST
  @Path("/rematch/missing")
  /**
   * Matches all datasets which have not been fully matched before.
   */
  public JobInfo rematchUnmatched(@Auth User user) {
    return runJob(new GlobalMatcherJob(user.getKey(), factory, namesIndex, bus));
  }

  /**
   * Checks the placement of the accepted genera of an external dataset, or of all public external datasets of a type,
   * against the reference checklist and flags them with a PLACEMENT_CONFLICT.
   * See https://github.com/CatalogueOfLife/backend/issues/1608
   *
   * @param references optional reference checklists overriding the configured importer.placementReferences
   */
  @POST
  @Path("/placement-check")
  public JobInfo placementCheck(@QueryParam("datasetKey") Integer datasetKey,
                                @QueryParam("datasetType") DatasetType type,
                                @QueryParam("reference") List<String> references,
                                @Auth User user) {
    List<String> ref = references != null && !references.isEmpty() ? references : cfg.importer.placementReferences;
    Preconditions.checkArgument(!ref.isEmpty(), "No placement reference configured or given");
    if (datasetKey != null) {
      return runJob(new PlacementCheckJob(user.getKey(), datasetKey, ref, factory, matcherFactory, diDao, indexService));
    }
    Preconditions.checkArgument(type != null, "A datasetKey or datasetType parameter must be given");
    return runJob(new PlacementCheckSchedulerJob(user.getKey(), type, ref, factory, exec, matcherFactory, diDao, indexService));
  }

  @POST
  @Path("/reimport")
  public JobInfo reimport(@Auth User user) {
    return runJob(new ReimportJob(user, factory, importManager, cfg.normalizer));
  }

  /**
   * Records the data format of past imports that have none, detected from their stored source archives.
   * See ImportFormatBackfillJob.
   */
  @POST
  @Path("/import/format")
  public JobInfo importFormat(@QueryParam("dryRun") boolean dryRun, @Auth User user) {
    return runJob(new ImportFormatBackfillJob(user.getKey(), factory, cfg.normalizer, dryRun));
  }

  @POST
  @Path("/importArticles")
  public JobInfo scheduleArticleImports(@Auth User user) {
    return runJob(new ImportArticleJob(user, factory, importManager));
  }

  @POST
  @Path("/rebuild-taxon-metrics")
  public JobInfo rebuildTaxonMetrics(@QueryParam("datasetKey") Integer datasetKey, @Auth User user) {
    Preconditions.checkArgument(datasetKey != null, "A datasetKey parameter must be given");
    return runJob(new RebuildMetricsJob(user.getKey(), factory, datasetKey));
  }

  @GET
  @Path("/rebuild-taxon-metrics/scheduler/preview")
  public Response rebuildMetricsPreview(@Auth User user, @QueryParam("threshold") @DefaultValue("0") double threshold) {
    var job = new MetricsSchedulerJob(user.getKey(), factory, threshold, exec);
    StreamingOutput stream = os -> {
      Writer writer = new BufferedWriter(new OutputStreamWriter(os));
      job.write(writer);
      writer.flush();
    };
    return Response.ok(stream).build();
  }

  /**
   * Rematch all datasets which have not been fully matched before.
   */
  @POST
  @Path("/rebuild-taxon-metrics/scheduler")
  public JobInfo rebuildMetricsMissing(@Auth User user, @QueryParam("threshold") @DefaultValue("0") double threshold) {
    return runJob(new MetricsSchedulerJob(user.getKey(), factory, threshold, exec));
  }

  /**
   * Deletes the names files of the sector syncs the job migration pruned, working through the
   * sector_import_pruned table it left behind. Drop that table once this has run for real.
   */
  @POST
  @Path("/sector-retention/sweep-files")
  public JobInfo sweepPrunedSectorFiles(@QueryParam("dryRun") @DefaultValue("true") boolean dryRun,
                                        @Auth User user) {
    return runJob(new SectorImportPrunedSweepJob(user.getKey(), factory, siDao.getFileMetricsDao(), dryRun));
  }

  @POST
  @Path("/sector-retention")
  public JobInfo sectorRetention(@QueryParam("datasetKey") Integer datasetKey,
                                       @QueryParam("dryRun") @DefaultValue("true") boolean dryRun,
                                       @Auth User user) {
    Preconditions.checkArgument(datasetKey != null, "A datasetKey parameter must be given");
    return runJob(new SectorImportRetentionJob(user.getKey(), factory, siDao.getFileMetricsDao(), datasetKey, dryRun));
  }

  @GET
  @Path("/email")
  @RolesAllowed({Roles.ADMIN, Roles.EDITOR})
  public Response decryptMail(@QueryParam("address") String encrypted) {
    return Response
      .status(Response.Status.TEMPORARY_REDIRECT)
      .header("Location", "mailto:"+encryption.decrypt(encrypted))
      .build();
  }

  private DOI doi(String suffix) {
    return new DOI(cfg.doi.prefix, suffix);
  }

  /**
   * Lists the DOI commands waiting in the outbox.
   */
  @GET
  @Path("/doi")
  public List<OutboxEntry> listDOICommands() {
    return listOutbox(OutboxType.DOI, null, new Page(0, Page.MAX_LIMIT)).getResult();
  }

  @POST
  @Path("/doi/{suffix}")
  public void createDOI(@PathParam("suffix") String suffix, @Auth User user) {
    Outbox.doi(factory, cfg.doi, doi(suffix), DoiAction.CREATE, user.getKey());
  }

  @PUT
  @Path("/doi/{suffix}")
  public void updateDOI(@PathParam("suffix") String suffix, @Auth User user) {
    Outbox.doi(factory, cfg.doi, doi(suffix), DoiAction.UPDATE, user.getKey());
  }

  @PATCH
  @Path("/doi/{suffix}")
  public void publishDOI(@PathParam("suffix") String suffix, @Auth User user) {
    Outbox.doi(factory, cfg.doi, doi(suffix), DoiAction.PUBLISH, user.getKey());
  }

  /**
   * Lists the durable commands of the outbox, earliest due first.
   */
  @GET
  @Path("/outbox")
  public ResultPage<OutboxEntry> listOutbox(@QueryParam("type") OutboxType type,
                                            @QueryParam("status") OutboxStatus status,
                                            @Valid @BeanParam Page page) {
    final Page p = page == null ? new Page() : page;
    try (SqlSession session = factory.openSession()) {
      var om = session.getMapper(OutboxMapper.class);
      return new ResultPage<>(p, om.list(type, status, p), () -> om.count(type, status));
    }
  }

  /**
   * Retries a waiting or failed outbox command right away, with its attempts reset.
   */
  @POST
  @Path("/outbox/{id}/retry")
  public boolean retryOutbox(@PathParam("id") long id, @Auth User user) {
    try (SqlSession session = factory.openSession(true)) {
      return session.getMapper(OutboxMapper.class).retryNow(id) > 0;
    }
  }

  /**
   * Retries all outbox commands of the given type and status right away, with their attempts reset.
   * Without type or status every type or status is included. Running commands are left alone.
   * @return the number of commands retried
   */
  @POST
  @Path("/outbox/retry")
  public int retryOutboxAll(@QueryParam("type") OutboxType type,
                            @QueryParam("status") OutboxStatus status,
                            @Auth User user) {
    try (SqlSession session = factory.openSession(true)) {
      int n = session.getMapper(OutboxMapper.class).retryAll(type, status);
      LOG.info("{} retried {} outbox commands of type {} and status {}", user.getUsername(), n, type, status);
      return n;
    }
  }

  /**
   * Removes all outbox commands of the given type and status for good.
   * Without type or status every type or status is included. Running commands are left alone.
   * @return the number of commands deleted
   */
  @DELETE
  @Path("/outbox")
  public int deleteOutboxAll(@QueryParam("type") OutboxType type,
                             @QueryParam("status") OutboxStatus status,
                             @Auth User user) {
    try (SqlSession session = factory.openSession(true)) {
      int n = session.getMapper(OutboxMapper.class).deleteAll(type, status);
      LOG.info("{} deleted {} outbox commands of type {} and status {}", user.getUsername(), n, type, status);
      return n;
    }
  }

  /**
   * Removes an outbox command for good.
   */
  @DELETE
  @Path("/outbox/{id}")
  public boolean deleteOutbox(@PathParam("id") long id, @Auth User user) {
    try (SqlSession session = factory.openSession(true)) {
      return session.getMapper(OutboxMapper.class).delete(id) > 0;
    }
  }

  private JobInfo runJob(BackgroundJob job){
    exec.submit(job);
    return JobDao.buildInfo(job);
  }
}
