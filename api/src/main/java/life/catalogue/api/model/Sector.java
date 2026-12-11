package life.catalogue.api.model;

import life.catalogue.api.vocab.EntityType;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.api.vocab.TaxonomicStatus;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

import javax.annotation.Nullable;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

import org.apache.commons.lang3.StringUtils;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A taxonomic sector definition within a dataset that is used to assemble the Catalogue of Life.
 * Sectors will also serve to show the taxonomic coverage in the CoL portal.
 * The subject of the sector is the root taxon in the original source dataset.
 * The target is the matching taxon in the assembled catalogue,
 * the subject should be replacing in ATTACH mode which is the default.
 * In MERGE mode the subject taxon itself should be skipped and only its descendants be included if they do
 * not already exist.
 *
 * A sector can be really small and the subject even be a species, but usually it is some higher taxon.
 */
public class Sector extends DatasetScopedEntity<Integer> {
  /**
   * The names the sync settings had as top level properties of the sector JSON before they were nested in settings.
   */
  public static final Set<String> FLAT_SETTINGS = Set.of(
    "ranks", "entities", "nameTypes", "nameFilter", "extinctFilter", "copyAccordingTo", "removeOrdinals",
    "createImplicitNames", "code", "authorshipUpdate", "nameStatusExclusion", "taxonomicStatusExclusion",
    "issueExclusion", "blockedNames", "blockedNamePatterns"
  );
  private SimpleNameLink target;
  private Integer subjectDatasetKey; // the datasetKey the subject belongs to, not the catalogue!
  private SimpleNameLink subject;
  private String originalSubjectId;
  private Rank placeholderRank; // optional placeholder rank for the subject, i.e. children of higher ranks than this will be ignored
  private Mode mode = Sector.Mode.ATTACH;
  private boolean useXRelease = true; // only relevant for HIERARCHY mode when subjectDatasetKey is a project
  private Integer priority; // the lower the higher prio. NULL sorts last
  private Integer syncAttempt;
  private Integer datasetAttempt;
  // what and how to sync, every value optional: null inherits from the matching sector profiles or the built-in
  // default, see SectorSettingsResolver. Stored as one jsonb object, served nested as "settings".
  @NotNull
  @Valid
  private SectorSettings settings = new SectorSettings();
  // other
  private String note;
  @JsonProperty(access = JsonProperty.Access.READ_ONLY)
  private Integer size;
  // flat settings found in the JSON this sector was read from, never stored, copied or serialized
  @JsonIgnore
  private transient Set<String> flatSettings;

  public static enum Mode {
    /**
     * Attach the entire subject and its descendants under its target parent.
     */
    ATTACH,

    /**
     * Unite all descendants of subject under the target taxon, but exclude the subject taxon itself.
     * Does not check for duplicates and create the same name twice if configured to.
     */
    UNION,

    /**
     * Merge all descendants of subject under the target taxon, but exclude the subject taxon itself.
     * This operation will only create new names and try to avoid the creation of duplicates automatically.
     */
    MERGE,

    /**
     * Delegate the higher classification of the project to a target dataset.
     * subjectDatasetKey holds the target (a project, release or external dataset).
     * If it is a project, the latest public (X)Release at sync time is used; the {@link #useXRelease}
     * flag selects between X-Release and plain Release.
     * No subject taxon is needed; the sector's records are tagged with sectorKey for repeatable wipes.
     */
    HIERARCHY
  }

  /**
   * Controls how the authorship of an existing, matched name is updated from the hierarchy source
   * (subject) during a {@link Mode#HIERARCHY} sync. The (secondary) source of the authorship is
   * tracked as an {@link life.catalogue.api.vocab.InfoGroup#AUTHORSHIP} entry on the name's verbatim source.
   */
  public static enum AuthorshipUpdate {
    /** Never change the existing name's authorship. */
    NONE,

    /** Only set the authorship from the source when the existing name has none yet. */
    MISSING,

    /** Always overwrite the existing name's authorship with the source's whenever the source has one. */
    ALWAYS
  }

  public Sector() {
  }

