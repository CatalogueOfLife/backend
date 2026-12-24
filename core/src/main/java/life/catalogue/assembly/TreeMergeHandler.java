package life.catalogue.assembly;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.*;
import life.catalogue.basgroup.SectorPriority;
import life.catalogue.dao.CopyUtil;
import life.catalogue.db.mapper.NameMapper;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.db.mapper.SectorMapper;
import life.catalogue.db.mapper.TaxonExtensionMapper;
import life.catalogue.db.mapper.TypeMaterialMapper;
import life.catalogue.db.mapper.VernacularNameMapper;
import life.catalogue.interpreter.InterpreterUtils;
import life.catalogue.matching.*;
import life.catalogue.matching.authorship.AuthorComparator;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.release.UsageIdGen;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import org.apache.commons.lang3.StringUtils;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;

import static life.catalogue.common.lang.Exceptions.interruptIfCancelled;
import static life.catalogue.common.text.StringUtils.lc;
import static life.catalogue.common.text.StringUtils.rmWS;

/**
 * Expects depth first traversal!
 */
public class TreeMergeHandler extends TreeBaseHandler {
  private static final Logger LOG = LoggerFactory.getLogger(TreeMergeHandler.class);
  public static final char ID_PREFIX = '~';
  private static final Set<Rank> LOW_RANKS = Set.of(Rank.FAMILY, Rank.SUBFAMILY, Rank.TRIBE, Rank.GENUS);
  // the suffixes of these ranks end no real genus, -idae and -inae in zoology, -aceae and -oideae in botany
  private static final Set<Rank> SUFFIX_RANKS_BY_NAME = Set.of(Rank.FAMILY, Rank.SUBFAMILY);
  private final MatchedParentStack parents;
  private final UsageMatcher matcher;
  private final MatchingUtils utils;
  private final TaxGroupAnalyzer groupAnalyzer;
  // the lowest group the whole source covers, a fallback for usages whose own classification tells none
  private final @Nullable TaxGroup sourceGroup;
  // verbatim keys of the source genera whose placement contradicts the reference, see PlacementChecker
  private final Set<Integer> placementConflicts;
  private int counter = 0;  // all source usages
  private int ignored = 0;
  private int thrown = 0;
  private int created = 0;
  private int updated = 0; // updates
  private int vernaculars = 0; // vernacular names added to existing usages
  private int extensions = 0; // distributions, media & taxon properties added to existing usages
  // source name id -> target usage id of names matched to existing usages. Their target name ids are looked up lazily
  private final Map<String, String> matchedNameUsageIds = new HashMap<>();
  // extension types besides vernaculars which are added to existing usages
  private static final List<EntityType> MERGED_EXTENSIONS = List.of(EntityType.DISTRIBUTION, EntityType.MEDIA, EntityType.TAXON_PROPERTY);
  // ids of existing usages an update changed. Only tracked on request, see trackUpdatedUsages()
  private @Nullable Set<String> updatedUsageIds;
  // true if the sector itself, not one of its profiles, lists the name types to merge. See nameTypesBySector()
  private boolean nameTypesBySector;
  private Throwable exception;
  private final @Nullable TreeMergeHandlerConfig cfg;
  // the unavailable bare names of the target that block new taxa. Null unless useUnavailableBareNames() was called
  private @Nullable UnavailableNames unavailable;
  private SectorPriority priorities;
  // source dataset keys of the sectors unavailable bare names came from
  private final Map<Integer, Integer> sectorSources = new HashMap<>();
  private final String nameIdScope;
  private final String usageIdScope;
  SqlSessionFactory factory;

  TreeMergeHandler(int targetDatasetKey, int sourceDatasetKey, Map<String, EditorialDecision> decisions, SqlSessionFactory factory,
                   Function<SqlSession, UsageMatcher> matcherSupplier, NameIndex nameIndex,
                   int user, Sector sector, SectorImport state, @Nullable TreeMergeHandlerConfig cfg,
                   Supplier<String> nameIdGen, Supplier<String> typeMaterialIdGen, UsageIdGen usageIdGen,
                   @Nullable IdentifierScopeResolver scopeResolver) {
    // we use much smaller ids than UUID which are terribly long to iterate over the entire tree - which requires to build a path from all parent IDs
    // this causes postgres to use a lot of memory and creates very large temporary files
    super(targetDatasetKey, decisions, factory, nameIndex, user, sector, state, nameIdGen, typeMaterialIdGen, usageIdGen);
    try {
      this.factory=factory;
      this.cfg = cfg;
      this.matcher = matcherSupplier.apply(batchSession);
      groupAnalyzer = new TaxGroupAnalyzer();
      sourceGroup = source == null ? null : TaxGroupAnalyzer.lowestCommonGroup(source.getTaxonomicGroupScope());
      placementConflicts = Set.copyOf(vrmRO.listKeysByIssue(sector.getSubjectDatasetKey(), Issue.PLACEMENT_CONFLICT));
      LOG.info("Source {} covers taxonomic group {} and has {} genera with a placement conflict", sector.getSubjectDatasetKey(), sourceGroup, placementConflicts.size());
      utils = new MatchingUtils(nameIndex);
      // figure out the lowest insertion point in the project/release
      // a) a target is given
      // b) a subject is given. Match it and see if it is lower and inside the target
      // c) nothing, but there maybe is an incertae sedis taxon configured to collect all unplaced
      SimpleNameClassified<SimpleNameCached> trgt = null;
      if (target != null) {
        var cl = target.getParentKey() == null ? null : num.getClassificationSN(target.getParentKey());
        trgt = utils.toSimpleNameClassified(target, cl);
      }
      if (trgt == null && cfg != null && cfg.incertae != null) {
        trgt = utils.toSimpleNameClassified(cfg.incertae, null);
      }
      parents = new MatchedParentStack(trgt);
      if (sector.getSubject() != null) {
        // match subject and its classification
        try (SqlSession session = factory.openSession()) {
          var num = session.getMapper(NameUsageMapper.class);
          // loop over classification incl the subject itself as the last usage
          for (var p : num.getClassification(sector.getSubjectAsDSID())) {
            var nusn = utils.toSimpleNameCached(p);
            parents.push(nusn, null);
            var snc = utils.toSimpleNameClassified(p, parents.classificationSN());
            UsageMatch match = matcher.match(snc);
            if (match.isMatch()) {
              parents.setMatch(match.usage);
            }
          }
          var lowest = parents.lowestParentMatch();
          if (lowest != null && (trgt == null || !lowest.getId().equals(trgt.getId()))) {
            // found a lower target than we had before!
            LOG.info("The sector subject {} resulted in a lower target match to use for merging: {}", sector.getSubject(), lowest);
            parents.setRoot(lowest);
          }
        }
      }

      // check if requested entities are supported in the source at all
      try (SqlSession session = factory.openSession()) {
        if (entities.contains(EntityType.VERNACULAR)) {
          var mapper = session.getMapper(VernacularNameMapper.class);
          if (!mapper.entityExists(sourceDatasetKey)) {
            entities.remove(EntityType.VERNACULAR);
            LOG.info("No vernacular names in sector {}", sector);
          }
        }
        if (entities.contains(EntityType.TYPE_MATERIAL)) {
          var mapper = session.getMapper(TypeMaterialMapper.class);
          if (!mapper.entityExists(sourceDatasetKey)) {
            entities.remove(EntityType.TYPE_MATERIAL);
            LOG.info("No type material in sector {}", sector);
          }
        }
        for (var type : MERGED_EXTENSIONS) {
          if (entities.contains(type) && !session.getMapper(CopyUtil.extensionMapper(type)).entityExists(sourceDatasetKey)) {
            entities.remove(type);
            LOG.info("No {} in sector {}", type, sector);
          }
        }
      }

      // resolve the identifier scope for the source dataset from the central registry.
      // a single scope is configured per dataset; we route it to either name- or usage-id
      // depending on the dataset type (nomenclatural sources publish well-known name IDs,
      // taxonomic sources publish well-known usage IDs).
      String resolvedScope = scopeResolver != null ? scopeResolver.resolve(source) : null;
      if (resolvedScope != null && source.getType() == DatasetType.NOMENCLATURAL) {
        nameIdScope = resolvedScope;
        usageIdScope = null;
      } else if (resolvedScope != null && source.getType() == DatasetType.TAXONOMIC) {
        nameIdScope = null;
        usageIdScope = resolvedScope;
      } else {
        nameIdScope = null;
        usageIdScope = null;
      }
    } catch (RuntimeException | Error e) {
      // the base class opened both sessions, nobody closes a handler that failed to construct
      closeSessions();
      throw e;
    }
  }

  @Override
  protected List<EditorialDecision> findParentDecisions(String taxonID) {
    var ll = new LinkedList<>(parents.classification());
    var iter = ll.descendingIterator();
    while (iter.hasNext()) {
      var u = iter.next();
      if (u.usage.getId().equals(taxonID)) {
        break;
      }
      iter.remove();
    }
    return ll.stream()
      .filter(mu -> mu.decision != null)
      .map(mu -> mu.decision)
      .collect(Collectors.toList());
  }

