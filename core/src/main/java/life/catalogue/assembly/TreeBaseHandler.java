package life.catalogue.assembly;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.*;
import life.catalogue.common.collection.CollectionUtils;
import life.catalogue.common.lang.InterruptedRuntimeException;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.common.tax.LatinNumerals;
import life.catalogue.dao.CopyUtil;
import life.catalogue.dao.ReferenceDao;
import life.catalogue.dao.TypeMaterialIds;
import life.catalogue.db.mapper.*;
import life.catalogue.matching.Equality;
import life.catalogue.matching.NameValidator;
import life.catalogue.matching.authorship.AuthorComparator;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.matching.nidx.NameIndexImpl;
import life.catalogue.parser.NameParser;
import life.catalogue.release.UsageIdGen;

import org.gbif.nameparser.api.*;

import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import javax.annotation.Nullable;

import org.apache.ibatis.session.ExecutorType;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.base.Joiner;
import com.google.common.base.Preconditions;
import com.google.common.collect.ImmutableList;

import static life.catalogue.api.util.ObjectUtils.coalesce;
import static life.catalogue.common.lang.Exceptions.interruptIfCancelled;

public abstract class TreeBaseHandler implements TreeHandler {
  private static final Logger LOG = LoggerFactory.getLogger(TreeBaseHandler.class);
  protected final Set<EntityType> entities;
  protected final boolean syncNames;
  protected final boolean syncTaxa;
  protected final boolean syncSynonyms;
  protected final boolean syncReferences;
  protected final Set<Rank> ranks;
  protected final Pattern nameFilter; // compiled sector.nameFilter regex, or null
  // names and source issues the sector or its profiles exclude
  private final NameBlocklist blocklist;
  private final Set<Issue> issueExclusion;
  protected static List<Rank> IMPLICITS = ImmutableList.of(Rank.GENUS, Rank.SUBGENUS, Rank.SPECIES);
  protected final List<Rank> implicitRanks = new ArrayList<>();

  protected final int targetDatasetKey;
  protected final DSID<String> targetKey; // key to some target usage that can be reused
  protected final int user;
  protected final Sector sector;
  protected final Dataset source;
  protected final SectorImport state;
  protected final Map<String, EditorialDecision> decisions;
  protected final NameIndex nameIndex;
  protected final SqlSession session;
  protected final SqlSession batchSession;
  protected final VerbatimSourceMapper vsm;
  protected final NameMatchMapper nmm;
  protected final ReferenceMapper rm;
  protected final TaxonMapper tm;
  protected final NameMapper nm;
  protected final NameUsageMapper num;
  // for reading only:
  protected final NameUsageMapper numRO;
  protected final VerbatimRecordMapper vrmRO;
  protected final Usage targetUsage;
  protected final Taxon target;
  // tracker
  protected final Set<String> ignoredTaxa = new HashSet<>(); // usageIDs of skipped accepted names only
  // id generators
  protected final Supplier<String> nameIdGen;
  protected final UsageIdGen usageIdGen;
  // ids the usages of the sector had before the sync deleted them, null if there is nothing to reuse
  private @Nullable PreviousUsageIds previousIds;
  protected final Supplier<String> typeMaterialIdGen;
  // copies of source type specimens, so a specimen typifying several names is copied once
  protected final TypeMaterialIds typeMaterialIds;
  protected int vsIdGen;
  // counter
  protected final Map<IgnoreReason, Integer> ignoredCounter = new EnumMap<>(IgnoreReason.class);
  // implicit name relations to be created at the end, an accepted name can have several original spellings
  protected final Map<NomRelType, Set<NameIdPair>> nameRelsToBeCreated = new HashMap<>();
  protected record NameIdPair(String nameId, String relatedNameId) {}
  private final Map<String, String> refIds = new HashMap<>();
  // see sectorRefsByCitation(), loaded lazily
  private Map<String, String> sectorRefsByCitation;
  // source usage id -> target usage id of all usages created or updated by this sync
  protected final Map<String, String> usageIds = new HashMap<>();
  // source name id -> target name id of all names created by this sync. See targetNameId()
  protected final Map<String, String> nameIds = new HashMap<>();
  // from name to related name with given type

  protected final AuthorComparator authComp;
  // true if the project has Setting.UNAVAILABLE_BARE_NAMES on, see useUnavailableBareNames()
  private boolean unavailableBareNames;
  // whether this sector is the one of its source to copy the unavailable bare names. Decided when first needed
  private Boolean copiesBareNames;
  protected int bareNameCounter = 0;
  protected int sCounter = 0;
  protected int tCounter = 0;
  protected int decisionCounter = 0;

