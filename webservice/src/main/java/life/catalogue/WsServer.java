package life.catalogue;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.model.JobResult;
import life.catalogue.api.util.ObjectUtils;
import life.catalogue.api.vocab.OutboxType;
import life.catalogue.assembly.SectorDeleteHandler;
import life.catalogue.assembly.SyncFactory;
import life.catalogue.assembly.SyncManager;
import life.catalogue.assembly.SyncScheduler;
import life.catalogue.cache.CacheFlush;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.command.*;
import life.catalogue.common.io.DownloadUtil;
import life.catalogue.common.io.HttpUtils;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.dao.*;
import life.catalogue.db.LookupTables;
import life.catalogue.doi.DoiHandler;
import life.catalogue.doi.service.DataCiteService;
import life.catalogue.doi.service.DatasetConverter;
import life.catalogue.doi.service.DoiService;
import life.catalogue.dw.auth.AuthBundle;
import life.catalogue.dw.cors.CorsBundle;
import life.catalogue.dw.cors.CorsFilter;
import life.catalogue.dw.db.MybatisBundle;
import life.catalogue.dw.health.CslUtilsHealthCheck;
import life.catalogue.dw.health.DockerHealthCheck;
import life.catalogue.dw.health.NamesIndexHealthCheck;
import life.catalogue.dw.health.OutboxHealthCheck;
import life.catalogue.dw.health.SettingsHealthCheck;
import life.catalogue.dw.jersey.ColJerseyBundle;
import life.catalogue.dw.logging.pg.PgLogBundle;
import life.catalogue.dw.mail.MailBundle;
import life.catalogue.dw.managed.Component;
import life.catalogue.dw.managed.ComponentMode;
import life.catalogue.dw.managed.ManagedService;
import life.catalogue.dw.managed.ManagedUtils;
import life.catalogue.dw.metrics.HttpClientBuilder;
import life.catalogue.dw.tasks.ClearCachesTask;
import life.catalogue.dw.tasks.DeleteTmpDatasetsTask;
import life.catalogue.dw.tasks.EventsTask;
import life.catalogue.es.EsClientFactory;
import life.catalogue.es.EsUtil;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.es.indexing.NameUsageIndexServiceEs;
import life.catalogue.es.search.NameUsageSearchService;
import life.catalogue.es.search.NameUsageSearchServiceEs;
import life.catalogue.es.suggest.NameUsageSuggestionService;
import life.catalogue.es.suggest.NameUsageSuggestionServiceEs;
import life.catalogue.event.EventBroker;
import life.catalogue.event.EventBrokers;
import life.catalogue.exporter.ExportManager;
import life.catalogue.feedback.EmailEncryption;
import life.catalogue.feedback.FeedbackService;
import life.catalogue.feedback.GithubFeedback;
import life.catalogue.gbifsync.GbifRegistrar;
import life.catalogue.gbifsync.GbifRegistryClient;
import life.catalogue.gbifsync.GbifRegistryHandler;
import life.catalogue.gbifsync.GbifSyncManager;
import life.catalogue.img.ImageService;
import life.catalogue.img.ImageServiceFS;
import life.catalogue.img.ThumborService;
import life.catalogue.importer.ContinuousImporter;
import life.catalogue.importer.ImportManager;
import life.catalogue.interpreter.TxtTreeInterpreter;
import life.catalogue.jobs.cron.CronExecutor;
import life.catalogue.jobs.cron.JobCleanup;
import life.catalogue.jobs.cron.MatcherReconcile;
import life.catalogue.jobs.cron.ProjectCounterUpdate;
import life.catalogue.jobs.cron.TempDatasetCleanup;
import life.catalogue.matching.IdentifierScopeResolver;
import life.catalogue.matching.UsageMatcherFactory;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.matching.nidx.NameIndexFactory;
import life.catalogue.metadata.DoiResolver;
import life.catalogue.parser.AreaLabelLookup;
import life.catalogue.parser.AreaParser;
import life.catalogue.parser.NameParser;
import life.catalogue.printer.DatasetDiffService;
import life.catalogue.printer.SectorDiffService;
import life.catalogue.release.ProjectCopyFactory;
import life.catalogue.outbox.OutboxRunner;
import life.catalogue.release.ReleasePublishedHandler;
import life.catalogue.resources.*;
import life.catalogue.resources.dataset.*;
import life.catalogue.resources.matching.DatasetGbifMatchResource;
import life.catalogue.resources.matching.openrefine.DefaultReconciliationResource;
import life.catalogue.resources.matching.openrefine.ReconciliationResource;
import life.catalogue.resources.parser.ResolverResource;
import life.catalogue.swagger.OpenApiFactory;