  @Override
  public void reset() {
    // only needed for UNION sectors which do several iterations
    throw new UnsupportedOperationException();
  }

  @Override
  public boolean hasThrown() {
    return thrown > 0;
  }

  @Override
  public Throwable lastException() {
    return exception;
  }

  @Override
  public Map<IgnoreReason, Integer> getIgnoredCounter() {
    return ignoredCounter;
  }

  @Override
  public int getDecisionCounter() {
    return decisionCounter;
  }

  @Override
  public void acceptThrows(NameUsageBase nu) throws InterruptedException {
    try {
      acceptThrowsNoCatch(nu);
    } catch (InterruptedException e) {
      throw e; // rethrow real interruptions

    } catch (RuntimeException e) {
      exception = e;
      LOG.error("Unable to process {} with parent {}. {}:{}", nu, nu.getParentId(), e.getClass().getSimpleName(), e.getMessage(), e);
      thrown++;

    } catch (Exception e) {
      exception = e;
      LOG.error("Fatal. Unable to process {} with parent {}. {}:{}", nu, nu.getParentId(), e.getClass().getSimpleName(), e.getMessage(), e);
      thrown++;
      throw new RuntimeException(e);
    }
  }

  public void acceptThrowsNoCatch(NameUsageBase nu) throws Exception {
    counter++;
    LOG.debug("process {} {} {} -> {}", nu.getStatus(), nu.getName().getRank(), nu.getLabel(), parents.classificationToString());

    // adjust all accepted names from nomenclators to be provisionally accepted
    if (source.getType() == DatasetType.NOMENCLATURAL && nu.getStatus() == TaxonomicStatus.ACCEPTED) {
      nu.setStatus(TaxonomicStatus.PROVISIONALLY_ACCEPTED);
      LOG.debug("Mark {} as provisionally accepted by a nomenclator", nu.getLabel());
    }

    // apply common changes to the usage
    var mod = processCommon(nu);

    // track parent classification and match to existing usages. Create new ones if they dont yet exist
    var nusn = utils.toSimpleNameCached(nu);
    // this also removes lower entries from the parents list from the last usage
    parents.push(nusn, decisions.get(nu.getId()));

    final boolean qualifiedName = nu.getName().hasAuthorship();

    // ignore doubtfully marked usages in classification, e-g- wrong rank ordering
    if (parents.isDoubtful()) {
      ignored++;
      LOG.info("Ignore {} {} [{}] because it has a bad parent classification {}", nu.getName().getRank(), nu.getName().getLabel(), nu.getId(), parents.getDoubtful().usage);
      return;
    }

    // an ancestor was dropped as an undecidable homonym, so this usage goes with it.
    // Its whole subtree has to be skipped: with the ancestor never matched or created there is nothing
    // sensible left to attach to, and the descendants would otherwise be orphaned onto the family above.
    if (parents.isSkipped()) {
      incIgnored(IgnoreReason.IGNORED_PARENT, nu);
      return;
    }

    boolean unique = nu.getName().getRank().isSupraspecific() && cfg != null && cfg.xCfg.enforceUnique(nu.getName());
    boolean markMatch = false;

    // The source placed this genus in a group the reference does not know it in, e.g. a fungus under the plant family of
    // its host. Its classification cannot be trusted, so match it without one and cut it off for its descendants too.
    // See https://github.com/CatalogueOfLife/backend/issues/1608
    final boolean placementConflict = nu.isTaxon() && nu.getVerbatimKey() != null && placementConflicts.contains(nu.getVerbatimKey());
    if (placementConflict) {
      parents.mark();
    }

    // find out matching - even if we ignore the name in the merge we want the parents matched for classification comparisons
    // we have a custom usage loader registered that knows about the open batch session
    // that writes new usages to the release which might not be flushed to the database
    var snc = new SimpleNameClassified<SimpleNameCached>(nusn);
    if (placementConflict) {
      snc.setClassification(List.of());
    } else {
      snc.setClassification(parents.classificationSN(1));
      snc.setGroup(sourceGroup);
    }
    UsageMatch match = matcher.match(snc, true, unique);
    // remove matches to genera for unranked source names as genera often are homonyms with higher names and can cause serious trouble
    if (match.isMatch() && nu.getRank().otherOrUnranked() && match.usage.getRank().isGenusGroup()) {
      LOG.info("Ignore {} [{}] because it is unranked and matches a genus which can be a bad homonym match: {}", nu.getName().getLabel(), nu.getId(), match.usage.getLabel());
      match = UsageMatch.empty(targetDatasetKey);
    } else {
      LOG.debug("{} matches {}", nu.getLabel(), match);
    }
    // a placeholder matches the taxon it is anchored on, "Mollusca incertae sedis" its Mollusca, as a higher rank match.
    // Its children attach there, but the placeholder never updates that taxon
    if (match.type == MatchType.HIGHERRANK) {
      match = UsageMatch.snap(match.usage, targetDatasetKey, match.alternatives);
    }
    if (!match.isMatch() && unique) {
      for (var alt : match.alternatives) {
        if (alt.getRank() == nu.getName().getRank() && alt.getName().equalsIgnoreCase(nu.getName().getScientificName())) {
          markMatch = true;
          match = UsageMatch.snap(alt, targetDatasetKey, null);
          LOG.debug("Enforce unique name and match {} to {}", nu.getLabel(), match);
          //TODO: enforce the use of this genus for all child species
        }
      }
    }
    if (!match.isMatch() && qualifiedName && nu.isTaxon() && nu.getRank().isSpeciesOrBelow()) {
      var snCanon = SimpleNameClassified.canonicalCopy(snc);
      match = matcher.match(snCanon, false, false);
      if (match.isMatch() && sameLowClassification(match.usage.getClassification(), parents.classification())) {
        // make sure the species is in the same genus or family
        LOG.debug("Accepted {} {} has canonical match within the same family subtree: {}", nu.getRank(), nu.getLabel(), match.usage);
        match = UsageMatch.ignore(match);
      }
    }
    // A uninomial with the suffix of another rank, e.g. a genus Callianopsidae, is likely ranked wrongly in its source.
    // If the project has the name at the rank of its suffix, it is that name: its children attach there, but it is
    // neither created nor used to update it. The suffix alone never stops a name, -ina is a common genus ending too,
    // and below or above the family the match has to be shown to be the very name, see suffixMatchTrusted.
    // See https://github.com/CatalogueOfLife/data/issues/1920
    boolean suffixRankMatch = false;
    if (!match.isMatch() && !match.unresolvedHomonym && match.type != MatchType.AMBIGUOUS) {
      final Rank suffixRank = NameValidator.suffixRank(nu.getName());
      if (suffixRank != null) {
        var sncSuffix = new SimpleNameClassified<>(snc);
        sncSuffix.setRank(suffixRank);
        var suffixMatch = matcher.match(sncSuffix, true, false);
        if (suffixMatch.isMatch() && !suffixMatchTrusted(nu.getName(), sncSuffix, suffixMatch.usage)) {
          LOG.info("{} {} [{}] has the suffix of a {}, but neither an equal authorship nor a shared classification "
            + "show it is the existing {}", nu.getName().getRank(), nu.getName().getLabel(), nu.getId(), suffixRank, suffixMatch.usage);
        } else if (suffixMatch.isMatch()) {
          LOG.info("{} {} [{}] has the suffix of a {} and matches the existing {}", nu.getName().getRank(),
            nu.getName().getLabel(), nu.getId(), suffixRank, suffixMatch.usage);
          match = UsageMatch.snap(suffixMatch.usage, targetDatasetKey, suffixMatch.alternatives);
          suffixRankMatch = true;
        }
      }
    }

    // figure out closest matched parent that we can use to attach to
    Usage parent;
    if (nu.isSynonym()) {
      // make sure synonyms have a matched direct parent (second last, cause the last is the synonym itself)
      // parent can be null here, but we will skip synonyms that have no matched parent in ignoreUsage() below
      parent = usage(parents.secondLast().match);
    } else {
      // otherwise use the parent stacks lowest taxon or root, e.g. incertae sedis
      parent = usage(parents.lowestParentMatch());
    }

    // some sources contain the same name multiple times with different status. Good pro parte ones or bad ones...
    // we allow any number of synonyms as long as they have different parents
    // but only allow a single accepted name
    if (match.isMatch() && Objects.equals(sector.getId(), match.sectorKey) &&
        (match.usage.getStatus().isSynonym() || nu.getStatus().isSynonym())
    ) {
      // compare the parent the usage would be created under: a source parent which is a synonym in the project hands
      // its children to its accepted name, so the earlier copy hangs there, see
      // https://github.com/CatalogueOfLife/backend/issues/1555
      final Usage createParent = acceptedParent(nu, parent);
      // verify parents are different
      if (createParent == null ||
          // different parents, but not the same as the match, we dont want synonyms that point to themselves as accepted
          (!createParent.id.equals(match.usage.getParent()) && !createParent.id.equals(match.usage.getId()))
      ) {
        LOG.debug("Ignore match to potential pro parte synonym complex from the same source: {}", match.usage.getLabel());
        match = UsageMatch.empty(targetDatasetKey);
        //TODO: reuse existing name instance for pro parte usages when they are created below
      }
    }

    // A genus with a placement conflict joins the project genus of its name if there is a single one to join, without
    // updating it. Without one there is nowhere to put it but under the wrong host, so it is dropped with its subtree.
    if (placementConflict) {
      if (match.isMatch()) {
        LOG.info("Attach {} {} [{}] from {} with a placement conflict to {} ignoring its source classification {}",
          nu.getName().getRank(), nu.getName().getLabel(), nu.getId(), sector, match.usage, parents.classificationToString());
        match = UsageMatch.snap(match.usage, targetDatasetKey, match.alternatives);
      } else {
        LOG.warn("Skip {} {} [{}] from {} and its entire subtree: its source classification {} contradicts the reference and the project has no single {} of that name to attach to",
          nu.getName().getRank(), nu.getName().getLabel(), nu.getId(), sector, parents.classificationToString(), nu.getName().getRank());
        parents.markSubtreeAsSkipped();
        incIgnored(IgnoreReason.PLACEMENT_CONFLICT, nu);
        return;
      }
    }

    // Existing usages share this canonical name, but neither authorship, the ranks the classifications share nor
    // their taxonomic groups can tell a real homonym from the very same taxon, or which of several homonyms it is.
    // Creating the name would fabricate a duplicate, picking one would guess, so drop it and its whole subtree
    // instead - a name we cannot place with confidence contributes nothing rather than a second copy.
    // See https://github.com/CatalogueOfLife/data/issues/1718 and https://github.com/CatalogueOfLife/backend/issues/1608
    if (!match.isMatch() && match.unresolvedHomonym) {
      LOG.warn("Skip {} {} [{}] from {} and its entire subtree: other {} of the same name exist in {}, and neither authorship, the ranks they share nor their taxonomic group can tell them apart. Source classification: {}",
        nu.getName().getRank(), nu.getName().getLabel(), nu.getId(), sector, nu.getName().getRank(), targetDatasetKey, parents.classificationToString());
      parents.markSubtreeAsSkipped();
      incIgnored(IgnoreReason.AMBIGUOUS_HOMONYM, nu);
      return;
    }

    // remember the match
    parents.setMatch(match.usage);
    if (markMatch) {
      parents.mark();
    }

    // check if usage should be ignored AFTER matching as we need the parents matched to attach child taxa correctly.
    // The filters come first, so a name the matcher cannot handle, e.g. an unparsable placeholder without a names index
    // id, is counted under the reason a filter of the sector gives it, just like a parsed one. It is never merged anyway
    final boolean filtered = ignoreUsage(nu, decisions.get(nu.getId()), mod, true);
    if (filtered || match.ignore) {
      // skip this taxon, but include children
      if (!filtered && suffixRankMatch) {
        incIgnored(IgnoreReason.RANK_SUFFIX, nu);
      }
      ignored++;
      return;
    }

    // shield protected groups: neither update existing taxa nor insert new data anywhere within a protected subtree.
    // the anchor is the matched target usage (update) or the parent we would attach a new usage to (create).
    if (cfg != null && cfg.hasProtectedGroups()) {
      final String anchorId = match.isMatch() ? match.usage.getId() : (parent != null ? parent.id : null);
      if (isWithinProtectedGroup(anchorId)) {
        LOG.debug("Ignore {} {} [{}] as its placement at {} is within a protected group", nu.getRank(), nu.getLabel(), nu.getId(), anchorId);
        ignored++;
        return;
      }
    }

    // finally create or update records
    SimpleNameWithNidx sn = null;
    // creating or updating changes the ids of the source usage instance
    final String srcId = nu.getId();
    final String srcNameId = nu.getName().getId();
    if (match.isMatch()) {
      // *** UPDATE ***
      update(nu, match);
      sn = match.usage;
      mod.createOrthVarRel = false; // dont create new name relations for spelling corrections
      trackIds(srcId, sn.getId(), srcNameId, null);

    } else if (match.type == MatchType.AMBIGUOUS) {
      LOG.debug("Do not create new name as we had {} ambiguous matches for {}", match.alternatives.size(), nu.getLabel());

    } else {
      // *** CREATE ***
      if ( nu.isTaxon() && syncTaxa && !isAmbiguousGenus(nu) ||  nu.isSynonym() && syncSynonyms) {
        // a more trusted source knows the name to be unavailable, so the taxon is dropped with its subtree
        final Name unavailableName = nu.isTaxon() ? blockingUnavailableName(nu, nusn.getNamesIndexId()) : null;
        if (unavailableName != null) {
          LOG.info("Skip {} {} [{}] from {} and its entire subtree: sector {} lists {} as a name with status {}",
            nu.getName().getRank(), nu.getName().getLabel(), nu.getId(), sector, unavailableName.getSectorKey(),
            unavailableName.getLabel(), unavailableName.getNomStatus());
          parents.markSubtreeAsSkipped();
          incIgnored(IgnoreReason.UNAVAILABLE_NAME, nu);
          return;
        }
        try {
          sn = create(nu, parent, mod);
          if (sn != null) {
            trackIds(srcId, sn.getId(), srcNameId, nu.getName().getId());
          }
        } catch (UnresolvedHomonymException e) {
          // the genus or species the name needs cannot be told apart from its homonyms. Guessing one puts it into
          // another taxon, maybe another kingdom, a new one duplicates one of them, so the name is dropped with its subtree.
          LOG.warn("Skip {} {} [{}] from {} and its entire subtree: the {} it needs cannot be told apart from its homonyms in {}. Source classification: {}",
            nu.getName().getRank(), nu.getName().getLabel(), nu.getId(), sector, e.name, targetDatasetKey, parents.classificationToString());
          parents.markSubtreeAsSkipped();
          incIgnored(IgnoreReason.AMBIGUOUS_HOMONYM, nu);
          return;
        }
      }
    }

    processEnd(sn, mod);
  }