  public TreeBaseHandler(int targetDatasetKey, Map<String, EditorialDecision> decisions, SqlSessionFactory factory, NameIndex nameIndex,
                         int user, Sector sector, SectorImport state,
                         Supplier<String> nameIdGen, Supplier<String> typeMaterialIdGen, UsageIdGen usageIdGen) {
    this.targetDatasetKey = targetDatasetKey;
    this.targetKey = DSID.root(targetDatasetKey);
    this.user = user;
    this.sector = Preconditions.checkNotNull(sector, "Sector required");
    this.state = state;
    this.decisions = decisions;
    this.nameIndex = nameIndex;
    this.nameIdGen = nameIdGen;
    this.usageIdGen = usageIdGen;
    this.typeMaterialIdGen = typeMaterialIdGen;
    this.typeMaterialIds = new TypeMaterialIds(typeMaterialIdGen);
    // same construction as UsageMatcher: reuse the names index own comparator when available so
    // author matching, used to tell bare names apart, behaves identically
    this.authComp = nameIndex instanceof NameIndexImpl
      ? ((NameIndexImpl) nameIndex).getAuthComp()
      : new AuthorComparator(AuthorshipNormalizer.INSTANCE);
    this.entities = new HashSet<>(Preconditions.checkNotNull(sector.getSettings().getEntities(), "Sector entities required"));
    LOG.info("Include entities: {}", Joiner.on(", ").join(entities));
    syncNames = entities.contains(EntityType.NAME) || entities.contains(EntityType.NAME_USAGE);
    syncTaxa = entities.contains(EntityType.TAXON) || entities.contains(EntityType.NAME_USAGE);
    syncSynonyms = entities.contains(EntityType.SYNONYM) || entities.contains(EntityType.NAME_USAGE);
    syncReferences = entities.contains(EntityType.REFERENCE);

    if (sector.getSettings().getNameTypes() != null && !sector.getSettings().getNameTypes().isEmpty())  {
      LOG.info("Include only name types: {}", Joiner.on(", ").join(sector.getSettings().getNameTypes()));
    }

    if (sector.getSettings().getNameStatusExclusion() != null && !sector.getSettings().getNameStatusExclusion().isEmpty())  {
      LOG.info("Exclude name status: {}", Joiner.on(", ").join(sector.getSettings().getNameStatusExclusion()));
    }

    if (sector.getSettings().getTaxonomicStatusExclusion() != null && !sector.getSettings().getTaxonomicStatusExclusion().isEmpty())  {
      LOG.info("Exclude taxonomic status: {}", Joiner.on(", ").join(sector.getSettings().getTaxonomicStatusExclusion()));
    }

    Pattern filter = null;
    if (sector.getSettings().getNameFilter() != null && !sector.getSettings().getNameFilter().isBlank()) {
      try {
        filter = Pattern.compile(sector.getSettings().getNameFilter());
      } catch (PatternSyntaxException e) {
        throw new IllegalArgumentException("Invalid sector name filter regex '" + sector.getSettings().getNameFilter() + "': " + e.getMessage(), e);
      }
      LOG.info("Include only names matching regex: {}", sector.getSettings().getNameFilter());
    }
    this.nameFilter = filter;

    this.blocklist = new NameBlocklist(sector.getSettings().getBlockedNames(), sector.getSettings().getBlockedNamePatterns());
    this.issueExclusion = sector.getSettings().getIssueExclusion() == null ? Set.of() : Set.copyOf(sector.getSettings().getIssueExclusion());
    if (!blocklist.isEmpty() || !issueExclusion.isEmpty()) {
      LOG.info("Exclude blocked names {} {} and names with issues {}", sector.getSettings().getBlockedNames(), sector.getSettings().getBlockedNamePatterns(), issueExclusion);
    }

    this.ranks = Preconditions.checkNotNull(sector.getSettings().getRanks(), "Sector ranks required");
    if (ranks.size() < Rank.values().length) {
      LOG.info("Consider only ranks: {}", Joiner.on(", ").join(ranks));
    }

    if (!Boolean.FALSE.equals(sector.getSettings().getCreateImplicitNames())) {
      for (Rank r : IMPLICITS) {
        if (!ranks.isEmpty() && ranks.contains(r)) {
          implicitRanks.add(r);
        }
      }
      LOG.info("Create implicit taxa for ranks {}", Joiner.on(", ").join(implicitRanks));
    } else {
      LOG.info("Do not create implicit names");
    }

    // we open up a separate batch session that we can write to so we do not disturb the open main cursor for processing with this handler
    // Both are pooled connections: a constructor that fails after opening them must close them, nobody else can.
    SqlSession readSession = null;
    SqlSession writeSession = null;
    try {
      readSession = factory.openSession(true);
      numRO = readSession.getMapper(NameUsageMapper.class);
      vrmRO = readSession.getMapper(VerbatimRecordMapper.class);
      // load target taxon
      target = readSession.getMapper(TaxonMapper.class).get(targetKey.id(sector.getTargetID()));
      targetUsage = usage(target, null, null);
      // load source dataset
      source = readSession.getMapper(DatasetMapper.class).get(sector.getSubjectDatasetKey());

      // writes only
      writeSession = factory.openSession(ExecutorType.BATCH, false);
      vsm = writeSession.getMapper(VerbatimSourceMapper.class);
      rm = writeSession.getMapper(ReferenceMapper.class);
      tm = writeSession.getMapper(TaxonMapper.class);
      nm = writeSession.getMapper(NameMapper.class);
      nmm= writeSession.getMapper(NameMatchMapper.class);
      num= writeSession.getMapper(NameUsageMapper.class);

      // update verbatim source id generator - use current max
      vsIdGen=vsm.getMaxID(targetDatasetKey)+1;
      LOG.info("Start new verbatim source ids from {}", vsIdGen);

    } catch (RuntimeException | Error e) {
      closeQuietly(writeSession);
      closeQuietly(readSession);
      throw e;
    }
    session = readSession;
    batchSession = writeSession;
  }

  /**
   * Closes both sessions without committing, the second even if closing the first fails.
   * Subclasses whose constructor fails after this one completed must call it, as the handler is never closed then.
   */
  protected void closeSessions() {
    closeQuietly(batchSession);
    closeQuietly(session);
  }

  private static void closeQuietly(@Nullable SqlSession s) {
    if (s != null) {
      try {
        s.close();
      } catch (RuntimeException e) {
        LOG.warn("Failed to close sql session", e);
      }
    }
  }

  /**
   * Commits both sessions and closes them, also when a commit fails.
   */
  protected void commitAndCloseSessions() {
    try {
      session.commit();
      batchSession.commit();
    } finally {
      closeSessions();
    }
  }

  @Override
  public Throwable lastException() {
    return null;
  }

  protected ModifiedUsage processCommon(NameUsageBase nu) {
    ModifiedUsage mod;
    // make rank non null
    if (nu.getName().getRank() == null) nu.getName().setRank(Rank.UNRANKED);
    // sector defaults before we apply a specific decision
    if (sector.getSettings().getCode() != null && sector.getSettings().getCode() != nu.getName().getCode()) {
      nu.getName().setCode(sector.getSettings().getCode());
      // the code drives rank-marker rendering (e.g. the subsp. marker is dropped for zoological
      // names), so rebuild the cached scientificName to reflect the sector's code
      nu.getName().rebuildScientificName();
    }
    // remove accordingTo?
    if (!Boolean.TRUE.equals(sector.getSettings().getCopyAccordingTo())) {
      nu.setAccordingToId(null);
      nu.setAccordingTo(null);
    }
    if (Boolean.TRUE.equals(sector.getSettings().getRemoveOrdinals()) && nu.isTaxon()) {
      ((Taxon)nu).setOrdinal(null);
    }
    // inherited updates
    if (nu.isTaxon()) {
      applyInheritedDecisions((Taxon) nu, nu.getParentId());
    }
    // decisions
    var dec = decisions.get(nu.getId());
    if (dec != null) {
      mod = applyDecision(nu, dec);
      nu = mod.usage;
    } else {
      // apply general rules otherwise
      SyncNameUsageRules.applyAlways(nu);
      mod = new ModifiedUsage(nu, false, false, null);
    }
    if (correctNumerals() && NomCode.ZOOLOGICAL == nu.getName().getCode()) {
      latinizeNumerals(nu.getName(), mod);
    }
    // match to nidx if not matched yet
    if (nu.getName().getNamesIndexId() == null) {
      var match = nameIndex.match(nu.getName(), true, false);
      nu.getName().applyMatch(match);
    }
    // validation
    NameValidator.flagIssues(nu.getName(), nu.getName().getType(), mod);
    return mod;
  }

  /**
   * @return true if numerals in the epithets of zoological names should be written out in Latin.
   */
  protected boolean correctNumerals() {
    return false;
  }