import org.gbif.dwc.terms.TermFactory;

import java.io.IOException;
import java.sql.Connection;
import java.util.concurrent.TimeUnit;

import org.apache.commons.io.FileUtils;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.DefaultRedirectStrategy;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.core5.util.Timeout;
import org.apache.http.client.config.CookieSpecs;
import org.apache.ibatis.session.SqlSessionFactory;
import org.glassfish.jersey.CommonProperties;
import org.glassfish.jersey.client.ClientProperties;
import org.glassfish.jersey.client.RequestEntityProcessing;
import org.glassfish.jersey.client.spi.ConnectorProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.google.common.annotations.VisibleForTesting;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import io.dropwizard.client.DropwizardApacheConnector;
import io.dropwizard.client.JerseyClientBuilder;
import io.dropwizard.client.JerseyClientConfiguration;
import io.dropwizard.core.Application;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.core.setup.Environment;
import io.dropwizard.forms.MultiPartBundle;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.jersey.setup.JerseyEnvironment;
import jakarta.ws.rs.client.Client;

import static life.catalogue.WsROServer.allowAmbiguousURIs;
import static life.catalogue.WsROServer.registerReadOnlyHealthChecks;

public class WsServer extends Application<WsServerConfig> {
  private static final Logger LOG = LoggerFactory.getLogger(WsServer.class);

  private final ColJerseyBundle coljersey = new ColJerseyBundle();
  private final MybatisBundle mybatis = new MybatisBundle();
  private final MailBundle mail = new MailBundle();
  private final AuthBundle auth = new AuthBundle();
  private final PgLogBundle log = new PgLogBundle();
  protected CloseableHttpClient httpClient;
  protected Client jerseyClient;
  private NameIndex ni;
  private ImportManager importManager;

  public static void main(final String[] args) throws Exception {
    SLF4JBridgeHandler.install();
    new WsServer().run(args);
  }

  @Override
  public void initialize(Bootstrap<WsServerConfig> bootstrap) {
    // our mybatis classes
    bootstrap.addBundle(mybatis);
    // various custom jersey providers
    bootstrap.addBundle(coljersey);
    bootstrap.addBundle(mail);
    bootstrap.addBundle(new MultiPartBundle());
    bootstrap.addBundle(new CorsBundle());
    bootstrap.addBundle(log);

    // authentication which requires the UserMapper from mybatis AFTER the mybatis bundle has run
    bootstrap.addBundle(auth);
    // register CoLTerms
    TermFactory.instance().registerTermEnum(ColdpTerm.class);
    // use a custom jackson mapper
    ObjectMapper om = ApiModule.configureMapper(Jackson.newMinimalObjectMapper());
    bootstrap.setObjectMapper(om);

    // add some cli commands not accessible via the admin interface
    bootstrap.addCommand(new CleanFileRepoCmd());
    bootstrap.addCommand(new PartitionCmd());
    bootstrap.addCommand(new DockerCmd());
    bootstrap.addCommand(new ExecSqlCmd());
    bootstrap.addCommand(new IndexCmd());
    bootstrap.addCommand(new InfoCmd());
    bootstrap.addCommand(new InitCmd());
    bootstrap.addCommand(new NamesIndexCmd());
    bootstrap.addCommand(new UpdMetricCmd());
    bootstrap.addCommand(new UpdSequencesCmd());
    bootstrap.addCommand(new ExportCmd());
    bootstrap.addCommand(new ExportSourcesCmd());
    bootstrap.addCommand(new DoiUpdateCmd());
    bootstrap.addCommand(new RepartitionCmd());
    bootstrap.addCommand(new ArchiveCmd());
    bootstrap.addCommand(new TaxGroupCmd());
    bootstrap.addCommand(new TaxonMetricsCmd());
    bootstrap.addCommand(new MatcherCmd());
    bootstrap.addCommand(new MatchingServerBuildCmd());
    bootstrap.addCommand(new BundleBuildCmd());
  }

