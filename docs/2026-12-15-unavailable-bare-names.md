# Unavailable bare names of sources block merged names

Date: 2026-12-15
Status: implemented on the branch `feat/unavailable-bare-names`, not merged or deployed. See Outcome for what differs
from the design and what is not verified yet.
Issue: https://github.com/CatalogueOfLife/backend/issues/1604

## Why

Curated sources such as 3i (dataset 2317) list names they know to be unavailable as bare names, i.e. names without
a usage, with a nomenclatural status of `not established` (nomen nudum, unpublished, …) or `rejected`. These names
never reach COL: a sync copies usages, never a bare name, and a merge only uses a bare name to enrich an existing
name of equal authorship and rank (`TreeMergeHandler.acceptName`). Releases would not keep them either: a base
release deletes every name without a usage from the project before it copies it (`removeBareNames`, on for COL), and
an extended release does the same on its temporary project after the merge. So the project 3, the base release
COL26.11 317005 and the extended release 317037 hold no bare name at all; nomina nuda only show up there as synonyms
(30,647 resp. 42,390 names `not established`).

So when a merge source has such a name as an accepted taxon, the extended release creates it new, and the knowledge
of the curated source is lost. A sample of 300 nomina nuda of 3i found, in 317037:

- *Chloriona jegoroviensis* Vilbaste, 1980 accepted from dataset 32319
- *Funkhouserella bituberculata* Yuan accepted from 312616, a nomen nudum Yuan, 2002 in 3i
- *Megalocentrus* without authorship accepted from 312616, a nomen nudum Yuan, 2002 in 3i
- *Circumdara* Bahder & Bartlett, 2025 accepted from an article dataset, 314803

The same sample also matches homonyms by other authors, which must stay untouched: *Anchonomorpha* Champion, 1902
against the nomen nudum Menon & Das, 1958, *Formosa* Ivanova et al., 2004 against Yang, 2009, *Odontochilus* Blume
against Cao, 2023.

The search index counts about 74k bare names `not established` or `rejected` in all of ChecklistBank, most of them in
Index Animalium (19k), Species Fungorum (19k), Afromoths (12k), WoRMS (6k), IRMNG (4k), INA (3k), WCVP, AntCat,
StaphBase and 3i. Only bare names with one of these two statuses count: 3i has 2,328 bare names, 644 of them
`not established` and none `rejected`. The others are mostly names it could not place, like the tribe Microcentrini
Deitz, 1975.

## Goals

- A taxon a merge would create new is not created if a source at least as trusted as the merge source holds the same
  name as an unavailable bare name.
- A project that uses these bare names also publishes them in its releases with their nomenclatural status, so users
  can see why a name is missing.
- Priority counts. Sources get things wrong, a status `not established` included, so a low priority source must never
  block a name of a more trusted one.
- No schema change.

## Non-goals

- Bare names with any other or no nomenclatural status, `manuscript` included.
- Bare names without authorship. They cannot be told apart from a homonym, and a merge skips them today already.
- Usages of a source with status `not established` that are synonyms or accepted: they already reach the project as
  usages and incoming names match them.
- Matches of an incoming name to an existing usage, and incoming synonyms: neither creates a new taxon, nor is a
  synonym that is a nomen nudum harmful.
- Attach and union syncs are never blocked: they copy curated subtrees as they are.
- Stable identifiers for bare names.

## Design

### 1. One project setting

A new boolean dataset setting of projects, `UNAVAILABLE_BARE_NAMES`, off by default. Off is today's behaviour: no
bare name is copied, nothing is blocked. On, syncs copy the unavailable bare names of their sources, merges are
blocked by them and base and extended releases keep them.

### 2. Syncs copy unavailable bare names into the project

Every sector sync, whatever its mode, also copies the bare names of its source with nomenclatural status
`not established` or `rejected` and an authorship into the project as bare names, carrying the sector key, so a later
sync of the sector deletes and copies them again like everything else of it. Merge syncs already go through all bare
names of their source (`SectorSync.processBareNames`, `NameUsageMapper.processDatasetBareNames`) and only enrich
existing names; they now also create these. Attach and union syncs get the same pass.

