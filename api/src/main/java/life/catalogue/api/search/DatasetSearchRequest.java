package life.catalogue.api.search;

import life.catalogue.api.vocab.*;
import life.catalogue.common.date.FuzzyDate;

import org.gbif.dwc.terms.Term;
import org.gbif.nameparser.api.NomCode;

import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.google.common.base.Preconditions;

import jakarta.validation.constraints.Min;
import jakarta.ws.rs.QueryParam;

public class DatasetSearchRequest {
  
  public enum SortBy {
    KEY,
    ALIAS,
    TITLE,
    CREATOR,
    EDITOR,
    PUBLISHER,
    LICENSE,
    ORIGIN,
    TYPE,
    RELEVANCE,
    CREATED,
    MODIFIED,
    IMPORTED,
    ISSUED,
    LAST_IMPORT_ATTEMPT,
    SIZE
  }
  
  @QueryParam("q")
  private String q;

  @QueryParam("alias")
  private String alias;

  @QueryParam("code")
  private NomCode code;

  @Deprecated
  @QueryParam("codeIsNull")
  private boolean codeIsNull;

  /**
   * Filters by private flag.
   */
  @QueryParam("private")
  private Boolean privat;

  /**
   * Optionally include deleted datasets
   */
  @QueryParam("inclDeleted")
  private boolean inclDeleted;

  /**
   * Filters release datasets by their parent project.
   * Automatically also restricts datasets to origin=released.
   * As a special case releasedFrom=COL (key {@link life.catalogue.api.vocab.Datasets#COL}) additionally
   * lists the older COL releases that predate ChecklistBank and were re-imported as EXTERNAL datasets,
   * identified by the COL release alias convention (COLyy[.m][ XR], e.g. COL00, COL19, COL20 XR).
   */
  @QueryParam("releasedFrom")
  private Integer releasedFrom;

  /**
   * Filters datasets to only list those that contribute as a source dataset with at least one sector to a given project.
   */
  @QueryParam("contributesTo")
  private Integer contributesTo;

  /**
   * Filters datasets by having at least one sector with a given source datasetKey.
   * Sectors only exist for managed but also released datasets.
   */
  @QueryParam("hasSourceDataset")
  private Integer hasSourceDataset;

  /**
   * Filters datasets that either have or do not have a GBIF key.
   */
  @QueryParam("hasGbifKey")
  private Boolean hasGbifKey;

  /**
   * Filters datasets that ChecklistBank registered in GBIF, or that it did not.
   */
  @QueryParam("gbifRegistered")
  private Boolean gbifRegistered;

  /**
   * Filters datasets by their gbif dataset UUID.
   */
  @QueryParam("gbifKey")
  private UUID gbifKey;

  /**
   * Filters datasets by their gbif Publisher UUID.
   */
  @QueryParam("gbifPublisherKey")
  private UUID gbifPublisherKey;

  /**
   * Exclude datasets that belong to gbif Publishers.
   */
  @QueryParam("gbifPublisherKeyExclusion")
  private List<UUID> gbifPublisherKeyExclusion;

  /**
   * Filters datasets by their publisher name, matched exactly but case-insensitively.
   */
  @QueryParam("publisher")
  private String publisher;

  /**
   * Filters datasets that have no sector in the given projects dataset key
   */
  @QueryParam("withoutSectorInProject")
  private Integer withoutSectorInProject;

  /**
   * Filters datasets by their last import state
   */
  @QueryParam("lastImportState")
  private JobStatus lastImportState;

  /**
   * Filters datasets by having the given editor key authorized.
   */
  @QueryParam("editor")
  private Integer editor;

  /**
   * Filters datasets by having the given reviewer key authorized.
   */
  @QueryParam("reviewer")
  private Integer reviewer;

  @QueryParam("origin")
  private List<DatasetOrigin> origin;

  @QueryParam("type")
  private List<DatasetType> type;

  @QueryParam("license")
  private List<License> license;

  @QueryParam("group")
  private List<TaxGroup> group;

  @QueryParam("rowType")
  private List<Term> rowType;

  @QueryParam("modified")
  private LocalDate modified;

  @QueryParam("modifiedBefore")
  private LocalDate modifiedBefore;

  /**
   * Filters datasets by the user key that has last modified the dataset.
   */
  @QueryParam("modifiedBy")
  private Integer modifiedBy;

  @QueryParam("created")
  private LocalDate created;

  @QueryParam("createdBefore")
  private LocalDate createdBefore;

  /**
   * Filters datasets by the user key that has created the dataset.
   */
  @QueryParam("createdBy")
  private Integer createdBy;

  @QueryParam("issued")
  private FuzzyDate issued;

  @QueryParam("issuedBefore")
  private FuzzyDate issuedBefore;

  @Min(0)
  @QueryParam("minSize")
  private Integer minSize;

  @QueryParam("sortBy")
  private SortBy sortBy;
  
  @QueryParam("reverse")
  private boolean reverse = false;
  
