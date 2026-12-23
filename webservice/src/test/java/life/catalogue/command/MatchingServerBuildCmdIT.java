package life.catalogue.command;

import life.catalogue.junit.TestDataRule;
import life.catalogue.matching.sources.MatchingSources;

import java.io.File;

import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 *
 */
public class MatchingServerBuildCmdIT extends CmdTestBase {

  public MatchingServerBuildCmdIT() {
    super(MatchingServerBuildCmd::new, TestDataRule.apple(), "config-matcher-test.yaml", false);
  }

  @Before
  public void init() {
  }

  @Test
  public void testBuild() throws Exception {
    assertTrue(run("matchingServerBuild", "--delete", "--key", Integer.toString(TestDataRule.APPLE.key)).isEmpty());
    // the default sources do not exist in the test db, only the main dataset gives its environments
    try (var sources = MatchingSources.open(MatchingSources.dir(new File("/tmp/col/matcher")))) {
      assertNotNull(sources.main());
      assertEquals((int) TestDataRule.APPLE.key, (int) sources.main().clbDatasetKey);
      assertTrue(sources.identifierSources().isEmpty());
    }
  }

}