Copied are the name with its names index match, its verbatim source and its published in reference. Name relations
and type material are not.

A name that already exists in the project, with the same names index id and rank and an equal authorship, is not
copied again. A merge enriches it as today.

A bare name has no classification, so it cannot be placed in one of several sectors of the same source dataset. The
first sector of the dataset that is synced copies its bare names. A later sync of another sector of the dataset finds
with one query that they are there and skips the pass. Deleting the owning sector deletes them, and the next sync of
another sector of the dataset copies them again. Until the owning sector is synced again they stay as they were
copied, also when the source was imported anew and only another of its sectors was synced.

COL blocks merge syncs in the project, so there only attach and union syncs copy bare names.

### 3. Releases keep them

The orphan removal of both kinds of release spares the bare names a sync copied: names without a usage that have a
sector key and one of the two statuses. All other bare names are deleted as before.

This way the base release holds the unavailable bare names of the base sources such as 3i, and the extended release
gets them with its copy of the base release.

### 4. The extended release learns as it merges

An extended release merges each sector through `SectorSync`, in the order of `SectorMapper.listByPriority`, so each
merge source copies its unavailable bare names into the temporary project once its sector has been merged. Nothing is
collected upfront.

Looking each name up in the database would cost a query for each of the millions of usages a merge creates. A
registry kept in memory for the whole extended release avoids that: it is loaded once from the temporary project
at the start of the merge (the bare names of the base, a few 10k at most), and every merge sector adds the bare
names it copied. It is keyed by names index id and holds rank, authorship, nomenclatural status, the sector key and
the source dataset of each entry. A project sync of a single merge sector loads it from the project.

### 5. Priority decides the block

Before a merge creates a new taxon (accepted or provisionally accepted) from sector S, it looks up the registry by the
names index id of the name. An entry blocks the name if:

- it comes from another sector than S, of a source at least as trusted as S. Priorities are those of
  `SectorPriority`: project data first, then attach and union sectors, i.e. the base sources, then merge sectors by
  priority, merges without one last in the order of #1474. A sector's own bare names never block its usages: an
  extended release learns them only after it merged the tree of the sector, while a repeated project sync would know
  them before, and the outcome must not depend on that.
- it has the same rank.
- its authorship compares equal with the incoming one (`AuthorComparator`, *Yuan* = *Yuan, 2002*), or the incoming
  name has no authorship, unless the source of the entry also holds an available name with the same names index id:
  a homonym, which an authorless name cannot be told apart from. That is looked up in the source of the entry when an
  authorless name hits one, so nothing about it has to be stored.

As the rule depends on priorities and not on the order of the merge, it also holds in projects, where sectors are
synced continuously in no guaranteed order.

A blocked usage is skipped and counted with a new `IgnoreReason.UNAVAILABLE_NAME`; its descendants in the merge source
are skipped as `IGNORED_PARENT`, as for a name that cannot be told apart from its homonyms.

### 6. Temporary: base source names for the extended release on the annual base release 2026

The annual base release is published and holds no bare names, and the next extended release is built on it. So that
this one release knows the base sources anyway, `XReleaseConfig` gets a flag `baseSourceBareNames`: after the base
release was copied into the temporary project and before the first merge, the extended release runs the copy of
section 2 for every attach and union sector of the temporary project, in the order of their keys, reading each source
dataset as it is at that moment under a shared lock. A source that is being imported is skipped with a warning. The
names are created under the sector of their source, so they block with the priority of a base source and are published
in the extended release, without being in the base release.

It needs the project setting on, which also makes the project syncs copy the names from then on, so the next base
release has them itself. The flag, its code and this section are removed once that extended release is published.

## What changes for users

With the setting on, a release holds bare names:

- The name counts of the metrics, also by rank, nomenclatural status and code, the bare name count and the names diff
  to the previous release rise by them.
- The name usage search returns them with status `bare name`.
- Exports leave them out unless bare names are requested.
- A bare name has no stable identifier. A release gives a name the identifier of one of its usages, and a bare name
  has none, so it keeps the identifier it has in the project or got in the merge, which changes with every sync.