  /**
   * Detects unqualified genus usages without authorship
   * which are placed under no parents or Biota and similar parents which have no taxonomic group at all.
   *
   * These ambiguous genera often cause trouble as they match later on to pretty much anything alike
   * and also adapt (wrong) authorships.
   */
  private boolean isAmbiguousGenus(NameUsageBase nu) {
    if (nu.getRank() == Rank.GENUS) {
      var psn = parents.matchedParentsOnlySN();
      var group = groupAnalyzer.analyze(nu.toSimpleNameLink(), psn);
      if (group == null || group.equals(TaxGroup.Eukaryotes)) {
        LOG.info("Ignore canonical genus {} with vague parents: {}", nu.getLabel(), psn);
        return true;
      }
    }
    return false;
  }

  @Override
  protected boolean allowImplicitName(Usage parent, Taxon u) {
    return !Boolean.FALSE.equals(sector.getSettings().getCreateImplicitNames())
      && (!u.isProvisional() || source.getType() == DatasetType.NOMENCLATURAL) // we allow implicit names for nomenclatural records
      && !isAmbiguousGenus(u);
  }

  public void acceptName(Name n) throws InterruptedException {
    try {
      acceptNameThrowsNoCatch(n);
    } catch (InterruptedException e) {
      throw e; // rethrow real interruptions

    } catch (RuntimeException e) {
      exception = e;
      LOG.error("Unable to process name {}. {}:{}", n, e.getClass().getSimpleName(), e.getMessage(), e);
      thrown++;

    } catch (Exception e) {
      exception = e;
      LOG.error("Unable to process name {}. {}:{}", n, e.getClass().getSimpleName(), e.getMessage(), e);
      thrown++;
      throw new RuntimeException(e);
    }
  }

  private void acceptNameThrowsNoCatch(Name n) throws InterruptedException {
    counter++;
    LOG.debug("process bare {} {}", n.getRank(), n.getLabel());
    Set<InfoGroup> upd = EnumSet.noneOf(InfoGroup.class);

    // Spec: a bare name is merged onto a target candidate only if it carries authorship AND exactly
    // one candidate sharing the matched canonical has identical rank and EQUAL authorship (via
    // AuthorComparator). An unauthored bare name can never disambiguate between authorship variants,
    // so it is skipped outright - it must never be used to enrich an existing candidate.
    if (!n.hasAuthorship()) {
      return;
    }
    matchName(n);
    if (n.getNamesIndexId() == null) {
      return;
    }
    var candidates = nm.listByNidx(targetDatasetKey, n.getNamesIndexId());
    // listByNidx groups by the (now canonical-only) names index id, so it returns every
    // authorship variant sharing the canonical - not just the one matching this name's own
    // authorship & rank. Narrow down to the single, unambiguous candidate before merging.
    candidates = candidates.stream()
      .filter(c -> c.getRank() == n.getRank() && authComp.compare(n, c) == Equality.EQUAL)
      .collect(Collectors.toList());
    if (candidates.size() == 1) {
      Name existing = candidates.getFirst();
      VerbatimSource vs = new VerbatimSource(targetDatasetKey, null, sector.getId(), sector.getSubjectDatasetKey(), n.getId(), EntityType.NAME);
      var pn = updateName(existing, n, vs, upd, null, false);

      if (!upd.isEmpty()) {
        updated++;
        // make sure name has a vs key
        var vskey = vsKey(pn);
        vsm.insertSources(vskey, n, upd);
        // update name
        nm.update(pn);
        // commit in batches
        if (updated % 1000 == 0) {
          interruptIfCancelled();
          session.commit();
          batchSession.commit();
        }
      }
    } else if (candidates.isEmpty() && isUnavailable(n) && copiesBareNames()) {
      // a name the source knows to be unavailable and the target does not have: keep it as a bare name,
      // so it blocks less trusted sources from creating it
      createBareName(n);
      if (unavailable != null) {
        unavailable.add(n);
      }
    } else {
      LOG.debug("Cannot merge bare name {}. {} match candidates", n, candidates.size());
    }
  }