  /**
   * Writes out the numerals of the species-group epithets in Latin as ICZN Art. 32.5.2.6 requires: 4-maculata becomes
   * quadrimaculata. A name with a numeral that cannot be written out is left as it is. Any other spelling of the name
   * is kept as it came in. The names index gives both spellings the same id, so the name matches the same usages.
   * See https://github.com/CatalogueOfLife/data/issues/1916
   */
  private static void latinizeNumerals(Name n, IssueContainer issues) {
    if (!n.isParsed() || n.getType() == null || !n.getType().isParsable()) {
      return;
    }
    String sp = n.getSpecificEpithet();
    String isp = n.getInfraspecificEpithet();
    boolean changed = false;
    if (LatinNumerals.isNumeralEpithet(sp)) {
      var l = LatinNumerals.latinize(sp);
      if (l.isEmpty()) return;
      sp = l.get();
      changed = true;
    }
    if (LatinNumerals.isNumeralEpithet(isp)) {
      var l = LatinNumerals.latinize(isp);
      if (l.isEmpty()) return;
      isp = l.get();
      changed = true;
    }
    if (changed) {
      String orig = n.getLabel();
      n.setSpecificEpithet(sp);
      n.setInfraspecificEpithet(isp);
      n.rebuildScientificName();
      n.setNamesIndexId(null);
      issues.add(Issue.NUMERAL_EPITHET_CORRECTED);
      LOG.debug("Numerals of {} written out: {}", orig, n.getLabel());
    }
  }

  /**
   * Applies inherited decisions from the parent lineage, e.g. extinct flag
   * @param parentId the taxon id to start searching for parent decisions.
   *                 Uses the source identifiers, NOT the new temp ids from the project !!!
   */
  private void applyInheritedDecisions(Taxon t, String parentId) {
    for (var d : findParentDecisions(parentId)) {
      if (d.getMode() == EditorialDecision.Mode.UPDATE) {
        if (d.isExtinct() != null) {
          t.setExtinct(d.isExtinct());
        }
      }
    }
  }

  /**
   * List all parent decisions for the given id and above.
   * Must be sorted from top down, the lowest child taxa last
   * @param taxonID taxonID of the taxon to start looking for decisions
   */
  protected abstract List<EditorialDecision> findParentDecisions(String taxonID);

  protected void processEnd(@Nullable SimpleName sn, ModifiedUsage mod) throws InterruptedException {
    // create orth var name relation for synonyms
    if (sn != null
      && sn.isSynonym()
      && mod.createOrthVarRel
      && Boolean.TRUE.equals(mod.usage.getName().isOriginalSpelling())) {
      // find name id of accepted parent, the current name!
      var nid = nm.getNameIdByUsage(targetDatasetKey, sn.getParentId());
      nameRelsToBeCreated.computeIfAbsent(NomRelType.SPELLING_CORRECTION, k -> new LinkedHashSet<>())
                         .add(new NameIdPair(nid, mod.usage.getName().getId()));
    }

    // in case of updates from decisions, track also the original name as a synonym -
    // unless that exact name incl. authorship already exists as an accepted usage. Creating it anyway
    // would produce a duplicate accepted+synonym pair of the same name whose survivor is then resolved
    // non-deterministically further down the merge.
    if (sn != null && !sn.isSynonym() && mod.keepOriginal && mod.originalName != null
        && !acceptedNameExists(mod.originalName)) {
      var origAsSyn = new Synonym(mod.originalName);
      origAsSyn.setId(mod.usage.getId());
      origAsSyn.setRemarks("Original spelling before change by an editorial decision");
      create(origAsSyn, usage(sn));
    }
    // commit in batches
    if (sCounter + tCounter > 0 && (sCounter + tCounter) % 1000 == 0) {
      interruptIfCancelled();
      session.commit();
      batchSession.commit();
    }
  }

  /**
   * Whether an accepted usage with the exact same name, including authorship, already exists in the
   * target. The base/copy handler cannot look up existing usages, so it never suppresses the
   * original-as-synonym; the merge handler overrides this.
   */
  protected boolean acceptedNameExists(Name name) {
    return false;
  }

  protected Usage usage(NameUsageBase u, String origParentId, EditorialDecision decision) {
    return u == null ? null : new Usage(u.getId(), origParentId, u.getName().getRank(), u.getStatus(), decision);
  }

  protected Usage usage(SimpleName sn) {
    return sn == null ? null : new Usage(sn.getId(), sn.getParentId(), sn.getRank(), sn.getStatus(), decisions.get(sn.getId()));
  }

  /**
   * Creates the usage with all issues flagged for it while it was processed,
   * above all the name validation done in processCommon.
   */
  protected SimpleNameCached create(NameUsageBase u, @Nullable Usage parent, IssueContainer issues) {
    return create(u, parent, issues.getIssues().toArray(Issue[]::new));
  }

  /**
   * Makes the handler give the copy of a source usage the id its previous copy had, see {@link PreviousUsageIds}.
   */
  void reuseIds(PreviousUsageIds previousIds) {
    this.previousIds = previousIds;
  }

  /**
   * @return the id the previous copy of the source usage had in the project, otherwise a newly generated one
   */
  private String issueUsageId(String sourceId, SimpleNameWithNidx usage) {
    String previous = previousIds == null ? null : previousIds.take(sourceId);
    return previous != null ? previous : usageIdGen.issue(usage);
  }

  /**
   * Creates a new usage with the lowest current matched parent.
   * Updates the parent stack with the newly created taxon as the current parent match.
   * Increases stat counters.
   * @param parent maybe null for accepted names, but must exist for synonyms
   * @return the simple name instance of the newly created & matched usage with parent being the parentID
   */
  protected SimpleNameCached create(NameUsageBase u, @Nullable Usage parent, Issue... issues) {
    if (parent == null) {
      if (u.isSynonym()) {
        throw new IllegalStateException("Cannot create synonym without a parent: " + u.getRank() +" "+ u.getLabel());
      } else {
        LOG.warn("Creating new root usage with no parent: {} {}", u.getRank(), u.getLabel());
      }
    }
    final String origID = u.getId();
    u.setSectorKey(sector.getId());
    u.getName().setSectorKey(sector.getId());

    // make sure we have a genus for species and a species for infraspecific taxa
    if (u.isTaxon() && u.getName().getRank().isSpeciesOrBelow()) {
      // remove infrageneric name from accepted bi/trinomials if the sector does not support subgenera
      if (u.getName().getInfragenericEpithet() != null && !ranks.contains(Rank.SUBGENUS)) {
        // do not create new subgenera, but attach to them if they already exist!
        if (parent != null && parent.rank.higherThan(Rank.SUBGENUS)) {
          var subgen = findSubgenus(u.getName().getCode(), u.getName().getGenus(), u.getName().getInfragenericEpithet(), parent);
          if (subgen != null) {
            parent = subgen;
          }
        }
        // remove it from the name to be created
        u.getName().setInfragenericEpithet(null);
        u.getName().rebuildScientificName();
      }
      // check if implicit names is allowed - to be subclassed
      if (allowImplicitName(parent, (Taxon) u)) {
        parent = createImplicit(parent, (Taxon) u);
      }
    }
    // track source
    VerbatimSource v = new VerbatimSource(targetDatasetKey, vsIdGen++, sector.getId(), sector.getSubjectDatasetKey(), origID, EntityType.NAME_USAGE);
    v.add(issues);
    vsm.create(v);
    u.setVerbatimSourceKey(v.getId());
    u.getName().setVerbatimSourceKey(v.getId());

    // copy usage with all associated information. This assigns a new id !!!
    CopyUtil.copyUsage(batchSession, u, targetKey.id(idOrNull(parent)), user, entities,
      nameIdGen, typeMaterialIds, sn -> issueUsageId(origID, sn),
      this::lookupOrCreateReference, this::lookupOrCreateReference
    );
    // match name
    var nm = matchName(u.getName());
    persistMatch(u.getName());
    LOG.debug("Created {} {} usage {} [ID={}] with parent {} from source {}:{}", u.getStatus(), u.getRank(), u.getLabel(), u.getId(), parent, sector.getSubjectDatasetKey(), origID);

    if (u.isTaxon()) {
      state.setTaxonCount(++tCounter);
    } else {
      state.setSynonymCount(++sCounter);
    }

    return new SimpleNameCached(u, nm.getNidx());
  }