  @Override
  public String getName() {
    return "ChecklistBank";
  }

  public String getUserAgent(WsServerConfig cfg) {
    return getName() + "/" + ObjectUtils.coalesce(cfg.versionString(), "1.0");
  }

  /**
   * Make sure to call this after the app has been bootstrapped, otherwise its null. Methods to add tasks or healthchecks
   * can be sure to use the session factory.
   */
  public SqlSessionFactory getSqlSessionFactory() {
    return mybatis.getSqlSessionFactory();
  }

  @VisibleForTesting
  public AuthBundle getAuthBundle() {
    return auth;
  }

  public NameIndex getNamesIndex() {
    return ni;
  }

  public ImportManager getImportManager() {
    return importManager;
  }

  @Override
  public void run(WsServerConfig cfg, Environment env) throws Exception {
    LOG.info("Starting COL server");
    // register the citeproc-backed citation formatter so the slim api model can render citations
    life.catalogue.api.model.CitationFormatter.register(new life.catalogue.common.csl.CslCitationFormatter());
    final JerseyEnvironment j = env.jersey();

    // configure jetty to allow encoded path values, e.g. URLs as taxon IDs
    allowAmbiguousURIs(env);

    // enable CORS also for admin backend
    env.admin()
      .addFilter("cors", new CorsFilter(cfg.getCorsConfiguration()))
      .addMappingForUrlPatterns(null, false, "/*");;

    // remove SSL defaults that prevent correct use of TLS1.3
    if (cfg.client != null && cfg.client.getTlsConfiguration() != null) {
      cfg.client.getTlsConfiguration().setProtocol(null);
    }

    cfg.logDirectories();
    if (cfg.mkdirs()) {
      LOG.info("Created config repository directories");
    }
    clearTmp(cfg);

    // update model configs
    JobResult.setDownloadConfigs(cfg.job.downloadURI, cfg.job.downloadDir);

    // create a managed service that controls our startable/stoppable components in sync with the DW lifecycle
    final ManagedService managedService = new ManagedService(env.lifecycle(), cfg.components);

    // use a custom metrics naming strategy that does not involve the user agent name with a version
    httpClient = new HttpClientBuilder(env)
      .using(cfg.client)
      .using(DefaultRedirectStrategy.INSTANCE)
      .build(getUserAgent(cfg)); // http client pool is managed via DW lifecycle inside this build call

    // reuse the same http client pool also for jersey clients!
    JerseyClientBuilder builder = new JerseyClientBuilder(env)
        .withProperty(CommonProperties.FEATURE_AUTO_DISCOVERY_DISABLE, Boolean.TRUE)
        .withProperty(ClientProperties.REQUEST_ENTITY_PROCESSING, RequestEntityProcessing.BUFFERED)
        .using(cfg.client)
        .using((ConnectorProvider) (cl,
            runtimeConfig) -> new DropwizardApacheConnector(httpClient, requestConfig(cfg.client), cfg.client.isChunkedEncodingEnabled()));
    // build both synchroneous and reactive clients sharing the same thread pool
  
    jerseyClient = builder.build(getUserAgent(cfg));

    // finally provide the SqlSessionFactory & http client to bundles that need it
    coljersey.setSqlSessionFactory(mybatis.getSqlSessionFactory());
    auth.setSqlSessionFactory(mybatis.getSqlSessionFactory());
    auth.setClient(httpClient);
    log.setSqlSessionFactory(mybatis.getSqlSessionFactory());

    // event broker - listens from now on, so no event sent while the caches warm up is missed,
    // and delivers to the listeners registered below once the server starts
    final EventBroker broker = EventBrokers.build(cfg.broker, cfg.db, getSqlSessionFactory());
    env.lifecycle().manage(ManagedUtils.from((life.catalogue.common.Managed) broker));

    // warm the info cache for all components in one batch query
    DatasetInfoCache.CACHE.setFactory(mybatis.getSqlSessionFactory());
    DatasetInfoCache.CACHE.warmUp();

    HttpUtils http = new HttpUtils();
    env.lifecycle().manage(ManagedUtils.from(http));

    // validation
    var validator = env.getValidator();

    UserDao udao = new UserDao(getSqlSessionFactory(), cfg.mail, mail.getMailer(), broker, validator);

    // job executor - all lane sizing lives in cfg.job
    JobDao jobDao = new JobDao(getSqlSessionFactory());
    JobExecutor executor = new JobExecutor(cfg.job, env.metrics(), mail.getEmailNotification(), udao, jobDao);
    managedService.manage(Component.JobExecutor, executor);

    // name parser
    NameParser.PARSER.register(env.metrics());
    env.lifecycle().manage(ManagedUtils.from(NameParser.PARSER));

    var areaLookup = new AreaLabelLookup(cfg.gazetteerDir);
    AreaParser.PARSER.setLabelLookup(areaLookup);

    // ES
    NameUsageIndexService indexService;
    NameUsageSearchService searchService;
    NameUsageSuggestionService suggestService;
    final ElasticsearchClient esClient;
    if (cfg.es == null || cfg.es.isEmpty()) {
      esClient = null;
      LOG.warn("No Elastic Search configured, use pass through indexing & searching");
      indexService = NameUsageIndexService.passThru();
      searchService = NameUsageSearchService.passThru();
      suggestService = NameUsageSuggestionService.passThru();
    } else {
      esClient = new EsClientFactory(cfg.es).createClient();
      env.lifecycle().manage(ManagedUtils.from((AutoCloseable) () -> EsUtil.close(esClient)));
      indexService = new NameUsageIndexServiceEs(esClient, cfg.es, cfg.normalizer.scratchDir("nuproc"), getSqlSessionFactory());
      searchService = new NameUsageSearchServiceEs(cfg.es.index.name, esClient);
      suggestService = new NameUsageSuggestionServiceEs(cfg.es.index.name, esClient);
    }

    // Docker
    DockerClient docker = cfg.docker.newDockerClient();

    // images
    final ImageService imgService = new ImageServiceFS(cfg.img, broker);
    final ThumborService thumborService = new ThumborService(cfg.thumbor);

    // name index
    if (cfg.namesIndex.file != null) {
      ni = NameIndexFactory.build(cfg.namesIndex, getSqlSessionFactory(), AuthorshipNormalizer.INSTANCE);
      // we do not start up the index automatically, we need to run 2 apps in parallel during deploys!
      managedService.manage(Component.NamesIndex, ni);
      env.healthChecks().register("names-index", new NamesIndexHealthCheck(ni));
    } else {
      ni = NameIndexFactory.passThru();
    }

    final FileMetricsDatasetDao fmdDao = new FileMetricsDatasetDao(getSqlSessionFactory(), cfg.metricsRepo);
    final FileMetricsSectorDao fmsDao = new FileMetricsSectorDao(getSqlSessionFactory(), cfg.metricsRepo);
    final DatasetImportDao diDao = new DatasetImportDao(getSqlSessionFactory(), fmdDao);
    final SectorImportDao siDao = new SectorImportDao(getSqlSessionFactory(), fmsDao);

    // diff
    DatasetDiffService dDiff = new DatasetDiffService(getSqlSessionFactory(), fmdDao, cfg.diff);
    SectorDiffService sDiff = new SectorDiffService(getSqlSessionFactory(), fmsDao, cfg.diff);

    // update db lookups
    try (Connection c = mybatis.getConnection()) {
      LookupTables.recreateTables(c);
    }

    // DOI resolver
    DoiResolver doiResolver = new DoiResolver(httpClient);

    // daos
    MetricsDao mdao = new MetricsDao(getSqlSessionFactory());
    AuthorizationDao adao = new AuthorizationDao(getSqlSessionFactory(), broker);
    DatasetExportDao exdao = new DatasetExportDao(cfg.job, getSqlSessionFactory(), validator);
    DatasetDao ddao = new DatasetDao(getSqlSessionFactory(), cfg.normalizer, cfg.release, cfg.gbif, cfg.doi,
      new DownloadUtil(httpClient), imgService, diDao, exdao, indexService, cfg.normalizer::scratchFile, broker, validator
    );
    DatasetSourceDao dsdao = new DatasetSourceDao(getSqlSessionFactory());
    DecisionDao decdao = new DecisionDao(getSqlSessionFactory(), indexService, validator);
    DuplicateDao dupeDao = new DuplicateDao(getSqlSessionFactory());
    EstimateDao edao = new EstimateDao(getSqlSessionFactory(), validator);
    NameDao ndao = new NameDao(getSqlSessionFactory(), indexService, ni, validator);
    PublisherDao pdao = new PublisherDao(getSqlSessionFactory(), validator);
    SectorPublisherDao spdao = new SectorPublisherDao(getSqlSessionFactory(), validator);
    SectorProfileDao sprdao = new SectorProfileDao(getSqlSessionFactory(), validator);
    ReferenceDao rdao = new ReferenceDao(getSqlSessionFactory(), doiResolver, validator);
    TaxonDao tdao = new TaxonDao(getSqlSessionFactory(), ndao, mdao, thumborService, indexService, searchService, validator);
    NameUsageDao nudao = new NameUsageDao(getSqlSessionFactory(), indexService);
    SectorDao secdao = new SectorDao(getSqlSessionFactory(), indexService, tdao, validator);
    tdao.setSectorDao(secdao);
    tdao.setAreaLabelLookup(new AreaLabelLookup(cfg.gazetteerDir));
    SynonymDao sdao = new SynonymDao(getSqlSessionFactory(), ndao, indexService, validator);
    TreeDao trDao = new TreeDao(getSqlSessionFactory());
    TxtTreeDao txtrDao = new TxtTreeDao(getSqlSessionFactory(), tdao, sdao, indexService, new TxtTreeInterpreter());

    // matcher factory
    final var matcherFactory = new UsageMatcherFactory(cfg.matching, ni, getSqlSessionFactory(), executor);
    env.lifecycle().manage(ManagedUtils.from((AutoCloseable) matcherFactory));

    // identifier scope resolver: map dataset keys to scopes from the central registry
    cfg.identifierScopes.validate();
    final var identifierScopeResolver = new IdentifierScopeResolver(cfg.identifierScopes);

    // cron jobs
    var cron = CronExecutor.startWith(
      new TempDatasetCleanup(ddao),
      new ProjectCounterUpdate(getSqlSessionFactory()),
      new JobCleanup(getSqlSessionFactory(), cfg.job),
      new MatcherReconcile(matcherFactory)
    );
    managedService.manage(Component.CronExecutor, cron);

    // DOI
    DoiService doiService;
    if (cfg.doi == null || !cfg.doi.hasCredentials() || cfg.mode(Component.DoiUpdater) == ComponentMode.DISABLED) {
      doiService = DoiService.passThru();
      LOG.warn("DataCite DOI service not configured!");
    } else {
      doiService = new DataCiteService(cfg.doi, jerseyClient, mail.getMailer(), cfg.job.onErrorTo, cfg.job.onErrorFrom);
    }
    DatasetConverter converter = new DatasetConverter(cfg.portalURI, cfg.clbURI, udao::get);
    // a disabled DoiUpdater is never registered, so its handler runs without being started and drains the DOI
    // commands through the pass through service instead of leaving them in the outbox forever
    final boolean doiDisabled = cfg.mode(Component.DoiUpdater) == ComponentMode.DISABLED;
    DoiHandler doiHandler = new DoiHandler(getSqlSessionFactory(), doiService, coljersey.getCache(), converter, cfg.doi, doiDisabled);
    managedService.manage(Component.DoiUpdater, doiHandler);

    // exporter
    ExportManager exportManager = new ExportManager(cfg, getSqlSessionFactory(), executor, imgService, exdao, searchService, cfg.clbURI);

    // syncs and releases
    final var syncFactory = new SyncFactory(getSqlSessionFactory(), matcherFactory, ni, secdao, siDao, edao, indexService, broker, identifierScopeResolver, coljersey.getCache());
    syncFactory.setJobDao(jobDao);
    final var copyFactory = new ProjectCopyFactory(httpClient, ni, syncFactory, matcherFactory, diDao, ddao, siDao, rdao, ndao, secdao,
      indexService, imgService, getSqlSessionFactory(), validator,
      cfg.release, cfg.apiURI, cfg.clbURI, executor
    );

    // importer
    importManager = new ImportManager(cfg.importer, cfg.normalizer, cfg.doi,
      env.metrics(),
      httpClient,
      broker,
      getSqlSessionFactory(),
      ni,
      diDao, ddao, secdao, decdao,
      indexService,
      imgService,
      executor,
      validator, doiResolver,
      matcherFactory, identifierScopeResolver
    );
    env.lifecycle().manage(ManagedUtils.from((AutoCloseable) importManager));

    // continuous importer
    ContinuousImporter cImporter = new ContinuousImporter(cfg.importer, importManager, getSqlSessionFactory());
    managedService.manage(Component.ImportScheduler, cImporter);

    // gbif sync
    GbifSyncManager gbifSync = new GbifSyncManager(cfg.gbif, cfg.importer, ddao, getSqlSessionFactory(), jerseyClient);
    managedService.manage(Component.GBIFRegistrySync, gbifSync);
    // registering datasets in GBIF from ChecklistBank, see docs/GBIF-REGISTRATION.md
    GbifRegistrar gbifRegistrar = new GbifRegistrar(cfg.gbif, cfg.apiURI, cfg.normalizer, getSqlSessionFactory(), ddao,
      new GbifRegistryClient(jerseyClient, cfg.gbif)
    );
    if (!gbifRegistrar.isEnabled()) {
      LOG.warn("Registering datasets in GBIF is not configured: gbif.installationKey, gbif credentials and apiURI are required");
    }

    //github feedback
    FeedbackService feedback;
    EmailEncryption encryption = null;
    if (cfg.github == null || cfg.mode(Component.Feedback) == ComponentMode.DISABLED) {
      feedback = FeedbackService.passThru();
      LOG.warn("No feedback configured!");
    } else {
      if (cfg.github.encryptPassword != null) {
        encryption = new EmailEncryption(cfg.github.encryptPassword, cfg.github.encryptSalt);
      }
      feedback = new GithubFeedback(cfg.github, cfg.clbURI, cfg.apiURI, jerseyClient, encryption, getSqlSessionFactory());
      LOG.info("Using Github feedback {}", feedback);
    }
    managedService.manage(Component.Feedback, feedback);

    // agentic release review - optional, absent on any deployment without an ai config block.
    // The hosts the agent is told about follow this server unless the config overrides them, so a dev
    // deployment can never accidentally point its sandbox at the production API.
    if (cfg.ai == null) {
      LOG.info("No AI release review configured");
    } else {
      if (cfg.ai.apiURI == null) {
        cfg.ai.apiURI = cfg.apiURI;
      }
      if (cfg.ai.clbURI == null) {
        cfg.ai.clbURI = cfg.clbURI;
      }
      if (cfg.ai.apiURI == null) {
        LOG.error("AI release review configured without an apiURI. Reviews will fail.");
      }
      LOG.info("Using AI release review {}", cfg.ai);
    }

    // assembly
    SyncManager syncManager = new SyncManager(cfg.syncs, getSqlSessionFactory(), ni, syncFactory, executor, jobDao, env.metrics());
    SyncScheduler syncScheduler = new SyncScheduler(cfg.syncs, syncManager, getSqlSessionFactory());
    managedService.manage(Component.SyncScheduler, syncScheduler);

    // link assembly and import manager so they are aware of each other
    importManager.setAssemblyCoordinator(syncManager);

    // outbox: durable commands that must run exactly once, on the app whose Outbox component is started
    OutboxRunner outbox = new OutboxRunner(cfg.outbox, getSqlSessionFactory());
    outbox.register(OutboxType.DOI, doiHandler);
    outbox.register(OutboxType.SECTOR_DELETE, new SectorDeleteHandler(syncManager));
    outbox.register(OutboxType.RELEASE_PUBLISHED,
      new ReleasePublishedHandler(cfg.release, cfg, cfg.doi, getSqlSessionFactory(), matcherFactory, httpClient, executor)
    );
    outbox.register(OutboxType.GBIF_REGISTRY, new GbifRegistryHandler(gbifRegistrar));
    managedService.manage(Component.Outbox, outbox);

    // admin resources
    j.register(new MatcherManagementResource(matcherFactory));
    // the stored settings of sectors, profiles and datasets checked against the code, on the rw server only
    final SettingsCheck settingsCheck = new SettingsCheck(getSqlSessionFactory());
    j.register(new AdminResource(
      getSqlSessionFactory(), managedService, syncManager, new DownloadUtil(httpClient), cfg,
      imgService, ni, indexService, searchService,
      importManager, ddao, siDao, diDao, gbifSync, executor, broker, encryption, matcherFactory, settingsCheck)
    );

    // dataset scoped
    j.register(new DatasetDiffResource(dDiff));
    j.register(new DatasetEditorResource(adao));
    j.register(new DatasetExportResource(getSqlSessionFactory(), mdao, exportManager, cfg));
    j.register(new DatasetJobResource(getSqlSessionFactory(), ddao, syncManager, copyFactory, executor));
    j.register(new DatasetReviewerResource(adao));
    j.register(new DatasetReviewResource(getSqlSessionFactory(), cfg.release, executor, auth.getJwtCodec(), cfg.ai, httpClient));
    j.register(new DatasetBreakdownResource(tdao));
    j.register(new DatasetTaxDiffResource(executor, getSqlSessionFactory(), docker, cfg));
    j.register(new NameUsageMatchingResource(cfg.matching, executor, getSqlSessionFactory(), matcherFactory));
    // GBIF v2 species match, only over persistent matcher stores
    j.register(new DatasetGbifMatchResource(matcherFactory, getSqlSessionFactory()));
    // OpenRefine reconciliation service over the name matcher (dataset-scoped + default COL backbone)
    j.register(new ReconciliationResource(cfg.matching, suggestService, getSqlSessionFactory(), matcherFactory, cfg.getApiUri(), cfg.clbURI));
    j.register(new DefaultReconciliationResource(cfg.matching, suggestService, getSqlSessionFactory(), matcherFactory, coljersey.getCache(), cfg.getApiUri(), cfg.clbURI));
    j.register(new SectorDiffResource(sDiff));
    j.register(new SectorResource(secdao, fmsDao, syncManager, sprdao));

    // shared read only resources
    WsROServer.registerReadOnlyResources(j, cfg, getSqlSessionFactory(), executor,
      ddao, dsdao, exportManager.blocked(), diDao, dupeDao, edao, exdao, ndao, pdao, spdao, sprdao, secdao, rdao, nudao, tdao, sdao, decdao, trDao, txtrDao,
      searchService, suggestService,
      imgService, thumborService, feedback, doiResolver, areaLookup
    );

    // global
    j.register(new DataPackageResource(http));
    j.register(new OpenApiResource(OpenApiFactory.build(cfg, env)));
    j.register(new DatasetGbifResource(gbifRegistrar));
    j.register(new ImporterResource(cfg, importManager, ddao));
    j.register(new JobResource(cfg.job, executor, jobDao));
    j.register(new NamesIndexResource(ni, getSqlSessionFactory(), cfg));
    j.register(new ResolverResource(doiResolver));
    j.register(new UserResource(auth.getJwtCodec(), udao, auth.getIdService(), gbifSync.getRegistryCache(), pdao));
    j.register(new ValidatorResource(importManager, ddao));

    // healthchecks
    registerReadOnlyHealthChecks(env, broker, esClient, cfg);
    env.healthChecks().register("csl-utils", new CslUtilsHealthCheck());
    env.healthChecks().register("docker", new DockerHealthCheck(docker, cfg.docker));
    env.healthChecks().register("outbox", new OutboxHealthCheck(outbox));
    env.healthChecks().register("settings", new SettingsHealthCheck(settingsCheck, executor));
    // in the background, startup does not wait for it
    settingsCheck.runAsync();

    // tasks
    env.admin().addTask(new ClearCachesTask(auth, coljersey.getCache(), broker));
    env.admin().addTask(new EventsTask(broker));
    env.admin().addTask(new DeleteTmpDatasetsTask(ddao));

    // attach listeners to event broker
    broker.register(auth);
    broker.register(coljersey);
    broker.register(DatasetInfoCache.CACHE);
    broker.register(matcherFactory);
    // listeners for the main webapp only (not present in read-only)
    if (cfg.apiURI != null) {
      broker.register(new CacheFlush(httpClient, cfg.apiURI));
    }
    broker.register(exportManager);
    broker.register(syncManager);
    broker.register(importManager);
  }