  /**
   * A merge must not create a taxon whose name a source at least as trusted as its own lists as an unavailable bare name,
   * a nomen nudum above all. The bare name has to be of the same rank and by the same author, and if both have a year
   * it has to be the same: an author often validated his own nomen nudum a year or more later.
   * A name without authorship is blocked too. Neither is blocked if the source of the bare name also has an available
   * name of the same names index id and rank, by the same author and year if the merged name has an authorship:
   * the source lists the merged name itself, or a homonym the authorless name cannot be told apart from.
   * An extended release only keeps bare names up to a maximum rank, see UnavailableNames.
   * The bare names of the sector itself never block: an extended release knows them only after it merged the tree of
   * the sector, a repeated project sync before, and the outcome must not depend on that.
   * See https://github.com/CatalogueOfLife/backend/issues/1604
   *
   * @return the unavailable bare name that blocks the usage or null
   */
  private @Nullable Name blockingUnavailableName(NameUsageBase nu, @Nullable Integer nidx) {
    if (unavailable == null || nidx == null) {
      return null;
    }
    final Name n = nu.getName();
    for (Name un : unavailable.get(nidx)) {
      if (Objects.equals(un.getSectorKey(), sector.getId()) || un.getRank() != n.getRank()) {
        continue;
      }
      // a lower number is a higher priority
      if (priorities().priority(un.getSectorKey()) > priorities().priority(sector.getId())) {
        continue;
      }
      if (n.hasAuthorship()) {
        if (sameAuthorship(n, un) && !sourceHasAvailableHomonym(un, n)) {
          return un;
        }
      } else if (!sourceHasAvailableHomonym(un, null)) {
        return un;
      }
    }
    return null;
  }

  private SectorPriority priorities() {
    if (priorities == null) {
      // the sectors of an extended release live in the project until they were merged, so ask the project
      priorities = cfg != null ? cfg.sectorPriority(sector.getDatasetKey()) : new SectorPriority(sector.getDatasetKey(), factory);
    }
    return priorities;
  }

  /**
   * @return true if the authors are equal and the years, if both names have one, are the same
   */
  private boolean sameAuthorship(Name n1, Name n2) {
    return authComp.compare(n1, n2) == Equality.EQUAL && !UnavailableNames.yearsDiffer(n1, n2);
  }

  /**
   * @param n the merged name. If it has an authorship the available name must have the same, otherwise any will do
   * @return true if the source dataset the unavailable bare name was copied from
   * holds another name of the same names index id and rank that is not unavailable.
   */
  private boolean sourceHasAvailableHomonym(Name un, @Nullable Name n) {
    Integer sourceKey = sectorSources.computeIfAbsent(un.getSectorKey(), sk -> {
      var s = session.getMapper(SectorMapper.class).get(DSID.of(targetDatasetKey, sk));
      return s == null ? null : s.getSubjectDatasetKey();
    });
    if (sourceKey == null) {
      return false;
    }
    for (Name c : session.getMapper(NameMapper.class).listByNidx(sourceKey, un.getNamesIndexId())) {
      if (c.getRank() == un.getRank() && (c.getNomStatus() == null || !BareName.UNAVAILABLE_STATUS.contains(c.getNomStatus()))
          && (n == null || !n.hasAuthorship() || sameAuthorship(n, c))) {
        return true;
      }
    }
    return false;
  }

  private SimpleNameWithNidx create(NameUsageBase nu, Usage parent, ModifiedUsage mod) {
    // replace accepted taxa with doubtful ones for genus parents which are synonyms
    // provisionally accepted species & infraspecies will not create an implicit genus or species !!!
    if (nu.getStatus() == TaxonomicStatus.ACCEPTED && parent != null && parent.status.isSynonym() && parent.rank == Rank.GENUS) {
      nu.setStatus(TaxonomicStatus.PROVISIONALLY_ACCEPTED);
    }
    if (parent != null && parent.status.isSynonym()) {
      parent = acceptedParent(nu, parent);
      if (parent == null) {
        // nothing to attach to. Better skip this taxon, but include children
        LOG.info("Ignore name which links to a synonym and for which we cannot find a suitable parent: {}", nu.getLabel());
        ignored++;
        return null;
      }

    } else if (nu.isSynonym() && parent == null) {
      LOG.warn("Ignore synonym without a parent: {}", nu.getLabel());
      ignored++;
      return null;

    } else if (nu.isSynonym() && parent != null && parent.rank.isGenusOrSuprageneric() && nu.getRank().isSpeciesOrBelow()) {
      // a species-or-below name that is a synonym directly under a genus (or higher) is malformed -
      // there is no accepted species to attach it to, so do not place it under the genus
      LOG.info("Ignore {} synonym {} whose accepted parent is a {} - no valid species to attach to", nu.getRank(), nu.getLabel(), parent.rank);
      ignored++;
      return null;

    } else if (nu.isTaxon() && parent != null && parent.rank.notOtherOrUnranked() && nu.getRank().higherOrEqualsTo(parent.rank)) {
      LOG.info("Avoid bad rank ordering. Do not create {} {} with parent: {}", nu.getRank(), nu.getLabel(), parent.rank);
      ignored++;
      return null;
    }

    // add well known identifiers
    if (usageIdScope != null) {
      nu.addIdentifier(wellKnownId(usageIdScope, nu.getId()));
    }
    if (nameIdScope != null) {
      nu.getName().addIdentifier(wellKnownId(nameIdScope, nu.getName().getId()));
    }

    // only add a new name if we do not have already multiple names that we cannot clearly match
    // track if we are outside of the sector target
    if (target != null && parent != null
      && !Objects.equals(parent.id, target.getId())
      && !containsID(matcher.store().getClassification(parent.id), target.getId())
    ) {
      mod.add(Issue.SYNC_OUTSIDE_TARGET);
    }
    // *** CREATE *** keeping the issues flagged while processing, e.g. the name validation
    var sn = super.create(nu, parent, mod);
    created++;
    parents.setMatch(sn);
    matcher.store().add(sn);
    return sn;
  }

  /**
   * The parent a usage is created under: a parent which is a synonym in the project is replaced by its accepted name,
   * or for a taxon by the next one above it that is ranked higher than the taxon.
   * The parents are read through the batch session, as the synonym may have been created by this sync.
   *
   * @return the given parent unless it is a synonym, null if a synonym parent leads to no suitable accepted name
   */
  private Usage acceptedParent(NameUsageBase nu, Usage parent) {
    if (parent == null || !parent.status.isSynonym()) {
      return parent;
    }
    var p = num.getSimpleParent(targetKey.id(parent.id));
    // make sure rank hierarchy makes sense - can be distorted by synonyms
    if (p == null || (nu.isTaxon() && nu.getRank().notOtherOrUnranked() && p.getRank().lowerOrEqualsTo(nu.getRank()))) {
      while (p != null && p.getRank().lowerOrEqualsTo(nu.getRank())) {
        p = num.getSimpleParent(targetKey.id(p.getId()));
      }
    }
    return p == null ? null : usage(p);
  }

  private static boolean sameLowClassification(List<SimpleNameCached> cl1, List<MatchedParentStack.MatchedUsage> cl2) {
    Set<String> names1 = cl1.stream()
      .filter(n -> LOW_RANKS.contains(n.getRank()))
      .map(n -> n.getName().toLowerCase())
      .collect(Collectors.toSet());
    return !names1.isEmpty() && cl2.stream()
      .filter(n -> LOW_RANKS.contains(n.usage.getRank()))
      .anyMatch(n -> names1.contains(n.usage.getName().toLowerCase()));
  }