  protected boolean allowImplicitName(Usage parent, Taxon u) {
    // do only create implicit names if the name is not provisional
    // see https://github.com/CatalogueOfLife/coldp/issues/45
    return !Boolean.FALSE.equals(sector.getSettings().getCreateImplicitNames()) && !u.isProvisional();
  }

  static String idOrNull(Usage u) {
    return u == null ? null : u.id;
  }

  /**
   * If needed creates missing implicit taxa for species or genera.
   * Implicit names are not created for:
   * - unparsed names
   * - provisional names
   * - indetermined names, i.e. a species with no specific epithet given
   *
   * @return the parent, either as supplied or the new one if implicit taxa were created
   */
  protected Usage createImplicit(@Nullable Usage parent, Taxon taxon) {
    // figure out if we need to create any implicit taxon
    Name origName = taxon.getName();
    // do only create implicit names if the name is parsed
    if (origName.isParsed() && !origName.isIndetermined()) {
      List<Rank> neededRanks = new ArrayList<>();
      Usage parentConcreteRank = parent;
      while (parentConcreteRank != null && parentConcreteRank.rank.otherOrUnranked()) {
        // use next higher concrete rank to determine which implicit rank is needed
        var sp = parentConcreteRank.parentId == null ? null : num.getSimple(DSID.of(targetDatasetKey, parentConcreteRank.parentId));
        parentConcreteRank = usage(sp);
      }
      for (Rank r : implicitRanks) {
        if (r.higherThan(origName.getRank()) && (parentConcreteRank == null || parentConcreteRank.rank.higherThan(r))) {
          neededRanks.add(r);
        }
      }
      // now see if we have copied such a name already - avoid creating duplicates: https://github.com/CatalogueOfLife/testing/issues/189
      for (Rank r : neededRanks) {
        Name n = new Name();
        n.setCode(origName.getCode());
        if (r == Rank.GENUS) {
          n.setUninomial(origName.getGenus());

        } else if (r == Rank.SUBGENUS) {
          if (origName.getInfragenericEpithet() == null) {
            continue;
          }
          n.setGenus(origName.getGenus()); // we keep the genus placement
          n.setInfragenericEpithet(origName.getInfragenericEpithet());

        } else if (r == Rank.SPECIES) {
          n.setGenus(origName.getGenus());
          n.setSpecificEpithet(origName.getSpecificEpithet());
        } else {
          // just to make sure
          throw new IllegalStateException("Unknown implicit rank " + r);
        }
        n.setRank(r);
        n.setType(NameType.SCIENTIFIC);
        n.setSectorKey(sector.getId());
        n.rebuildScientificName();
        // make sure we have a name: https://github.com/CatalogueOfLife/backend/issues/735
        if (n.getScientificName() == null) {
          LOG.warn("Could not create implicit name for rank {} from {}: {}", r, origName.getScientificName(), n);
          continue;
        }
        // match to names index - does not persist yet
        matchName(n);
        // did we sync the name before in the same sector?
        Usage existing = findExisting(n, parent);
        if (existing != null) {
          LOG.debug("Found implicit {} {} [{}] in project", r, n.getLabel(), existing.id);
          if (existing.status.isSynonym()) {
            // use accepted instead
            var acc = getSimpleParent(existing.id);
            if (acc == null) {
              LOG.warn("Could not use synonym {} {} as implicit name, the accepted name is missing!", r, n.getLabel());
              continue;
            }
            LOG.debug("Implicit {} {} is a synonym, use accepted name {} as parent and mark new name {} as provisional", r, n.getLabel(), acc, origName);
            parent = usage(acc);
            taxon.setStatus(TaxonomicStatus.PROVISIONALLY_ACCEPTED);
          } else {
            parent = existing;
          }
          continue;
        }
        // finally, create missing implicit name
        n.setId(nameIdGen.get());
        n.setDatasetKey(targetDatasetKey);
        n.setOrigin(Origin.IMPLICIT_NAME);
        n.applyUser(user);
        LOG.debug("Create implicit {} {} from {}", r, n.getLabel(), origName.getScientificName());
        nm.create(n);
        // persist match name
        persistMatch(n);

        Taxon t = new Taxon();
        t.setDatasetKey(targetDatasetKey);
        t.setName(n);
        if (parent != null) {
          t.setParentId(parent.id);
        }
        t.setSectorKey(sector.getId());
        t.setOrigin(Origin.IMPLICIT_NAME);
        t.setStatus(taxon.getStatus());
        t.applyUser(user);
        // apply inherited decisions
        applyInheritedDecisions(t, taxon.getParentId());
        // finally assign a (stable) id
        String previous = previousIds == null ? null : previousIds.takeImplicit(n.getRank(), n.getScientificName());
        t.setId(previous != null ? previous : usageIdGen.issue(t.toSimpleNameWithNidx()));
        tm.create(t);
        // allow reuse of implicit names
        cacheImplicit(t);

        parent = usage(t, taxon.getParentId(), null);
      }
    }
    return parent;
  }

  protected SimpleName getSimpleParent(String id) {
    var p = numRO.getSimpleParent(targetKey.id(id));
    if (p == null) {
      batchSession.commit();
      p = numRO.getSimpleParent(targetKey.id(id));
      if (p == null) {
        LOG.warn("Parent not found for {}", id);
      }
    }
    return p;
  }

