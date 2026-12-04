package life.catalogue;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.util.ObjectUtils;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.common.io.DownloadUtil;
import life.catalogue.concurrent.JobExecutor;
import life.catalogue.dao.*;
import life.catalogue.dw.auth.AuthBundle;
import life.catalogue.dw.cors.CorsBundle;
import life.catalogue.dw.db.MybatisBundle;
import life.catalogue.dw.health.EsHealthCheck;
import life.catalogue.dw.health.EventBrokerHealthCheck;
import life.catalogue.dw.health.NameParserHealthCheck;
import life.catalogue.dw.jersey.ColJerseyBundle;
import life.catalogue.dw.logging.pg.PgLogBundle;
import life.catalogue.dw.managed.ManagedUtils;
import life.catalogue.dw.metrics.HttpClientBuilder;
import life.catalogue.dw.tasks.ClearCachesTask;
import life.catalogue.dw.tasks.EventsTask;
import life.catalogue.es.EsClientFactory;
import life.catalogue.es.EsUtil;
import life.catalogue.es.indexing.NameUsageIndexService;
import life.catalogue.es.search.NameUsageSearchService;
import life.catalogue.es.search.NameUsageSearchServiceEs;
import life.catalogue.es.suggest.NameUsageSuggestionService;
import life.catalogue.es.suggest.NameUsageSuggestionServiceEs;
import life.catalogue.event.EventBroker;
import life.catalogue.event.EventBrokers;
import life.catalogue.feedback.FeedbackService;
import life.catalogue.img.ImageService;
import life.catalogue.img.ImageServiceFS;
import life.catalogue.img.ThumborService;
import life.catalogue.interpreter.TxtTreeInterpreter;
import life.catalogue.matching.nidx.NameIndexFactory;
import life.catalogue.metadata.DoiResolver;
import life.catalogue.parser.AreaLabelLookup;
import life.catalogue.parser.AreaParser;
import life.catalogue.parser.NameParser;
import life.catalogue.resources.*;
import life.catalogue.resources.dataset.*;
import life.catalogue.resources.parser.*;

import org.gbif.dwc.terms.TermFactory;

import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.annotation.Nullable;

import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.core5.util.Timeout;
import org.apache.http.client.config.CookieSpecs;
import org.apache.ibatis.session.SqlSessionFactory;
import org.eclipse.jetty.ee10.servlet.ServletHandler;
import co.elastic.clients.elasticsearch.ElasticsearchClient;
import org.glassfish.jersey.CommonProperties;
import org.glassfish.jersey.client.ClientProperties;
import org.glassfish.jersey.client.RequestEntityProcessing;
import org.glassfish.jersey.client.spi.ConnectorProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;

import com.fasterxml.jackson.databind.ObjectMapper;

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

/**
 * A read-only (RO) server for the most common resources.
 * It does not have any long running routines like exports and
 * is the only app that exposes the portal html rendering!
 *
 * Keeping caches in sync between the read-only and main application is tricky
 * and we rely on the EventBus to message changes relevant to caching between the apps.
 * This is mostly dataset changes (private, new releases) and user changes (permissions).
 */
public class WsROServer<C extends WsServerConfig> extends Application<C> {
  private static final Logger LOG = LoggerFactory.getLogger(WsROServer.class);

  private final ColJerseyBundle coljersey = new ColJerseyBundle();
  private final MybatisBundle mybatis = new MybatisBundle();
  protected CloseableHttpClient httpClient;
  protected Client jerseyClient;
  private final AuthBundle auth = new AuthBundle();
  private final PgLogBundle log = new PgLogBundle();
  /**
   * Pieces built in run() that subclasses need to wire up their own additional resources with,
   * see {@link #registerAdditional}.
   */
  protected EventBroker broker;
  protected ElasticsearchClient esClient;
  protected NameUsageIndexService indexService;
  protected NameUsageSearchService searchService;
  protected NameUsageSuggestionService suggestService;
  protected JobExecutor jobExecutor;

  public static void main(final String[] args) throws Exception {
    SLF4JBridgeHandler.install();
    new WsROServer<WsServerConfig>().run(args);
  }

  @Override
  public void initialize(Bootstrap<C> bootstrap) {
    // our mybatis classes
    bootstrap.addBundle(mybatis);
    // various custom jersey providers
    bootstrap.addBundle(coljersey);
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
  }

  @Override
  public String getName() {
    return "ChecklistBankRO";
  }

