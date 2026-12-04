package life.catalogue.api.model;

import java.time.OffsetDateTime;
import java.util.Objects;

/**
 * The time a version was live, served by GET /version/history.
 * A period can stand for several deploys: those live only briefly are folded into the one that followed them, so
 * liveSince is when the window opened, the first of its deploys, while the commit is the one that stayed.
 */
public class DeployPeriod {
  private String commitId;
  private OffsetDateTime commitTime;
  private String buildVersion;
  private OffsetDateTime liveSince;
  private OffsetDateTime liveUntil;
  private int deploys = 1;

  public DeployPeriod() {
  }

  public DeployPeriod(String commitId, OffsetDateTime commitTime, String buildVersion,
                      OffsetDateTime liveSince, OffsetDateTime liveUntil, int deploys) {
    this.commitId = commitId;
    this.commitTime = commitTime;
    this.buildVersion = buildVersion;
    this.liveSince = liveSince;
    this.liveUntil = liveUntil;
    this.deploys = deploys;
  }

  public String getCommitId() {
    return commitId;
  }

  public void setCommitId(String commitId) {
    this.commitId = commitId;
  }

  public OffsetDateTime getCommitTime() {
    return commitTime;
  }

  public void setCommitTime(OffsetDateTime commitTime) {
    this.commitTime = commitTime;
  }

  public String getBuildVersion() {
    return buildVersion;
  }

  public void setBuildVersion(String buildVersion) {
    this.buildVersion = buildVersion;
  }

  /**
   * @return when the first deploy of this period took over
   */
  public OffsetDateTime getLiveSince() {
    return liveSince;
  }

  public void setLiveSince(OffsetDateTime liveSince) {
    this.liveSince = liveSince;
  }

  /**
   * @return when the next period began, null while this one is live
   */
  public OffsetDateTime getLiveUntil() {
    return liveUntil;
  }

  public void setLiveUntil(OffsetDateTime liveUntil) {
    this.liveUntil = liveUntil;
  }

  /**
   * @return the number of deploys folded into this period, 1 for a single one
   */
  public int getDeploys() {
    return deploys;
  }

  public void setDeploys(int deploys) {
    this.deploys = deploys;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) return true;
    if (!(o instanceof DeployPeriod that)) return false;
    return deploys == that.deploys && Objects.equals(commitId, that.commitId) && Objects.equals(commitTime, that.commitTime)
      && Objects.equals(buildVersion, that.buildVersion) && Objects.equals(liveSince, that.liveSince)
      && Objects.equals(liveUntil, that.liveUntil);
  }

  @Override
  public int hashCode() {
    return Objects.hash(commitId, commitTime, buildVersion, liveSince, liveUntil, deploys);
  }

  @Override
  public String toString() {
    return "DeployPeriod{" + commitId + " " + liveSince + " - " + liveUntil + ", " + deploys + " deploys}";
  }
}
