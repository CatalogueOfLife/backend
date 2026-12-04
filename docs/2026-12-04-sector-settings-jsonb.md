# Sector settings as one jsonb object

Date: 2026-12-04
Status: implemented on `feat/sector-settings-jsonb`, not deployed. The checklistbank change that has to ship first
is not done yet.

## Intent

A sector's sync settings are 15 typed columns of `sector`, while a sector profile keeps the very same settings as one
`SectorSettings` jsonb object (`sector_profile.settings`). Every new setting therefore costs DDL, a mapper edit and a
prod migration, and the hierarchy sync is about to get a new one: how much of the source synonymy it copies
(backend#1720). The settings of a sector move into one jsonb object like a profile's, so that

- a new setting is a field of `SectorSettings` and a line in `SectorSettingsResolver`, nothing else;
- a sector and a profile store and show their settings the same way, and the sync merges the profiles down onto the
  sector as one object;
- the API is consistent: a sector carries its settings as a nested `settings` object, the shape profiles and the
  effective settings endpoint already have.

Stored JSON is read leniently - an unknown key is ignored - so that two app versions of a blue-green deploy can read
each other's rows. That leniency also lets the stored values drift from the code unnoticed, e.g. after a setting or
an enum value is renamed. A built-in check reports every stored settings object the current code does not read
cleanly.

## Goals

- `sector.settings JSONB NOT NULL DEFAULT '{}'` replaces the 15 setting columns.
- The sector JSON of the API nests the settings: `{"id": 4, "mode": "attach", ..., "settings": {"ranks": [...]}}`.
- The sync resolves defaults, profiles and the sector's own `settings` and hands the sync the effective settings as
  the sector's `settings`.
- A compliance check of all settings jsonb, run once in the background when the rw server starts and reported as a
  health check. A sync refuses to run on settings that fail it.
- The prod migration in `dbschema.md`, in two steps around the deploy.
- The checklistbank UI edits the nested shape.

## Non-goals

- The synonymy setting itself. It follows as its own change and is the first setting that needs no DDL.
- Merging settings in SQL. jsonb `||` would give "nearest wins" for every key, but blocklists are unioned and an empty
  list means "not set"; the Java resolver stays the one place that layers settings.
- Keeping the flat sector JSON or a database view with the old columns. Sectors are hardly used by the public, and
  no SQL in this repo, in taxon-ws or in the UI filters on a setting column.
- Rewriting non-compliant rows automatically. See the check.

## Anti-goals

- **An editor loses settings in the switch.** The API ignores unknown properties, so the current UI saving a sector
  against the new API would send its settings as flat properties that are dropped, and no `settings` at all - which
  would empty them. The deploy order below rules that out.
- **A stale key makes a sector unreadable.** Reading stays as lenient as it is: an unknown key is ignored. An unknown
  enum value fails the read, as it does today for a profile (`PermissiveEnumSerde`) and for the enum columns, and a
  dataset setting value that does not convert fails as well (`SettingsDeserializer`). The check reports both kinds.

## What exists today

- The 15 settings: `ranks`, `entities`, `nameTypes`, `nameStatusExclusion`, `taxonomicStatusExclusion`,
  `nameFilter`, `extinctFilter`, `copyAccordingTo`, `removeOrdinals`, `createImplicitNames`, `code`,
  `authorshipUpdate`, `issueExclusion`, `blockedNames`, `blockedNamePatterns` (see
  [SECTOR-SETTINGS.md](SECTOR-SETTINGS.md)). `Sector` and `SectorSettings` both implement `SyncSettings`; the JSON
  of a sector is flat.
- Only `SectorMapper.xml` reads and writes the setting columns, as whole values: the `SELECT` fragments, `COLS_NO_SUBJECT`
  / `PROPS` for insert and update, and the release copy of sectors, which reuses `COLS_NO_SUBJECT`. Every other query
  on `sector` uses `mode`, `placeholder_rank`, the subject and target columns, attempts and keys - all of which stay
  columns. `SectorSearchRequest` has no settings filter.
- `SectorRunnable` resolves `EffectiveSectorSettings` and copies them onto the loaded `Sector` with
  `SyncSettings.copy`; `TreeBaseHandler`, `TreeMergeHandler`, `SectorSync` and `HierarchySync` then read the flat
  getters of the sector.
- Profiles store `SectorSettings` with `SectorSettingsTypeHandler` (`ApiModule.MAPPER`: `NON_EMPTY` inclusion, enums
  in lower case with spaces, unknown properties ignored).
- Dataset settings are a jsonb map keyed by `Setting` (`dataset.settings`, `SettingsTypeHandler`), which skips keys
  that are no setting any more.
- The checklistbank UI edits sector settings flat in `SectorForm.jsx` and `SectorDuplicates`, and shows them with the
  shared `components/SectorSettings` (`settingsMeta.js`, `SectorSettingsFields.jsx`, `EffectiveSettingsSummary.jsx`),
  which the profile form uses nested already.

## Approaches

1. **All settings in one jsonb** (chosen). One storage format and one type handler for sectors and profiles, no DDL
   for new settings, a nested API. Costs a data migration, Postgres no longer checks enum values inside the json
   (profiles already live with that), and the setting columns can only be dropped once the old app is gone.
2. **Columns stay, jsonb for new settings only.** Smallest change and no data migration, but settings would live in
   two places for good, split only by when they were added.
3. **One column per setting**, as today. Typed and checked by Postgres, but DDL, mapper and migration work for every
   setting.

Markus chose 1, with the nested API and the compliance check (2026-12-04).

## Design

### Storage

`sector.settings JSONB NOT NULL DEFAULT '{}'`, written and read with `SectorSettingsTypeHandler`, exactly like
`sector_profile.settings`. The 15 columns are dropped. `placeholder_rank`, `use_x_release`, `priority`, `mode` and
`note` stay columns: they belong to one sector and are no sync settings.

### Model and API

- `Sector` holds `@NotNull @Valid SectorSettings settings`, never null, like `SectorProfile`. Its 15 flat fields and
  accessors go, and it no longer implements `SyncSettings`. `equals`/`hashCode` include `settings`.
- The sector JSON nests the settings under `settings`, the shape of a profile. Flat setting properties sent by a
  client are ignored like any unknown property.
- `SectorSettingsResolver.resolve` takes the sector's `settings` as the sector level. `SectorRunnable` sets the
  effective settings as the loaded sector's `settings`, so the sync code reads `sector.getSettings().getRanks()`
  where it read `sector.getRanks()`.
- `SectorDao.validate` keeps rejecting regexes that do not compile (`SectorProfileDao.validatePatterns`), reading them
  from `settings`.
- A `PUT` replaces the whole sector, `settings` included: a request without `settings` empties them, as a request
  without the flat settings nulls them today. Any write rebuilds the stored object from the model, so the next edit of
  a sector or profile drops keys the code does not know. That is accepted: such a key is either stale - the check
  reports it, and a migration should have removed it - or was written by the newer app in the minutes of a deploy.

### Compliance check

**Compliant** means the current code reads the stored object strictly and writes it back the same:

- every key is a known setting;
- every value has the right type, and every enum value is a current constant - not unknown, and not a former name
  only accepted through its `@JsonAlias`;
- the regexes (`nameFilter`, `blockedNamePatterns`) compile.

Re-serializing the strictly parsed object and comparing it with the stored jsonb, lists compared as sets, catches
unknown keys and old enum names alike.

It covers every row of `sector` (projects and releases alike), `sector_profile` and `dataset`, deleted datasets and
releases included. For dataset settings, compliant means every key is a `Setting` and its value converts to that
setting's type. Releases and deleted rows are included on purpose: a renamed setting or enum value has to be migrated
in every row, and the check is what proves the migration complete. Dataset rows carrying keys that are no setting any
more exist (that is why `SettingsDeserializer.keysFromJson` skips them), so the migration below removes those keys; the
app ignores them already, so nothing is lost.

It runs once, when the rw server starts, in the background so that startup does not wait for it. Stored settings only
change through the app, which writes compliant objects, through a code change, which arrives with a restart, and
through SQL migrations, so there is no cron job. To see the effect of a migration or a fix without a restart, admins
run it again by hand:

- `POST /admin/settings/check` runs the check and answers the new report, which replaces the last one;
- `GET /admin/settings/check` answers the last report without running anything, in full - the health check only
  shows a few examples.

The report lists table, dataset key, id and the problems of each non-compliant object; each is also logged as a
warning. The health check `settings` reads it:

- **healthy** until the first check has finished, and while the job executor is stopped;
- **unhealthy**, with the count and a few examples, once the executor runs and the last report lists anything.

The deploy scripts poll `/healthcheck` until it answers 200 and abort the deploy on any error code. `redeploy.sh`
starts the components of the new app only after that poll passed, so a deploy never depends on the result, and the old
app, whose components are stopped, stays healthy as `OutboxHealthCheck` does. The executor is also what runs the syncs
that refuse non-compliant settings, so the check turns red exactly when that refusal can happen. A fixed delay, say 10
minutes after startup, was considered: it relies on every deploy passing its poll within the delay and turns red on an
app that runs no jobs at all. Varnish does not probe `/healthcheck`; it only exposes it read-only under `/monitor`.

**A sync refuses non-compliant settings.** Before it resolves its settings, a sector sync checks the stored settings
of its sector and of every profile matching it, and fails with the check's message if any is not compliant. An
ignored key would otherwise drop its setting silently - a stale `ranks` key lets the sync copy every rank. The price is
accepted (Markus, 2026-12-04): one stale key in a widely matching profile, like the publisher sectors profile, fails
every sector it matches, the merges of an XRelease included. The API keeps showing such sectors and profiles.

Nothing is rewritten automatically: an unknown key may come from the newer app of a deploy in progress or a
rollback, and dropping it would lose a setting. A renamed setting or enum value gets its jsonb update in
`dbschema.md`, next to the `ALTER TYPE ... RENAME VALUE` the CLAUDE.md schema rules already ask for.

### Migration

`dbschema.sql` gets the column and loses the 15. `dbschema.md` gets two entries:

1. **Before the deploy:** `ALTER TABLE sector ADD COLUMN settings JSONB NOT NULL DEFAULT '{}'` and an `UPDATE` that
   builds the object from the columns. It has to write what the code writes: enum values in lower case with
   underscores turned into spaces, no key for a null value or an empty array, `false` kept. The old app ignores the
   new column. The same step removes the keys of `dataset.settings` that are no `Setting`.
2. **After the old app is gone:** drop the 15 columns and the pg enum `SECTOR_AUTHORSHIPUPDATE`, which only
   `authorship_update` used; `PgSetupRuleTest.pgEnums` loses its entry for `Sector.AuthorshipUpdate`.

The backfill runs again right after traffic switches, for the sectors the old app created or changed since the first
run - new sectors and release copies have `settings = '{}'` while their columns are set. The window is minutes and
sector edits are rare.

The migration is proven on test, which holds a full copy of prod: run it, deploy the new app, read its report, and fix
the SQL and rerun the check with `POST /admin/settings/check` until the report is empty, before writing the final SQL
down for prod.

### UI and deploy order

The checklistbank change goes out first and edits the shape it reads: a sector that has `settings` is edited and sent
nested, one without is edited and sent flat as today. It then works against the old and the new API alike, so no
editor can empty a sector's settings in between. Once prod runs the new backend, the flat branch is removed. The
`components/SectorSettings` the profile form uses already work on a nested settings object, so the sector form
reuses them the same way.

The places that write or show sector settings:

- `SectorForm.jsx` edits them, also embedded in `SectorDuplicates`;
- `SectorDuplicates/index.jsx` shows them (`FILTER_PROPS`);
- `Priority.jsx` resends the whole sector it read, so it works with either shape;
- `ColTree.jsx` moves a sector in the tree with a `PUT` of only id, mode, subject and target. That already empties the
  sector's settings, priority and note today, as the update writes every column. It is fixed to send the whole
  sector.

Order: UI, migration step 1, backend deploy, backfill rerun, migration step 2, UI cleanup.

### Docs

- `SECTOR-SETTINGS.md`: the nested sector JSON, the storage, the check.
- `HIERARCHY-SYNC.md`: `authorshipUpdate` is read from the sector's settings.
- `CLAUDE.md`, schema changes: renaming a setting or an enum value used in settings needs a jsonb update of `sector`,
  `sector_profile` and `dataset` settings, verified by the check.

## Left to the builder

- Whether `SyncSettings` is folded into `SectorSettings`, its only implementer once `Sector` drops it.
- Whether the `Sector.Builder` keeps one method per setting, writing into `settings`, or takes a `SectorSettings`.
- The names of the check's classes and the exact report shape.

## Outcome

Built as designed. The builder's calls: `SyncSettings` stays, with `SectorSettings` its only implementer; the
`Sector.Builder` keeps one method per setting, writing into `settings`, and gained `settings(SectorSettings)`; the check
is `SettingsCompliance` (one object), `SettingsCheck` (all rows, keeps the last `SettingsReport`), `SettingsMapper`
(raw jsonb text) and the `SettingsHealthCheck`.

Found on the way:

- **Readers fail on values, not only skip keys.** An enum value no constant matches makes the jsonb type handlers
  throw, so a sync used to die in the mapper before it could check anything. The sync therefore checks the settings as
  stored, before any reader: the sector's raw jsonb and that of the profiles matching it, selected with the profile
  mapper's own selector SQL. The check runs when the sync starts, not when it is built: a refusal at construction left
  no trace in the sector's sync history, aborted a whole XRelease instead of failing its sector, and had the sync
  scheduler retry the sector without pause. Building a sync and the requests that read whole sectors first - all
  sectors of a project or of a source dataset, the scheduler's outdated sectors - still fail on an unreadable value with
  a mapper error; only removing a constant without migrating leads there, and the startup check names the row.
- **Unset reads differently.** The old `ranks` column defaulted to an empty array, the jsonb object leaves the key
  out, so an unset ranks setting reads as null. A null among the blocked names is kept by jsonb where the array
  handler dropped it; `NameBlocklist` skips it. Both mean the same to the sync.
- **The backfill rerun is bounded.** It covers the sectors written between migration step 1 and the traffic switch
  only: the new app no longer writes the old columns, so an open ended rerun would overwrite its edits with stale
  values. The backfill also drops duplicate and null array elements and an empty name filter, and the removal of
  unknown dataset keys compares keys the way the app reads them, so no readable key is lost.
  `SectorSettingsMigrationIT` runs the backfill against the old columns.
- **Fixtures.** The sector YAML files of the merge tests were flat and silently lost their settings; they are nested.
- **Dataset settings.** Compliant also means the key is stored in its current spelling and the value has the type of
  its setting, a single character for a `Character` setting, a list for one that takes several values.
- `SectorSettings` is registered last in the kryo pool, so no existing id moves.
