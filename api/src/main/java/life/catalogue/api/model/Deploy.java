package life.catalogue.api.model;

import java.time.LocalDateTime;
import java.util.Objects;

/**
 * One version a ChecklistBank database was served with, recorded by the rw server at the blue-green switch of a deploy.
 * All times are UTC.
 */
public class Deploy {
  private Integer id;
  private LocalDateTime started;
  private String commitId;
  private LocalDateTime commitTime;
  private String buildVersion;

  public Deploy() {
  }

  public Deploy(LocalDateTime started, String commitId, LocalDateTime commitTime, String buildVersion) {
    this.started = started;
    this.commitId = commitId;
    this.commitTime = commitTime;
    this.buildVersion = buildVersion;
  }

  public Integer getId() {
    return id;
  }

  public void setId(Integer id) {
    this.id = id;
  }

  /**
   * @return when the deploy took over, in UTC
   */
  public LocalDateTime getStarted() {
    return started;
  }

  public void setStarted(LocalDateTime started) {
    this.started = started;
  }

  /**
   * @return the full git commit sha
   */
  public String getCommitId() {
    return commitId;
  }

  public void setCommitId(String commitId) {
    this.commitId = commitId;
  }

  /**
   * @return the commit time in UTC
   */
  public LocalDateTime getCommitTime() {
    return commitTime;
  }

  public void setCommitTime(LocalDateTime commitTime) {
    this.commitTime = commitTime;
  }

  /**
   * @return the maven version of the build, a SNAPSHOT for anything deployed from master
   */
  public String getBuildVersion() {
    return buildVersion;
  }

  public void setBuildVersion(String buildVersion) {
    this.buildVersion = buildVersion;
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) return true;
    if (!(o instanceof Deploy that)) return false;
    return Objects.equals(id, that.id) && Objects.equals(started, that.started) && Objects.equals(commitId, that.commitId)
      && Objects.equals(commitTime, that.commitTime) && Objects.equals(buildVersion, that.buildVersion);
  }

  @Override
  public int hashCode() {
    return Objects.hash(id, started, commitId, commitTime, buildVersion);
  }

  @Override
  public String toString() {
    return "Deploy{" + commitId + " at " + started + '}';
  }
}
