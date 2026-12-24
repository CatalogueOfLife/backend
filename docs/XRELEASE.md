# XRelease Pipeline Documentation

Extended releases (XRelease) build upon a base public release by merging additional source datasets via sectors. The result is a comprehensive taxonomic dataset with stable IDs across versions.

## Architecture Overview

XRelease extends `ProjectRelease` (template method pattern defined in `AbstractProjectCopy.runWithLock()`):

```
initJob() → prepWork() → copyData() → finalWork() → metrics() → postMetrics() → index() → onFinishLocked()
```

The key innovation is a **two-phase copy**: base release → temporary project (for merging) → final release (with stable ID mapping).

## Pipeline Steps

### 1. `initJob()` — Setup
- Creates the final release dataset (`newDatasetKey`)
- Creates a **temporary project** (`tmpProjectKey`) as merge workspace
- Creates DB sequences and ID mapping tables for the temp project
- Initializes an in-memory `UsageMatcher` against the (still empty) temp project

### 2. `prepWork()` — The Main Work

#### 2a. Pre-merge checks
- **`syncFactory.assertComponentsOnline()`** — fail early if infrastructure is down
- **`licenseCheck()`** — verify all merge sector source licenses are compatible with the project license
- **`RematchMissing`** — asynchronously re-matches unmatched names in the base release (runs in parallel with steps below)

#### 2b. Sector preparation
- **`updatePublisherSectors()`** — creates new merge sectors from publisher configurations (auto-discovers new datasets from known publishers)
- **`loadMergeSectors()`** — loads all `MERGE` mode sectors from the project, removes sectors whose source dataset was deleted, re-targets sectors to `tmpProjectKey`

#### 2c. Base copy
- Copies all data from the base release into `tmpProjectKey`, preserving original identifiers
- `SectorPublisher` entities are copied from the project (not base release)