  /**
   * A family or subfamily name found at the rank of a uninomial's suffix is the name itself: no real genus ends in -idae
   * or -inae. Other suffixes are endings of real genera too. The name of a tribe or subtribe is formed from the stem of a
   * genus with -ini or -ina, and the project may hold one spelled just like a genus of another family: the clearwing moth
   * genus Melittina Le Cerf, 1917 and the bee subtribe Melittina. The superfamily suffix -oidea ends genera like
   * Ephemeroidea Hampson, 1893, a moth, next to the mayfly superfamily. So any other match is only trusted with an equal
   * authorship or, if one of the two has none, a shared name at the next main rank above the match: the family of a
   * tribe, the order of a superfamily. A different authorship never gets here, the matcher keeps those apart already.
   * See docs/2026-12-03-suffix-rank-merge-match.md
   *
   * @param name the source name, ranked as its source gives it
   * @param query the source usage as matched at the rank of its suffix, with its source classification
   * @param match the usage found at that rank
   */
  @VisibleForTesting
  boolean suffixMatchTrusted(Name name, SimpleNameClassified<SimpleNameCached> query, SimpleNameClassified<SimpleNameCached> match) {
    if (SUFFIX_RANKS_BY_NAME.contains(match.getRank())) {
      return true;
    }
    if (name.hasAuthorship() && match.hasAuthorship()) {
      return authComp.compare(name, UsageMatcher.parseSciName(match)) == Equality.EQUAL;
    }
    var shared = Rank.LINNEAN_RANKS.reversed().stream()
      .filter(r -> r.higherThan(match.getRank()))
      .findFirst();
    if (shared.isEmpty()) {
      return false;
    }
    var names = names(query.getClassification(), shared.get());
    return !names.isEmpty() && names(match.getClassification(), shared.get()).stream().anyMatch(names::contains);
  }

  private static Set<String> names(@Nullable List<? extends SimpleName> classification, Rank rank) {
    return classification == null ? Set.of() : classification.stream()
      .filter(n -> n.getRank() == rank && n.getName() != null)
      .map(n -> n.getName().toLowerCase())
      .collect(Collectors.toSet());
  }

  private static boolean containsID(List<SimpleNameCached> usages,  String id){
    return usages != null && usages.stream().anyMatch(u -> u.getId().equals(id));
  }

  /**
   * @return true if the given target usage belongs to a protected group, i.e. it is a protected root itself
   * or any of its ancestors is a protected root. Usages within a protected group must not receive any
   * merge updates and no new data may be inserted below them.
   */
  private boolean isWithinProtectedGroup(String usageId) {
    if (usageId == null || cfg == null || !cfg.hasProtectedGroups()) {
      return false;
    }
    try {
      // classification includes the usage itself and all its ancestors
      for (var u : matcher.store().getClassification(usageId)) {
        if (cfg.isProtectedRoot(u.getId())) {
          return true;
        }
      }
    } catch (RuntimeException e) {
      LOG.warn("Unable to resolve classification for {} while checking protected groups", usageId, e);
    }
    return false;
  }

  @Override
  protected boolean ignoreUsage(NameUsageBase u, @Nullable EditorialDecision decision, IssueContainer issues, boolean filterSynonymsByRank) {
    var ignore =  super.ignoreUsage(u, decision, issues, true);
    if (!ignore) {
      // additional checks - we dont want any unranked unless they are OTU style codes, i.e. BOLD BINs and UNITE SH codes,
      // which the name parser types IDENTIFIER since v5. It folded them into OTHER in v4, but every source merged today
      // stores them as IDENTIFIER, and all an OTHER exemption still let through was unparsable junk like "R ogas eurinus".
      if (u.getRank() == Rank.UNRANKED && u.getName().getType() != NameType.IDENTIFIER) {
        // count it, otherwise the loss is invisible in the sector import metrics
        return incIgnored(IgnoreReason.RANK, u);
      }
      // a ranked name the parser could not make sense of is no name to merge, e.g. a family "0" that became the parent of
      // existing base genera. Viruses are OTHER too, but carry the virus code. A name type filter set on the sector itself
      // or a reviewed decision has the final say - a profile default like COL's "Project defaults", which admits OTHER for
      // every sector, does not. See https://github.com/CatalogueOfLife/data/issues/1730 and #1636
      if (u.getName().getType() == NameType.OTHER && u.getName().getCode() != NomCode.VIRUS
          && !nameTypesBySector
          && (decision == null || decision.getMode() != EditorialDecision.Mode.REVIEWED)) {
        return incIgnored(IgnoreReason.NAME_OTHER, u);
      }
      // check the dynamically generated name validation issues without loading
      if (issues.contains(Issue.INCONSISTENT_NAME)) {
        return incIgnored(IgnoreReason.INCONSISTENT_NAME, u);
      }
    }
    return ignore;
  }

  /**
   * Use the same usage matching to find existing taxa
   *
   * @throws UnresolvedHomonymException for a name that cannot be told apart from existing homonyms
   */
  @Override
  protected Usage findExisting(Name n, Usage parent) {
    var snc = utils.toSimpleNameClassified(new Taxon(n), parents.classificationSN());
    snc.setGroup(sourceGroup);
    var m = matcher.match(snc, true, false);
    // make sure rank is correct - canonical matches are across ranks
    if (m.usage != null && m.usage.getRank() == n.getRank()) {
      return usage(m.usage);
    }
    if (m.unresolvedHomonym) {
      throw new UnresolvedHomonymException(n.getRank() + " " + n.getLabel());
    }
    return null;
  }

  /**
   * Thrown while looking up the implicit genus or species of a name that cannot be told apart from existing homonyms.
   * It aborts the creation of the name before anything is persisted.
   */
  static class UnresolvedHomonymException extends RuntimeException {
    final String name;

    UnresolvedHomonymException(String name) {
      super("Unresolved homonym " + name);
      this.name = name;
    }
  }

  @Override
  protected void cacheImplicit(Taxon t) {
    var snc = utils.toSimpleNameCached(t);
    matcher.store().add(snc);
  }

  @Override
  protected boolean correctNumerals() {
    return cfg != null && cfg.xCfg != null && cfg.xCfg.numeralEpithetCorrection;
  }

  @Override
  protected boolean acceptedNameExists(Name name) {
    // resolve the exact names index entry which encodes rank + authorship
    var m = nameIndex.match(name, false, false);
    // single-tier index: the matched entry is its own canonical, so its nidx is the canonical id
    if (!m.isMatched() || m.getNidx() == null) {
      return false;
    }
    var existing = matcher.store().usagesByCanonicalId(m.getNidx());
    if (existing == null) {
      return false;
    }
    final Integer nidxId = m.getNidx();
    // only suppress the original-as-synonym if the exact same name incl. authorship (same names
    // index id, not just the canonical) already exists as an accepted usage
    return existing.stream().anyMatch(u -> u.getStatus() != null && u.getStatus().isTaxon()
      && nidxId.equals(u.getNamesIndexId()));
  }

  /**
   * Reads through the batch session, whose selects flush its pending statements first and so see all writes of this
   * sync. It used to commit before every read, once per matched usage.
   */
  private Name loadFromDB(String usageID) {
    return nm.getByUsage(targetDatasetKey, usageID);
  }

  private boolean proposedParentDoesNotConflict(SimpleName existing, SimpleName existingParent, SimpleName proposedParent) {
    // shortcut for special case of incertae sedis parent
    // regardless of its rank we should always update the classification!
    if (cfg != null && cfg.incertae != null && cfg.incertae.getId().equals(existingParent.getId())) {
      return true;
    }
    boolean existingParentFound = false;
    if (existingParent.getRank().higherThan(proposedParent.getRank())
        && proposedParent.getRank().higherThan(existing.getRank())
        && !existingParent.getId().equals(proposedParent.getId())
    ) {
      // now check the newly proposed classification does also contain the current parent to avoid changes - we only want to patch missing ranks
      // but also make sure the existing name is not part of the proposed classification as this will result in a fatal circular loop!
      var proposedClassification = matcher.store().getClassification(proposedParent.getId());
      for (var propHigherTaxon : proposedClassification) {
        if (propHigherTaxon.getId().equals(existing.getId())) {
          LOG.debug("Avoid circular classifications by updating the parent of {} {} to {} {}", existing.getRank(), existing.getLabel(), proposedParent.getRank(), proposedParent.getLabel());
          return false;
        }
        if (propHigherTaxon.getId().equals(existingParent.getId())) {
          existingParentFound = true;
        }
      }
    }
    return existingParentFound;
  }

  /**
   * Adds the extension records of a source usage to an existing usage,
   * skipping all that are duplicates of the existing ones, e.g. a distribution for an area that exists already.
   */
  private <T extends ExtensionEntity & DuplicateCheck<T>> void addExtensions(EntityType type, NameUsageBase nu, DSID<String> existingUsageKey, VerbatimSource vs) {
    @SuppressWarnings("unchecked")
    final var mapper = (TaxonExtensionMapper<T>) batchSession.getMapper(CopyUtil.extensionMapper(type));
    List<T> existingRecords = null;
    recloop:
    for (T e : mapper.listByTaxon(nu)) {
      // lazily query existing records
      if (existingRecords == null) {
        existingRecords = mapper.listByTaxon(existingUsageKey);
      }
      for (var ex : existingRecords) {
        if (ex.isDuplicate(e)) {
          continue recloop;
        }
      }
      e.setId(null);
      e.setVerbatimKey(null);
      e.setVerbatimSourceKey(verbatimSourceKey(vs));
      e.setSectorKey(sector.getId());
      e.setDatasetKey(targetDatasetKey);
      e.applyUser(user);
      e.setReferenceId(lookupOrCreateReference(e.getReferenceId()));
      mapper.create(e, existingUsageKey.getId());
      existingRecords.add(e);
      extensions++;
      trackUpdated(existingUsageKey.getId());
    }
  }