  protected Usage findSubgenus(NomCode code, String genus, String subgenus, Usage parent) {
    Name n = new Name();
    n.setCode(code);
    n.setGenus(genus);
    n.setInfragenericEpithet(subgenus);
    n.setRank(Rank.SUBGENUS);
    n.setType(NameType.SCIENTIFIC);
    n.setSectorKey(sector.getId());
    n.rebuildScientificName();
    return findExisting(n, parent);
  }

  protected abstract Usage findExisting(Name n, Usage parent);

  protected abstract void cacheImplicit(Taxon t);

  /**
   * Matches the name, but does not store anything yet.
   */
  protected NameMatch matchName(Name n) {
    NameMatch m = nameIndex.match(n, true, false);
    n.setNamesIndexId(m.getNidx());
    return m;
  }

  protected void persistMatch(Name n) {
    // we never store empty matches, so a name without a match gets rematched later on
    if (n.getNamesIndexId() != null) {
      batchSession.getMapper(NameMatchMapper.class).create(n, n.getSectorKey(), n.getNamesIndexId());
    }
  }

  protected boolean ignoreUsage(NameUsageBase u, @Nullable EditorialDecision decision, IssueContainer issues, boolean filterSynonymsByRank) {
    // we must ignore synonyms for taxa which have been skipped
    if (u.isSynonym() && ignoredTaxa.contains(u.getParentId())) {
      // https://github.com/CatalogueOfLife/backend/issues/1150
      return incIgnored(IgnoreReason.IGNORED_PARENT, u);
    }

    if (decision != null) {
      // a reviewed decision actively overrides any other algorithmic decision below to exclude the usage
      if (decision.getMode() == EditorialDecision.Mode.REVIEWED) {
        LOG.info("Include {} {} [{}] because editorial reviewed decision", u.getName().getRank(), u.getName().getLabel(), u.getId());
        return false;
      }
      if (decision.getMode() == EditorialDecision.Mode.IGNORE) {
        LOG.info("Ignore {} {} [{}] because editorial ignore decision", u.getName().getRank(), u.getName().getLabel(), u.getId());
        return true;
      }
    }

    Name n = u.getName();
    if (u.isTaxon() || (filterSynonymsByRank && n.getRank().isSupraspecific())) {
      // apply rank filter only for accepted names, always allow any synonyms below species
      // but also filter synonyms above if requested via filterSynonymsByRank
      if (!ranks.isEmpty() && !ranks.contains(n.getRank())) {
        return incIgnored(IgnoreReason.RANK, u);
      }
      // apply extinct filter if exists
      if (sector.getSettings().getExtinctFilter() != null && u.isTaxon() && u.asTaxon().isExtinct() != null && !Objects.equals(sector.getSettings().getExtinctFilter(), u.asTaxon().isExtinct())) {
        return incIgnored(IgnoreReason.EXTINCT, u);
      }
    }
    // apply name type filter if exists
    if (sector.getSettings().getNameTypes() != null && !sector.getSettings().getNameTypes().isEmpty() && !sector.getSettings().getNameTypes().contains(n.getType())) {
      return incIgnored(IgnoreReason.reasonByNameType(n.getType()), u);
    }
    // apply name regex filter if exists - only include usages whose scientific name fully matches
    if (nameFilter != null && (n.getScientificName() == null || !nameFilter.matcher(n.getScientificName()).matches())) {
      return incIgnored(IgnoreReason.NAME_FILTER, u);
    }
    // apply name status filter if exists
    if (n.getNomStatus() != null && sector.getSettings().getNameStatusExclusion() != null && sector.getSettings().getNameStatusExclusion().contains(n.getNomStatus())) {
      return incIgnored(IgnoreReason.NOMENCLATURAL_STATUS, u);
    }
    // apply taxonomic status filter if exists. An excluded taxon takes its synonyms along, see IGNORED_PARENT above
    if (u.getStatus() != null && sector.getSettings().getTaxonomicStatusExclusion() != null && sector.getSettings().getTaxonomicStatusExclusion().contains(u.getStatus())) {
      return incIgnored(IgnoreReason.TAXONOMIC_STATUS, u);
    }
    if (blocklist.isBlocked(n)) {
      return incIgnored(IgnoreReason.BLOCKED_NAME, u);
    }
    if (hasExcludedIssue(n)) {
      return incIgnored(IgnoreReason.ISSUE_EXCLUSION, u);
    }

    if (n.getCultivarEpithet() != null || n.getCode() == NomCode.CULTIVARS || n.getRank().isCultivarRank()) {
      return incIgnored(IgnoreReason.INCONSISTENT_NAME, u);
    }
    if (n.getType().isParsable() && n.isIndetermined()) {
      return incIgnored(IgnoreReason.INDETERMINED, u);
    }
    // sources sometimes supply the indetermination marker in their authorship column while the name itself
    // stays a clean genus, e.g. scientificName=Berkeleyia + authorship=sp. Such a name parses without any
    // issue and is not isIndetermined(), so it needs its own check. See https://github.com/CatalogueOfLife/backend/issues/1510
    // Test the name directly instead of the issue container: TreeCopyHandler passes IssueContainer.VOID,
    // so an issue based check would silently do nothing for attach & union sectors.
    if (NameValidator.isIndetAuthorship(n.getAuthorship())) {
      return incIgnored(IgnoreReason.INDETERMINED, u);
    }

    return false;
  }

  /**
   * Looks up the issues of the source name record. They are only read here, never added to the issues of the usage:
   * a usage that is kept would persist them on its project record.
   */
  private boolean hasExcludedIssue(Name n) {
    if (issueExclusion.isEmpty() || n.getVerbatimKey() == null) {
      return false;
    }
    var srcIssues = vrmRO.getIssues(DSID.of(sector.getSubjectDatasetKey(), n.getVerbatimKey()));
    return srcIssues != null && CollectionUtils.overlaps(srcIssues.getIssues(), issueExclusion);
  }

  public static class ModifiedUsage extends IssueContainer.Simple {
    final NameUsageBase usage;
    boolean createOrthVarRel = true;
    final boolean relink;
    final boolean keepOriginal;
    final Name originalName;

    ModifiedUsage(NameUsageBase usage, boolean relink, boolean keepOriginal, Name originalName) {
      this.usage = usage;
      this.relink = relink;
      this.keepOriginal = keepOriginal;
      this.originalName = originalName;
    }
  }

