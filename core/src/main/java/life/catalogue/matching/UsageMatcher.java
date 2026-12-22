package life.catalogue.matching;

import life.catalogue.api.exception.NotFoundException;
import life.catalogue.api.model.*;
import life.catalogue.api.vocab.MatchType;
import life.catalogue.api.vocab.MatchingMode;
import life.catalogue.api.vocab.TaxGroup;
import life.catalogue.api.vocab.TaxonomicStatus;
import life.catalogue.common.collection.CollectionUtils;
import life.catalogue.common.tax.AuthorshipNormalizer;
import life.catalogue.common.tax.SciNameNormalizer;
import life.catalogue.matching.authorship.AuthorComparator;
import life.catalogue.matching.authorship.YearComparator;
import life.catalogue.matching.nidx.NameIndex;
import life.catalogue.matching.nidx.NameIndexFactory;
import life.catalogue.matching.nidx.NameIndexImpl;
import life.catalogue.parser.NameParser;

import org.apache.ibatis.session.SqlSessionFactory;

import org.gbif.nameparser.api.NameType;
import org.gbif.nameparser.api.NomCode;
import org.gbif.nameparser.api.Rank;
import org.gbif.nameparser.api.RankGroup;

import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import javax.annotation.Nullable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Preconditions;
import com.google.common.base.Supplier;

/**
 * Matches usages against given candidates which are supplied by the to be implemented usagesByCanonicalNidx method.
 * Matching is primarily based on names index matches,
 * but implements some further logic for canonical names and cross code homonyms.
 *
 * This class contains the pure matching code and does not do any persistence or retrieval.
 * Make sure to close the matcher after use to free resources!
 */
public class UsageMatcher implements AutoCloseable {
  private final static Logger LOG = LoggerFactory.getLogger(UsageMatcher.class);
  // an abbreviated lower case rank marker after the genus, var. subsp. f. nothosubsp.
  private static final Pattern RANK_MARKER = Pattern.compile("(?<=\\s)[a-z]{1,12}\\.(?=\\s)");
  // the subgenus in brackets right after the genus of a bi- or trinomial
  private static final Pattern SUBGENUS = Pattern.compile("^(\\S+)\\s+\\([^)]*\\)(?=\\s+\\S)");
  // what separates alternatives in the phrase of an informal name
  private static final Pattern ALTERNATIVES = Pattern.compile("/|\\bor\\b");
  // lenient publication-year tolerance when disambiguating homonyms by a year-only authorship:
  // years within this many years of each other are treated as the same (dates are often cited off by one)
  private final static int YEAR_DIFF_ALLOWED = 1;
  protected final boolean keepStoreOpen;
  protected final int datasetKey;
  private final NameIndex nameIndex;
  private final AuthorComparator authComp;
  private final TaxGroupAnalyzer groupAnalyzer;
  private final UsageMatcherStore storage;
  // reference counting for shared (keepStoreOpen) stores: the factory retires an instance when it is swapped
  // out / removed, but the underlying mmap store is only closed once no consumer still holds it (leases==0).
  // All three fields are guarded by this instance's monitor so acquire vs. retire/close can't race (which
  // would otherwise let an acquirer hold a just-closed store -> SIGSEGV).
  private int leases = 0;
  private boolean retired = false;
  private boolean closed = false;
  // the lexicon to find misspelt names in, loaded on the first fuzzy match
  private final Object lexiconLock = new Object();
  private volatile boolean lexiconLoaded = false;
  private NameLexicon lexicon;

  public UsageMatcher(int datasetKey, NameIndex nameIndex, UsageMatcherStore storage, boolean keepStoreOpen) {
    this.keepStoreOpen = keepStoreOpen;
    this.datasetKey = datasetKey;
    this.storage = Preconditions.checkNotNull(storage);
    this.nameIndex = Preconditions.checkNotNull(nameIndex);
    if (nameIndex instanceof NameIndexImpl) {
      this.authComp = ((NameIndexImpl)nameIndex).getAuthComp();
    } else {
      this.authComp = new AuthorComparator(AuthorshipNormalizer.INSTANCE);
    }
    this.groupAnalyzer = new TaxGroupAnalyzer();
  }

  /**
   * Matches one usage of a dataset against another dataset, reading both live from postgres.
   * This is the strict counterpart of NameUsageDao.related, which lists every usage sharing the same canonical names
   * index id: candidates here must agree in rank and authorship, homonyms are resolved by their classification
   * and an accepted usage wins over a synonym of the same name.
   * If several candidates remain the matcher still picks one, an ambiguous match.
   * There is no higher rank fallback, so a missing name never matches its genus or another parent.
   * The names index is never consulted, as the usage to match already carries its names index id.
   *
   * GBIF uses this to find the single IUCN Red List entry of a taxon, where IUCN often holds a name twice:
   * accepted with its own assessment and as the synonym of another assessed species.
   * See https://github.com/CatalogueOfLife/backend/issues/1705
   *
   * @param key the usage to match
   * @param targetDatasetKey the dataset to find the usage in
   * @return the matched usage of the target dataset or null if there is none
   * @throws NotFoundException if the usage to match does not exist
   */
  @Nullable
  public static SimpleNameClassified<SimpleNameCached> matchRelated(SqlSessionFactory factory, DSID<String> key, int targetDatasetKey)
      throws NotFoundException {
    SimpleNameClassified<SimpleNameCached> snc;
    try (var src = new UsageMatcherPgStore(key.getDatasetKey(), factory)) {
      var sn = src.get(key.getId());
      if (sn == null) {
        throw NotFoundException.notFound(NameUsage.class, key);
      }
      snc = new SimpleNameClassified<>(sn, src.getClassification(sn.getParent()));
    }
    try (var matcher = new UsageMatcher(targetDatasetKey, NameIndexFactory.passThru(), new UsageMatcherPgStore(targetDatasetKey, factory), false)) {
      var match = matcher.match(snc, false, false);
      if (match.isMatch() && match.type != MatchType.HIGHERRANK) {
        return match.usage;
      }
    }
    return null;
  }

  public int getDatasetKey() {
    return datasetKey;
  }

  public NameIndex getNameIndex() {
    return nameIndex;
  }

  public UsageMatcherStore store() {
    return storage;
  }

  public int load(SqlSessionFactory sqlSessionFactory) {
    return storage.load(sqlSessionFactory);
  }

  public int load(SqlSessionFactory sqlSessionFactory, NameIndex ni) {
    return storage.load(sqlSessionFactory, ni);
  }

  /**
   * This first parsed the name and matches it to the names index,
   * before calling the actual match method which requires the names index ids to be present.
   * A name not yet in the names index is inserted, so only use this for names held in ChecklistBank
   * (imports, syncs) and never for external queries.
   *
   * @param sn
   * @return
   * @throws NotFoundException
   */
  public UsageMatch parseAndMatch(SimpleName sn) throws NotFoundException {
    return parseAndMatch(new SimpleNameClassified<>(sn), false);
  }
  public UsageMatch parseAndMatch(SimpleName sn, boolean higherRank) throws NotFoundException {
    return parseAndMatch(new SimpleNameClassified<>(sn), higherRank);
  }
  public UsageMatch parseAndMatch(SimpleNameClassified<SimpleNameCached> snc) throws NotFoundException {
    return parseAndMatch(snc, false);
  }
  public UsageMatch parseAndMatch(SimpleNameClassified<SimpleNameCached> snc, boolean higherRank) throws NotFoundException {
    var m = nameIndex.match(snc, true, false);
    snc.applyMatch(m);
    return match(snc, true, false, higherRank);
  }

  /**
   * Requires names index ids to be set on the usage!
   * @param snc
   * @return
   * @throws NotFoundException
   */
  public UsageMatch match(SimpleNameClassified<SimpleNameCached> snc) throws NotFoundException {
    return match(snc, true, false);
  }

  /**
   * Like {@link #match(SimpleNameClassified, boolean, boolean)} but with an optional higher rank fallback.
   * If {@code higherRank} is true and the name itself does not match any usage, the matcher walks up the
   * ranks and tries to match a higher rank usage instead, see {@link #matchHigherRank(SimpleNameClassified, boolean, MatchingMode)}.
   * The fallback is opt-in because callers like the assembly merge rely on an empty match to create new usages
   * and must not be redirected to a higher rank taxon. The taxonomic group veto is always strict here.
   */
  public UsageMatch match(SimpleNameClassified<SimpleNameCached> snc, boolean allowInserts, boolean verbose, boolean higherRank) throws NotFoundException {
    return match(snc, allowInserts, verbose, higherRank, null, Set.of());
  }

  /**
   * Matches an external query and writes nothing, not even to the names index. The mode decides how strictly:
   * STRICT never falls back to a higher rank taxon and keeps the taxonomic group veto. RELAXED falls back to a higher
   * rank taxon and relaxes the group veto: a candidate whose group conflicts with the query's then is no longer removed
   * but only loses against candidates of a compatible group. That holds for a bi- or trinomial classified only by a top
   * level group like a kingdom - such names are hardly ever homonyms across groups - and for any name between
   * overlapping groups (see {@link TaxGroup#overlaps}), never for a candidate with a different authorship.
   * Merges must never relax groups, a false merge is far worse than a duplicate under another classification,
   * so they use {@link #match(SimpleNameClassified, boolean, boolean)} instead.
   * See https://github.com/CatalogueOfLife/backend/issues/1650
   *
   * @param mode RELAXED if null
   */
  public UsageMatch match(SimpleNameClassified<SimpleNameCached> snc, @Nullable MatchingMode mode, boolean verbose)
      throws NotFoundException {
    return match(snc, mode, Set.of(), verbose);
  }

  /**
   * Like {@link #match(SimpleNameClassified, MatchingMode, boolean)}, but without the usages of the given ids and
   * everything placed within them, so the next best candidate can win, also in the higher rank fallback.
   * @param exclude ids of usages to exclude with all their descendants
   */
  public UsageMatch match(SimpleNameClassified<SimpleNameCached> snc, @Nullable MatchingMode mode, Set<String> exclude,
                          boolean verbose) throws NotFoundException {
    mode = readOnlyMode(mode);
    return match(snc, false, verbose, mode.higherRank(), mode, exclude);
  }

  private static MatchingMode readOnlyMode(@Nullable MatchingMode mode) {
    return mode == null ? MatchingMode.RELAXED : mode;
  }