  public String getUserAgent(C cfg) {
    return getName() + "/" + ObjectUtils.coalesce(cfg.versionString(), "1.0");
  }

  /**
   * Make sure to call this after the app has been bootstrapped, otherwise its null. Methods to add tasks or healthchecks
   * can be sure to use the session factory.
   */
  public SqlSessionFactory getSqlSessionFactory() {
    return mybatis.getSqlSessionFactory();
  }

  /**
   * Configures the Jetty serverlet handler to decode ambiguous URIs.
   * This is needed for jetty to allow encoded path values
   * in addition to configuring dropwizard:
   *
   *   server.applicationConnectors.uriCompliance: JETTY_11
   *
   * See https://jetty.org/docs/jetty/12.1/programming-guide/server/compliance.html#uri
   */
  static void allowAmbiguousURIs(Environment env) {
    var hdl = (ServletHandler) env.getApplicationContext().getHandler();
    hdl.setDecodeAmbiguousURIs(true);
  }

  @Override
  public void run(C cfg, Environment env) throws Exception {
    final JerseyEnvironment j = env.jersey();
    LOG.warn("This service runs in read only mode and only responds to GET, HEAD & OPTIONS requests.");

    // configure jetty to allow encoded path values, e.g. URLs as taxon IDs
    allowAmbiguousURIs(env);

    // this is read only - make sure we don't use a proper auth - whatever the configs say
    //var noUsers = new MapAuthenticationFactory();
    //noUsers.users.clear();
    //cfg.auth = noUsers;

    // remove SSL defaults that prevent correct use of TLS1.3
    if (cfg.client != null && cfg.client.getTlsConfiguration() != null) {
      cfg.client.getTlsConfiguration().setProtocol(null);
    }

    // use a custom metrics naming strategy that does not involve the user agent name with a version
    httpClient = new HttpClientBuilder(env)
      .using(cfg.client)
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
    auth.setSqlSessionFactory(mybatis.getSqlSessionFactory());
    auth.setClient(httpClient);
    log.setSqlSessionFactory(mybatis.getSqlSessionFactory());
    // finally provide the SqlSessionFactory & http client to the auth and jersey bundle
    coljersey.setSqlSessionFactory(mybatis.getSqlSessionFactory());

    DatasetInfoCache.CACHE.setFactory(mybatis.getSqlSessionFactory());

    // event broker - listens from now on and delivers to the listeners registered below once the server starts
    broker = buildBroker(cfg);
    env.lifecycle().manage(ManagedUtils.from((life.catalogue.common.Managed) broker));

    // validation
    var validator = env.getValidator();

    // DOI
    DoiResolver doiResolver = new DoiResolver(httpClient);

    // name parser
    NameParser.PARSER.register(env.metrics());
    env.lifecycle().manage(ManagedUtils.from(NameParser.PARSER));

    // area lookup
    var areaLookup = new AreaLabelLookup(cfg.gazetteerDir);
    AreaParser.PARSER.setLabelLookup(areaLookup);

    // ES
    if (cfg.es == null || cfg.es.isEmpty()) {
      if (esRequired()) {
        throw new IllegalStateException(getName() + " requires Elasticsearch, but no es section was configured");
      }
      esClient = null;
      LOG.warn("No Elastic Search configured, use pass through indexing & searching");
      searchService = NameUsageSearchService.passThru();
      suggestService = NameUsageSuggestionService.passThru();
    } else {
      esClient = new EsClientFactory(cfg.es).createClient();
      env.lifecycle().manage(ManagedUtils.from((AutoCloseable) () -> EsUtil.close(esClient)));
      searchService = new NameUsageSearchServiceEs(cfg.es.index.name, esClient);
      suggestService = new NameUsageSuggestionServiceEs(cfg.es.index.name, esClient);
    }
    indexService = buildIndexService(cfg, env);
    jobExecutor = buildJobExecutor(cfg, env);
    if (jobExecutor != null) {
      // the read only servers have no ManagedService and no admin API to start components with, so unlike
      // WsServer the executor is a plain dropwizard managed object that starts with the application.
      // Registered here, before registerAdditional(), so dropwizard starts it ahead of anything registered
      // there that submits a job on start - the bundle's usage matcher reconcile above all.
      env.lifecycle().manage(ManagedUtils.from((life.catalogue.common.Managed) jobExecutor));
    }

    // images
    final ImageService imgService = new ImageServiceFS(cfg.img, broker);
    final ThumborService thumborService = new ThumborService(cfg.thumbor);

    // daos
    final DatasetImportDao diDao = new DatasetImportDao(getSqlSessionFactory(), cfg.metricsRepo);

    DatasetDao ddao = new DatasetDao(getSqlSessionFactory(), cfg.normalizer, cfg.release, cfg.gbif, cfg.doi, new DownloadUtil(httpClient),
      ImageService.passThru(), diDao, null, indexService, cfg.normalizer::scratchFile, broker, validator
    );
    DatasetExportDao exdao = new DatasetExportDao(cfg.job, getSqlSessionFactory(), validator);
    DatasetSourceDao dsdao = new DatasetSourceDao(getSqlSessionFactory());
    DecisionDao decdao = new DecisionDao(getSqlSessionFactory(), indexService, validator);
    DuplicateDao dupeDao = new DuplicateDao(getSqlSessionFactory());
    EstimateDao edao = new EstimateDao(getSqlSessionFactory(), validator);
    MetricsDao mdao = new MetricsDao(getSqlSessionFactory());
    NameDao ndao = new NameDao(getSqlSessionFactory(), indexService, NameIndexFactory.passThru(), validator);
    var nudao = new NameUsageDao(getSqlSessionFactory(), indexService);
    PublisherDao pdao = new PublisherDao(getSqlSessionFactory(), validator);
    SectorPublisherDao spdao = new SectorPublisherDao(getSqlSessionFactory(), validator);
    SectorProfileDao sprdao = new SectorProfileDao(getSqlSessionFactory(), validator);
    ReferenceDao rdao = new ReferenceDao(getSqlSessionFactory(), doiResolver, validator);
    SynonymDao sdao = new SynonymDao(getSqlSessionFactory(), ndao, indexService, validator);
    TaxonDao tdao = new TaxonDao(getSqlSessionFactory(), ndao, mdao, thumborService, indexService, searchService, validator);
    SectorDao secdao = new SectorDao(getSqlSessionFactory(), indexService, tdao, validator);
    tdao.setSectorDao(secdao);
    tdao.setAreaLabelLookup(areaLookup);
    TreeDao trDao = new TreeDao(getSqlSessionFactory());
    TxtTreeDao txtrDao = new TxtTreeDao(getSqlSessionFactory(), tdao, sdao, indexService, new TxtTreeInterpreter());

    // shared read only resources
    registerReadOnlyResources(j, cfg, getSqlSessionFactory(), jobExecutor,
      ddao, dsdao, new AtomicBoolean(),
      diDao, dupeDao, edao, exdao, ndao, pdao, spdao, sprdao, secdao, rdao, nudao, tdao, sdao, decdao, trDao, txtrDao,
      searchService, suggestService, imgService, thumborService,
      FeedbackService.passThru(), doiResolver, areaLookup
    );

    // app specific additions on top of the shared read only stack
    registerAdditional(cfg, env, j);

    // healthchecks
    registerReadOnlyHealthChecks(env, broker, esClient, cfg);

    // tasks
    env.admin().addTask(new ClearCachesTask(auth, coljersey.getCache(), broker));
    env.admin().addTask(new EventsTask(broker));

    // attach listeners to event broker
    broker.register(auth);
    broker.register(coljersey);
    broker.register(DatasetInfoCache.CACHE);
  }