  /**
   * Applies the decision to the name usage, potentially modifying the original usage instance.
   */
  protected ModifiedUsage applyDecision(NameUsageBase u, EditorialDecision ed) {
    boolean linkUp = false;
    Name originalName = null;
    switch (ed.getMode()) {
        case BLOCK:
          throw new IllegalStateException("Blocked usage " +u.getLabel() + " [" + u.getId() + "] should not have been traversed");
        case UPDATE:
          decisionCounter++;
          originalName = new Name(u.getName());
          if (ed.getName() != null) {
            Name n = u.getName();
            Name n2 = ed.getName();

            Optional<ParsedNameUsage> nat = Optional.empty();
            // a decision declaring a type that is no parsable name, e.g. OTHER for "Large mammal", takes the name as it is
            // and drops its atoms, so it must never be left with the genus "Large" of the parsed source name
            final NameType unparsedType = n2.getType() != null && !n2.getType().isParsable() ? n2.getType() : null;
            if (n2.getScientificName() != null || unparsedType != null) {
              // parse a new name, together with the decision's authorship
              NomCode code = coalesce(n2.getCode(), n.getCode());
              Rank rank = coalesce(n2.getRank(), n.getRank());
              String sciname = coalesce(n2.getScientificName(), n.getScientificName());
              String authorship = n2.getScientificName() != null ? n2.getAuthorship() : coalesce(n2.getAuthorship(), n.getAuthorship());
              nat = NameParser.PARSER.parse(sciname, authorship, rank, code, unparsedType, VerbatimRecord.VOID);
              if (nat.isEmpty()) {
                LOG.warn("Blank decision name {} ignored", sciname);
              } else if (unparsedType != null) {
                n.setUnparsed(null);
              }
            }
            if (nat.isPresent()) {
              // copy all pure name props
              Name nn = nat.get().getName();
              n.setScientificName(nn.getScientificName());
              // the authorship as the editor wrote it, or as it came in the name string
              n.setAuthorship(coalesce(n2.getAuthorship(), nn.getAuthorship()));
              n.setType(nn.getType());
              n.setRank(nn.getRank());
              n.setUninomial(nn.getUninomial());
              n.setGenus(nn.getGenus());
              n.setInfragenericEpithet(nn.getInfragenericEpithet());
              n.setSpecificEpithet(nn.getSpecificEpithet());
              n.setInfraspecificEpithet(nn.getInfraspecificEpithet());
              n.setCultivarEpithet(nn.getCultivarEpithet());
              n.setCandidatus(nn.isCandidatus());
              n.setGraftChimaera(nn.isGraftChimaera());
              n.setNotho(nn.getNotho());
              n.setCombinationAuthorship(nn.getCombinationAuthorship());
              n.setBasionymAuthorship(nn.getBasionymAuthorship());

            } else if (n2.getAuthorship() != null) {
              // just change the authorship, even if it was included in the name already
              n.setAuthorship(n2.getAuthorship());
              ParsedAuthorship an = NameParser.PARSER.parseAuthorship(n2.getAuthorship()).orElseGet(() -> {
                LOG.warn("Unparsable decision authorship {}", n2.getAuthorship());
                // add the full, unparsed authorship in this case to not lose it
                ParsedName pn2 = new ParsedName();
                pn2.getCombinationAuthorship().addAuthor(n2.getAuthorship());
                return pn2;
              });
              n.setCombinationAuthorship(an.getCombinationAuthorship());
              n.setBasionymAuthorship(an.getBasionymAuthorship());
            }
            // any other changes
            if (n2.getCode() != null) {
              n.setCode(n2.getCode());
            }
            if (n2.getRank() != null) {
              n.setRank(n2.getRank());
            }
            if (n2.getNomStatus() != null) {
              n.setNomStatus(n2.getNomStatus());
            }
            if (n2.getType() != null) {
              n.setType(n2.getType());
            }
            // update name match
            var match = nameIndex.match(n, true, false);
            n.applyMatch(match);
          }
          // this can change a synonym to a taxon, so do it *before* we apply update values only relevant to taxa
          if (ed.getStatus() != null) {
            try {
              // change a synonym to a Taxon? needs an instance change...
              if (u.isSynonym() && ed.getStatus().isTaxon()) {
                u = new Taxon(u);
                linkUp = true;
              }
              u.setStatus(ed.getStatus());
            } catch (IllegalArgumentException e) {
              LOG.warn("Cannot convert {} {} from {} to {}: {}", u.getName().getRank(), u.getName().getLabel(), u.getStatus(), ed.getStatus(), e.getMessage());
            }
          }
          if (u.isTaxon()) {
            Taxon t = (Taxon) u;
            // a decision always carries an environment set, empty when it does not change environments.
            // The db cannot tell null from empty, so an empty set must not wipe the taxon's environments
            if (ed.getEnvironments() != null && !ed.getEnvironments().isEmpty()) {
              t.setEnvironments(ed.getEnvironments());
            }
            if (ed.isExtinct() != null) {
              t.setExtinct(ed.isExtinct());
            }
          }
        case REVIEWED:
          // good. nothing to do
      }
      // propagate all notes to usage remarks
      // https://github.com/CatalogueOfLife/backend/issues/740
      if (ed.getNote() != null) {
        u.addRemarks(ed.getNote());
      }
    return new ModifiedUsage(u, linkUp,
      // https://github.com/CatalogueOfLife/backend/issues/1292
      ed.getMode()== EditorialDecision.Mode.UPDATE && Boolean.TRUE.equals(ed.isKeepOriginalName()),
      originalName
    );
  }

  /**
   * @return ids of all source names this sync created or updated a target name for
   */
  protected Collection<String> syncedSourceNameIds() {
    return nameIds.keySet();
  }

  /**
   * @return the target name id for a synced source name, or null if the source name was not synced
   */
  protected String targetNameId(String sourceNameId) {
    return nameIds.get(sourceNameId);
  }

