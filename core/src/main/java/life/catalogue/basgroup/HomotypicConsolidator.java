package life.catalogue.basgroup;

import life.catalogue.api.model.*;
import life.catalogue.api.vocab.Issue;
import life.catalogue.api.vocab.NomRelType;
import life.catalogue.api.vocab.NomStatus;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.api.vocab.Users;
import life.catalogue.common.collection.CollectionUtils;
import life.catalogue.common.collection.CountMap;
import life.catalogue.common.lang.Exceptions;
import life.catalogue.common.lang.InterruptedRuntimeException;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.common.tax.SciNameNormalizer;
import life.catalogue.common.util.LoggingUtils;
import life.catalogue.concurrent.ExecutorUtils;
import life.catalogue.concurrent.NamedThreadFactory;
import life.catalogue.dao.DaoUtils;
import life.catalogue.dao.IssueAdder;
import life.catalogue.db.PgUtils;
import life.catalogue.db.TaxonProcessable;
import life.catalogue.db.mapper.NameRelationMapper;
import life.catalogue.db.mapper.NameUsageMapper;
import life.catalogue.db.mapper.SynonymMapper;
import life.catalogue.db.mapper.TaxonMapper;
import life.catalogue.matching.authorship.AuthorComparator;
import life.catalogue.matching.similarity.ModifiedDamerauLevenshtein;
import life.catalogue.matching.similarity.ScientificNameSimilarity;
import life.catalogue.matching.similarity.StringSimilarity;

import life.catalogue.parser.NomCodeParser;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import org.apache.ibatis.exceptions.PersistenceException;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;

public class HomotypicConsolidator {
  private static final Logger LOG = LoggerFactory.getLogger(HomotypicConsolidator.class);
  private static final List<TaxonomicStatus> STATUS_ORDER = List.of(TaxonomicStatus.ACCEPTED, TaxonomicStatus.PROVISIONALLY_ACCEPTED, TaxonomicStatus.SYNONYM, TaxonomicStatus.AMBIGUOUS_SYNONYM);
  private static final Comparator<LinneanNameUsage> PREFERRED_STATUS_ORDER = Comparator.comparing(u -> STATUS_ORDER.indexOf(u.getStatus()));
  private static final Comparator<LinneanNameUsage> PREFERRED_STATUS_RANK_ORDER = PREFERRED_STATUS_ORDER.thenComparing(LinneanNameUsage::getRank);
  // evidence against a name being the original one of its group, see DataRelations
  private static final int PENALTY_NOT_ORIGINAL = 4;
  private static final int PENALTY_UNAVAILABLE = 2;

  private final SqlSessionFactory factory;
  private final int datasetKey;
  private final List<SimpleName> taxa;
  private boolean consolidateMisspellings = false;
  private Map<String, Set<String>> basionymExclusions = new HashMap<>();
  private final AuthorComparator authorComparator;
  private final BasionymSorter<LinneanNameUsage> basSorter;
  private final ToIntFunction<LinneanNameUsage> priorityFunc;
  // issues by usage id, collected by the parallel tasks and written once they are done
  private final Map<String, Set<Issue>> issues = new ConcurrentHashMap<>();

  /**
   * @return true if the relation came with the data, not from an earlier grouping
   */
  private static boolean isData(NameRelation nr) {
    return !Objects.equals(nr.getCreatedBy(), Users.HOMOTYPIC_GROUPER);
  }

  /**
   * @return true if the relation says both names are homotypic and it came with the data, not from an earlier grouping
   */
  private static boolean isHomotypicEvidence(NameRelation nr) {
    return nr.getType().isHomotypic() && isData(nr);
  }

  /**
   * The name relations the data holds for a single name.
   *
   * @param homotypic ids of names directly related by a homotypic relation
   * @param homonyms ids of names directly related as later homonyms, i.e. never homotypic
   * @param hasBasionym true if the data gives the name a basionym, i.e. it is no original name
   * @param misspelled true if the data corrects the spelling of the name, i.e. it is the variant spelling
   */
  private record DataRelations(Set<String> homotypic, Set<String> homonyms, boolean hasBasionym, boolean misspelled) {
    boolean notOriginal() {
      return hasBasionym || misspelled;
    }
  }

  /**
   * @return a consolidator that will group an entire dataset family by family, and a subfamily, tribe or genus
   *   placed outside any family on its own, see {@link NameUsageMapper#consolidationGroups}
   */
  public static HomotypicConsolidator entireDataset(SqlSessionFactory factory, int datasetKey) {
    SectorPriority prio = new SectorPriority(datasetKey, factory);
    return HomotypicConsolidator.entireDataset(factory, datasetKey, prio::priority);
  }

  public static HomotypicConsolidator entireDataset(SqlSessionFactory factory, int datasetKey, ToIntFunction<LinneanNameUsage> priorityFunc) {
    return new HomotypicConsolidator(factory, datasetKey, groups(factory, datasetKey, null), priorityFunc);
  }

  /**
   * @param taxonID the accepted taxon to start from, null for the entire dataset
   * @return the families and the highest taxa down to genus placed outside any family, each one a consolidation group
   */
  static List<SimpleName> groups(SqlSessionFactory factory, int datasetKey, @Nullable String taxonID) {
    final List<SimpleName> groups;
    try (SqlSession session = factory.openSession(true)) {
      groups = session.getMapper(NameUsageMapper.class).consolidationGroups(datasetKey, taxonID);
    }
    var ranks = groups.stream().collect(Collectors.groupingBy(SimpleName::getRank, TreeMap::new, Collectors.counting()));
    LOG.info("Found {} groups to consolidate in dataset {}{}: {}",
      groups.size(), datasetKey, taxonID == null ? "" : " below " + taxonID, ranks);
    return groups;
  }

  /**
   * @return a consolidator that will group names within each of the given taxa separately.
   */
  public static HomotypicConsolidator forTaxa(SqlSessionFactory factory, int datasetKey, List<SimpleName> taxa) {
    SectorPriority prio = new SectorPriority(datasetKey, factory);
    return HomotypicConsolidator.forTaxa(factory, datasetKey, taxa, prio::priority);
  }

  public static HomotypicConsolidator forTaxa(SqlSessionFactory factory, int datasetKey, List<SimpleName> taxa, ToIntFunction<LinneanNameUsage> priorityFunc) {
    return new HomotypicConsolidator(factory, datasetKey, taxa, priorityFunc);
  }

