# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

Catalogue of Life (CoL) Backend - A Dropwizard-based Java 25 application providing RESTful JSON webservices for ChecklistBank API (https://api.checklistbank.org/). 
Manages taxonomic datasets with import, normalization, assembly, search indexing, and release management capabilities.

## Build & Test Commands

### Building
```bash
# Build entire project
mvn clean install

# Build specific module
cd webservice && mvn clean install

# Skip tests
mvn clean install -DskipTests

# Build with dependency updates check
mvn versions:display-dependency-updates
```

### Testing
```bash
# Run all tests
mvn test

# Run integration tests
mvn verify

# Run specific test
mvn test -Dtest=ClassName#methodName

# Run tests in a specific module
cd dao && mvn test
```

### Running the Application
```bash
# Initialize database (first time only, --num sets partition count)
cd webservice
java -jar target/webservice-1.0-SNAPSHOT.jar init --num 4 config.yml

# Start webservice
java -jar target/webservice-1.0-SNAPSHOT.jar server config.yml

# Run from IDE: Execute WsServer.main() with args: server /path/to/config.yml
```

### Useful Commands
```bash
# Check dependency conflicts
mvn dependency:tree

# Generate module dependency graph
mvn -P modgraph

# Check for newer dependency versions
mvn versions:display-dependency-updates

# Run dataset import via API
curl -X POST -d "{'datasetKey':1000, 'priority':false}" "http://localhost:8080/importer/queue"
```

## Architecture

### Multi-Module Maven Project Structure

The project consists of 17 Maven modules with clear dependency relationships:

```
api → parser → nomenclature → dao → core → importer → webservice
  ↑                            ↑     ↑        ↑
vocab, coldp, reference, kryo, reader, reader-xls, pgcopy, metadata, doi
```

**Module Responsibilities:**

- **bom** (`clb-bom`): the versions of all modules of this repository (their `tests` jars included) and the
  name-parser pair, published for outside consumers such as Blixa to import. It is the only place the modules are
  managed, the root pom does not list them again, so a new module goes in there. It is the **parent** of the root
  pom, not a module under it: an imported BOM brings its effective dependencyManagement, so a child of the root would
  hand consumers all of Dropwizard's versions. The name-parser versions and distributionManagement are therefore set
  in `bom/pom.xml` and inherited by the root.
  Third party libraries never go in it. There is deliberately no CoL wide parent pom.

- **api**: Data models (Dataset, NameUsage, Taxon, Synonym, Reference), vocabularies (TaxonomicStatus, Issue, ImportState), validation annotations, Jackson serializers. No external dependencies beyond basic libraries.

- **dao**: Persistence layer with MyBatis mappers (`dao/src/main/resources/life/catalogue/db/mapper/*.xml`), DAO classes (`dao/dao/*.java`), PostgreSQL utilities, Elasticsearch integration, name matching algorithms. Uses **dataset-based table partitioning** for performance.

- **core**: Business logic not tied to HTTP layer. Key packages:
  - `assembly/`: Sector synchronization (merges source datasets into projects via SectorSync)
  - `exporter/`: Export to COLDP/DwC-A formats
  - `release/`: Project versioning and release management
  - `jobs/`: Background task execution with CronExecutor
  - `matching/`: Taxonomic name matching algorithms

- **importer**: Dataset import orchestration:
  - Format-specific parsers: `coldp/`, `dwca/`, `acef/`, `txttree/`
  - `ImportManager`: Priority-queue based import scheduler
  - `Normalizer`: Transforms flat data into parent-child hierarchies
  - Fail-early strategy: aborts on critical errors, logs issues for minor problems

- **webservice**: Dropwizard application entry point
  - `WsServer.java`: Main application class
  - `resources/`: Jersey REST endpoints (DatasetResource, TaxonResource, etc.)
  - `command/`: CLI commands (init, index, export, partition)
  - `dw/`: Dropwizard bundles (auth, CORS, mail, etc.)

- **parser**: GBIF name parser wrapper, term interpretation
- **nomenclature**: Pure nomenclatural decisions with no storage behind them, depending on `api` and `parser` only, so
  other projects (matching-ws, the Blixa editor) can reuse them without `dao`: `NameRelationRules` and
  `NameRelationJudge`, `BasionymSorter`, `HomotypicGroup`, `HomotypicRules`, `AuthorComparator`, the string
  similarities, `NameValidator`, `TaxGroupAnalyzer`, `NameIdentity`, `RankComparator` and `PublishedInIdentity`.
  The classes keep their packages. Anything that needs a session, a names index or a store stays in `dao`/`core`, and
  so does ChecklistBank's own policy even where it is pure, like `SyncNameUsageRules` applied by the sector sync. See
  [`docs/2026-10-29-nomenclature-module.md`](docs/2026-10-29-nomenclature-module.md).
- **reader** / **reader-xls**: CSV and Excel file parsing
- **coldp**: COL Data Package (COLDP) term definitions
- **metadata**: Dataset metadata handling (EML XML, DataCite)
- **doi**: DOI registration with DataCite
- **pgcopy**: PostgreSQL COPY command utilities for bulk loading

### Data Flow: Import Pipeline

```
1. POST /importer/queue → ImportManager.importDataset()
2. ImportJob.run() (async on the JobExecutor's IMPORT lane)
   ├─ Download source data from configured URL
   ├─ Detect format (COLDP/DWCA/ACEF/TXT-Tree)
   ├─ Parse using format-specific parser
   ├─ Normalize: flat CSV → parent-child hierarchy
   ├─ Validate (fail-early on critical errors)
   ├─ Insert into PostgreSQL (MyBatis + pgcopy bulk insert)
   ├─ Index in Elasticsearch
   └─ Emit DatasetChanged event
3. GET /dataset/{key}/nameusage retrieves via DAO layer
```

### Key Architectural Patterns

**Compound Keys (DSID Pattern):**
Records are unique only within a dataset. Combined key = `datasetKey + id`. Enables multi-dataset system while preserving source IDs.

**Dataset Partitioning:**
- EXTERNAL datasets → shared default partition
- PROJECT/RELEASE datasets → dedicated partitions (created with `--num` during init)
- Avoids expensive full-table scans when querying single datasets

**Event-Driven Updates:**
`EventBroker` publishes `DatasetChanged`, `UserChanged` and similar events to every app on the database - the rw and
ro server and both apps of a blue-green deploy - with Postgres `LISTEN/NOTIFY` (`PgEventBroker`, channel
`broker.channel`). An event is a thin JSON document (`EventCodec`, type in `"t"`, unknown types and properties
ignored, under 8000 bytes, else it is sent as its `smaller()` version - a dataset deletion without the user names -
or degrades to `FlushCaches`) carrying keys and the facts its listeners need, never a whole entity, so two app
versions read each other's events. Each app listens on one dedicated autocommit connection
to the primary, opened when the broker is built so nothing sent before `start()` is lost; a standby cannot LISTEN, so
the ro server, whose main db is pg2, sets `broker.db` to pg1 and waits for pg2 to replay up to the primary's WAL insert
position before dispatching, as its listeners reload from pg2. Notifications are not stored: after a reconnect every
listener's `flushCaches()` runs, `pg_notification_queue_usage()` probes the connection every `broker.checkSeconds`,
and `POST /tasks/flush-caches?broadcast=true` on the admin port flushes every app. `LocalEventBroker` serves the
CLI commands and the release bundle. Each app receives only what is published while it runs and every app acts on
every event, so the broker is for cache invalidation and reactions that are harmless to repeat or miss (a matcher
refresh, cancelling the queued jobs of a deleted dataset).
Anything that must happen exactly once and must not be lost is an **outbox command** instead: a row of the
`outbox` table written with `Outbox.*` in the transaction of the change that causes it, claimed with
`FOR UPDATE SKIP LOCKED` and run once by the `OutboxRunner` (the `Outbox` component) through the `OutboxHandler`
of its `OutboxType` - DOI changes (`DoiHandler`), sector deletions (`SectorDeleteHandler`) and the work of publishing
a release (`ReleasePublishedHandler` submits a `PublishReleaseJob`) and the GBIF registry records of datasets registered
in GBIF from ChecklistBank (`GbifRegistryHandler`). A request hitting a waiting command of the same
type and key is merged into it (jsonb `||`, the earlier `due` wins, `version` bumped so a running command is
requeued instead of completed); failures retry with a backoff and end as `FAILED`, listed, retried and deleted under
`/admin/outbox`, one by one or all of a type and status at once. See
[`docs/2026-11-09-durable-commands-and-pg-events.md`](docs/2026-11-09-durable-commands-and-pg-events.md).

**DAO Pattern:**
All DAOs extend `DataEntityDao<Key, Entity, Mapper>`:
- MyBatis XML mappers in `dao/src/main/resources/life/catalogue/db/mapper/*.xml`
- Java interfaces in `dao/db/mapper/*Mapper.java`
- CRUD operations: `get()`, `create()`, `update()`, `delete()`, `search()`

**Background Jobs:**
Every asynchronous unit of work - imports, sector syncs, releases, exports, matching and admin jobs - is a
`BackgroundJob` run by the single shared `JobExecutor` and persisted as one row in the generic `job` table
(`JobDao`/`JobMapper`). `BackgroundJob.run()` owns the lifecycle: it sets `JobStatus`
(WAITING/BLOCKED/RUNNING/FINISHED/CANCELED/FAILED), calls `onCancel`/`onError` and then always `onFinish`,
persists the final state and sends the completion email. It catches `Throwable`, not `Exception`, so a job
killed by an `Error` - heap exhaustion above all - is recorded as FAILED with that error instead of leaving
its row still running and empty; the `Error` is then rethrown once the final state is persisted, because
whether the JVM can carry on is not a single job's call. An exception with an `InterruptedException` (or
`InterruptedRuntimeException`) anywhere in its cause chain is a cancel, not a failure: libraries wrap the interrupt
of a cancelled job, the elasticsearch client as a `RuntimeException` "thread waiting for the response was
interrupted". A job can also run on another job's thread - the XRelease merges its sectors through
`SectorRunnable.runEmbedded()`, `ColReleaseExportJob` runs its exports - so `run()` hands the caller its MDC back
instead of clearing it: the `JobAppender` drops every line without a `job` key, and a release that lost it after its
first merged sector never closed or copied its job log (XR 622-632). `logToCallerJob`, set by `runEmbedded`, makes
the nested job log into the caller's job log and emit no START/END markers of its own. Fine grained progress is
a free text `step`, not a status - the old `ImportState` enum column is gone from the db (`IMPORTSTATE` dropped).
The executor has three lanes (`JobLane`: DEFAULT, IMPORT, SYNC - a vocab enum, so it is served at
`/vocab/joblane` and persisted as the `job.lane` column), each with its own worker pool and priority
queue so a long import cannot starve an export; `getSerialBy()` serializes jobs sharing a key within a lane
(sector syncs of one project). A `DatasetBlockingJob` locks its dataset through `DatasetLock`, EXCLUSIVE by default
(imports, releases, deletes) or SHARED for readers (exports); an XRelease also takes SHARED locks on its merge sources
while it merges them. A job that finds its dataset locked fails fast with a `DatasetBlockedException` and the executor
parks it per dataset, holding no worker, until `DatasetLock` reports the dataset unlocked. Locks are held by job key,
so a job can only release its own. `ImportManager`/`SyncManager` own neither thread pools nor a lifecycle - they
only validate, submit and cancel; imports left stale by a shutdown are resubmitted by a handler the executor
invokes from `start()` (`JobExecutor.onStaleJobs`). Every path that hands a task to a worker goes through the
single `dispatch()`.
The executor has two ways down, and they are not the same. `stop()` (the `Managed` verb, what `stop-all` and
a blue-green deploy use) rejects submissions, interrupts what runs and discards the queue, recording the
discarded jobs as CANCELED - except a job whose `resubmitAfterStop()` is true, `SectorSync` and `ImportJob`, which
keeps its WAITING row (and gets `onStopBeforeStart` instead of `onCancelBeforeStart`) so the next `start()` hands it
to `SyncManager`/`ImportManager.rescheduleInterrupted` through `onStaleJobs`. Cancelling them there meant a deploy
silently dropped every queued sync and import, as the handlers only ever see rows still waiting. A queued import
has no attempt yet, so it is rebuilt from the `ImportRequest` it persisted as its `params` (`ImportRequest.fromParams`),
an upload from its file in the scratch dir, while an import that already stored its source archive is reimported from
it. A kept import fires no completion callback: the GBIF validator takes canceled as final.
Tasks a worker already took but has not run - parked on the pause gate - are cancelled before the gate opens, so
stopping a paused executor starts nothing on its way down. `pause()`/`resume()` is the maintenance verb: workers wait in `beforeExecute`, so
running jobs finish, nothing new starts, the queue survives and submissions are still accepted.
`POST /admin/jobs/pause?await=<seconds>` blocks until nothing runs and answers 409 if a job outlives the
deadline - that is how a names index swap quiesces the server. `isQuiesced()` (no job executing) is therefore
a different question from `isIdle()` (nothing executing *and* nothing queued), and it reads the job statuses
rather than the pools' active count, because a worker parked on the pause gate counts as active while its job
has not begun. For the same reason all queue accounting reads `futures` by job status: a task already taken
from its `PriorityBlockingQueue` is in no queue yet has not started.
`dataset_import` and `sector_import` are now pure metrics tables joined to `job` by `job_key`, and
`dataset_export` keeps only the request columns.
`JobResource` serves the live queue from memory and the history from the db, both only ever as the generic
`JobInfo` shape (`JobDao.buildInfo`). The live `BackgroundJob` instances are never rendered by it - their
subclasses expose big payloads (decision maps, whole datasets, import metrics, stack traces) that have no
business in a 5 second poll. `JobQueueState` derives `queuedCounts`/`queuedTotal` from the very jobs it
lists, so they stay consistent when the queue is narrowed by `?datasetKey=`.
Every endpoint that submits a job answers with `JobInfo` as well, so a job never has two shapes.
`getParams()` feeds the `params` jsonb and is the only place a job can identify itself beyond its class and
dataset key - a release records the new dataset key it produces there, which it only learns once it runs, so
`params` is updated and not merely inserted.
`attempt()` is the third identity hook next to `datasetKey()`/`sectorKey()` and its own `job.attempt` column:
the `dataset_import` or `sector_import` attempt a job produced, always scoped by the job's own dataset and
sector. A sync knows it from its constructor, an import and a release only once they run, so it is updatable
like `params`. It is a column and not a params field because `JobDao.buildInfo` also renders the *live* queue
straight from memory, where no join to the metrics tables is possible. An unchanged import reports none - it
deleted the very row its attempt addressed.
A job's `step` is cleared once it succeeds - it describes a running job - so a terminal message has to be
set from `onFinish` (or `onFinishLocked`, which `DatasetBlockingJob` makes the overridable half of its final
`onFinish`). Failed and cancelled jobs keep the step they stopped at.
`JobCleanup` is a daily `CronJob` that trims the job history. It only ever removes records that no
`dataset_import`, `sector_import` or `dataset_export` row refers to - a job row carries the status, step and
error those read, and `dataset_export` inner joins it - so it reaps the ephemeral jobs while import, sync
and export history is pruned by `SectorImportRetentionJob` instead, which drops metrics, files and job row
together. Ages come from `cfg.job.retentionDays` with per class overrides, and the newest
`retentionKeepPerClass` records of every class are always kept. `deleteOld` returns the keys it deleted
rather than a count, so the cleanup also removes both job logs - the live one under `cfg.job.logDir` and the
copy `JobAppender` puts with the downloads - which are addressed by that key alone.
An import whose source MD5 was unchanged skips the whole import body and deletes its own `dataset_import`
row again, so it is an IMPORT lane job that finished without leaving metrics. That absence, not the free
text `step`, is what `JobSearchRequest.unchanged` filters on: the step has rendered the same outcome as
`unchanged`, `downloading` and null over time. Those rows are therefore also the only kind of import
`JobCleanup` can reap, which is what the `ImportJob` entry in `retentionDaysByClass` targets.
`/job/types` lists the known job class names from a startup classpath scan; `JobSearchRequest` filters the
history by lane, multiple case insensitive job names, status, priority, dataset, sector, user, a
`createdAfter`/`createdBefore` range, `unchanged` and `format`, the last of which semi joins
`dataset_import` and `dataset_export` and therefore also narrows to those two kinds of job.
The executor has no durable intake of its own - a job exists once something in this JVM submits it. Work that a
write has to cause for sure, even while no executor runs, is therefore requested as an outbox command (see
Event-Driven Updates) whose handler submits the job and retries while the executor is stopped. Once submitted, the
job is subject to the executor's own rules: a queued `PublishReleaseJob` or sector deletion discarded by `stop()` is
recorded as CANCELED like any other.

