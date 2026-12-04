package life.catalogue.release;

import life.catalogue.api.vocab.DatasetType;
import life.catalogue.common.io.Resources;
import life.catalogue.common.util.YamlUtils;

import org.apache.commons.io.FileUtils;
import org.gbif.nameparser.api.Rank;

import java.io.File;
import java.net.URI;
import java.nio.charset.StandardCharsets;

import org.junit.Before;
import org.junit.Ignore;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * WARNING !!!
 * These test make use of some production configurations and need to be adjusted if these change considerably!
 * Failing tests will be reported to slack and there is a dedicated jenkins job for this test: https://builds.gbif.org/job/col-release-configs/
 */
@Ignore("temp only for annual release")
public class ReleaseConfigTest {

  @Before
  public void init() {
    YamlUtils.setFailOnUnknownProperties(true);
  }

  @Test
  public void testCfgBase() throws Exception {
    var cfg = ProjectRelease.loadConfig(ProjectReleaseConfig.class, URI.create("https://catalogueoflife.github.io/data/release-config.yaml"), true);

    assertNotNull(cfg);
    assertNotNull(cfg.metadata.alias);
    // we also allow the annual alias without the month, optionally marked as the base release
    if (!cfg.metadata.alias.equals("COL{date,yy}") && !cfg.metadata.alias.equals("COL{date,yy} BR")) {
      assertEquals("COL{date,yy.M}", cfg.metadata.alias);
    }
    assertNotNull(cfg.metadata.title);
    assertNotNull(cfg.metadata.description);
    assertNotNull(cfg.metadata.publisher);
    assertNotNull(cfg.metadata.contact);
    assertTrue(cfg.metadata.creator.size() > 10);
    assertTrue(cfg.metadata.additionalCreators.size() > 20);
    assertTrue(cfg.metadata.addSourceAuthors);
    assertNull(cfg.metadata.authorSourceExclusion);
  }

  @Test
  public void testCfgXR() throws Exception {
    var cfg = ProjectRelease.loadConfig(XReleaseConfig.class, URI.create("https://catalogueoflife.github.io/data/xrelease/xrelease-config.yaml"), true);

    assertNotNull(cfg);
    assertNotNull(cfg.basionymExclusions);
    assertNotNull(cfg.enforceUnique);
    assertTrue(cfg.enforceUnique.containsKey(Rank.GENUS));
    assertTrue(cfg.homotypicConsolidation);
    assertTrue(cfg.sourceDatasetExclusion.contains(6675));
    // we also allow the annual alias without the month
    if (!cfg.metadata.alias.equals("COL{date,yy} XR")) {
      assertEquals("COL{date,yy.M} XR", cfg.metadata.alias);
    }
    assertNotNull(cfg.metadata.title);
    assertNotNull(cfg.metadata.description);
    assertNotNull(cfg.metadata.publisher);
    assertNotNull(cfg.metadata.contact);
    assertTrue(cfg.metadata.creator.size() > 10);
    assertTrue(cfg.metadata.additionalCreators.size() > 20);
    assertTrue(cfg.metadata.addSourceAuthors);
    assertTrue(cfg.metadata.authorSourceExclusion.contains(DatasetType.ARTICLE));
    assertFalse(cfg.decisions.isEmpty());
  }
}