  private HomotypicConsolidator(SqlSessionFactory factory, int datasetKey, List<SimpleName> taxa, ToIntFunction<LinneanNameUsage> priorityFunc) {
    DaoUtils.requireProjectOrRelease(datasetKey);
    this.factory = factory;
    this.datasetKey = datasetKey;
    this.priorityFunc = priorityFunc;
    this.taxa = taxa;
    authorComparator = new AuthorComparator(AuthorshipNormalizer.INSTANCE);
    basSorter = new BasionymSorter<>(authorComparator, priorityFunc);
  }

  public void setBasionymExclusions(Map<String, Set<String>> basionymExclusions) {
    this.basionymExclusions = basionymExclusions;
  }

  public void consolidate() {
    consolidate(4, null);
  }
  public void consolidate(int threads, @Nullable UUID jobKey) {
    LOG.info("Discover homotypic relations in {} distinct higher groups from dataset {}, using {} threads", taxa.size(), datasetKey, threads);
    var exec = Executors.newFixedThreadPool(threads, new NamedThreadFactory("ht-consolidator-worker"));
    for (var tax : taxa) {
      var task = new ConsolidatorTask(tax, consolidateMisspellings, jobKey);
      exec.submit(task);
    }
    ExecutorUtils.shutdown(exec);
    // a cancel interrupts the thread waiting for the workers, which are stopped then. Do not go on with what they got done
    Exceptions.runtimeInterruptIfCancelled("Homotypic consolidation of dataset " + datasetKey + " was cancelled");
    // an IssueAdder must not be used in parallel, it generates verbatim source ids
    LOG.info("Add issues to {} usages in dataset {}", issues.size(), datasetKey);
    try (SqlSession session = factory.openSession(true)) {
      var issueAdder = new IssueAdder(datasetKey, session);
      issues.forEach(issueAdder::addIssues);
    }
    issues.clear();
  }

  private void addIssue(String usageID, Issue issue) {
    issues.computeIfAbsent(usageID, k -> ConcurrentHashMap.newKeySet()).add(issue);
  }

  /**
   * Turns on consolidation of misspellings per family
   */
  public void consolidateMisspellings() {
    consolidateMisspellings=true;
  }

  /**
   * Goes through all usages of a given parent taxon and tries to discover basionyms by comparing the specific or infraspecific epithet and the authorships.
   * As we often see missing brackets from author names we must code defensively and allow several original names in the data for a single epithet.
   * <p>
   * Each homotypic group is then consolidated so that only one accepted name remains.
   */
  private class ConsolidatorTask implements Runnable {
    private final ModifiedDamerauLevenshtein mdl = new ModifiedDamerauLevenshtein();
    private SqlSession session; // each task has its own, a session must not be shared between threads
    private final SimpleName tax;
    private final DSID<String> dsid;
    private final boolean consolidateMisspellings;
    private int synCounter;
    private Map<String, LinneanNameUsage> usages; // lookup by id for each taxon group being consolidated
    private final Map<String, DataRelations> dataRelations = new HashMap<>(); // name id -> its relations from the data
    private final UUID parentJobKey;

    /**
     *
     * @param tax
     * @param consolidateMisspellings
     * @param jobKey sets the MDC logging properties to the parent job key. Required for debugging multi-threaded jobs..
     */
    private ConsolidatorTask(SimpleName tax, boolean consolidateMisspellings, @Nullable  UUID jobKey) {
      this.tax = tax;
      this.dsid = DSID.root(datasetKey);
      this.consolidateMisspellings = consolidateMisspellings;
      parentJobKey = jobKey;
    }

    private boolean isSameName(ConsolidationName n1, ConsolidationName n2) {
      return HomotypicRules.isSameName(n1, n2, mdl);
    }

    @Override
    public void run() {
      if (parentJobKey != null) {
        LoggingUtils.setJobMDC(parentJobKey, getClass());
      }
      try (SqlSession session = factory.openSession(true)) {
        this.session = session;
        homotypicConsolidation();
        if (consolidateMisspellings) {
          misspellingConsolidation();
        }
      } catch (InterruptedRuntimeException e) {
        LOG.warn("Homotypic consolidation of {} was cancelled", tax);
      } catch (RuntimeException e) {
        // the executor would swallow it silently and leave the rest of the group unconsolidated
        LOG.error("Homotypic consolidation of {} failed", tax, e);
      } finally {
        // both passes track their changes in the usage map, so it only goes once they are done
        usages = null;
        dataRelations.clear();
        session = null;
        LoggingUtils.removeJobMDC();
      }
    }