  /**
   * Deep copy constructor
   */
  public Sector(Sector other) {
    super(other);
    this.target = other.target == null ? null : SimpleNameLink.of(other.target);
    this.subjectDatasetKey = other.subjectDatasetKey;
    this.subject = other.subject == null ? null : SimpleNameLink.of(other.subject);
    this.originalSubjectId = other.originalSubjectId;
    this.mode = other.mode;
    this.useXRelease = other.useXRelease;
    this.priority = other.priority;
    this.syncAttempt = other.syncAttempt;
    this.datasetAttempt = other.datasetAttempt;
    this.placeholderRank = other.placeholderRank;
    this.note = other.note;
    this.size = other.size;
    this.settings = SectorSettings.of(other.settings);
  }

  public Integer getSubjectDatasetKey() {
    return subjectDatasetKey;
  }
  
  public void setSubjectDatasetKey(Integer subjectDatasetKey) {
    this.subjectDatasetKey = subjectDatasetKey;
  }
  
  public SimpleNameLink getSubject() {
    return subject;
  }

  /**
   * NPE safe convenience getter to yield the subjects id or null.
   */
  @JsonIgnore
  public String getSubjectID() {
    return subject == null ? null : subject.getId();
  }

  public void setSubject(SimpleNameLink subject) {
    this.subject = subject;
  }

  public String getOriginalSubjectId() {
    return originalSubjectId;
  }

  public void setOriginalSubjectId(String originalSubjectId) {
    this.originalSubjectId = originalSubjectId;
  }

  @JsonIgnore
  public DSID<String> getSubjectAsDSID() {
    return subject == null ? null : DSID.of(subjectDatasetKey, subject.getId());
  }
  
  @JsonIgnore
  public DSID<String> getTargetAsDSID() {
    return target == null ? null : DSID.of(getDatasetKey(), target.getId());
  }
  
  public String getNote() {
    return note;
  }
  
  public void setNote(String note) {
    this.note = note;
  }

  public void addNote(String note) {
    if (!StringUtils.isBlank(note)) {
      if (this.note == null) {
        this.note = note.trim();
      } else {
        this.note = this.note + "; " + note.trim();
      }
    }
  }

  public Mode getMode() {
    return mode;
  }
  
  public void setMode(Mode mode) {
    this.mode = mode;
  }

  public boolean isUseXRelease() {
    return useXRelease;
  }

  public void setUseXRelease(boolean useXRelease) {
    this.useXRelease = useXRelease;
  }

  public Integer getPriority() {
    return priority;
  }

  public void setPriority(Integer priority) {
    this.priority = priority;
  }

  /**
   * @return the last successful sync attempt that created the current data
   */
  public Integer getSyncAttempt() {
    return syncAttempt;
  }

  public void setSyncAttempt(Integer syncAttempt) {
    this.syncAttempt = syncAttempt;
  }

  public Integer getDatasetAttempt() {
    return datasetAttempt;
  }

  public void setDatasetAttempt(Integer datasetAttempt) {
    this.datasetAttempt = datasetAttempt;
  }

  /**
   * The attachment point in the CoL tree, i.e. the CoL parent taxon for the sector root
   */
  public SimpleNameLink getTarget() {
    return target;
  }

  /**
   * NPE safe convenience getter to yield the targets id or null.
   */
  @JsonIgnore
  public String getTargetID() {
    return target == null ? null : target.getId();
  }

  public void setTarget(SimpleNameLink target) {
    this.target = target;
  }

  public Rank getPlaceholderRank() {
    return placeholderRank;
  }

  public void setPlaceholderRank(Rank placeholderRank) {
    this.placeholderRank = placeholderRank;
  }

  /**
   * @return the sync settings of the sector itself, never null
   */
  public SectorSettings getSettings() {
    return settings;
  }

  public void setSettings(@Nullable SectorSettings settings) {
    this.settings = settings == null ? new SectorSettings() : settings;
  }

  public Integer getSize() {
    return size;
  }

