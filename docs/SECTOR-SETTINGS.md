# Sector settings and profiles

A sector's settings steer what a sync copies from its source and how. They can be set on the sector itself or,
for any number of sectors at once, in a **sector profile** of the project. The design record is
[2026-10-05-sector-profiles.md](2026-10-05-sector-profiles.md).

## The settings

| Setting | Type | What it does | Combines | Modes |
|---|---|---|---|---|
| `ranks` | ranks | Only accepted names of these ranks are synced (synonyms below species always) | nearest | tree syncs |
| `entities` | entity types | Which entities are synced | nearest | tree syncs |
| `nameTypes` | name types | Only names of these types are synced | nearest | tree syncs |
| `nameFilter` | regex | Only names whose scientific name fully matches are synced | nearest | tree syncs |
| `extinctFilter` | boolean | `true` syncs extinct taxa only, `false` extant ones only | nearest | tree syncs |
| `copyAccordingTo` | boolean | Keep the accordingTo of synced usages | nearest | tree syncs |
| `removeOrdinals` | boolean | Remove the ordinals of synced taxa | nearest | tree syncs |
| `createImplicitNames` | boolean | Create implicit genera and species | nearest | tree syncs |
| `code` | nom. code | Force this code onto every synced name | nearest | tree syncs |
| `authorshipUpdate` | NONE, MISSING, ALWAYS | Copy the source authorship onto matched names | nearest | HIERARCHY |
| `copySynonyms` | boolean | Copy the synonyms the source has for the accepted taxa it shares with the project | nearest | HIERARCHY |
| `foldAutonyms` | boolean | Fold an autonym the project does not have into its species: its synonyms become synonyms of the species. See [HIERARCHY-SYNC.md](HIERARCHY-SYNC.md) | nearest | HIERARCHY |
| `nameStatusExclusion` | nom. status | Names with these statuses are not synced | union | tree syncs |
| `taxonomicStatusExclusion` | taxonomic status | Usages with these statuses are not synced, e.g. `misapplied`. An excluded accepted taxon takes its synonyms along | union | tree syncs |
| `issueExclusion` | issues | Names whose source record carries one of these issues are not synced | union | tree syncs |
| `blockedNames` | names | Names never synced, matched with or without authorship, case insensitive | union | tree syncs |
| `blockedNamePatterns` | regex | Case insensitive patterns searched in the name label; a match is never synced | union | tree syncs |

**Tree syncs** are ATTACH, UNION and MERGE sectors. A HIERARCHY sector applies none of the filters; it only reads
`authorshipUpdate`, `copySynonyms` and `foldAutonyms`. A filtered taxon is skipped together with its synonyms, while its children attach to the next kept
parent. An editorial decision of mode REVIEWED keeps a usage whatever the filters say. The sector import counts every
skipped usage by reason, e.g. `BLOCKED_NAME`, `ISSUE_EXCLUSION` or `TAXONOMIC_STATUS`.

`blockedNamePatterns` are matched with an unanchored `find()` against the name label, which includes the authorship.
A pattern therefore cannot be restricted to the name portion, and one broad enough to catch a rank marker also hits
real authors and book citations - `Willd., Sp. Pl.` or `Sp. Bate, 1856` for a `sp.` pattern.

Name and issue exclusions used to be part of the XRelease config as well. They are sector profile settings only now:
a merge only profile does what the release config did.

Settings that only make sense for one sector stay on the sector: `mode`, `subject`, `target`, `placeholderRank`,
`useXRelease`, `priority` and `note`.

A sector holds its own settings in a nested `settings` object, the same shape a profile has. It is never null, and a
setting it leaves out is not set. Setting properties sent at the top level of a sector are ignored, and a `PUT`
replaces the whole sector, so a client has to send the `settings` it read back with every update:

```json
{
  "id": 4,
  "mode": "attach",
  "subject": {"id": "6MB3T", "name": "Poaceae", "rank": "family"},
  "priority": 2,
  "settings": {"ranks": ["genus", "species"], "createImplicitNames": false}
}
```

## Levels

A sync resolves every setting from three levels, lowest first:

1. **Built-in defaults**:
   - all entities;
   - ranks FAMILY to FORM for MERGE sectors, all ranks for the other modes;
   - `createImplicitNames` true;
   - `copyAccordingTo` and `removeOrdinals` false;
   - `authorshipUpdate` NONE;
   - `copySynonyms` and `foldAutonyms` true;
   - no filters, no code.
2. **The matching profiles**, in ascending `position`, ties broken by id.
3. **The sector.**

**Nearest** means the highest level that sets a value wins. Null, and an empty list, mean "not set", so a level
cannot set "no entities at all". **Union** means the lists of all levels add up, so no level can lift a block set
below it.

## Profiles

A profile has a `title`, a `description`, a `position`, a `selector` and `settings`, the latter holding any of the
settings above. The selector decides which sectors of the project it applies to:

| Selector field | Matches sectors |
|---|---|
| `modes` | of these modes |
| `datasetTypes` | whose source dataset has one of these types, e.g. `ARTICLE` |
| `publisherKeys` | whose source dataset is published by one of these GBIF publishers |
| `anySectorPublisher` | whose source dataset is published by any of the project's sector publishers |
| `subjectDatasetKeys` | from these source datasets |
| `sectorKeys` | these very sectors |