    private void homotypicConsolidation() {
      synCounter = 0;
      int newBasionyms = 0;
      int newBasionymRelations = 0;
      int newHomotypicRelations = 0;
      int newSpellingRelations = 0;
      int newBasedOnRelations = 0;
      LOG.info("Detect homotypic relations within {}", tax);
      final Map<String, List<LinneanNameUsage>> epithets = Maps.newHashMap();
      // infraspecific autonyms, consolidated with the homotypic group of their species once all groups are done
      final List<LinneanNameUsage> autonyms = new ArrayList<>();
      final Set<String> ignore = basionymExclusions.get(tax.getName());
      // key all names by their normalised, terminal epithet
      NameUsageMapper num = session.getMapper(NameUsageMapper.class);
      TreeTraversalParameter traversal = TreeTraversalParameter.dataset(datasetKey, tax.getId());
      traversal.setSynonyms(true);
      PgUtils.consume(() -> num.processTreeLinneanUsage(traversal, false, false), nu -> {
        final String epithet = SciNameNormalizer.normalizeEpithet(nu.getTerminalEpithet());
        if (nu.getType() == NameType.OTHER || nu.getType() == NameType.IDENTIFIER || nu.getRank().isSupraspecific() || epithet == null || epithet.isEmpty()) {
          // ignore supraspecific names, unparsed OTUs and identifiers (e.g. BOLD BINs are NameType.IDENTIFIER in
          // name-parser v5, OTU merged into OTHER in v4) and anything else without a usable terminal epithet.
          // The grouping below is keyed by the terminal epithet, so an empty key would otherwise crash EpithetIndex.
        } else if (nu.isAutonym()) {
          // autonyms carry no authorship of their own and stay out of the basionym grouping.
          // They share the type of their species though, see consolidateAutonyms
          if (nu.getRank().isInfraspecific() && nu.getGenus() != null) {
            autonyms.add(nu);
          }
        } else if (ignore != null && ignore.contains(nu.getTerminalEpithet())) {
          LOG.info("Ignore epithet {} in {} because of configs", nu.getTerminalEpithet(), tax);
        } else {
          if (!epithets.containsKey(epithet)) {
            epithets.put(epithet, Lists.newArrayList(nu));
          } else {
            epithets.get(epithet).add(nu);
          }
        }
      });
      session.commit();
      LOG.debug("{} distinct epithets found in {}", epithets.size(), tax);

      // keep identity map of all usages, autonyms included as they move along with their species
      usages = new HashMap<>();
      for (var lnus : epithets.values()) {
        for (var lnu : lnus) {
          usages.put(lnu.getId(), lnu);
        }
      }
      for (var lnu : autonyms) {
        usages.put(lnu.getId(), lnu);
      }

      detectOrthVars(epithets);

      // the groups with their most trusted usage, kept for the autonyms
      final List<ResolvedGroup> resolved = new ArrayList<>();
      // now compare authorships for each epithet group
      for (var epithetGroup : epithets.entrySet()) {
        Exceptions.runtimeInterruptIfCancelled();
        var groups = basSorter.groupBasionyms(tax.getCode(), epithetGroup.getKey(), epithetGroup.getValue(), a -> a, this::linked, evidence);
        if (!autonyms.isEmpty()) {
          trackGenera(epithetGroup.getKey(), groups);
        }
        // go through groups and persistent basionym relations where needed
        for (var group : groups) {
          // we only need to work on groups with at least 2 names
          if (group.size() > 1) {
            LOG.info("Consolidate homotypic group {} {} with {} names in {}. Basionym={} and BasedOn={}", group.getEpithet(), group.getAuthorship(), group.size(), tax, group.getBasionym(), group.getBasedOn());
            final LinneanNameUsage primary = findPrimaryUsage(group, session);
            if (primary == null) {
              // we did not find a usage to trust, maybe a bad grouping. Skip without any relations, but mark accepted names with issues
              for (var u : group.getAll()) {
                if (u.getStatus().isTaxon()) {
                  addIssue(u.getId(), Issue.HOMOTYPIC_CONSOLIDATION_UNRESOLVED);
                }
              }
              continue;
            }
            if (!autonyms.isEmpty()) {
              resolved.add(new ResolvedGroup(epithetGroup.getKey(), group, primary));
            }
            NameRelationMapper nrm = session.getMapper(NameRelationMapper.class);
            // create relations for basionym & variations + recombinations
            if (group.hasRecombinations() || group.hasBasionymVariations()) {
              // if we have a basionym creating relations is straight forward
              if (group.hasBasionym()) {
                LinneanNameUsage basionym = group.getBasionym();
                for (var u : group.getRecombinations()) {
                  if (createRelationIfNotExisting(u, basionym, NomRelType.BASIONYM, nrm)) {
                    newBasionymRelations++;
                  }
                }
                for (var u : group.getBasionymVariations()) {
                  var type = relateVariation(basionym, u, nrm);
                  if (type == NomRelType.SPELLING_CORRECTION) {
                    newSpellingRelations++;
                  } else if (type != null) {
                    newHomotypicRelations++;
                  }
                }
              } else {
                // if no basionym exists it cannot have basionym variations, hence just pick the first recombination which must exist
                var iter = group.getRecombinations().listIterator();
                var hom = iter.next();
                while (iter.hasNext()) {
                  var u = iter.next();
                  if (!HomotypicRules.isDuplicate(u, hom) && createRelationIfNotExisting(u, hom, NomRelType.HOMOTYPIC, nrm)) {
                    newHomotypicRelations++;
                  }
                }
              }
              // basedOn & variations + basedOnNameIDs
              if (group.hasBasedOn()) {
                LinneanNameUsage basedOn = group.getBasedOn();
                // create main based on relation to the primary name
                if (createRelationIfNotExisting(group.getPrimary(), basedOn, NomRelType.BASED_ON, nrm)) {
                  newBasedOnRelations++;
                }
                for (var u : group.getBasedOnVariations()) {
                  var type = relateVariation(basedOn, u, nrm);
                  if (type == NomRelType.SPELLING_CORRECTION) {
                    newSpellingRelations++;
                  } else if (type != null) {
                    newHomotypicRelations++;
                  }
                }
              }
              session.commit();
            }
            // finally make sure we only have one accepted name!
            consolidate(group, primary);
          } else {
            LOG.debug("Skip single name group {}", group);
            if (!autonyms.isEmpty() && !group.isEmpty()) {
              resolved.add(new ResolvedGroup(epithetGroup.getKey(), group, group.getAll().get(0)));
            }
          }
        }
        session.commit();
      }

      // autonyms last: consolidating the species above moves the autonyms of new synonyms to their accepted species
      final int autonymSynonyms = consolidateAutonyms(resolved, autonyms);
      generaByEpithet.clear();

      session.commit();
      LOG.info("Discovered {} new basionym, {} homotypic, {} based on and {} spelling relations. Created {} basionym placeholders and converted {} taxa into synonyms in {}, {} of them autonyms",
        newBasionymRelations, newHomotypicRelations, newBasedOnRelations, newSpellingRelations, newBasionyms, synCounter, tax, autonymSynonyms);
    }

    /**
     * A homotypic group with the usage of it that was trusted most.
     * @param epithet the normalised terminal epithet the group was built for
     */
    private record ResolvedGroup(String epithet, HomotypicGroup<LinneanNameUsage> group, LinneanNameUsage primary) {}

    // normalised epithet -> genus -> number of homotypic groups of that epithet with a species in that genus
    private final Map<String, CountMap<String>> generaByEpithet = new HashMap<>();

    private void trackGenera(String epithet, Collection<HomotypicGroup<LinneanNameUsage>> groups) {
      var counts = generaByEpithet.computeIfAbsent(epithet, k -> new CountMap<>());
      for (var group : groups) {
        for (String genus : speciesGenera(group)) {
          counts.inc(genus);
        }
      }
    }

    /**
     * @return the genera of all species of the group
     */
    private static Set<String> speciesGenera(HomotypicGroup<LinneanNameUsage> group) {
      return group.getAll().stream()
        .filter(u -> u.getRank() == Rank.SPECIES && u.getGenus() != null)
        .map(LinneanNameUsage::getGenus)
        .collect(Collectors.toSet());
    }