How the portal and the ChecklistBank UI show a bare name of a release has to be checked before COL turns the setting
on, and so has taxon-ws, which reads the same database.

## Decisions

Taken with Markus on 2026-12-15 on the open questions of the first draft.

- **Which sector a bare name belongs to** when its dataset has several sectors in the project: the first one synced.
- **A mode that only blocks** and hides the names from the releases is not needed. The setting is on or off.
- **How releases treat them**: they deleted all bare names already. With the setting on they spare the copied ones.
- **Stable ids**: none.
- **Statuses**: `not established` and `rejected`, not `manuscript`.

## Rejected alternatives

- **Collect all unavailable bare names of every source of the project before the first merge.** It ignores priority,
  so the lowest priority source would block names of the most trusted ones. Reading only these names cheaply would
  also need a new partial index on `name`. Section 6 does read the base sources upfront, once and for one release, and
  keeps their priority.
- **Learn them only during the merge of the extended release.** It never sees the base sources such as 3i, whose data
  is already in the base release, which is the main case of the issue. That is solved by sections 2 and 3.
- **A list of curated sources in the extended release config.** Every source that marks its bare names with a
  nomenclatural status counts, weighed by its priority.
- **A third mode that blocks but drops the names from the releases.** The base release would then have nothing to
  pass on, so the extended release would have to read the names from the project or from the base sources instead of
  its own base release. Publishing them is simpler and tells users why a name is missing.

## Outcome

Implemented as designed, with these additions and deviations:

- **The homonym exception also needs the same rank.** An authorless name is let through if the source of the bare name
  has an available name of the same names index id and rank, not just the same names index id.
- **A bare name needs a names index match** to be copied, so names in a non Latin script are left out.
- **Hierarchy sectors copy nothing.** A `HierarchySync` is a job of its own that copies no names.
- **Deleting a sector deletes its bare names**, also the deletion that keeps the higher taxa of a sector. Those lose
  their sector key, and a bare name without one would be a plain orphan that keeps the next sector of the source from
  copying the names again.
- **`DELETE /dataset/{key}/name/orphans` follows the setting.** With it on, the editors' orphan removal keeps the
  copied bare names like a release does. Otherwise a cleanup in the project would silently take them out of the next
  base release.
- **The search index** keeps the documents of the spared bare names when the others are removed
  (`NameUsageIndexService.deleteBareNames` with the statuses to keep).
- **Identifiers.** A bare name copied by a project sync or by the temporary copy of section 6 has a ShortUUID, one
  created by a merge of the extended release a `~` id. Neither is mapped to a stable id.
- The registry is `UnavailableNames`, shared by all merges of an extended release through `TreeMergeHandlerConfig`
  together with one `SectorPriority`. A project merge sync loads its own from the project.
- Section 6 is `BaseSourceBareNames`, called by `XRelease.copyBaseSourceBareNames` when
  `XReleaseConfig.baseSourceBareNames` is set. It asks every attach and union sector, not just the first of a source:
  the first one that copies names owns them, and a sector that does not sync names must not keep the next from it.

Tested by `SectorSyncUnavailableNamesIT` on syncs into a project: ownership by the first sector, repeated syncs and
both sector deletions, the block with its exceptions (homonym by another author, other rank, authorless name with an
available homonym in the source, a less trusted source), the merge config shared by several merges, the orphan removal
and the temporary copy of section 6. `EsUtilIT` covers the search index and
`ProjectReleaseIT.removeOrphansKeepsUnavailableBareNames` the orphan removal of a release.

Not verified:

- **Releases end to end.** `ProjectReleaseIT.releaseKeepsUnavailableBareNames` builds a base release with the setting
  on, but it has not run yet: the release integration tests need to write below `/tmp/col`, which the session the code
  was written in could not. No test builds an extended release with the setting on or with `baseSourceBareNames`.
- **The portal, the ChecklistBank UI and taxon-ws** with bare names in a release, as said above.