  /**
   * The event broker of this server. The main database of a read only server is usually a standby, so its broker
   * listens on the primary configured as broker.db.
   */
  protected EventBroker buildBroker(C cfg) {
    return EventBrokers.build(cfg.broker, cfg.db, getSqlSessionFactory());
  }

  /**
   * If true the app fails to start without a working elastic configuration instead of falling back to
   * pass through search and suggest services.
   */
  protected boolean esRequired() {
    return false;
  }

  /**
   * The read only server never indexes, but subclasses backed by their own database do.
   */
  protected NameUsageIndexService buildIndexService(C cfg, Environment env) {
    return NameUsageIndexService.passThru();
  }

  /**
   * The read only server runs no background jobs. Subclasses with their own job table can return an executor here,
   * which is then also handed to the shared read only resources.
   */
  protected @Nullable JobExecutor buildJobExecutor(C cfg, Environment env) throws Exception {
    return null;
  }

  /**
   * Hook for subclasses to register resources on top of the shared read only ones.
   * Called after {@link #registerReadOnlyResources} and before the health checks.
   */
  protected void registerAdditional(C cfg, Environment env, JerseyEnvironment j) throws Exception {
    // nothing by default
  }

  static void registerReadOnlyHealthChecks(Environment env, EventBroker broker, @Nullable ElasticsearchClient esClient, WsServerConfig cfg) {
    env.healthChecks().register("event-broker", new EventBrokerHealthCheck(broker));
    env.healthChecks().register("name-parser", new NameParserHealthCheck());
    if (esClient != null) {
      env.healthChecks().register("elastic", new EsHealthCheck(esClient, cfg.es));
    }
  }

