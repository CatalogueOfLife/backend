# Sync order of a project and the release guard for hierarchy sectors

Date: 2026-12-10
Status: implemented on branch `feat/hierarchy-sync-cycle`, not yet deployed

## Why

The Archis project (4 attach sectors, one hierarchy sector on COL, 2 vernacular merge sectors) is synced continuously,
and its releases 317044, 317046 and 317057 showed what happens when the steps run in the wrong order. An attach sync
copies its usages again with the parents and status of its source, which undoes what the hierarchy sector did to them:
the COL classification, the promotions and demotions. Until the hierarchy sector is synced again the project is in
between, and a release of that state publishes it.

Nothing tied the steps together:

- "Sync all" (`POST /dataset/{key}/sector/sync` with `all`) sorted every sector by the rank and name of its target,
  whatever its mode. A hierarchy sector has no target and sorted last by accident; merge sectors were mixed in between
  the attach sectors.
- `Sector.priority` was only read by extended releases, for their merge sectors.
- A release was only refused for a sector left half synced (`ProjectCopyFactory.assertNoUnfinishedSyncs`).

## Decisions

Taken by Markus on 2026-12-10:

1. Attach and union sectors are synced first, by the rank of their target. Their priority is ignored.
2. Hierarchy and merge sectors follow as one list by priority. A hierarchy sector without a priority comes first,
   merge sectors without a priority come last.
3. A hierarchy sync is **not** queued automatically after another sync. A release is refused instead while a hierarchy
   sector is out of date.

## Approaches considered

- **Order by mode only** (attach, union, hierarchy, merge). Enough for Archis, but a project that wants a merge
  sector to add taxa before the hierarchy is applied could not say so.
- **Order by priority only.** Priority is the one thing an editor can already set per sector, but the 653 attach and
  union sectors of the COL project have none, and where a union sector has one (Chrysididae, priority 18 next to merge
  sectors 1 to 13) it expresses trust in an extended release, not a sync sequence. Attach sectors also have an order
  that is not a preference: a sector attached to a taxon of another sector has to be synced after it, which the rank of
  the target gives.
- **Structural order for attach and union, priority for hierarchy and merge** (chosen). The default needs no setup:
  a hierarchy sector without a priority runs right after the attach sectors and before every merge. A project that
  wants a merge sector first gives the hierarchy sector a priority behind it.
- **Queue the hierarchy sync automatically** after the last attach sync of a project. Rejected: a sync nobody asked
  for reindexes the whole project, and with the scheduler syncing sources one by one it would run after each of them.
  The guard makes the missing step visible at the one moment it matters.

## Design

`SectorSyncOrder` (core, `life.catalogue.assembly`) is the one definition of the order and of what precedes what:

1. attach and union sectors, by target (rank, name, authorship as before), then id;
2. hierarchy sectors without a priority, by id;
3. hierarchy and merge sectors with a priority, by priority, then id;
4. merge sectors without a priority, by id, the order an extended release merges them in.

It is used wherever several sectors of a project are queued at once: sync all, the sync of all sectors of one source
dataset, and the `SyncScheduler`. The executor runs the syncs of a project one at a time in the order they were
submitted, so the order of submission is the order of execution. A single sector sync is queued as before.

**The guard.** `ProjectCopyFactory.assertHierarchySynced` runs for `POST /dataset/{key}/release` unless `force=true`,
next to the existing check for half synced sectors. A hierarchy sector is out of date if a sector that precedes it in
the order above was synced later: the sync behind the current content of that sector (`sector.sync_attempt`) started
after the one of the hierarchy sector, or the hierarchy sector was never synced at all. Sectors ordered after the
hierarchy sector do not count, so the vernacular merges of Archis can be synced at any time. The error names the
hierarchy sector and the sector synced after it, and the release answers `400`.

The start times come from one query, `SectorImportMapper.listCurrentAttempts`, and are only read for a project that
has a hierarchy sector.

## Non-goals

- No automatic hierarchy sync, see the decisions.
- Extended releases are not guarded: they are built from a base release, which the guard already covered.
- The order among attach and union sectors is unchanged.
- A priority on an attach or union sector keeps its meaning for extended releases and is ignored here.

## Left open

- The ChecklistBank UI lists only merge sectors on its priority page, so a hierarchy sector can be given a priority
  through the API only until the page lists it.
- The UI cannot force a release. An editor who gets the `400` syncs the hierarchy sector; forcing needs the API.