    /**
     * An autonym shares the type of its species, so two autonyms of one rank are homotypic whenever their species are,
     * the same species epithet in different genera above all: Lamiastrum galeobdolon subsp. galeobdolon and Lamium galeobdolon
     * subsp. galeobdolon. The grouping cannot see that from the autonyms, they have no authorship, but it has grouped their species.
     * <p>
     * A merge or the consolidation of species above attaches the accepted autonym of a species to the accepted name the species
     * became a synonym of, next to that name's own autonym (data#1895). For every resolved group whose accepted name is an
     * accepted species, which must belong to the group itself, the accepted autonyms placed under it that belong to a species
     * of the group are converted into synonyms of the autonym of the accepted species with the same rank.
     * Nothing happens if that autonym does not exist, or if the genus of an autonym has species in several groups of the epithet
     * and it is unclear which species it belongs to.
     * Priorities play no role, the autonym of the accepted species is the right one whatever source it came from.
     *
     * @return number of autonyms converted into synonyms
     */
    private int consolidateAutonyms(List<ResolvedGroup> resolved, List<LinneanNameUsage> autonyms) {
      if (resolved.isEmpty() || autonyms.isEmpty()) {
        return 0;
      }
      // the accepted autonyms by their current parent
      Map<String, List<LinneanNameUsage>> byParent = new HashMap<>();
      for (var a : autonyms) {
        if (a.getStatus().isTaxon()) {
          byParent.computeIfAbsent(a.getParentId(), k -> new ArrayList<>()).add(a);
        }
      }
      int counter = 0;
      for (var rg : resolved) {
        final var primary = rg.primary();
        final var accId = primary.getStatus().isSynonym() ? primary.getParentId() : primary.getId();
        var children = byParent.get(accId);
        if (children == null || children.size() < 2) continue;
        // the accepted name must be part of the group, or the group says nothing about its type
        final var acc = CollectionUtils.first(rg.group().getAll(), u -> u.getId().equals(accId));
        if (acc == null || acc.getStatus() != TaxonomicStatus.ACCEPTED || acc.getRank() != Rank.SPECIES || acc.getGenus() == null) continue;

        final Set<String> genera = speciesGenera(rg.group());
        final var genusCounts = generaByEpithet.get(rg.epithet());
        for (var rank : children.stream().map(LinneanNameUsage::getRank).collect(Collectors.toSet())) {
          var sameRank = children.stream()
            .filter(a -> a.getRank() == rank && a.getStatus().isTaxon())
            .toList();
          var targets = sameRank.stream()
            .filter(a -> acc.getGenus().equals(a.getGenus()) && Objects.equals(acc.getSpecificEpithet(), a.getSpecificEpithet()))
            .toList();
          if (targets.size() != 1) continue;
          final var target = targets.get(0);
          for (var a : sameRank) {
            if (a == target) continue;
            // the autonym of a species of this group: the same epithet in a genus of the group, and of no other group
            if (!rg.epithet().equals(SciNameNormalizer.normalizeEpithet(a.getSpecificEpithet()))
                || !genera.contains(a.getGenus())
                || genusCounts == null || genusCounts.getOrDefault(a.getGenus(), 0) != 1) {
              LOG.debug("Keep autonym {} next to {}, its species is not known to be homotypic", a.getLabel(), target.getLabel());
              continue;
            }
            LOG.info("Convert autonym {} into a synonym of the homotypic autonym {}", a.getLabel(), target.getLabel());
            convertToSynonym(a, target, Issue.HOMOTYPIC_CONSOLIDATION, session);
            if (a.getStatus().isSynonym()) {
              counter++;
              deleteIfDuplicate(a, target, session.getMapper(NameUsageMapper.class));
            }
          }
        }
        session.commit();
      }
      return counter;
    }

    /**
     * @return true if the data itself says both usages are homotypic: one is the synonym of the other,
     * both are synonyms of the same accepted name or their names are related by a homotypic name relation
     * not created by the grouper itself.
     */
    private boolean linked(LinneanNameUsage u1, LinneanNameUsage u2) {
      if (u1.getStatus().isSynonym() && u2.getId().equals(u1.getParentId())
        || u2.getStatus().isSynonym() && u1.getId().equals(u2.getParentId())
        || u1.getStatus().isSynonym() && u2.getStatus().isSynonym() && Objects.equals(u1.getParentId(), u2.getParentId())
      ) {
        return true;
      }
      return dataRelations(u1.getNameId()).homotypic().contains(u2.getNameId());
    }

    /**
     * @return true if the data relates both names as homotypic already, directly or through a single other name,
     *   e.g. two misspellings of the same name. Another relation between them would add nothing.
     */
    private boolean linkedByData(LinneanNameUsage u1, LinneanNameUsage u2) {
      var rel1 = dataRelations(u1.getNameId()).homotypic();
      if (rel1.contains(u2.getNameId())) {
        return true;
      }
      var rel2 = dataRelations(u2.getNameId()).homotypic();
      return !Collections.disjoint(rel1, rel2);
    }

    private DataRelations dataRelations(String nameId) {
      return dataRelations.computeIfAbsent(nameId, id -> {
        var nrm = session.getMapper(NameRelationMapper.class);
        var key = DSID.of(datasetKey, id);
        Set<String> ids = new HashSet<>();
        Set<String> homonyms = new HashSet<>();
        boolean hasBasionym = false;
        boolean misspelled = false;
        for (var nr : nrm.listByName(key)) {
          if (isHomotypicEvidence(nr)) {
            ids.add(nr.getRelatedNameId());
            hasBasionym = hasBasionym || nr.getType() == NomRelType.BASIONYM;
          } else if (nr.getType() == NomRelType.LATER_HOMONYM) {
            homonyms.add(nr.getRelatedNameId());
          }
        }
        for (var nr : nrm.listByRelatedName(key)) {
          if (isHomotypicEvidence(nr)) {
            ids.add(nr.getNameId());
            // the spelling correction points from the correct spelling to the variant
            misspelled = misspelled || nr.getType() == NomRelType.SPELLING_CORRECTION;
          } else if (nr.getType() == NomRelType.LATER_HOMONYM) {
            homonyms.add(nr.getNameId());
          }
        }
        return new DataRelations(ids, homonyms, hasBasionym, misspelled);
      });
    }

    /**
     * What the data says against a usage being the original name of its group:
     * a source that gives a name a basionym of its own or corrects its spelling says it is no original name,
     * and an unavailable name is unlikely to be one.
     * A name with the status of an orthographic variant is never the original as long as another name is.
     * The taxonomic status is no evidence: an accepted name missing its brackets looks like an original name,
     * while the true original often lives on as its synonym.
     */
    private final HomotypicGroup.Evidence<LinneanNameUsage> evidence = new HomotypicGroup.Evidence<>() {
      @Override
      public boolean isVariant(LinneanNameUsage u) {
        return u.getNomStatus() == NomStatus.ORTHOGRAPHIC_VARIANT;
      }

      @Override
      public int penalty(LinneanNameUsage u) {
        int penalty = 0;
        if (dataRelations(u.getNameId()).notOriginal()) {
          penalty += PENALTY_NOT_ORIGINAL;
        }
        if (u.getNomStatus() != null && !u.getNomStatus().isAvailable()) {
          penalty += PENALTY_UNAVAILABLE;
        }
        return penalty;
      }
    };