**Startable components:**
`Component`/`ManagedService` back `/admin/component/{start,stop,restart}[-all]`, which dropwizard never starts
by itself - during a deploy two apps run at once and cannot both own the same files, so starting is driven
over the API. A component earns its place by being exactly one of three things: an **exclusive resource**
(`NamesIndex` alone - its chronicle map is opened read-write and has to be handed between JVMs), the **work
engine** (`JobExecutor`), or an **autonomous writer** that acts with no HTTP request behind it and so must be
silenced on the old app (`Outbox`, `CronExecutor`, `DoiUpdater`, `ImportScheduler`, `SyncScheduler`,
`GBIFRegistrySync`, `Feedback`). `Outbox` comes right after the executor, as its handlers submit jobs. `DoiUpdater`
only lets the outbox run DOI commands: stopped, they wait in the outbox, which also pauses DataCite traffic. `stop-all` is therefore the read/write switch: with them stopped the app does nothing of its own
accord. `start-all` is the other half of the switch, so it is also where the new app records itself in the `deploy`
table (only when its commit differs from the latest deploy), which `GET /version/history` serves, see
[`docs/2026-12-04-deploy-history.md`](docs/2026-12-04-deploy-history.md). It does not stop HTTP-triggered writes - the CRUD API writes on the request thread and never goes near
a job - and `/admin/maintenance` only writes a JSON status file for a UI banner, blocking nothing.
A submit gate in front of the executor is explicitly *not* a component: `DatasetImporter` and
`SectorSynchronizer` were exactly that and stopped no work, `UsageMatcher` was not even asked whether it had
started. All three are gone. The usage matchers are kept in step by the `MatcherReconcile` cron job instead,
which is what notices that a names index swap left every matcher store stale.
**Nothing cascades.** `stop(component)` stops that component alone; the enum declaration order (reversed by
`stopAll`) plus the point of use `assertOnline()` calls - all of them on the names index - are the whole of
the dependency handling. Stopping `NamesIndex` therefore does not stop the executor, does not stop a running
job and does not stop a queued one from starting: dependent work fails with a 503 instead of waiting. So
taking the index down means pause the executor, await quiesced, stop the index, swap, start, resume - which
is what deploy's `nidx-swap.sh` does.
**Which components exist is per environment**, via a `components:` map of deviations in the config that binds to
`ComponentMode`; anything unlisted is `AUTO`. `MANUAL` is managed and individually startable but skipped by
`start-all` - the cron executor and the continuous importer on dev, harmless to have around but with no business
polling by themselves. `DISABLED` is not registered at all: absent from `/admin/component`, no switch in the admin
UI, and start/stop by name is the same logged no-op as a component a server never wired - Feedback on dev and test,
which opens public github issues, and DoiUpdater on dev (test registers DOIs with the DataCite test system).
`WsServer` also selects the existing `FeedbackService.passThru()`/`DoiService.passThru()` for those two when
disabled, so the instance is inert and not merely unstartable; a disabled DoiUpdater's `DoiHandler` runs unstarted
against the pass through service, so DOI commands drain instead of piling up in the outbox. It is `DISABLED` and not `OFF` because yaml 1.1 resolves a bare `OFF` to a boolean.
`stop-all` still stops everything managed, `MANUAL` included - it is the blue-green switch and must not leave a
hand started scheduler alive on the app being replaced - so `restart-all` leaves the manual ones stopped.
`GET /admin/component` therefore answers `{idle, quiesced, components: {name: {running, autostart}}}`, letting a UI
tell "deliberately off here" from "should be running and is not".
See [`docs/2026-09-01-job-component-consolidation.md`](docs/2026-09-01-job-component-consolidation.md) and
[`docs/2026-09-04-per-environment-components.md`](docs/2026-09-04-per-environment-components.md).

