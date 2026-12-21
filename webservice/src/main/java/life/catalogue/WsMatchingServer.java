package life.catalogue;

import com.fasterxml.jackson.annotation.JsonProperty;

import life.catalogue.api.jackson.ApiModule;
import life.catalogue.api.model.Dataset;
import life.catalogue.api.util.ObjectUtils;
import life.catalogue.coldp.ColdpTerm;
import life.catalogue.command.MatchingServerBuildCmd;
import life.catalogue.common.Managed;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.dw.cors.CorsBundle;
import life.catalogue.dw.health.NameParserHealthCheck;
import life.catalogue.dw.jersey.exception.IllegalArgumentExceptionMapper;
import life.catalogue.dw.jersey.filter.CreatedResponseFilter;
import life.catalogue.dw.jersey.provider.EnumParamConverterProvider;
import life.catalogue.dw.jersey.writers.TsvBodyWriter;
import life.catalogue.dw.managed.ManagedUtils;
import life.catalogue.matching.UsageMatcher;
import life.catalogue.matching.UsageMatcherFactory;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.matching.nidx.NameIndexFactory;
import life.catalogue.matching.sources.MatchingSources;
import life.catalogue.metadata.coldp.ColdpMetadataParser;
import life.catalogue.parser.NameParser;
import life.catalogue.resources.VersionResource;
import life.catalogue.resources.matching.FixedNameUsageMatchingResource;
import life.catalogue.resources.matching.GbifSpeciesMatchResource;
import life.catalogue.resources.matching.gbif.GbifSources;
import life.catalogue.resources.parser.NameParserResource;

import org.apache.commons.io.FileUtils;

import org.gbif.dwc.terms.TermFactory;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.time.LocalDateTime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.dropwizard.core.Application;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.core.setup.Environment;
import io.dropwizard.jackson.Jackson;
import io.dropwizard.jersey.setup.JerseyEnvironment;

/**
 * A read-only (RO) server for the most common resources.
 * It does not have any long running routines like exports and
 * is the only app that exposes the portal html rendering!
 *
 * Keeping caches in sync between the read-only and main application is tricky
 * and we rely on the EventBus to message changes relevant to caching between the apps.
 * This is mostly dataset changes (private, new releases) and user changes (permissions).
 */
public class WsMatchingServer extends Application<WsMatchingServerConfig> {
  private static final Logger LOG = LoggerFactory.getLogger(WsMatchingServer.class);

  public static void main(final String[] args) throws Exception {
    SLF4JBridgeHandler.install();
    new WsMatchingServer().run(args);
  }

  @Override
  public void initialize(Bootstrap<WsMatchingServerConfig> bootstrap) {
    // various custom jersey providers
    bootstrap.addBundle(new CorsBundle());
    // register CoLTerms
    TermFactory.instance().registerTermEnum(ColdpTerm.class);
    // use a custom jackson mapper
    ObjectMapper om = ApiModule.configureMapper(Jackson.newMinimalObjectMapper());
    om.addMixIn(Dataset.class, DatasetSizeMixin.class);
    bootstrap.setObjectMapper(om);
    ApiModule.MAPPER.addMixIn(Dataset.class, DatasetSizeMixin.class);
    // commands
    bootstrap.addCommand(new MatchingServerBuildCmd());
  }

  private abstract class DatasetSizeMixin {
    @JsonProperty(access = JsonProperty.Access.READ_WRITE)
    private Integer size;
  }

  @Override
  public String getName() {
    return "ChecklistBankMatching";
  }

  public String getUserAgent(WsMatchingServerConfig cfg) {
    return getName() + "/" + ObjectUtils.coalesce(cfg.versionString(), "1.0");
  }

  @Override
  public void run(WsMatchingServerConfig cfg, Environment env) throws Exception {
    final JerseyEnvironment j = env.jersey();

    // things which are normaly part of the jersey bundle, but we only want a subset here:
    j.packages(EnumParamConverterProvider.class.getPackage().getName());
    j.packages(CreatedResponseFilter.class.getPackage().getName());
    j.packages(IllegalArgumentExceptionMapper.class.getPackage().getName());
    j.packages(TsvBodyWriter.class.getPackage().getName());

    // name parser
    env.lifecycle().manage(ManagedUtils.from(NameParser.PARSER));

    env.healthChecks().register("name-parser", new NameParserHealthCheck());

    NameIndex nidx = NameIndexFactory.build(cfg.namesIndex, null, AuthorshipNormalizer.INSTANCE);
    env.lifecycle().manage(ManagedUtils.from((Managed) nidx));

    Dataset dataset = readDataset(cfg.matching.datasetJson(cfg.matchingDatasetKey));
    // the store files are prebuilt by MatchingServerBuildCmd and only opened here - there is no database
    UsageMatcher matcher = UsageMatcherFactory.openPersistentMatcher(cfg.matchingDatasetKey, cfg.matching, nidx);
    j.register(new NameParserResource());
    j.register(new life.catalogue.resources.parser.openrefine.NameReconciliationResource(cfg.apiURI, cfg.clbURI));
    j.register(new FixedNameUsageMatchingResource(cfg.matching, dataset, matcher));
    // the identifier and IUCN sources matchingServerBuild joined to the dataset, none if it built none
    MatchingSources sources = MatchingSources.open(MatchingSources.dir(cfg.matching.storageDir));
    env.lifecycle().manage(new io.dropwizard.lifecycle.Managed() {
      @Override
      public void stop() {
        sources.close();
      }
    });
    j.register(new GbifSpeciesMatchResource(dataset, matcher, cfg.gbifChecklistKey, GbifSources.of(sources)));
    j.register(new VersionResource(cfg.versionString(), LocalDateTime.now()));

    cfg.logDirectories();
    if (cfg.mkdirs()) {
      LOG.info("Created config repository directories");
    }
    clearTmp(cfg);
  }

  private void clearTmp(WsMatchingServerConfig cfg) {
    LOG.info("Clear uploadDir dir {}", cfg.matching.uploadDir);
    if (cfg.matching.uploadDir.exists()) {
      try {
        FileUtils.cleanDirectory(cfg.matching.uploadDir);
      } catch (IOException e) {
        LOG.error("Error cleaning upload dir {}", cfg.matching.uploadDir, e);
      }
    }
  }

  private Dataset readDataset(File file) throws IOException {
    if (!file.exists()) {
      throw new FileNotFoundException("Dataset metadata file does not exist: " + file);
    }
    return ColdpMetadataParser
      .readJSON(new FileInputStream(file))
      .get()
      .getDataset();
  }

  @Override
  protected void onFatalError(Throwable t) {
    LOG.error("Fatal startup error", t);
    System.exit(1);
  }
}