  @Override
  protected void onFatalError(Throwable t) {
    if (ni != null) {
      try {
        LOG.error("Fatal startup error, closing names index gracefully", t);
        ni.close();
      } catch (Exception e) {
        LOG.error("Failed to shutdown names index", e);
      }
    } else {
      LOG.error("Fatal startup error", t);
    }
    System.exit(1);
  }
  
  private void clearTmp(WsServerConfig cfg) {
    LOG.info("Clear scratch dir {}", cfg.normalizer.scratchDir);
    if (cfg.normalizer.scratchDir != null && cfg.normalizer.scratchDir.exists()) {
      try {
        FileUtils.cleanDirectory(cfg.normalizer.scratchDir);
      } catch (IOException e) {
        LOG.error("Error cleaning scratch dir {}", cfg.normalizer.scratchDir, e);
      }
    }
  }
  
  /**
   * Mostly copied from HttpClientBuilder
   */
  public static RequestConfig requestConfig(JerseyClientConfiguration cfg) {
    final String cookiePolicy =
        cfg.isCookiesEnabled() ? CookieSpecs.DEFAULT : CookieSpecs.IGNORE_COOKIES;

    return RequestConfig.custom()
        .setCookieSpec(cookiePolicy)
        .setConnectTimeout(Timeout.of(cfg.getConnectionTimeout().toMilliseconds(), TimeUnit.MILLISECONDS))
        .setConnectionRequestTimeout(Timeout.of(cfg.getConnectionRequestTimeout().toMilliseconds(), TimeUnit.MILLISECONDS))
        .build();
  }
}