  public static DatasetSearchRequest byQuery(String query) {
    DatasetSearchRequest q = new DatasetSearchRequest();
    q.q = query;
    return q;
  }
  
  public String getQ() {
    return q;
  }
  
  public void setQ(String q) {
    this.q = q;
  }

  public String getAlias() {
    return alias;
  }

  public void setAlias(String alias) {
    this.alias = alias;
  }

  public Boolean isPrivat() {
    return privat;
  }

  public void setPrivat(Boolean privat) {
    this.privat = privat;
  }

  public boolean isInclDeleted() {
    return inclDeleted;
  }

  public void setInclDeleted(boolean inclDeleted) {
    this.inclDeleted = inclDeleted;
  }

  public Integer getMinSize() {
    return minSize;
  }

  public void setMinSize(Integer minSize) {
    this.minSize = minSize;
  }

  public NomCode getCode() {
    return code;
  }
  
  public void setCode(NomCode code) {
    this.code = code;
  }

  public boolean isCodeIsNull() {
    return codeIsNull;
  }

  public void setCodeIsNull(boolean codeIsNull) {
    this.codeIsNull = codeIsNull;
  }

  public Integer getContributesTo() {
    return contributesTo;
  }
  
  public void setContributesTo(Integer contributesTo) {
    this.contributesTo = contributesTo;
  }

  public Integer getReleasedFrom() {
    return releasedFrom;
  }

  public void setReleasedFrom(Integer releasedFrom) {
    this.releasedFrom = releasedFrom;
  }

  public Boolean getHasGbifKey() {
    return hasGbifKey;
  }

  public void setHasGbifKey(Boolean hasGbifKey) {
    this.hasGbifKey = hasGbifKey;
  }

  public Boolean getGbifRegistered() {
    return gbifRegistered;
  }

  public void setGbifRegistered(Boolean gbifRegistered) {
    this.gbifRegistered = gbifRegistered;
  }

  public UUID getGbifKey() {
    return gbifKey;
  }

  public void setGbifKey(UUID gbifKey) {
    this.gbifKey = gbifKey;
  }

  public UUID getGbifPublisherKey() {
    return gbifPublisherKey;
  }

  public void setGbifPublisherKey(UUID gbifPublisherKey) {
    this.gbifPublisherKey = gbifPublisherKey;
  }

  public List<UUID> getGbifPublisherKeyExclusion() {
    return gbifPublisherKeyExclusion;
  }

  public void setGbifPublisherKeyExclusion(List<UUID> gbifPublisherKeyExclusion) {
    this.gbifPublisherKeyExclusion = gbifPublisherKeyExclusion;
  }

  public String getPublisher() {
    return publisher;
  }

  public void setPublisher(String publisher) {
    this.publisher = publisher;
  }

  public Integer getWithoutSectorInProject() {
    return withoutSectorInProject;
  }

  public void setWithoutSectorInProject(Integer withoutSectorInProject) {
    this.withoutSectorInProject = withoutSectorInProject;
  }

  public JobStatus getLastImportState() {
    return lastImportState;
  }

  public void setLastImportState(JobStatus lastImportState) {
    this.lastImportState = lastImportState;
  }

  public Integer getEditor() {
    return editor;
  }

  public void setEditor(Integer editor) {
    this.editor = editor;
  }

  public Integer getReviewer() {
    return reviewer;
  }

  public void setReviewer(Integer reviewer) {
    this.reviewer = reviewer;
  }

  public Integer getModifiedBy() {
    return modifiedBy;
  }

  public void setModifiedBy(Integer modifiedBy) {
    this.modifiedBy = modifiedBy;
  }

  public Integer getHasSourceDataset() {
    return hasSourceDataset;
  }

  public void setHasSourceDataset(Integer hasSourceDataset) {
    this.hasSourceDataset = hasSourceDataset;
  }

  public List<Term> getRowType() {
    return rowType;
  }

  public void setRowType(List<Term> rowType) {
    this.rowType = rowType;
  }

  public List<DatasetType> getType() {
    return type;
  }

  public void setType(List<DatasetType> type) {
    this.type = type;
  }

  public List<License> getLicense() {
    return license;
  }

  public void setLicense(List<License> license) {
    this.license = license;
  }

  public List<TaxGroup> getGroup() {
    return group;
  }

  public void setGroup(List<TaxGroup> group) {
    this.group = group;
  }

  public List<DatasetOrigin> getOrigin() {
    return origin;
  }
  
  public void setOrigin(List<DatasetOrigin> origin) {
    this.origin = origin;
  }
  
  public LocalDate getModified() {
    return modified;
  }
  
  public void setModified(LocalDate modified) {
    this.modified = modified;
  }

  public LocalDate getModifiedBefore() {
    return modifiedBefore;
  }

  public void setModifiedBefore(LocalDate modifiedBefore) {
    this.modifiedBefore = modifiedBefore;
  }

  public FuzzyDate getIssued() {
    return issued;
  }