  /**
   * @param mode the mode of an external query, null for names held in ChecklistBank, which always match strictly
   */
  private UsageMatch match(SimpleNameClassified<SimpleNameCached> snc, boolean allowInserts, boolean verbose, boolean higherRank,
                           @Nullable MatchingMode mode, Set<String> exclude) throws NotFoundException {
    var m = matchName(snc, allowInserts, verbose, mode, exclude);
    if (mode != null && m.type == MatchType.VARIANT && isAlternativesAnchor(snc, m.usage)) {
      return higherRank ? UsageMatch.match(MatchType.HIGHERRANK, m.usage, datasetKey, m.alternatives) : UsageMatch.empty(datasetKey, MatchType.NONE);
    }
    if (!m.isMatch() && mode != null && mode.relaxedAuthorship()) {
      var basionym = basionymAuthorOnly(snc);
      if (basionym != null) {
        var bm = matchName(basionym, false, verbose, mode, exclude);
        // without a rank the matcher also accepts authorships it cannot compare, which proves nothing here
        if (bm.isMatch() && equalAuthorship(bm.usage, basionym)) {
          return bm;
        }
      }
    }
    if (!m.isMatch() && mode != null && mode.fuzzy() && !hasCandidates(snc)) {
      var fm = matchFuzzy(snc, verbose, mode, exclude);
      if (fm != null) {
        return fm;
      }
    }
    if (higherRank && !m.isMatch()) {
      var hr = matchHigherRank(snc, verbose, mode, exclude);
      // the walk matches names, the ancestor is where the candidates are placed: the deeper one if they agree,
      // the walk if they are on different branches, as it followed the query's classification
      if (m.ancestor != null && (!hr.isMatch() || within(m.ancestor, hr.usage))) {
        LOG.debug("Matched {} {} to {} {}, the common ancestor of its candidates", snc.getRank(), snc.getLabel(),
          m.ancestor.getRank(), m.ancestor.getLabel());
        return UsageMatch.match(MatchType.HIGHERRANK, m.ancestor, datasetKey, m.alternatives);
      }
      if (hr.isMatch()) {
        return hr;
      }
    }
    return m;
  }

  /**
   * @return true if the dataset holds usages of the canonical name of the query, whether they fit the query or not
   */
  private boolean hasCandidates(SimpleNameClassified<SimpleNameCached> snc) {
    return snc.getNamesIndexId() != null && !store().simpleNamesByCanonicalId(snc.getNamesIndexId()).isEmpty();
  }

  /**
   * Matches a scientific name the dataset does not hold to the one name of it that differs by a typo, see
   * {@link NameLexicon}. The usages of that name are filtered as in STRICT mode, so the taxonomic group of the query is
   * a veto, and a homonym that cannot be told apart, or near names of the same distance, are no match. The name has to
   * be where the query is placed, see {@link #fuzzyPlaced}.
   * @return a fuzzy VARIANT match, null if there is none
   */
  @Nullable
  private UsageMatch matchFuzzy(SimpleNameClassified<SimpleNameCached> snc, boolean verbose, @Nullable MatchingMode mode,
                                Set<String> exclude) throws NotFoundException {
    var lex = lexicon();
    if (lex == null || snc.getName() == null) {
      return null;
    }
    var opt = NameParser.PARSER.parse(snc);
    if (opt.isEmpty()) {
      return null;
    }
    Name n = opt.get().getName();
    if (n.getType() != NameType.SCIENTIFIC || isIndetermined(n)) {
      return null;
    }
    if (n.getRank() == null) {
      n.setRank(ScientificName.CANONICAL_RANK);
    }
    List<UsageMatch> found = new ArrayList<>();
    for (var hit : lex.fuzzy(NameIndexImpl.key(n))) {
      var q = snc instanceof QueryName qn
              ? new QueryName(snc, snc.getClassification(), qn.isUnmarkedRank())
              : new SimpleNameClassified<SimpleNameCached>(snc, snc.getClassification());
      q.setNamesIndexId(hit.canonicalId());
      var m = matchName(q, false, verbose, MatchingMode.STRICT, exclude);
      if (m.isMatch()) {
        if (m.type == MatchType.AMBIGUOUS) {
          return null;
        }
        found.add(m.fuzzy(hit.distance()));
      } else if (m.unresolvedHomonym) {
        return null;
      }
    }
    var fm = oneTaxon(found);
    if (fm != null && !fuzzyPlaced(fm, snc, n, verbose, mode, exclude)) {
      LOG.debug("{} {} is not placed where {} {} is, no fuzzy match", snc.getRank(), snc.getLabel(), fm.usage.getRank(),
        fm.usage.getLabel());
      return null;
    }
    if (fm != null) {
      LOG.debug("Fuzzy matched {} {} to {} {}", snc.getRank(), snc.getLabel(), fm.usage.getRank(), fm.usage.getLabel());
    } else if (found.size() > 1) {
      LOG.debug("{} names are as close to {} {}, no fuzzy match", found.size(), snc.getRank(), snc.getLabel());
    }
    return fm;
  }

  /**
   * A typo is only assumed where nothing speaks against it. A rank sent with the query that the fuzzy match does not
   * have rules it out, see {@link #contradictsRank}. An authorship of the query contradicting the one of the
   * fuzzy match rules it out, an equal one confirms it. The other words of a binomial or trinomial are evidence of
   * their own, but a single word is only taken for a typo of a name that lies close within the taxon the higher rank
   * walk places the query in, see {@link #closelyAbove}, and is not that very taxon: Chthoniobacter of the
   * Verrucomicrobiae is a genus the dataset lacks, not Chthonobacter of another phylum, Pisciformes of the Chordata no
   * order of birds, and the class Cyanobacteriia is not the phylum Cyanobacteria of its classification. A single word
   * the walk places nowhere is taken for a typo of nothing.
   */
  private boolean fuzzyPlaced(UsageMatch fm, SimpleNameClassified<SimpleNameCached> snc, Name n, boolean verbose,
                              @Nullable MatchingMode mode, Set<String> exclude) throws NotFoundException {
    if (contradictsRank(snc.getRank(), fm.usage.getRank())) {
      return false;
    }
    if (snc.hasAuthorship() && fm.usage.hasAuthorship()) {
      var eq = authComp.compare(parseSciName(fm.usage), parseSciName(snc));
      if (eq.isDifferent()) {
        return false;
      } else if (eq == Equality.EQUAL) {
        return true;
      }
    }
    if (n.getSpecificEpithet() != null) {
      return true;
    }
    var hr = matchHigherRank(snc, verbose, mode, exclude);
    if (!hr.isMatch() || !closelyAbove(hr.usage.getRank(), fm.usage.getRank())) {
      return false;
    }
    final String placed = taxonId(hr.usage);
    return !placed.equals(taxonId(fm.usage)) && fm.usage.getClassification() != null
      && fm.usage.getClassification().stream().anyMatch(p -> placed.equals(p.getId()));
  }

  /**
   * @return true if the anchor is ranked no higher than the Linnean rank above the major rank of the usage: the order
   *         or below for a family, a subfamily or a superfamily, the family or below for a genus, anything for a kingdom
   */
  /**
   * The ranks above the genus are one group to a name spelt exactly, as sources rank the same taxon differently, see
   * {@link #sameSupragenericGroup}. A fuzzy match has no exact name to rely on, so it has to keep the major rank sent
   * with the query: Bicosoecida sent as an order is no misspelt subphylum Bicosoecia. Ranks below the genus are
   * compared by the candidate filter already.
   */
  @VisibleForTesting
  static boolean contradictsRank(@Nullable Rank query, @Nullable Rank usage) {
    if (query == null || usage == null || !query.notOtherOrUnranked() || !usage.notOtherOrUnranked()
        || query.isUncomparable() || usage.isUncomparable()) {
      return false;
    }
    return query.isSuprageneric() && usage.isSuprageneric() && query.getMajorRank() != usage.getMajorRank();
  }

  @VisibleForTesting
  static boolean closelyAbove(@Nullable Rank anchor, @Nullable Rank usage) {
    if (anchor == null || usage == null || anchor.isUncomparable() || usage.isUncomparable()) {
      return false;
    }
    int idx = Rank.LINNEAN_RANKS.indexOf(usage.getMajorRank());
    return idx == 0 || idx > 0 && !anchor.higherThan(Rank.LINNEAN_RANKS.get(idx - 1));
  }

  /**
   * Names as close to a query are no guess if they are one taxon: a synonym and its accepted name.
   * @return the only match, or of several the one of the accepted name all of them lead to, else null
   */
  @Nullable
  private static UsageMatch oneTaxon(List<UsageMatch> matches) {
    if (matches.size() < 2) {
      return matches.isEmpty() ? null : matches.getFirst();
    }
    String accepted = acceptedId(matches.getFirst().usage);
    for (var m : matches) {
      if (accepted == null || !accepted.equals(acceptedId(m.usage))) {
        return null;
      }
    }
    for (var m : matches) {
      if (accepted.equals(m.usage.getId())) {
        return m;
      }
    }
    return null;
  }

  @Nullable
  private static String acceptedId(SimpleNameCached u) {
    return u.getStatus() != null && u.getStatus().isSynonym() ? u.getParent() : u.getId();
  }

  /**
   * @return true for a name of species rank or below that lacks its lowest epithet, Xysticus sp.
   */
  private static boolean isIndetermined(Name n) {
    return n.getRank() != null && n.getRank().isSpeciesOrBelow()
      && (n.getSpecificEpithet() == null || n.getRank().isInfraspecific() && n.getInfraspecificEpithet() == null);
  }

  /**
   * @return the lexicon of the store. A heap store has none and gets one built from the names index the first time
   *         it is needed, a store reading postgres none at all.
   */
  @Nullable
  private NameLexicon lexicon() {
    if (!lexiconLoaded) {
      synchronized (lexiconLock) {
        if (!lexiconLoaded) {
          lexicon = storage.lexicon();
          if (lexicon == null && storage instanceof UsageMatcherMemStore && nameIndex.store() != null) {
            Set<Integer> ids = new HashSet<>();
            Set<Integer> accepted = new HashSet<>();
            for (var id : storage.allCanonicalIds()) {
              ids.add(id);
              if (storage.simpleNamesByCanonicalId(id).stream().anyMatch(sn -> sn.getStatus() != null && sn.getStatus().isTaxon())) {
                accepted.add(id);
              }
            }
            List<Map.Entry<Integer, String>> keys = new ArrayList<>();
            for (var e : nameIndex.store().entries()) {
              if (ids.contains(e.getValue())) {
                keys.add(Map.entry(e.getValue(), e.getKey()));
              }
            }
            lexicon = NameLexicon.heap(keys, accepted::contains);
          }
          lexiconLoaded = true;
        }
      }
    }
    return lexicon;
  }