  /**
   * Lazily persist a new verbatim source if the key is not existing yet
   */
  private int verbatimSourceKey(VerbatimSource v) {
    if (v.getId() == null) {
      // first persist to create the key
      v.setId(vsIdGen++);
      vsm.create(v);
    }
    return v.getId();
  }
  private void updateParent(NameUsageBase nu, DSID<String> existingUsageKey, UsageMatch existing, SimpleNameWithNidx existingParent, SimpleNameWithNidx parent, Set<InfoGroup> upd) {
    LOG.debug("Update {} with closer parent {} {} than {} from {}", existing.usage, parent.getRank(), parent.getId(), existingParent, nu);
    // the update runs on the autocommit session, a connection of its own, which only sees a parent created by this sync
    // once it is committed - or its foreign key check fails. This used to commit for every matched taxon, updated or not.
    batchSession.commit();
    numRO.updateParentId(existingUsageKey, parent.getId(), user);
    matcher.store().updateParentId(existingUsageKey.getId(), parent.getId());
    // the match is a copy of what the store holds. A name update later puts it back into the store, see updateName,
    // which must not bring the previous parent back for all sectors still to be merged
    existing.usage.setParent(parent.getId());
    upd.add(InfoGroup.PARENT);
  }

  /**
   * Updates an existing usage with what the matching source usage adds to it.
   * Taxon information - the parent, vernacular names, distributions, media, properties, environments - only comes from a
   * usage of the same major status, as it describes the taxon concept. The name is shared whatever the status, so a
   * source usage of a different one still adds the facts of the name it lacks: its published in reference, type material,
   * etymology and gender, but never its authorship or rank, which make the name and its identifier.
   * A misapplied name on either side adds nothing then: its published in reference is mostly the misapplying sensu.
   * See https://github.com/CatalogueOfLife/backend/issues/1429
   */
  private void update(NameUsageBase nu, UsageMatch existing) {
    final boolean sameStatus = nu.getStatus().getMajorStatus() == existing.usage.getStatus().getMajorStatus();
    if (!sameStatus && (nu.getStatus() == TaxonomicStatus.MISAPPLIED || existing.usage.getStatus() == TaxonomicStatus.MISAPPLIED)) {
      LOG.debug("Ignore update of {} {} {} from source {}:{} with status {}", existing.usage.getStatus(), existing.usage.getRank(), existing.usage.getLabel(), sector.getSubjectDatasetKey(), nu.getId(), nu.getStatus());

    } else {
      if (sameStatus) {
        LOG.debug("Update {} {} {} from source {}:{} with status {}", existing.usage.getStatus(), existing.usage.getRank(), existing.usage.getLabel(), sector.getSubjectDatasetKey(), nu.getId(), nu.getStatus());
      } else {
        LOG.debug("Update the name of {} {} {} from source {}:{} with different status {}", existing.usage.getStatus(), existing.usage.getRank(), existing.usage.getLabel(), sector.getSubjectDatasetKey(), nu.getId(), nu.getStatus());
      }

      // we need to
      // 1) load the primary source and add secondary sources if we update anything
      // 2) create a new verbatim source for all newly added supplementary records like vernaculars, distributions, etc
      //    we do only create the VS record when it is actually needed, so we start with just the instance without persisted key:
      VerbatimSource vs = new VerbatimSource(targetDatasetKey, null, sector.getId(), sector.getSubjectDatasetKey(), nu.getId(), EntityType.NAME_USAGE);
      Set<InfoGroup> upd = EnumSet.noneOf(InfoGroup.class);

      // set targetKey to the existing usage
      final var existingUsageKey = DSID.of(targetDatasetKey, existing.usage.getId());
      boolean potentiallyExtinct = false;
      if (sameStatus && existing.usage.getStatus().isTaxon()) {
        // patch classification of accepted names if direct parent adds to it
        if (syncTaxa) {
          var matchedParents = parents.matchedParentsOnly(existing.usage.getId());
          if (!matchedParents.isEmpty()) {
            var parent = matchedParents.getLast().match;
            if (parent != null) {
              if (parent.getStatus().isSynonym()) {
                LOG.info("Do not update {} with a closer synonym parent {} {} from {}", existing.usage, parent.getRank(), parent.getId(), nu);

              } else {
                var existingParent = existing.usage.getClassification() == null || existing.usage.getClassification().isEmpty() ? null : existing.usage.getClassification().get(0);
                // the conflict check reads through the matcher store on the batch session, which sees its own writes
                if (existingParent == null || proposedParentDoesNotConflict(existing.usage, existingParent, parent)) {
                  updateParent(nu, existingUsageKey, existing, existingParent, parent, upd);
                }
              }
            }
          }
        }
        // vernacular names
        if (entities.contains(EntityType.VERNACULAR)) {
          final var mapper = batchSession.getMapper(VernacularNameMapper.class);
          List<VernacularName> existingVNames = null;
          vnloop:
          for (var vn : mapper.listByTaxon(nu)) {
            // we only want to add vernaculars with a name & language
            if (vn.getName() == null || vn.getLanguage() == null) continue;

            // ignore if they have pipes, semicolon or commas as these are nearly always badly concatenated values
            if (InterpreterUtils.unlikelyVernacular(vn.getName())) continue;

            // does it exist already?
            if (existingVNames == null) {
              // lazily query existing vnames
              existingVNames = mapper.listByTaxon(existing);
            }
            for (var evn : existingVNames) {
              if (sameVName(vn, evn)) {
                continue vnloop;
              }
            }
            // a new vernacular - its verbatim record belongs to the source
            vn.setId(null);
            vn.setVerbatimKey(null);
            vn.setVerbatimSourceKey(verbatimSourceKey(vs));
            vn.setSectorKey(sector.getId());
            vn.setDatasetKey(targetDatasetKey);
            vn.applyUser(user);
            // check if the entity refers to a reference which we need to lookup / copy
            String ridCopy = lookupOrCreateReference(vn.getReferenceId());
            vn.setReferenceId(ridCopy);
            CopyUtil.transliterateVernacularName(vn, IssueContainer.VOID);
            mapper.create(vn, existingUsageKey.getId());
            existingVNames.add(vn);
            vernaculars++;
            trackUpdated(existingUsageKey.getId());
          }
        }
        // distributions, media & taxon properties
        for (var type : MERGED_EXTENSIONS) {
          if (entities.contains(type)) {
            addExtensions(type, nu, existingUsageKey, vs);
          }
        }
        // environments, temporal range & extinct flag
        if (syncTaxa && nu.isTaxon()) {
          potentiallyExtinct = updateTaxonInfo((Taxon) nu, existingUsageKey, upd);
        }
      }

      // try to also update the name - conditional checks within the subroutine
      // this can change the existing usage ID if the authorship changes !!!
      // null if names are not synced and nothing loaded the name
      Name pn = updateName(null, nu.getName(), vs, upd, existing, !sameStatus);

      if (!upd.isEmpty() || potentiallyExtinct) {
        if (!upd.isEmpty()) {
          this.updated++;
        }
        trackUpdated(existingUsageKey.getId());
        // update name & usage vsKey
        // both name and usage can have a key to a verbatim source. Ideally they are the same
        Integer uvsKey = vsm.getVSKeyByUsage(existing);
        DSID<Integer> vsKey;
        if (uvsKey != null) {
          vsKey = DSID.of(targetDatasetKey, uvsKey);
        } else if (pn != null && pn.getVerbatimSourceKey() != null) {
          vsKey = DSID.of(targetDatasetKey, pn.getVerbatimSourceKey());
        } else {
          vsKey = createSecondaryVS();
        }
        if (!upd.isEmpty()) {
          vsm.insertSources(vsKey, nu, upd);
        }
        if (potentiallyExtinct) {
          vsm.addIssue(vsKey, Issue.POTENTIALLY_EXTINCT);
        }
        if (pn != null) {
          if (pn.getVerbatimSourceKey() == null) {
            pn.setVerbatimSourceKey(vsKey.getId());
          }
          nm.update(pn);
        }
        if (uvsKey == null) {
          num.updateVerbatimSourceKey(existingUsageKey, vsKey.getId());
        }
      }

    }

    // add well know name and usage ids
    if (usageIdScope != null) {
      num.addIdentifier(existing, List.of(wellKnownId(usageIdScope, nu.getId())));
    }
  }

