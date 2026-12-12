# Hierarchy Sync

The aim is to provide a service for projects to delegate the management of the higher classification of names to another target project or external dataset.
In case of projects, which I see as the main targets, we never sync directly with the target project but the latest public (X)Release that exists at the time of syncs.
The project will only sync genera, species and lower taxa using the existing life.catalogue.assembly.SectorSync infrastructure.

Synced name usages are expected to already carry identifiers from the target dataset if they can be matched.
With these it should be possible to figure out which higher taxa need to be carried over from the target taxonomy.

As the target taxonomy might be much larger than needed to organise small datasets, the hierarchy sync should only copy over a subset of the target taxonomy:
 - the entire parent classification of the corresponding project name usage for each name usage in the project (upwards sync)
 - change the status of a name usage in the project according to the target taxonomy, i.e. an accepted name in the project might become a synonym or vice versa
 - copy the entire synonymy of all accepted taxa in the project as a last step once we have established the final taxonomic status for each (controlled by the sector's `copySynonyms` setting, on by default)
 - fold an autonym the project does not have into its species, which takes the synonyms of the autonym (controlled by the sector's `foldAutonyms` setting, on by default)
 - give the matched project names above genus the rank of the target, tracking the target as a `RANK` secondary source
 - optionally enrich the authorship of matched project names from the target (controlled by the sector's `authorshipUpdate` setting), tracking the target as an `AUTHORSHIP` secondary source

The hierarchy sync process must be repeatable, i.e. data from previous syncs must be removed (identified via sectorKey) first.

I am uncertain if we need to watch out for creating duplicates and rather merge existing names in the project in some cases. Having no higher classification in the project prevents this mostly,
but on the genus level we might still have problems.

---

# Pipeline Documentation

The remainder of this document is the implementation reference for the hierarchy sync pipeline,
following the conventions of [`XRELEASE.md`](XRELEASE.md).

## Architecture Overview

A hierarchy sync is modeled as a `life.catalogue.api.model.Sector` with **`Sector.Mode.HIERARCHY`**
living on the project. The sector carries:

| field | meaning |
|---|---|
| `datasetKey` | the project that delegates its higher classification |
| `subjectDatasetKey` | the configured target dataset (project, release or external) |
| `useXRelease` | when the configured target is a project, pick its latest X-Release vs latest plain Release |
| `mode = HIERARCHY` | distinguishes from ATTACH / UNION / MERGE |
| `id` | the sectorKey tagged on every record produced by the sync |

Records produced by the sync (imported taxa of genus rank or higher, accepted taxa below genus imported
so a project name can be demoted to them, and the synonyms copied for all of these) carry that
`sector_key` and `sector_mode = HIERARCHY`, so a previous run is wiped through the standard
`SectorProcessable.MAPPERS` deletion path before a new one starts. Project usages that were merely
*rewired* (parent_id or status updated) are not tagged — that keeps user data outside the sector's
deletion footprint.

## Pipeline Steps

The sync extends `SectorRunnable`, so it goes through the usual
`PREPARING → DELETING → INSERTING → MATCHING → INSERTING → ANALYZING → INDEXING → FINISHED`
state machine. The HierarchySync-specific work happens in `doWork()` across four passes followed
by three semantic phases.

### 0. `init()` — Target resolution

`HierarchySync.init()` resolves the effective source dataset:

- if `sector.subjectDatasetKey` is of origin **PROJECT**, calls
  `LatestDatasetKeyCache.getLatestRelease(projectKey, sector.useXRelease)`. Throws
  `NotFoundException` if no public release of the requested kind exists.
- if it is **RELEASE**, **XRELEASE**, or **EXTERNAL**, used as-is.
- any other origin is rejected with `IllegalArgumentException`.

The resolved key is stored in `sourceDatasetKey` and used by every subsequent pass. It is also written
into `verbatim_source.source_dataset_key` for every usage the sync inserts, which is the only record of
which release was read — the sector keeps naming the configured project, and `sector.dataset_attempt`
holds that project's attempt.

### 0b. What a release records as the source

The project's sector keeps pointing at the project: that is the configuration, and it has to keep
resolving to the latest release on the next sync. The copy in a **release** is a historical record
instead, so `SectorMapper.copyDataset` swaps a PROJECT subject for the release that was actually read,
recovering it from `verbatim_source` and taking `dataset_attempt` from that release as well. Both have
to move together — a release's attempt never changes, so the two stay equal and
`DatasetSourceMapper.listProjectSources` reads live metadata rather than looking for an archived copy
of the project, which `dataset_archive` never holds (only `PgImport` writes it, for reimported
external datasets). A release therefore cites the concrete (X)Release, with its DOI and version,
rather than the moving project. A sector without such provenance keeps its project subject.
See [`2026-09-05-release-source-provenance.md`](2026-09-05-release-source-provenance.md).

### 1. `deleteOld()` — Wipe previous run

Calls `SectorProcessable#deleteBySector(DSID)` on every mapper in `SectorProcessable.MAPPERS`,
deleting in the order required by foreign keys (vernacular → distribution → media →
species_interaction → taxon_concept_rel → treatment → taxon_property → name_usage → name → reference →
verbatim_source). Anything tagged with this sector's id from a previous run is gone before phase 1 starts, so the
sync is repeatable.

### 2. Phase 1 — Upward classification copy

Implemented as four passes inside `syncHigherClassification()`:

#### 2a. `discoverMatches`

Streams every project usage via `NameUsageMapper.processDataset(projectKey, null, null)`. For each
usage, scans `NameUsageBase.identifier` for entries whose scope (resolved via
`IdentifierScopeResolver.resolve(sourceDatasetKey)`) matches the target and takes the first id that
still resolves in the source. Matches populate the in-memory maps used by phases 2 to 4:

- `projectMatches: projectId → targetId`
- `projectStatuses: projectId → TaxonomicStatus`

Usages already tagged with this sector's key are skipped defensively.

A source id is matched by **one** project usage only. Sources hand the same id to more than one name: Archis gave
the synonym *Acanthocardia echinatum* the id of its accepted *A. echinata*, and letting both follow the source
promoted the synonym, leaving two accepted names
([backend#1593](https://github.com/CatalogueOfLife/backend/issues/1593)). Among several claimants, the winner is,
in this order:

1. the usage carrying the source usage's own name;
2. the one whose status agrees with the source;
3. an accepted one;
4. the smallest id.

Two kinds of losers are one taxon with the winner and **follow** it (`sharedIdFollowers`): once phase 2 has
realigned the winner, they become synonyms of the accepted name the winner resolves to.

- An **accepted name whose own synonym wins the id**. The Archis source gives *Holostaspella ornatus* and its synonym
  *Holostaspella ornata* the id of COL's accepted *Holostaspella ornata*. The synonym carries the source's name, wins
  and is promoted, and the accepted name stayed accepted next to it
  ([checklistbank#1770](https://github.com/CatalogueOfLife/checklistbank/issues/1770)).
- **Another copy of the winner's name**: the same names index id, and nothing `NameIdentity` finds contradicting in
  rank, authorship, code or misapplication. ArchisPlants lists the genus *Calammophila* next to × *Calammophila*,
  both identified as COL's synonym × *Calammophila* Brand, and *Pastinaca sativa* subsp. *urens* both as an accepted
  subspecies and as a synonym of the species. One copy was realigned and the other stayed where it was
  ([backend#1720](https://github.com/CatalogueOfLife/backend/issues/1720)). The names index id only knows the canonical
  name, so the identity check keeps apart homonyms that one wrong id joins, *Morus* L. and *Morus* Vieillot.

Any other loser is left as it is: it is not rewired, realigned or enriched, and it is not matched by name either. Such
a usage is identified, only not uniquely, and the name match took 12 informal groups of *Prunus domestica* subsp.
*insititia*, which carried the id of their subspecies, out of it and into the genus. Since those groups are matched with
the names index id of their whole name at import, they no longer get the id at all.

The sync reports all shared identifiers in one warning that lists every id with the names carrying it, the winner
first. There is no other place for an editor to look them up.

> Identifiers on `Name` are intentionally **not** consulted — only `NameUsageBase.identifier`.

Accepted usages without a usable identifier are then matched by name (see
[What the name-match fallback refuses to do](#what-the-name-match-fallback-refuses-to-do)). An
`EXACT` or `VARIANT` match that the matcher did not snap, to a source usage no other project usage
claimed, is **as good as an identifier**: it joins `projectMatches` and therefore goes through phases
2 to 4, and phase 1 adds the source identifier to the usage once the rewiring is done. Without that
identifier a usage demoted to a synonym would be lost on the next run. All other accepted name matches
are used for placement only.

A placement moves a usage below an **anchor**: the usage a `HIGHERRANK` match returned, otherwise the closest
taxon of the match's classification that is a genus or higher and ranked above the usage itself. The
classification of a matched synonym starts with its accepted name, so a genus matching a source synonym was
placed below the accepted genus, *Hierochloë* below *Anthoxanthum*; it goes below the family now.

Only a usage that **has no place yet** is placed (`needsPlacement`): one at the root, below a container without
a rank, below a parent ranked above the anchor, or below an import of the previous run, which has to come back.
A parent ranked like the anchor or below it is the project's own classification and stays. Every name matched
usage used to be moved below the genus the match offered, wherever it sat: the Archis release 317057 had 14
sections of *Carex*, *Ranunculus* and *Juncus* taken out of their subgenus and the subspecies of *Lamiastrum
luteum* taken from their species. A usage that is not moved is not flagged either.

Synonyms are name matched only when every source identifier they carry went stale. That is what a name
the sync demoted looks like once the source reissues the synonym it was identified as: the accepted it
was demoted to was an import of the previous run, `deleteOld` removed it, and nothing imported it again,
so the name was left a synonym without an accepted name. It is matched with the classification of its
parent - the project's, or if the parent was one of the deleted imports, the source classification of
the taxon that import stood for (`previousSourceIds`). An `EXACT` or `VARIANT` match, not snapped and to
a source usage nobody claimed, joins `projectMatches` like an identifier match and gains the current
identifier; anything else is left to the dangling parent repair at the end of the sync. Synonyms without
any source identifier are never name matched.

#### 2b. `collectAncestors`

For each match walks the source classification from the lazily filled `UsageCache` - the matched usage
first, then its parents up to the root. Ancestors of rank `GENUS` or higher are unioned into a single
map to import. The chain is recorded for rewiring only for usages that are accepted **both** in the
project and the source; a project usage the source has as a synonym is left to phase 2, which demotes
it. Moving it under the ancestors of its source accepted first is what put *Gyraulus crista* into the
genus *Armiger* ([backend#1582](https://github.com/CatalogueOfLife/backend/issues/1582)).

When the matched source usage is a synonym whose accepted taxon is ranked below genus and matched by no
project usage, that **accepted taxon is imported as well**, together with its source ancestor chain.
This applies to a project usage that is accepted (to be demoted) as much as to one that is a synonym
already - which is what a demoted usage is on the next run, after `deleteOld` removed the accepted it
pointed at. An infraspecific accepted taxon brings the accepted taxa between it and its species, the
species included, unless the project holds them. It used to go right into the genus: 45 of the 56
`PARENT_SPECIES_MISSING` issues of the Archis release 317046 were such imports, *Argentina anserina*
subsp. *anserina* among them. The species brings nothing else: its other infraspecific taxa are not imported.

**Autonyms the project does not have** are folded into their species while the setting `foldAutonyms` is on, the
default ([backend#1720](https://github.com/CatalogueOfLife/backend/issues/1720)). COL keeps the synonyms of a species
with subspecies on its autonym: *Rhysotritia ardua* is a synonym of *Acrotritia ardua ardua*. A project listing species
only, like Archis, would otherwise import the autonym to demote its *Rhysotritia ardua* to, and its species would get
none of the synonyms. So when the accepted taxon of the matched synonym is an autonym the project lacks, the walk
starts at the taxon the autonym is folded into: the first one above it that is no such autonym, if it is a species or
below - the species, or the subspecies of a variety autonym. An autonym is in the project when a project usage is
matched to it or the sync imports it. A project name of infraspecific rank does not fold: *Rhysotritia ardua ardua*
still brings *Acrotritia ardua ardua*, and with it in the project every other name follows COL's placement. Neither the
autonym nor any other infraspecific taxon becomes a synonym of the species. Autonyms are told by their parsed name,
read from the source.

An accepted source taxon of **any rank** that a project synonym is matched to is collected too, for one purpose:
to promote that synonym in 2c, before anything is placed below the taxon. Phase 2 would promote it anyway, but
until then phase 1 resolved the source taxon to the accepted name the synonym still had, which is often the very
name that becomes its synonym. Archis has *Clausilia parvula* with the synonym *Clausilia rugosa*, COL has
*Clausilia rugosa* with the subspecies *Clausilia rugosa parvula* and *Clausilia parvula* as a synonym of that
subspecies. The subspecies was imported below *Clausilia parvula*, the demotion to it then closed a cycle and was
skipped, and release 317057 kept *Clausilia parvula* accepted at the root with a COL subspecies below it. A taxon
collected for nothing but such a promotion (`promotionOnly`) is never imported as a copy and never made a root:
if the synonym cannot be promoted in 2c, phase 2 tries again and reports it.

#### 2c. `insertAncestorsTopDown`

Inserts the collected ancestors parents-before-children using a **topological sort over
`parent_id`** — rank-ordinal sorting is unreliable because UNRANKED and OTHER have the highest
ordinals despite sitting anywhere in the tree.

The loop pulls every taxon whose `parent_id` is null *or* whose parent is no longer in the pending
set (already inserted, or never in the required set), inserts that batch via
`CopyUtil.copyUsage(...)`, and repeats. If a round produces no insertable taxa we log a parent_id
cycle warning and skip the rest rather than spin forever.

For each insertion:

- `Taxon.sectorKey` and `Taxon.sectorMode` set to this sector's id and `HIERARCHY`; the same
  values are propagated to the `Name`.
- `parent_id` resolves to the new project id of the parent ancestor (or `null` if the parent is
  not in the imported set, making this ancestor a new project root).
- Reference linkage is dropped (`ref → null`) and no extension entities are copied.
- A target-dataset identifier (`new Identifier(targetScope, originalTargetId)`) is appended to the
  new project usage via `NameUsageMapper.addIdentifier(...)` so future runs can match by id.
- The copied name is matched to the names index and its `name_match` row is written, tagged with the
  sector like the name, so `deleteOld` removes it with the name. A release only gives usages with a names
  index match a stable id: without it every import kept its random project id in each release, 25,580 of
  27,693 usages of EEACOL 26.10 ([data#1885](https://github.com/CatalogueOfLife/data/issues/1885)). The
  match also makes the import visible to the project's postgres usage matcher.

The map `targetToProject: targetAncestorId → newProjectId` is built as a side effect and shared
with phases 2 and 3.

An imported accepted taxon below genus waits until no ancestor on its source chain is pending, as its
direct source parent (a species or subgenus) is usually never collected. It is placed under the
closest ancestor on that chain the project holds. Before importing anything the sync looks for an
equivalent accepted project usage (by identifier, then by name and rank) and reuses it; a project usage
that phase 2 is about to demote is never reused as its own accepted.

The name lookup has to tell homonyms apart, genera included. It queries the project matcher with the
source classification of the ancestor, so the matcher's taxonomic group veto applies, and it never reuses
a project usage that is identified as another source taxon already. Matching the bare name let the
Archis project's plant genus *Morus* stand in for COL's bird genus *Morus* Vieillot, so the promoted
gannet *Morus bassanus* went among the mulberries, and the linnet *Linaria cannabina* into the toadflax
genus *Linaria* ([checklistbank#1762](https://github.com/CatalogueOfLife/checklistbank/issues/1762)).

A taxon to import that a project **synonym** is identified as is not imported: the synonym is promoted in
place, under the taxon's project parent and with its source status, unless that move would close a cycle.
Every taxon collected here is accepted in the source, so phase 2 would promote that synonym anyway. Before,
the dedup resolved the synonym to its accepted - which phase 2 then demotes - and imported a copy of the
taxon next to the promoted synonym. The Archis project has *Corallorrhiza* Châtel., a synonym in COL, as
accepted and COL's accepted *Corallorhiza* as its synonym, identified as the COL genus, and ended up with
two accepted *Corallorhiza*, each carrying the same copied synonyms. Phase 2 then finds the promoted usage
accepted on both sides and demotes the former accepted to it, moving its species along.

#### 2d. `rewireProjectParents`

Calls `NameUsageMapper.updateParentId(...)` for every matched project usage that is accepted in the
project and the source, re-anchoring it under the closest ancestor the project now holds. Synonyms and
usages the source has as synonyms are not rewired in this pass; phase 2 handles them. Afterwards
promoted name matches receive the source identifier.

Each move is checked with `wouldCreateCycle(...)` first, the same guard phases 2 and 5 use. Two
usages of this pass can otherwise be rewired onto each other — each move legal on its own, together
closing a 2-cycle — and the reindex at the end of the sync would then walk that cycle. Blocked moves
are logged and counted as `cycle-blocked`.

### 3. Phase 2 — Status realignment

`realignStatus()` iterates `projectMatches` twice, promotions first, and for each pair loads the
target usage to compare statuses. Promoting first matters for inverted synonymy: the accepted a
demotion needs may only exist as a project synonym that is about to be promoted. Decisions:

| project | target | action |
|---|---|---|
| accepted | accepted | no-op (phase 1 already rewired) |
| accepted | synonym | demote — `updateParentAndStatus(projectId, projectEquivOf(target.parentId), target.status)` |
| synonym | accepted | promote — `updateParentAndStatus(projectId, projectEquivOf(target.parentId) ?? nearest project ancestor, target.status)` |
| synonym | synonym | retarget the synonym's accepted parent (and align subtype if it differs) |

`projectEquivOf(targetId)` first checks `targetToProject` (newly imported ancestors, including
accepted taxa below genus imported for exactly this purpose) and falls back to a lazily-built reverse
of `projectMatches`. A parent that is an autonym folded into its species (see 2b) resolves to the species. If
neither resolves, the project usage is left untouched - we'd rather skip a record than orphan it. Such demotions and promotions are logged at WARN, counted separately, and
summarised with a few example names as a warning of the sector sync.

A promotion whose source parent has no project equivalent walks up the source classification to the
nearest ancestor the project has. Phase 1 imports no taxon between genus and species, so a source parent ranked
subgenus is never in the project: COL has *Pitymys subterraneus* as a synonym of *Microtus
(Terricola) subterraneus*, and a project with the two inverted kept them inverted, the promotion
skipped and the demotion then blocked as a cycle. The project's *Microtus subterraneus* now goes into
the genus *Microtus*.

A demoted usage takes nothing with it. Before it is demoted, all its synonyms and children - of any
sector - move to its new accepted name, because a synonym can have neither. Left
behind they were synonyms of synonyms and accepted names under a synonym, which no read of the usage
can map ([backend#1689](https://github.com/CatalogueOfLife/backend/issues/1689)). Accepted children
keep their names, so the species of a demoted genus end up in another genus (*Eupagurus bernhardus*
under *Pagurus*). Such a child is flagged `PARENT_NAME_MISMATCH` right away, the same issue the release
raises for it: a binomial whose genus differs from a genus parent, or a trinomial whose species differs
from a species parent. Like `MATCHING_HIGHERRANK` the flag goes on the usage's verbatim source, or on
a new sector-less one if it has none.

The one exception is a demotion to an **ambiguous synonym**: its accepted name is only one of the
taxa the name covers, so only its synonyms move there and its accepted children stay in the demoted
usage's old parent. COL has the class Entognatha as an ambiguous synonym attached to Protura, and the
order Collembola does not belong into the class Protura.

After both passes the usages that lost a shared identifier to their own synonym or to another copy of their name
follow the winner (see 2a): each becomes a synonym of the accepted name the winner resolves to now. An accepted one has
its synonyms and children moved there first, a synonym keeps its status and only changes its accepted name. A follower
is skipped while the winner still points at it, when it is a synonym of that accepted name already, or when the move
would close a cycle. The phase log counts them as `followed`.

Each successful update writes back into the in-memory `projectStatuses` so phase 3 can read the
post-realignment status without a re-query.

### 4. Phase 3 — Synonymy copy

The phase does not run when the setting `copySynonyms` is off. The classification and the status of the project names
still follow the source then.

`copySynonymies()` builds the universe of accepted (project, target) pairs:

- every entry of `targetToProject` (ancestors of genus rank or higher, and accepted taxa below genus
  imported for a demotion, all accepted by construction), plus
- every matched project usage whose effective `projectStatuses` value is `isTaxon()` (originally
  accepted, or promoted by phase 2). That includes full name matches.

For each accepted pair, `SynonymMapper.listByTaxon(DSID(sourceDatasetKey, targetAcceptedId))`
returns every synonym of the target's accepted taxon. Synonyms whose target id is already
represented in the project (`projectMatches.values()` ∪ `targetToProject.keySet()`) are skipped to
avoid creating duplicates of usages we already account for. A synonym is also skipped when it has the same name as
the project accepted or one of its current project synonyms. That means the same scientific name, the same rank
(or an unranked one), the same misapplied-ness and no contradicting authorship; a missing authorship does not
contradict, since the project name usually only gains one in phase 4. The id alone does not tell: a project name
demoted in phase 2 is matched to one source synonym and can share its name with another one. The demoted *Chlamys
opercularis*, for example, is matched to *Chlamys (Aequipecten) opercularis*, while the source also lists *Chlamys
opercularis* ([backend#1594](https://github.com/CatalogueOfLife/backend/issues/1594)). Each remaining synonym is copied via
`CopyUtil.copyUsage(...)` with `parent = (projectKey, projectAcceptedId)`, tagged with the sector,
identified back to the source and matched to the names index like an imported ancestor.

A species, or an infraspecific taxon, also gets the synonyms of the autonyms folded into it (see 2b), nested ones
included: *Acrotritia ardua* in Archis gets *Hoplophora ardua* and *Rhysotritia ardua ardua*, which COL has on
*Acrotritia ardua ardua*. They follow its own synonyms, and are skipped like them, and also when the taxon got a
synonym of the same name in this run already.

The synonyms of one source taxon are copied once. A second project taxon standing for the same source
taxon is a duplicate, and is logged instead.

Pre-existing project synonyms are intentionally not touched — they don't carry this sector's key,
so `deleteBySector` won't wipe them on the next run, and any local edits stick.

### 4b. Phase 4 — Ranks above genus and authorship enrichment

`alignHigherRanks()` gives every identified project name above genus the rank of its source taxon, whatever the
settings: the rank of a higher taxon is classification, which is what the hierarchy sector is for. Archis kept
Actinopterygii a class inside the class Osteichthyes, which COL has as a gigaclass in the parvphylum Osteichthyes
([backend#1720](https://github.com/CatalogueOfLife/backend/issues/1720)). Only a definite source rank above genus is
taken, and only onto a project name ranked above genus, the uncertain `SUPRAGENERIC_NAME` included, or without a
rank. A genus and anything below keeps the rank the project gives it. The source is recorded as an `InfoGroup.RANK`
secondary source, like the authorship below. The rank stays when the hierarchy sector is deleted, and a sync of the
sector the name comes from sets the rank of its own source again until the hierarchy sector runs next, which the
release guard asks for anyway.

Then `enrichAuthorship()` copies the authorship of the matched source name onto the existing project
name for every entry of `projectMatches` (regardless of taxonomic status). It is gated by the
sector's `authorshipUpdate` setting (`Sector.AuthorshipUpdate`, `settings.authorshipUpdate` in the sector JSON),
which a sector profile can set as well, see [SECTOR-SETTINGS.md](SECTOR-SETTINGS.md):

| `authorshipUpdate` | behaviour |
| --- | --- |
| `NONE` (default) | phase skipped entirely — authorship never changes |
| `MISSING` | the source authorship is applied only when the project name has none yet |
| `ALWAYS` | the source authorship overwrites the project name's whenever the source has one |

Parsed authorship is copied as the structured combination and basionym authorships, each with its own
sanctioning author and anonymous flag, and the cached string rebuilt via `Name.rebuildAuthorship()`; an unparsed source only contributes its raw
authorship string. The provenance is recorded as an `InfoGroup.AUTHORSHIP` **secondary source** on
the project name's verbatim source (`VerbatimSourceMapper.insertSources(...)`), pointing back to the
source usage. Because the matched names are pre-existing project data **not** tagged with this
sector, they survive `deleteBySector`; any verbatim source created here for a name that lacked one
is left sector-less and the `AUTHORSHIP` secondary source is simply re-pointed on every run
(idempotent).

### 5. `doMetrics()` + `updateSearchIndex()`

Standard `SectorImport` metrics update via `SectorImportDao.updateMetrics(...)`, then the **whole project**
is indexed again with `NameUsageIndexService.indexDataset(...)`. A `SectorSync` indexes its sector only, but
this sync rewires, promotes, demotes, enriches and flags usages of every other sector, and a moved taxon
changes the classification of its whole subtree. Indexing its own imports left the search index of the Archis
project with the parents and status the attach syncs had written, while the database held the COL hierarchy.

The sync writes a job log (`logToFile`), downloadable like that of a release: its phase counters and the list
of shared identifiers are found nowhere else. Other sector syncs write none.

## Triggering

A hierarchy sync runs through the existing sector REST surface. The dispatch lives in
`SyncManager.syncSector(...)` which loads `Sector.Mode` via `SectorMapper.getMode(...)` and routes
HIERARCHY-mode sectors to `SyncFactory.hierarchy(...)`; everything else goes to
`SyncFactory.project(...)` as before. So:

```
POST /dataset/{projectKey}/sector/{id}/sync
```

works for HIERARCHY-mode sectors with no new endpoint. The cancel path
(`DELETE /dataset/{projectKey}/sector/{id}/sync`) and `SectorImport` history work the same way.

### When it has to run

An attach or union sync copies its usages again with the parents and status of their source, which undoes
what the hierarchy sector did to them. The hierarchy sector therefore has to be synced **after** them.

- **Sync all** (`POST /dataset/{projectKey}/sector/sync` with `all`), the sync of all sectors of one source
  and the `SyncScheduler` queue sectors in the order of `SectorSyncOrder`: attach and union sectors by the
  rank of their target, then hierarchy sectors without a priority, then hierarchy and merge sectors by
  priority, then merge sectors without one. A hierarchy sector thus runs after the attach sectors and before
  every merge, unless it is given a priority behind a merge sector.
- **Nothing queues it automatically** after a single sector sync, the scheduler's included.
- **A release is refused** (`400`, unless `force=true`) while a hierarchy sector was not synced after a
  sector that precedes it in that order, or was never synced (`ProjectCopyFactory.assertHierarchySynced`).
  Sectors ordered after it do not count.

See [`2026-12-10-sync-order-and-hierarchy-release-guard.md`](2026-12-10-sync-order-and-hierarchy-release-guard.md).

## Repeatability

The combination of `deleteBySector` + sectorKey tagging means re-running the sync produces the same
end state regardless of how many times it has run. Concretely:

- imported ancestors, imported accepted taxa below genus and copied synonyms are wiped and re-imported
  with the same content **and the same ids**. Before `deleteOld` the sync reads its verbatim sources and
  keeps `source id -> project id`; the copy hands each previous id out again (at most once) for the same
  source id, and a new random one otherwise. Everything pointing at an import - children, demoted
  synonyms, a curator's edits, sector targets, estimates - is valid again once the run is done.
- the other sectors of the project keep their ids the same way: a `SectorSync` into a project gives the copy
  of a source usage the id of its previous copy (`PreviousUsageIds`), implicit names included, and puts the
  usages of other sectors back below the usage with the id of their former parent. An attach sync still
  resets its own usages to the parents and status of its source, so the hierarchy sync has to run after it,
  but the imports it left behind are below the right parents and nothing has to be found by name.
- entities other sectors or editors attached to an import - vernacular names of a merge sector, any
  extension or relation an editor adds - do not carry this sector's key, and their foreign keys to
  `name_usage` *are* enforced, so they would make `deleteOld` fail. `ForeignSectorEntities`, shared with
  `SectorSync`, takes everything in `SectorForeignProcessable.MAPPERS` off the imports before deleting them
  (a relation if either end is an import) and attaches it again to whatever represents the same source id
  after phase 1 - the re-import or an existing project usage it deduplicated against. Entities whose source
  taxon is gone are dropped with a warning; a merge sector brings its own back on its next sync. A sync
  that fails before deleting puts them back where they were.
- project usages that were rewired or had their status flipped are *not* tagged with the sector;
  the new run simply re-applies the same rewire / flip if the target still says so. A usage demoted
  to an imported accepted is a project synonym on the next run; it is found again by its source
  identifier - which is why promoted name matches gain one - and stays attached to the re-imported
  accepted. Should the source reissue that identifier, the synonym is matched by name instead (see 2a).
- when the source dropped a taxon, whatever still points at its former import is repaired after the
  sync, failed syncs included: `TreeRepair.fixMissingParents` sets the parent to null and flags the usage
  `PARENT_ID_INVALID`, or `ACCEPTED_ID_INVALID` for a synonym, and the sync reports a warning with the count.
  `ProjectRelease` runs the same repair on the project before it maps ids, `XRelease` with its incertae
  sedis taxon as the new parent. See
  [`2026-09-11-hierarchy-sync-stable-ids.md`](2026-09-11-hierarchy-sync-stable-ids.md).

## Limitations / Future work

The two items deferred from v1 — the name-match fallback and project-side dedup of imported
ancestors — were both implemented on 2026-06-26 (see
[`2026-06-26-hierarchy-sync-name-match-fallback.md`](2026-06-26-hierarchy-sync-name-match-fallback.md)).
Phase 1 runs a name-match sub-pass after the same `discoverMatches` scan: accepted project usages
with no usable source identifier are matched against the source dataset. Full matches are promoted to
identifier matches (since 2026-09-11, see
[`2026-09-11-hierarchy-sync-demote-to-missing-accepted.md`](2026-09-11-hierarchy-sync-demote-to-missing-accepted.md));
the others are placed under their closest genus-or-higher anchor if they have no place yet (see 2a), flagged
`Issue.MATCHING_HIGHERRANK`. No `TODO(hierarchy-sync)` markers remain in the source.

### What the name-match fallback refuses to do

Four constraints, all added after it placed a project's unranked container `Biota` under the plant
genus *Platycladus* via the botanical genus synonym *Biota* D.Don ex Endl.
(see [backend#1575](https://github.com/CatalogueOfLife/backend/issues/1575)):

- **Unranked and OTHER names are not candidates.** `UsageMatcher` skips its rank filter outright for
  a null or `UNRANKED` query and its nomenclatural code filter needs a suprageneric rank, so such a
  name matches any canonical homonym at any rank in any kingdom. `TreeMergeHandler` guards the same
  shape for merge sectors.
- **Sector targets are not candidates.** A taxon other sectors attach into is a structural anchor of
  the project — usually a hand made container — and moving it drags every sector's output with it.
  Being at the project *root* is not disqualifying: placing exactly those names is the point.
- **`AMBIGUOUS` matches are rejected.** `UsageMatch.isMatch()` is only "a usage came back" and is
  true for `AMBIGUOUS`, so the accepted types are named explicitly:
  `EXACT`, `VARIANT`, `CANONICAL`, `HIGHERRANK`.
- **The query carries the usage's own project classification**, so `UsageMatcher` applies its
  taxonomic group filter — it only runs when the query has a classification. The scan therefore
  collects the whole project tree as `SimpleName`s first and matches afterwards; it is still a
  single pass over the project.

A source identifier that no longer resolves in the source does **not** count as an identifier match.
Sources delete and reissue ids, and trusting the mere presence of one shadowed the name fallback and
left the usage unplaced on every subsequent run. Such usages are counted and logged at WARN. A usage can
therefore carry a stale id next to the current one, added by a later full name match; the first id that
still resolves wins.

These constraints guard every name match, including the full ones that get promoted to an identifier
match. Only `EXACT` and `VARIANT` are promoted, and only when the matcher did not snap to the usage: a
snap is its pick among several candidates, for example two source synonyms of the same accepted taxon.
`CANONICAL`, `HIGHERRANK` and snapped matches stay placement only and flag the usage
`MATCHING_HIGHERRANK` when they move it; see
[the design record](2026-09-11-hierarchy-sync-demote-to-missing-accepted.md).

What is still open, mirroring the javadoc on `HierarchySync`:

- **The window during a sync.** Between `deleteOld` and the re-import the imported rows are gone, so
  the project serves dangling references for the minutes a sync runs, like with every other sector sync.
- **Dropped source taxa lose more than their children's parent.** The repair only covers `parent_id`.
  An attach sector targeting a taxon the source dropped is left with a broken target and estimates with
  a broken reference - both are flagged as such and can be rematched.
- **Shared source ids are not repaired.** When several project usages carry the same source id, all but one
  are left untouched and listed in a warning - except an accepted name whose own synonym wins and other copies of the
  winner's name, which follow it. The wrong identifier stays on the others and has to be fixed in their source.
- **A usage with a ranked parent is not placed.** A parent ranked like the anchor or below it is taken as the
  project's classification, right or wrong, even if that parent itself is identified as nothing in the source.
- **Wrong full name matches stick.** A promoted name match gains the source identifier, which
  `deleteBySector` does not remove from untagged usages, so later runs follow that identifier.
- **Snapped matches stay placement only.** When a name matches several source synonyms of the same
  accepted taxon (e.g. *Gyraulus crista* and *Gyraulus (Armiger) crista*) the matcher snaps to one of
  them and the usage is not demoted by name.
- **Bad placements are not self-healing.** A rewire is not tagged with the sector, so a re-run does
  not undo one — the usage has a ranked parent now, which is taken as its place. A wrong placement has
  to be corrected in the project by hand, or by a sync of its own sector, which copies it below its
  source parent again.
- **Performance batching.** Phase 2 / 3 do per-match `NameUsageMapper.get` and
  `SynonymMapper.listByTaxon` calls. For very large projects these can be batched via `listByIds`
  or a streaming join.
- **Phase-1 name-match cost and memory.** The fallback runs a per-usage source-matcher lookup for
  every accepted usage lacking a source identifier, and the scan holds one `SimpleName` per project
  usage so classifications can be walked in memory. Both are sized for the projects this feature
  targets — small checklists delegating their higher classification.

## Important Files

| Purpose | Path |
|---|---|
| Sync runnable | `core/src/main/java/life/catalogue/assembly/HierarchySync.java` |
| Mode + useXRelease on the sector model | `api/src/main/java/life/catalogue/api/model/Sector.java` |
| Schema additions (enum value + column) | `dao/src/main/resources/life/catalogue/db/dbschema.sql` |
| Mapper round-trip of `use_x_release` | `dao/src/main/resources/life/catalogue/db/mapper/SectorMapper.xml` |
| Factory wiring | `core/src/main/java/life/catalogue/assembly/SyncFactory.java` |
| Mode dispatch | `core/src/main/java/life/catalogue/assembly/SyncManager.java` |
| Latest-release lookup (reused) | `dao/src/main/java/life/catalogue/cache/LatestDatasetKeyCacheImpl.java` |
| Identifier scope resolution (reused) | `core/src/main/java/life/catalogue/matching/IdentifierScopeResolver.java` |
| Classification walk (reused) | `dao/src/main/java/life/catalogue/dao/TaxonDao.java` + `TaxonMapper.xml` |
| Copy primitive (reused) | `dao/src/main/java/life/catalogue/dao/CopyUtil.java` |
| Sector-scoped deletion contract (reused) | `dao/src/main/java/life/catalogue/db/SectorProcessable.java` |
| Integration test | `core/src/test/java/life/catalogue/assembly/HierarchySyncIT.java` |
