package life.catalogue;

import life.catalogue.common.io.Resources;
import life.catalogue.config.MatchingConfig;
import life.catalogue.db.PgConfig;
import life.catalogue.dw.cors.CorsBundleConfiguration;
import life.catalogue.dw.cors.CorsConfiguration;
import life.catalogue.matching.nidx.NamesIndexConfig;
import life.catalogue.matching.sources.MatchingSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import javax.annotation.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.annotation.JsonIgnore;

import io.dropwizard.core.Configuration;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;


public class WsMatchingServerConfig extends Configuration implements CorsBundleConfiguration {
  private static final Logger LOG = LoggerFactory.getLogger(WsMatchingServerConfig.class);

  public Properties version;

  @Valid
  @Nullable
  public PgConfig db;

  @Valid
  @NotNull
  public CorsConfiguration cors = new CorsConfiguration();

  @Valid
  @NotNull
  public NamesIndexConfig namesIndex = new NamesIndexConfig();

  /**
   * The dataset
   */
  @Min(1)
  public int matchingDatasetKey;

  @Valid
  @NotNull
  public MatchingConfig matching = new MatchingConfig();

  /**
   * The GBIF checklist key the GBIF compatible /match/gbif service answers for.
   * Defaults to the gbifKey of the matching dataset, which a release usually lacks - the COL checklist key
   * belongs to the project, not to its releases.
   */
  @Nullable
  public UUID gbifChecklistKey;

  /**
   * The datasets matchingServerBuild joins to the matching dataset, by their CLB dataset key, to resolve the ids of
   * the GBIF species match and give its IUCN categories. The entry without a key is the matching dataset itself.
   * Null for the bundled defaults, see {@link MatchingSource#defaults()}, an empty list for none.
   */
  @Valid
  @Nullable
  public List<MatchingSource> gbifSources;

  /**
   * The threads matchingServerBuild matches the names of a source with.
   */
  @Min(1)
  public int gbifSourceThreads = Math.max(1, Runtime.getRuntime().availableProcessors() - 1);

  @NotNull
  public URI clbURI = URI.create("https://www.checklistbank.org");

  public URI apiURI;

  @Override
  @JsonIgnore
  public CorsConfiguration getCorsConfiguration() {
    return cors;
  }

  public WsMatchingServerConfig() {
    try {
      version = new Properties();
      version.load(Resources.reader("version/git.properties"));
    } catch (Exception e) {
      LOG.warn("Failed to load versions properties: {}", e.getMessage());
      version = null;
    }
  }

  /**
   * Makes sure all configured directories do actually exist and create them if missing
   * @return true if at least one dir was newly created
   */
  public boolean mkdirs() {
    return matching.mkdirs();
  }

  public void logDirectories() {
    LOG.info("Use matcher storage directory {}", matching.storageDir);
    LOG.info("Use matcher upload directory {}", matching.uploadDir);
  }

  /**
   * @return the configured sources, the defaults if there are none configured
   */
  public List<MatchingSource> gbifSources() {
    if (gbifSources != null) {
      return gbifSources;
    }
    try {
      return MatchingSource.defaults();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to read the default GBIF matching sources", e);
    }
  }

  public String versionString() {
    if (version != null) {
      String datetime = version.getProperty("git.commit.time").substring(0, 10);
      return version.getProperty("git.commit.id.abbrev") + " " + datetime;
    }
    return null;
  }
}