  /**
   * Gives an existing taxon the environments and temporal range of the source taxon if it has none.
   * The extinct flag is never changed: a source that alone claims a taxon to be extinct is reported for review instead.
   * The existing values are read through the autocommit session, which does not block on the batch session's locks.
   *
   * @param src the source taxon
   * @param key the existing taxon to update
   * @param upd set of info groups updated from the source, the ones updated here are added to it
   * @return true if the source flags the existing taxon as extinct while it is not
   */
  private boolean updateTaxonInfo(Taxon src, DSID<String> key, Set<InfoGroup> upd) {
    final boolean srcEnv = src.getEnvironments() != null && !src.getEnvironments().isEmpty();
    final boolean srcRange = src.getTemporalRangeStart() != null || src.getTemporalRangeEnd() != null;
    final boolean srcExtinct = Boolean.TRUE.equals(src.isExtinct());
    if (!srcEnv && !srcRange && !srcExtinct) return false;

    // through the batch session, the existing taxon may have been created by this very sync
    var t = num.getTaxonInfo(key);
    if (t == null) return false;
    boolean changed = false;
    if (srcEnv && (t.getEnvironments() == null || t.getEnvironments().isEmpty())) {
      t.setEnvironments(EnumSet.copyOf(src.getEnvironments()));
      upd.add(InfoGroup.ENVIRONMENT);
      changed = true;
      LOG.debug("Updated {} with environments {}", key, t.getEnvironments());
    }
    if (srcRange && t.getTemporalRangeStart() == null && t.getTemporalRangeEnd() == null) {
      t.setTemporalRangeStart(src.getTemporalRangeStart());
      t.setTemporalRangeEnd(src.getTemporalRangeEnd());
      upd.add(InfoGroup.TEMPORAL_RANGE);
      changed = true;
      LOG.debug("Updated {} with temporal range {} - {}", key, t.getTemporalRangeStart(), t.getTemporalRangeEnd());
    }
    if (changed) {
      num.updateTaxonInfo(key, t.getEnvironments(), t.getTemporalRangeStart(), t.getTemporalRangeEnd(), user);
    }
    return srcExtinct && !Boolean.TRUE.equals(t.isExtinct());
  }

  /**
   * Builds a well-known identifier for the given scope, extracting the plain local id from the raw
   * source id in case the source publishes full resolver URLs instead of plain ids (see {@link IdentifierScope#extractId}).
   */
  private Identifier wellKnownId(String scope, String rawId) {
    var def = IdentifierScopes.byScope(scope);
    return new Identifier(scope, def != null ? def.extractId(rawId) : rawId);
  }

  /**
   * Creates a new verbatim source record to hold issues and secondary sources.
   * But do not link to a primary source, i.e. not populate sector, sourceId & source dataset
   */
  private VerbatimSource createSecondaryVS() {
    var vs = new VerbatimSource(targetDatasetKey, vsIdGen++, null, null, null, null);
    vsm.create(vs);
    return vs;
  }

  /**
   * Use the verbatim source key from a name instance or create a new emtpy VS record with no source link.
   * The name.verbatimSourceKey property is set, but not persisted yet!
   * @return the VS key
   */
  private DSID<Integer> vsKey(Name n) {
    // we can see usages and names that were manually created and have not been synced, this do not have a verbatim source!
    // So we need to create missing ones in such cases...
    if (n.getVerbatimSourceKey() != null) {
      return DSID.of(targetDatasetKey, n.getVerbatimSourceKey());
    }
    var vs = createSecondaryVS();
    n.setVerbatimSourceKey(vs.getId());
    return vs;
  }

  /**
   * Either the Name n or the existing usage must be given!
   */
  private Name lazilyLoad(@Nullable Name n, @Nullable UsageMatch existingUsage) {
    return n != null ? n : loadFromDB(existingUsage.usage.getId());
  }

  /**
   * Updates an existing name.
   * Either the Name n or the existing usage must be given!
   * If a new authorship is added the key of the existingUsage will change to a new temp id !
   *
   * @param n name to be updated
   * @param src source for updates
   * @param vs verbatim source for the source record, but might not have been persisted yet with a key. Will only be used for newly created records like type material!
   * @param upd set of info groups that have been updated from this verbatim source. Will be persisted in the calling method.
   * @param existingUsage usage match instance corresponding to Name n - only used to update the matcher cache to be in sync with the name.
   *                 Not needed for bare name merging
   * @param nameFactsOnly if true neither the authorship nor the rank are taken, which make the name and its identifier,
   *                      only facts about the same name, see {@link #update(NameUsageBase, UsageMatch)}
   * @return
   */
  private Name updateName(@Nullable Name n, Name src, VerbatimSource vs, Set<InfoGroup> upd, @Nullable UsageMatch existingUsage,
                          boolean nameFactsOnly) {
    if (n == null && existingUsage == null) return null;

    if (syncNames) {
      n = lazilyLoad(n, existingUsage);
      final int updSizeStart = upd.size();
      if (!nameFactsOnly && src.hasParsedAuthorship() && !n.hasAuthorship()) {
        upd.add(InfoGroup.AUTHORSHIP);
        n.setCombinationAuthorship(src.getCombinationAuthorship());
        n.setBasionymAuthorship(src.getBasionymAuthorship());
        n.rebuildAuthorship();
        if (existingUsage != null) {
          existingUsage.usage.setAuthorship(n.getAuthorship());
        }
        LOG.debug("Updated {} with authorship {}", n.getScientificName(), n.getAuthorship());
      }
      if (src.getEtymology() != null && n.getEtymology() == null) {
        upd.add(InfoGroup.ETYMOLOGY);
        n.setEtymology(src.getEtymology());
        LOG.debug("Updated {} with etymology", n.getScientificName());
      }
      if (src.getGender() != null && n.getGender() == null) {
        upd.add(InfoGroup.GENDER);
        n.setGender(src.getGender());
        n.setGenderAgreement(src.hasGenderAgreement());
        LOG.debug("Updated {} with gender {}", n.getScientificName(), n.getGender());
      }
      if (!nameFactsOnly && !src.getRank().isUncomparable() && n.getRank().isUncomparable()
        && RankComparator.compare(n.getRank(), src.getRank()) != Equality.DIFFERENT
      ) {
        upd.add(InfoGroup.RANK);
        n.setRank(src.getRank());
        if (existingUsage != null) {
          existingUsage.usage.setRank(n.getRank());
        }
        LOG.debug("Updated {} with rank {}", n.getScientificName(), n.getRank());
      }
      // also update the original match as we cache and reuse that
      if (!nameFactsOnly && upd.size() != updSizeStart) {
        if (!Objects.equals(src.getNamesIndexId(), n.getNamesIndexId())) {
          // update name match in db
          n.setNamesIndexId(src.getNamesIndexId());
          // the name might not have had a match record before
          nmm.persist(n, n.getSectorKey(), src.getNamesIndexId());
          if (existingUsage != null) {
            existingUsage.usage.setNamesIndexId(src.getNamesIndexId());
          }
        }
        // keep matcher storage in sync
        if (existingUsage != null) {
          // a plain copy, as the match also carries its classification, which gets outdated by any change to a parent
          matcher.store().add(new SimpleNameCached(existingUsage.usage));
        }
      }
      if (n.getPublishedInId() == null && src.getPublishedInId() != null) {
        setPubInRef(n, src, upd);
      }
    }

    // now try to update the reference itself if it existed already
    if (syncReferences && !upd.contains(InfoGroup.PUBLISHED_IN) && src.getPublishedInId() != null) {
      n = lazilyLoad(n, existingUsage);
      if (n.getPublishedInId() == null) {
        // just add a reference
        setPubInRef(n, src, upd);
      } else {
        mergePubInRef(n, src, upd);
      }
    }

    // type material
    if (entities.contains(EntityType.TYPE_MATERIAL)) {
      n = lazilyLoad(n, existingUsage);
      final var mapper = batchSession.getMapper(TypeMaterialMapper.class);
      List<TypeDesignation> existingTDs = null;
      tmloop:
      for (var td : mapper.listDesignations(src)) {
        // we only want to add type material with important states
        if (td.getStatus() == null || !td.getStatus().isPrimary()) {
          continue;
        }
        // does it exist already?
        // lazily query existing material
        if (existingTDs == null) {
          existingTDs = mapper.listDesignations(n);
        }
        for (var etd : existingTDs) {
          if (sameType(td, etd)) {
            continue tmloop;
          }
        }
        // a new type
        var tm = td.getTypeMaterial();
        var link = new TypifiedName(n.getId(), td.getStatus());
        String copyId = typeMaterialIds.get(tm.getId());
        if (copyId != null) {
          // the specimen was copied already for another name of this sync
          mapper.createName(targetDatasetKey, copyId, link);
        } else {
          tm.setId(typeMaterialIds.issue(tm.getId()));
          tm.setVerbatimKey(null);
          // only names merged by this sync are linked
          tm.setNames(new ArrayList<>(List.of(link)));
          tm.setVerbatimSourceKey(verbatimSourceKey(vs));
          tm.setSectorKey(sector.getId());
          tm.setDatasetKey(targetDatasetKey);
          tm.applyUser(user);
          // check if the entity refers to a reference which we need to lookup / copy
          String ridCopy = lookupOrCreateReference(tm.getReferenceId());
          tm.setReferenceId(ridCopy);
          mapper.create(tm);
        }
        existingTDs.add(new TypeDesignation(n.getId(), td.getStatus(), tm));
      }
    }

    // well known name identifier
    if (existingUsage != null && nameIdScope != null) {
      var nid = DSID.of(existingUsage.getDatasetKey(), nm.getNameIdByUsage(existingUsage.getDatasetKey(), existingUsage.getId()));
      nm.addIdentifier(nid, List.of(new Identifier(nameIdScope, src.getId())));
    }
    return n;
  }