  /**
   * Records a sync setting given at the top level of the sector JSON, the shape before settings were nested.
   * Unknown properties are ignored by the API, so a client still sending the old shape would otherwise silently
   * store empty settings. Any other unknown property stays ignored.
   */
  @JsonAnySetter
  void unknownProperty(String name, Object value) {
    if (FLAT_SETTINGS.contains(name)) {
      if (flatSettings == null) {
        flatSettings = new TreeSet<>();
      }
      flatSettings.add(name);
    }
  }

  /**
   * @return the sync settings the JSON of this sector gave at the top level instead of nested in settings, never null
   */
  @JsonIgnore
  public Set<String> getFlatSettings() {
    return flatSettings == null ? Collections.emptySet() : Collections.unmodifiableSet(flatSettings);
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) return true;
    if (!(o instanceof Sector)) return false;
    if (!super.equals(o)) return false;
    Sector sector = (Sector) o;
    return Objects.equals(target, sector.target)
           && Objects.equals(subjectDatasetKey, sector.subjectDatasetKey)
           && Objects.equals(subject, sector.subject)
           && Objects.equals(originalSubjectId, sector.originalSubjectId)
           && placeholderRank == sector.placeholderRank
           && mode == sector.mode
           && useXRelease == sector.useXRelease
           && Objects.equals(priority, sector.priority)
           && Objects.equals(syncAttempt, sector.syncAttempt)
           && Objects.equals(datasetAttempt, sector.datasetAttempt)
           && Objects.equals(settings, sector.settings)
           && Objects.equals(note, sector.note);
  }

  @Override
  public int hashCode() {
    return Objects.hash(super.hashCode(), target, subjectDatasetKey, subject, originalSubjectId, placeholderRank, mode,
      useXRelease, priority, syncAttempt, datasetAttempt, settings, note);
  }

  @Override
  public String toString() {
    return "Sector{" + getId() +
        ", datasetKey=" + getDatasetKey() +
        ", mode=" + mode +
        ", subjectDatasetKey=" + getSubjectDatasetKey() +
        ", subject=" + getSubject() +
        '}';
  }

  public static Sector.Builder newBuilder() {
    return new Sector.Builder();
  }

  public static final class Builder {
    private LocalDateTime created;
    private Integer createdBy;
    private LocalDateTime modified;
    private Integer modifiedBy;
    private Integer datasetKey;
    private Integer id;
    private SimpleNameLink target;
    private Integer subjectDatasetKey;
    private SimpleNameLink subject;
    private String originalSubjectId;
    private Rank placeholderRank;
    private Mode mode;
    private boolean useXRelease = true;
    private Integer priority;
    private Integer syncAttempt;
    private Integer datasetAttempt;
    private SectorSettings settings = new SectorSettings();
    private String note;
    private Integer size;

    private Builder() {
    }

    public Builder created(LocalDateTime created) {
      this.created = created;
      return this;
    }

    public Builder createdBy(Integer createdBy) {
      this.createdBy = createdBy;
      return this;
    }

    public Builder modified(LocalDateTime modified) {
      this.modified = modified;
      return this;
    }

    public Builder modifiedBy(Integer modifiedBy) {
      this.modifiedBy = modifiedBy;
      return this;
    }

    public Builder datasetKey(Integer datasetKey) {
      this.datasetKey = datasetKey;
      return this;
    }

    public Builder id(Integer id) {
      this.id = id;
      return this;
    }

    public Builder target(SimpleNameLink target) {
      this.target = target;
      return this;
    }

    public Builder subjectDatasetKey(Integer subjectDatasetKey) {
      this.subjectDatasetKey = subjectDatasetKey;
      return this;
    }

    public Builder subject(SimpleNameLink subject) {
      this.subject = subject;
      return this;
    }

    public Builder originalSubjectId(String originalSubjectId) {
      this.originalSubjectId = originalSubjectId;
      return this;
    }

    public Builder placeholderRank(Rank placeholderRank) {
      this.placeholderRank = placeholderRank;
      return this;
    }

    public Builder mode(Mode mode) {
      this.mode = mode;
      return this;
    }

    public Builder useXRelease(boolean useXRelease) {
      this.useXRelease = useXRelease;
      return this;
    }

    public Builder priority(Integer priority) {
      this.priority = priority;
      return this;
    }

    public Builder syncAttempt(Integer syncAttempt) {
      this.syncAttempt = syncAttempt;
      return this;
    }

    public Builder datasetAttempt(Integer datasetAttempt) {
      this.datasetAttempt = datasetAttempt;
      return this;
    }

    public Builder code(NomCode code) {
      settings.setCode(code);
      return this;
    }

    public Builder ranks(Set<Rank> ranks) {
      settings.setRanks(ranks);
      return this;
    }

    public Builder entities(Set<EntityType> entities) {
      settings.setEntities(entities);
      return this;
    }

    public Builder nameTypes(Set<NameType> nameTypes) {
      settings.setNameTypes(nameTypes);
      return this;
    }

    public Builder nameStatusExclusion(Set<NomStatus> nameStatusExclusion) {
      settings.setNameStatusExclusion(nameStatusExclusion);
      return this;
    }

    public Builder taxonomicStatusExclusion(Set<TaxonomicStatus> taxonomicStatusExclusion) {
      settings.setTaxonomicStatusExclusion(taxonomicStatusExclusion);
      return this;
    }

    public Builder nameFilter(String nameFilter) {
      settings.setNameFilter(nameFilter);
      return this;
    }

    public Builder copyAccordingTo(Boolean copyAccordingTo) {
      settings.setCopyAccordingTo(copyAccordingTo);
      return this;
    }

    public Builder removeOrdinals(Boolean removeOrdinals) {
      settings.setRemoveOrdinals(removeOrdinals);
      return this;
    }

    public Builder createImplicitNames(Boolean createImplicitNames) {
      settings.setCreateImplicitNames(createImplicitNames);
      return this;
    }

    public Builder authorshipUpdate(AuthorshipUpdate authorshipUpdate) {
      settings.setAuthorshipUpdate(authorshipUpdate);
      return this;
    }

    public Builder copySynonyms(Boolean copySynonyms) {
      settings.setCopySynonyms(copySynonyms);
      return this;
    }

    public Builder foldAutonyms(Boolean foldAutonyms) {
      settings.setFoldAutonyms(foldAutonyms);
      return this;
    }

    public Builder extinctFilter(Boolean extinctFilter) {
      settings.setExtinctFilter(extinctFilter);
      return this;
    }

    public Builder issueExclusion(Set<Issue> issueExclusion) {
      settings.setIssueExclusion(issueExclusion);
      return this;
    }

    public Builder blockedNames(Set<String> blockedNames) {
      settings.setBlockedNames(blockedNames);
      return this;
    }

    public Builder blockedNamePatterns(Set<String> blockedNamePatterns) {
      settings.setBlockedNamePatterns(blockedNamePatterns);
      return this;
    }

    /**
     * Replaces all settings set so far.
     */
    public Builder settings(SectorSettings settings) {
      this.settings = settings == null ? new SectorSettings() : SectorSettings.of(settings);
      return this;
    }

    public Builder note(String note) {
      this.note = note;
      return this;
    }

    public Builder size(Integer size) {
      this.size = size;
      return this;
    }

    public Sector build() {
      Sector sector = new Sector();
      sector.setCreated(created);
      sector.setCreatedBy(createdBy);
      sector.setModified(modified);
      sector.setModifiedBy(modifiedBy);
      sector.setDatasetKey(datasetKey);
      sector.setId(id);
      sector.setTarget(target);
      sector.setSubjectDatasetKey(subjectDatasetKey);
      sector.setSubject(subject);
      sector.setOriginalSubjectId(originalSubjectId);
      sector.setPlaceholderRank(placeholderRank);
      sector.setMode(mode);
      sector.setUseXRelease(useXRelease);
      sector.setPriority(priority);
      sector.setSyncAttempt(syncAttempt);
      sector.setDatasetAttempt(datasetAttempt);
      sector.setSettings(SectorSettings.of(settings));
      sector.setNote(note);
      sector.size = this.size;
      return sector;
    }
  }
}