  static void registerReadOnlyResources(JerseyEnvironment j, WsServerConfig cfg, SqlSessionFactory factory,
                                        @Nullable JobExecutor exec, DatasetDao ddao, DatasetSourceDao dsdao, AtomicBoolean exportBlocker,
                                        DatasetImportDao diDao, DuplicateDao dupeDao, EstimateDao edao, DatasetExportDao exdao,
                                        NameDao ndao, PublisherDao pdao, SectorPublisherDao spdao, SectorProfileDao sprdao, SectorDao secdao, ReferenceDao rdao,
                                        NameUsageDao nudao, TaxonDao tdao, SynonymDao sdao, DecisionDao decdao, TreeDao trDao, TxtTreeDao txtrDao,
                                        NameUsageSearchService searchService, NameUsageSuggestionService suggestService,
                                        ImageService imgService, ThumborService thumborService, FeedbackService feedbackService, DoiResolver doiResolver, AreaLabelLookup areaLookup) {
    // dataset scoped resources
    j.register(new DatasetArchiveResource(cfg, factory));
    j.register(new DatasetImportResource(diDao));
    j.register(new DatasetIssuesResource(factory));
    j.register(new DatasetPatchResource());
    j.register(new DatasetResource(factory, exec, ddao));
    j.register(new DatasetSourceResource(factory, dsdao, feedbackService));
    j.register(new DecisionResource(decdao));
    j.register(new DuplicateResource(dupeDao));
    j.register(new EstimateResource(edao));
    j.register(new ImageResource(imgService, factory));
    j.register(new NameResource(ndao));
    j.register(new NameUsageResource(searchService, suggestService, nudao, feedbackService));
    j.register(new SectorPublisherResource(spdao));
    j.register(new SectorProfileResource(sprdao, secdao));
    j.register(new ReferenceResource(rdao));
    j.register(new SynonymResource(sdao));
    j.register(new TaxonResource(factory, tdao, txtrDao));
    j.register(new TreeResource(tdao, trDao));
    j.register(new VerbatimResource(factory));
    j.register(new VerbatimSourceResource(factory));
    j.register(new VernacularResource());

    // global resources
    j.register(new ExportResource(exdao, exportBlocker, cfg));
    j.register(new NameUsageSearchResource(factory, searchService, thumborService));
    j.register(new PublisherResource(pdao));
    j.register(new RobotsResource());
    j.register(new VernacularGlobalResource());
    j.register(new VersionResource(cfg.versionString(), LocalDateTime.now(), new DeployDao(factory)));
    j.register(new VocabResource(cfg.gazetteerDir, areaLookup));
    j.register(new IdentifierScopeResource());

    // global parsers
    j.register(new HomotypicGroupingResource());
    j.register(new HomoglyphParserResource());
    j.register(new NameParserResource());
    j.register(new MetadataParserResource());
    j.register(new ParserResource<>());
    j.register(new life.catalogue.resources.parser.openrefine.VocabReconciliationResource(cfg.getApiUri(), cfg.clbURI));
    j.register(new life.catalogue.resources.parser.openrefine.NameReconciliationResource(cfg.getApiUri(), cfg.clbURI));
    j.register(new life.catalogue.resources.parser.openrefine.GeoTimeReconciliationResource(cfg.getApiUri(), cfg.clbURI));
    j.register(new life.catalogue.resources.parser.openrefine.TaxGroupReconciliationResource(cfg.getApiUri(), cfg.clbURI));
    j.register(new life.catalogue.resources.parser.openrefine.AreaReconciliationResource(cfg.getApiUri(), cfg.clbURI));
    j.register(new ReferenceParserResource(doiResolver));
    j.register(new TaxGroupResource());
    j.register(new IdEncoderResource());
  }

  @Override
  protected void onFatalError(Throwable t) {
    LOG.error("Fatal startup error", t);
    System.exit(1);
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