  /**
   * Copies name relations between synced names.
   * A merge maps every source name whose usage matched an existing one onto that usage's name, so two different
   * source names can end up as the same target name, e.g. a genus and a variant of it given as its basionym.
   * Such a relation would relate a name to itself and is skipped, and so is a relation already copied by this sync,
   * as several source relations can map onto the same one.
   * @param skipExisting if true relations existing already in the target are not copied again
   */
  protected void copyNameRelations(boolean skipExisting) {
    if (!entities.contains(EntityType.NAME_RELATION)) return;
    NameRelationMapper nrm = session.getMapper(NameRelationMapper.class);
    if (!nrm.entityExists(sector.getSubjectDatasetKey())) {
      LOG.info("No name relations in sector {}", sector);
      return;
    }
    LOG.debug("Sync name relations from sector {}", sector.getKey());
    batchSession.commit();
    NameRelationMapper nrmWrite = batchSession.getMapper(NameRelationMapper.class);
    int counter = 0;
    int self = 0;
    Set<Integer> relIds = new HashSet<>();
    // the relations written by this sync, which exists() cannot see before the batch session is committed
    Map<NomRelType, Set<NameIdPair>> created = new HashMap<>();
    var key = DSID.of(sector.getSubjectDatasetKey(), "");
    // copy as targetNameId() might add to the synced names
    for (String srcNameId : new ArrayList<>(syncedSourceNameIds())) {
      for (NameRelation nr : nrm.listByName(key.id(srcNameId))) {
        if (relIds.add(nr.getId())) {
          String nameId = targetNameId(nr.getNameId());
          String relatedNameId = targetNameId(nr.getRelatedNameId());
          if (nameId == null || relatedNameId == null) {
            LOG.info("Name relation {} outside of synced sector {}", nr.getKey(), sector.getKey());
          } else if (nameId.equals(relatedNameId)) {
            LOG.debug("Name relation {} of sector {} relates target name {} to itself", nr.getKey(), sector.getKey(), nameId);
            self++;
          } else if (!created.computeIfAbsent(nr.getType(), k -> new HashSet<>()).add(new NameIdPair(nameId, relatedNameId))) {
            LOG.debug("Name relation {} copied already in sector {}", nr.getKey(), sector.getKey());
          } else if (skipExisting && nrm.exists(targetDatasetKey, nameId, relatedNameId, nr.getType())) {
            LOG.debug("Name relation {} exists already in sector {}", nr.getKey(), sector.getKey());
          } else {
            updateFKs(nr);
            nr.setSectorKey(sector.getId());
            nr.setNameId(nameId);
            nr.setRelatedNameId(relatedNameId);
            nr.applyUser(user);
            nrmWrite.create(nr);
            if (counter++ % 2500 == 0) {
              batchSession.commit();
            }
          }
        }
      }
    }
    batchSession.commit();
    LOG.info("Synced {} name relations from sector {}, skipped {} relating a name to itself", counter, sector.getKey(), self);
  }

  /**
   * Copies the species interactions of all synced usages.
   * If the related taxon was not synced the interaction is kept with just the related taxon name.
   * @param skipExisting if true interactions duplicating an existing one in the target are not copied
   */
  protected void copySpeciesInteractions(boolean skipExisting) {
    if (!entities.contains(EntityType.SPECIES_INTERACTION)) return;
    var sim = session.getMapper(SpeciesInteractionMapper.class);
    if (!sim.entityExists(sector.getSubjectDatasetKey())) {
      LOG.info("No species interactions in sector {}", sector);
      return;
    }
    LOG.debug("Sync species interactions from sector {}", sector.getKey());
    batchSession.commit();
    var simWrite = batchSession.getMapper(SpeciesInteractionMapper.class);
    int counter = 0;
    var key = DSID.of(sector.getSubjectDatasetKey(), "");
    for (var ids : usageIds.entrySet()) {
      List<SpeciesInteraction> existing = null;
      siloop:
      for (var si : sim.listByTaxon(key.id(ids.getKey()))) {
        si.setTaxonId(ids.getValue());
        if (si.getRelatedTaxonId() != null) {
          String relatedId = usageIds.get(si.getRelatedTaxonId());
          if (relatedId == null && si.getRelatedTaxonScientificName() == null) {
            // the related taxon was not synced, keep at least its name
            var rel = numRO.getSimple(key.id(si.getRelatedTaxonId()));
            si.setRelatedTaxonScientificName(rel == null ? null : rel.getLabel());
          }
          si.setRelatedTaxonId(relatedId);
        }
        if (skipExisting) {
          if (existing == null) {
            existing = sim.listByTaxon(DSID.of(targetDatasetKey, ids.getValue()));
          }
          for (var ex : existing) {
            if (ex.isDuplicate(si)) {
              continue siloop;
            }
          }
          existing.add(si);
        }
        updateFKs(si);
        si.setId(null);
        si.setSectorKey(sector.getId());
        si.setVerbatimSourceKey(null);
        si.applyUser(user);
        simWrite.create(si);
        if (counter++ % 2500 == 0) {
          batchSession.commit();
        }
      }
    }
    batchSession.commit();
    LOG.info("Synced {} species interactions from sector {}", counter, sector.getKey());
  }

  protected void updateFKs(DatasetScopedEntity<?> obj){
    obj.setDatasetKey(targetDatasetKey);
    if (obj instanceof VerbatimEntity) {
      ((VerbatimEntity)obj).setVerbatimKey(null);
    }
    if (obj instanceof Referenced) {
      Referenced r = (Referenced) obj;
      r.setReferenceId(lookupOrCreateReference(r.getReferenceId()));
    }
  }

  @Override
  public void copyRelations() {
    batchSession.commit();
    NameRelationMapper nrm = session.getMapper(NameRelationMapper.class);
    NameRelationMapper nrmWrite = batchSession.getMapper(NameRelationMapper.class);
    for (var type : nameRelsToBeCreated.entrySet()) {
      int counter = 0;
      for (var rel : type.getValue()) {
        // a merged synonym can share the name of its accepted usage
        if (Objects.equals(rel.nameId(), rel.relatedNameId())) {
          continue;
        }
        // the source often relates a name to its original spelling already
        if (nrm.exists(targetDatasetKey, rel.nameId(), rel.relatedNameId(), type.getKey())) {
          continue;
        }
        var nr = new NameRelation();
        nr.setDatasetKey(targetDatasetKey);
        nr.setSectorKey(sector.getId());
        nr.setType(type.getKey());
        nr.setNameId(rel.nameId());
        nr.setRelatedNameId(rel.relatedNameId());
        nr.applyUser(Users.RELEASER);
        nrmWrite.create(nr);
        if (counter++ % 2500 == 0) {
          batchSession.commit();
        }
      }
      batchSession.commit();
      LOG.info("Created {} implicit {} name relations for sector {}", counter, type.getKey(), sector.getKey());
    }
  }

  /**
   * Makes the handler copy the unavailable bare names of its source, see Setting.UNAVAILABLE_BARE_NAMES.
   * To be called if the project has the setting on.
   */
  void useUnavailableBareNames() {
    unavailableBareNames = true;
  }

  /**
   * A bare name has no classification, so it cannot be placed in one of several sectors of the same source.
   * The first sector of a source that is synced copies them, a later one finds them here and leaves them alone.
   * A repeated sync of the owning sector has deleted its own copies before.
   *
   * @return true if this sector copies the unavailable bare names of its source
   */
  protected boolean copiesBareNames() {
    if (copiesBareNames == null) {
      copiesBareNames = unavailableBareNames && syncNames
        && !nm.hasBareNamesOfSource(targetDatasetKey, sector.getSubjectDatasetKey(), sector.getId(), BareName.UNAVAILABLE_STATUS);
      if (unavailableBareNames) {
        LOG.info("Sector {} {} the unavailable bare names of source {}", sector.getKey(),
          copiesBareNames ? "copies" : "does not copy", sector.getSubjectDatasetKey());
      }
    }
    return copiesBareNames;
  }

