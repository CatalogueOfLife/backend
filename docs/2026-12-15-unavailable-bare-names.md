# Unavailable bare names of sources block merged names

Date: 2026-12-15
Status: proposed, not implemented. To be reviewed before any code is written.
Issue: https://github.com/CatalogueOfLife/backend/issues/1604

## Why

Curated sources such as 3i (dataset 2317) list names they know to be unavailable as bare names, i.e. names without
a usage, with a nomenclatural status of `not established` (nomen nudum, unpublished, …) or `rejected`. These names
never reach COL: a sync copies usages, never a bare name, and a merge only uses a bare name to enrich an existing
name of equal authorship and rank (`TreeMergeHandler.acceptName`). The base release COL26.11 317005 and the extended
release 317037 hold no bare name at all; nomina nuda only show up there as synonyms (30,647 resp. 42,390 names
`not established`).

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
StaphBase and 3i. Only bare names with one of these two statuses count: 3i has 2,328 bare names but only 1,347
`not established`, the others are mostly names it could not place, like the tribe Microcentrini Deitz, 1975.

## Goals

- A taxon a merge would create new is not created if a source at least as trusted as the merge source holds the same
  name as an unavailable bare name.
- The project decides whether these bare names are only used for blocking or also published in its releases with
  their nomenclatural status, so users can see them.
- Priority counts. Sources get things wrong, a status `not established` included, so a low priority source must never
  block a name of a more trusted one.
- No upfront scan of all sources of a project and no schema change.

## Non-goals

- Bare names with any other or no nomenclatural status.
- Usages of a source with status `not established` that are synonyms or accepted: they already reach the project as
  usages and incoming names match them.
- Matches of an incoming name to an existing usage, and incoming synonyms: neither creates a new taxon, nor is a
  synonym that is a nomen nudum harmful.
- Attach and union syncs are never blocked: they copy curated subtrees as they are.

## Design

### 1. Syncs copy unavailable bare names into the project

Every sector sync, whatever its mode, also copies the bare names of its source with nomenclatural status
`not established` or `rejected` into the project as bare names, carrying the sector key, so a later sync of the
sector deletes and copies them again like everything else of it. Merge syncs already go through all bare names of
their source (`SectorSync.processBareNames`, `NameUsageMapper.processDatasetBareNames`) and only enrich existing
names; they would now also create these. Attach and union syncs get the same pass.

A name that already exists in the project, with the same names index id and rank and an equal authorship, is enriched
as today instead of copied again.

A bare name has no classification, so it cannot be placed in one of several sectors of the same source dataset. The
first sector of the dataset that is synced copies its bare names, later ones find them already there. Deleting that
sector deletes them, and the next sync of another sector of the dataset copies them again.

This way the project, and with it the base release, holds the unavailable bare names of the base sources such as
3i before the first merge of an extended release.

### 2. The extended release learns as it merges

An extended release merges each sector through `SectorSync`, in the order of `SectorMapper.listByPriority`, so each
merge source copies its unavailable bare names into the temporary project once its sector has been merged. Nothing is
collected upfront.

Looking each name up in the database would cost a query for each of the millions of usages a merge creates. A
registry kept in memory for the whole extended release avoids that: it is loaded once from the temporary project
at the start of the merge (the bare names of the base, a few 10k at most), and every merge sector adds the bare
names it copied. It is keyed by names index id and holds rank, authorship, nomenclatural status and the sector key
of each entry. A project sync of a single merge sector loads it from the project.

### 3. Priority decides the block

Before a merge creates a new taxon (accepted or provisionally accepted) from sector S, it looks up the registry by the
names index id of the name. An entry blocks the name if:

- it comes from a source at least as trusted as S. Priorities are those of `SectorPriority`: project data first, then
  attach and union sectors, i.e. the base sources, then merge sectors by priority, merges without one last in the
  order of #1474.
- it has the same rank.
- its authorship compares equal with the incoming one (`AuthorComparator`, *Yuan* = *Yuan, 2002*), or the incoming
  name has no authorship, unless the source of the entry also holds an available name with the same names index id:
  a homonym, which an authorless name cannot be told apart from.

As the rule depends on priorities and not on the order of the merge, it also holds in projects, where sectors are
synced continuously in no guaranteed order.

A blocked usage is skipped and counted with a new `IgnoreReason.UNAVAILABLE_NAME`; its descendants in the merge source
are skipped as `IGNORED_PARENT`, as for names on the blocked names list of a sector.

### 4. One project setting

A new dataset setting of projects, e.g. `UNAVAILABLE_BARE_NAMES`, with three values:

- `IGNORE`: no bare names are copied, nothing is blocked. Today's behaviour.
- `BLOCK`, the default: syncs copy the bare names and merges are blocked by them, but base and extended releases drop
  them when they copy the project, so they stay invisible to users.
- `INCLUDE`: like `BLOCK`, and the releases keep the bare names with their nomenclatural status.

## Open questions

- Which sector a bare name belongs to when its dataset has several sectors in the project (see 1). Copying them with
  the first sector is the simplest; it moves them between sectors on deletes.
- Whether `BLOCK` really needs the names in the project at all. They could live in the registry only, but then a base
  release could not pass on the bare names of its base sources to the extended release, which merges from a copy of
  the base release and never reads the base sources.
- How releases drop the bare names in `BLOCK` mode: a filter on the copy of names without usage, nomenclatural status
  `not established` or `rejected` and a sector key.
- Whether bare names in releases need anything for stable ids: names get ids only with `stableNameIds`, and a bare
  name has no usage to give it one.
- Effects of `INCLUDE` on metrics, exports, search and the release review diffs.

## Rejected alternatives

- **Collect all unavailable bare names of every source of the project before the first merge.** It ignores priority,
  so the lowest priority source would block names of the most trusted ones. Reading only these names cheaply would
  also need a new partial index on `name`.
- **Learn them only during the merge of the extended release.** It never sees the base sources such as 3i, whose data
  is already in the base release, which is the main case of the issue. That is solved by step 1.
- **A list of curated sources in the extended release config.** Every source that marks its bare names with a
  nomenclatural status counts, weighed by its priority.