  /**
   * The names index only knows the anchor of an informal name, so Tachybaptus ruficollis tricolor/vulcanorum finds
   * Tachybaptus ruficollis as if it was spelled differently. The alternatives are names within that taxon, not variants
   * of it. Other phrases can be the taxon itself, a broken authorship like Larus fuscus Linnaeus, 175 ends up in one too.
   * @return true if the query lists alternatives and the usage is the taxon they are anchored on
   */
  private static boolean isAlternativesAnchor(SimpleNameClassified<SimpleNameCached> snc, SimpleName usage) {
    var opt = NameParser.PARSER.parse(snc);
    return opt.isPresent() && opt.get().getName().getType() == NameType.INFORMAL
      && opt.get().getName().getUnparsed() != null && ALTERNATIVES.matcher(opt.get().getName().getUnparsed()).find()
      && usage.getName().equalsIgnoreCase(anchorName(opt.get().getName()));
  }

  /**
   * A name is often cited with nothing but the author of its basionym, and without the brackets: Stellaria media L. for
   * Stellaria media (L.) Vill. Read as a combination author that is a different authorship, read as what it is the two
   * compare equal, and the different spelling makes it a variant. A shared basionym author also outweighs another
   * combination author, as both name the same epithet moved into the same genus and the combination author is often
   * miscited: Erigeron annuus (L.) Desf. is Erigeron annuus (L.) Pers. Only external queries try this: a merge would
   * rather keep a duplicate, as Aus bus Mill. and Aus bus (Mill.) Smith may be homonyms.
   * See https://github.com/CatalogueOfLife/backend/issues/1660
   * @return a copy of the query with nothing but a basionym authorship, null if it has no combination authors to drop
   */
  @Nullable
  private static SimpleNameClassified<SimpleNameCached> basionymAuthorOnly(SimpleNameClassified<SimpleNameCached> snc) {
    if (!snc.hasAuthorship()) {
      return null;
    }
    var a = NameParser.PARSER.parseAuthorship(snc.getAuthorship());
    if (a.isEmpty() || a.get().getCombinationAuthorship() == null || !a.get().getCombinationAuthorship().hasAuthors()) {
      return null;
    }
    var basionym = a.get().getBasionymAuthorship();
    final boolean hasBasionym = basionym != null && !basionym.isEmpty();
    if (hasBasionym && !basionym.hasAuthors()) {
      return null;
    }
    var q = snc instanceof QueryName qn
            ? new QueryName(snc, snc.getClassification(), qn.isUnmarkedRank())
            : new SimpleNameClassified<SimpleNameCached>(snc, snc.getClassification());
    q.setAuthorship("(" + (hasBasionym ? basionym : snc.getAuthorship()) + ")");
    return q;
  }

  /**
   * Matches a query that has no usable name but a classification, e.g. epithets without any genus.
   * Like the higher rank fallback of a name that is not found it walks up from the lowest taxon of the
   * classification, so a match is always {@link MatchType#HIGHERRANK}.
   * It writes nothing and, being a higher rank match, finds nothing in STRICT mode.
   * @param mode RELAXED if null, see {@link #match(SimpleNameClassified, MatchingMode, boolean)}
   * @return a HIGHERRANK match or an empty NONE match
   */
  public UsageMatch matchClassification(@Nullable List<SimpleNameCached> classification, @Nullable MatchingMode mode, boolean verbose)
      throws NotFoundException {
    return matchClassification(classification, mode, Set.of(), verbose);
  }

  /**
   * @param exclude ids of usages to exclude with all their descendants
   */
  public UsageMatch matchClassification(@Nullable List<SimpleNameCached> classification, @Nullable MatchingMode mode,
                                        Set<String> exclude, boolean verbose) throws NotFoundException {
    mode = readOnlyMode(mode);
    if (!mode.higherRank() || classification == null || classification.isEmpty()) {
      return UsageMatch.empty(datasetKey, MatchType.NONE);
    }
    var snc = new SimpleNameClassified<SimpleNameCached>();
    snc.setClassification(classification);
    return matchHigherRank(snc, verbose, mode, exclude);
  }

  /**
   * Matches the given usage by looking up candidates by their canonical names index id
   * and then filtering them by various properties and the parent classification.
   * @param snc usage to match. The classification does not need to be matched to the nidx!
   * @return the usage match, an empty match if not existing (yet) or an unsupported match in case of names not included in the names index
   */
  public UsageMatch match(SimpleNameClassified<SimpleNameCached> snc, boolean allowInserts, boolean verbose) throws NotFoundException {
    return matchName(snc, allowInserts, verbose, null, Set.of());
  }

  /**
   * @param exclude ids of usages to exclude with all their descendants
   */
  private UsageMatch matchName(SimpleNameClassified<SimpleNameCached> snc, boolean allowInserts, boolean verbose,
                               @Nullable MatchingMode mode, Set<String> exclude) throws NotFoundException {
    if (snc.getNamesIndexId() == null) {
      var anchor = matchAnchor(snc, verbose, mode, exclude);
      if (anchor != null) {
        return anchor;
      }
      return allowInserts ? UsageMatch.unsupported(datasetKey) : UsageMatch.empty(datasetKey);
    }
    if (snc.getClassification()==null) {
      snc.setClassification(Collections.emptyList());
    }
    var existing = store().usagesByCanonicalId(snc.getNamesIndexId());
    if (existing != null && !existing.isEmpty()) {
      // we modify the existing list, so use a copy. Order it by id, so the last resort pick is the same
      // between runs - a store's own order follows hash sets and changes with every new id it holds
      var candidates = new ArrayList<>(existing);
      if (!exclude.isEmpty() && candidates.removeIf(u -> isExcluded(u, exclude)) && candidates.isEmpty()) {
        return UsageMatch.empty(datasetKey);
      }
      candidates.sort(Comparator.comparing(SimpleName::getId));
      var match = filterCandidates(snc, candidates, verbose, mode);
      // AMBIGUOUS remains unchanged, any other match is classified from the labels
      if (match.isMatch() && match.type != MatchType.AMBIGUOUS) {
        MatchType computed = labelType(snc, match.usage);
        if (computed != match.type) {
          match = new UsageMatch(match, computed);
        }
      }
      return match;
    }
    return UsageMatch.empty(datasetKey);
  }