  /**
   * @return true if the name is one a source knows to be unavailable: not established or rejected.
   * A name without authorship does not count, it cannot be told apart from a homonym.
   */
  protected static boolean isUnavailable(Name n) {
    return n.getNomStatus() != null && BareName.UNAVAILABLE_STATUS.contains(n.getNomStatus()) && n.hasAuthorship();
  }

  /**
   * Copies all unavailable bare names of the source into the target dataset,
   * unless another sector of the same source holds them already.
   * @return number of bare names created
   */
  public int copyBareNames(SqlSessionFactory factory) throws InterruptedException {
    if (!copiesBareNames()) {
      return 0;
    }
    try (SqlSession srcSession = factory.openSession(false);
         var cursor = srcSession.getMapper(NameUsageMapper.class).processDatasetBareNames(sector.getSubjectDatasetKey(), null, null)
    ) {
      for (var bn : cursor) {
        copyBareName(bn.getName());
      }
    } catch (java.io.IOException e) {
      throw new RuntimeException(e);
    }
    LOG.info("Copied {} unavailable bare names from sector {}", bareNameCounter, sector.getKey());
    return bareNameCounter;
  }

  /**
   * Copies a bare name of the source if it is unavailable, matches the names index
   * and the target does not hold the same name already.
   * @return true if the name was created
   */
  protected boolean copyBareName(Name n) throws InterruptedException {
    if (!isUnavailable(n)) {
      return false;
    }
    matchName(n);
    if (n.getNamesIndexId() == null) {
      return false;
    }
    for (Name c : nm.listByNidx(targetDatasetKey, n.getNamesIndexId())) {
      if (c.getRank() == n.getRank() && authComp.compare(n, c) == Equality.EQUAL) {
        LOG.debug("Unavailable bare name {} exists already: {}", n.getLabel(), c.getId());
        return false;
      }
    }
    createBareName(n);
    return true;
  }

  /**
   * Creates a bare name of the source in the target dataset with its names index match, verbatim source
   * and published in reference. The name must have been matched before.
   */
  protected void createBareName(Name n) throws InterruptedException {
    final String origID = n.getId();
    VerbatimSource v = new VerbatimSource(
      targetDatasetKey, vsIdGen++, sector.getId(), sector.getSubjectDatasetKey(), origID, EntityType.NAME
    );
    vsm.create(v);

    n.setPublishedInId(lookupOrCreateReference(n.getPublishedInId()));
    n.setDatasetKey(targetDatasetKey);
    n.setSectorKey(sector.getId());
    n.setVerbatimKey(null);
    n.setVerbatimSourceKey(v.getId());
    n.setId(nameIdGen.get());
    n.setOrigin(Origin.SOURCE);
    n.applyUser(user, true);
    nm.create(n);
    persistMatch(n);
    LOG.debug("Created unavailable bare name {} [ID={}] from source {}:{}", n.getLabel(), n.getId(), sector.getSubjectDatasetKey(), origID);

    if (++bareNameCounter % 1000 == 0) {
      interruptIfCancelled();
      batchSession.commit();
    }
  }

  protected boolean incIgnored(IgnoreReason reason, NameUsageBase u) {
    Object value = null;
    if (reason.getValueExtractor() != null) {
      value = reason.getValueExtractor().apply(u);
    }
    LOG.info("Ignore {} {} [{}] because {}{}", u.getName().getRank(), u.getName().getLabel(), u.getId(), reason, value == null ? "" : ": " + value);
    ignoredCounter.compute(reason, (k, v) -> v == null ? 1 : v+1);
    if (u.isTaxon()) {
      ignoredTaxa.add(u.getId());
    }
    return true;
  }

  protected String lookupOrCreateReference(String refID) {
    if (refID != null) {
      if (refIds.containsKey(refID)) {
        // we have seen this ref before
        return refIds.get(refID);
      }
      // not seen before, load full reference
      Reference r = rm.get(new DSIDValue<>(sector.getSubjectDatasetKey(), refID));
      if (r != null) {
        return lookupOrCreateReference(r);
      } else {
        LOG.warn("Reference {} is missing in source dataset {}", refID, sector.getSubjectDatasetKey());
        refIds.put(refID, null);
      }
    }
    return null;
  }

  /**
   * The ids of the references this sector holds in the target by their citation, the ones existing before the sync
   * loaded once and all created by it added. References are deduplicated by citation, which used to be a query per new
   * reference that scanned all references of the sector as citations are not indexed - quadratic in their number.
   * The first reference wins if several share a citation.
   */
  private Map<String, String> sectorRefsByCitation() {
    if (sectorRefsByCitation == null) {
      sectorRefsByCitation = new HashMap<>();
      int dupes = 0;
      // the batch session sees whatever this sync wrote already, a select flushes it first
      for (var r : rm.listCitations(targetDatasetKey, sector.getId())) {
        if (sectorRefsByCitation.putIfAbsent(r.getCitation(), r.getId()) != null) {
          dupes++;
        }
      }
      if (dupes > 0) {
        LOG.warn("{} references of sector {} in catalogue {} duplicate the citation of another", dupes, sector.getId(), targetDatasetKey);
      }
    }
    return sectorRefsByCitation;
  }

  protected String lookupOrCreateReference(Reference ref) {
    if (ref != null) {
      if (refIds.containsKey(ref.getId())) {
        // we have seen this ref before
        return refIds.get(ref.getId());
      }
      // sth new? A reference without citation never matches an existing one
      final String citation = ref.getCitation();
      final String existingID = citation == null ? null : sectorRefsByCitation().get(citation);
      if (existingID == null) {
        // insert new ref
        ref.setDatasetKey(targetDatasetKey);
        ref.setSectorKey(sector.getId());
        ref.applyUser(user);

        // track source
        VerbatimSource v = new VerbatimSource(targetDatasetKey, vsIdGen++, sector.getId(), sector.getSubjectDatasetKey(), ref.getId(), EntityType.REFERENCE);
        vsm.create(v);
        ref.setVerbatimSourceKey(v.getId());

        // copy
        DSID<String> origID = ReferenceDao.copyReference(batchSession, ref, targetDatasetKey, user);
        refIds.put(origID.getId(), ref.getId());
        if (citation != null) {
          sectorRefsByCitation.put(citation, ref.getId());
        }
        return ref.getId();

      } else {
        refIds.put(ref.getId(), existingID);
        return existingID;
      }
    }
    return null;
  }

  @Override
  public RuntimeException wrapException(Exception e) {
    if (e instanceof InterruptedException) {
      Thread.currentThread().interrupt();  // set interrupt flag back
      return new InterruptedRuntimeException(e);
    }
    return new RuntimeException(e);
  }

  @Override
  public void reset() throws InterruptedException {
    ignoredTaxa.clear();
  }

  @Override
  public void close() throws InterruptedException{
    commitAndCloseSessions();
  }
}