  public void setIssued(FuzzyDate issued) {
    this.issued = issued;
  }

  public FuzzyDate getIssuedBefore() {
    return issuedBefore;
  }

  public void setIssuedBefore(FuzzyDate issuedBefore) {
    this.issuedBefore = issuedBefore;
  }

  public LocalDate getCreated() {
    return created;
  }

  public void setCreated(LocalDate created) {
    this.created = created;
  }

  public LocalDate getCreatedBefore() {
    return createdBefore;
  }

  public void setCreatedBefore(LocalDate createdBefore) {
    this.createdBefore = createdBefore;
  }

  public Integer getCreatedBy() {
    return createdBy;
  }

  public void setCreatedBy(Integer createdBy) {
    this.createdBy = createdBy;
  }

  public SortBy getSortBy() {
    return sortBy;
  }
  
  public void setSortBy(SortBy sortBy) {
    this.sortBy = Preconditions.checkNotNull(sortBy);
  }
  
  public boolean isReverse() {
    return reverse;
  }
  
  public void setReverse(boolean reverse) {
    this.reverse = reverse;
  }

  public boolean hasFilter() {
    return q != null ||
      alias != null ||
      code != null ||
      codeIsNull ||
      privat != null ||
      releasedFrom != null ||
      contributesTo != null ||
      hasSourceDataset != null ||
      hasGbifKey != null ||
      gbifRegistered != null ||
      gbifKey != null ||
      gbifPublisherKey != null ||
      (gbifPublisherKeyExclusion != null && !gbifPublisherKeyExclusion.isEmpty()) ||
      publisher != null ||
      lastImportState != null ||
      editor != null ||
      reviewer != null ||
      (origin != null && !origin.isEmpty()) ||
      (type != null && !type.isEmpty()) ||
      (license != null && !license.isEmpty()) ||
      (group != null && !group.isEmpty()) ||
      (rowType != null && !rowType.isEmpty()) ||
      modified != null ||
      modifiedBefore != null ||
      modifiedBy != null ||
      created != null ||
      createdBefore != null ||
      createdBy != null ||
      issued != null ||
      issuedBefore != null ||
      minSize != null;
  }
  /**
   * Chronological order, first created comes first
   */
  public void setSortByReverseCreated() {
    sortBy = SortBy.CREATED;
    reverse = true;
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof DatasetSearchRequest)) return false;

    DatasetSearchRequest that = (DatasetSearchRequest) o;
    return codeIsNull == that.codeIsNull &&
      reverse == that.reverse &&
      Objects.equals(q, that.q) &&
      Objects.equals(alias, that.alias) &&
      code == that.code &&
      Objects.equals(privat, that.privat) &&
      inclDeleted == that.inclDeleted &&
      Objects.equals(releasedFrom, that.releasedFrom) &&
      Objects.equals(contributesTo, that.contributesTo) &&
      Objects.equals(hasSourceDataset, that.hasSourceDataset) &&
      Objects.equals(hasGbifKey, that.hasGbifKey) &&
      Objects.equals(gbifRegistered, that.gbifRegistered) &&
      Objects.equals(gbifKey, that.gbifKey) &&
      Objects.equals(gbifPublisherKey, that.gbifPublisherKey) &&
      Objects.equals(gbifPublisherKeyExclusion, that.gbifPublisherKeyExclusion) &&
      Objects.equals(publisher, that.publisher) &&
      Objects.equals(withoutSectorInProject, that.withoutSectorInProject) &&
      lastImportState == that.lastImportState &&
      Objects.equals(editor, that.editor) &&
      Objects.equals(reviewer, that.reviewer) &&
      Objects.equals(origin, that.origin) &&
      Objects.equals(type, that.type) &&
      Objects.equals(license, that.license) &&
      Objects.equals(group, that.group) &&
      Objects.equals(rowType, that.rowType) &&
      Objects.equals(modified, that.modified) &&
      Objects.equals(modifiedBefore, that.modifiedBefore) &&
      Objects.equals(modifiedBy, that.modifiedBy) &&
      Objects.equals(created, that.created) &&
      Objects.equals(createdBefore, that.createdBefore) &&
      Objects.equals(createdBy, that.createdBy) &&
      Objects.equals(issued, that.issued) &&
      Objects.equals(issuedBefore, that.issuedBefore) &&
      Objects.equals(minSize, that.minSize) &&
      sortBy == that.sortBy;
  }

  @Override
  public int hashCode() {
    return Objects.hash(q, alias, code, codeIsNull, privat, inclDeleted, releasedFrom, contributesTo, hasSourceDataset, hasGbifKey, gbifRegistered, gbifKey, gbifPublisherKey, gbifPublisherKeyExclusion, publisher, withoutSectorInProject, lastImportState, editor, reviewer, origin, type, license, group, rowType, modified, modifiedBefore, modifiedBy, created, createdBefore, createdBy, issued, issuedBefore, minSize, sortBy, reverse);
  }
}