    /**
     * Compares every accepted bi- and trinomial of the group with all others a single edit apart, found with a
     * {@link OneEditIndex} on the names without subgenus, see {@link HomotypicRules#isSameName}.
     * It used to compare each name with its 10 alphabetical predecessors only, which missed misspellings in the
     * first letters, in big genera and in names with a subgenus, which sorts them apart.
     * See https://github.com/CatalogueOfLife/backend/issues/1492
     */
    private void misspellingConsolidation() {
      synCounter = 0;
      LOG.info("Detect misspellings within {}", tax);
      final List<ConsolidationName> names = new ArrayList<>();
      final OneEditIndex index = new OneEditIndex();
      NameUsageMapper num = session.getMapper(NameUsageMapper.class);
      PgUtils.consume(() -> num.processTreeConsolidationName(DSID.of(datasetKey, tax.getId())), sn -> {
        Exceptions.runtimeInterruptIfCancelled();
        // ICTV names parse as scientific names without authorship, and valid ones are often a single edit apart,
        // e.g. Batravirus ranidallo1 and ranidallo2. Keep them out of the index too, so no other name can absorb them.
        if (sn.getCode() == NomCode.VIRUS) {
          return;
        }
        // only bi- and trinomials: uninomials one letter apart are far too often distinct genera or families,
        // and a genus would take its whole subtree along. See https://github.com/CatalogueOfLife/backend/issues/1363
        if (sn.getRank() == null || !sn.getRank().isSpeciesOrBelow() || sn.getName() == null) {
          return;
        }
        // names come in alphabetical order and each one is compared with the names before it, so every pair once
        final int idx = names.size();
        names.add(sn);
        var candidates = index.addAndFind(idx, HomotypicRules.withoutSubgenus(sn.getName()));
        if (!candidates.isEmpty() && NomCodeParser.isCodeCompliant(sn.getType())) {
          List<ConsolidationName> earlier = new ArrayList<>(candidates.size());
          candidates.forEach(i -> earlier.add(names.get(i)));
          consolidateMisspelling(sn, earlier);
        }
      });
      session.commit();
      LOG.info("Discovered {} misspellings in {}", synCounter, tax);
    }

    private void consolidateMisspelling(ConsolidationName n1, List<ConsolidationName> candidates) {
      for (var n2 : candidates) {
        if (!n2.isConsolidated() && isSameName(n1, n2)) {
          // synonymise to highest prio
          var p1 = prio(n1);
          var p2 = prio(n2);
          ConsolidationName acc = null;
          ConsolidationName syn = null;
          if (p1 == p2 && p1<0){
            // from a global source or management hierarchy - keep!
            LOG.info("Likely misspelled name from a global source! {} vs {}", n1, n2);
          } else if (p1 < p2) {
            acc = n1;
            syn = n2;
          } else {
            acc = n2;
            syn = n1;
          }
          if (acc != null) {
            // moves the descendants of the misspelled name too, they must not stay below a synonym
            convertToSynonym(load(session, syn.getId()), load(session, acc.getId()), Issue.MISSPELLING_CONSOLIDATION, session);
            syn.setConsolidatedId(acc.getId());
            if (synCounter % 1000 == 0) {
              session.commit();
            }
            if (syn == n1) {
              // a synonym now, it must not be moved again to another candidate
              break;
            }
          }
        }
      }
    }


    private int prio(ConsolidationName n) {
      var lnu = new LinneanNameUsage();
      lnu.setId(n.getId());
      lnu.setSectorKey(n.getSectorKey());
      lnu.setRank(n.getRank());
      return priorityFunc.applyAsInt(lnu);
    }

    private class EpithetIndex {
      final char initial;
      final int length;

      private EpithetIndex(String epithet) {
        this.initial = epithet.charAt(0);
        this.length = epithet.length();
      }

      public EpithetIndex(EpithetIndex other, int lengthDiff) {
        this.initial = other.initial;
        this.length = other.length + lengthDiff;
      }