**GBIF registry, both ways:**
The `GbifSyncJob` (component `GBIFRegistrySync`) creates and updates external datasets from the GBIF registry. It
keeps its hands off every GBIF dataset hosted by ChecklistBank's own installation (`gbif.installationKey`), and never
links one by its `CLB_DATASET_KEY`, as the COL record is hosted there and names a release.
The other way, `GbifRegistrar` registers external datasets in GBIF (`/dataset/{key}/gbif`, recorded in
`gbif_registration`).
- **Endpoints:** the original archive of the last successful import (`/dataset/{key}/archive.zip`) and the EML
  (`/dataset/{key}.xml`).
- **EML uploads:** on registration and after every successful import the EML is also uploaded to the GBIF record. With
  `gbif.bidirectional` that is done for every public dataset with a GBIF key, synced from GBIF ones included.
- **DOI:** the ChecklistBank DOI, also for datasets synced from GBIF once their EML was uploaded: GBIF adopts the first
  DOI of an uploaded EML.
- **Updates:** every change reaches GBIF as a `GBIF_REGISTRY` outbox command written by `DatasetDao` and `PgImport`.
- **Organisation roles:** a user's are `orgPublisher` (may register datasets under the organisation, no access) and
  `orgEditor` (edits the organisation's external datasets, never projects or releases), both granted by admins.

See [`docs/GBIF-REGISTRATION.md`](docs/GBIF-REGISTRATION.md).

**Sector Synchronization (Assembly):**
`SectorSync` in core module merges portions of source datasets into managed projects. A "sector" defines which subtree from a source dataset contributes to a project. The sync process:
1. Identifies source taxa in sector
2. Matches against existing project taxa
3. Inserts/updates/deletes to synchronize
4. Rebuilds name index

A sync into a project deletes the usages of its sector and copies them again, each under the id its previous copy had
(`PreviousUsageIds`, by source id, implicit names by rank and name), so what other sectors hang below them is put back
by id. A `HierarchySync` changes usages of every sector, so it indexes the whole project and writes a job log; see
[`docs/HIERARCHY-SYNC.md`](docs/HIERARCHY-SYNC.md).
`SectorSyncOrder` is the one order several sectors of a project are queued in (sync all, all sectors of a source, the
`SyncScheduler`): attach and union sectors by target rank, hierarchy sectors without a priority, hierarchy and merge
sectors by priority, merges without one. An attach sync undoes what a hierarchy sector did to its usages and nothing
queues the hierarchy sync again, so `ProjectCopyFactory.assertHierarchySynced` refuses a release (unless forced) while
a hierarchy sector is older than a sector preceding it. See
[`docs/2026-12-10-sync-order-and-hierarchy-release-guard.md`](docs/2026-12-10-sync-order-and-hierarchy-release-guard.md).
With the project setting `UNAVAILABLE_BARE_NAMES` every sync also copies the bare names of its source that have an
authorship and a nomenclatural status of `BareName.UNAVAILABLE_STATUS` (not established, rejected), as names of the
first sector of that source to be synced. Releases and the editors' orphan removal keep them, and a merge does not
create a taxon that a source at least as trusted lists as such a name of the same rank, author and year
(`UnavailableNames`, `IgnoreReason.UNAVAILABLE_NAME`), unless that source also lists the name as available. An
extended release only uses those of species and below (`XReleaseConfig.unavailableNamesMaxRank`).
`XReleaseConfig.baseSourceBareNames` and `BaseSourceBareNames` are temporary, for one extended release. See
[`docs/XRELEASE.md`](docs/XRELEASE.md) and [`docs/2026-12-15-unavailable-bare-names.md`](docs/2026-12-15-unavailable-bare-names.md).

**Name Index:**
A pure `normalized-String → nidx-int` registry, not a cached copy of the names. Postgres `names_index(id, scientific_name, normalized UNIQUE)` is the single append-only source of truth — every row is a canonical name (rank `UNRANKED`, no authorship), and it is never updated in place: a new/changed canonical name always gets a new `id`. The in-memory `NameIndexStore` only holds the reverse lookup (`normalized` key → `nidx` id): a persistent Chronicle map in production, a heap `HashMap`/`ConcurrentHashMap` in tests. The store also carries an identity - a `UUID id()` plus a `created()` timestamp - persisted next to the `names` file in `identity.properties` and regenerated only when the index is built from scratch or cleared. Compare `id()` to tell one index from another; `created()` is for ordering and display. It used to be stamped per JVM start and never persisted, which made every deploy look like a new index and had `UsageMatcherFactory.reconcile` rebuild every matcher. It is loaded incrementally at startup by catching up from `store.maxKey()` to Postgres's current max id (`NamesIndexMapper.processSince`), not a full reload. The key is the folded, stemmed, lower case canonical name with every character that cannot be folded to ASCII replaced by `*`. Only a key holding at least one ASCII letter or digit is indexed or even looked up (`NameIndexImpl.indexable`), so names written in a non Latin script or made of punctuation only (keys like `**` or `""`) get no nidx instead of all sharing one entry (#1598). Latin names with a stray unfoldable character keep their `*` and still collide with names differing only in that character.
Epithets, never genus names, write out a leading numeral of 1 to 39 in the key (`4maculata` = `quadrimaculata`,
`LatinNumerals`) and read `ue`/`oe` as `u`/`o` when they end like a personal or place name (`-i`, `-ae`, `-orum`,
`-arum`, `-anus`, `-ensis`, `-icus`, `-inus` and their genders), so `muelleri` = `mülleri` = `mulleri`. Any other ending
is mostly a Latin word (puella and pullus), and `ae` is not folded at all (laetus and latus), see
[`docs/2026-12-07-spelling-variants-in-names-index.md`](docs/2026-12-07-spelling-variants-in-names-index.md).
A hybrid formula keeps its cross as ` x ` in the key (`SciNameNormalizer.normalizeFormula`), while the hybrid marker of
a nothotaxon is dropped: removing the cross made "Corvus corone x cornix" the trinomial Corvus corone cornix, and the
usage matcher then picked the formula for occurrences of the subspecies (checklistbank#1755).
Placeholders are never indexed nor even looked up: the parser anchors one hanging off a real taxon ("Mollusca incertae
sedis" on Mollusca), so its key would be the taxon's. The `UsageMatcher` matches that anchor instead, as a HIGHERRANK
match only to a usage ranked above the placeholder, and merges snap to it: the children attach there, the placeholder
itself is never merged. `NameIndex.match()` returns a bare `NameMatch{Integer nidx, boolean matched}` — there is no `IndexName` model, no MapDB store, no KryoPool registration, and no names-index-level `MatchType` anymore (all removed). EXACT/VARIANT are no longer computed by the nidx layer at all; they are computed at the USAGE layer by `UsageMatcher` from the live usage labels once a nidx match has narrowed candidates. Homonym separation (telling apart usages that share one canonical nidx but differ by author) also lives in `UsageMatcher`, unchanged: it compares the live usage authorship via `AuthorComparator` (with a lenient year comparison for year-only authorship) and the live ranks.
`name_match` and `name_usage_archive_match` never hold a row with a NULL `index_id`: a name without a match has no row at all, which is exactly what the missing-only rematches (`RematchMissing`, `/admin/rematch/missing`) select. Writers skip empty matches on insert and use `MatchMapper.persist` (upsert, or delete for no match) on update - a plain `update` hits no row for a formerly unmatched name, and batch sessions return no update counts. Null rows used to be written by imports, syncs, `NameDao` and the nidx rebuild and silently kept names from ever being rematched.

**Usage Matcher Store:**
Per-dataset store the `UsageMatcher` gets match candidates from, in three flavours behind `UsageMatcherStore`:
`UsageMatcherFileStore` (persistent, the default for published datasets above `pgMatcherThreshold`),
`UsageMatcherMemStore` (heap, used by the XRelease merge) and `UsageMatcherPgStore` (reads live Postgres, used by
sector sync and small datasets). The file store is **sealed**: `UsageMatcherFileStoreBuilder` streams a load into
temp files and `seal()` assembles three little-endian, memory mapped files (Java FFM, no Chronicle) in
`MatchingConfig.dir(datasetKey)` - `usages.bin` (record blob + static id hash), `canonical.bin` (canonical nidx ->
runs of usage slots) and the one mutable part, `groups.bin` (a `TaxGroup` byte per usage, written by `analyze()`).
Afterwards `add()` throws; changed data means a rebuild into a temp dir that is swapped in atomically, sidecar
(`dataset.json`, inside the store dir) included. There is no per-canonical fan-out cap: candidates are collected
without walking their parents and only the survivors of the cheap filters resolve a classification
(`LazyClassifiedUsage`).

**Name usage search facets:**
`FacetsTranslator` aggregates a facet in the query context, as a top level terms aggregation named after the facet
parameter, unless the request filters on that very parameter without `facetIncludeSelf`. Only then do the counts have to
ignore the facet's own filter, which needs the `global` context (global → filter → per facet filter → terms), and all
facets of that request take it. A global aggregation visits every document of every shard whatever the query - 390M docs
on prod - so it is never the default: the taxon page request (`TAXON_ID` and status filters, a rank facet) used to pay for
it on every page view, which is what let a page crawler saturate the ES search pools on 2026-11-06.
`SearchResponseConverter` reads both shapes. The ES client applies `EsConfig.socketTimeout` as socket and response
timeout; when it elapses the rest5 client marks the node dead and replays the request on the next node, so it has to be
longer than any search the server is expected to answer. See
[`docs/2026-11-06-facets-in-query-context.md`](docs/2026-11-06-facets-in-query-context.md).

**Extended Release (XRelease):**
The most complex pipeline in the codebase. Builds an extended release by merging external datasets (via sectors) into a base public release. 
Uses a two-phase copy: base release → temporary project (for merging) → final release (with stable ID mapping). Key classes in `core/release/` and `core/assembly/`. 
See [`docs/XRELEASE.md`](docs/XRELEASE.md) for detailed pipeline documentation. Important gotcha: `newDatasetKey` is temporarily reassigned to `tmpProjectKey` during `prepWork()` — methods called in that window operate on the temp dataset.

**Stable identifiers:**
A release maps every usage to a stable LATIN29 int id (`IdProvider` → `idmap_name_usage_<key>` → `copyDataset`'s
`coalesce(mu.id2, u.id)`). Candidates are the ids of `name_usage_archive` sharing the usage's canonical names index
id - which, the index being canonical-only, is the entire name based grouping, so authorship, rank and status carry
all the discriminating power. `NameIdentity` compares them three valued on `AuthorComparator` and `RankComparator`:
a contradiction (changed authorship, incompatible rank, misapplied against non misapplied - by status, or for a synonym
by its phrase or authorship note, the importer's `MisappliedNameMatcher` rule; two misapplied names whose
`MisapplicationNote` names different sensu or excluded authors, compared with the `AuthorComparator`) rules a pairing out, while
missing information - an authorship added or removed, an unranked name - never does. A disparate `TaxGroup` or two
concrete nomenclatural codes contradict too, unless the authorship positively agrees: both follow placement and source
metadata, which flip for one and the same usage (a species under a homonym genus of another kingdom, a fungus coded
zoological until the next import), so equal authorship keeps such a pairing, capped at PLAUSIBLE.
An author without brackets is the original author, in every code. Against a different one in brackets
(`Harrington, 1899` / `(Kirby, 1837)`) `AuthorComparator` answers `Equality.PROBABLY_DIFFERENT`; `L.` against
`(L.) Mill.` is `PROBABLY_EQUAL`, as both are often names in their own right (1,583 such pairs in COL26.10, #1660).
A test for `== EQUAL`/`== DIFFERENT` acts on certain answers only, `isEqual()`/`isDifferent()` on probable ones too:
`NameIdentity` contradicts on `isDifferent()` and confirms only on `EQUAL`, merges join only on `EQUAL`.
`compareWithReason` and the `Verdict`'s `Conflict` explain every decision: in the redirect report and as `why:` of a
dropped id in `unstable.txt`. See [`docs/2026-11-10-author-brackets.md`](docs/2026-11-10-author-brackets.md).
Evidence gates a pairing rather than ranking it: a contradicted pairing is dropped before
it is a candidate at all, and resurrecting an id the last release no longer had needs positive agreement on authorship
or rank on top of that. `IdCandidate` then orders what is left: an id the last release still had first - the world
already cites it, and a better corroborated resurrection must not take it away - then the evidence, then seniority,
which is longevity based rather than currency based (base-release-seen before xr-only, then more releases, then earlier
first release), which is what makes a removed erroneous duplicate lose to the id it duplicated. An id's attempt comes
from the release it first appeared in, deleted releases included: their `dataset` row survives and carries
the attempt, and a release whose row is gone for good ranks last on seniority instead of first (attempt 0 used to make
it the most senior id of its group). Ids are handed out greedily, best pairing first.
The archive is the memory all of this reads: one row per id ever issued, holding the version of the highest ranked
release that carries it (`ReleaseRanking`: base release generations newest first, an extended release in the generation
of the base release its job recorded as `params.baseReleaseKey`, the base release above its extended releases). It used
to freeze the first version, which is why an old id kept losing to a younger duplicate. Publishing runs the per release
step `NameUsageArchiver.archiveRelease` from the `PublishReleaseJob` of the release, once, through the outbox. It
never deletes a row, is safe to run twice - a rerun after a failure, or the `ArchiveRefreshJob` - and writes the
release key last, so a key's presence means the release was
archived completely: base and extended release jobs refuse to start while a public release of their project lacks its
key. The `PublishReleaseJob` holds a SHARED `DatasetLock` on its release from its submission until it is archived, and a
release job finding such a locked release unarchived throws a `DatasetBlockedException` for it from
`DatasetBlockingJob.beforeLock()`, before it locks or creates anything, so the executor parks it until the archiving is
done instead of failing it. `ArchiveRefreshJob` (`POST /admin/archive/refresh?projectKey=`) refreshes a whole project in place and rematches it
through the names index. An id a release drops can record which id took it over (`name_usage_archive.superseded_by`,
staged per release in `usage_id_superseded`). Redirects are decided by the newest generation: on publish its highest
ranked supplying base and extended release apply their pairs, skipping ids another supplying release of that
generation carries, and each of its supplying releases clears the redirects of the ids it carries. See
[`docs/2026-09-15-name-usage-archive-migration.md`](docs/2026-09-15-name-usage-archive-migration.md).
The redirect is served as `supersededBy` of the archived usage in the 404 body of a dead id (`TaxonDao.enrich404`
follows a chain up to 5 hops). Publishing only redirects ids the previous release had, so `ArchiveRedirectJob`
(`POST /admin/archive/redirects?projectKey=&since=&dryRun=`) backfills the missing ones: dead ids against the ids of
`ReleaseRanking.liveKeys()` - the newest generation plus the newest base and newest extended release, so a base release
without its XR yet does not count the last XR's ids as dead - paired by `RedirectPairing` on `NameIdentity`, never
overwriting. The LATIN29 ids OTUs (BOLD BINs, UNITE SHs) had up to COL26.5 XR are not compared by name but
redirect to the id of exactly their code (`IdProvider.otuId`), outcome `OTU`.
See [`docs/2026-11-09-superseded-id-redirects.md`](docs/2026-11-09-superseded-id-redirects.md).
`XIdProvider` mints nothing but temp ids during the merge; the one `mapTempIds()` pass at the end of `XRelease`
assigns the stable ones, so the whole canonical group competes at once instead of usage by usage in sector order.
`name` records take the stable id of one of their own usages (`idmap_name_<key>`), off by default behind
`ProjectReleaseConfig.stableNameIds`. A name prefers the id it already carries, so an XR keeps the name ids its base
release gave. An XR maps only temporary usage ids, so a usage without a mapping still counts as stable when its own id
passes `isStableId`. [`docs/IDENTIFIER.md`](docs/IDENTIFIER.md) explains the rules for data
users; [`docs/2026-09-15-stable-id-evidence-model.md`](docs/2026-09-15-stable-id-evidence-model.md) is the design
record.

**Release Bundle ("CLB in a box"):**
`WsBundleServer` serves exactly one release from its own bundled Postgres and Elasticsearch - the read API
plus matching and OpenRefine reconciliation. It `extends WsROServer<WsBundleServerConfig>`, which is generic
over its config for this reason, and overrides four hooks: `esRequired()` (a bundle refuses to start without
elastic - there is no pass through mode), `buildIndexService()`, `buildJobExecutor()` and
`registerAdditional()`. Keyless URLs like `/taxon/{id}` are rewritten to `/dataset/{releaseKey}/taxon/{id}` by
`SingleDatasetRewriteFilter` so no resource is forked. `BundleBuildCmd` (`bundleBuild`) produces the data
artifact by copying the release into a temporary database with binary COPY and `pg_dump`ing that - the tables
are hash partitioned, so there is no partition to detach.
A bundle built from a **COL release** additionally gets the **mini portal**: static HTML in `bundle/portal/`
around the published `col-browser` UMD bundle, served by an nginx sidecar that also reverse proxies `/api/`
to the app. It is a second image (`clb-bundle-portal`), tagged with the backend version like the app image and
carrying no release key - the page discovers its release at runtime from the keyless `/api/dataset`. Any other
project gets an API only bundle: `BundleBuildCmd` splices the compose `web:` block in only when
`release.getSourceKey() == Datasets.COL`, overridable with `--portal`. See [`docs/BUNDLE.md`](docs/BUNDLE.md).

## Development Guidelines

### Code Style
Follows Twitter Commons style guide with CoL customizations:
- **Indent**: 2 spaces (1TBS brace style)
- **Line limit**: 140 columns
- **Naming**: CamelCase types, camelCase variables, UPPER_SNAKE constants
- **Java version**: Java 25 (required)
- **Annotations**: Use `@Nullable` for nullable parameters/fields, `@VisibleForTesting` for test-only visibility
- See `DEVELOPER-GUIDE.md` for comprehensive style guide

### Testing Conventions
- **Unit tests** (`*Test.java`): Use Mockito, no database, run in parallel
- **Integration tests** (`*IT.java`): Use TestContainers (PostgreSQL/Elasticsearch), run sequentially in separate JVM forks
- Test resources in `src/test/resources/`
- `api` module publishes `tests` classifier JAR with test utilities

### Documentation Conventions

All project documentation lives in `docs/`. Two kinds, distinguished by filename — keep them apart:

- **`ALL-CAPS.md` — human-facing reference for CURRENT behavior.** What the code does today
  (`API.md`, `IDENTIFIER.md`, `XRELEASE.md`, `HIERARCHY-SYNC.md`, `DOI.md`, `OPENREFINE.md`,
  `DATASET-TEMPLATES.md`, `AUTHORMAP-GENERATOR.md`, `INTERPRETER-CORPUS.md`). These are living documents: when
  behavior changes, update them. They must never describe a plan or a future state.
- **`API-CHANGELOG.md` is the one append-only history among them:** every change a client of the public API can
  notice, by the prod deploy that shipped it. `/admin` and pipeline internals stay out; editor endpoints are marked.
  Two rules keep it current:
  - **Same commit:** a commit that changes the public API adds its entry under `## Not yet in production`. That covers
    endpoints, parameters, response fields, vocabulary values, status codes or headers, and behaviour such as search,
    matching, ids or exports. Write the entry for API users, newest first, with **Breaking** entries on top, and link
    the issue. The entry cannot name its own commit.
  - **Stamp first:** whoever edits the file next first stamps the entries already deployed.
    1. Read `https://api.checklistbank.org/version/history?minHours=24`.
    2. `git log -p <live sha>..origin/master -- docs/API-CHANGELOG.md` shows the entries still pending. Every other
       entry moves under a new `## <liveSince date> · <short sha>` heading, with the live since line and a compare
       link like the sections below it.
    3. If the newest period grew because a later deploy within 24h was folded into it, update that heading instead.
- **Names are documented in the checklistbank repo**, not here: <https://www.checklistbank.org/about/names>
  (`public/about-md/names.md`, its diagram source in `docs/name-interpretation.dot`). `docs/NAMES.md` is only
  a link to it.
- **`YYYY-MM-DD-lower-case-name.md` — dated design records from agent/superpower sessions.** The
  intent, goals, explicit non-goals and rejected alternatives behind one change, as of that date.
  These are historical and are **not** kept up to date with the code — the date in the filename is
  the point of it. Don't read one as a description of current behavior.

Rules:

- **One doc per item.** A design record is the single surviving doc for its change. Implementation
  plans (task lists, checkboxes, line numbers, code snippets) are deleted once the work lands —
  they go stale immediately and the code is the truth. Salvage anything durable from a retired plan
  into the design record's `## Outcome` section first (deviations from the spec, assumptions that
  needed checking, what was deliberately left out).
- Give every design record a `Date:` and a `Status:` line, and state plainly when it has shipped or
  is not yet implemented.
- A design doc for something **not yet built** is a dated record, not an ALL-CAPS doc, however
  polished it looks.
- Cross-link with plain relative links within `docs/` and match the case exactly — macOS is
  case-insensitive, GitHub and the Linux build hosts are not.

### MyBatis Mappers
- XML mappers in `dao/src/main/resources/life/catalogue/db/mapper/*.xml`
- Java interfaces in `dao/db/mapper/*.java`
- Use `<sql id="...">` fragments for reusable SQL blocks
- Dynamic SQL with `<if>`, `<choose>`, `<foreach>`
- Every value coming from a request is bound with `#{}`. `${}` pastes text into the statement and is reserved for
  fragment properties (`${alias}`, `${table}`), integer dataset keys and java enum names (`${issue.name()}`,
  `${role}`). Wildcards and anchors are concatenated around the bound parameter: `ILIKE '%' || #{q} || '%'`,
  `~ ('^' || #{regex})`; a `Term` is bound with `typeHandler=life.catalogue.db.type.TermTypeHandler`, a jsonb
  filter is built with `jsonb_build_object(#{term, ...}, #{val})`. The dollar quoted `$Grtz5$%${q}%$Grtz5$` form
  that used to wrap search strings only hid the quote problem of interpolation; it was an injection
  (backend#1692) and `SqlInjectionMapperTest` guards every search mapper against its return.

### Adding a New Entity Type
1. Create model class in `api/src/main/java/life/catalogue/api/model/`
2. Create MyBatis mapper XML in `dao/src/main/resources/life/catalogue/db/mapper/`
3. Create MyBatis mapper interface in `dao/db/mapper/`
4. Create DAO in `dao/dao/`
5. Create REST resource in `webservice/resources/`
6. Add tests in all affected modules

### Working with Imports
- Format-specific parsers in `importer/{format}/` (coldp, dwca, acef, txttree)
- Add test data in `importer/src/test/resources/{format}/`
- Normalizer handles flat → hierarchical conversion
- Issue flagging in `api/vocab/Issue.java` - add new issue types as needed

### Database Schema Changes

There is **no Liquibase**. The schema is one hand written file and migrations are a hand kept log -
prod is migrated manually, dev is usually wiped and rebuilt from scratch.

1. Edit `dao/src/main/resources/life/catalogue/db/dbschema.sql`, the canonical schema.
   `InitDbUtils.SCHEMA_FILE` points at it and both the `init` command and `PgSetupRule` apply it
   verbatim, so every integration test runs against exactly this file.
2. Append the DDL you would run on prod to `dao/src/main/resources/life/catalogue/db/dbschema.md`,
   as a new `#### YYYY-MM-DD <what changed>` section at the **top** of the PROD changes list, with a
   fenced `sql` code block. Say why, and note any data backfill or the order it has to run in
   relative to the deploy.
3. Update the MyBatis mappers (column lists in the `SELECT`/`COLS`/`PROPS` fragments are paired by
   position - keep them aligned) and the entity models.
4. Adding a value to a java enum that is also a pg enum means a matching `ALTER TYPE ... ADD VALUE`
   in *both* files, or `PgSetupRuleTest.pgEnums` fails - it compares each java enum to
   `enum_range()` in postgres, in both directions.
   Renaming a constant keeps the old name as `@JsonAlias` on it, spelled like the old constant: `VocabularyUtils`
   lookups, the Jackson deserializers, query params, `EnumParser` and `BaseEnumSetTypeHandler` all accept it. Prod
   then needs `ALTER TYPE ... RENAME VALUE` and an ES `_update_by_query` of the documents carrying the old name, after
   taxon-ws is on the new version (see
   [`docs/2026-12-03-renamed-vocabulary-values.md`](docs/2026-12-03-renamed-vocabulary-values.md)).
   Settings are jsonb and name enum values, settings too, in their written form (`provisionally accepted`): the
   `settings` of `sector`, `sector_profile` and `dataset`. Renaming or removing a constant they may hold also needs a
   jsonb update of those rows. `POST /admin/settings/check` (admins, rw server) lists what is still left, and a sync
   refuses settings that do not fit the code (`SettingsCompliance`).
5. Seed data lives in `dao/src/main/resources/life/catalogue/db/data.sql` (`InitDbUtils.DATA_FILE`).
6. Run `init` to rebuild a local db, and a mapper test of the touched table to prove the DDL and the
   mapper still agree.

### Dropwizard Patterns
- **Bundles** (registered in `WsServer.initialize()`): Configure cross-cutting concerns (auth, CORS, database, etc.)
- **Resources** (Jersey endpoints): Use `@Path`, `@GET/@POST/@PUT/@DELETE`, extend `AbstractDatasetResource` or `AbstractGlobalResource`
- **Commands** (CLI): Implement `EnvironmentCommand` or `ConfiguredCommand`, register in `WsServer`
- **Health Checks**: Implement `HealthCheck`, monitor at `/healthcheck` admin endpoint

### Configuration
- Main config: `webservice/src/main/resources/config.yaml` (Dropwizard YAML format)
- Local development: Create `config-local.yml`, use `LocalAuthFilter` to bypass GBIF registry authentication
- Environment-specific configs can override with Java properties

### Debugging Tips
- Enable MyBatis logging: Set `org.apache.ibatis` logger to DEBUG in config
- Enable app logging: Set `life.catalogue` logger to DEBUG
- Use IDE debugger with `WsServer` main class, args: `server /path/to/config.yml`
- Check admin endpoints: `http://localhost:8081/healthcheck`, `http://localhost:8081/metrics`
- Slow queries: Use `EXPLAIN ANALYZE` in PostgreSQL

## Common Tasks

### Importing a Dataset
```bash
# Via API
curl -X POST -H "Content-Type: application/json" \
  -d '{"datasetKey": 1000, "priority": false}' \
  "http://localhost:8080/importer/queue"

# Via CLI (rare, usually done via API)
# Imports are normally triggered through the web API
```

### Rebuilding Name Index
```bash
java -jar target/webservice-1.0-SNAPSHOT.jar index config.yml
```

### Creating a Dataset Release
Releases are versioned snapshots of managed projects. Typically done via API:
```bash
POST /dataset/{projectKey}/release
```

### Exporting a Dataset
```bash
# Via CLI
java -jar target/webservice-1.0-SNAPSHOT.jar export \
  --format COLDP --dataset-key 1000 --output /path/to/export config.yml

# Via API
GET /dataset/{key}/export.zip?format=COLDP
```

## Important Files

| Purpose | Path |
|---------|------|
| Main application | `webservice/src/main/java/life/catalogue/WsServer.java` |
| Configuration | `webservice/src/main/resources/config.yaml` |
| API models | `api/src/main/java/life/catalogue/api/model/` |
| Vocabularies | `api/src/main/java/life/catalogue/api/vocab/` |
| DAOs | `dao/src/main/java/life/catalogue/dao/` |
| MyBatis mappers | `dao/src/main/resources/life/catalogue/db/mapper/` |
| Import logic | `importer/src/main/java/life/catalogue/importer/` |
| REST endpoints | `webservice/src/main/java/life/catalogue/resources/` |
| Assembly/Sync | `core/src/main/java/life/catalogue/assembly/` |
| Database schema | `dao/src/main/resources/life/catalogue/db/dbschema.sql` (migration log: `dbschema.md`) |

## Prerequisites

- Java 25 JDK
- Maven 3.9.5+
- PostgreSQL 17
- Elasticsearch 8.1.3 (optional, for name usage search)
- Docker (for TestContainers in integration tests)

## External Dependencies

- **Dropwizard 5.0.0**: Web framework (includes Jersey, Jackson, Jetty, Metrics)
- **MyBatis 3.5.19**: SQL persistence
- **GBIF libraries**: name-parser, dwc-api, dwca-io (taxonomic name parsing and Darwin Core support)
- **Elasticsearch 8.1.3**: Name usage search indexing
- See `pom.xml` for full dependency list (Dropwizard BOM manages most transitive versions)

## References

- [Dropwizard Documentation](https://www.dropwizard.io/en/release-5.0.x/)
- [MyBatis Documentation](http://www.mybatis.org/mybatis-3/)
- [GBIF Name Parser](https://github.com/gbif/name-parser)
- Developer guide: `DEVELOPER-GUIDE.md`
- API documentation: `docs/API.md`