  /**
   * @return true if the usage or any taxon of its classification is excluded
   */
  private static boolean isExcluded(SimpleNameClassified<SimpleNameCached> u, Set<String> exclude) {
    if (exclude.contains(u.getId())) {
      return true;
    }
    if (u.getClassification() != null) {
      for (var p : u.getClassification()) {
        if (exclude.contains(p.getId())) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * Classifies a usage match purely from the live labels, independent of the names index:
   * EXACT if both labels are the same after normalizing whitespace and punctuation, VARIANT otherwise.
   */
  public static MatchType labelType(SimpleName query, SimpleName candidate) {
    String label = SciNameNormalizer.normalizeWhitespaceAndPunctuation(query.getLabel());
    String candidateLabel = SciNameNormalizer.normalizeWhitespaceAndPunctuation(candidate.getLabel());
    return label.equals(candidateLabel) ? MatchType.EXACT : MatchType.VARIANT;
  }

  /**
   * Fallback that tries to match a higher rank usage when the name itself did not match any usage.
   * It collects candidate higher names from both the explicit classification of the source and the
   * genus (and species for infraspecific names, and the infraspecific taxon of a cultivar or breed) derived from a
   * bi- or trinomial name, then walks up
   * the ranks from lowest to highest and returns the first usage found, flagged as
   * a {@link MatchType#HIGHERRANK} match. Higher ranks that stay unresolved homonyms are skipped and the walk
   * continues upwards. Never inserts names into the names index.
   *
   * @return a HIGHERRANK match or an empty NONE match if no higher rank usage could be matched
   */
  private UsageMatch matchHigherRank(SimpleNameClassified<SimpleNameCached> snc, boolean verbose, @Nullable MatchingMode mode,
                                     Set<String> exclude) throws NotFoundException {
    final String cultivarUninomial = cultivarUninomial(snc);
    for (var q : higherRankCandidates(snc)) {
      // make sure the higher name is matched to the names index, but never insert
      if (q.getNamesIndexId() == null) {
        q.applyMatch(nameIndex.match(q, false, false));
      }
      // a species may be misspelt, as in Iberus gualterianus minor: the one higher rank that is matched fuzzily
      final boolean fuzzySpecies = mode != null && mode.fuzzy() && q.getRank() == Rank.SPECIES && !hasCandidates(q);
      if (q.getNamesIndexId() == null && !fuzzySpecies) {
        continue; // not in the names index, try the next higher rank
      }
      var match = q.getNamesIndexId() == null ? UsageMatch.empty(datasetKey) : matchName(q, false, verbose, mode, exclude);
      if (!match.isMatch() && fuzzySpecies) {
        var fm = matchFuzzy(q, verbose, mode, exclude);
        if (fm != null) {
          match = fm;
        }
      }
      if (!match.isMatch() && q.getRank() == Rank.GENUS && q.getName().equals(cultivarUninomial)) {
        match = matchSupragenericUninomial(q, verbose, mode, exclude);
      }
      // keep walking upwards if the higher rank itself is unmatched or an unresolved homonym, which has no usage.
      // An ambiguous match with a usage was told apart by the classification or picked among duplicates of one name
      if (match.isMatch()) {
        LOG.debug("Matched {} {} to higher rank {} {}", snc.getRank(), snc.getLabel(), match.usage.getRank(), match.usage.getLabel());
        return UsageMatch.match(MatchType.HIGHERRANK, match.usage, datasetKey, match.alternatives);
      }
    }
    return UsageMatch.empty(datasetKey, MatchType.NONE);
  }

  /**
   * The parser reads any quoted phrase after a uninomial as a cultivar epithet and the uninomial as its genus. Dirty
   * names put identification notes in quotes too, behind a taxon of any rank: Psocodea "Psocoptera hairy wings" is
   * no cultivar but an insect of the order Psocodea, and no parser can tell the two apart.
   * @return the uninomial a cultivar epithet directly follows, null for any other name
   */
  @Nullable
  private static String cultivarUninomial(SimpleNameClassified<SimpleNameCached> snc) {
    if (snc.getName() == null) {
      return null;
    }
    var opt = NameParser.PARSER.parse(snc);
    if (opt.isPresent()) {
      var n = opt.get().getName();
      if (n.getCultivarEpithet() != null && n.getGenus() != null && n.getSpecificEpithet() == null
          && n.getInfragenericEpithet() == null) {
        return n.getGenus();
      }
    }
    return null;
  }

  /**
   * Matches the uninomial of a cultivar without a rank once it is no genus, so a name with an identification note
   * behind an order is matched to the order. Only a suprageneric usage makes a match, a subgenus or species of that name are no place for it.
   * See https://github.com/gbif/checklistbank/issues/326
   */
  private UsageMatch matchSupragenericUninomial(SimpleNameClassified<SimpleNameCached> genus, boolean verbose,
                                               @Nullable MatchingMode mode, Set<String> exclude) throws NotFoundException {
    var q = new SimpleNameClassified<SimpleNameCached>(genus, genus.getClassification());
    q.setRank(Rank.UNRANKED);
    var m = matchName(q, false, verbose, mode, exclude);
    if (m.isMatch() && m.usage.getRank() != null && m.usage.getRank().isSuprageneric()) {
      return m;
    }
    return UsageMatch.empty(datasetKey, MatchType.NONE);
  }

  /**
   * A placeholder is not in the names index, but one hanging off a real taxon is parsed anchored on it:
   * "Mollusca incertae sedis" on Mollusca, "Cisticola unnamed" on Cisticola. The anchor is matched instead, using the
   * classification of the placeholder, and only a usage ranked above the placeholder makes a HIGHERRANK match.
   * Being a higher rank match it is never made in STRICT mode. Merges snap to it, see TreeMergeHandler.
   * @return the HIGHERRANK match of the anchor, null if there is none
   */
  @Nullable
  private UsageMatch matchAnchor(SimpleNameClassified<SimpleNameCached> snc, boolean verbose, @Nullable MatchingMode mode,
                                 Set<String> exclude) throws NotFoundException {
    if (snc.getName() == null || mode != null && !mode.higherRank()) {
      return null;
    }
    var opt = NameParser.PARSER.parse(snc);
    if (opt.isEmpty() || opt.get().getName().getType() != NameType.PLACEHOLDER) {
      return null;
    }
    String anchor = anchorName(opt.get().getName());
    if (anchor == null) {
      return null;
    }
    // the rank of the anchor is unknown, "Mollusca incertae sedis" ranked as a class hangs off a phylum
    var q = new SimpleNameClassified<SimpleNameCached>(derivedName(anchor, Rank.UNRANKED, snc.getCode()), snc.getClassification());
    q.setGroup(snc.getGroup());
    q.applyMatch(nameIndex.match(q, false, false));
    if (q.getNamesIndexId() == null) {
      return null;
    }
    var m = matchName(q, false, verbose, mode, exclude);
    // merges snap to it, they rather keep a name out than attach it to a pick among candidates
    if (m.isMatch() && (mode != null || m.type != MatchType.AMBIGUOUS) && isHigher(m.usage.getRank(), snc.getRank())) {
      LOG.debug("Matched {} {} to the {} {} it is anchored on", snc.getRank(), snc.getLabel(), m.usage.getRank(), m.usage.getLabel());
      return UsageMatch.match(MatchType.HIGHERRANK, m.usage, datasetKey, m.alternatives);
    }
    return null;
  }

  /**
   * @return the uni-, bi- or trinomial a parsed placeholder is anchored on, null if it has none
   */
  @Nullable
  private static String anchorName(Name n) {
    if (n.getUninomial() != null) {
      return n.getUninomial();
    }
    if (n.getGenus() == null) {
      return null;
    }
    StringBuilder sb = new StringBuilder(n.getGenus());
    if (n.getSpecificEpithet() != null) {
      sb.append(" ").append(n.getSpecificEpithet());
      if (n.getInfraspecificEpithet() != null) {
        sb.append(" ").append(n.getInfraspecificEpithet());
      }
    }
    return sb.toString();
  }

  /**
   * Builds the higher rank query names to try, ordered from the lowest to the highest rank.
   * The explicit classification takes precedence over names derived from the source name as it may carry
   * an authorship. Each query carries the remaining higher classification so homonyms can be resolved.
   */
  private List<SimpleNameClassified<SimpleNameCached>> higherRankCandidates(SimpleNameClassified<SimpleNameCached> snc) {
    final Rank origRank = snc.getRank();
    final List<SimpleNameCached> classification = snc.getClassification() == null ? Collections.emptyList() : snc.getClassification();
    // dedupe by rank, explicit classification wins over derived names
    Map<Rank, SimpleNameCached> byRank = new HashMap<>();
    for (var p : classification) {
      // another name at the very rank of the query is where the source places it, Dinosauria [class] in class Reptilia
      boolean sameRankOtherName = origRank != null && p.getRank() == origRank && p.getName() != null
        && !p.getName().equalsIgnoreCase(snc.getName());
      if (isHigher(p.getRank(), origRank) || sameRankOtherName) {
        byRank.putIfAbsent(p.getRank(), p);
      }
    }
    for (var e : derivedHigherNames(snc).entrySet()) {
      if (isHigher(e.getKey(), origRank)) {
        byRank.putIfAbsent(e.getKey(), e.getValue());
      }
    }
    // order lowest rank first
    List<SimpleNameCached> ordered = new ArrayList<>(byRank.values());
    ordered.sort((a, b) -> a.getRank().higherThan(b.getRank()) ? 1 : (b.getRank().higherThan(a.getRank()) ? -1 : 0));

    List<SimpleNameClassified<SimpleNameCached>> queries = new ArrayList<>();
    for (var head : ordered) {
      var q = new SimpleNameClassified<SimpleNameCached>(head);
      q.setClassification(classification.stream().filter(p -> isHigher(p.getRank(), head.getRank())).collect(Collectors.toList()));
      queries.add(q);
    }
    return queries;
  }

  /**
   * Derives the genus and, for infraspecific names, the species from a bi- or trinomial name,
   * also from indetermined ones like Xysticus sp. or Panthera pardus ssp., the genus of an infrageneric name
   * like Chaetoceros (Hyalochaete), and what the alternatives of an informal name share, the genus of
   * Festuca rubra/arenaria and the species of Tachybaptus ruficollis tricolor/vulcanorum.
   * A cultivar or breed of an infraspecific taxon also derives that trinomial, Gallus gallus domestica of
   * Gallus gallus f. domestica 'Sumavanka'. The parser keeps no rank marker next to the cultivar rank, so it is an
   * {@link Rank#INFRASPECIFIC_NAME}, which compares to subspecies, variety and form alike.
   * The derived names of a cultivar carry no code: the cultivar code the parser infers governs the cultivar epithet
   * alone and would remove the botanical candidates of its genus, Nematanthus Schrad. and Nematanthus Nees.
   * See https://github.com/gbif/checklistbank/issues/326
   * @return a map of rank to the derived uninomial/binomial name, empty if the name is not a bi/trinomial
   */
  private Map<Rank, SimpleNameCached> derivedHigherNames(SimpleNameClassified<SimpleNameCached> snc) {
    if (snc.getName() == null) {
      return Collections.emptyMap();
    }
    var opt = NameParser.PARSER.parse(snc);
    if (opt.isPresent()) {
      var n = opt.get().getName();
      // an indetermined name lacks its lowest epithet, Xysticus sp. or Panthera pardus ssp.
      boolean indet = n.getRank() != null && n.getRank().isSpeciesOrBelow()
        && (n.getSpecificEpithet() == null || n.getRank().isInfraspecific() && n.getInfraspecificEpithet() == null);
      boolean infrageneric = n.getInfragenericEpithet() != null && n.getSpecificEpithet() == null;
      boolean informal = n.getType() == NameType.INFORMAL;
      if (n.getGenus() != null && (n.getSpecificEpithet() != null || indet || infrageneric || informal)) {
        final NomCode code = snc.getCode() == NomCode.CULTIVARS ? null : snc.getCode();
        Map<Rank, SimpleNameCached> map = new HashMap<>();
        if (n.getSpecificEpithet() != null && n.getInfraspecificEpithet() != null && n.getCultivarEpithet() != null) {
          map.put(Rank.INFRASPECIFIC_NAME, derivedName(
            n.getGenus() + " " + n.getSpecificEpithet() + " " + n.getInfraspecificEpithet(), Rank.INFRASPECIFIC_NAME, code));
        }
        if (n.getSpecificEpithet() != null && (n.getInfraspecificEpithet() != null || indet || informal)) {
          map.put(Rank.SPECIES, derivedName(n.getGenus() + " " + n.getSpecificEpithet(), Rank.SPECIES, code));
        }
        map.put(Rank.GENUS, derivedName(n.getGenus(), Rank.GENUS, code));
        return map;
      }
    }
    return Collections.emptyMap();
  }

  private static SimpleNameCached derivedName(String name, Rank rank, NomCode code) {
    var sn = new SimpleNameCached();
    sn.setName(name);
    sn.setRank(rank);
    sn.setCode(code);
    sn.setStatus(TaxonomicStatus.ACCEPTED);
    return sn;
  }

  /**
   * @return true if rank r is a concrete (comparable) rank that is higher than the concrete reference rank.
   *         If the reference rank is unknown or uncomparable any concrete rank is considered higher.
   */
  private static boolean isHigher(Rank r, Rank ref) {
    if (r == null || !r.notOtherOrUnranked()) {
      return false;
    }
    if (ref == null || !ref.notOtherOrUnranked()) {
      return true;
    }
    return r.higherThan(ref);
  }

  /**
   * Above genus a name keeps its identity across the ranks of its major group: Osteichthyes is a class in one
   * classification and a parvphylum in another, Bacteria a kingdom, superkingdom or domain, and a family group name
   * moves between family, subfamily and tribe. Two concrete ranks of the same group therefore do not differ.
   * The groups are the suprafamilial ranks and the family group, see {@link RankGroup}. Genus group, species and
   * infraspecific ranks stay strict, as the same name there often is a different taxon:
   * a nominotypical subgenus, a species aggregate or a variety next to a subspecies.
   * A candidate of the exact rank still wins, see the strict tie-break in filterCandidates.
   * See https://github.com/CatalogueOfLife/backend/issues/1658 and https://github.com/CatalogueOfLife/backend/issues/1659
   */
  @VisibleForTesting
  static boolean sameSupragenericGroup(Rank r1, Rank r2) {
    return r1 != null && r1.isConcrete() && r1.sameGroup(r2) && r2.isConcrete()
      && (r1.getGroup() == RankGroup.SUPRAFAMILIAL || r1.getGroup() == RankGroup.FAMILY);
  }

  private static boolean ranksDiffer(Rank r1, Supplier<Optional<Rank>> r1pSupplier, Rank r2, List<SimpleNameCached> r2parents) {
    if (sameSupragenericGroup(r1, r2)) {
      return false;
    }
    var eq = RankComparator.compare(r1, r2);
    if (eq == Equality.UNKNOWN) {
      if (r1 == Rank.UNRANKED || r2 == Rank.UNRANKED) {
        // difficult. Some cases like Biota (genus) should not match Biota (unranked) = Life
        // others like an unranked genus should match to its genus.
        // we compare the next concrete parent rank instead to make sure we dont see invalid rank orders and avoid the Biota match
        Rank concreteRank = r1 == Rank.UNRANKED ? r2 : r1;
        Optional<Rank> rankParent = r1 == Rank.UNRANKED ? r1pSupplier.get() : r2parents.stream()
          .map(SimpleName::getRank)
          .filter(r -> !r.isUncomparable())
          .findFirst();
        return !rankParent.isPresent() || rankParent.get().lowerThan(concreteRank);
      } else if (r1.isUncomparable() || r2.isUncomparable()) {
        // we want subspecies & infraspecific or subgenus & infrageneric name not to differ
        return false;
      }
    }
    return eq == Equality.DIFFERENT;
  }

  private static void updateAlt(List<SimpleNameClassified<SimpleNameCached>> alt, List<SimpleNameClassified<SimpleNameCached>> existingWithCl) {
    if (alt != null && existingWithCl != null) {
      Map<String, SimpleNameClassified<SimpleNameCached>> exByKey = new HashMap<>();
      for (var snc : existingWithCl) {
        exByKey.put(snc.getId(), snc);
      }
      for (int i = 0; i < alt.size(); i++) {
        var snc = exByKey.get( alt.get(i).getId() );
        if (snc != null) {
          alt.set(i, snc);
        }
      }
    }
  }

  /**
   * @param nu         usage to be match
   * @param existing   candidates with the same names index id to be matched against
   * @param mode       the mode of an external query, null for names held in ChecklistBank
   * @return single match
   * @throws NotFoundException if parent classifications do not resolve
   */
  private UsageMatch filterCandidates(SimpleNameClassified<SimpleNameCached> nu, List<SimpleNameClassified<SimpleNameCached>> existing,
                                      boolean verbose, @Nullable MatchingMode mode) throws NotFoundException {
    final boolean qualifiedName = nu.hasAuthorship() && nu.getRank() != null && nu.getRank() != Rank.UNRANKED;
    final boolean relaxedGroups = mode != null && mode.relaxedGroups();

    // if set to true during filtering the final match will be a snap, not a true match
    boolean snap = false;

    // if we need to set alternatives keep them before we modify the candidates list
    final List<SimpleNameClassified<SimpleNameCached>> alt = verbose ? new ArrayList<>(existing) : null;

    // make sure we never have bare names - we want usages!
    existing.removeIf(u -> u.getStatus().isBareName());

    // an aggregate is placed where the species it is named after is, if there is no aggregate of its name
    final List<SimpleNameClassified<SimpleNameCached>> species = nu.getRank() == Rank.SPECIES_AGGREGATE
      ? existing.stream().filter(u -> u.getRank() == Rank.SPECIES).toList()
      : List.of();
    // only allow potentially matching ranks if a rank was supplied (external queries often have no rank!)
    // name match requests from outside often come with no rank
    // we dont want them to be filtered by rank, so we allow unranked
    if (nu.getRank() != null && nu.getRank() != Rank.UNRANKED) {
      // A rank given apart from an infraspecific name that shows no rank marker is only what the caller believes it
      // to be, so in relaxed mode it does not rule out the other infraspecific ranks: Anas platyrhynchos domesticus
      // sent as a variety is the form. A name with a marker keeps it strict, var. and subsp. are often different taxa.
      // See https://github.com/CatalogueOfLife/backend/issues/1659
      final boolean rankHint = mode != null && mode.relaxedRanks() && nu instanceof QueryName q && q.isUnmarkedRank();
      existing.removeIf(u -> ranksDiffer(u.getRank(), () -> concreteParentRank(u), nu.getRank(), nu.getClassification())
        && !(rankHint && u.getRank().isInfraspecific()));
      // require strict rank match in case it exists at least once
      if (existing.size() > 1 && contains(existing, nu.getRank())) {
        existing.removeIf(u -> u.getRank() != nu.getRank());
      }
    }
    // the candidates an external query is placed among if none of them is left or none can be told apart.
    // An aggregate is a broader concept than the species it is named after and never matches it, but sits in the same
    // subgenus or genus, see https://github.com/gbif/portal-feedback/issues/2935
    final List<SimpleNameClassified<SimpleNameCached>> placed = mode != null && mode.higherRank()
      ? new ArrayList<>(existing.isEmpty() ? species : existing)
      : null;

    // remove canonical matches between 2 qualified, non suprageneric names
    // for genus matches we keep the canonical matches and compare their lineage further down.
    // Two qualified names are only merged when their authorship compares EQUAL - a DIFFERENT or merely
    // UNKNOWN comparison keeps them as separate entries. Year-only authorship is handled below.
    // parses the authorship, so it is done once per match
    final boolean yearOnlyAuthorship = isYearOnlyAuthorship(nu);
    if (qualifiedName && !nu.getRank().isGenusOrSuprageneric() && !yearOnlyAuthorship) {
      existing.removeIf(u -> u.hasAuthorship() && notEqualAuthorship(u, nu) );
    }

    // Two qualified genus names sharing a canonical but differing in authorship are decided by lineage:
    // compare at the lowest rank their classifications share between FAMILY and ORDER. Equal there means
    // the same genus published under another author citation, different means real homonyms. Sharing no
    // such rank leaves it to the taxonomic group, and if that does not contradict either we genuinely
    // cannot tell - in which case the name must be skipped rather than inserted as a duplicate.
    // See https://github.com/CatalogueOfLife/data/issues/1718
    boolean unresolvedHomonym = false;
    if (qualifiedName && nu.getRank() == Rank.GENUS) {
      TaxGroup group = null;
      boolean groupAnalyzed = false;
      var iter = existing.iterator();
      while (iter.hasNext()) {
        var u = iter.next();
        if (!u.hasAuthorship() || !differentAuthorship(u, nu)) {
          continue; // equal or incomparable authorship is no homonym question - leave it to the other filters
        }
        switch (compareLineage(u, nu.getClassification())) {
          case SAME -> { } // keep the candidate
          case CONFLICT -> iter.remove();
          case UNDECIDED -> {
            iter.remove();
            // The shared ranks did not settle it, but a disparate taxonomic group still does: a genus in
            // the Protozoa is not the sponge genus of the same name, however little classification either
            // side supplies. Only when the groups do not contradict each other is this truly undecidable -
            // and then the name must be skipped rather than inserted as a duplicate.
            if (!groupAnalyzed) {
              group = queryGroup(nu, nu.getClassification());
              groupAnalyzed = true;
            }
            if (groupFit(group, nu, u, false) != GroupFit.CONFLICT) {
              unresolvedHomonym = true;
            }
          }
        }
      }
      // snap if there is just one genus left?
      snap = !existing.isEmpty() && existing.stream()
        .allMatch(u -> u.hasAuthorship() && differentAuthorship(u, nu));
    }

    // year-only authorship: the query carries a publication year but no author name.
    // The AuthorComparator cannot line a bare year up against an author surname (it yields UNKNOWN), so the
    // author-difference filters above leave same-canonical homonyms unseparated. Disambiguate on the year
    // directly: a candidate only fits a year-only query if it carries a year within tolerance. Candidates
    // without any year, or with a clearly different year, are not this name.
    if (yearOnlyAuthorship) {
      final String nuYear = authorshipYear(nu);
      if (nuYear != null) {
        existing.removeIf(u -> {
          String uy = u.hasAuthorship() ? authorshipYear(u) : null;
          return uy == null || new YearComparator(YEAR_DIFF_ALLOWED, uy, nuYear).compare() == Equality.DIFFERENT;
        });
      }
    }

    // shortcut if no candidates are left
    if (existing.isEmpty()) {
      // an undecidable genus homonym is not simply "no match" - inserting it would create the very
      // duplicate we removed the candidate to avoid, so say so and let the caller skip the name
      return withAncestor(unresolvedHomonym
        ? UsageMatch.unresolvedHomonym(MatchType.NONE, alt, datasetKey)
        : UsageMatch.empty(MatchType.NONE, alt, datasetKey), nu, placed, relaxedGroups);
    }

    // Avoid tax group comparison for supragenerics if they both are properly accepted
    // no homonyms above genus level unless given in configured homonym sources (e.g. backbone patch, col)
    // snap to that single higher taxon right away!
    if (nu.getRank() != null && nu.getRank().isSuprageneric() && existing.size() == 1 &&
        nu.getStatus() == TaxonomicStatus.ACCEPTED && existing.get(0).getStatus() == TaxonomicStatus.ACCEPTED
    ) {
      LOG.debug("Avoid tax group filtering for accepted suprageneric {} {} with single match", nu.getRank(), nu.getLabel());
    } else {
      // tax group matching based on classification for everything else!
      // replace alternatives with instances that have a classification
      updateAlt(alt, existing);
      // check classification for all others
      if ((nu.hasClassification() || nu.getGroup() != null) && !existing.isEmpty()) {
        // trim parents when a marker exists
        var parentsCopy = nu.getClassification();
        var markerIdx = CollectionUtils.lastIndexOf(nu.getClassification(), sn -> sn.marked);
        if (markerIdx >= 0) {
          parentsCopy = nu.getClassification().subList(markerIdx, nu.getClassification().size());
        }
        var group = queryGroup(nu, parentsCopy);
        Map<SimpleNameClassified<SimpleNameCached>, GroupFit> fits = new IdentityHashMap<>();
        for (var rn : existing) {
          fits.put(rn, groupFit(group, nu, rn, relaxedGroups));
        }
        if (existing.removeIf(rn -> fits.get(rn) == GroupFit.CONFLICT)) {
          LOG.debug("Removed matches for {} usage {} with classifications not in {} group", nu.getRank(), nu.getLabel(), group);
        }
        // a soft conflict only survives if no candidate of a compatible group is left
        if (existing.stream().anyMatch(rn -> fits.get(rn) == GroupFit.COMPATIBLE)) {
          existing.removeIf(rn -> fits.get(rn) == GroupFit.SOFT);
        }
      }
    }

    // shortcut if no candidates are left
    if (existing.isEmpty()) {
      return withAncestor(UsageMatch.empty(MatchType.NONE, alt, datasetKey), nu, placed, relaxedGroups);
    }

    // remove non matching codes if more than 1 exist
    // there are issues with ambiregnal taxa and mixed codes and we would create many duplicates otherwise
    if (nu.getRank().isSupraspecific() && existing.size() > 1 && nu.getCode() != null) {
      existing.removeIf(u -> {
        var rem = u.getCode() != null && u.getCode() != nu.getCode();
        if (rem) {
          LOG.debug("Removed matches for {} usage {} [code={}] having a different code {}", nu.getRank(), nu.getLabel(), nu.getCode(), u.getCode());
        }
        return rem;
      });
    }

    // A misapplied name is the name used for another taxon, so it loses to a candidate of the name itself.
    // See https://github.com/CatalogueOfLife/backend/issues/1651
    if (existing.size() > 1 && nu.getStatus() != TaxonomicStatus.MISAPPLIED
        && existing.stream().anyMatch(u -> u.getStatus() != TaxonomicStatus.MISAPPLIED)) {
      existing.removeIf(u -> u.getStatus() == TaxonomicStatus.MISAPPLIED);
    }

    // first try exact single match with authorship - dont remove matches from the candidate list!
    if (qualifiedName) {
      boolean matchExact = false;
      boolean onlyUseIfExact = false;
      SimpleNameClassified<SimpleNameCached> match = null;
      for (var u : existing) {
        if (!differentAuthorship(u, nu)) {
          boolean exact = u.getLabel().equalsIgnoreCase(nu.getLabel());
          if (match == null) {
            match = u;
            matchExact = exact;
          } else {
            // there are multiple matches. Maybe just one matches the exact same name string?
            if (exact && matchExact) {
              LOG.info("Exact homonyms existing for {} {}", nu.getRank(), nu.getLabel());
              match = null;
              break;
            } else if (exact){
              // this is an exact match, but previous one was not, so use this match instead
              match = u;
              matchExact = true;
            } else if(matchExact) {
              // this is no exact match, but previous one was, so keep it
            } else {
              // this and previous match was not exact. Dont use any match, but continue to look for exact match
              onlyUseIfExact = true;
            }
          }
        }
      }
      // dont use the match if it was ambiguous before and isn't exact
      if (onlyUseIfExact && !matchExact) {
        match = null;
      }
      // the same string is no reason to prefer a provisional duplicate over a usage of better standing with
      // compatible authorship, e.g. Hübner, [1813] vs Hübner, 1813. See https://github.com/CatalogueOfLife/backend/issues/1657
      if (match != null && match.getStatus() == TaxonomicStatus.PROVISIONALLY_ACCEPTED) {
        final var provisional = match;
        if (existing.stream().anyMatch(u -> u != provisional
          && u.getStatus() != TaxonomicStatus.PROVISIONALLY_ACCEPTED && !differentAuthorship(u, nu))) {
          match = null;
        }
      }
      if (match != null) {
        return UsageMatch.match(match, datasetKey, alt);
      }
    }

    // qualified matches require authorship AND rank
    // we might not have a rank, but an authorship alone. Test for it and remove other authorships
    if (existing.size() > 1 && !qualifiedName && nu.hasAuthorship()) {
      final var nuSci = parseSciName(nu);
      existing.removeIf(u -> {
        if (u.hasAuthorship()) {
          var uSci = parseSciName(u);
          if (uSci.hasAuthorship()) {
            // a probable difference removes a candidate too, a probable equality keeps it: Stellaria media L.
            // without a rank is Stellaria media (L.) Vill., see #1660. Of several the exact authorship wins below
            return authComp.compare(uSci, nuSci).isDifferent();
          }
        }
        return false;
      });
      // the authorship is evidence without a rank too: a single candidate with an equal one is the name
      var equal = existing.stream().filter(u -> equalAuthorship(u, nu)).toList();
      if (equal.size() == 1) {
        existing.removeIf(u -> u != equal.getFirst());
      }
    }

    // The names index stems epithets, so one canonical id can hold distinct names like Euphorbia peplis and
    // Euphorbia peplus. If some candidates are spelled exactly like the query, the others are only stemmed
    // variants of it. See https://github.com/CatalogueOfLife/backend/issues/1566
    // A query without a subgenus tells nothing about it, so the candidates' subgenus is no part of their spelling then:
    // Aphis nerii is the accepted Aphis (Aphis) nerii as much as its homonym synonyms Aphis nerii.
    // See https://github.com/CatalogueOfLife/backend/issues/1651
    if (existing.size() > 1 && nu.getName() != null) {
      final boolean subgenus = SUBGENUS.matcher(nu.getName()).find();
      final Function<String, String> spelling = n -> subgenus ? n : withoutSubgenus(n);
      final String name = SciNameNormalizer.normalizeWhitespaceAndPunctuation(nu.getName());
      if (existing.stream().anyMatch(u -> sameSpelling(spelling.apply(u.getName()), name))) {
        existing.removeIf(u -> !sameSpelling(spelling.apply(u.getName()), name));
      } else {
        // a query whose rank marker differs from the candidates' still prefers the epithets spelled like its own:
        // Anas platyrhynchos domesticus sent as a variety is the form domesticus, not the subspecies domestica
        final String bare = withoutRankMarkers(nu.getName());
        if (existing.stream().anyMatch(u -> sameSpelling(withoutRankMarkers(spelling.apply(u.getName())), bare))) {
          existing.removeIf(u -> !sameSpelling(withoutRankMarkers(spelling.apply(u.getName())), bare));
        }
      }
    }

    // return a match if we have exactly one candidate left!
    if (existing.size() == 1) {
      if (snap) {
        return UsageMatch.snap(existing.get(0), datasetKey, alt);
      }
      return UsageMatch.match(existing.get(0), datasetKey, alt);
    }

    // we have at least 2 match candidates here, maybe more
    // prefer a single match with authorship!
    long canonMatches = existing.stream().filter(u -> !u.hasAuthorship()).count();
    if (qualifiedName && existing.size() - canonMatches == 1) {
      for (var u : existing) {
        if (u.hasAuthorship()) {
          return UsageMatch.match(u, datasetKey, alt);
        }
      }
    }

    // all synonyms pointing to the same accepted? then it won't matter much for snapping
    var synonym = synonymOfOneAccepted(existing);
    if (synonym != null) {
      return UsageMatch.snap(synonym, datasetKey, alt);
    }

    // remove provisional usages, but remember one that is exactly the queried name in case the others stay unresolved
    final var exactProvisional = existing.stream()
      .filter(u -> u.getStatus() == TaxonomicStatus.PROVISIONALLY_ACCEPTED && nu.hasAuthorship() && u.getLabel().equalsIgnoreCase(nu.getLabel()))
      .findFirst();
    existing.removeIf(u -> u.getStatus() == TaxonomicStatus.PROVISIONALLY_ACCEPTED);
    if (existing.size() == 1) {
      return UsageMatch.snap(existing.getFirst(), datasetKey, alt);
    }
    // without them the others may all be synonyms of one accepted name
    synonym = synonymOfOneAccepted(existing);
    if (synonym != null) {
      return UsageMatch.snap(synonym, datasetKey, alt);
    }

    if (existing.isEmpty()) {
      return withAncestor(UsageMatch.empty(MatchType.NONE, alt, datasetKey), nu, placed, relaxedGroups);

    } else {
      // compare exact classification, not just group, and match to best=lowest rank possible
      Rank lowest = null;
      SimpleNameClassified<SimpleNameCached> best = null;
      for (var ex : existing) {
        var lowestMatch = lowestClassificationMatch(ex, nu.getClassification());
        if (lowestMatch != null) {
          if (lowest == null || lowest.higherThan(lowestMatch)) {
            best = ex;
            lowest = lowestMatch;
          } else if (lowest == lowestMatch) {
            // same ranks, reset best match
            best = null;
          }
        }
      }
      if (best != null) {
        LOG.debug("{} ambiguous matches encountered for {} in source {}, picking closest classified usage with rank {}", existing.size(), nu.getLabel(), datasetKey, lowest);
        return UsageMatch.match(MatchType.AMBIGUOUS, best, datasetKey, alt);
      }

      // prefer accepted over synonyms
      long accMatches = existing.stream().filter(u -> u.getStatus().isTaxon()).count();
      if (accMatches > 0) {
        existing.removeIf(u -> !u.getStatus().isTaxon());
        if (existing.size() == 1) {
          LOG.debug("{} ambiguous homonyms encountered for {} in source {}, picking single accepted name", existing.size(), nu.getLabel(), datasetKey);
          return UsageMatch.snap(existing.getFirst(), datasetKey, alt);
        }
      }

      // Nothing told the remaining candidates apart. The tie breaks below - the deepest classified candidate or
      // simply the first - would put the name into whichever taxon happens to win and flip it between releases:
      // species of Platygaster under the flies, bacteria under the scale insects. So they only pick among duplicates
      // of one name. Real homonyms, or candidates that might be, are names this one cannot be placed among: they span
      // disparate groups, have different authorships or lack one to compare. Say so instead of guessing.
      // See https://github.com/CatalogueOfLife/backend/issues/1608 and https://github.com/CatalogueOfLife/backend/issues/1651
      if (mayBeHomonyms(existing)) {
        if (exactProvisional.isPresent()) {
          return UsageMatch.match(exactProvisional.get(), datasetKey, alt);
        }
        LOG.debug("{} ambiguous homonyms encountered for {} in source {}", existing.size(), nu.getLabel(), datasetKey);
        return withAncestor(UsageMatch.unresolvedHomonym(MatchType.AMBIGUOUS, alt, datasetKey), nu, placed, relaxedGroups);
      }

      // now look for the candidate with the lowest classification - no matter if it matches
      lowest = null;
      best = null;
      for (var ex : existing) {
        if (ex.getClassification() != null && !ex.getClassification().isEmpty()) {
          var lowestMatch = ex.getClassification().get(0).getRank();
          if (lowestMatch.notOtherOrUnranked()) {
            if (lowest == null || lowest.higherThan(lowestMatch)) {
              best = ex;
              lowest = lowestMatch;
            } else if (lowest == lowestMatch) {
              // same ranks, reset best match
              best = null;
            }
          }
        }
      }
      if (best != null) {
        LOG.debug("{} ambiguous matches encountered for {}, picking lowest classified usage with rank {}", existing.size(), nu.getLabel(), lowest);
        return UsageMatch.match(MatchType.AMBIGUOUS, best, datasetKey, alt);
      }

      LOG.debug("{} ambiguous names matched for {}. Pick the first by id", existing.size(), nu.getLabel());
      return UsageMatch.match(MatchType.AMBIGUOUS, existing.get(0), datasetKey, alt);
    }
  }

  /**
   * @return the first candidate if all of them are synonyms of the same accepted name, otherwise null
   */
  @Nullable
  private static SimpleNameClassified<SimpleNameCached> synonymOfOneAccepted(List<SimpleNameClassified<SimpleNameCached>> candidates) {
    String parentID = null;
    for (var u : candidates) {
      if (u.getStatus().isTaxon() || parentID != null && !parentID.equals(u.getParent())) {
        return null;
      }
      parentID = u.getParent();
    }
    return candidates.isEmpty() ? null : candidates.getFirst();
  }

  /**
   * @param normName query name already normalized by {@link SciNameNormalizer#normalizeWhitespaceAndPunctuation}
   * @return true if the candidate name is spelled like the query, ignoring case, whitespace and punctuation
   */
  private static boolean sameSpelling(@Nullable String name, String normName) {
    return name != null && normName.equalsIgnoreCase(SciNameNormalizer.normalizeWhitespaceAndPunctuation(name));
  }

  /**
   * @return the name normalized by {@link SciNameNormalizer#normalizeWhitespaceAndPunctuation} without its rank markers,
   *         the abbreviated lower case words like var., subsp. or f. that follow the genus
   */
  @VisibleForTesting
  static String withoutRankMarkers(@Nullable String name) {
    return name == null ? null : SciNameNormalizer.normalizeWhitespaceAndPunctuation(RANK_MARKER.matcher(name).replaceAll(" "));
  }

  /**
   * @return the name without the subgenus in brackets that follows the genus of a bi- or trinomial.
   *         A subgenus name itself, Aus (Bus), is kept.
   */
  @VisibleForTesting
  static String withoutSubgenus(@Nullable String name) {
    return name == null ? null : SUBGENUS.matcher(name).replaceFirst("$1");
  }

  /**
   * @return true if the two same-canonical names have clearly different authorship, so they should be
   *         treated as different names. Names without comparable authorship are not considered different,
   *         and neither are probably different or probably equal ones.
   */
  private boolean differentAuthorship(SimpleNameCached u, SimpleNameCached nu) {
    if (!u.hasAuthorship() || !nu.hasAuthorship()) {
      return false; // cannot tell -> not different, let other filters decide
    }
    return authComp.compare(parseSciName(u), parseSciName(nu)) == Equality.DIFFERENT;
  }

  /**
   * @return true if the two same-canonical names may be different names judged by their authorship: anything but a
   *         certain equality or nothing to compare. A probable equality may be one, L. and (L.) Mill. are often both
   *         names in their own right.
   */
  private boolean authorshipMayDiffer(SimpleNameCached u, SimpleNameCached nu) {
    if (!u.hasAuthorship() || !nu.hasAuthorship()) {
      return false;
    }
    var eq = authComp.compare(parseSciName(u), parseSciName(nu));
    return eq != Equality.EQUAL && eq != Equality.UNKNOWN;
  }

  /**
   * Merge policy for two qualified (authored) names: they may only be treated as the same name when
   * their authorship compares {@link Equality#EQUAL}. A merely uncertain comparison is not enough:
   * a combination author ("Sadowsky & Amorim, 1977") lined up against a basionym author
   * ("(Bigelow & Schroeder, 1944)") is {@link Equality#PROBABLY_DIFFERENT}, and the basionym author cited alone,
   * Aus bus Mill. against Aus bus (Mill.) Smith, only {@link Equality#PROBABLY_EQUAL} - both are often names in their
   * own right - so such names must stay separate rather than be merged. Callers guard this with
   * {@code u.hasAuthorship()} and an incoming qualified name, so both sides are always authored here.
   */
  private boolean notEqualAuthorship(SimpleNameCached u, SimpleNameCached nu) {
    return authComp.compare(parseSciName(u), parseSciName(nu)) != Equality.EQUAL;
  }

  /**
   * @return true if the name has a publication year in its authorship but no author name at all,
   *         e.g. a bare "1816". Such authorship cannot be compared to author surnames and is handled
   *         by a dedicated year comparison instead. An anonymous work counts as authored, as two of them
   *         compare equal while the year comparison would drop an anonymous candidate without a year.
   */
  private boolean isYearOnlyAuthorship(SimpleNameCached sn) {
    if (!sn.hasAuthorship()) {
      return false;
    }
    var opt = NameParser.PARSER.parseAuthorship(sn.getAuthorship());
    if (opt.isEmpty()) {
      return false;
    }
    var a = opt.get();
    var ca = a.getCombinationAuthorship();
    var ba = a.getBasionymAuthorship();
    boolean hasYear = (ca != null && ca.getYear() != null) || (ba != null && ba.getYear() != null);
    boolean hasAuthors = (ca != null && (ca.isAnonymous() || ca.hasAuthors()))
                         || (ba != null && (ba.isAnonymous() || ba.hasAuthors()));
    return hasYear && !hasAuthors;
  }

  /**
   * @return the publication year string of the name's authorship (combination preferred over basionym), or null if none
   */
  private String authorshipYear(SimpleNameCached sn) {
    if (!sn.hasAuthorship()) {
      return null;
    }
    var opt = NameParser.PARSER.parseAuthorship(sn.getAuthorship());
    if (opt.isEmpty()) {
      return null;
    }
    var a = opt.get();
    var ca = a.getCombinationAuthorship();
    if (ca != null && ca.getYear() != null) {
      return ca.getYear();
    }
    var ba = a.getBasionymAuthorship();
    return ba != null ? ba.getYear() : null;
  }

  /**
   * @return a name holding nothing but the parsed authorship of the given simple name, for the {@link AuthorComparator}
   */
  public static ScientificName parseSciName(SimpleName sn) {
    Name n = new Name();
    var optAuthor = NameParser.PARSER.parseAuthorship(sn.getAuthorship());
    if (optAuthor.isPresent()) {
      var a = optAuthor.get();
      n.setCombinationAuthorship(a.getCombinationAuthorship());
      n.setBasionymAuthorship(a.getBasionymAuthorship());
    }
    return n;
  }

  private Optional<Rank> concreteParentRank(SimpleNameClassified<SimpleNameCached> cl) {
    return cl.getClassification() == null ? Optional.empty() : cl.getClassification().stream()
      .map(SimpleName::getRank)
      .filter(r -> !r.isUncomparable())
      .findFirst();
  }

  /**
   * The verdict of comparing two classifications, see {@link #compareLineage}.
   */
  enum Lineage {
    /** they agree at the lowest rank they share, so this is one and the same taxon */
    SAME,
    /** they disagree there, so these are real homonyms in different lineages */
    CONFLICT,
    /** they share no rank that carries enough weight, so it cannot be told either way */
    UNDECIDED
  }

  /**
   * The ranks that count as evidence when deciding whether two same-named, differently authored genera are
   * the same taxon: FAMILY up to ORDER.
   * <p>
   * Family is the best indicator, but sources regularly omit it - Flora e Funga do Brasil files its fungal
   * genera straight under the order - so the next higher shared rank has to serve instead. Above ORDER the
   * evidence gets too thin to act on: every beetle genus shares a kingdom with every other one.
   */
  @VisibleForTesting
  static boolean isEvidenceRank(Rank r) {
    return r != null && r.notOtherOrUnranked() && !r.isUncomparable()
           && !r.higherThan(Rank.ORDER) && !r.lowerThan(Rank.FAMILY);
  }

  /**
   * Compares a candidate's classification against the queried name's parents at the lowest rank the two
   * share within {@link #isEvidenceRank}.
   * <p>
   * This is deliberately the lowest <em>shared</em> rank, not the lowest <em>agreeing</em> one that
   * {@link #lowestClassificationMatch} looks for: Mycetochara in Tenebrionidae and Mycetochara in
   * Staphylinidae agree at ORDER, and letting that agreement stand in for the conflicting FAMILY would
   * merge two genera that are genuinely different.
   *
   * @param parents the classification of the name being matched, ordered highest rank first
   * @see <a href="https://github.com/CatalogueOfLife/data/issues/1718">data#1718</a>
   */
  @VisibleForTesting
  static Lineage compareLineage(SimpleNameClassified<SimpleNameCached> candidate, List<SimpleNameCached> parents) {
    if (parents == null) {
      return Lineage.UNDECIDED;
    }
    Rank lowest = null;
    String candidateName = null;
    String parentName = null;
    for (var p : parents) {
      if (!isEvidenceRank(p.getRank())) continue;
      var cp = candidate.getByRank(p.getRank());
      if (cp == null || cp.getName() == null || p.getName() == null) continue;
      if (lowest == null || lowest.higherThan(p.getRank())) {
        lowest = p.getRank();
        candidateName = cp.getName();
        parentName = p.getName();
      }
    }
    if (lowest == null) {
      return Lineage.UNDECIDED;
    }
    return candidateName.equalsIgnoreCase(parentName) ? Lineage.SAME : Lineage.CONFLICT;
  }

  /**
   * The candidate itself counts as part of its lineage. Queries often list the name itself in their classification,
   * e.g. Hemiptera with order=Hemiptera, and without it a synonym classified below that very taxon, the genus
   * Hemiptera Germar, would look closer classified than the order. See https://github.com/CatalogueOfLife/backend/issues/1657
   */
  private Rank lowestClassificationMatch(SimpleNameClassified<SimpleNameCached> candidate, List<SimpleNameCached> parents) {
    Rank lowest = null;
    if (parents != null) {
      for (var p : parents) {
        // does the exact same name & rank exist in the parents list?
        if (p.getRank() != null && p.getRank().notOtherOrUnranked()) {
          var cp = candidate.getByRank(p.getRank());
          boolean self = candidate.getRank() == p.getRank() && candidate.getName().equalsIgnoreCase(p.getName());
          if ((self || cp != null && cp.getName().equalsIgnoreCase(p.getName())) && (lowest == null || lowest.higherThan(p.getRank()))) {
            lowest = p.getRank();
          }
        }
      }
    }
    return lowest;
  }

  private static boolean contains(Collection<? extends SimpleNameWithNidx> usages, Rank rank) {
    if (rank != null) {
      for (SimpleNameWithNidx u : usages) {
        if (u.getRank() == rank) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * The taxonomic group of the name being matched, analyzed from the given classification.
   * A group set on the query serves as the fallback when the classification yields none, or only the eukaryotes every
   * animal, plant and fungus shares: the group of a whole source dataset for a species that came with nothing but its
   * genus. See https://github.com/CatalogueOfLife/backend/issues/1608
   */
  private TaxGroup queryGroup(SimpleNameClassified<SimpleNameCached> nu, List<SimpleNameCached> classification) {
    var group = groupAnalyzer.analyze(nu, classification);
    var fallback = nu.getGroup();
    if (fallback != null && (group == null || (group != fallback && group.contains(fallback)))) {
      return fallback;
    }
    return group;
  }

  private UsageMatch withAncestor(UsageMatch m, SimpleNameClassified<SimpleNameCached> nu,
                                  @Nullable List<SimpleNameClassified<SimpleNameCached>> placed, boolean relaxedGroups) {
    return placed == null ? m : m.withAncestor(commonAncestor(nu, placed, relaxedGroups));
  }

  /**
   * Candidates of a name that cannot be told apart, or that all contradict the authorship of the query, are still
   * placed somewhere. Whichever of them the query meant, the deepest usage all of them sit in holds it: the genus of
   * two species homonyms, the family of two synonyms of species in different genera. Misapplied names are placed
   * where the taxon they were misapplied to is, and candidates of a taxonomic group the query conflicts with are no
   * candidates at all, so neither counts. A candidate's chain starts with its parent, for a synonym with the parent of
   * its accepted taxon: the accepted taxon is what the name stands for, not a higher rank of it. A higher rank match
   * ranks above the query, so the ancestor of an aggregate of a species that is a synonym of a subspecies is the genus,
   * not the species holding that subspecies. A shared chain above the kingdoms, Eukaryota for a plant and an animal
   * genus, tells nothing.
   * See docs/2026-12-21-homonym-common-ancestor.md
   * @param candidates the candidates of the name that fit its rank
   * @return the deepest usage the chains of all candidates hold, null if there is none at a kingdom or below
   */
  @Nullable
  private SimpleNameClassified<SimpleNameCached> commonAncestor(SimpleNameClassified<SimpleNameCached> nu,
                                                                List<SimpleNameClassified<SimpleNameCached>> candidates,
                                                                boolean relaxedGroups) throws NotFoundException {
    var counted = new ArrayList<>(candidates);
    counted.removeIf(u -> u.getStatus() == TaxonomicStatus.MISAPPLIED);
    if (!counted.isEmpty() && (nu.hasClassification() || nu.getGroup() != null)) {
      var group = queryGroup(nu, nu.getClassification());
      counted.removeIf(u -> groupFit(group, nu, u, relaxedGroups) == GroupFit.CONFLICT);
    }
    if (counted.isEmpty()) {
      return null;
    }
    List<SimpleNameCached> first = placement(counted.getFirst());
    List<Set<String>> others = new ArrayList<>();
    for (var u : counted.subList(1, counted.size())) {
      var ids = new HashSet<String>();
      placement(u).forEach(p -> ids.add(p.getId()));
      others.add(ids);
    }
    for (int i = 0; i < first.size(); i++) {
      final String id = first.get(i).getId();
      if (others.stream().allMatch(ids -> ids.contains(id))) {
        var shared = first.subList(i, first.size());
        if (shared.stream().noneMatch(p -> p.getRank() != null && p.getRank().notOtherOrUnranked() && !p.getRank().higherThan(Rank.KINGDOM))) {
          return null;
        }
        // the deepest shared usage that ranks above the query
        for (var p : shared) {
          if (rankedAbove(nu.getRank(), p.getRank())) {
            return store().getSNClassified(p.getId());
          }
        }
        return null;
      }
    }
    return null;
  }

  /**
   * @return false if both ranks are concrete and the usage rank is not above the query rank
   */
  private static boolean rankedAbove(@Nullable Rank query, @Nullable Rank usage) {
    if (query == null || usage == null || query.otherOrUnranked() || usage.otherOrUnranked()) {
      return true;
    }
    return usage.higherThan(query);
  }

  /**
   * @return the usages a candidate is placed in, lowest first: its classification, for a synonym without its accepted taxon
   */
  private static List<SimpleNameCached> placement(SimpleNameClassified<SimpleNameCached> u) {
    var cl = u.getClassification();
    if (cl == null || cl.isEmpty()) {
      return List.of();
    }
    return u.getStatus() != null && u.getStatus().isSynonym() ? cl.subList(1, cl.size()) : cl;
  }

  /**
   * @return true if the ancestor is the taxon of the usage or lies below it
   */
  private static boolean within(SimpleNameClassified<SimpleNameCached> ancestor, SimpleNameClassified<SimpleNameCached> usage) {
    String taxonID = taxonId(usage);
    return ancestor.getId().equals(taxonID)
      || ancestor.getClassification() != null && ancestor.getClassification().stream().anyMatch(p -> p.getId().equals(taxonID));
  }

  /**
   * @return the id of the taxon of a usage: its own, or for a synonym that of its accepted taxon, the start of its
   *         classification, where a synonym is placed
   */
  private static String taxonId(SimpleNameClassified<SimpleNameCached> usage) {
    return usage.getStatus() != null && usage.getStatus().isSynonym() && usage.getClassification() != null
      && !usage.getClassification().isEmpty() ? usage.getClassification().getFirst().getId() : usage.getId();
  }

  /**
   * @return true unless all candidates are duplicates of one name: they have an authorship, no two of them compare
   *         anything but EQUAL or UNKNOWN and they belong to no disparate taxonomic groups. Without an authorship a
   *         homonym cannot be told from a duplicate, and a probable equality or difference may be one.
   */
  private boolean mayBeHomonyms(List<SimpleNameClassified<SimpleNameCached>> candidates) {
    if (candidates.stream().anyMatch(u -> !u.hasAuthorship())) {
      return true;
    }
    for (int i = 0; i < candidates.size(); i++) {
      for (int j = i + 1; j < candidates.size(); j++) {
        if (authorshipMayDiffer(candidates.get(i), candidates.get(j))) {
          return true;
        }
      }
    }
    return spansDisparateGroups(candidates);
  }

  /**
   * @return true if at least two of the candidates belong to disparate taxonomic groups.
   *         Candidates without a known group contradict nothing.
   */
  private boolean spansDisparateGroups(List<SimpleNameClassified<SimpleNameCached>> candidates) {
    List<TaxGroup> groups = new ArrayList<>(candidates.size());
    for (var c : candidates) {
      var g = groupAnalyzer.analyze(c, c.getClassification());
      if (g != null) {
        for (var g2 : groups) {
          if (g.isDisparateTo(g2)) {
            return true;
          }
        }
        groups.add(g);
      }
    }
    return false;
  }

  /**
   * How the taxonomic group of a candidate fits the group of the query.
   */
  private enum GroupFit {
    COMPATIBLE,
    /** a conflicting group that is only kept if no candidate of a compatible group is left */
    SOFT,
    CONFLICT
  }

  /**
   * A bi- or trinomial with an equal authorship is the same name, whatever group its placement suggests: real homonyms
   * across groups, the wasp Agathis montana Shestakov and the plant Agathis montana de Laub., have different authors.
   * So it is no conflict, but only a rescue for when no candidate of a compatible group is left - a misplaced duplicate
   * must never win over the usage in place. That generalises https://github.com/CatalogueOfLife/backend/issues/1430
   * and applies to merges too.
   * A uninomial with an equal authorship is rescued the same way, but only between groups that overlap, see
   * {@link TaxGroup#overlaps}: the genera ZooBank lists without any classification, merged under Animalia, are the
   * radiolarians, foraminifers and ciliates the project has in the protists, while a plant and an animal genus of the same
   * name are homonyms whatever their authorship. See https://github.com/CatalogueOfLife/data/issues/1909
   * Relaxed groups only ever soften a conflict, see {@link #match(SimpleNameClassified, MatchingMode, boolean)}.
   */
  private GroupFit groupFit(TaxGroup group, SimpleNameClassified<SimpleNameCached> nu, SimpleNameClassified<SimpleNameCached> candidate,
                            boolean relaxedGroups) {
    if (group == null) {
      return GroupFit.COMPATIBLE;
    }
    var candidateGroup = groupAnalyzer.analyze(candidate, candidate.getClassification());
    if (!group.isDisparateTo(candidateGroup)) {
      return GroupFit.COMPATIBLE;
    }
    final boolean multinomial = isBiOrTrinomial(nu, candidate);
    if ((multinomial || group.overlaps(candidateGroup)) && equalAuthorship(candidate, nu)) {
      return GroupFit.SOFT;
    }
    if (relaxedGroups && !differentAuthorship(candidate, nu) && ((multinomial && isTopLevel(group)) || group.overlaps(candidateGroup))) {
      return GroupFit.SOFT;
    }
    return GroupFit.CONFLICT;
  }

  /**
   * @return true for a broad group like Animals, Plants, Bacteria or Eukaryotes, which is all a query classified by
   *         little more than a kingdom tells. A more specific group, e.g. Angiosperms from a plant family, is evidence
   *         worth its veto: Sabia parviflora with family Sabiaceae must not match an animal of the same name.
   */
  private static boolean isTopLevel(TaxGroup group) {
    return group.classification().size() <= 1;
  }

  /**
   * @return true if the query is a bi- or trinomial. External queries often come without a rank,
   *         then the candidate sharing its canonical name tells.
   */
  private static boolean isBiOrTrinomial(SimpleNameCached nu, SimpleNameCached candidate) {
    Rank r = nu.getRank() != null && nu.getRank().notOtherOrUnranked() ? nu.getRank() : candidate.getRank();
    return r != null && r.isSpeciesOrBelow();
  }

  /**
   * @return true if both names have an authorship and it compares {@link Equality#EQUAL}
   */
  private boolean equalAuthorship(SimpleNameCached u, SimpleNameCached nu) {
    return u.hasAuthorship() && nu.hasAuthorship() && authComp.compare(parseSciName(u), parseSciName(nu)) == Equality.EQUAL;
  }

  /**
   * Registers a consumer as holding this shared matcher, so its store is not closed while in use.
   * No-op for caller-owned (non keepStoreOpen) matchers. Returns false if the store was already retired and
   * closed (the caller raced a swap/eviction and must re-resolve the matcher); true otherwise.
   */
  synchronized boolean tryAcquire() {
    if (!keepStoreOpen) return true;
    if (closed) return false;  // already retired + closed → caller must re-resolve the matcher
    leases++;
    return true;
  }

  /**
   * Marks this shared matcher as no longer cached. The store is closed now if no consumer holds it,
   * otherwise the last {@link #close()} closes it. No-op for caller-owned matchers.
   */
  synchronized void retire() {
    if (!keepStoreOpen) return;
    retired = true;
    closeIfUnused();
  }

  // caller must hold this instance's monitor
  private void closeIfUnused() {
    if (retired && leases <= 0 && !closed) {
      closed = true;
      store().close();
    }
  }

  @Override
  public void close() {
    if (!keepStoreOpen) {
      store().close();         // caller-owned store (postgres / in-memory / standalone)
    } else {
      releaseShared();         // a consumer of a shared store is done
    }
  }

  private synchronized void releaseShared() {
    leases--;
    closeIfUnused();
  }
}