  private void setPubInRef(Name n, Name src, Set<InfoGroup> upd) {
    Reference ref = rm.get(DSID.of(src.getDatasetKey(), src.getPublishedInId()));
    n.setPublishedInId(lookupOrCreateReference(ref));
    upd.add(InfoGroup.PUBLISHED_IN);
    usePageOf(src, n, upd);
    LOG.debug("Updated {} with publishedIn", n);
  }

  /**
   * Takes page and page link along with a reference taken from the source. A value the source does not have stays.
   */
  @VisibleForTesting
  static void usePageOf(Name src, Name n, Set<InfoGroup> upd) {
    if (src.getPublishedInPage() != null && !src.getPublishedInPage().equals(n.getPublishedInPage())) {
      n.setPublishedInPage(src.getPublishedInPage());
      upd.add(InfoGroup.PUBLISHED_IN_PAGE);
    }
    if (src.getPublishedInPageLink() != null && !src.getPublishedInPageLink().equals(n.getPublishedInPageLink())) {
      n.setPublishedInPageLink(src.getPublishedInPageLink());
      upd.add(InfoGroup.PUBLISHED_IN_PAGE_LINK);
    }
  }

  /**
   * Merges the publishedIn of a source name into a name which already cites a different reference, see #1606.
   * Only when {@link PublishedInIdentity} finds both cite the same page or work, the name gets the page and page link it
   * is missing, and its reference the DOI and URL of the same article. The reference is shared by other names, so it is
   * never changed on weaker evidence and its citation is kept as it is - references are looked up by their citation.
   * An existing reference that is nothing but the authors and year of the name is replaced by the source reference for
   * this name only. The source is credited only for what it changed, so that adding a DOI does not take the credit for a
   * page link some other source gave.
   */
  private void mergePubInRef(Name n, Name src, Set<InfoGroup> upd) {
    Reference ref = rm.get(DSID.of(targetDatasetKey, n.getPublishedInId()));
    Reference srcRef = rm.get(DSID.of(src.getDatasetKey(), src.getPublishedInId()));
    if (ref == null || srcRef == null) {
      return;
    }
    var v = PublishedInIdentity.compare(n, ref, src, srcRef);
    if (v.contradicted()) {
      LOG.debug("Do not merge publishedIn of {} from {}: {}", n, src, v.reason());

    } else if (v.stub()) {
      n.setPublishedInId(lookupOrCreateReference(srcRef));
      upd.add(InfoGroup.PUBLISHED_IN);
      usePageOf(src, n, upd);
      LOG.debug("Replaced publishedIn stub {} of {} with {}", ref.getCitation(), n, srcRef.getCitation());

    } else if (v.samePage() || v.sameWork()) {
      if (n.getPublishedInPage() == null && src.getPublishedInPage() != null) {
        n.setPublishedInPage(src.getPublishedInPage());
        upd.add(InfoGroup.PUBLISHED_IN_PAGE);
      }
      if (n.getPublishedInPageLink() == null && src.getPublishedInPageLink() != null) {
        n.setPublishedInPageLink(src.getPublishedInPageLink());
        upd.add(InfoGroup.PUBLISHED_IN_PAGE_LINK);
      }
      if (v.doi() != null) {
        if (ref.getCsl() == null) {
          ref.setCsl(new CslData());
        }
        ref.getCsl().setDOI(v.doi());
        if (ref.getCsl().getURL() == null && srcRef.getCsl() != null) {
          ref.getCsl().setURL(srcRef.getCsl().getURL());
        }
        ref.applyUser(user);
        rm.update(ref);
        upd.add(InfoGroup.PUBLISHED_IN);
        LOG.debug("Added DOI {} to reference {}", v.doi(), ref.getCitation());
      }
    }
  }

  /**
   * @param vn1 required to have a name & language!
   */
  private static boolean sameVName(VernacularName vn1, VernacularName vn2) {
    return Objects.equals( lc(rmWS(vn1.getName())), lc(rmWS(vn2.getName())) ) ||
      ( vn1.getLatin() != null && lc(rmWS(vn1.getLatin())).equalsIgnoreCase(lc(rmWS(vn2.getLatin()))) );
  }

  private static boolean sameType(TypeDesignation td1, TypeDesignation td2) {
    final var mt1 = td1.getTypeMaterial();
    final var tm2 = td2.getTypeMaterial();
    return (
        rmWS(mt1.getId()).equalsIgnoreCase(rmWS(tm2.getId()))
      ) || (
        // only keep one holo
        td1.getStatus() == TypeStatus.HOLOTYPE && td2.getStatus() == TypeStatus.HOLOTYPE
      ) || (
        // only keep one lectotype
        td1.getStatus() == TypeStatus.LECTOTYPE && td2.getStatus() == TypeStatus.LECTOTYPE
      ) || (
        Objects.equals( rmWS(mt1.getInstitutionCode()), rmWS(tm2.getInstitutionCode()) ) &&
        Objects.equals( rmWS(mt1.getCatalogNumber()), rmWS(tm2.getCatalogNumber()) )
      );
  }

  /**
   * Copies all name and taxon relations based on ids collected during the accept calls by the tree traversal.
   */
  /**
   * Remembers the target ids of a synced source usage and its name, but only if needed to copy relations later.
   * @param nameId the target name id or null if the usage was matched to an existing one, so it is looked up lazily
   */
  private void trackIds(String srcId, String usageId, String srcNameId, @Nullable String nameId) {
    if (entities.contains(EntityType.SPECIES_INTERACTION)) {
      usageIds.put(srcId, usageId);
    }
    if (entities.contains(EntityType.NAME_RELATION)) {
      if (nameId == null) {
        matchedNameUsageIds.put(srcNameId, usageId);
      } else {
        nameIds.put(srcNameId, nameId);
      }
    }
  }

  @Override
  protected Collection<String> syncedSourceNameIds() {
    var ids = new HashSet<>(nameIds.keySet());
    ids.addAll(matchedNameUsageIds.keySet());
    return ids;
  }

  @Override
  protected String targetNameId(String sourceNameId) {
    return nameIds.computeIfAbsent(sourceNameId, id -> {
      var usageId = matchedNameUsageIds.get(id);
      // through the batch session, the usage may have been created by this sync and not be committed yet
      return usageId == null ? null : nm.getNameIdByUsage(targetDatasetKey, usageId);
    });
  }

  /**
   * Copies name relations and species interactions of synced names and usages, skipping those existing already.
   */
  @Override
  public void copyRelations() {
    copyNameRelations(true);
    copySpeciesInteractions(true);
    // implicit relations last, so we can check if we have duplicates
    super.copyRelations();
  }

  @Override
  public void close() {
    commitAndCloseSessions();
    LOG.info("{}: Total processed={}, thrown={}, ignored={}, created={}, updated={}, vernaculars={}, extensions={}", sector, counter, thrown, ignored, created, updated, vernaculars, extensions);
  }

  public int getUpdated() {
    return updated;
  }

  /**
   * Remember the ids of existing usages an update changes, so their search documents can be rebuilt.
   * Off by default: a release merge updates millions of usages and indexes the entire release afterwards anyway.
   */
  void trackUpdatedUsages() {
    updatedUsageIds = new HashSet<>();
  }

  /**
   * Besides copying the unavailable bare names of the source, a merge is blocked by the ones the target holds.
   * An extended release shares them through its merge config, a project sync loads them from the project.
   */
  @Override
  void useUnavailableBareNames() {
    super.useUnavailableBareNames();
    unavailable = cfg != null ? cfg.unavailableNames() : UnavailableNames.load(factory, targetDatasetKey);
  }

  /**
   * Lets the name type filter of the sector decide about ranked OTHER names. Only to be called if the sector lists the
   * name types itself: a sync copies the settings its profiles resolve onto the sector, so a non empty list alone
   * does not tell a reviewed exception for this sector from a project wide default.
   */
  void nameTypesBySector() {
    nameTypesBySector = true;
  }

  /**
   * @return ids of existing usages changed by an update, empty unless trackUpdatedUsages() was called
   */
  Set<String> getUpdatedUsageIds() {
    return updatedUsageIds == null ? Set.of() : updatedUsageIds;
  }

  private void trackUpdated(String usageId) {
    if (updatedUsageIds != null) {
      updatedUsageIds.add(usageId);
    }
  }
}