Fields combine with AND, the values within one field with OR. An empty field places no restriction, so an empty
selector matches every sector, which is how the project-wide defaults are kept.

When an XRelease creates merge sectors for the datasets of the sector publishers and no profile of the project selects
`anySectorPublisher` yet, it first creates a "Publisher sectors" profile with the ranks GENUS to FORM. Curators may
change that profile; it is only recreated if no publisher profile is left.

Membership is evaluated whenever a sector is synced. A sector created later, e.g. by an XRelease for a new dataset of
a sector publisher, joins every profile it matches. Publisher and type are read from the source dataset as it is now.

## API

| Request | |
|---|---|
| `GET /dataset/{key}/sector/profile` | The profiles of a project or release, in cascade order |
| `POST /dataset/{key}/sector/profile` | Create a profile (editors). A regex that does not compile is rejected |
| `GET`, `PUT`, `DELETE /dataset/{key}/sector/profile/{id}` | Read, update, delete one profile |
| `GET /dataset/{key}/sector/profile/{id}/sector` | The sectors the profile selects right now |
| `GET /dataset/{key}/sector?profileKey={id}` | The same, combined with any other sector search filter |
| `POST /dataset/{key}/sector/profile/preview` | The sectors a profile with the posted selector would select right now, to preview a selector before saving it |
| `GET /dataset/{key}/sector/{id}/settings` | The settings a sync of the sector uses, and where each comes from |

The publisher sectors profile:

```json
{
  "title": "Publisher sectors",
  "position": 2,
  "selector": {"modes": ["merge"], "anySectorPublisher": true},
  "settings": {"ranks": ["genus", "species", "subspecies", "variety", "form"]}
}
```

The effective settings of one sector, abbreviated:

```json
{
  "settings": {"ranks": ["genus", "species", "subspecies", "variety", "form"], "createImplicitNames": false, "...": "..."},
  "sources": {"ranks": "profile:3", "createImplicitNames": "profile:1", "code": "sector", "extinctFilter": "default",
              "issueExclusion": "profile:1,sector"}
}
```

## Releases

A release copies the profiles along with its sectors, and a release sector's effective settings are resolved against
the profiles of its own release:

- **A base release** copies the project's profiles as they are when it is made.
- **An extended release** takes the project's profiles as well, not those of its base release. Its merge sectors are
  synced with the project's profiles at the time of the XRelease.

The effective settings of a release sector are a close reconstruction, not a record. Publisher and type are read
live from the source dataset. A hierarchy sector in a release points to the release it read, so a
`subjectDatasetKeys` selector naming the project misses it. Releases made before profiles existed carry only the
profiles the migration created, and their sectors keep the settings stored on them.

## Compliance

Settings are stored as jsonb: the `settings` of `sector` and `sector_profile` hold a settings object, keyed by the
setting names above, with enum values in their written form (`"ranks": ["species"]`). The readers are lenient: they
skip a key they do not know and accept enum values in other spellings, so stored settings can drift from the code
unnoticed - a renamed setting would simply no longer apply.

Stored settings are **compliant** when every key is a current setting, every value has the type of its setting and is
stored the way the code writes it today, and every regular expression compiles. Null, an empty list and an empty
string mean not set and are compliant.

A sync, merge or hierarchy, refuses to run when the stored settings of its sector or of a profile matching it are not
compliant. It checks them when it starts, as stored, before any reader sees them, and fails with an error that names
where each problem is and the key it is about:

```
Sector 3:42 cannot be synced, its stored settings do not fit the current code: profile 7: rank: unknown setting
```

The sync is requested and queued like any other and fails before it changed anything, so the sector keeps its content
and the failed attempt with its error is in the sector's sync history. An extended release fails that one merge sector,
or the whole release if it is configured to fail on sync errors. Deleting a sector does not look at settings.

The rw server checks every stored settings object once when it starts, in the background: those of all sectors and
sector profiles, of projects and releases alike, and the `settings` of all datasets, deleted ones included. For a
dataset, compliant means every key is a dataset `Setting` and its value has that setting's type in its stored form. Each
problem is logged as a warning. Nothing is changed: fixing stored settings is a deliberate data change, a jsonb update
in `dbschema.md` next to the schema change that made them stale. Admins rerun the check by hand to see the effect of
such a fix without a restart:

| Request | |
|---|---|
| `POST /admin/settings/check` | Runs the check and answers the new report, which replaces the last one |
| `GET /admin/settings/check` | The last report, without running anything; 204 while the first check runs |

```json
{
  "started": "2026-12-04T10:00:00",
  "finished": "2026-12-04T10:00:03",
  "checked": 9214,
  "compliant": false,
  "problems": [
    {"table": "sector_profile", "datasetKey": 3, "id": 7, "problems": ["rank: unknown setting"]}
  ]
}
```

Every problem starts with the key it is about. `table` is `sector`, `sector_profile` or `dataset`; for a dataset the id
is its key.

The health check `settings` reads the last report. It is healthy until the first check has finished and while the job
executor is stopped, and unhealthy once the executor runs and the report lists anything, naming the count and up to
five examples. The executor is what runs the syncs that refuse such settings, so the check turns red exactly when a
refusal can happen; a deploy, which polls the health of the new app before it starts its components, never depends on
it.