With the project setting `UNAVAILABLE_BARE_NAMES` on, the base release holds the unavailable bare names of its
sources (see [Unavailable bare names](#unavailable-bare-names)) and they are copied with everything else.
**Temporary:** with `baseSourceBareNames` in the config, `copyBaseSourceBareNames()` then reads these names from the
sources of all attach and union sectors of the base release itself, each under a shared `DatasetLock`. It exists for
the extended release on the annual base release 2026, which was built before the setting, and is removed after it.

#### 2d. Merge infrastructure setup
- Creates `TreeMergeHandlerConfig` — sets up incertae sedis placeholder taxon, blocked name filters
- Loads the `UsageMatcher` store with data from the now-populated temp project
- Creates `XIdProvider` for ID generation, removes existing IDs from temp dataset

#### 2e. `mergeSectors()` — Sector Sync
Merge sources are read live from their dataset partitions for the whole merge, which takes more than a day for COL.
Before merging, the XRelease takes a **shared** `DatasetLock` on every source dataset and releases them once the merge
is done. An import takes an **exclusive** lock on its dataset, so an import of a source waits until the merge is over -
the `JobExecutor` parks it without occupying a worker. A source that is locked exclusively already, i.e. is being
imported, or that has no data, e.g. after an import failed while deleting the old data, is refused: its sectors are
skipped as failed sectors.

For each sector, in the order of `SectorMapper.listByPriority`: by their `priority`, then those without one - above
all the articles of sector publishers - by the newest publication date of their source's citations, the newest first,
and sources without a dated citation last, by sector id (#1474):
1. Creates sector in temp project if missing, re-matching target taxon
2. Runs `SectorSync` via `SyncFactory.release()` which traverses the source dataset tree:
   - Matches each source taxon against existing data via `UsageMatcher`
   - Creates new usages or updates existing matches. An update only fills in what is missing. A match of the same
     major status adds taxon and name information. A match of another status, accepted against synonym, adds only facts
     of the shared name: published in reference, type material, etymology and gender, never authorship or rank, and
     nothing at all when either is a misapplied name (#1429)
   - Applies editorial decisions (BLOCK, MERGE, etc.)
   - Uses `TreeMergeHandlerConfig` for incertae sedis placement and name blocking
3. On success: copies merge decisions, records sync attempt
4. On failure: records a `FailedSector`, optionally throws if `failOnSyncErrors=true`

Failed sectors, refused ones included, never fail the release by themselves (apart from `failOnSyncErrors`), so they are
reported in four places: the job `params` (`failedSectors`), `failed-sectors.tsv` in the release report, the notes of
the release dataset and the completion email.

The single `UsageMatcher` instance is shared across all sector syncs for efficiency.

Before a zoological source name is matched, numerals in its epithets are written out in Latin as ICZN Art. 32.5.2
requires (`numeralEpithetCorrection`, `LatinNumerals` in the api module): `4-maculata` becomes `quadrimaculata`, for 1
to 39, authorship and year stay, and the name is flagged `NUMERAL_EPITHET_CORRECTED`. A name with a numeral there is no
Latin prefix for is left alone as a whole. Any other spelling is kept as it came in. The names index gives both
spellings the same id, so the correction changes no match: `Libellula 4-maculata Linnæus, 1758` merges into
`Libellula quadrimaculata Linnaeus, 1758` either way and leaves it as it is, and a source `Helix muelleri` merges into a
`Helix mülleri` an earlier sector created. Names of the base release are never corrected. See
[2026-12-07-spelling-variants-in-names-index.md](2026-12-07-spelling-variants-in-names-index.md).

An existing name only takes over the publishedIn reference of a source name if it has none. If it cites a different
reference, `PublishedInIdentity` compares both on DOI, year and page and the name gets only what is missing - page and
page link, e.g. from BHL - when they cite the same page or work; the DOI of an article goes onto the existing
reference when both share title and year. An author & year stub like `Benth. (1842).` is replaced by the source
reference for that name alone. Any contradiction merges nothing, see
[2026-09-23-merge-published-in-links.md](2026-09-23-merge-published-in-links.md).

An existing taxon likewise only takes over the environments or the temporal range of a source taxon if it has none,
recorded as an `ENVIRONMENT` or `TEMPORAL_RANGE` secondary source. The extinct flag is never merged: a source that
flags a taxon as extinct while the existing taxon is not marks it with the `POTENTIALLY_EXTINCT` issue for review.

Whatever a merge sector adds to an existing record is credited to its source per info group in
`verbatim_source_secondary`. The reference, the page and the page link of a name are separate groups
(`PUBLISHED_IN`, `PUBLISHED_IN_PAGE`, `PUBLISHED_IN_PAGE_LINK`). Each group has a single source: a later source takes over
only the groups it changed. When the release finishes, these credits are counted per source into
`dataset_source_contribution`, and source metrics report them as `enrichedCount` and `enrichedByInfoCount`. They are also
what makes a source with no usages of its own, like the reference only BHL sector, a listed source of the release, unless
it belongs to a sector publisher, whose metrics report it instead, see
[2026-10-30-secondary-source-contribution.md](2026-10-30-secondary-source-contribution.md). A credit keeps a merge sector
in an extended release only: the base release copies the merge sectors of its project, which never ran there, and a credit
to their source dataset there was given by one of its other sectors.

#### 2f. `homotypicGrouping()` — Post-Merge Consolidation
Runs on the temporary project once all sectors are merged. Wherever sources compete, `SectorPriority` ranks them:
data managed in the project first, then the sectors of the base release, then the merge sectors by their `priority`
(lower is more trusted; merge sectors without one come last, the most recently published source first).

**`NameRelationCleaner`** runs first, always, on the whole temporary project. It removes source name relations that
do not fit their names, contradict each other or merely repeat another one, so the grouping does not build on them,
and flags the usages of both names. Datasets and the base release keep these relations as imported; the importer
judges them by the same `NameRelationRules` and only flags them. Relations created by the grouper (`createdBy` 14)
are left alone, exact duplicates are collapsed without an issue. The same cleanup runs on projects and releases
without a release: standalone as `NameRelationCleanerJob` (`POST /dataset/{key}/clean-name-relations`) and first in
every `HomotypicConsolidationJob` (`POST /dataset/{key}/consolidate-homotypic`) unless `cleanRelations=false`. Both
take an optional root `taxonID`, which limits the cleanup to pairs of which at least one name has a usage in that
subtree. Per pair of names:
1. A `SPELLING_CORRECTION` between canonical names more than max(3, length/5) edits apart goes,
   `SPELLING_CORRECTION_IMPLAUSIBLE`, e.g. WoRMS relating *Coryphaena hippurus* to *C. scomberoïdes*, the misspelling
   of its synonym.
2. A `LATER_HOMONYM` is never homotypic: any homotypic relation besides it goes, `NAME_RELATION_CONFLICT`.
3. A `BASIONYM` next to a `SPELLING_CORRECTION`, `REPLACEMENT_NAME`, `SUPERFLUOUS` or `BASED_ON` relation stays only if
   it is a plausible basionym and the other relation goes; otherwise the basionym goes, `NAME_RELATION_CONFLICT`. WoRMS
   exports its misspellings with both relations (data#1815), e.g. *Tilapia sparmani* Smith, 1840 as basionym of
   *T. sparrmanii* Smith, 1840.
4. A `BASIONYM` next to a `TYPE` relation: each is judged on its own and the implausible one goes, but only if the other
   is plausible, `NAME_RELATION_CONFLICT`. A plausible type relates a name to one of the next lower rank group, e.g. a
   genus to its type species.
5. The same relation in both directions keeps the direction that fits: for basionyms and types the plausible one, for
   basionyms, replacement names, later homonyms, superfluous and based on names the one from the younger to the older
   name, otherwise the one pointing at the unacceptable or unavailable name. If nothing tells both stay. Either way
   `NAME_RELATION_CONFLICT`.
6. A `HOMOTYPIC` relation next to a more specific homotypic one, or given in both directions, is redundant and goes,
   `NAME_RELATION_REDUNDANT`.

Once the pairs are judged, a name with `BASIONYM` relations to several other names keeps one of them, as a name has
one basionym at most (#1401). The only basionym that *fits* stays: a plausible basionym whose authors are the bracket
authors of the name and whose terminal epithet shares its stem, so a gender change is fine. If several or none fit, the
basionym from the most trusted source stays, among those that fit, by its sector's priority: project data first, merge
sectors by priority, the grouper's own relations last. The others go with `NAME_RELATION_CONFLICT`. If no single source
is the most trusted, all stay and get `MULTIPLE_BASIONYMS`. Unlike the pair rules this also judges the relations of
the grouper.

A **plausible basionym** relates two names of the same rank group, i.e. species and below, the genus group or the
family group; the rank itself may change, e.g. a subspecies raised to species or a subgenus to genus (ICN Art. 6.10).
The name having the basionym cites its basionym authorship in brackets, the basionym itself has none.

**`HomotypicConsolidator`** (`homotypicConsolidation`) works group by group, `homotypicConsolidationThreads`
groups at a time. A group is an accepted family, or else the highest accepted subfamily, tribe or genus without a
family above it, like *Trichobius* which Systema Dipterorum places directly in Diptera
(`NameUsageMapper.consolidationGroups`). Groups never overlap, as they are found walking down the tree and stopping at
the first usage ranked from family down to genus. `SUPRAGENERIC_NAME` is passed through, it stands for any rank above
the genus. Species placed in a higher taxon without any genus are never grouped. Within a group it:
1. Collects all names of species rank or below, accepted and synonyms, except autonyms, unparsed names, identifiers
   and the epithets `basionymExclusions` lists for the group's name, keyed by their normalized terminal epithet,
   which ignores gender endings.
2. Merges orthographic variants of an epithet into one key: names whose authorships compare strictly equal and whose
   full names are at least 92% similar (`ScientificNameSimilarity`), e.g. *Aphanizomenon holsaticum* / *holtsaticum*
   Richter.
3. Splits each key into groups by basionym author, or combination author for names without brackets
   (`BasionymSorter`). The most trusted original name of a group becomes its basionym, but a name with the
   nomenclatural status `ORTHOGRAPHIC_VARIANT` never does as long as another original name is no variant. Among equally
   trusted names the evidence of the data decides: a name the data gives a basionym of its own or corrects the spelling
   of is no original name, and an unavailable name is unlikely to be one. Only then the alphabetically first label wins,
   so the choice does not depend on the order the names are read in. The taxonomic status is deliberately no evidence:
   an accepted name missing its brackets looks like an original name, while the true original often lives on as its
   synonym. A name by the author before an "ex" (Desf. in Desf. ex F.Dietr.) joins that group as the name it is
   based on, chosen the same way.
   Original names of one author in different genera stay separate groups when a single source lists them separately,
   i.e. with the same priority and not linked by synonymy or a name relation. Without that evidence they are lumped,
   since a missing bracket is the likelier explanation. A recombination joins one of those separate groups only if it
   shares that group's genus or the data links it to that group alone; otherwise it forms a group of its own without
   a basionym.
4. Picks the primary usage of each group from its most trusted source. If that source holds several usages they must
   point to one accepted name, or exactly one of them must be accepted, or one accepted name must be left carrying the
   group's epithet once a species is preferred over its own autonym. Otherwise the group is left alone: its accepted
   names get `HOMOTYPIC_CONSOLIDATION_UNRESOLVED` and no relations are created.
5. Creates the missing name relations, all with `createdBy` 14 (`Users.HOMOTYPIC_GROUPER`): `BASIONYM` from every
   recombination to the basionym, `HOMOTYPIC` between the recombinations of a group without one, `BASED_ON` from the
   name with the "ex" author to the name it is based on. Every further original name is related to the basionym or
   based on name as well:
   - an orthographic variant - same rank, only the terminal epithet spelled differently, gender endings included, or
     only the genus misspelled by a single letter (*Coriphaena* / *Coryphaena hippurus*) - gets a
     `SPELLING_CORRECTION` from the basionym to the variant, i.e. from the most trusted source's spelling to the others.
     The grouper cannot know which spelling is correct, source priority and the evidence of step 3 decide.
   - anything else - the same name at another rank missing its brackets, another species, or a name of another genus
     lumped by step 3 - gets `HOMOTYPIC` towards the basionym.
   - duplicates, the same name and rank maybe cited with a different authorship or with and without a subgenus, which
     is not part of a species name (*Machimus erevanensis* / *Machimus (Machimus) erevanensis*), get no relation at all.

   No relation is created between two names the data already relates as homotypic, directly or through a single
   other name such as the correct spelling two misspellings both point to. It would only add a second, possibly
   contradicting claim about the same group. Names the data relates as later homonyms get no relation either, and a
   name that has a basionym already, from the data or an earlier grouping, gets no second `BASIONYM` (#1401).
6. Turns every usage of a less trusted source, accepted or synonym, into a synonym of the primary's accepted name,
   moving its descendants along and flagging `HOMOTYPIC_CONSOLIDATION`. A converted name identical to that accepted
   name or to one of its synonyms is deleted. Usages from a source as trusted as the primary's are kept as they are.

Issues are written once all groups are done.

**Misspelling consolidation** (`misspellingConsolidation`) runs in the same per group task afterwards. It compares
every accepted bi- and trinomial of the group with all others whose name, without a subgenus, is at most one edit apart
(`ModifiedDamerauLevenshtein`), so *Acrotona (Acrotona) guangdongensis* and *Acrotona guandongensis* are compared too.
The pairs are found with a `OneEditIndex`, which files every name under itself and each string left after deleting one
of its characters: two names a single edit apart always share such a key, wherever they sort. Two names are the same
name if they have the same rank, both have an authorship, their years agree and the `AuthorComparator` finds the
authors `EQUAL` (*Erichson, 1840* and *ERICHSON, 1840*, a bracket placed differently), and the name type is code
compliant. The comparator alone ignores years, and one author often describes similar epithets of a genus in other
years. A name without authorship is never consolidated. Uninomials are never compared - genera or families one letter
apart are too often distinct names, see [#1363](https://github.com/CatalogueOfLife/backend/issues/1363) - and neither
are virus names. Until [#1492](https://github.com/CatalogueOfLife/backend/issues/1492) only the 10 alphabetical
predecessors of a name were compared, with identical authorship strings and the subgenus as part of the name.
The less trusted name becomes a synonym of the other with `MISSPELLING_CONSOLIDATION` through `convertToSynonym`, which
moves its descendants to the correctly spelled name; no relation is created. Two equally
trusted names from the project or from the base release are both kept, see Known Issues for merge sources. Names with
other authors are left alone: one letter apart, they are mostly distinct species.

**`flagDuplicatesAsProvisional()`** (`flagDuplicatesAsProvisional`) groups the accepted names by scientific name,
ignoring case and authorship, if the names of a group share one rank and code. All but the most trusted become
`PROVISIONALLY_ACCEPTED` with `DUPLICATE_NAME`, and several equally trusted ones are all kept. This catches homonyms
with different authors as well as duplicates the consolidation left alone. A failure is logged and ignored.

**`moveSynonymChains()`** repoints synonyms of synonyms to their accepted name, in up to 10 passes.

**`AmbiguousSynonymMarker`** then turns every plain synonym into an `AMBIGUOUS_SYNONYM` if a synonym of another
accepted name shares its names index id, rank and nomenclatural code and has an equal authorship (`AuthorComparator`),
or both have none (#1378). A name that is a synonym of several accepted names is a pro parte synonym mostly, which
sources often list as a plain synonym under each, WFO the family Blepharocaryaceae Airy Shaw under Anacardiaceae and
Thyrsodieae for example. Names without a code are left alone. Base releases run the same step on the release before
they validate it.

#### 2g. `validateAndCleanTree()` — Validation & Metrics
Traverses the entire accepted name tree depth-first:
- **Name validation** — parsing issues, code compliance
- **Classification integrity** — parent/child rank order, genus/species mismatches, publication dates
- **`TaxonMetricsBuilder`** — builds per-taxon counts (species, synonyms, etc.) during traversal
- Flags issues to `VerbatimSource` records via `IssueAdder`, which never stores an issue twice
- Skips accepted taxa below a synonym parent and their descendants, which `flagLoops()` repoints next.
  The parent stack only tracks accepted taxa, so they used to abort the traversal after the first root.
- A failure fails the release. It used to be logged and swallowed, which left most of the tree unvalidated.

A plain `ProjectRelease` runs the same validation on its copied data in `finalWork()`, after dropping the issues
copied from the project. The XRelease overrides that as a no-op, since it validates here already.

#### 2h. `flagLoops()` — Structural Integrity
Detects and fixes four categories of structural problems:
1. **Chained synonyms** — synonym pointing to another synonym → repoint to ultimate accepted parent, however long the chain is
2. **Parent synonyms** — accepted taxon under a synonym parent → repoint to synonym's accepted parent
3. **Classification cycles** — creates a "cycle parent placeholder" under incertae sedis, or as a root if there is none, repoints cycle members
4. **Missing parents** — usages referencing non-existent parent IDs → repoint to incertae sedis (or null)

#### 2i. Cleanup & ID Stabilization
- **`removeOrphans()`** — deletes names and references not linked to any usage. With the project setting
  `UNAVAILABLE_BARE_NAMES` on, the unavailable bare names of sectors stay and are published
- **`mapTmpIDs()`** — `XIdProvider.mapTempIds()` maps every usage whose id is not yet a stable release id
  (`IdProvider.isStableId`: at most 7 LATIN29 characters) to a stable ID. Every merged usage arrives here with a
  temporary ShortUUID: `XIdProvider.issue()` mints nothing but temp ids, so the whole canonical group is scored at once
  by this single pass rather than usage by usage in whatever order the sectors happened to be merged. It also runs
  after `removeOrphans`, so no stable id is burnt on a usage that is dropped again in the same run. The base release's
  own ids are stable already and are therefore skipped, on top of being held out of the pool by
  `removeIdsFromDataset`. Usages without a names index match cannot be given a stable ID and keep their id in the
  release; they are listed in `temporary.tsv` in the release report directory and logged as a warning.
  With `stableNameIds`, every name then takes the id of one of its usages, preferring the id it already carries, so
  the names copied from the base release keep the name ids the base release gave them.
- **`updateMetadata()`** — updates release description with source counts using Freemarker templates

### 3. `copyData()` — Final Copy with ID Mapping
Second invocation copies from `tmpProjectKey` → `newDatasetKey` (final release) with `map=true`, translating all temporary IDs to stable release IDs via the ID mapping tables.

### 4. `finalWork()` — Post-Copy
- `usageIdGen.report()` — generates reports on created/deleted/resurrected IDs
- Drops temp project DB sequences
- Parent class: removes orphan sectors/decisions, archives source metadata, aggregates authors, flushes caches

A release keeps only the sectors that contributed some data (`SectorMapper.hasData`), so the merge sectors that added
nothing are not in it. `GET /dataset/{releaseKey}/sector/noncontributing` reconstructs them: the merge sectors of the
project created before the release finished (the end of its `dataset_import` attempt) plus the sectors of the base release
(taken from the job's `params.baseReleaseKey`), minus the sectors of the release. For a base release it is the
project's non-merge sectors instead. The sectors come back as they are now, so sectors deleted from the project since are
missing, and a sector created by hand while the release ran is listed by mistake.
`GET /dataset/{releaseKey}/sector/noncontributing/source` lists only the source datasets among them that contributed
nothing at all: no other sector of the release, no source of the release, no secondary source credit.
A sector in the release may still have zero names and contribute only vernaculars, type material or references.

### 5. `metrics()` — Statistics
- **`buildSectorMetrics()`** — updates each merge sector's import metrics with final counts (post-consolidation)
- Parent class: rebuilds overall dataset statistics

### 6. `index()` — Elasticsearch
Indexes all name usages for search.

### Failure and cancellation
- A release that fails or is cancelled deletes the datasets it created: the new release (failed ones only with
  `deleteOnError`) and the temporary project, whichever of the two it was working on. A dataset that cannot be deleted is
  logged and does not hide the original error.
- Cancelling the release while it merges a sector cancels the release, it does not go on with the next sector.
- An error writing the id reports while the stable ids are assigned fails the release, as the remaining usages would
  otherwise be released with temporary ids.

## Stable IDs shared with base releases

[`IDENTIFIER.md`](IDENTIFIER.md) describes the identifier rules for data users; this section covers only what is
specific to extended releases.

All releases of a project, base and extended, draw their IDs from one archive (`name_usage_archive`).
`XIdProvider` removes the IDs of the base release from its pool, so an extended release never takes over a base
release ID. The next base release (`ProjectRelease` → `IdProvider`) however sees every archived ID, including those
only ever issued in extended releases to names merged from other sources.

An ID only ever issued in an extended release is **junior** to one a base release has used: it loses any tie the
evidence left, see `IdCandidate`. That is what stops a duplicate merged from another source from taking over an old
base release ID, while still letting a name that moves from the extended release into the base release keep its ID -
an XR-only ID is never ruled out, it only ranks below. Releases missing from the release list, e.g. deleted or private
ones, never count as extended releases.

This replaced an `XR_ONLY_PENALTY` of 7 points subtracted from a flat score, sized to exceed the 6 points an
authorship match was worth. That penalty compensated for the archive keeping the *first* version of every ID, so an
old base release ID often carried an authorship its name had changed since and lost to a younger duplicate carrying
today's.

## Key Classes

| Class | Role |
|-------|------|
| `XRelease` | Orchestrator — extends ProjectRelease |
| `XReleaseConfig` | Config: consolidation flags, blocked names, exclusions, thread counts |
| `TreeMergeHandlerConfig` | Merge config: incertae sedis setup, blocked name patterns |
| `XIdProvider` | Temporary ids during the merge; the batch stable-id pass inherited from `IdProvider` |
| `SyncFactory` | Creates SectorSync instances for release-mode merging |
| `SectorSync` | Executes a single sector merge (tree traversal + matching) |
| `TreeMergeHandler` | Per-usage merge logic: match, create/update, apply decisions |
| `UsageMatcher` / `UsageMatcherFactory` | Name matching against existing dataset |
| `HomotypicConsolidator` | Post-merge basionym grouping and deduplication |
| `SectorPriority` | Resolves conflicts: lower priority number = higher authority |
| `TreeCleanerAndValidator` | Tree validation, issue flagging, metrics building |
| `IssueAdder` | Writes issues to VerbatimSource records |
| `IdProvider` | Base class for stable ID mapping across releases (`NameIdentity` evidence + `IdCandidate` ordering) |

## Configuration (XReleaseConfig)

Key options loaded from the project's `XRELEASE_CONFIG` setting URI:

| Option | Default | Purpose |
|--------|---------|---------|
| `failOnSyncErrors` | true | Abort release on any sector sync failure |
| `homotypicConsolidation` | true | Enable basionym grouping |
| `homotypicConsolidationThreads` | 4 | Thread count for consolidation |
| `misspellingConsolidation` | true | Detect/fix misspellings per family, or family-less subfamily, tribe or genus |
| `numeralEpithetCorrection` | true | Write out numerals in the epithets of merged zoological names in Latin (ICZN Art. 32.5.2) |
| `flagDuplicatesAsProvisional` | true | Mark lower-priority homonyms as provisional |
| `removeEmptyGenera` | true | Remove genera with no species after merge |
| `sourceDatasetExclusion` | null | Dataset keys to exclude from publisher sectors |
| `baseSourceBareNames` | false | Temporary: read the unavailable bare names of the base release's sources before merging |
| `unavailableNamesMaxRank` | `SPECIES` | Highest rank of the unavailable bare names that block merged names, all ranks if `null` |
| `basionymExclusions` | empty | Epithet exclusions per group name (family, or family-less subfamily, tribe or genus) |

Names and issues to exclude from the merges are not part of this config: they are sector profile settings
(`blockedNames`, `blockedNamePatterns`, `issueExclusion`), usually in a merge only profile, see
[SECTOR-SETTINGS.md](SECTOR-SETTINGS.md). For anything that has to tell an author from a rank marker, prefer a typed
check in code over a pattern.

### Always-on filters

Independent of the config, `TreeBaseHandler.ignoreUsage` drops these from every sector - merge,
attach and union alike - counting them under an `IgnoreReason` in the sector import metrics:

| Filter | IgnoreReason |
|--------|--------------|
| Cultivars (cultivar epithet, `CULTIVARS` code, or a cultivar rank) | `INCONSISTENT_NAME` |
| Parsable but indetermined names, e.g. `Panthera sp.` | `INDETERMINED` |
| Names whose *authorship* is only an indetermination marker, e.g. `Berkeleyia` + `sp.` | `INDETERMINED` |

The last one exists because sources - Plazi treatment archives above all - supply the marker in their
own authorship column while the scientific name stays a clean genus. Such a name parses without any
issue and is not `isIndetermined()`, so it needs its own check (`NameValidator.isIndetAuthorship`),
which also raises `Issue.AUTHORSHIP_INDET_MARKER` at import time. See
[backend#1510](https://github.com/CatalogueOfLife/backend/issues/1510).

An indetermination marker reaches a merge in three shapes, and each is stopped somewhere else:

| Shape | Example source fields | Stopped by |
|-------|----------------------|------------|
| whole string | `scientificName = Panthera sp.` | the name parser types it `INFORMAL` + `INDETERMINED` |
| split authorship | `scientificName = Berkeleyia`, `authorship = sp.` | `NameValidator.isIndetAuthorship` in `ignoreUsage` |
| atomised epithet | `genericName = Scoloplos`, `specificEpithet = sp. 1` | `NameInterpreter` letting the parsed type beat the atoms |

The third shape is the one Plazi ColDP archives use most. `PREFER_NAME_ATOMS` has the interpreter
build the name from the atoms and stamp it `SCIENTIFIC`; the reconstructed label is re-parsed only as
a sanity check. That check used to adopt the parsed name only when its type was *unparsable*, so an
`INFORMAL` verdict - which is parsable - was discarded and the name stayed `SCIENTIFIC` with
`specificEpithet = "sp. 1"`. It now adopts the parsed name whenever the parser disagrees with the
type the atoms assumed, which lets both the `SECTOR_NAME_TYPES` filter and the `INDETERMINED` filter
above do their job. See [data#1568](https://github.com/CatalogueOfLife/data/issues/1568).

Merge sectors drop two more things in `TreeMergeHandler.ignoreUsage`:

| Filter | IgnoreReason |
|--------|--------------|
| Unranked names, unless they are OTU style codes like BOLD BINs or UNITE SH codes (`IDENTIFIER`) | `RANK` |
| Ranked names of type `OTHER`, unless they carry the `VIRUS` code | `NAME_OTHER` |

The first used to exempt `OTHER` too, which is how name-parser v4 typed OTU codes. Every source merged
today stores them as `IDENTIFIER`, and all the exemption still let through were unparsable synonyms
like `R ogas eurinus` or `A[mpelis] rufaxilla`, 246 of them in the September 2026 COL XR. It holds
whatever the sector's `nameTypes` say.

The second applies unless the sector itself lists `nameTypes`, and a `REVIEWED` decision
overrides it. Name types a sector inherits from a profile do not count: COL's "Project defaults" profile lists `other`
for every sector, which kept the filter from ever firing until [#1636](https://github.com/CatalogueOfLife/backend/issues/1636).
`SectorRunnable` keeps the resolved setting sources for that. Viruses are exempt because the parser types every virus name `OTHER` and sets the
`VIRUS` code. Everything else of type `OTHER` is a string the parser could not understand, like
`0` or `=Papilio dorylas Denis & Schiffermüller, 1775`. Creating one does harm beyond the junk name:
a merged match below it patches the classification of the existing base usage, so TaiCOL's family
`0` pulled the Species Fungorum genus *Yamadazyma* below itself. The children of a dropped name attach
to its closest matched ancestor instead. See [data#1730](https://github.com/CatalogueOfLife/data/issues/1730).

### Unavailable bare names

Off unless the project has the setting `UNAVAILABLE_BARE_NAMES` on ([#1604](https://github.com/CatalogueOfLife/backend/issues/1604)).

Curated sources list names they know to be unavailable as bare names, names without a usage, with a nomenclatural
status of `not established` (a nomen nudum above all) or `rejected`. With the setting on, every sector sync copies
those of its source that have an authorship into its target as bare names of the sector, with their names index match,
verbatim source and published in reference. A source with several sectors has them copied by the first of its sectors
that is synced. Releases and the editors' orphan removal keep them, so the base release passes those of the base
sources on to the extended release, which adds those of each merge source as it merges it.

A merge then does not create a taxon whose name is such a bare name (`TreeMergeHandler.blockingUnavailableName`), if
the bare name

- belongs to another sector whose source is at least as trusted as the merged one (`SectorPriority`: attach and union
  sectors before merge sectors, those by priority),
- has the same rank, and
- has an equal authorship (`AuthorComparator`) and, if both have a year, the same year, or the merged name has no
  authorship. An author often validated his own nomen nudum a year or more later: *Ptychodus* Agassiz, 1836 does not
  block *Ptychodus* Agassiz, 1837.

Neither gets through if the source of the bare name also has an available name of the same names index id and rank:
by the same author and year if the merged name has an authorship, otherwise any, a homonym an authorless name cannot
be told apart from. IRMNG lists *Ptychodus* Agassiz, 1837 as accepted next to its nomina nuda of 1835 and 1836.

The merges of an extended release only use the bare names of rank `unavailableNamesMaxRank` or below, species by
default. Sources flag mostly genera as unavailable, often nomina nuda of genera that were validated later or names
excluded from the group of the source, and a blocked genus takes all its species with it: a single nomen nudum of
IRMNG removed the moth genus *Ypsolopha* Latreille, 1796 and its 94,000 GBIF occurrences from the draft XR 317066.
Project syncs use all ranks.

The taxon is skipped with its descendants and counted as `IgnoreReason.UNAVAILABLE_NAME` in the sector metrics, the
descendants as `IGNORED_PARENT`. Synonyms and matches to existing usages are never blocked, and neither are attach and
union syncs. All unavailable bare names of the target are kept in memory by their names index id (`UnavailableNames`),
loaded once for an extended release and shared by its merges through `TreeMergeHandlerConfig`.

Bare names have no stable identifier, see [IDENTIFIER.md](IDENTIFIER.md).

### Uninomials with the suffix of another rank

A uninomial whose ending stands for another rank in its code than the one its source gives it, the
`RANK_NAME_SUFFIX_CONFLICT` of `NameValidator.suffixRank`, is matched a second time at the rank of its suffix if it finds
no match at its own. If the project has the name at that rank, the source name is taken to be that name: it is neither
created nor used to update it, its children attach there and its synonyms are dropped. It counts as `RANK_SUFFIX` in
the ignored names of the sync. ZooBank's genera *Callianopsidae* and *Alvinocaridinae* are the family and subfamily of
those names, the synonym genera *Pteridaceae* Reichenb. and *Tectariaceae* Lellinger of source 2004 the family synonyms
of WFO. Without such a name the suffix decides nothing: `-ina` and `-ini` end many zoological genera, and 12,243 of the
16,898 names flagged in COL26.11 XR are genera. For the same reason only a family or subfamily found that way is taken
on its name. Any other rank, a tribe, subtribe or superfamily, needs an equal authorship or, if one of the two has none,
a shared family (for a superfamily, a shared order): the clearwing moth genus *Melittina* Le Cerf, 1917 is no bee
subtribe *Melittina*. See
[data#1920](https://github.com/CatalogueOfLife/data/issues/1920) and
[the design record](2026-12-03-suffix-rank-merge-match.md).

### Genus homonyms

Two genus usages sharing a canonical name but carrying **different authorship** are decided by lineage
in `UsageMatcher.filterCandidates`, not by the family rank alone:

1. Compare the two classifications at the **lowest rank they share between FAMILY and ORDER**
   (`UsageMatcher.isEvidenceRank`). Equal there means one and the same genus published under another
   author citation - the candidate is kept and, being the only survivor, becomes a `snap` match: reused
   as the parent for the incoming children, never updated, so the target keeps its own authorship.
   Different there means real homonyms and the candidate is dropped, which creates a second genus.
2. Sharing no rank in that window leaves it to the **taxonomic group**: a disparate `TaxGroup` still
   means different taxa, so a new genus is created.
3. If the groups do not contradict each other either, the merge is genuinely undecidable. The name is
   then **skipped together with its whole subtree** rather than inserted - a fabricated duplicate genus
   splits the species of a real one across two entries, which is worse than omitting one source's copy.
   `TreeMergeHandler` logs a warning and counts it under `IgnoreReason.AMBIGUOUS_HOMONYM` in the sector
   import metrics; descendants are counted under `IGNORED_PARENT`. Watch that counter after a release -
   it is the only measure of what the skip cost.

The window exists because family is the best indicator but is regularly absent: Flora e Funga do Brasil
files its fungal genera straight under the order, which is what produced a duplicate *Amanita* in the
2026-09 XR ([data#1718](https://github.com/CatalogueOfLife/data/issues/1718)). Above ORDER the evidence
is too thin to act on - every beetle genus shares a kingdom with every other one. It is deliberately the
lowest *shared* rank rather than the lowest *agreeing* one (`lowestClassificationMatch`): *Mycetochara*
in Tenebrionidae and in Staphylinidae agree at ORDER, and letting that stand in for the conflicting
FAMILY would merge two genera that are genuinely different.

Species and below are untouched by this and keep the stricter rule that authorship must compare EQUAL -
two same-named species in one genus are classic homonyms. See `txtree/genushomonyms/readme.md` for the
worked scenario.

#### Homonyms without authorship or classification

The rules above need an authored incoming genus. Two other paths reach a genus homonym with no authorship to compare:
a source genus without authorship, and the implicit genus `TreeBaseHandler.createImplicit` looks up for a species
that came with nothing but its genus name (ZooBank, single paper datasets). For those:

- **No guessing between homonyms.** When nothing - authorship, the shared ranks, the taxonomic group of the incoming
  name, the name itself over its misapplications, a single accepted name among synonyms or synonyms of one accepted
  name - told the remaining candidates apart, the matcher only falls through
  to its tie breaks (the deepest classified candidate, then the first) for duplicates of one name: every candidate
  has an authorship, no two of them compare DIFFERENT and none belong to disparate `TaxGroup`s. Anything else, at any
  rank, is no match flagged as an unresolved homonym. The merge skips such a name with its subtree as
  `AMBIGUOUS_HOMONYM`; for an implicit genus or species that means the name that needed it. Without an authorship a
  homonym cannot be told from a duplicate, so an authorless duplicate in the project costs the source name and its
  subtree: a duplicate in COL is bad, a false merge is worse. The tie breaks are stable: candidates are ordered by id,
  where the order of the in-memory store used to follow a hash set and flipped the pick between releases. See
  [#1651](https://github.com/CatalogueOfLife/backend/issues/1651).
- **A group for the whole source.** The lowest group shared by the source dataset's `taxonomicGroupScope` serves as
  the group of a merged name whose own classification yields none or only eukaryotes (`UsageMatcher.queryGroup`).
  The dataset title is not used: a paper on the disease of a grass names the grass.
- **Placement conflicts.** A source genus flagged with `Issue.PLACEMENT_CONFLICT` (below) is matched without its
  source classification, which is cut off for its descendants too (the `marked` parent). A single project genus of
  that name - or a group of candidates one lineage tie break picks from - takes it as a `snap`, so its species attach
  there and nothing of the project genus is updated. Without one the genus is skipped with its subtree, counted
  under `IgnoreReason.PLACEMENT_CONFLICT`. It is never created under the source's parents.

#### Placement conflicts

Literature sources regularly file a genus under the classification of the paper's subject rather than its own: a
fungus under the plant family of its host, a parasite under its vector, a feather mite under its bird. Merged as is,
such a genus attracts every later species of that name into the wrong kingdom.

`PlacementChecker` judges the accepted genera of a source against reference checklists, by default the latest public
COL release and IRMNG (`importer.placementReferences: [3LR, 2007]`, empty disables it). Their genera are pooled: a
genus is flagged with `PLACEMENT_CONFLICT` on its verbatim record only if its group in the source is disparate to the
group of *every* genus of that name in *any* reference. It stays silent whenever the evidence is thin: a source group
of eukaryotes or none, a genus no reference holds, a reference genus without a known group, or an authored source
genus whose authorship differs from every reference genus - a homonym the references lack.

Pooling is what makes the flag trustworthy. Replayed on 500 random article datasets (1,458 accepted genera), COL
alone flagged 4 genera, all of them real genera COL happens to lack, e.g. the fossil bovid *Duboisia* Stremme. With
IRMNG pooled in only 1 remained, while all the misplacements reported in #1608 were still caught - *Trouessartia*
under birds only thanks to IRMNG, as the COL base release lacks the genus. IRMNG alone would be no better than COL:
it lacks cicada genera and the wasp *Platygaster* Latreille. A reference that cannot be resolved or has no matcher is
left out.

- Every import runs the check while it inserts the usages; missing references only weaken or skip it.
- `PlacementCheckJob` runs it on a dataset already imported - `POST /admin/placement-check?datasetKey=` or
  `?datasetType=ARTICLE` for all public external datasets of a type - replacing the earlier flags, recounting the
  issues of the latest import and reindexing the genera concerned. Unchanged sources skip their reimport, so this is
  how existing datasets get flagged.
- `GET /dataset/placementConflict?minRatio=0.1&minConflicts=1&type=` lists the public external datasets whose latest
  import flagged at least that share and that number of its accepted genera, highest share first. As only accepted genera are ever flagged, the
  share is the import's `PLACEMENT_CONFLICT` issue count over its accepted `GENUS` count, both from the import
  metrics. It is the list to send to data publishers like Plazi. Asked for `text/csv` or `text/tab-separated-values`,
  or as `placementConflict.csv` / `.tsv`, it answers all rows unpaged with a header row.

See `txtree/placementconflict/readme.md` and [#1608](https://github.com/CatalogueOfLife/backend/issues/1608).

## Known Issues / Technical Debt

1. **Dead code**: `synonymizeMisspelledBinomials()` (line ~675) is never called. Despite its javadoc it does not synonymize misspellings but is a verbatim copy of `flagDuplicatesAsProvisional()`. Should be removed.
2. **Unimplemented**: `cleanImplicitTaxa()` only logs a warning — placeholder for future work.
3. **Typo in mapper**: `detectParentSynonyms` method name has a typo (should be `detectParentSynonyms`).
4. **Double semicolons**: Lines 148, 239 have `;;` — cosmetic.
5. **Misspelling ties**: in misspelling consolidation two names from the same merge source are equally trusted, yet one of them is still synonymized - the one sorting later. Two distinct species of one author one letter apart, e.g. *Aus bus* L. and *Aus cus* L., are lumped that way.
6. **`newDatasetKey` dual use**: The field is temporarily reassigned to `tmpProjectKey` during `prepWork()` (line 180) and restored later (line 210). This implicit state mutation makes the code fragile and hard to follow — methods called between these lines must be aware which dataset `newDatasetKey` currently refers to.