      @Override
      public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof EpithetIndex)) return false;
        EpithetIndex that = (EpithetIndex) o;
        return initial == that.initial && length == that.length;
      }

      @Override
      public int hashCode() {
        return Objects.hash(initial, length);
      }
    }
    private void detectOrthVars(Map<String, List<LinneanNameUsage>> epithets) {
      // group all epithets by their first char and length so we can filter out unlikely matches to speed up clustering
      Map<EpithetIndex, List<String>> index = new HashMap<>();
      for (var epi : epithets.keySet()) {
        var key = new EpithetIndex(epi);
        var epis = index.computeIfAbsent(key, k -> new ArrayList<>());
        epis.add(epi);
      }
      for (var groupEntry : index.entrySet()) {
        var key = groupEntry.getKey();
        Set<String> epithetWindow = new HashSet<>(groupEntry.getValue());

        var keyMin = key.length > 1 ? new EpithetIndex(key, -1) : null;
        var keyMax = new EpithetIndex(key, 1);
        for (var k : new EpithetIndex[]{keyMin, keyMax}) {
          if (k != null && index.containsKey(k)) {
            epithetWindow.addAll(index.get(k));
          }
        }
        // for each group epithets with the same first character and similar length, try to spot orthographic variations
        clusterNames(epithets, epithetWindow);
      }
    }

    private class EpiLNU {
      final String epithet;
      final LinneanNameUsage lnu;

      private EpiLNU(String epithet, LinneanNameUsage lnu) {
        this.epithet = epithet;
        this.lnu = lnu;
      }

      public String toString() {
        return lnu.getLabel();
      }
    }

    /**
     * Cluster epithets in the window to find orthographic variants.
     * Require the authorship to be strictly the same, but allow epithet itself to slightly differ.
     *
     * @param epithets
     * @param epithetWindow
     */
    private void clusterNames(Map<String, List<LinneanNameUsage>> epithets, Set<String> epithetWindow) {
      StringSimilarity sim = new ScientificNameSimilarity();
      // cluster all full names having the same author and move them into one of the epithet boxes
      var usages = new ArrayList<EpiLNU>();
      for (var epi : epithetWindow) {
        usages.addAll(epithets.get(epi).stream()
          .map(u -> new EpiLNU(epi, u))
          .collect(Collectors.toList())
        );
      }

      final double THRESHOLD = 92;
      // build upper triangular matrix with similarity between all names
      final int size = usages.size();
      var matrix = new double[size][size];
      double max = 0;
      for (int x = 0; x<size; x++) {
        EpiLNU ux = usages.get(x);
        for (int y = x+1; y<size; y++) {
          EpiLNU uy = usages.get(y);
          // only calculate full distance if authorship matches up strictly
          var authEq = authorComparator.compareStrict(ux.lnu, uy.lnu);
          var dist = authEq ? sim.getSimilarity(ux.lnu.getScientificName(), uy.lnu.getScientificName()) : 0;
          max = Math.max(max, dist);
          matrix[x][y] = dist;
        }
      }

      if (max >= THRESHOLD) {
        // we can have several variants for a name, not just a pair
        Set<String> visited = new HashSet<>();
        for (int x = 0; x<size; x++) {
          for (int y = x+1; y<size; y++) {
            if (matrix[x][y] >= THRESHOLD) {
              EpiLNU u = usages.get(x);
              if (!visited.contains(u.lnu.getId())) {
                // new cluster!
                List<EpiLNU> cluster = new ArrayList<>();
                cluster.add(u);
                cluster.add(usages.get(y));
                // check for futher matches
                for (int y2 = y+1; y2<size; y2++) {
                  if (matrix[x][y2] >= THRESHOLD) {
                    EpiLNU u2 = usages.get(y2);
                    if (!visited.contains(u2.lnu.getId())) {
                      cluster.add(u2);
                    }
                  }
                }
                consolidateOrthVars(epithets, cluster);
                // remember, so we dont report the same names again
                visited.addAll(cluster.stream().map(e -> e.lnu.getId()).collect(Collectors.toSet()));
              }
            }
          }
        }
      }
    }

    private void consolidateOrthVars(Map<String, List<LinneanNameUsage>> epithets, List<EpiLNU> names) {
      EpiLNU primary = names.remove(0);
      var list = epithets.get(primary.epithet);
      for (var n : names) {
        if (!n.epithet.equals(primary.epithet)) {
          var iter = epithets.get(n.epithet).listIterator();
          while (iter.hasNext()) {
            var en = iter.next();
            if (n.lnu.getId().equals(en.getId())) {
              LOG.info("Found orthographic variant of {}: {}", primary.lnu, en);
              list.add(n.lnu);
              iter.remove();
            }
          }
        }
      }
    }

    /**
     * Creates a relation unless one of that type exists or the data links both names already,
     * which would only add a second, possibly contradicting claim about the same homotypic group.
     * Names the data relates as later homonyms are never homotypic and get no relation either.
     * A name has one basionym at most, so a name with a basionym already, from the data or an earlier grouping,
     * gets no other: https://github.com/CatalogueOfLife/backend/issues/1401
     *
     * @return true if a relation was created
     */
    private boolean createRelationIfNotExisting(LinneanNameUsage from, LinneanNameUsage to, NomRelType relType, NameRelationMapper mapper) {
      if (linkedByData(from, to)) {
        LOG.debug("Data links {} and {} already, skip {} relation", from.getLabel(), to.getLabel(), relType);
        return false;
      }
      if (relType == NomRelType.BASIONYM && hasOtherBasionym(from, to, mapper)) {
        LOG.debug("{} has another basionym already, skip basionym {}", from.getLabel(), to.getLabel());
        return false;
      }
      if (dataRelations(from.getNameId()).homonyms().contains(to.getNameId())) {
        LOG.debug("Data relates {} and {} as homonyms, skip {} relation", from.getLabel(), to.getLabel(), relType);
        return false;
      }
      if (!mapper.exists(datasetKey, from.getNameId(), to.getNameId(), relType)) {
        var nr = new NameRelation();
        nr.setDatasetKey(datasetKey);
        nr.setType(relType);
        nr.setNameId(from.getNameId());
        nr.setRelatedNameId(to.getNameId());
        nr.setCreatedBy(Users.HOMOTYPIC_GROUPER);
        nr.setModifiedBy(Users.HOMOTYPIC_GROUPER);
        mapper.create(nr);
        return true;
      }
      return false;
    }

    private boolean hasOtherBasionym(LinneanNameUsage from, LinneanNameUsage to, NameRelationMapper mapper) {
      for (var nr : mapper.listByName(DSID.of(datasetKey, from.getNameId()))) {
        if (nr.getType() == NomRelType.BASIONYM && !nr.getRelatedNameId().equals(to.getNameId())
          && !nr.getRelatedNameId().equals(from.getNameId())) {
          return true;
        }
      }
      return false;
    }

    /**
     * Relates another original name of a group to its basionym or based on name, the most trusted of them.
     * An orthographic variant, the genus misspelled included, becomes a spelling correction,
     * pointing from the most trusted spelling to the variant.
     * Any other variation, the same name at another rank missing its brackets or a name of another genus,
     * is only said to be homotypic. Duplicates, i.e. the same name and rank with an authorship the grouping already
     * found equal but maybe cited differently or with and without a subgenus, are one and the same name and get no
     * relation at all.
     *
     * @return the type of the relation created or null if none was
     */
    @Nullable
    private NomRelType relateVariation(LinneanNameUsage original, LinneanNameUsage variation, NameRelationMapper mapper) {
      if (Objects.equals(variation.getNameId(), original.getNameId()) || HomotypicRules.isDuplicate(original, variation)) {
        return null;
      }
      if (HomotypicRules.isOrthographicVariant(original, variation)) {
        return createRelationIfNotExisting(original, variation, NomRelType.SPELLING_CORRECTION, mapper) ? NomRelType.SPELLING_CORRECTION : null;
      }
      return createRelationIfNotExisting(variation, original, NomRelType.HOMOTYPIC, mapper) ? NomRelType.HOMOTYPIC : null;
    }

    /**
     * Make sure we only have at most one accepted name for each homotypical basionym group!
     * An entire group can consist of synonyms without a problem and can also refer to different accepted names, e.g. with pro parte synonyms.
     * If a previously accepted name needs to be turned into a synonym it will be made an ambiguous synonym
     * if there are multiple accepted names existing for all synonyms, otherwise a regular synonym.
     * <p>
     * As we merge names from different taxonomies it is possible there are multiple accepted names (maybe via a synonym relation) in such a group.
     * We always stick to the first combination with the highest priority and make all others
     * a) synonyms of this if it is accepted
     * b) synonyms of the primary's accepted name if it was a synonym itself.
     * <p>
     * If there are several usages with the same priority select one according to these rules:
     * 1) prefer accepted over synonym, e.g. s.str vs s.l.
     * 2) if multiple synonyms (senso lato) with different accepted names exist, pick the synonym with the homotypic accepted name that has the same epithet.
     * <p>
     * In case we have duplicates of the basionym treat them just as recombinations that need to be consolidated and synonymised to the primary accepted name.
     *
     * @param group homotypic group to consolidate
     * @param primary the most trusted usage of the group, see {@link #findPrimaryUsage(HomotypicGroup, SqlSession)}
     */
    private void consolidate(HomotypicGroup<LinneanNameUsage> group, LinneanNameUsage primary) {
      if (group.size() > 1) {
        // get the accepted usage in case of synonyms - caution, this can now be an autonym that is happy to live with its accepted species
        final var primaryAcc = primary.getStatus().isSynonym() ? load(session, primary.getParentId()) : primary;
        // use the highest priority from either primary or the accepted usage of it if its different
        final int primaryPrio = Math.min(priorityFunc.applyAsInt(primary), priorityFunc.applyAsInt(primaryAcc));
        TaxonMapper tm = session.getMapper(TaxonMapper.class);
        var num = session.getMapper(NameUsageMapper.class);

        if (LOG.isDebugEnabled()) {
          LOG.debug("Consolidating homotypic group with {} primary usage {}: {}", primary.getStatus(), primary.getLabel(), names(group.getAll()));
        }
        Set<String> parents = Set.copyOf(tm.classificationIds(dsid.id(primaryAcc.getId())));
        for (LinneanNameUsage u : group.getAll()) {
          // if the most trusted usage is a synonym, its accepted name can be a member of the group too, e.g. as the basionym
          // comes from a more trusted sector. It is the name all others are moved to, whatever its own priority
          if (u.getId().equals(primary.getId()) || u.getId().equals(primaryAcc.getId())) continue;
          if (parents.contains(u.getId())) { // this should catch autonym cases with an accepted species above
            LOG.debug("Exclude parent {} from homotypic consolidation of {}", u.getLabel(), primary.getLabel());

          } else {
            final int prio = priorityFunc.applyAsInt(u);
            if (prio > primaryPrio) {
              convertToSynonym(u, primaryAcc, Issue.HOMOTYPIC_CONSOLIDATION, session);
              deleteIfDuplicate(u, primaryAcc, num);
            } else if (prio == primaryPrio) {
              LOG.debug("Same priority, keep usage: {}", u);
            } else {
              LOG.warn("Unexpected priorities. Keep usage: {}", u);
              addIssue(u.getId(), Issue.HOMOTYPIC_CONSOLIDATION_UNRESOLVED);
            }
          }
        }
        session.commit();
      }
    }

    /**
     * Deletes a usage that was just turned into a synonym of the given accepted usage if it duplicates the accepted name
     * or another synonym of it. Its children were moved already, so no related records are left.
     * A usage that is no synonym of the accepted name is never deleted: convertToSynonym refuses some conversions and then
     * leaves the usage, its children and its synonyms as they were.
     */
    private void deleteIfDuplicate(LinneanNameUsage u, LinneanNameUsage accepted, NameUsageMapper num) {
      if (!u.getStatus().isSynonym() || !accepted.getId().equals(u.getParentId())) {
        LOG.debug("Keep {}, it was not converted into a synonym of {}", u, accepted);
        return;
      }
      if (u.getLabel().equalsIgnoreCase(accepted.getLabel())) {
        delete(u, session);
      } else {
        // does the accepted already have the exact same synonym?
        var syns = num.listSimpleSynonyms(dsid.id(accepted.getId()));
        if (syns.stream().anyMatch(s -> !u.getId().equals(s.getId()) && u.getLabel().equalsIgnoreCase(s.getLabel()))) {
          delete(u, session);
        }
      }
    }

    /**
     * Deletes a usage that was just turned into a synonym, together with the extensions it had as a taxon:
     * vernaculars, distributions, media etc. would otherwise be left pointing to no usage.
     * Its children were moved to the accepted already.
     */
    private void delete(LinneanNameUsage u, SqlSession session) {
      issues.remove(u.getId());
      final var key = dsid.id(u.getId());
      for (Class<? extends TaxonProcessable<?>> m : TaxonProcessable.MAPPERS) {
        if (m != SynonymMapper.class) {
          session.getMapper(m).deleteByTaxon(key);
        }
      }
      session.getMapper(NameUsageMapper.class).delete(key);
    }

    /**
     * Converts the given taxon to a synonym of the given accepted usage.
     * All included descendants, both synonyms and accepted children, are also changed to become synonyms of the accepted.
     * <p>
     * The method also updates the already loaded group instances to reflect the status & parent changes.
     *
     * @param u        taxon to convert to synonym
     * @param accepted newly accepted parent of the new synonym
     * @param issue    optional issue to flag
     */
    public void convertToSynonym(LinneanNameUsage u, LinneanNameUsage accepted, @Nullable Issue issue, SqlSession session) {
      NameUsageMapper num = session.getMapper(NameUsageMapper.class);

      if (!accepted.getStatus().isTaxon()) {
        LOG.warn("Cannot convert usage {} into a synonym of the {} {}", u.getLabel(), accepted.getStatus(), accepted.getLabel());
        return;
      }
      if (u.getId().equals(accepted.getId())) {
        LOG.warn("Trying to convert {} into a synonym of itself is suspicious. Abort", u);
        return;
      } else if (u.getParentId().equals(accepted.getId()) && u.getStatus().isSynonym()) {
        LOG.info("Trying to convert {} into a synonym of it's accepted name. Nothing to be done.", u);
        return;
      }

      SimpleName previousParent = loadSN(u.getParentId());
      if (u.getStatus().isSynonym()) {
        LOG.info("Move {} from {} to {}", u, previousParent, accepted);
      } else if (u.getRank().isGenusOrSuprageneric()) {
        // pretty high ranks, dont do that!
        LOG.warn("Trying to convert {} into a synonym of {}, but rank {} is too high. Abort", u, accepted, u.getRank());
        return;

      } else {
        LOG.info("Convert {} into a synonym of {}", u, accepted);
      }
      if (previousParent != null) {
        LOG.debug("Originally was treated as {} {} {}", u.getStatus(), u.getStatus().isSynonym() ? "of" : "taxon within", previousParent.getLabel());
      }

      // convert to synonym, removing old parent relation
      if (issue != null) {
        addIssue(u.getId(), issue);
      }

      // move all descendants!
      TreeTraversalParameter treeParams = TreeTraversalParameter.dataset(datasetKey, u.getId());
      treeParams.setSynonyms(true);
      try (var cursor = num.processTreeSimple(treeParams)) {
        for (var sn : cursor) {
          if (sn.getId().equals(u.getId())) continue; // exclude root
          if (sn.getParent().equals(accepted.getId())) continue; // the name was placed correctly already - how can that be?
          if (sn.getId().equals(accepted.getId())) {
            // avoid moving the main accepted usage - how can we even end up here?
            LOG.warn("Trying to move the main accepted name {} to become a child of itself. Avoid!", accepted);
            continue;
          }
          LOG.info("Also move descendant {} from {} to {}", sn, sn.getParent(), accepted);
          updateParent(sn.getId(), accepted.getId(), num);
        }
        // persist usage instance changes
        updateParentAndStatus(u.getId(), accepted.getId(), TaxonomicStatus.SYNONYM, num);
      } catch (IOException | PersistenceException e) {
        LOG.error("Failed to traverse descendants of " + u.getLabel(), e);
      }
    }

    private void updateParent(String id, String parentId, NameUsageMapper num) {
      num.updateParentId(dsid.id(id), parentId, Users.HOMOTYPIC_GROUPER);
      // track change in our memory instances too
      if (usages.containsKey(id)) {
        var u = usages.get(id);
        u.setParentId(parentId);
      }
    }

    private void updateParentAndStatus(String id, String parentId, TaxonomicStatus status, NameUsageMapper num) {
      num.updateParentAndStatus(dsid.id(id), parentId, status, Users.HOMOTYPIC_GROUPER);
      synCounter++;
      // track change in our memory instances too
      if (usages.containsKey(id)) {
        var u = usages.get(id);
        u.setStatus(status);
        u.setParentId(parentId);
      }
    }

    private String names(Collection<LinneanNameUsage> usages) {
      return usages.stream().map(LinneanNameUsage::getLabel).collect(Collectors.joining("; "));
    }

    private SimpleName loadSN(String id) {
      return session.getMapper(NameUsageMapper.class).getSimple(dsid.id(id));
    }

  }


  /**
   * From a list of usages believed to be homotypic select the most trusted usage.
   * If there are multiple usages from the most trusted source:
   * a) selected a random first one if they all point to the same accepted usage
   * b) return NULL if the source contains multiple accepted usages - this is either a bad taxonomy in the source
   * or we did a bad basionym detection and we would wrongly lump names.
   */
  @VisibleForTesting
  protected LinneanNameUsage findPrimaryUsage(HomotypicGroup<LinneanNameUsage> group, SqlSession session) {
    if (group == null || group.isEmpty()) {
      return null;
    }
    // a single usage only
    if (group.size() == 1) {
      return group.getAll().get(0);
    }
    // keep shrinking this list until we get one!
    List<LinneanNameUsage> candidates = new ArrayList<>();

    // 1. by sector priority
    int currMinPriority = Integer.MAX_VALUE;
    for (LinneanNameUsage u : group.getAll()) {
      int priority = priorityFunc.applyAsInt(u);
      if (priority == currMinPriority) {
        candidates.add(u);
      } else if (priority < currMinPriority) {
        currMinPriority = priority;
        candidates.clear();
        candidates.add(u);
      }
    }

    // now all usages originate from the same sector!
    if (candidates.size() > 1) {
      final Integer sectorKey = candidates.get(0).getSectorKey();
      // if all remaining usages point to the same accepted taxon it does not matter which we pick
      // otherwise log warning and do not group names further - we risk to have badly detected basionyms
      CountMap<String> accCounts = new CountMap<>();
      for (var u : candidates) {
        final var accID = u.getStatus().isSynonym() ? u.getParentId() : u.getId();
        accCounts.inc(accID);
      }
      if (accCounts.size() > 1) {
        // the same dataset contains multiple accepted. It is either:
        // a) taxonomically inconsistent
        // b) has pro parte synonyms
        // c) we did some bad basionym detection - better back off
        // d) there are doubtfully accepted taxa which we should maybe ignore
        List<LinneanNameUsage> accepted = new ArrayList<>();
        for (var id : accCounts.keySet()) {
          LinneanNameUsage nu = CollectionUtils.first(group.getAll(), u -> u.getId().equals(id));
          if (nu != null) {
            accepted.add(nu);
          } else {
            // load from db - might be the accepted name of a synonym
            accepted.add(load(session, id));
          }
        }

        List<LinneanNameUsage> acceptedStrict = CollectionUtils.find(accepted, a -> a.getStatus() == TaxonomicStatus.ACCEPTED);
        if (acceptedStrict.size() == 1) {
          var primary = acceptedStrict.get(0);
          LOG.debug("Prefer single accepted {} in homotypic group with {} additional doubtful names out of {} usages from the most trusted sector {}",
            primary.getLabel(), accCounts.size() - 1, candidates.size(), sectorKey);
          return primary;

        } else if (acceptedStrict.size() > 1) {
          // as we resolved synonyms to their accepted name we can now have autonyms.
          // If there are both the species and its autonym accepted prefer the species!
          var autonym = CollectionUtils.findSingle(acceptedStrict, FormattableName::isAutonym);
          if (autonym != null) {
            var species = CollectionUtils.findSingle(acceptedStrict, u -> !u.isTrinomial() && Objects.equals(autonym.getGenus(), u.getGenus()));
            if (species != null) {
              LOG.debug("Prefer accepted species {} over its autonym {}", species, autonym);
              acceptedStrict.remove(autonym);
            }
          }

          // try to find a single homotypic accepted name with the same epithet
          var primary = CollectionUtils.findSingle(acceptedStrict, u -> isMatching(group.getEpithet(), u));
          if (primary != null) {
            return primary;
          }
        }
        LOG.info("Skip basionym group {} with {} accepted names out of {} usages from the most trusted sector {}",
          candidates.get(0).getLabel(), accCounts.size(), candidates.size(), sectorKey);
        return null;

      } else if (candidates.size() > 1) {
        // multiple candidates? Prefer accepted ones and species over infraspecifics
        candidates.sort(PREFERRED_STATUS_RANK_ORDER);
      }
    }

    return candidates.get(0);
  }

  /**
   * @return true if the given name belongs to the group according to the terminal epithet
   */
  private boolean isMatching(String epithet, FormattableName name) {
    return epithet != null && SciNameNormalizer.normalizeEpithet(epithet).equals(SciNameNormalizer.normalizeEpithet(name.getTerminalEpithet()));
  }

  private LinneanNameUsage load(SqlSession session, String id) {
    final var dsid = DSID.of(datasetKey, id);
    var nub = session.getMapper(NameUsageMapper.class).get(dsid);
    return new LinneanNameUsage(nub);
  }

}
