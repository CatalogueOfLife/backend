# ChecklistBank API changelog

This lists what changed in the public API at `https://api.checklistbank.org`, newest first, since version 1.0.0 of the
backend (2026-03-25). It covers everything a client can notice:
- endpoints, parameters, response fields, vocabulary values, status codes and headers;
- the behaviour of search, name matching, identifiers and downloads.

Changes to endpoints that only the editors of a dataset or project use are marked *(editors)*. Administrative endpoints
under `/admin` and the internals of imports, syncs and releases are not listed.

Within a section, **Breaking** changes come first: those that can break an existing client. Every entry links the
commits and issues behind it. The general [API guide](https://www.checklistbank.org/about/API) and the
[OpenAPI description](https://api.checklistbank.org/openapi) describe the API as it is now. Questions go to the
[mailing list](https://lists.gbif.org/postorius/lists/col-users.lists.gbif.org/), problems to the
[issue tracker](https://github.com/CatalogueOfLife/backend/issues).

## Deploys instead of versions

Production runs the latest build of the master branch and is redeployed often, so there are no release numbers to
refer to. Each section below is one deploy to production. Its heading gives the day it went live (UTC) and the commit
it runs, and it links the full diff from the deploy before it.

A deploy that was live for less than 24 hours is folded into the one that replaced it. The section then keeps the start
of the first deploy and the commit of the last.

- `GET /version` names the commit running now.
- `GET /version/history?minHours=24` lists the deploys and when each was live, folded the same way. The server records
  every deploy itself; the history before that was reconstructed from the request log and goes back to 2026-08-20.
- Sections marked *approximate* predate 2026-08-20. Their deploy time is exact, but the commit was inferred as the
  newest one on master at the time.

## Not yet in production

### Breaking
- GBIF species match (`/match/gbif`, `/dataset/{key}/match/gbif`): `taxonID` is no longer looked up as a ChecklistBank
  usage id. Send that as `usageKey`, which is now used alone, as GBIF's matching-ws does. `taxonID` is an id of a
  source dataset now, see below, and an occurrence's own taxonID can no longer hit a usage id by accident
  ([#1475](https://github.com/CatalogueOfLife/backend/issues/1475)).

### Added
- Matching mode `FUZZY` (`/vocab/matchingmode`, `mode` of `/match/nameusage`, `/dataset/{key}/match/nameusage` and
  matching jobs): `RELAXED` plus a match of a name the dataset does not hold to the one name of it that differs by a
  typo, flagged with the new issue `matching fuzzy`. A single word, such as a genus or family, is only matched so within
  the taxon its classification places it in. Only datasets with a persistent matcher store support it, others
  are matched `RELAXED`. The GBIF species match of the matching server uses it unless `strict` is sent, as matching-ws
  does; `/dataset/{key}/match/gbif` does not ([#1475](https://github.com/CatalogueOfLife/backend/issues/1475)).
- GBIF species match (`/match/gbif`, `/dataset/{key}/match/gbif`): the parameter `exclude` drops the usages it names and
  everything placed in them from the candidates. Usages carry their parsed name parts (`uninomial`, `genericName`,
  `specificEpithet` …) and name `type`, the response the `environments` of the accepted usage
  ([#1475](https://github.com/CatalogueOfLife/backend/issues/1475)).
- GBIF species match of the matching server: `taxonID`, `taxonConceptID` and `scientificNameID` are resolved through
  secondary datasets joined to the server's dataset, by default those matching-ws uses (GBIF, IUCN, IPNI, WoRMS, UKSI,
  Dyntaxa, ITIS, Wikidata and `col:` ids of the dataset itself). A match by id has `diagnostics.matchedID`. Ids that
  could not be used are listed in `diagnostics.issues` with GBIF's issue names, `TAXON_ID_NOT_FOUND` for one the source
  does not have and `TAXON_MATCH_TAXON_ID_IGNORED` for one no source recognises, or that leads to no usage. The
  response has the IUCN Red List category of the accepted usage as `additionalStatus`, `/match/gbif/metadata` lists the
  sources as `identifierIndexes` and `ancillaryIndexes`, and `GET /match/gbif/id/{identifier}` the usages of an id.
  On `/dataset/{key}/match/gbif` every id is flagged as ignored ([#1475](https://github.com/CatalogueOfLife/backend/issues/1475)).

### Changed
- Name matching (`/match/nameusage`, `/dataset/{key}/match/nameusage` and `/match/gbif`): a species aggregate or
  complex is no longer matched to the species it is named after, a narrower concept, but to an aggregate of that name
  if the dataset has one, else as a higher rank match to the subgenus or genus of that species. That applies whether
  the rank is sent or only shown by a marker in the name: `Galium mollugo agg.` sent without a rank used to match the
  species *Galium mollugo*, while the same name sent with the rank species aggregate matched the genus. Unless the
  mode is `STRICT`, the marker also wins over another rank sent with the name: `Bombus lucorum agg.` sent as a species
  is an aggregate and flagged as an inconsistent name
  ([portal-feedback#2935](https://github.com/gbif/portal-feedback/issues/2935)).
- Name parsing (`/parser/name`) and with it matching: the aggregate markers `aggr.`, `coll.`, `grp`, `gr.`, `cplx`,
  the French `groupe` and the German `Gruppe`, also in brackets like `(Groupe)` or `(agg.)`, and `gr.` before the
  epithet (`Rana gr. esculenta`) make a species aggregate, as `agg.` and `group` already did.
  `Arenaria serpyllifolia (Groupe)` used to have the author Groupe, which contradicted every authorship of the
  species ([name-parser-rust#263](https://github.com/gbif/name-parser-rust/issues/263)).
- With the project setting `unavailable bare names`, an unavailable bare name no longer keeps a merge from creating a
  name by the same author of another year, or one the source of the bare name also lists as available. Extended
  releases only use the bare names of species and below, so a nomen nudum of a genus no longer removes the genus and
  all its species ([#1604](https://github.com/CatalogueOfLife/backend/issues/1604)).
- Name matching (`/match/nameusage`, `/dataset/{key}/match/nameusage` and `/match/gbif`): a name whose candidates
  cannot be told apart, or all have an authorship that contradicts the query's, is matched to the deepest taxon all of
  them are placed in, as a higher rank match. `Eurycercus lamellatus` without a classification, two species of
  different authors in one genus whose name is ambiguous itself, used to match nothing and now matches the genus. A
  classification given with the name still wins where it leads elsewhere.

### Fixed
- Name matching (`/match/nameusage`, `/dataset/{key}/match/nameusage` and `/match/gbif`) and the stable identifiers of
  releases: an author whose surname starts with a particle is the same written as one word. `De Geer`, `DeGeer` and
  `Degeer` were three different authors, so a name with one of them matched no usage carrying another, and a release
  could give a usage a new identifier when its source changed the spelling
  ([#1475](https://github.com/CatalogueOfLife/backend/issues/1475)).
- Name matching (`/match/nameusage`, `/dataset/{key}/match/nameusage` and `/match/gbif`): a name sent with a rank that
  contradicts it, like `Culicoides sp.` sent as a genus, is matched to the genus or species it names as a higher rank
  match, not to a higher taxon of its classification. The given rank was still ignored when the name was found
  exactly, but a higher rank match without it was only used if the name found nothing at all with it
  ([#1649](https://github.com/CatalogueOfLife/backend/issues/1649)).

## 2026-12-17 · 9f9a946
Live since 2026-12-17 09:21 UTC. Diff:
[828b54f…9f9a946](https://github.com/CatalogueOfLife/backend/compare/828b54f39579...9f9a94617859).

### Breaking
- *(editors)* `GET` and `DELETE` of `/dataset/{key}/name/orphans` and `/dataset/{key}/reference/orphans` no longer take
  the parameter `before`, which limited them to orphans last modified before a given time. Neither the ChecklistBank
  UI nor any other client in the request logs used it. A request that still sends it lists or deletes all orphans.

## 2026-12-14 · 828b54f
Live since 2026-12-14 13:11 UTC. Diff:
[eeec44e…828b54f](https://github.com/CatalogueOfLife/backend/compare/eeec44e3fcce...828b54f39579).

### Added
- A project setting `unavailable bare names`, off by default
  ([#1604](https://github.com/CatalogueOfLife/backend/issues/1604)). With it on, sector syncs also copy the bare names
  of their source that have an authorship and a nomenclatural status of `not established` or `rejected`, and a merge
  does not create a taxon a source at least as trusted lists as such a name. The sector metrics count these under the
  new ignore reason `unavailable name` (`/vocab/ignorereason`, `ignoredByReasonCount`).
- Releases of such a project keep these bare names. The name usage search returns them with status `bare name`, the
  name counts of the release metrics include them, and exports leave them out unless bare names are requested. They
  have no stable identifier.
- *(editors)* `DELETE /dataset/{key}/name/orphans` keeps these bare names in a project that has the setting on.

### Fixed
- Matching (`/match`, OpenRefine reconciliation) of a name with a number too long for an int at the start of an
  epithet or strain label, like `Bacillus sp. 12345678901abc` or `Bacillus sp. 2015-0317-0001abc`, no longer fails
  with a `500`. The writing out of numerals in epithets since 35d4d67 tried to read the number, and the
  same error left names of NCBI, ENA and the Open Tree of Life without a names index match
  ([data#1916](https://github.com/CatalogueOfLife/data/issues/1916)).

## 2026-12-11 · eeec44e
Live since 2026-12-11 07:31 UTC. Diff:
[35d4d67…eeec44e](https://github.com/CatalogueOfLife/backend/compare/35d4d6776197...eeec44e3fcce).

### Breaking
- *(editors)* `POST /dataset/{key}/release` answers `400` while a hierarchy sector of the project is out of date: it
  was never synced, or a sector that is synced before it - any attach or union sector, or a merge sector with a
  priority ahead of it - was synced later. The message names both sectors. Sync the hierarchy sector again, or pass
  `force=true` to release the project as it is.

### Added
- *(editors)* Two settings of hierarchy sectors, both on by default
  ([#1720](https://github.com/CatalogueOfLife/backend/issues/1720)). `copySynonyms` turns the copy of the synonyms of the
  source off. With `foldAutonyms` an autonym the project does not have is folded into its species: the synonyms the
  source has for the autonym become synonyms of the species, and a project species the source has as one of them
  becomes a synonym of the species instead of bringing the autonym into the project. A project name of infraspecific
  rank still brings the autonym. Being the default, folding applies to the next sync of every hierarchy sector that does
  not turn it off. Settings and profiles (`/dataset/{key}/sector`, `/dataset/{key}/sector/profile`) accept both, and
  `GET /dataset/{key}/sector/{id}/settings` resolves them.

### Changed
- Identifiers a dataset takes from a reference with the setting `add identifiers from` are added at import only for a
  clean match of the name, no longer for an ambiguous one, which only flags the issue `matching ambiguous`. A name is
  matched as it is stored: a name the source declares as other (`NT=other` in a text tree) is matched by its whole name
  and no longer parsed again, so an informal group like `Prunus domestica subsp. domestica (Gro-10)` no longer gets the
  identifier of the autonym. Takes effect with the next import of the dataset
  ([#1720](https://github.com/CatalogueOfLife/backend/issues/1720)).
- *(editors)* When several project names carry the same source identifier, the sync of a hierarchy sector also makes
  every other copy of the name that keeps it a synonym of the accepted name it ends up with: the same canonical name,
  with no contradicting rank, authorship or code. Before, only the former accepted name of a winning synonym followed,
  and a duplicate such as a second *Calammophila* stayed accepted. Different names and homonyms are still left as they
  are and listed in the sync warning ([#1720](https://github.com/CatalogueOfLife/backend/issues/1720)).
- *(editors)* The sync of a hierarchy sector gives the project names it identifies above genus the rank of the source,
  also onto a name with an uncertain rank above genus or without a rank. A genus and the names below keep their rank. The
  source is recorded as the secondary source of the rank of the name
  ([#1720](https://github.com/CatalogueOfLife/backend/issues/1720)).
- The archive validator (`POST /validator`) takes the same uploads as an import into a dataset (`POST /importer/{key}`):
  besides zip and gzip archives also a single data file as `text/csv`, `text/tsv`, `text/plain` or yaml, and Excel
  spreadsheets. The name of the file is read from the `X-File-Name` header, also for archives. A single ColDP file such
  as `NameUsage.csv` is recognised by its name, so without it the validation failed with an unknown format
  ([CatalogueOfLife/checklistbank#1771](https://github.com/CatalogueOfLife/checklistbank/issues/1771)).
- The live job queue (`GET /job`, also with `datasetKey`) lists the `running` and `queued` jobs in the order they run:
  by priority, then in the order they were submitted. Before, the order was random, so the sector syncs of a project
  looked reversed or shuffled although they ran in their sync order.
- Matching (`/match`, OpenRefine reconciliation) of a cultivar, like `Nematanthus 'Carnival'`, falls back to its genus or
  species also when the reference has more than one usage of that name. The cultivar code inferred for the
  query removed every botanical candidate, so there was no match at all. A uninomial followed by a quoted phrase, such as
  an identification note, is matched to a taxon above genus when there is no genus of that name:
  `Psocodea "Psocoptera hairy wings"` to the order Psocodea ([gbif/checklistbank#326](https://github.com/gbif/checklistbank/issues/326#issuecomment-7613209548)).
- *(editors)* Syncing all sectors of a project (`POST /dataset/{key}/sector/sync` with `all` or a `datasetKey`) queues
  them in a fixed order: attach and union sectors by the rank of their target, then hierarchy sectors without a
  `priority`, then hierarchy and merge sectors by `priority`, then merge sectors without one. Before, all sectors were
  ordered by their target alone. The priority of a sector now also decides when a hierarchy sector runs relative to
  the merge sectors of a project.
- *(editors)* A sector sync into a project keeps the `id` of the usages it copies. Every sync used to delete the taxa
  and synonyms of its sector and create them again under new ids; now the copy of a source usage has the id of its
  previous copy, and only a usage whose id changed in the source gets a new one. Ids of names and references still
  change with every sync. Usages other sectors or editors placed below a synced taxon stay there, also when the source
  made that taxon a synonym: they move to its accepted name instead of to the target of the sector.
- *(editors)* The sync of a hierarchy sector indexes the whole project again, so the name usage search of the project
  shows the parents and status the sync wrote, and it leaves a job log (`GET /job/{key}` as `text/plain`). It no longer
  moves usages that already sit below a parent as specific as the one a name match offers, and an accepted name that
  shares its source identifier with its own synonym becomes a synonym of the promoted one
  ([checklistbank#1770](https://github.com/CatalogueOfLife/checklistbank/issues/1770)).
- Matching (`/match`, OpenRefine reconciliation) of a cultivar or breed on an infraspecific taxon, like
  `Gallus gallus f. domestica 'Sumavanka'`, falls back to that taxon, `Gallus gallus f. domestica`, as a `HIGHERRANK`
  match. Before, it skipped it and matched the species.
  ([gbif/checklistbank#326](https://github.com/gbif/checklistbank/issues/326))

## 2026-12-09 · 35d4d67
Live since 2026-12-09 12:23 UTC. Diff:
[218a129…35d4d67](https://github.com/CatalogueOfLife/backend/compare/218a129ae33c...35d4d6776197).

### Added
- Import metrics (`/dataset/{key}/import`, `/dataset/{key}/import/{attempt}`) have a read only `mergedUsagesCount`: all
  taxa and synonyms an extended release merged from its sources, the sum of `mergedTaxaByRankCount` and
  `mergedSynonymsByRankCount`. *(editors)* The description template of a release config can quote the import metrics of
  the new release as `{metrics.*}`, e.g. `{metrics.taxaByRankCount.species,#,##0}`.
  ([#1725](https://github.com/CatalogueOfLife/backend/issues/1725))
- Matching (`/match`, OpenRefine reconciliation, the fuzzy name search, and the merges of releases) treats a numeral
  epithet and its Latin spelling as the same name, `Libellula 4-maculata` = `Libellula quadrimaculata`, and so too `ue`
  and `oe` and their plain vowel in epithets formed from a personal or place name, `muelleri` = `mülleri` = `mulleri`,
  `groenlandicus` = `grönlandicus`. Genus names and `ae` are not folded.
  ([data#1916](https://github.com/CatalogueOfLife/data/issues/1916))
- Extended releases write out numerals in the epithets of the zoological names they merge from their sources, as ICZN
  Art. 32.5.2 requires: `Hister 4-maculatus` becomes `Hister quadrimaculatus`, flagged with the new issue
  `NUMERAL_EPITHET_CORRECTED`. Other spellings stay as they came in.
  ([data#1916](https://github.com/CatalogueOfLife/data/issues/1916))

### Changed
- *(editors)* Creating or updating a sector (`POST /dataset/{key}/sector`, `PUT /dataset/{key}/sector/{id}`) with sync
  settings at the top level of the sector, the shape before they were nested in `settings`, answers `400` and changes
  nothing. Before, these properties were ignored and the sector was stored with empty settings.

## 2026-12-07 · 218a129
Live since 2026-12-07 17:22 UTC. Diff:
[8efac42…218a129](https://github.com/CatalogueOfLife/backend/compare/8efac42c52ca...218a129ae33c).

### Breaking
- COL aliases like `/dataset/COL26.5` follow the swapped naming of COL from the annual release 2026: the extended
  release carries the bare alias (`COL26`, `COL27.1`, version `2026`, `2027-01-23`) and the base release the suffix
  `Base` (`COL26 Base`, `COL27.1 Base`, version `2026 Base`). Earlier releases keep their names, so a bare alias resolves
  to the base release up to `COL26.11` and to the extended release from `COL26` on. The suffix `XR` resolves to the
  extended release under either naming (`COL26.11XR`, `COL27.1XR`) and the new suffix `Base` (or `BR`) to the base
  release (`COL26.11Base`, `COL27.1Base`). Aliases are no longer case sensitive in query parameters either.
  `3LR` and `3LXR` are unchanged.

### Added
- The vocabularies that come from the GBIF name parser, `/vocab/nametype`, `/vocab/rank` and `/vocab/rankgroup`, give
  a `description` for every value documented in the parser's source code, e.g. what makes a name `informal` or which
  ranks a rank group spans. It is plain text, with paragraphs, `- ` list items and markdown links. Values without
  documentation, like most ranks, have no `description`.
- Sources can declare a name type, so that informal labels like "Large mammal" are not parsed into the species *Large
  mammal*: ColDP `Name.type` and `NameUsage.nameType`, `col:nameType` in a DwC archive and `NT=other` in a TextTree.
  A name declared `other`, `identifier`, `formula` or `placeholder` keeps its name, authorship and rank exactly as
  given; `scientific` and `informal` leave it to the parser as before. A value that cannot be read is flagged with the
  new issue `NAME_TYPE_INVALID`. The ColDP export writes `nameType` for such names, the extended TextTree export
  `NT=`, and an editorial decision setting one of these types takes the name as it is.
  ([checklistbank#1769](https://github.com/CatalogueOfLife/checklistbank/issues/1769))

## 2026-12-04 · 8efac42
Live since 2026-12-04 18:46 UTC (2 deploys folded together). Diff:
[d8ef583…8efac42](https://github.com/CatalogueOfLife/backend/compare/d8ef58397b2f...8efac42c52ca).

### Breaking
- A sector carries its sync settings nested in `settings`, the object sector profiles use, in every response and
  request. `ranks`, `entities`, `nameTypes`, `nameStatusExclusion`, `taxonomicStatusExclusion`, `nameFilter`,
  `extinctFilter`, `copyAccordingTo`, `removeOrdinals`, `createImplicitNames`, `code`, `authorshipUpdate`,
  `issueExclusion`, `blockedNames` and `blockedNamePatterns` are no longer properties of the sector itself. Sent there
  they are ignored, so *(editors)* writing a sector in the old shape empties its settings.
  ([#1723](https://github.com/CatalogueOfLife/backend/pull/1723))
- The search across datasets, `GET` and `POST /nameusage/search`, answers `400` for `TAXON_ID`, `SECTOR_KEY` and
  `PUBLISHED_IN_ID`, as filter or facet. They address a record within one dataset and matched any other dataset using
  the same id; use `/dataset/{key}/nameusage/search` for them. `USAGE_ID` and `NAME_ID` remain filters but are refused
  as facets. ([af24aa8](https://github.com/CatalogueOfLife/backend/commit/af24aa833c70d1d9f4dcd813c5dbef88403cd676))

### Added
- `GET /version/history` lists the versions deployed to the server, newest first: `commitId`, `commitTime`,
  `buildVersion`, `liveSince`, `liveUntil` (absent for the current one) and the number of `deploys` a period stands for,
  all times in UTC. With `minHours=24` deploys live for less than a day are folded into the one that replaced them, as
  in this changelog. The history goes back to 2026-08-20.

## 2026-12-03 · d8ef583
Live since 2026-12-03 09:36 UTC (3 deploys folded together). Diff:
[e7006e5…d8ef583](https://github.com/CatalogueOfLife/backend/compare/e7006e593af2...d8ef58397b2f).

### Breaking
- The taxonomic group `Crustacean` is renamed `Crustaceans`. Responses, facets, `/vocab/taxgroup` and icon URLs like
  `/vocab/taxgroup/Crustaceans/icon.svg` use the new name. The old name stays accepted in query parameters, search
  filters, request bodies, `/vocab/taxgroup/Crustacean`, icon URLs, the taxonomic group parser and OpenRefine
  reconciliation. Clients comparing returned values with `Crustacean` must switch to `Crustaceans`.
  ([4f978ca](https://github.com/CatalogueOfLife/backend/commit/4f978ca6dc36f573e520a66899a1aac4c7f4f701))

### Added
- The source archive `/dataset/{key}/archive.zip` and the metadata formats of `/dataset/{key}` (EML `.xml`, YAML,
  CSL-JSON, BibTeX) send a `Last-Modified` header and answer a matching `If-Modified-Since` with `304 Not Modified`, so
  crawlers and caches can revalidate instead of downloading again. The archive dates from when its import attempt
  finished (an unfinished attempt is always served in full), the metadata from the latest of the dataset's created,
  modified, imported and deleted dates. The JSON representation of a dataset carries no `Last-Modified`.
  ([d8ef583](https://github.com/CatalogueOfLife/backend/commit/d8ef58397b2f5c29f047e2e0d817191295ef27df))
- **`/vocab/ignorereason`, sector sync metrics:** New ignore reason `RANK_SUFFIX`: a merge takes a source name whose
  suffix implies another rank to be the existing name of that rank (e.g. a genus Callianopsidae matching the family),
  attaches its children there and counts its dropped synonyms under this reason.
  ([29eb2eb](https://github.com/CatalogueOfLife/backend/commit/29eb2eb5ae369e4b8906cd14c4418ecd16f1fd61),
  [data#1920](https://github.com/CatalogueOfLife/data/issues/1920))

## 2026-11-30 · e7006e5
Live since 2026-11-30 13:41 UTC (2 deploys folded together). Diff:
[3d8e1a9…e7006e5](https://github.com/CatalogueOfLife/backend/compare/3d8e1a917cff...e7006e593af2).

### Added
- New dataset type-ahead `GET /dataset/suggest?q=` returning simple dataset objects (`limit` 20 by default, at most
  100). A numeric query matches the dataset key first, then the exact alias, an alias prefix, a title prefix, alias or
  title containing the query and finally every word as a prefix in the full text; articles rank lower unless their key
  or alias was given exactly, and all filters of `GET /dataset` apply on top. The `RELEVANCE` sort of `GET /dataset` now
  also weighs the text rank of articles lower; which datasets match and the total are unchanged.
  ([e30092a](https://github.com/CatalogueOfLife/backend/commit/e30092af75994b718ca953a453b3c717a99b84bd))
- Datasets, including the source datasets of a project or release, carry a read-only `gbifRegistered` timestamp: when
  ChecklistBank itself registered the dataset in GBIF, null for every other dataset, including those synced from GBIF.
  `GET /dataset`, `GET /dataset/keys` and the dataset filter of `POST /importer/batch` filter on it with
  `gbifRegistered=true|false`.
  ([e7006e5](https://github.com/CatalogueOfLife/backend/commit/e7006e593af281c5b89d39625223666e8b1e0730))

## 2026-11-27 · 3d8e1a9
Live since 2026-11-27 13:03 UTC. Diff:
[e901c7c…3d8e1a9](https://github.com/CatalogueOfLife/backend/compare/e901c7c304e6...3d8e1a917cff).

### Added
- **`GET /vocab/area/{gazetteer}`:{id}.geojson, `GET /vocab/gazetteer/{name}/overview`|map.svg|map-thumb.png:** Area
  shapes and gazetteer maps take an optional `variant`, so far only `eez`, which serves ISO countries together with
  their exclusive economic zone, e.g. `/vocab/area/iso:NO.geojson?variant=eez`. An area without a shape in the variant,
  every subdivision and any area of a gazetteer without variants, gets its default land shape, so clients can always ask
  for `eez`; the `overview`, `map.svg` and `map-thumb.png` of a missing variant answer 404. An unknown variant answers
  400. ([0b6434e](https://github.com/CatalogueOfLife/backend/commit/0b6434e51417ece21441d5e53407e081b23682fc),
  [#1719](https://github.com/CatalogueOfLife/backend/issues/1719))
- **`/vocab/issue`, names:** New INFO issue `GENUS_FROM_CLASSIFICATION`: an accepted infrageneric name without a genus
  gets the closest accepted genus above it on import, so the subgenus Ctenobelba below the genus Ctenobelba becomes
  `Ctenobelba (Ctenobelba)`. `PARENT_NAME_MISMATCH` now also flags accepted infrageneric names whose genus is not their
  parent genus. ([d8be751](https://github.com/CatalogueOfLife/backend/commit/d8be751ebff0d06fd7681b1781834c7301687ffd),
  [checklistbank#1763](https://github.com/CatalogueOfLife/checklistbank/issues/1763))

### Changed
- **`/vocab/country`, `/vocab/area?gazetteer=iso`, dataset citations and contact addresses, `/parser/country`:** Country
  names follow the current ISO 3166 and GBIF names, e.g. `Czechia`, `Cabo Verde`, `Netherlands (Kingdom of the)` or
  `United Kingdom of Great Britain and Northern Ireland`; codes and enum values are unchanged. Countries also carry a
  `shortName` (Netherlands, Iran, Bolivia, South Korea, Taiwan, ...) which agent addresses and the publisher place of
  citations use instead of the formal name, and the country parser understands the short names.
  ([dce4756](https://github.com/CatalogueOfLife/backend/commit/dce47561ea56da1240782d69329907f40ab68264),
  [3d8e1a9](https://github.com/CatalogueOfLife/backend/commit/3d8e1a917cff4940f753e1079fc7f9d8959875e5),
  [gbif/gbif-api#242](https://github.com/gbif/gbif-api/issues/242))

### Fixed
- **`GET /nameusage/distribution`, `/nameusage/media`, `/nameusage/property`, `/nameusage/vernacular` (?nidx=):**
  Listing distributions, media, taxon properties and vernacular names of a names index id across datasets returns every
  record. Records of different datasets sharing an id were merged into one, so a full page came back short (999 of 1000)
  and clients stopped paging.
  ([6b93f0d](https://github.com/CatalogueOfLife/backend/commit/6b93f0d0745a7502c14fe882ba57d4aad988dfb2))

## 2026-11-24 · e901c7c
Live since 2026-11-24 09:29 UTC. Diff:
[3b09190…e901c7c](https://github.com/CatalogueOfLife/backend/compare/3b09190b7460...e901c7c304e6).

### Added
- **`GET /nameusage/search`, `GET /dataset/{key}/nameusage/search`, `POST /dataset/{key}/export/search`
  (publisherKey):** The name usage search filters by the GBIF publisher of a usage's dataset with `publisherKey`, e.g.
  `publisherKey=cdef28b1-db4e-4c58-aa71-3c5238c2d0b5` searches all GRIIS checklists at once. A publisher without
  datasets matches nothing. `publisherKey` cannot be used as a facet, takes no `_NULL` or `_NOT_NULL` and is refused by
  the name usage suggest.
  ([f65818d](https://github.com/CatalogueOfLife/backend/commit/f65818d28a2aa33e2bdd7a0fc3d4d181b81d93c5))

### Changed
- **`/vocab/issue` (HOMOTYPIC_NAME_OUTSIDE_SYNONYMY):** `HOMOTYPIC_NAME_OUTSIDE_SYNONYMY` is no longer raised for
  homotypic names of taxa nested in one another, as autonyms, nominotypical subgenera and coordinate family-group names
  share their type with a name of another rank (e.g. Abylinae with its basionym Abylidae). A name homotypic with a taxon
  outside its own classification is still flagged.
  ([4dcad7a](https://github.com/CatalogueOfLife/backend/commit/4dcad7aac61f26c81d3a9b50dff567b9b10cd339))
- **`label` and `labelHtml` of subgenera:** Name labels write the rank marker of a subgenus as the botanical `subg.`
  instead of `subgen.`, which is kept for bacterial names only.
  ([f2a9421](https://github.com/CatalogueOfLife/backend/commit/f2a9421f8eca54044d38b3f4f272324b9fd40262),
  [5d8b725](https://github.com/CatalogueOfLife/backend/commit/5d8b7250064d498b661292b4cc4c291b6d394017))

### Fixed
- **`label` and `labelHtml` of cultivar names:** The rank marker of a cultivar name no longer lands in front of its
  infraspecific epithet: `Gallus gallus domesticus 'Jersey'` was labelled `Gallus gallus cv. domesticus 'Jersey'`. A
  hybrid infraspecific epithet of such a name gets the `×`, and convarieties keep their `convar.` marker.
  ([e8861ae](https://github.com/CatalogueOfLife/backend/commit/e8861ae81ea59d3fe7a5dd5f044be2bb28e6f943),
  [#1710](https://github.com/CatalogueOfLife/backend/issues/1710))

## 2026-11-19 · 3b09190
Live since 2026-11-19 13:52 UTC (3 deploys folded together). Diff:
[54131d6…3b09190](https://github.com/CatalogueOfLife/backend/compare/54131d6d6fa8...3b09190b7460).

### Breaking
- `GET /publisher` returns a paged response (`offset`, `limit`, `total`, `result`) instead of a plain list, each
  publisher with the number of its `datasets`; it takes an optional full-text `q` and `sortBy` (`RELEVANCE`, `TITLE`,
  `DATASETS`), sorting by relevance with a query and by number of datasets without one. It no longer fails with a 500
  for every query that matched something. `GET /publisher/{key}` answers 404 for an unknown key, and the new `GET
  /publisher/{key}/metrics` counts the publisher's datasets by `origin`, `type` and `license`, with the number of
  private ones and the sum of their name `usages`. Deleted and temporary datasets are not counted, private ones only for
  users who can read them.
  ([f0a0499](https://github.com/CatalogueOfLife/backend/commit/f0a04991244051720fa45edf5d5019dc3dfa41ec))

### Added
- For a release, `GET /dataset/{key}/sector/noncontributing` lists the project sectors that contributed nothing and were
  therefore dropped from the release, reconstructed from the project as it is now and ignoring sectors created after the
  release (only merge sectors for an extended release). `GET /dataset/{key}/sector/noncontributing/source` lists their
  source datasets (`key`, `alias`, `title`, `gbifPublisherKey`, `sectorKeys`) that contributed nothing at all, neither
  through another sector, as a source of the release nor as a secondary source of its records.
  ([b08474b](https://github.com/CatalogueOfLife/backend/commit/b08474bcf588547bfedbf202cf18e8c747d0bd7b),
  [#1708](https://github.com/CatalogueOfLife/backend/issues/1708))

### Fixed
- **`GET /dataset/{key}/match/nameusage`, `GET /dataset/{key}/match/gbif`, names index ids:** A hybrid formula keeps its
  cross in the names index, so `Corvus corone x cornix` no longer shares the names index id of the trinomial `Corvus
  corone cornix` and matching the subspecies no longer returns the hybrid formula. Existing formulas keep their old
  names index id until they are rematched.
  ([9027221](https://github.com/CatalogueOfLife/backend/commit/90272211806426f6f8d7399a839dfcae1dc24281),
  [checklistbank#1755](https://github.com/CatalogueOfLife/checklistbank/issues/1755),
  [gbif/matching-ws#26](https://github.com/gbif/matching-ws/issues/26))

## 2026-11-16 · 54131d6
Live since 2026-11-16 21:21 UTC (4 deploys folded together). Diff:
[80b7a9e…54131d6](https://github.com/CatalogueOfLife/backend/compare/80b7a9eccc1f...54131d6d6fa8).

### Breaking
- **User JSON (`GET /user/me`, `GET /user/{key}`), `POST|DELETE /user/{key}/orgEditor/{publisherKey}`, `POST|DELETE
  /user/{key}/orgPublisher/{publisherKey}`:** The organisation role of users is split in two. The user property
  `publisher` is renamed `orgEditor` and lets a user edit the external datasets of those GBIF organisations only, no
  longer their projects or releases. The new `orgPublisher` lists the organisations a user may register datasets in GBIF
  for, which grants no access to any dataset. Admins grant and revoke both with `POST`/`DELETE
  /user/{key}/orgEditor/{publisherKey}` and `/user/{key}/orgPublisher/{publisherKey}`, which answer 400 for an
  organisation unknown to GBIF. Clients reading `publisher` must switch to `orgEditor`. *(editors)*
  ([18f5215](https://github.com/CatalogueOfLife/backend/commit/18f5215fbb78f95f3d59950653cf57dd28a5677b),
  [6d135b1](https://github.com/CatalogueOfLife/backend/commit/6d135b12c8219a2102d26ad2ac4731f3dd439335),
  [#1438](https://github.com/CatalogueOfLife/backend/issues/1438))

### Added
- **`/vocab/datasetorigin`, `/vocab/datasettype`, `/vocab/matchtype`, `/vocab/matchingmode`, `/vocab/jobstatus`,
  `/vocab/ignorereason`, `/vocab/setting`:** These vocabularies now serve a `description` of each value, and missing
  descriptions of some `ignorereason` and `speciesinteractiontype` values are filled in; `/vocab/issue` is unchanged.
  `/vocab/setting` lists only `EXTERNAL` as `origin` of the settings only the importer reads: distribution gazetteer,
  nomenclatural code, extinct, environment, rematch decisions, lock metadata, data format, DOI resolution and add
  identifiers from.
  ([1569cb3](https://github.com/CatalogueOfLife/backend/commit/1569cb31437a221cc491c4c7f6ac0f24156d9381),
  [9d6ca87](https://github.com/CatalogueOfLife/backend/commit/9d6ca87ff8c5dc1f9643b52596aff3def07f5f8b),
  [d8ff498](https://github.com/CatalogueOfLife/backend/commit/d8ff498c7ab422e4da1e0a80ec4d456e3a01dca6))
- **`GET /dataset/{key}/export` (text tree, JSON, TSV, CSV):** The synchronous tree exports take `sectorless=true` to
  print only the usages without a sector, from the roots or the given `taxonID` down; a usage with a sector cuts off its
  entire subtree. Asynchronous export jobs do not offer it.
  ([c479f19](https://github.com/CatalogueOfLife/backend/commit/c479f19b1b6a322e54e4bcdab8949237fe00f57d))
- Editors can publish an external dataset in GBIF with `POST /dataset/{key}/gbif` and a body `{"publisherKey": "<GBIF
  organisation>", "acceptTerms": true}`; it needs write access to the dataset and the `orgPublisher` role for that
  organisation, and the dataset must be public, openly licensed, not yet in GBIF and successfully imported from an
  archive in a format GBIF reads. `GET /dataset/{key}/gbif` (editors of the dataset) answers whether the server can
  register datasets at all (`enabled`), the `registration` (null if not registered) and any pending registry update;
  registering answers 503 where the server is not set up for it. Admins move a registered dataset to another
  organisation (`PUT .../gbif/publisher/{publisherKey}`), deregister it (`DELETE`) or request a registry update and
  crawl (`POST .../gbif/sync`). A registered dataset cannot be made private or given a licence GBIF does not accept.
  *(editors)* ([a3e0c20](https://github.com/CatalogueOfLife/backend/commit/a3e0c201666a89be09f0c03587f4839f5c60645a),
  [12f0366](https://github.com/CatalogueOfLife/backend/commit/12f0366fabe4275bf5ad2151e25b0d68e0c098de),
  [267d512](https://github.com/CatalogueOfLife/backend/commit/267d512c30c0611dc59fd56e6277f0b87850fb1c),
  [83ff16e](https://github.com/CatalogueOfLife/backend/commit/83ff16e0b4a45eb5824b6c9bea7aa2615bcc37c2),
  [e8bd73c](https://github.com/CatalogueOfLife/backend/commit/e8bd73c977437d4b54790ac5b5b3b16aab83b574),
  [#1438](https://github.com/CatalogueOfLife/backend/issues/1438))

### Changed
- **`GET /dataset/{key}/archive.zip`:** Without an `attempt` parameter the archive is the one of the dataset's last
  successful import, not the most recently uploaded or downloaded file, so a broken upload no longer replaces the
  archive the dataset's data came from. A dataset that never imported successfully still gets its latest stored archive.
  ([f2003e8](https://github.com/CatalogueOfLife/backend/commit/f2003e86c6d8489eacea7c787c863ced159e7718),
  [#1438](https://github.com/CatalogueOfLife/backend/issues/1438))
- **`GET /dataset/{key}.xml` (EML), EML of DwC-A exports:** The EML writes `shortName` before `title`, as the EML schema
  orders them, and gives the countries of addresses as ISO codes instead of names like `UnitedStates`.
  ([0b5f080](https://github.com/CatalogueOfLife/backend/commit/0b5f080a9ed54374d3a7d0e7b734a80521c8b354),
  [#1438](https://github.com/CatalogueOfLife/backend/issues/1438))

### Fixed
- **`GET /dataset/{key}/import`, `GET /job/search?format`=:** Imports of datasets whose data format is configured in
  their settings record that `format`, which was null for nearly all datasets synced from GBIF, so the `format` filter
  of the job search finds them as well.
  ([a8e5665](https://github.com/CatalogueOfLife/backend/commit/a8e5665f9110d8bfaa20f3a7c4d6da642ce8a1e7))
- **`POST /dataset/{key}/match/nameusage/job`:** The `synonyms` flag of a match job is read from the `synonyms` query
  parameter; it was wrongly bound to `sectorKey`. *(editors)*
  ([c479f19](https://github.com/CatalogueOfLife/backend/commit/c479f19b1b6a322e54e4bcdab8949237fe00f57d))

## 2026-11-10 · 80b7a9e
Live since 2026-11-10 11:55 UTC (4 deploys folded together). Diff:
[758ba27…80b7a9e](https://github.com/CatalogueOfLife/backend/compare/758ba27a72e7...80b7a9eccc1f).

### Breaking
- **`/dataset/{key}`/:** The dataset key in a `/dataset/{key}` path must consist of plain ASCII digits. Forms that used
  to be converted leniently into a number - a sign, non-ASCII digits, surrounding whitespace or an encoded form of those
  - are rejected with `400 Bad Request`, as they bypassed the permission and private dataset checks. Magic keys like
  `3LR` are unaffected.
  ([3cc0e79](https://github.com/CatalogueOfLife/backend/commit/3cc0e79b6e2ff981692f7d189f125e60f627559e),
  [100fc05](https://github.com/CatalogueOfLife/backend/commit/100fc05d23ddbf852b00cf20ed118e3b1db244f0),
  [#1692](https://github.com/CatalogueOfLife/backend/issues/1692))
- **`GET /parser/metadata?url`=, `GET /validator/txtree?url`=:** Both endpoints only fetch public `http` and `https`
  URLs: other schemes and hosts resolving to loopback, private, link-local, multicast or other reserved addresses are
  refused, every redirect is checked again and the response body is capped at 10 MB. `GET /validator/txtree` now
  requires a login.
  ([8b4cfc1](https://github.com/CatalogueOfLife/backend/commit/8b4cfc17cb45cc73731939d352ba6e972154606f),
  [#1692](https://github.com/CatalogueOfLife/backend/issues/1692))
- **`POST /parser/metadata`, dataset metadata uploads, DwC-A imports:** EML documents and DwC-A `meta.xml` descriptors
  are read without DTDs and external entities; a document that uses them now fails to parse instead of having local
  files or URLs pulled into it.
  ([a669301](https://github.com/CatalogueOfLife/backend/commit/a6693011f13da5b0e831f6355448bbabbde7480c),
  [#1692](https://github.com/CatalogueOfLife/backend/issues/1692))
- **`POST|DELETE /importer`, `/importer/batch`, `/importer/{key}`, `/importer/{key}/reimport`:** Every importer endpoint
  - queueing, batch, triggering, uploading, reimporting and cancelling - now requires write access to the dataset given
  in its path or request body. Before, any user with the editor role on some dataset, which every user gets by creating
  one, could import or cancel the import of any dataset. *(editors)*
  ([a7f9689](https://github.com/CatalogueOfLife/backend/commit/a7f9689f540fbfb0a84e06b46a1ad001324c6ded),
  [#1692](https://github.com/CatalogueOfLife/backend/issues/1692))
- **`POST /dataset/{key}/sector/rematch`, `POST /dataset/{key}/decision/rematch`, `POST
  /dataset/{key}/estimate/rematch`:** Rematching sectors, decisions and estimates requires the admin role or the editor
  role on the project in the path, and datasets that are not projects are rejected. Before, any logged-in user could
  rematch any project. *(editors)*
  ([6844bbf](https://github.com/CatalogueOfLife/backend/commit/6844bbfaf6a18db40497a76ab3c18f3ea665bfa6),
  [#1692](https://github.com/CatalogueOfLife/backend/issues/1692))
- **`POST /dataset`:** Only admins may create datasets with an `origin` other than `EXTERNAL` or `PROJECT`, a
  `sourceKey`, a `gbifKey` or a `gbifPublisherKey`; for everyone else such a request is rejected with 400. A
  user-created dataset could otherwise pose as a release under aliases like `3LXR` or claim a `gbif-{uuid}` alias.
  *(editors)* ([4c45486](https://github.com/CatalogueOfLife/backend/commit/4c4548608a27b297532ba4e0fd892c4df76c626e),
  [#1692](https://github.com/CatalogueOfLife/backend/issues/1692))

### Added
- **`/vocab/issue`, distributions:** New INFO issue `DISTRIBUTION_ABSENT`. A distribution record stating absence - an
  occurrenceStatus of absent, excluded, not present, not found, not detected or not recorded - is no longer imported as
  a distribution, its verbatim record is flagged instead. Extinct, extirpated and doubtful records are kept.
  ([fb23803](https://github.com/CatalogueOfLife/backend/commit/fb2380366cf632b9080d424152ed8bbcb8b109a8))

### Changed
- `labelHtml` is safe to insert as HTML: every part of it - name parts, authorship, `auct. non`, name phrase and the
  abbreviated accordingTo - is HTML escaped (`&`, `<` and `>` only), so an `&` in an authorship now comes out as
  `&amp;`, and the only markup left is `<i>`. Plain `label` is unchanged. Interpreted text values also lose HTML tags
  with attributes, links in remarks become markdown links only for http, https, ftp and mailto, and link fields as well
  as `/parser/uri` accept only `http`, `https` and `ftp` URLs.
  ([6c083e0](https://github.com/CatalogueOfLife/backend/commit/6c083e0febdb100bd30baf83e6913f2e453faccb),
  [#1699](https://github.com/CatalogueOfLife/backend/issues/1699))
- **Stable COL identifiers of releases, `supersededBy` of dead ids:** Stable identifiers and the redirects of dead ids
  follow stricter name identity: names whose authorship differs only by the bracketed basionym author (`Harrington,
  1899` against `(Kirby, 1837)`, `L.` against `(L.) Mill.`) no longer share or redirect to each other's id. A synonym
  whose name phrase or authorship carries a misapplication note (`auct.`, `sensu`, `non`, `nec`) counts as a misapplied
  name, and misapplied names are told apart by the authors of their note rather than its text. Old ids that BOLD BINs
  and UNITE species hypotheses had up to COL26.5 XR redirect to the id of exactly their code, e.g. `BOLD.AAM9176`.
  ([7cfebb3](https://github.com/CatalogueOfLife/backend/commit/7cfebb3f6de26eb0497bdaaf8aecea20992ac111),
  [c9b6007](https://github.com/CatalogueOfLife/backend/commit/c9b6007056e56993244240304841d9bdd48defd3),
  [0baaf9e](https://github.com/CatalogueOfLife/backend/commit/0baaf9ee5dd4ad55b4566678b4f9bed8de49c432),
  [b469517](https://github.com/CatalogueOfLife/backend/commit/b469517650db5c32db7b1efd2ab04ef979013563),
  [#1660](https://github.com/CatalogueOfLife/backend/issues/1660))
- **`GET /parser/rank`, `GET /parser/distributionstatus`:** The rank parser reads `breed` and `breeds` as `CULTIVAR`,
  the closest rank until a breed rank exists. The distribution status parser no longer reads `present` as `NATIVE`, as
  presence says nothing about how a taxon got there.
  ([6cd8c9a](https://github.com/CatalogueOfLife/backend/commit/6cd8c9a43eed27d44483d8c16c30f636c811e853),
  [01340af](https://github.com/CatalogueOfLife/backend/commit/01340af5f7d8c758ab59932db6dd168c975a4334),
  [#1712](https://github.com/CatalogueOfLife/backend/issues/1712))
- **`POST /importer/{key}` (uploads, X-File-Name header):** The file name of an upload given in the `X-File-Name` header
  is reduced to its last path element, and names that are `.` or `..` or contain control characters are refused.
  *(editors)* ([d1e133c](https://github.com/CatalogueOfLife/backend/commit/d1e133ce9c55404df8f375da791a657ccc218652),
  [#1692](https://github.com/CatalogueOfLife/backend/issues/1692))

## 2026-11-09 · 758ba27
Live since 2026-11-09 10:25 UTC. Diff:
[12b58ac…758ba27](https://github.com/CatalogueOfLife/backend/compare/12b58ac07ffc...758ba27a72e7).

### Added
- **`GET /dataset/{key}/taxon/{id}` (404 response):** The 404 response for an id that no longer exists carries the
  archived usage with a new `supersededBy` field naming the id that replaced it, following a chain of redirects up to 5
  hops, and its message ends with `superseded by <id>`.
  ([ad3f12d](https://github.com/CatalogueOfLife/backend/commit/ad3f12d6871689210dae284c430fcec55989857c),
  [data#1867](https://github.com/CatalogueOfLife/data/issues/1867))

### Fixed
- **`GET /dataset/{key}/export` (TSV, CSV) with countBy:** TSV and CSV tree exports no longer fail with `speciesCount is
  not mapped` once any export with a `countBy` rank has run before, and concurrent exports with different `countBy`
  ranks no longer swap their count columns.
  ([542b7b3](https://github.com/CatalogueOfLife/backend/commit/542b7b3a61a5a70b9f4e07dd8b8e10dadd942b90))
- **`GET /dataset/{key}/sector?nested=true`:** The nested sector search pages correctly: a page starting beyond the
  regular hits no longer fails with a 500, an unknown `id` no longer throws, and sectors attached to the queried taxon
  itself are no longer listed and counted twice.
  ([9b5d586](https://github.com/CatalogueOfLife/backend/commit/9b5d58602a8f095a44254e7c35d0ff633b6a5621))
- **`GET /nameusage/search`, `GET /vernacular`, `GET /job`, `GET /job/search`, `GET /export`:** Searches and listings
  across datasets no longer reveal private datasets to callers who cannot read them: the name usage search across
  datasets (facets included), the live job queue, the job history and the export list leave them out, and the global
  vernacular search only covers public datasets. Jobs without a dataset and a caller's own jobs stay listed, admins see
  everything; looking up a job or export by its key is unchanged. A race that could leave a dataset that was just made
  private cached as public is fixed too.
  ([e23e9b5](https://github.com/CatalogueOfLife/backend/commit/e23e9b533e8f1bc27d474b40686bd149a5e524c9),
  [378dfd7](https://github.com/CatalogueOfLife/backend/commit/378dfd7e7b808e40e8c6cbc673ddc9c03acdcc90),
  [#1692](https://github.com/CatalogueOfLife/backend/issues/1692))
- **`/importer` (callback parameter):** An import cancelled right after it started still calls its `callback` URL, with
  the same minimal import report as an import cancelled while queued; the callback used to be dropped, leaving the
  client waiting. *(editors)*
  ([d46298b](https://github.com/CatalogueOfLife/backend/commit/d46298b3666856799540235072a0695b00d1364e))
- **Job submitting endpoints (exports, match jobs, imports):** Per-user job limits count only the user's queued jobs of
  the limited kind: three queued imports used to block a match job limited to 3, while the configured limit for exports
  never applied to any export. *(editors)*
  ([5ab8d45](https://github.com/CatalogueOfLife/backend/commit/5ab8d450e609b75959266dd47c5a544a1658669c))

## 2026-11-06 · 12b58ac
Live since 2026-11-06 17:04 UTC (4 deploys folded together). Diff:
[e0a9933…12b58ac](https://github.com/CatalogueOfLife/backend/compare/e0a9933b11f7...12b58ac07ffc).

### Breaking
- **`GET /dataset/{key}/taxon/{id}/breakdown`:** The taxon breakdown always returns one object for a chart instead of
  the former array of nested nodes: the `taxon`, its accepted descendants per rank (`counts`), the `countRank` nodes are
  counted at, the ring `ranks`, the `total` and a `children` tree of nodes, each carrying the fields of a simple name
  inline (`id`, `name`, `authorship`, `rank`, `label`, ...) plus its `count` and `children`, with remainder nodes
  holding only a `rank` and `count`. `countRank` optionally overrides the counted rank (species by default, genus where
  genera outnumber species more than twofold), and `level` (1 by default, or 2) is now the most rings to build; a second
  ring is still left out when it would be the count rank or hold more than 1000 taxa. Clients parsing the old array must
  switch to the object.
  ([8531adb](https://github.com/CatalogueOfLife/backend/commit/8531adb1a8fafaba686b81bdcc651073e82a098a),
  [0cc1a05](https://github.com/CatalogueOfLife/backend/commit/0cc1a0580c7c28a6b7d3c2c73412bce019fb5f0f),
  [c66e03f](https://github.com/CatalogueOfLife/backend/commit/c66e03f8b97996dd21a188e12568c3216b9d6899))

### Fixed
- **`GET /nameusage/search`, `GET /dataset/{key}/nameusage/search` (facets):** Facets are aggregated within the query
  unless the request filters on the faceted parameter itself without `facetIncludeSelf`, so common faceted searches like
  a rank facet on a taxon's subtree no longer scan the whole index, time out or fail with 500 under load. Facet counts
  are unchanged. ([87bfdab](https://github.com/CatalogueOfLife/backend/commit/87bfdabede0368afe103a0248fb5deddf4f789d8))

## 2026-11-05 · e0a9933
Live since 2026-11-05 07:52 UTC. Diff:
[e8c2414…e0a9933](https://github.com/CatalogueOfLife/backend/compare/e8c24142f1af...e0a9933b11f7).

### Changed
- **`GET /export/{id}`:** The `error` of a failed export holds the reason the failure email gives, e.g. the message of
  an invalid request, instead of the first message of the exception chain.
  ([ec575bf](https://github.com/CatalogueOfLife/backend/commit/ec575bf3de86d741ce789daefe72b90ab7326182),
  [checklistbank#1746](https://github.com/CatalogueOfLife/checklistbank/issues/1746))

## 2026-11-02 · e8c2414
Live since 2026-11-02 11:34 UTC. Diff:
[22da51c…e8c2414](https://github.com/CatalogueOfLife/backend/compare/22da51c59eb5...e8c24142f1af).

### Breaking
- `/vocab/biogeorealm` is removed: realms come from the realm gazetteer, which offers all 19 realms (8 terrestrial, 11
  marine), `/vocab/area?gazetteer=realm` lists them as id and label like other gazetteers, loose synonyms like
  `realm:Europe` are no longer mapped and `biogeo:` is accepted as an alias of `realm:`. `/vocab/area/{gazetteer}:{id}`
  answers 404 for unparsable ids and ids missing from the gazetteer's labels, and returns labels for ISO subdivisions,
  historic ISO codes like `YU` and FAO ids with letters such as `21.0.A` or `47.A.0`; `/vocab/area?gazetteer=iso` lists
  the subdivisions and historic codes after the countries. `/vocab` lists `term` instead of `terms`, the path that
  resolves. ([28bb6c2](https://github.com/CatalogueOfLife/backend/commit/28bb6c2d48ad2d8f4b6054735a964afc9eaded84),
  [25e46f0](https://github.com/CatalogueOfLife/backend/commit/25e46f05b7941d5287a2307e05630b453e9ff3f2),
  [#1685](https://github.com/CatalogueOfLife/backend/issues/1685),
  [#1686](https://github.com/CatalogueOfLife/backend/issues/1686),
  [#1687](https://github.com/CatalogueOfLife/backend/issues/1687))
- **`/vocab/geotime`, `/parser/geotime`:** The geological time scale follows the 2026-06 International
  Chronostratigraphic Chart, which changes many `start` and `end` values (the Phanerozoic now begins at 538.8 Ma instead
  of 541). The age `MiddlePleistocene` is renamed `Chibanian`; all previous names and labels are still parsed.
  ([8393208](https://github.com/CatalogueOfLife/backend/commit/83932086842132cb1fea857436bd83a98f7f2345))
- **`/vocab/continent`:** The `continent` vocabulary is no longer listed in or served by `/vocab`, in favour of the area
  gazetteers. ([faf0c1d](https://github.com/CatalogueOfLife/backend/commit/faf0c1d9f9a419b576ae7af296145a9e8385cdfb))

### Added
- **`/vocab/geotime`:** Geological times carry the official `color` of the International Chronostratigraphic Chart as an
  RGB hex code, e.g. `#9AD9DD` for the Phanerozoic.
  ([1670993](https://github.com/CatalogueOfLife/backend/commit/167099388fc5083a45f1d5e4038f7f99affa3831))
- **`GET /vocab/gazetteer/{name}/overview`, `/build`, `/labels`, `/map.svg`, `/map-thumb.png`:** New per gazetteer
  files: `overview` (a simplified GeoJSON map of the whole gazetteer), `build` (JSON on how and when its files were
  built, with the number of entries and shapes), `labels` (TSV of all ids and labels), `map.svg` (a drawn world map with
  an id on each area) and `map-thumb.png` (a preview of that map). Gazetteers without such a file answer 404, and area
  shapes are only served for known gazetteers.
  ([b5983bc](https://github.com/CatalogueOfLife/backend/commit/b5983bce0067080f8a313de9200cfbe6c63eec0d),
  [6fa1932](https://github.com/CatalogueOfLife/backend/commit/6fa19324ad397fabaa4a34a5d3a21cdbe38de3ca),
  [c59a3ed](https://github.com/CatalogueOfLife/backend/commit/c59a3edae2df7888c870023e1cb12342f33bf6db))

### Changed
- **`GET /dataset/{key}/match/nameusage`, `GET /dataset/{key}/match/gbif`:** Names with alternative epithets like
  `Festuca rubra/arenaria` match the genus they share as a higher rank match, and the higher rank fallback takes the
  higher name the classification tells apart: `Myosotis sp.` classified in Boraginaceae matches the genus `Myosotis L.`
  instead of the family.
  ([e8c2414](https://github.com/CatalogueOfLife/backend/commit/e8c24142f1af03f25ad1fd013f6e03d2bf1817ac))
- **`GET /dataset/{key}/match/nameusage`, `GET /dataset/{key}/match/gbif`:** In the default `RELAXED` mode a name
  matches a usage sharing its basionym author with another combination author, e.g. `Erigeron annuus (L.) Desf.` matches
  `Erigeron annuus (L.) Pers.`, while an unranked authorship that merely cannot be compared no longer counts as citing
  the basionym author. An author without brackets is taken as the original author: a different author against a
  bracketed one (`Harrington, 1899` against `(Kirby, 1837)`) rules out a candidate for a name without a rank, and any
  such doubt between candidates makes them possible homonyms.
  ([a77bebe](https://github.com/CatalogueOfLife/backend/commit/a77bebe2606390d2d05d8d2211805affadfcf0d8),
  [7cfebb3](https://github.com/CatalogueOfLife/backend/commit/7cfebb3f6de26eb0497bdaaf8aecea20992ac111),
  [#1660](https://github.com/CatalogueOfLife/backend/issues/1660))

### Fixed
- **Search endpoints of datasets, publishers, vernacular names, sectors, decisions, estimates, users, verbatim records
  and duplicates:** Search strings reach the database as bound parameters only, closing an SQL injection open to
  anonymous callers in the dataset, publisher, vernacular, sector, decision, estimate, user and verbatim searches and in
  the name prefix, regex, row type and identifier filters. The `q` of the duplicate search `/dataset/{key}/duplicate` is
  now a literal, case-sensitive name prefix and no longer interpreted as a regular expression.
  ([74fe10a](https://github.com/CatalogueOfLife/backend/commit/74fe10a20e936624a3abc21a3212f1cbf08c7104),
  [5699136](https://github.com/CatalogueOfLife/backend/commit/569913610d057cd1d9fbab0e857d70bda4b82b2e),
  [#1692](https://github.com/CatalogueOfLife/backend/issues/1692))

## 2026-10-30 · 22da51c
Live since 2026-10-30 16:41 UTC (2 deploys folded together). Diff:
[81055c7…22da51c](https://github.com/CatalogueOfLife/backend/compare/81055c7037a7...22da51c59eb5).

### Added
- **vocab `issue`:** New issues `NAME_RELATION_CONFLICT`, for two names related in contradicting ways (e.g. both as
  basionym and as spelling correction, or the same relation in both directions), and `NAME_RELATION_REDUNDANT`, for a
  homotypic relation repeating a more specific one. Imports only flag them; extended releases keep only the relation
  that fits the names.
  ([e960084](https://github.com/CatalogueOfLife/backend/commit/e960084af9f9a14b14387483a7259c21ad6b97f5),
  [2fddde0](https://github.com/CatalogueOfLife/backend/commit/2fddde0f42bc3854a90ee0ac55f7046614beb9be),
  [data#1815](https://github.com/CatalogueOfLife/data/issues/1815))
- **GET /dataset/{key}/source, GET /dataset/{key}/source/{id}/metrics; vocab `infogroup`:** Source metrics of a release
  report what a source gave to records it does not own, as `enrichedCount` and `enrichedByInfoCount`, and sources that
  only contribute through merge sectors, such as page links, are listed as sources of a release. The `infogroup`
  vocabulary splits the publishedIn credit into `PUBLISHED_IN`, `PUBLISHED_IN_PAGE` and `PUBLISHED_IN_PAGE_LINK`.
  ([0a76374](https://github.com/CatalogueOfLife/backend/commit/0a76374d4e9bd03ae770e0296c6d3745bee84862))
- **vocab `gazetteer`:** New gazetteer `COSTELLO` for the 30 marine biogeographic realms of Costello et al. 2017, ids
  1-30. ([22da51c](https://github.com/CatalogueOfLife/backend/commit/22da51c59eb59eccaaef321eda722d94a68b9809),
  [#1684](https://github.com/CatalogueOfLife/backend/issues/1684))
- New job `POST /dataset/{key}/clean-name-relations` removes name relations of a project or release that contradict
  their names or each other, as an extended release does, optionally limited to a subtree with `taxonID`. The homotypic
  grouping runs this cleanup first unless `cleanRelations=false`, and both endpoints now answer with the info of the
  submitted job instead of an empty response. *(editors)*
  ([a459b77](https://github.com/CatalogueOfLife/backend/commit/a459b77a3d00ce50c40d9ed8362158cbd864471d),
  [data#1815](https://github.com/CatalogueOfLife/data/issues/1815))

### Changed
- **`GET /datapackage`:** The ColDP data package schema types `issued`, `accessed` and `scrutinizerDate` as strings and
  `modified` as a date time, so truncated ISO dates validate. Rank and the country of authors and type material are no
  longer constrained to an enumeration, while `gender` and `season` now are.
  ([35d7716](https://github.com/CatalogueOfLife/backend/commit/35d771640104c70a8c65ed0f321a81fdb1a62902),
  [8979ac6](https://github.com/CatalogueOfLife/backend/commit/8979ac62a2986ca948dbc339737b05d457a64b19),
  [598d82f](https://github.com/CatalogueOfLife/backend/commit/598d82f25bd32a08bd431d6c137bc7a9de701dc7),
  [gbif/rs.gbif.org#233](https://github.com/gbif/rs.gbif.org/issues/233))
- **`GET /dataset/{key}/nameusage/suggest`:** Suggest always uses its own prefix ranking, also without any filter where
  it used to run the search query instead, and pins an exact case insensitive match of the full name or label: a
  complete `Puma Jardine, 1834` is found, a partial authorship is not.
  ([47e9971](https://github.com/CatalogueOfLife/backend/commit/47e9971e4613c8d5ff7d7dc868e097e27b0815e0),
  [checklistbank#1552](https://github.com/CatalogueOfLife/checklistbank/issues/1552))

### Fixed
- **Release metadata templates:** The default release alias is built from the project alias,
  `{proj.aliasOrTitle}-{date}`, instead of always falling back to the title. Nested template properties like
  `{issued.year}` resolve correctly and tolerate null values. *(editors)*
  ([7012e1c](https://github.com/CatalogueOfLife/backend/commit/7012e1c9c9140831858e7ee74e93850ad1e2d234),
  [#1681](https://github.com/CatalogueOfLife/backend/issues/1681))

## 2026-10-23 · 81055c7
Live since 2026-10-23 19:15 UTC (2 deploys folded together). Diff:
[d23d58b…81055c7](https://github.com/CatalogueOfLife/backend/compare/d23d58b64c8c...81055c7037a7).

### Breaking
- **`GET /dataset/{key}/legacy`, `GET /dataset/{key}/legacy/{id}`:** The legacy API emulating the old PHP webservice of
  the Catalogue of Life, sunset since July 2025, is removed. Its filter that forced XML onto any path containing
  `/legacy` is gone with it.
  ([81055c7](https://github.com/CatalogueOfLife/backend/commit/81055c7037a74eedd3a9e5667c5011f25e815e52))

### Added
- **`GET /dataset/{key}/name/{id}/relations`:** With `inverse=true` the name relations are listed from the related name,
  i.e. the relations other names have to this one.
  ([973fcd0](https://github.com/CatalogueOfLife/backend/commit/973fcd028a13870fe4728b84a7618f18d6da46a4),
  [#1175](https://github.com/CatalogueOfLife/backend/issues/1175))
- **vocab `issue`; reference `doi`:** New issues `DUPLICATE_ACCEPTED_NAME` (accepted taxa sharing name, rank and code),
  `HOMOTYPIC_NAME_OUTSIDE_SYNONYMY`, `EXTINCT_INCONSISTENT` (an extant taxon below an extinct one),
  `REDLIST_STATUS_AMBIGUOUS`, `UNUSUAL_VALUE_LENGTH` (a value far longer than expected for its term) and `EMBEDDED_DOI`.
  A reference without a DOI whose citation, title or remarks contain one gets it copied into its `doi` field, flagged
  `EMBEDDED_DOI`.
  ([dba2108](https://github.com/CatalogueOfLife/backend/commit/dba21083b969363789378d24367cc4e86678780e),
  [cc1f067](https://github.com/CatalogueOfLife/backend/commit/cc1f067183809205b8cf668ba01d61f6540bd06d),
  [b3f40f0](https://github.com/CatalogueOfLife/backend/commit/b3f40f0cc2305479547712c4174c3eb5fa9f8888),
  [#1218](https://github.com/CatalogueOfLife/backend/issues/1218),
  [#1158](https://github.com/CatalogueOfLife/backend/issues/1158),
  [#1349](https://github.com/CatalogueOfLife/backend/issues/1349),
  [#1480](https://github.com/CatalogueOfLife/backend/issues/1480),
  [#1233](https://github.com/CatalogueOfLife/backend/issues/1233),
  [#1159](https://github.com/CatalogueOfLife/backend/issues/1159))
- **Sector and sector profile JSON; vocab `ignorereason`:** Sectors and sector profiles take a
  `taxonomicStatusExclusion` list, unioned over the profiles and the sector like `nameStatusExclusion`: usages with one
  of these statuses are not synced, and an excluded accepted taxon takes its synonyms along. Skipped usages are counted
  under the new ignore reason `TAXONOMIC_STATUS`. *(editors)*
  ([fd2cc69](https://github.com/CatalogueOfLife/backend/commit/fd2cc69df2072c06ef40288b98483997f0c10332),
  [checklistbank#1685](https://github.com/CatalogueOfLife/checklistbank/issues/1685))

### Fixed
- **`GET /nameusage?nidx`=|id=, `GET /nameusage/{distribution`|media|property|vernacular}?nidx=, `GET
  /nidx/{key}/usages`:** The global names index listings and the usage id lookup across datasets no longer include
  usages and their extensions from private datasets.
  ([94bb92e](https://github.com/CatalogueOfLife/backend/commit/94bb92e01eb79a2d0acbbd1894b599b4e9c9ba46),
  [#1214](https://github.com/CatalogueOfLife/backend/issues/1214))
- **`GET /dataset/{key}/reference?sectorDatasetKey`=, `GET /dataset/{key}/vernacular?sectorDatasetKey`=:** Filtering
  references or vernacular names by `sectorDatasetKey` no longer repeats records once for every sector with the same id
  in other projects and releases.
  ([6ba8699](https://github.com/CatalogueOfLife/backend/commit/6ba8699f5b64bcdfc4f030c587e77f50f2207005),
  [#1478](https://github.com/CatalogueOfLife/backend/issues/1478))
- **Release taxon properties, species interactions, taxon concept relations; `DELETE /dataset/{key}/taxon/{id}`:**
  Releases include the taxon properties, species interactions and taxon concept relations of their project, which they
  used to drop. Deleting a taxon in a project also removes its taxon properties.
  ([56a896c](https://github.com/CatalogueOfLife/backend/commit/56a896cf5f22b99eaf80e40e2b5bde66b13ec9c6),
  [#1677](https://github.com/CatalogueOfLife/backend/issues/1677))
- **`PUT /user/settings`:** User settings are stored in the database; before they only lived in the cached user and were
  lost on the next restart or cache eviction. *(editors)*
  ([29a42f0](https://github.com/CatalogueOfLife/backend/commit/29a42f09c0a460f2560f42c346cee1e5a45301fc))
- **User `lastLogin`:** Requests authenticated with a JWT token update the `lastLogin` of their user, at most once a
  day, so it no longer only reflects explicit logins. *(editors)*
  ([c51164b](https://github.com/CatalogueOfLife/backend/commit/c51164b71c911eae4218bfc9308310fe0578c2a8),
  [#1212](https://github.com/CatalogueOfLife/backend/issues/1212))

## 2026-10-22 · d23d58b
Live since 2026-10-22 14:02 UTC. Diff:
[884eae3…d23d58b](https://github.com/CatalogueOfLife/backend/compare/884eae3e5e79...d23d58b64c8c).

### Breaking
- **`GET /dataset/{key}/source`, `GET /dataset/{key}/source/{id}`:** The source list of a project or release no longer
  repeats the container creators on every source: `containerCreator` is omitted and rendered citations read e.g. `In
  Catalogue of Life (2026-09-25 XR)`, while key, title, version, publisher and issued date of the container stay. A
  single source still lists container creators, capped by the project's `source max container authors` setting or 3 if
  unset, instead of 100.
  ([45eb9f1](https://github.com/CatalogueOfLife/backend/commit/45eb9f1a7d35d8946d2150d221017455c94bb9a4),
  [#1675](https://github.com/CatalogueOfLife/backend/issues/1675))

### Added
- **`GET /dataset/{key}/source/count`:** Counts the sources of a project or release, honouring `inclPublisherSources`
  like the source list, without fetching the list itself, which runs to 150-250 MB for an extended release.
  ([fbb801a](https://github.com/CatalogueOfLife/backend/commit/fbb801a3cc3410aaa608e462c1e2312ec029b072),
  [#1675](https://github.com/CatalogueOfLife/backend/issues/1675))

### Changed
- **`GET /dataset/{key}/nameusage/suggest`, `GET /dataset/{key}/nameusage/search`:** Suggest also matches names without
  their subgenus or rank marker, so `Aleochara composita` finds *Aleochara (Coprochara) composita* and `Poa annua
  supina` finds *Poa annua var. supina*; the exact match boost of suggest and search considers this canonical form too.
  ([d23d58b](https://github.com/CatalogueOfLife/backend/commit/d23d58b64c8c57ed58a7230eb0e1b05b2a56ee80),
  [#1676](https://github.com/CatalogueOfLife/backend/issues/1676))

## 2026-10-21 · 884eae3
Live since 2026-10-21 12:46 UTC. Diff:
[f77f79c…884eae3](https://github.com/CatalogueOfLife/backend/compare/f77f79cb5ad9...884eae3e5e79).

### Added
- **Authorship JSON in `GET|POST /parser/name` and `/parser/name/native`:** Parsed authorships carry `inAuthors`, the
  authors of the work an authorship is cited with, `Y` in `X in Y`, e.g. `Kuhl` for (Natterer in Kuhl, 1817), and the
  in-citation is part of the rendered authorship. The list is only filled by fresh parses; names stored in ChecklistBank
  do not keep it.
  ([5f46ab9](https://github.com/CatalogueOfLife/backend/commit/5f46ab97754bb966fae8574022d880e0d292e9d6),
  [1e96a96](https://github.com/CatalogueOfLife/backend/commit/1e96a96681b2778dbee92c7c276c72b4fb910578),
  [#1652](https://github.com/CatalogueOfLife/backend/issues/1652))
- **Name JSON; vocab `namefield`:** Names carry `graftChimaera: true` for graft-chimaeras, which are rendered with their
  plus sign, e.g. `+Crataegomespilus`; the property is omitted when false. The `namefield` vocabulary gains
  `GRAFT_CHIMAERA`.
  ([e9cbacc](https://github.com/CatalogueOfLife/backend/commit/e9cbacc16e224299d1d9a0c4ed1359769f66a382))
- **vocab `nomstatus`, `issue`; name `nomStatus`:** New nomenclatural status `ORTHOGRAPHIC_VARIANT` (orth. var.,
  incorrect spelling) for misspellings of a name, which are not available; it is also derived from WoRMS `alternativum`
  and from remarks stating only a misspelling. New issue `SPELLING_CORRECTION_IMPLAUSIBLE` flags spelling corrections
  between names that differ in far more than their spelling.
  ([a4bf0a1](https://github.com/CatalogueOfLife/backend/commit/a4bf0a12547ca1202fb20f699f3ee91f7e7ee9d1),
  [d0be42b](https://github.com/CatalogueOfLife/backend/commit/d0be42be3d49d2d026942e1cdb40ea1edf184330),
  [6cb1a0d](https://github.com/CatalogueOfLife/backend/commit/6cb1a0d655f8b8966eec43e1ea8c3b73873a1a73),
  [#1662](https://github.com/CatalogueOfLife/backend/issues/1662),
  [#1572](https://github.com/CatalogueOfLife/backend/issues/1572))
- **GET /vocab/taxgroup/{name}/icon.svg, GET /vocab/taxgroup/{name}/icon/{64|128|192}.png, vocab `taxgroup`:** Taxonomic
  group icons are served by the API from public domain PhyloPic silhouettes as SVG and as PNG in 64, 128 and 192 pixels,
  so the `icon` and `iconSVG` URLs of the `taxgroup` vocabulary now point to `api.checklistbank.org` instead of
  `images.phylopic.org`. The vocabulary lists the depicted organisms as `iconTaxa`; Eukaryotes, Animals and Chordates
  have composite icons and no `phylopic` id.
  ([d9a4b67](https://github.com/CatalogueOfLife/backend/commit/d9a4b671342852266855152f31e9895a4366a551),
  [01da038](https://github.com/CatalogueOfLife/backend/commit/01da03858c65c7e0223eb104ba692fb8e37781c6),
  [884eae3](https://github.com/CatalogueOfLife/backend/commit/884eae3e5e7943bf187144cab513632c44cf9d70))

### Changed
- **`GET /dataset/{key}/match/nameusage`, matching jobs, `/dataset/{key}/match/gbif`:** In `RELAXED` mode a rank given
  apart from a trinomial without rank marker is only a hint, so `Anas platyrhynchos domesticus` sent as a variety
  matches the form, while a usage of the given rank still wins. A given rank that contradicts the name itself, e.g. a
  subspecies or a genus sent as `SPECIES`, no longer blocks the match: the name is matched again without it, flagged
  `INCONSISTENT_NAME` (the GBIF match notes `taxonRank ... ignored`).
  ([7692b90](https://github.com/CatalogueOfLife/backend/commit/7692b90aefce8adc83163805d95d627b59ff9f88),
  [47a58fb](https://github.com/CatalogueOfLife/backend/commit/47a58fb987f329c22cabe2a5aa6eabfde40af0b8),
  [#1659](https://github.com/CatalogueOfLife/backend/issues/1659),
  [#1649](https://github.com/CatalogueOfLife/backend/issues/1649))
- **`GET /dataset/{key}/match/nameusage`, matching jobs, `/dataset/{key}/match/gbif`, OpenRefine reconciliation:** Match
  queries are interpreted more carefully: a genus with a bracketed infrageneric epithet, `Chaetoceros (Hyalochaete)`, is
  a name below that genus and no longer matches the plant genus *Hyalochaete*; an indetermined name like `Xysticus sp.`
  keeps the rank of its marker and reaches the genus only as a `HIGHERRANK` match. A placeholder like `Mollusca incertae
  sedis` matches the taxon it hangs off as a `HIGHERRANK` match (never in `STRICT` mode), and a whole binomial sent as
  `specificEpithet` is no longer doubled with the genus.
  ([905e3b3](https://github.com/CatalogueOfLife/backend/commit/905e3b34241dcec0fcc8f3725787757291feac52),
  [b400a09](https://github.com/CatalogueOfLife/backend/commit/b400a0934793864aa9bc6de8b27d2c44fec224fe),
  [5c80c53](https://github.com/CatalogueOfLife/backend/commit/5c80c53b56dd6eda86b836e44b2f052c4f5d1508),
  [2ae4df4](https://github.com/CatalogueOfLife/backend/commit/2ae4df427d6db321eee373fca3f1559abb15363e))
- **`GET /dataset/{key}/match/nameusage`, matching jobs, `/dataset/{key}/match/gbif`, OpenRefine reconciliation:** An
  authorship cited with the work it was published in, `X in Y`, equals both `X` and `Y` if the years agree within one,
  so *Pipistrellus kuhlii* (Natterer in Kuhl, 1817) matches (Kuhl, 1817). In `RELAXED` mode a name cited with only its
  basionym author matches the recombination if nothing matches as written, so `Stellaria media L.` is *Stellaria media*
  (L.) Vill. as a `VARIANT`.
  ([1e96a96](https://github.com/CatalogueOfLife/backend/commit/1e96a96681b2778dbee92c7c276c72b4fb910578),
  [52e1d23](https://github.com/CatalogueOfLife/backend/commit/52e1d23a28e6361e0a4a63d82af36774b4a210b1),
  [#1652](https://github.com/CatalogueOfLife/backend/issues/1652),
  [#1660](https://github.com/CatalogueOfLife/backend/issues/1660))
- **`GET /dataset/{key}/taxon/{id}/info`:** The `issues` of a usage info pool the issues of the name's own verbatim
  record with the usage's, as the search does, so a ColDP taxon also shows flags of its separate Name row such as
  doubtful or blacklisted epithets.
  ([cce2ea2](https://github.com/CatalogueOfLife/backend/commit/cce2ea25628d6392e736b886b8e55fe449736cc7))

### Fixed
- The single value lookup `/vocab/{vocab}/{name}` finds its value again; it used to look up the vocabulary name itself
  and never found anything.
  ([d9a4b67](https://github.com/CatalogueOfLife/backend/commit/d9a4b671342852266855152f31e9895a4366a551))

## 2026-10-16 · f77f79c
Live since 2026-10-16 14:53 UTC. Diff:
[17fc9a3…f77f79c](https://github.com/CatalogueOfLife/backend/compare/17fc9a37fd20...f77f79cb5ad9).

### Breaking
- **`GET /dataset/{key}/name/{id}/types`, `GET /dataset/{key}/taxon/{id}/info`, type material JSON, extended ColDP
  export:** A type specimen can typify several names, each with its own type status. Type material records lose `nameId`
  and `status` and carry a `names` list of `{nameId, status}` instead, while `/name/{id}/types` and the `typeMaterial`
  map of the taxon info return type designations `{nameId, status, typeMaterial}`. Extended ColDP exports may list
  several comma separated `nameID`s and statuses in one TypeMaterial row; `typeMaterialCount` counts specimens and
  `typeMaterialByStatusCount` typified names.
  ([6badeae](https://github.com/CatalogueOfLife/backend/commit/6badeaeb48be3a1dc38a3febdff5d55b6a475951),
  [#1645](https://github.com/CatalogueOfLife/backend/issues/1645))
- **`GET /dataset/{key}/import`:** The import history answers a page object with `offset`, `limit`, `total` and the
  attempts in `result` instead of a plain JSON array, and takes an `offset` next to `limit`, which still defaults to 1.
  Clients must read the attempts from `result`; a release has its single attempt on the first page only.
  ([23f1c97](https://github.com/CatalogueOfLife/backend/commit/23f1c975f612d7ad9322c0ecb666cc2de0aef8a6),
  [f77f79c](https://github.com/CatalogueOfLife/backend/commit/f77f79cb5ad98ed03059a6fb9271e5f5a31d11ce),
  [#1647](https://github.com/CatalogueOfLife/backend/issues/1647))
- **`POST /dataset/{key}/sector`:** Creating a sector for a source dataset whose license is not compatible with the
  license of the project is refused with a 400, as such a sector would fail at every sync. *(editors)*
  ([42efe92](https://github.com/CatalogueOfLife/backend/commit/42efe9231ef9d4dcdfed40c2053188d88001c16a),
  [checklistbank#1272](https://github.com/CatalogueOfLife/checklistbank/issues/1272))

### Added
- **`GET /dataset/{key}/import`, `GET /dataset/{key}/import/{attempt}`:** Import attempts of a project carry the
  `releaseKey` of the release they produced; it is null for imports, project duplications and failed releases.
  ([0c9a546](https://github.com/CatalogueOfLife/backend/commit/0c9a54632a66cbbd6e92d8f5b66b6c97056feb72),
  [#1332](https://github.com/CatalogueOfLife/backend/issues/1332))
- **`GET /dataset/{key}/match/gbif`, `GET /dataset/{key}/match/gbif/metadata`:** A GBIF compatible species match per
  dataset answers the requests and responses of GBIF's v2 species match (`usage`, `acceptedUsage`, `classification`,
  `diagnostics` with `matchType`, `confidence` and `alternatives`) with ChecklistBank usage ids as keys, plus a
  `/metadata` resource. It takes `scientificName`, `scientificNameAuthorship`, `taxonRank`, `verbatimTaxonRank`
  (`authorship` and `rank` as aliases), `code`, `genericName`, `specificEpithet`, `infraspecificEpithet`, the
  classification ranks, `usageKey` or `taxonID` lookups, `strict` and `verbose`; the match type is `EXACT` for the very
  name whatever its authorship or subgenus and `VARIANT` only for spelling variants. Only datasets with a prebuilt
  persistent matcher, i.e. published datasets above a minimum size, are served, all others answer 404; fuzzy matching,
  `exclude` and IUCN statuses are not supported.
  ([3e34070](https://github.com/CatalogueOfLife/backend/commit/3e3407032b78a6aed9aeace451ac691f3fab5836),
  [296ca65](https://github.com/CatalogueOfLife/backend/commit/296ca65bc278e29f9998fc1e92954a5d3749a8c7),
  [683b12d](https://github.com/CatalogueOfLife/backend/commit/683b12dceeba4ef75bc92b186ee25e481ad5495a),
  [41ab103](https://github.com/CatalogueOfLife/backend/commit/41ab103508745578169c96389ab6a28562682fd2),
  [6aba48f](https://github.com/CatalogueOfLife/backend/commit/6aba48f807497d6c1d7dbe4511716951b9ec3f5d),
  [71aedb4](https://github.com/CatalogueOfLife/backend/commit/71aedb4dc4495d1b020f6a591c6529139074307a),
  [08fb475](https://github.com/CatalogueOfLife/backend/commit/08fb47576fe3bbb8c3a2149d732696179ca94de1),
  [a14d92c](https://github.com/CatalogueOfLife/backend/commit/a14d92c77b082019baab1cdf9381bbd8129594b9),
  [#1658](https://github.com/CatalogueOfLife/backend/issues/1658),
  [#1659](https://github.com/CatalogueOfLife/backend/issues/1659))
- **GET /dataset/{key}/match/nameusage, POST /dataset/{key}/match/nameusage/job, vocab `matchingmode`:** Name matching
  and matching jobs take a `mode`: `RELAXED`, the new default, falls back to a higher rank taxon and treats some
  conflicts as preferences, `STRICT` never falls back, and `FUZZY` is refused with a 400. The name can also be given in
  parts with `genericName`, `specificEpithet` and `infraspecificEpithet`, which job uploads may provide as ColDP or
  Darwin Core columns instead of a now optional `scientificName`, and an abbreviated genus like `P. concolor` is
  expanded from the classification. The `matchingmode` vocabulary gains `RELAXED`.
  ([cd4f009](https://github.com/CatalogueOfLife/backend/commit/cd4f009386b0df0b7d503b891c2b94f8f6fb8bdb),
  [1eb733c](https://github.com/CatalogueOfLife/backend/commit/1eb733c1c750a94142fbccdc9446303feba9ee38))

### Changed
- **`GET /dataset/{key}/duplicate` as CSV or TSV:** The duplicates download has a new `sourceDataset` column with the
  alias or title of the source dataset, inserted right after `sourceDatasetKey`; clients reading columns by position
  must shift by one.
  ([872aa1f](https://github.com/CatalogueOfLife/backend/commit/872aa1fb6233e257107bdb33668f1d5ced8ca304),
  [#1288](https://github.com/CatalogueOfLife/backend/issues/1288))
- **`GET /dataset/{key}/match/nameusage`, matching jobs, `/dataset/{key}/match/gbif`:** The higher rank fallback (not in
  `STRICT` mode) also applies to indetermined names, so `Xysticus sp.` falls back to its genus and `Panthera pardus
  ssp.` to its species, and a classification entry of another name at the query's own rank counts as a higher rank
  match. A query of only a classification matches its lowest taxon, and epithets without any genus match their
  classification as `HIGHERRANK` instead of answering 400 `Missing name`, or no match in jobs.
  ([475d316](https://github.com/CatalogueOfLife/backend/commit/475d316c924ec15bad730bca5df103dbc9f74ae4),
  [d51aa7e](https://github.com/CatalogueOfLife/backend/commit/d51aa7e68b907250ea88757ca0860617b5730be9))
- **`GET /dataset/{key}/match/nameusage`, matching jobs, `/dataset/{key}/match/gbif`, `/reconcile` and
  `/dataset/{key}/reconcile`:** A differing rank no longer rules out a match within the ranks above the family group or
  within the family group: Osteichthyes as a class matches the parvphylum, Bacteria as a kingdom the domain, while a
  usage of the exact rank still wins. Supergenus and the genus group, species and infraspecific ranks stay strict.
  OpenRefine reconciliation scores such a match 2 or 5 points lower and no longer auto-matches it.
  ([1c8db22](https://github.com/CatalogueOfLife/backend/commit/1c8db2203e6844bae2865d1ea52a9e928c2b2a5e),
  [9c1a298](https://github.com/CatalogueOfLife/backend/commit/9c1a298211d7589f61dd6d216cc325d868bcb918),
  [#1658](https://github.com/CatalogueOfLife/backend/issues/1658),
  [#1659](https://github.com/CatalogueOfLife/backend/issues/1659))
- **GET /dataset/{key}/match/nameusage, matching jobs, /dataset/{key}/match/gbif, OpenRefine reconciliation, vocab
  `taxgroup`:** In `RELAXED` matching a taxonomic group of the query classification that conflicts with a usage is only
  a preference: such a usage is no longer ruled out for a bi- or trinomial classified by nothing more specific than a
  kingdom, or between the overlapping groups protists and animals, protists and fungi, fungi and plants, so plankton
  filed under `kingdom=Animalia` is matched. `STRICT` keeps the veto, and a bi- or trinomial whose authorship compares
  equal matches whatever its group, unless a candidate of a compatible group exists. The `taxgroup` vocabulary lists the
  `overlaps` of each group.
  ([f6d0672](https://github.com/CatalogueOfLife/backend/commit/f6d067203a7521d92a4ea345f595fcad3fec10be),
  [759d5a4](https://github.com/CatalogueOfLife/backend/commit/759d5a49ff5d8161d053468ee5e29df8f30b8d16),
  [#1650](https://github.com/CatalogueOfLife/backend/issues/1650))
- **`GET /dataset/{key}/match/nameusage`, matching jobs, `/dataset/{key}/match/gbif`, OpenRefine reconciliation:**
  Homonyms that nothing tells apart are no longer guessed: unless all candidates are duplicates of one name, the answer
  is `NONE` with the candidates as alternatives or, in `RELAXED` mode, a higher rank match, so a bare `Navicula` matches
  nothing. Among candidates sharing a stemmed name the exact spelling wins (`Euphorbia peplis` vs `peplus`), a query
  without subgenus finds `Aphis (Aphis) nerii`, `Hemiptera` with `order=Hemiptera` gives the order, and a provisional
  usage with exactly the queried name wins over candidates that stay unresolved.
  ([2edf150](https://github.com/CatalogueOfLife/backend/commit/2edf150c72c414398921f68bb87355601255a33a),
  [6580ef6](https://github.com/CatalogueOfLife/backend/commit/6580ef69d133bdd2e73636574d4039b19603c9da),
  [1bfe5ad](https://github.com/CatalogueOfLife/backend/commit/1bfe5ad5af4b34ad9c5b7268f0ef73a5859514d7),
  [bbe8871](https://github.com/CatalogueOfLife/backend/commit/bbe88712bbbacc17940cd6abe1f2a8cf0ed671f0),
  [#1651](https://github.com/CatalogueOfLife/backend/issues/1651),
  [#1566](https://github.com/CatalogueOfLife/backend/issues/1566),
  [#1657](https://github.com/CatalogueOfLife/backend/issues/1657))

### Fixed
- `/dataset/simple?id=` answers `null` for a private dataset the user cannot read, just like for an unknown key, instead
  of revealing it, and its entries now carry the `private` flag.
  ([83cf348](https://github.com/CatalogueOfLife/backend/commit/83cf3480a8b62265db32cdac55a4e69c3fadc64d),
  [#1643](https://github.com/CatalogueOfLife/backend/issues/1643))
- **`GET /dataset/{key}/source/{id}/metrics`:** Source metrics of non merge sectors (`merged=false`) include the
  hierarchy sectors of the source.
  ([857f6eb](https://github.com/CatalogueOfLife/backend/commit/857f6ebd33562377c8575128e7da17dcd7279203),
  [#1530](https://github.com/CatalogueOfLife/backend/issues/1530))
- **Extended ColDP and DwC-A exports:** Synonyms in extended ColDP and DwC-A exports carry the higher classification of
  their accepted taxon, which ends with the accepted taxon itself, instead of none.
  ([48ad2eb](https://github.com/CatalogueOfLife/backend/commit/48ad2eb6f85a6667e87af87da6f20065b79a32b1),
  [#1556](https://github.com/CatalogueOfLife/backend/issues/1556))

## 2026-10-12 · 17fc9a3
Live since 2026-10-12 07:47 UTC (6 deploys folded together). Diff:
[1e853c7…17fc9a3](https://github.com/CatalogueOfLife/backend/compare/1e853c739eea...17fc9a37fd20).

### Added
- **Name JSON: `combinationAuthorship`, `basionymAuthorship`; ColDP exports:** Authorships carry `bracketedYear: true`
  when the year is known only from outside the work, as in *Toleria aegerides* (Strand, [1916]); `year` stays plain and
  the property is omitted when false. ColDP exports keep the square brackets in the year columns.
  ([1633805](https://github.com/CatalogueOfLife/backend/commit/1633805e92c0874a6f3cd9b51ce335ded624c15f))
- New issue `PLACEMENT_CONFLICT` flags accepted genera placed in a taxonomic group in which no genus of that name is
  known by the reference checklists, by default the COL base release and IRMNG, e.g. a fungus filed under the plant
  family of its host. The new report `GET /dataset/placementConflict` lists datasets whose latest import has at least
  `minRatio` (default 0.1) and `minConflicts` (default 1) such genera, filtered by `type` and paged, with `datasetKey`,
  `title`, `type`, `attempt`, `genera`, `conflicts` and `ratio`; as CSV or TSV it is returned unpaged with a header row.
  Merges skip such genera they cannot place with the new ignore reason `PLACEMENT_CONFLICT`.
  ([665a912](https://github.com/CatalogueOfLife/backend/commit/665a912792bd8114dc52204965969381a80a9b1f),
  [a27ef57](https://github.com/CatalogueOfLife/backend/commit/a27ef57aea6c02b4359468af21a4170a96063d06),
  [f9e38aa](https://github.com/CatalogueOfLife/backend/commit/f9e38aa8be3152e5c6eb8ae0ab06950ce092f51c),
  [17fc9a3](https://github.com/CatalogueOfLife/backend/commit/17fc9a37fd20d56c9a04ef76e39abd934a5b58dc),
  [#1608](https://github.com/CatalogueOfLife/backend/issues/1608))
- **vocab `issue`:** New INFO issue `NOMENCLATURAL_CODE_INFERRED` marks names whose nomenclatural code was given neither
  by the record nor by the dataset, but derived from the taxonomic group of their classification or guessed from their
  authorship. ([322768e](https://github.com/CatalogueOfLife/backend/commit/322768e66f81d6285fc6eddedccfb6fac2036b1a))

### Changed
- **`POST /dataset/{key}/decision`, `PUT /dataset/{key}/decision/{id}`:** Creating a decision, or changing the id of its
  subject, fills the `subject` from the linked usage: name, authorship, rank, code, status and the `parent` name (the
  accepted name for synonyms), overriding what the request sent. While the subject id is unchanged the stored subject is
  kept, and rematches use the parent to tell homonyms apart. *(editors)*
  ([bc161e3](https://github.com/CatalogueOfLife/backend/commit/bc161e3b1f35562583e95479f151658796d54708),
  [#1639](https://github.com/CatalogueOfLife/backend/issues/1639))
- **`GET /dataset/{key}/sector/sync/compare`:** Reviewers of a project may now compare sector sync metrics, not only its
  editors and admins. *(editors)*
  ([1474f1c](https://github.com/CatalogueOfLife/backend/commit/1474f1cfa4e847ed3579f670964b4a1d9331d72d))

### Fixed
- **`label` of names and name usages:** Labels no longer repeat an authorship the name already holds in another spelling
  (`Ovis sp. Aries Linnaeus, 1758 Linnæus, 1758`), keep a non ASCII last letter of a sensu author (`Vujić` was cut to
  `Vuji`), and add no synthetic rank marker before an unparsed rest that starts with one (`Aa sp. spp.` is now `Aa
  spp.`). ([660f955](https://github.com/CatalogueOfLife/backend/commit/660f955de60201b81104104360fda1ece806bdc2),
  [e05238b](https://github.com/CatalogueOfLife/backend/commit/e05238ba5e97909519ce190b30d0fb0d81017df8),
  [3eb0137](https://github.com/CatalogueOfLife/backend/commit/3eb0137d6d1d4c885e2a3ce7f9bb723f859a66b8),
  [#1620](https://github.com/CatalogueOfLife/backend/issues/1620),
  [#1621](https://github.com/CatalogueOfLife/backend/issues/1621),
  [#1623](https://github.com/CatalogueOfLife/backend/issues/1623))

## 2026-10-09 · 1e853c7
Live since 2026-10-09 00:34 UTC (2 deploys folded together). Diff:
[4939ec1…1e853c7](https://github.com/CatalogueOfLife/backend/compare/4939ec1a2b71...1e853c739eea).

### Breaking
- **Name JSON in all name and name usage responses:** The top level `sanctioningAuthor` of a name is gone. The
  sanctioning author of sanctioned fungal names now sits on each authorship, as
  `combinationAuthorship.sanctioningAuthor` and, new, `basionymAuthorship.sanctioningAuthor` for a sanctioned basionym,
  e.g. *Merulius lacrimans* (Wulfen : Fr.) Schum. Clients must read it from the authorship objects; a top level
  `sanctioningAuthor` in request bodies is still accepted as the combination's sanctioning author.
  ([ac9f86f](https://github.com/CatalogueOfLife/backend/commit/ac9f86f6df1977d467b9f833286fff0835e4c0c8))
- **`POST /dataset/{key}/export`, `GET /export`, `GET /export/{id}`:** Excel exports are no longer offered: the `excel`
  property of export requests and the `excel` filter of the export search are gone, and a request still asking for Excel
  gets the normal archive. The `taxGroups` request flag and filter are gone too, as a `classification` export now always
  includes the `clb:taxGroup` column, and export results no longer report `truncated` row types.
  ([04ff1ca](https://github.com/CatalogueOfLife/backend/commit/04ff1cafe5b7f320f2d57b6bf02f763f07b23808),
  [#1613](https://github.com/CatalogueOfLife/backend/issues/1613))
- **Extended ColDP export archives:** Extended ColDP exports no longer contain `reference.json`, the CSL-JSON array of
  all references. Use `reference.jsonl`, the same CSL-JSON with one reference per line, or `reference.bib`.
  ([2970e34](https://github.com/CatalogueOfLife/backend/commit/2970e34a609c91818b372ac33cbf17b3935c0d50))

### Added
- **Name JSON: `combinationAuthorship`, `basionymAuthorship`; ColDP exports:** Authorships carry `anonymous: true` for
  anonymously published works (a bare `Anon.`) or authors attributed only from external evidence, e.g. `[Denis &
  Schiffermüller], 1775`; the property is omitted when false. ColDP exports, which have no column for it, write a code
  specific `Anon.` or the attributed authors in square brackets into the author columns. Name matching compares an
  anonymous work with a named author by year only, so `Aodon Anonymous, 1798` matches `Lacepède, 1798`.
  ([a598337](https://github.com/CatalogueOfLife/backend/commit/a59833729006a38422377ddfbb16314a0af7578b),
  [#1611](https://github.com/CatalogueOfLife/backend/issues/1611))
- New endpoint returning the raw result of the GBIF name parser without any ChecklistBank interpretation or issues: `GET
  /parser/name/native?q=&authorship=&rank=&code=` for a single name (400 without `q`), and `POST` with one name per line
  as `text/plain` or a JSON array of `{name, authorship, rank, code}` objects. The `result` property tells a parsed from
  an unparsable name, a parsed result carries a `label`, and informal names are parsed names of type `INFORMAL` (there
  is no separate informal result).
  ([fb84e2a](https://github.com/CatalogueOfLife/backend/commit/fb84e2a53d460e3f81db385232f0d4c7971a3e22),
  [7efb885](https://github.com/CatalogueOfLife/backend/commit/7efb885fd94995a9ffdf91b1e65a772a99ece2d0),
  [5f46ab9](https://github.com/CatalogueOfLife/backend/commit/5f46ab97754bb966fae8574022d880e0d292e9d6))

### Changed
- Parsed names returned by `/parser/name` now also include `extinct`, `taxonomicNote` and `publishedIn` extracted from
  the name string. Plain text and file uploads skip blank lines instead of returning an entry for them.
  ([fb84e2a](https://github.com/CatalogueOfLife/backend/commit/fb84e2a53d460e3f81db385232f0d4c7971a3e22))
- **`GET|POST /parser/name`, `/parser/name/native`:** The name parser endpoints run name-parser 6 with name-parser-rust
  0.4.1: a nomenclatural code is only set on evidence of one code, no longer from the authorship style alone, quotes
  around a name are dropped, UTF-8 read as Windows-1252 is repaired, and an in-citation (`X in Y`) is part of the
  authorship. A name and its separate authorship are parsed together once, keeping the year and basionym brackets of the
  name string, and an authorship is no longer shown twice in the name of informal or partly parsed names.
  ([5f46ab9](https://github.com/CatalogueOfLife/backend/commit/5f46ab97754bb966fae8574022d880e0d292e9d6),
  [c6ff60d](https://github.com/CatalogueOfLife/backend/commit/c6ff60d6bb0b9dd72a920d4fa688c79e2e5b777b),
  [6dd4ff7](https://github.com/CatalogueOfLife/backend/commit/6dd4ff7ea2ab24e9d038b459a881d9b8da9acf86),
  [cbc9751](https://github.com/CatalogueOfLife/backend/commit/cbc9751daddd5f266760a29ca7cd8e13c9fa8d7f))

## 2026-10-07 · 4939ec1
Live since 2026-10-07 10:42 UTC. Diff:
[c988b17…4939ec1](https://github.com/CatalogueOfLife/backend/compare/c988b17b4cb0...4939ec1a2b71).

### Breaking
- **GET/POST/`PUT /dataset/{key}/sector`:** Sectors gain `issueExclusion`, `blockedNames` and `blockedNamePatterns`, and
  `copyAccordingTo`, `removeOrdinals`, `createImplicitNames` and `authorshipUpdate` are persisted (the first three were
  silently dropped before). Unset they are now omitted rather than sent with a default such as `createImplicitNames:
  true`, meaning inherited from profiles or defaults; read the effective values from
  `/dataset/{key}/sector/{id}/settings`. Creating a sector with an invalid regular expression answers 400. *(editors)*
  ([d1f7d8f](https://github.com/CatalogueOfLife/backend/commit/d1f7d8ff40a90abc26ae161a2ee4e083d0785248),
  [d1b7b8e](https://github.com/CatalogueOfLife/backend/commit/d1b7b8efb9e13f8abaae4e7e28f3f281d65bb920),
  [bb2f5e9](https://github.com/CatalogueOfLife/backend/commit/bb2f5e9dfb98082bfe345092f516e2e56dd5120b))
- **`GET /vocab/setting`, `PUT /dataset/{key}/settings`:** The project settings `SECTOR_ENTITIES`, `SECTOR_RANKS`,
  `SECTOR_NAME_TYPES`, `SECTOR_NAME_STATUS_EXCLUSION`, `SECTOR_COPY_ACCORDING_TO`, `SECTOR_REMOVE_ORDINALS` and
  `SECTOR_CREATE_IMPLICIT_NAMES` are removed; existing values were migrated into a project defaults profile and a merge
  only profile. Unknown setting keys are now ignored instead of failing, and the `issueExclusion`, `blockedNames` and
  `blockedNamePatterns` of an extended release config are ignored too: set them on sector profiles or sectors, where
  they now apply to attach and union sectors as well as merges. *(editors)*
  ([87a59fd](https://github.com/CatalogueOfLife/backend/commit/87a59fdb2ed99df4911a214d43391387e7ee8999),
  [a50c856](https://github.com/CatalogueOfLife/backend/commit/a50c8566183a00b087ac85213abe0b1f528a2832),
  [a32232c](https://github.com/CatalogueOfLife/backend/commit/a32232c67645791c52e16edaf296edf570db777c))

### Added
- **`GET /dataset/{key}/export` (ColDP, extended):** The `NameUsage` file of extended ColDP exports has a new
  `clb:taxGroup` column with the taxonomic group generated for every usage from its name and classification; synonyms
  take the group of their accepted taxon. Archive exports now write all accepted names before any synonym.
  ([0b42ef8](https://github.com/CatalogueOfLife/backend/commit/0b42ef87a401ebd26c1365955e621bfa1e0dc6d0),
  [37e3208](https://github.com/CatalogueOfLife/backend/commit/37e3208c80102044945cf9e9acd5c5ce68288f4b))
- Sector profiles hold sync settings for every sector of a project their `selector` (modes, dataset types, publishers,
  `anySectorPublisher`, subject datasets, sector keys) matches, cascading by `position` with the sector itself having
  the last word. CRUD lives at `/dataset/{key}/sector/profile`, `GET .../profile/{id}/sector` lists the selected
  sectors, `POST .../profile/preview` previews an unsaved selector, `GET /dataset/{key}/sector?profileKey=` filters
  sectors by profile, and `GET /dataset/{key}/sector/{id}/settings` returns the effective settings of a sector with the
  level each value comes from. Releases carry their project's profiles. *(editors)*
  ([9ee6687](https://github.com/CatalogueOfLife/backend/commit/9ee668742f26f8d819e99955d4a703fc380b9cc0),
  [862764f](https://github.com/CatalogueOfLife/backend/commit/862764fafc51d92356a9e50fc944fdd276ec3455),
  [0f9e4ee](https://github.com/CatalogueOfLife/backend/commit/0f9e4eed309aef6f536a1662aeb74acb6300cbef),
  [46a5d35](https://github.com/CatalogueOfLife/backend/commit/46a5d3557243305c442354642818ff40300f3978),
  [d2e1ff6](https://github.com/CatalogueOfLife/backend/commit/d2e1ff6529568c8907da822284d2434c54764b14),
  [e37d786](https://github.com/CatalogueOfLife/backend/commit/e37d786b5b03f1d3f2298073bc7df600fd064281),
  [bb2f5e9](https://github.com/CatalogueOfLife/backend/commit/bb2f5e9dfb98082bfe345092f516e2e56dd5120b),
  [64fcd06](https://github.com/CatalogueOfLife/backend/commit/64fcd06dc5f6020add052e386718bf2d8a3430fd),
  [a50c856](https://github.com/CatalogueOfLife/backend/commit/a50c8566183a00b087ac85213abe0b1f528a2832),
  [d1b7b8e](https://github.com/CatalogueOfLife/backend/commit/d1b7b8efb9e13f8abaae4e7e28f3f281d65bb920))

## 2026-10-05 · c988b17
Live since 2026-10-05 09:59 UTC (2 deploys folded together). Diff:
[68b294a…c988b17](https://github.com/CatalogueOfLife/backend/compare/68b294a7f4e6...c988b17b4cb0).

### Breaking
- **`GET /dataset/{key}/export` (simple ColDP and DwC-A classification exports), `GET /vocab/term`:** The simple (non
  extended) ColDP and DwC-A classification downloads drop the `clb:taxGroupFromName` column and keep only
  `clb:taxGroup`, which already weighs the name together with its classification. The term `clb:taxGroupFromName` is no
  longer listed by `/vocab/term`.
  ([4ce7fca](https://github.com/CatalogueOfLife/backend/commit/4ce7fcabd7ad6dd6d074a272e5f01437be72510e))

### Added
- **`GET /vocab/issue`, `GET /vocab/infogroup`:** New issue `POTENTIALLY_EXTINCT`, raised when a merged source flags a
  taxon as extinct that is not flagged extinct itself. New info group `ENVIRONMENT` marks environments filled in from a
  secondary source.
  ([c42625c](https://github.com/CatalogueOfLife/backend/commit/c42625c7449e56ddeb4c212b6a325a6fa60f6271))

### Changed
- **`GET /vocab/identifier-scope`:** The `wfo` identifier scope is now titled WFO Plant List and resolves to
  `https://wfoplantlist.org/taxon/{id}`. The `tpl` scope (The Plant List) has no resolver any more, as the site is
  offline. ([327b804](https://github.com/CatalogueOfLife/backend/commit/327b804a05af6cba33358eced3cc9627e3804204),
  [data#1735](https://github.com/CatalogueOfLife/data/issues/1735))
- **`GET /dataset/{key}/nameusage/search`, `GET /nameusage/search`:** Relevance ranked searches over vernacular names
  put usages with a vernacular name exactly equal to `q` (case and accent insensitive) at the top, so the genus Quercus
  with its 119 names including "Oak" now ranks first for `q=oak`. Takes effect once the search index is rebuilt.
  ([c3cb945](https://github.com/CatalogueOfLife/backend/commit/c3cb945e13b53d156849cf672e163b662e286c30),
  [gbif/taxon-ws#71](https://github.com/gbif/taxon-ws/issues/71))

### Fixed
- The OpenAPI document is served as YAML again (`/openapi.yaml` or `Accept: application/yaml`), which failed with a 500.
  The JSON version is now spec conform: schemas no longer carry `exampleSetFlag` and `types`, and security requirements
  are no longer rendered as `{}`.
  ([a71e987](https://github.com/CatalogueOfLife/backend/commit/a71e9871f50650213dfa28a078879bfac74a0da6))

## 2026-09-25 · 68b294a
Live since 2026-09-25 15:42 UTC. Diff:
[4ca241d…68b294a](https://github.com/CatalogueOfLife/backend/compare/4ca241de279e...68b294a7f4e6).

### Changed
- Taxonomic groups are derived from much larger, reviewed name dictionaries (all APG angiosperm families and clades,
  ~15,500 arthropod names, cyanobacteria as bacteria), homonyms used in different groups resolve to their lowest common
  group, and conflicting groups in a classification are weighed by the number of names behind them instead of returning
  no group. This changes `/parser/taxgroup` results and the `group` of usages in search and the `clb:taxGroup` export
  column once data is reindexed or exported again.
  ([a2aafc7](https://github.com/CatalogueOfLife/backend/commit/a2aafc7086706ca4b5444f74bc21d127eeb39334),
  [02b4502](https://github.com/CatalogueOfLife/backend/commit/02b4502e1c1d98f8a936cb26684a402716b085e3),
  [2cbe9e8](https://github.com/CatalogueOfLife/backend/commit/2cbe9e80774f6b4a3bf69a45dadc489842f2e0b2),
  [059f238](https://github.com/CatalogueOfLife/backend/commit/059f238494da93bc0039759667935a3f5a6985ff),
  [ac32064](https://github.com/CatalogueOfLife/backend/commit/ac3206432ff3a67d1dfca1166b73264714c71f88),
  [effd011](https://github.com/CatalogueOfLife/backend/commit/effd01189f5353f1aec551af150b954c56950007),
  [249abdc](https://github.com/CatalogueOfLife/backend/commit/249abdc1535162eb78d6a6e199e9cddc5f4a5f14),
  [d7077d2](https://github.com/CatalogueOfLife/backend/commit/d7077d20ba0d05d3869743a504418ac78002a42f),
  [#1607](https://github.com/CatalogueOfLife/backend/issues/1607))

## 2026-09-22 · 4ca241d
Live since 2026-09-22 19:36 UTC (3 deploys folded together). Diff:
[924c2a8…4ca241d](https://github.com/CatalogueOfLife/backend/compare/924c2a8d5364...4ca241de279e).

### Breaking
- **`GET /dataset/{key}/match/nameusage`:** Name match results no longer carry `canonicalId`, `canonical` or
  `namesIndexMatchType` on the matched `usage`, its `alternatives` and their `classification` entries, nor on the `name`
  of `GET /parser/taxgroup`. Since the names index became canonical only they always repeated `namesIndexId`, were
  always `true` or always `NONE`; read `namesIndexId` instead.
  ([433facb](https://github.com/CatalogueOfLife/backend/commit/433facbe43f43fa2696b7b0f8db6434a33bc4717),
  [3b47f6c](https://github.com/CatalogueOfLife/backend/commit/3b47f6c2d1294d8758a6879ccdfaf5a21d75cd9d),
  [#1599](https://github.com/CatalogueOfLife/backend/issues/1599))

### Added
- **Release ID reports on the download server:** Release ID reports gain `superseded.tsv`, naming the surviving usage
  that took over an id a release dropped (e.g. a removed duplicate), and extended releases also write `base-deleted.tsv`
  with the deletions their base release already made. Every row of the deleted and resurrected reports now carries the
  name. ([555c9be](https://github.com/CatalogueOfLife/backend/commit/555c9be6ecb8278cc26e1b5c1e6cdf5f796b5376),
  [d9980fc](https://github.com/CatalogueOfLife/backend/commit/d9980fcec1dcbfa42b590d454e5b76136d899e35),
  [efb9a89](https://github.com/CatalogueOfLife/backend/commit/efb9a89dc7fad00533fa4546401395783f81c72e),
  [9af266f](https://github.com/CatalogueOfLife/backend/commit/9af266f4fe1f08962da43551955a62015a2c281d))
- **`GET /vocab/ignorereason`:** New ignore reasons reported in sector sync metrics: `AMBIGUOUS_HOMONYM` (a genus that
  could not be told apart from a same-named genus of different authorship, skipped with its subtree), `BLOCKED_NAME` and
  `ISSUE_EXCLUSION` (names dropped by the blocked name lists or issue exclusions of a sector or its profiles).
  ([2cf009a](https://github.com/CatalogueOfLife/backend/commit/2cf009a62e8b0404087b3d1dd29c9260de25dfd4),
  [a32232c](https://github.com/CatalogueOfLife/backend/commit/a32232c67645791c52e16edaf296edf570db777c),
  [data#1718](https://github.com/CatalogueOfLife/data/issues/1718))
- **Project release config `stableNameIds`:** Project release configs accept `stableNameIds`, off by default. When on,
  the name records of a release take the stable id of one of their usages, so `/name/{id}` and `/taxon/{id}` share an
  identifier and the `NameID` columns of exports stop changing between releases. *(editors)*
  ([60b4295](https://github.com/CatalogueOfLife/backend/commit/60b4295a54aae1ec281ee975411a5937054240a6))

### Changed
- **`GET /dataset/{key}/match/nameusage`:** When a genus query with authorship and classification shares its canonical
  name with a genus of different authorship, the two are compared at the lowest rank between family and order present in
  both classifications, falling back to their taxonomic group. Equal lineage now matches the existing genus (e.g.
  Amanita under Agaricales without a family) instead of no match; a different lineage or group keeps them apart as
  homonyms. ([2cf009a](https://github.com/CatalogueOfLife/backend/commit/2cf009a62e8b0404087b3d1dd29c9260de25dfd4),
  [data#1718](https://github.com/CatalogueOfLife/data/issues/1718))
- **`POST /parser/homotypic`:** Homotypic grouping keeps original names of the same epithet and author in different
  genera apart when they come from one source, relates only orthographic variants of the same genus and rank as spelling
  corrections, and picks the alphabetically first of equally trusted original names as the basionym, so the result no
  longer depends on input order.
  ([4ca241d](https://github.com/CatalogueOfLife/backend/commit/4ca241de279eed35a215582feac42751b6db1c85),
  [f1356b1](https://github.com/CatalogueOfLife/backend/commit/f1356b16e0e618ce99267f64f0e79a758661e153),
  [#1600](https://github.com/CatalogueOfLife/backend/issues/1600))

### Fixed
- **`GET /dataset/{key}/match/nameusage`, `GET /nidx/match`:** Names written in a non Latin script or made of
  punctuation only (e.g. 冷杉, `?`, `"? Gentianales"`) get no names index id any more and therefore no match. Before, all
  of them shared one names index entry per key shape and matched unrelated names. Latin names with a stray non foldable
  character are still indexed.
  ([c2d6c21](https://github.com/CatalogueOfLife/backend/commit/c2d6c211068c6adeb01fe776e0ce9644f7794cfe),
  [#1598](https://github.com/CatalogueOfLife/backend/issues/1598))
- **`POST /dataset/{key}/reconcile`:** OpenRefine reconciliation scores the alternative candidates against the query
  like the primary match, never above the primary's score. Since the names index became canonical only every alternative
  had scored 0. ([000d65b](https://github.com/CatalogueOfLife/backend/commit/000d65b4b8fafa8db0c82345487cda81612ebbc7),
  [#1599](https://github.com/CatalogueOfLife/backend/issues/1599))
- **`POST /dataset/{key}/export/search`:** The search download now reads its query string exactly like `GET
  /dataset/{key}/nameusage/search`, so `q`, `content`, `type`, `sortBy`, `reverse`, `minRank` and `maxRank` are
  honoured. Before, only filters were taken from the query string and a `q=Abies` download exported the whole dataset. A
  parameter in the query string wins over the same one in the JSON body.
  ([a1dc304](https://github.com/CatalogueOfLife/backend/commit/a1dc304176abfd83e06ba4f0ba92fa0aa1427286))

## 2026-09-18 · 924c2a8
Live since 2026-09-18 13:54 UTC (3 deploys folded together). Diff:
[1635c19…924c2a8](https://github.com/CatalogueOfLife/backend/compare/1635c1924724...924c2a8d5364).

### Added
- **`GET /dataset/{key}/review`:** New endpoint with the status of the AI review of a release (`NONE`, `RUNNING`,
  `FINISHED`, `FAILED`), the previous release it compares against, the `reportURI` of the HTML report and its cost.
  Readable by anyone who can read the release and never cached.
  ([471d89d](https://github.com/CatalogueOfLife/backend/commit/471d89d8bd08f20046cc34957d671641953da3bc),
  [3d86463](https://github.com/CatalogueOfLife/backend/commit/3d864637028b8d1c11f89c12c41879aa297df8b2),
  [b767150](https://github.com/CatalogueOfLife/backend/commit/b76715003021e96aff4b9d85dc0fd7d8a0a5cb8b))
- Editors can request an AI review of a release with `POST /dataset/{key}/review` (answers the job; 409 if already
  reviewed or running, 503 if not configured; `force=true` for admins only). `GET
  /dataset/{key}/sector/sync/compare?to=&minChange=0.1` lists the sectors whose sync metrics changed by more than
  `minChange` against another dataset, by default the previous public release, or that were added, removed or emptied.
  *(editors)* ([471d89d](https://github.com/CatalogueOfLife/backend/commit/471d89d8bd08f20046cc34957d671641953da3bc),
  [7ee3905](https://github.com/CatalogueOfLife/backend/commit/7ee3905cb8866ea4cc6db33946088405174e5edc))

### Changed
- **`GET /dataset/{key}/match/nameusage`:** Author comparison, used by name matching to tell homonyms apart, treats an
  author cited by the first part of a compound surname as the same person ("Bory", "Bory de Saint-Vincent" and "J.B.M.
  Bory de St. Vincent" now compare equal), and the author abbreviation map spells out compound surnames it used to
  collapse into initials (e.g. Fischer von Waldheim, Ruiz López, De Notaris).
  ([4c390c2](https://github.com/CatalogueOfLife/backend/commit/4c390c2ed5c1e316aede00d69222ef33e8d817b5),
  [29c7ae1](https://github.com/CatalogueOfLife/backend/commit/29c7ae1198d6127e46971c61759e121dec786827),
  [#1595](https://github.com/CatalogueOfLife/backend/issues/1595),
  [#1597](https://github.com/CatalogueOfLife/backend/issues/1597))

## 2026-09-16 · 1635c19
Live since 2026-09-16 15:16 UTC (2 deploys folded together). Diff:
[9d23dd3…1635c19](https://github.com/CatalogueOfLife/backend/compare/9d23dd3870b6...1635c1924724).

### Changed
- **Stable identifiers of releases (`/dataset/{key}/taxon/{id}`):** Release identifiers are assigned on evidence: adding
  or removing an authorship, an unranked name or citation variants such as `Mill.`/`Miller` no longer cost a name its
  identifier, while a genuinely different author, an incompatible rank or misapplied vs. non misapplied status rule a
  reuse out. The id the previous release published wins over a resurrected older one, base release ids win over ids only
  issued in extended releases, and an id is never issued again to a different name.
  ([3df204d](https://github.com/CatalogueOfLife/backend/commit/3df204d5ef6eacb32d03922d0fba5a118d0419cf),
  [2bcfbc4](https://github.com/CatalogueOfLife/backend/commit/2bcfbc4aa1ec781ccbb3dcfc1145eec8a1b6ac4d),
  [adf3b54](https://github.com/CatalogueOfLife/backend/commit/adf3b54398c3bb0007d195da5a19d6e4b4c44583),
  [f33a737](https://github.com/CatalogueOfLife/backend/commit/f33a7377f66b24e0c6f8aacd634f18175ddc4516),
  [f7b865f](https://github.com/CatalogueOfLife/backend/commit/f7b865fa861471f57c94cff9f6409e960d0c942a),
  [cf33470](https://github.com/CatalogueOfLife/backend/commit/cf3347001b632d1b9cf6fafad7578af81f8cdbea),
  [345679b](https://github.com/CatalogueOfLife/backend/commit/345679bdcacbeff00c5c595edaa7d29e28d23e10),
  [aed9286](https://github.com/CatalogueOfLife/backend/commit/aed9286cf7f5a0353bb8296145c0e13268713107),
  [#1289](https://github.com/CatalogueOfLife/backend/issues/1289),
  [#1326](https://github.com/CatalogueOfLife/backend/issues/1326))
- Several sectors may now share a subject, e.g. an attach and a vernacular only merge sector, instead of being rejected
  with "Sector already exists"; only one hierarchy sector per project remains allowed. Potential duplicates are listed
  by `GET /dataset/{key}/sector?duplicates=true` and, grouped and paged by group, by the new `GET
  /dataset/{key}/sector/duplicate`, both after all other filters. *(editors)*
  ([b5c82ae](https://github.com/CatalogueOfLife/backend/commit/b5c82aef7d7bd18913e6c84a9b72d457b3787cbb),
  [#1581](https://github.com/CatalogueOfLife/backend/issues/1581))

### Fixed
- **`POST /dataset/{key}/match/nameusage/job`:** Single column uploads keep commas inside names (e.g. "Aaroniella
  badonneli (Danks, 1950)") instead of being split into columns. A delimiter is only detected when every probed line has
  it in equal numbers, quoted commas ignored; an explicit CSV or TSV content type is honoured, and
  `text/tab-separated-values` and `text/comma-separated-values` are accepted.
  ([1635c19](https://github.com/CatalogueOfLife/backend/commit/1635c19247243f8508bbaf86842488d5b62fc771),
  [checklistbank#1730](https://github.com/CatalogueOfLife/checklistbank/issues/1730))

## 2026-09-09 · 9d23dd3
Live since 2026-09-09 12:29 UTC (5 deploys folded together). Diff:
[307cb81…9d23dd3](https://github.com/CatalogueOfLife/backend/compare/307cb81aa005...9d23dd3870b6).

### Breaking
- **`POST /dataset/{key}/release`, `POST /dataset/{key}/xrelease`:** Releasing a project now answers 400, listing the
  sectors, while a sector holds the leftovers of a sync that did not finish; re-sync them or pass the new `force=true`
  to release anyway. A failed sync that already removed the sector's old content now leaves `syncAttempt` pointing at
  the failed attempt, and such sectors are re-synced by the scheduler. *(editors)*
  ([c9ae46b](https://github.com/CatalogueOfLife/backend/commit/c9ae46b72595e9936eb9837ae3bd2f983f3cc39b))
- **`GET /dataset/{key}/sector`:** Sector `subject` and `target` carry a new `stale` flag, true when the id still
  resolves but to a differently named usage (compared case insensitively). The search parameter `wrongSubject`, which
  only checked the subject, is replaced by `stale=true`, matching either side. *(editors)*
  ([b4a32e8](https://github.com/CatalogueOfLife/backend/commit/b4a32e868cfdd8b96b34ced09b0b9bbe07efe2df),
  [#1575](https://github.com/CatalogueOfLife/backend/issues/1575))

### Added
- **`GET /dataset/{key}/simple`:** New endpoint returning the slim dataset representation of a single dataset. Like
  other dataset paths it accepts aliases and magic keys in place of `{key}`.
  ([6621576](https://github.com/CatalogueOfLife/backend/commit/66215768d97fb20e42739221e1adcfd4af8d76c9))
- **`GET /dataset/{key}/sector`:** New `key` parameter to find a sector by its own key; the inherited `id` parameter
  matches the subject or target taxon id. *(editors)*
  ([7fef881](https://github.com/CatalogueOfLife/backend/commit/7fef8814c157b5d427bab16c312fa4de709b0fac))

### Changed
- **`PUT /dataset/{key}/sector/{id}`:** On update the sector's `subject` and `target` names are taken from the linked
  usages: an unchanged id keeps the stored copy, a new id copies name and authorship from its usage, and only an id that
  does not resolve keeps what was sent. *(editors)*
  ([9d23dd3](https://github.com/CatalogueOfLife/backend/commit/9d23dd3870b6acab3727c31e23c16d6ec714eab9))

### Fixed
- **`GET /dataset/{key}/source`, `GET /dataset/{key}/source/simple`, `GET /dataset/{key}/source/suggest`, `GET
  /dataset/{key}/source/{id}/metrics`, `GET /dataset/{key}/assembly`:** These endpoints always answer JSON. Opened in a
  browser, whose `Accept` header prefers XML, they used to answer XML or a 400 error. An unsupported `Accept` type now
  gets a 406 instead of a 500; the EML, YAML, CSL and BibTeX formats of a single source are unaffected.
  ([bd6ede2](https://github.com/CatalogueOfLife/backend/commit/bd6ede2b8309bd8bed4e04a21508a53017cff13a))
- **Cache-Control header:** Error responses (status 400 and above) are no longer sent with a public `Cache-Control` max
  age, so a transient error on a release is not kept for a week by caches and browsers. Redirects stay cacheable.
  ([bd6ede2](https://github.com/CatalogueOfLife/backend/commit/bd6ede2b8309bd8bed4e04a21508a53017cff13a))
- **`GET /dataset/{key}/match/nameusage`, `POST /dataset/{key}/match/nameusage/job`:** A rank marker written into the
  name, such as `subsp.`, `var.`, `subvar.`, `f.`, `subg.` or `sect.`, is now used as the rank of the query when no
  explicit `rank` is given. "Festuca rubra subsp. pruinosa" used to match the variety of that epithet; a wrongly used
  marker can now fall back to a higher rank match instead of matching a neighbouring rank.
  ([2a29dd0](https://github.com/CatalogueOfLife/backend/commit/2a29dd040960bf5165c05b9da7ed7585d1678c1d),
  [#1577](https://github.com/CatalogueOfLife/backend/issues/1577))
- **`POST /dataset/{key}/match/nameusage/job?sourceDatasetKey`=:** Matching a ChecklistBank source dataset now echoes
  each input usage as `original_ID`, `original_scientificName`, `original_authorship`, `original_phrase`,
  `original_rank`, `original_code`, `original_group` and `original_status` columns, like file uploads echo their own
  columns; the result used to start at `matchType`. A `taxonID` restricting such a job is now looked up in the source
  dataset. ([f91b81b](https://github.com/CatalogueOfLife/backend/commit/f91b81b30982a30c121e5e13087f530cff72ff61),
  [a8e2737](https://github.com/CatalogueOfLife/backend/commit/a8e2737fb0fa3eedc61f983ba4beb3dc070fc966))
- **Stable identifiers of releases (`/dataset/{key}/taxon/{id}`):** Extended releases no longer publish temporary usage
  ids of 19 characters or less (e.g. `vYOrvZV81KuK9xP9V-W` for Serpentes in COL26.6 XR); every temporary id is mapped to
  a stable one. Usages that keep a non stable id because they have no names index match are listed in a new
  `temporary.tsv` release report.
  ([06253ce](https://github.com/CatalogueOfLife/backend/commit/06253ce3ea482bdf092dcfc8101a99e1d51815d8))
- **`GET /dataset/{key}/sector/{id}/sync`, `GET /dataset/{key}/nameusage/search`:** Sync metrics of merge sectors count
  the vernacular names and name relations they add to usages of other sectors, which a vernacular only merge sector
  always reported as 0, and project search reindexes the usages a merge enriched. *(editors)*
  ([b52890e](https://github.com/CatalogueOfLife/backend/commit/b52890e7c0e81e5de741ff17634d7e286cb0d818),
  [#1576](https://github.com/CatalogueOfLife/backend/issues/1576))

## 2026-09-07 · 307cb81
Live since 2026-09-07 09:56 UTC (3 deploys folded together). Diff:
[cc7b766…307cb81](https://github.com/CatalogueOfLife/backend/compare/cc7b7668bfde...307cb81aa005).

### Added
- **`GET /dataset/{key}/import`, `GET /dataset/{key}/sector/{id}/sync`:** Import and sector sync metrics have a new
  `taxonPropertyCount`. Attempts made before this change have none. Excel exports now also take taxon properties into
  account when checking the row limit.
  ([1e0c1f4](https://github.com/CatalogueOfLife/backend/commit/1e0c1f4209599217a2e79c4ca60f038606c5abdb))
- **`GET /dataset/simple`, `GET /dataset/{key}/source/simple`, `GET /dataset/{key}/source/suggest`:** The slim dataset
  representation gains `issued`, `attempt`, `doi`, `url`, `gbifKey` and a derived `hasData`, which is true once an
  import or release has succeeded, so clients no longer need the full dataset for these.
  ([9da7fef](https://github.com/CatalogueOfLife/backend/commit/9da7fefc005f9334ce8c1c30671f226ee835e1c5))
- **`GET /vocab/gazetteer`:** New gazetteer `GI` (Global Islands, USGS/Esri) for named islands larger than 1 km², with
  numeric area ids such as `gi:123`.
  ([307cb81](https://github.com/CatalogueOfLife/backend/commit/307cb81aa00536ad5280519e8df5546e1bc5dd95))

### Changed
- **`GET /dataset/{key}/export` (ColDP, DwC-A metadata):** Source citations in the metadata of exported archives no
  longer repeat the creators of the project they were released in as container authors. Container title, version, issued
  date and publisher stay; for COL extended releases this shrinks the metadata from over 100 MB to a few MB.
  ([4858f54](https://github.com/CatalogueOfLife/backend/commit/4858f5449c30adcfdf95c3420bbcbec8aba5f19a))

### Fixed
- **`GET /dataset/{key}/source`:** The source list of a project no longer contains entries without a `key` when a source
  has no archived metadata. In a release, a source read through a hierarchy sector from another project now names the
  release that was actually read, with its DOI and version.
  ([d9fa33c](https://github.com/CatalogueOfLife/backend/commit/d9fa33cd0cc9689c809e5dcfe4eeabe675755ad5))
- Export requests with `tabFormat=CSV` are no longer answered with an existing TSV export, and the `tabFormat` filter of
  `GET /export` works. A request whose `root` is given as a bare `{"id": ...}` now finds an identical export that is
  already queued or running instead of queueing a duplicate, and `GET /dataset/{key}/export?extended=true` finds the
  existing download of formats without extended content such as `TEXT_TREE`.
  ([0dc61e3](https://github.com/CatalogueOfLife/backend/commit/0dc61e3045a104a1945b518b4024359b57737c44))

## 2026-09-04 · cc7b766
Live since 2026-09-04 13:13 UTC. Diff:
[92b1bd9…cc7b766](https://github.com/CatalogueOfLife/backend/compare/92b1bd9c6c56...cc7b7668bfde).

### Fixed
- **`POST /dataset/{key}/sector/sync`, `GET /dataset/{key}/sector/sync`:** A sync that cannot be queued because the
  names index is offline or the job queue is stopped or full no longer leaves a `FAILED` attempt in the sector's sync
  history, and a sync cancelled while still queued no longer stays listed as running. *(editors)*
  ([c355b7d](https://github.com/CatalogueOfLife/backend/commit/c355b7d779a9c41c102dcc71d647ffb347e706ac),
  [7199794](https://github.com/CatalogueOfLife/backend/commit/719979406c081aa733f9c9138b33959b09366a84))

## 2026-09-01 · 92b1bd9
Live since 2026-09-01 14:48 UTC (4 deploys folded together). Diff:
[3e35743…92b1bd9](https://github.com/CatalogueOfLife/backend/compare/3e35743dd177...92b1bd9c6c56).

### Breaking
- **`POST /dataset/{key}/export`, `POST /dataset/{key}/export/search`:** Both export submissions now answer with the job
  object (`key`, `status`, `priority`, `lane`, ...) like every other job submitting endpoint, instead of a bare job key.
  Clients that read the response as a UUID string must take the `key` property; an export that already exists is
  answered with its existing job.
  ([a6afdff](https://github.com/CatalogueOfLife/backend/commit/a6afdff1fe3eaf16aa92e174b900a51b6cd64c8c))

### Added
- **`GET /vocab/issue`:** New issue `AUTHORSHIP_INDET_MARKER`: the authorship is an indetermination or rank marker such
  as `sp.`, not an author, e.g. scientificName `Berkeleyia` with authorship `sp.`.
  ([6ba019d](https://github.com/CatalogueOfLife/backend/commit/6ba019d72a5664fcd16e2ec4c2329ecb7c74777c),
  [#1510](https://github.com/CatalogueOfLife/backend/issues/1510),
  [data#1568](https://github.com/CatalogueOfLife/data/issues/1568),
  [data#1134](https://github.com/CatalogueOfLife/data/issues/1134))
- **`GET /job`, `GET /job/{key}`:** Jobs carry a new `attempt`: the import, sync or release attempt they produced,
  scoped by the job's own `datasetKey` and `sectorKey`, so a failed import can be followed to
  `/dataset/{key}/import/{attempt}`. Release jobs no longer repeat the attempt inside `params`; an unchanged import has
  none. ([0d61e5c](https://github.com/CatalogueOfLife/backend/commit/0d61e5cf40ba606182b1e0bf37dd4084e0f1c883),
  [checklistbank#1723](https://github.com/CatalogueOfLife/checklistbank/issues/1723))
- **`GET /parser/taxonomicstatus`, `GET /vocab/issue`:** The taxonomic status parser recognises the 18 WoRMS status
  values it lacked (e.g. "superseded combination", "junior objective synonym", "unavailable name", "nomen oblitum"), and
  a parsed value can now carry the `nomStatus` it implies next to `val` and `note`. New issue
  `DERIVED_NOMENCLATURAL_STATUS` flags a nomenclatural status taken from the taxonomic status column.
  ([fba4608](https://github.com/CatalogueOfLife/backend/commit/fba46080fa8f68bfcd400c91bd357e331ebc72fd),
  [c310465](https://github.com/CatalogueOfLife/backend/commit/c310465aeb36043b74a565a78e823bb3016e8bcb),
  [#1571](https://github.com/CatalogueOfLife/backend/issues/1571))

### Fixed
- **`GET /job/{key}`:** A cancelled job is recorded as `CANCELED` even when the cancellation surfaced as a wrapped
  interrupt (cancelled search downloads used to end as `FAILED`). A job killed by a JVM error such as running out of
  memory is recorded as `FAILED` with that error instead of staying `RUNNING` forever.
  ([69012ff](https://github.com/CatalogueOfLife/backend/commit/69012ff51dd824e0e670575e832b0f8db1d99797),
  [8744b7b](https://github.com/CatalogueOfLife/backend/commit/8744b7bca868161df27549d61311bed730db3826))

## 2026-08-31 · 3e35743
Live since 2026-08-31 14:17 UTC. Diff:
[83f4f87…3e35743](https://github.com/CatalogueOfLife/backend/compare/83f4f877c7d0...3e35743dd177).

### Fixed
- **`GET /parser/language`:** Language names of three characters or less are no longer mapped back to a language when
  they clash with an ISO code, so `dan` parses to Danish rather than the language titled "Dan". This also applies to the
  language of imported vernacular names.
  ([68cdac9](https://github.com/CatalogueOfLife/backend/commit/68cdac9c859ab3768b31c3d025a6d401132c20ae),
  [gbif/gbif-web#1982](https://github.com/gbif/gbif-web/issues/1982))
- **`GET /dataset/{key}/taxon/{id}`:** Identifiers ChecklistBank generates for records a source does not identify itself
  (implicit parents and basionyms, denormalised classifications, TextTree files without ids) are reused on re-import, so
  deep links to them and sectors or decisions pinned to them no longer break with every import.
  ([3e35743](https://github.com/CatalogueOfLife/backend/commit/3e35743dd177b6d80f9b8f8088671545c3c75fb8),
  [#1189](https://github.com/CatalogueOfLife/backend/issues/1189))
- **`GET /dataset/{key}/nameusage/search`:** Moving a taxon in a project updates the classification of its whole subtree
  in the search index again, so the `TAXON_ID` filter and the classification of search results reflect the move. Since
  an earlier rewrite the update had silently done nothing. *(editors)*
  ([39fa8de](https://github.com/CatalogueOfLife/backend/commit/39fa8deb73e21e9607c3906ebd96f137769e3915))

## 2026-08-27 · 83f4f87
Live since 2026-08-27 08:02 UTC (2 deploys folded together). Diff:
[336b3ba…83f4f87](https://github.com/CatalogueOfLife/backend/compare/336b3ba242ce...83f4f877c7d0).

### Added
- `GET /nidx/metadata` includes an `id` identifying the live names index, which stays the same across restarts, and
  matcher metadata include the `nidxId` of the names index the matcher was built against.
  ([83f4f87](https://github.com/CatalogueOfLife/backend/commit/83f4f877c7d00b60e789579219732a6fc98a93c7))
- **`GET /job/search`:** New filter `unchanged=true|false` selects or excludes imports that found their source unchanged
  and skipped the import; unset, all jobs are returned as before.
  ([8407a44](https://github.com/CatalogueOfLife/backend/commit/8407a44b3bad7e7a8e6a8d4505026fad91276f32))

### Removed
- **`GET /nidx/pattern`:** The `canonical` and `rank` parameters are removed; they had no effect since the names index
  became canonical only, and requests still sending them keep working.
  ([6cd446f](https://github.com/CatalogueOfLife/backend/commit/6cd446f2fcbf95f7bb81114e9314886f8f95a76b))

### Fixed
- **SimpleName JSON: classifications, `/related`, sector, decision and estimate `subject`/`target`, export request
  `root`:** `label` (the plain text name with authorship, including the extinct dagger) is serialized again on all
  simple name payloads, next to `labelHtml`; it had been missing everywhere except classified names.
  ([9ba6811](https://github.com/CatalogueOfLife/backend/commit/9ba68118899f30a01c3019a32fc480bebee1a0e0),
  [checklistbank#1643](https://github.com/CatalogueOfLife/checklistbank/issues/1643))
- **`GET /dataset/{key}/import`:** Successful imports record their metrics again; imports finished with v1.5.0 showed no
  `nameCount`, no `finished` date and empty counts.
  ([e01b83b](https://github.com/CatalogueOfLife/backend/commit/e01b83bb41f641e5c42d09850da917831a162f7d))
- **`callback` of POST /importer/{key}, /importer uploads and POST /validator:** The import completion callback reports
  the final `status`, `step` and `error` of the import, the same payload as `GET /dataset/{key}/import`; it used to
  announce every import as still waiting. *(editors)*
  ([1ae44f2](https://github.com/CatalogueOfLife/backend/commit/1ae44f246b32591c5816f6fa6274beef5f710b24),
  [#1552](https://github.com/CatalogueOfLife/backend/issues/1552))

## 2026-08-25 · 336b3ba
Live since 2026-08-25 23:37 UTC (2 deploys folded together). Diff:
[c446e37…336b3ba](https://github.com/CatalogueOfLife/backend/compare/c446e37b11b3...336b3ba242ce).

### Breaking
- `GET /job` returns an object with `running` and `queued` job lists plus `queuedCounts` per lane and `queuedTotal`,
  instead of a plain array; `?datasetKey=` narrows lists and counts alike, and jobs blocked on a dataset lock count as
  queued. `GET /job/{key}` and `DELETE /job/{key}` return one generic job shape (`key`, `job`, `lane`, `status`, `step`,
  `priority`, `datasetKey`, `sectorKey`, `createdBy`, `created`, `started`, `finished`, `error`, `params`, `resultMd5`,
  `resultSize`, `resultDeleted`), and finished jobs, including exports and matching jobs, stay retrievable after they
  left the queue. `step` is cleared once a job succeeded; an import that found its source unchanged reports `unchanged`.
  ([a626b49](https://github.com/CatalogueOfLife/backend/commit/a626b49f2881caa08affe6c32a632de158cf178a),
  [671b909](https://github.com/CatalogueOfLife/backend/commit/671b90993a21dde7a401a2730811fd1780e6f11e),
  [f57f6c2](https://github.com/CatalogueOfLife/backend/commit/f57f6c2d8b233ee4347aa5fc08f70c01f08d24e2),
  [80956b5](https://github.com/CatalogueOfLife/backend/commit/80956b57bfde4d9d2554abe5ded1a162d446b0ce),
  [b1efd4b](https://github.com/CatalogueOfLife/backend/commit/b1efd4b8afb8d98784a1291d7283f1afa9ef8acd),
  [73deecf](https://github.com/CatalogueOfLife/backend/commit/73deecfe63bf8833c1dc821cb722014fab44cb04),
  [da0db59](https://github.com/CatalogueOfLife/backend/commit/da0db59f96d50d4a4ccb4a2c97a7c50085835da3))
- Import and sync metrics replace `state` with the job `status` (`waiting`, `blocked`, `running`, `finished`,
  `canceled`, `failed`) plus a free text `step` for the stage of a running job, and gain `jobKey` linking to
  `/job/{key}`. The `state` filter of `GET /dataset/{key}/import` and `GET /dataset/{key}/sector/sync` is now `status`,
  and the dataset field and search filter `lastImportState` only take job status values; fine grained values such as
  `downloading` or `inserting` are gone.
  ([b13838d](https://github.com/CatalogueOfLife/backend/commit/b13838d44bad55badf7446de4e9a69988c02c5ba),
  [ffc25d3](https://github.com/CatalogueOfLife/backend/commit/ffc25d3dac7a6903470f11d476d8ea32e2f8cc73),
  [62a51e7](https://github.com/CatalogueOfLife/backend/commit/62a51e7edde50bfe8e85568b5ed1bb4ce06a1870),
  [9a26926](https://github.com/CatalogueOfLife/backend/commit/9a2692669f1cd0498ee15a86da16bf86fcf03293))
- Both reads are removed. Use `GET /job` for the live queue, `GET /job/search?lane=import` for the import history and
  `GET /dataset/{key}/import` (newest attempt by default) instead of `GET /importer/{key}`; the POST and DELETE methods
  of `/importer` are unchanged.
  ([b03ed40](https://github.com/CatalogueOfLife/backend/commit/b03ed40251781d108ddedd2691a25055f81d023b),
  [47a379f](https://github.com/CatalogueOfLife/backend/commit/47a379f5c34c3618610026dd30e74d763e623477),
  [c1735d2](https://github.com/CatalogueOfLife/backend/commit/c1735d289687f2af9d50a215de80850d6a2823a5))
- **`GET /dataset/{key}/assembly`:** `running` of the assembly state is now a list of sector syncs, as syncs of
  different projects can run in parallel, instead of a single object or null. Running syncs also report their live
  `status` and `step`.
  ([62a51e7](https://github.com/CatalogueOfLife/backend/commit/62a51e7edde50bfe8e85568b5ed1bb4ce06a1870),
  [80956b5](https://github.com/CatalogueOfLife/backend/commit/80956b57bfde4d9d2554abe5ded1a162d446b0ce))
- **`POST /dataset/{key}/taxalign/{key2}`:** Submitting a taxonomic alignment answers with the generic job shape of `GET
  /job/{key}` instead of the full job object; its `params` record both datasets and roots.
  ([73deecf](https://github.com/CatalogueOfLife/backend/commit/73deecfe63bf8833c1dc821cb722014fab44cb04))
- **`DELETE /dataset/{key}/sector/sync/orphans`:** The endpoint to remove sync metrics of deleted sectors is removed and
  answers 404; old sync history is now pruned automatically after a release. *(editors)*
  ([6ece6d2](https://github.com/CatalogueOfLife/backend/commit/6ece6d2c4e4487f47c5e45d28c5178c6ca1fdbe9))

### Added
- `GET /job/search` pages through the persisted history of all background jobs, filtered by `key`, `datasetKey`,
  `sectorKey`, `createdBy`, `status`, `lane`, `priority`, `job` (case insensitive, repeatable), `format` and a
  `createdAfter`/`createdBefore` range that also accepts a bare date. `GET /job/types` lists the job names the `job`
  filter accepts, and the job lanes and priorities are served as the new vocabularies `joblane` and `jobpriority`.
  ([f57f6c2](https://github.com/CatalogueOfLife/backend/commit/f57f6c2d8b233ee4347aa5fc08f70c01f08d24e2),
  [80956b5](https://github.com/CatalogueOfLife/backend/commit/80956b57bfde4d9d2554abe5ded1a162d446b0ce),
  [8c88540](https://github.com/CatalogueOfLife/backend/commit/8c88540434c61f1bc60cdc562ee911eb5ba7cb8d),
  [80645b9](https://github.com/CatalogueOfLife/backend/commit/80645b9dc9e5aeb89a11a0ad2389563e06b59d95),
  [a626b49](https://github.com/CatalogueOfLife/backend/commit/a626b49f2881caa08affe6c32a632de158cf178a))
- **`POST /dataset/{key}/export/search`:** Downloads the complete result of a name usage search as a ColDP archive,
  taking the same search request as the search endpoint as JSON body or query parameters and requiring a login. It
  returns a job key; the archive (`NameUsage.tsv` with prefixed column names, `col:sourceID` and `clb:merged`, plus
  `metadata.yaml` and a `README.md` describing the search) is tracked and downloaded via `/job/{key}`, and an email is
  sent when it is done.
  ([2b7737b](https://github.com/CatalogueOfLife/backend/commit/2b7737b3aa9a96a92cafcdf7d348f55e3c8a083b),
  [492d5bf](https://github.com/CatalogueOfLife/backend/commit/492d5bf1dc8d3bbfbb2b3e05cd69a2010b21ddd9),
  [#1529](https://github.com/CatalogueOfLife/backend/issues/1529))
- **`GET /dataset/{key}/import`:** The import history of a dataset accepts more filters: `status` and `job` can be
  repeated (job names are compared case insensitively), `lane` tells imports (`import`) from releases (`default`), and
  `createdAfter`/`createdBefore` restrict the time range, also as bare dates.
  ([80956b5](https://github.com/CatalogueOfLife/backend/commit/80956b57bfde4d9d2554abe5ded1a162d446b0ce))
- **`POST /dataset/{key}/match/nameusage/job`:** The submitted matching job in the response carries two new fields:
  `lane`, the executor queue it runs in, and `step`, the stage of a running job.
  ([a626b49](https://github.com/CatalogueOfLife/backend/commit/a626b49f2881caa08affe6c32a632de158cf178a),
  [e1499b3](https://github.com/CatalogueOfLife/backend/commit/e1499b3117c3087f0ddd18ae3c081a0d126fdb2e))

### Fixed
- **`GET /dataset/{key}/import`:** For a release whose project import attempt no longer exists the endpoint returns an
  empty list instead of a 500 error.
  ([a7e8d95](https://github.com/CatalogueOfLife/backend/commit/a7e8d956432fe35bd7bb67aa24a34b30354a2e67))
- **`GET /job/types`:** The list of job types now also contains job types such as `MatcherBuildJob` that were missing,
  so they can be used as `job` filter of `GET /job/search`.
  ([913ebbf](https://github.com/CatalogueOfLife/backend/commit/913ebbf1d237ebf90528c126243f40c92a4cb467))
- **`POST /importer/{key}` uploads, `POST /validator`:** CSV and TSV files in which some rows omit trailing empty fields
  are read with the right delimiter again, instead of failing with a misleading error about missing ColDP files.
  *(editors)* ([5648d96](https://github.com/CatalogueOfLife/backend/commit/5648d96a3dad4e8431c905b9570e3748c8211c3d))

## 2026-08-24 · c446e37
Live since 2026-08-24 14:07 UTC (2 deploys folded together). Diff:
[8bfd913…c446e37](https://github.com/CatalogueOfLife/backend/compare/8bfd913c0ab0...c446e37b11b3).

### Added
- **`DELETE /matcher/{key}`:** Deletes the matcher of a dataset, e.g. an on demand matcher built for a private dataset;
  requires write access to that dataset. *(editors)*
  ([08b0ce4](https://github.com/CatalogueOfLife/backend/commit/08b0ce4439747f60ed74173fb51c44a377f91ed6))

### Changed
- **`GET /dataset/{key}/match/nameusage`, `/dataset/{key}/reconcile`:** Matching against a large dataset that has no
  prebuilt matcher yet, e.g. a private one, answers 503 and schedules the build instead of matching slowly against the
  database; retry once it is built. Such on demand matchers are kept while they are used within 30 days.
  ([08b0ce4](https://github.com/CatalogueOfLife/backend/commit/08b0ce4439747f60ed74173fb51c44a377f91ed6))

### Fixed
- **`callback` of POST /importer/{key}, /importer uploads and POST /validator:** The completion callback is now also
  sent for cancelled imports, including imports cancelled while still queued; an import that failed before it got an
  attempt no longer posts an empty body. *(editors)*
  ([8bf2f7e](https://github.com/CatalogueOfLife/backend/commit/8bf2f7e83b1788bd6876e01b38f8a58f50ae53e0),
  [22062d6](https://github.com/CatalogueOfLife/backend/commit/22062d641852c8564f4590f35fbd04843e677af4),
  [#1552](https://github.com/CatalogueOfLife/backend/issues/1552))

## 2026-08-20 · 8bfd913
Live since 2026-08-20 19:37 UTC (3 deploys folded together). Diff:
[04e76cf…8bfd913](https://github.com/CatalogueOfLife/backend/compare/04e76cfb2e8c...8bfd913c0ab0).

### Breaking
- **names index ids (`namesIndexId`), Name and import metrics JSON:** The names index now holds exactly one entry per
  canonical name, without rank or authorship, and was rebuilt from scratch: every `namesIndexId` changed and ids cached
  by clients are invalid. The `namesIndexType` field of names and the `namesByMatchTypeCount` map of dataset and sector
  import metrics are gone (`nameMatchesCount` and `nameMatchesMissingCount` remain). Names of type `other` and
  `identifier` are now indexed too, only placeholders get no names index id.
  ([c76659d](https://github.com/CatalogueOfLife/backend/commit/c76659db9e9971b98c6f2f9e71bb9cc97c4b6fe3),
  [10078cc](https://github.com/CatalogueOfLife/backend/commit/10078cc9e4e4ffb01ed460256bbabfd0ffa8d6f0),
  [57bdfe4](https://github.com/CatalogueOfLife/backend/commit/57bdfe4d21eb613aa089cc3c63b83afa34e2eeca),
  [0b6caf5](https://github.com/CatalogueOfLife/backend/commit/0b6caf5affd56758c38b06a6052dae7d26d452ef),
  [12f9164](https://github.com/CatalogueOfLife/backend/commit/12f91642e08b30428ac0de96fe298590bae56586),
  [404dcfe](https://github.com/CatalogueOfLife/backend/commit/404dcfe0b990bcbb25846d5d04c6848921f0d18a),
  [4b1da8e](https://github.com/CatalogueOfLife/backend/commit/4b1da8e5b0c41842e1f91f9583fc40bb352ca09f),
  [bc1ef78](https://github.com/CatalogueOfLife/backend/commit/bc1ef785f5739a066742676eb11d21fc9f13d3cc),
  [d376b09](https://github.com/CatalogueOfLife/backend/commit/d376b09a2d48edc468e0b9fbcb1da07825a33fcc),
  [2a715ae](https://github.com/CatalogueOfLife/backend/commit/2a715ae884702515f3201e12772bec134ac04158),
  [73151e6](https://github.com/CatalogueOfLife/backend/commit/73151e6efe39f610d786c4689cc40e641d6aca9e),
  [6ca6f29](https://github.com/CatalogueOfLife/backend/commit/6ca6f299baff9871a610258f63536051fefb1916))
- `GET /nidx/{key}` returns `nidx`, `scientificName` and `labels`, a list of the distinct name labels matched to the
  entry with their `count`, instead of a full name with rank and authorship; `GET /nidx/pattern` returns entries with
  only `key`, `scientificName` and `normalized`. The hidden `GET /nidx/match` returns `{nidx, matched}` instead of
  `name`, `type` and `alternatives`, and `GET /nidx/metadata` drops `kryoFree` and `kryoPeak`. `GET /nidx/{key}/group`
  and `DELETE /nidx/{key}` are removed.
  ([4f01745](https://github.com/CatalogueOfLife/backend/commit/4f0174511e9d72100072a4cd9927a7bf4283f82e),
  [aac2814](https://github.com/CatalogueOfLife/backend/commit/aac281408b420cae7121b5baa64fd461e2b7454c),
  [404dcfe](https://github.com/CatalogueOfLife/backend/commit/404dcfe0b990bcbb25846d5d04c6848921f0d18a),
  [4b1da8e](https://github.com/CatalogueOfLife/backend/commit/4b1da8e5b0c41842e1f91f9583fc40bb352ca09f),
  [12f9164](https://github.com/CatalogueOfLife/backend/commit/12f91642e08b30428ac0de96fe298590bae56586))
- **GET /vocab/nametype, name `type`, `nameType` search filter and facet, sector `nameTypes`, export `type` columns:**
  The name type vocabulary is now `scientific`, `formula`, `informal`, `placeholder`, `identifier` and `other`:
  `hybrid_formula` became `formula`, `otu` became `identifier` (BOLD BINs, UNITE SH codes), and `virus` and `no_name`
  were merged into `other`. Virus names keep the nomenclatural code `virus` (ICTV style names now parse as
  `scientific`). Clients filtering, faceting or storing name types must switch to the new values; the old ones are
  rejected. ([1547ea0](https://github.com/CatalogueOfLife/backend/commit/1547ea01143ee5e16ebb1794743dd6af3976e6b0),
  [181fd55](https://github.com/CatalogueOfLife/backend/commit/181fd55f622e6dc2f8933337bd7d7ef7a7cd0476),
  [6ca6f29](https://github.com/CatalogueOfLife/backend/commit/6ca6f299baff9871a610258f63536051fefb1916),
  [c6dd4ce](https://github.com/CatalogueOfLife/backend/commit/c6dd4ce482fec2b93904d20d93c4901823f70aae),
  [73151e6](https://github.com/CatalogueOfLife/backend/commit/73151e6efe39f610d786c4689cc40e641d6aca9e),
  [a120626](https://github.com/CatalogueOfLife/backend/commit/a12062662f2303c466b10c5520cb60e85341d5a3),
  [ab14b42](https://github.com/CatalogueOfLife/backend/commit/ab14b42a873498b565f9ed670be09943bb583860))
- **Name JSON field `notho`:** `notho` of a name is now an array of name parts (e.g. `["specific"]`) instead of a single
  value, as a name can be a hybrid in more than one part, and is omitted when empty. Clients reading or writing names
  must handle the array.
  ([1547ea0](https://github.com/CatalogueOfLife/backend/commit/1547ea01143ee5e16ebb1794743dd6af3976e6b0),
  [a4b8345](https://github.com/CatalogueOfLife/backend/commit/a4b834546210e13c7f596981405226253a02020a),
  [3b72fd8](https://github.com/CatalogueOfLife/backend/commit/3b72fd8a7ae9ae0e046ed0374f6af5a124243425),
  [181fd55](https://github.com/CatalogueOfLife/backend/commit/181fd55f622e6dc2f8933337bd7d7ef7a7cd0476),
  [32e7139](https://github.com/CatalogueOfLife/backend/commit/32e7139f6e39579055afec08fe2312795124c8f5))
- **GET /vocab/rank, `rank` parameters and fields:** The rank `division` is replaced by `division_zoology` (between
  class and order) and `division_botany` (between genus and section). Requests passing `rank=division` must use one of
  the two new values.
  ([53f700b](https://github.com/CatalogueOfLife/backend/commit/53f700b582773b36bc33844346e6bf69220b5ef1),
  [43f1b9f](https://github.com/CatalogueOfLife/backend/commit/43f1b9f4560a5128d22430de7de01c2cd61d90e8))
- **GET /vocab/ignorereason, `ignoredByReasonCount` of sector import metrics:** Ignore reasons follow the new name
  types: `name_hybrid_formula` became `name_formula`, `name_otu` became `name_identifier` and `name_no_name` became
  `name_other`; `name_virus` remains but is no longer used. The new reason `name_filter` counts names skipped by a
  sector name filter.
  ([6e395ae](https://github.com/CatalogueOfLife/backend/commit/6e395aea78c74082a18ca7f08ccede19b4f1eab9),
  [285a494](https://github.com/CatalogueOfLife/backend/commit/285a494c1cbf0cd4c0bf48a2b62494e41d0d4dce),
  [6ca6f29](https://github.com/CatalogueOfLife/backend/commit/6ca6f299baff9871a610258f63536051fefb1916),
  [1547ea0](https://github.com/CatalogueOfLife/backend/commit/1547ea01143ee5e16ebb1794743dd6af3976e6b0),
  [3c254b9](https://github.com/CatalogueOfLife/backend/commit/3c254b9d8b2896f073c38615dc4682215554f77b),
  [3213127](https://github.com/CatalogueOfLife/backend/commit/32131278d849fb562c7bdc48f30948712920825d))
- The name parser configuration endpoints are removed, as the parser no longer accepts curated per name overrides.
  Requests to `/parser/name/config` now answer 404.
  ([bc98db3](https://github.com/CatalogueOfLife/backend/commit/bc98db3f0d989e82ac8508331ad00e85d66b5017),
  [f3a4ff6](https://github.com/CatalogueOfLife/backend/commit/f3a4ff6257a40c1d99a00c77a88b8ebf262567f3))
- **POST /dataset/{key}/export, GET /dataset/{key}/export with `format=ACEF`:** ACEF exports are no longer produced:
  requesting `format=ACEF` answers 400. Use ColDP or DwC-A instead; ACEF remains supported for imports.
  ([b6046e9](https://github.com/CatalogueOfLife/backend/commit/b6046e9c741fa01d4e6853c183f55666edf8905f))

### Added
- **`GET /vocab/issue`:** New name issues `authorship_uncertain` (authorship marked as uncertain, e.g. a trailing
  question mark or alternative authors) and `superfluous_authorship` (an extra genus or species authorship that was not
  kept). ([53f700b](https://github.com/CatalogueOfLife/backend/commit/53f700b582773b36bc33844346e6bf69220b5ef1))
- **POST|PUT /dataset/{key}/sector, Sector field `nameFilter`:** Sectors accept an optional `nameFilter` regular
  expression; when set, only usages whose scientific name fully matches it are synced, which allows e.g. syncing just
  BOLD or UNITE identifier names. Skipped names are counted under the ignore reason `name_filter`. *(editors)*
  ([3c254b9](https://github.com/CatalogueOfLife/backend/commit/3c254b9d8b2896f073c38615dc4682215554f77b))

### Changed
- **`GET /dataset/{key}/match/nameusage`, `POST /dataset/{key}/match/nameusage/job`, `/dataset/{key}/reconcile`,
  `/reconcile`:** Usage matching finds candidates by canonical name only and tells apart homonyms sharing that canonical
  name by comparing authorship and rank; a query whose authorship is a bare year keeps only candidates published within
  one year of it. Whether a match is `exact` or `variant` is decided by comparing the normalised full labels of query
  and matched usage, so results for authored names and homonyms can differ from earlier versions.
  ([7b83751](https://github.com/CatalogueOfLife/backend/commit/7b8375172452bd9880d68df529b4fb667996a6b6),
  [ea0c2c6](https://github.com/CatalogueOfLife/backend/commit/ea0c2c67ad5bfb86fc39245e30a87c5163b5d91d),
  [634928e](https://github.com/CatalogueOfLife/backend/commit/634928e15a5c0452e0b27ff2cee55679fc8540e9),
  [10078cc](https://github.com/CatalogueOfLife/backend/commit/10078cc9e4e4ffb01ed460256bbabfd0ffa8d6f0),
  [c21e169](https://github.com/CatalogueOfLife/backend/commit/c21e169daaa0fbb4057c7955115936e2cafe9332))
- **`GET /dataset/{key}/nameusage/{id}/related`, `GET /nidx/{key}/usages`:** Related usages are now every usage sharing
  the same canonical name, i.e. all authorship variants of it, not only usages of the same authored name or of its bare
  canonical form.
  ([30f02a1](https://github.com/CatalogueOfLife/backend/commit/30f02a1730d896a19a63fc6e0a2371577e675498))
- **ColDP and DwC-A extended exports, column `col:notho`:** The `notho` column of extended ColDP and DwC-A exports now
  holds the hybrid name parts as a comma separated list of upper case values (e.g. `SPECIFIC`) instead of a single lower
  case value. ([1547ea0](https://github.com/CatalogueOfLife/backend/commit/1547ea01143ee5e16ebb1794743dd6af3976e6b0))
- **`GET|POST /parser/name`, `/parser/name/reconcile`:** Name parsing now uses GBIF name-parser 5 with its Rust
  implementation, which changes many parse results. Sensu and auct. citations are moved from the authorship into
  `namePhrase`, informal names like `Genus species 1` keep the rank species, `sic` and `corrig.` in a separate
  authorship set the original spelling flag, and parsed names can carry the new field `imprintYear`.
  ([1547ea0](https://github.com/CatalogueOfLife/backend/commit/1547ea01143ee5e16ebb1794743dd6af3976e6b0),
  [c6dd4ce](https://github.com/CatalogueOfLife/backend/commit/c6dd4ce482fec2b93904d20d93c4901823f70aae),
  [53f700b](https://github.com/CatalogueOfLife/backend/commit/53f700b582773b36bc33844346e6bf69220b5ef1),
  [d846989](https://github.com/CatalogueOfLife/backend/commit/d846989fdb28f37fb11a6067f9a159459526a823),
  [785a85a](https://github.com/CatalogueOfLife/backend/commit/785a85a1d396f65bee10005793a069c8e8fd3162),
  [736e596](https://github.com/CatalogueOfLife/backend/commit/736e596d3cb33adc324d91acea2e8a4dba4f084e),
  [3795000](https://github.com/CatalogueOfLife/backend/commit/3795000c7b4c1a63772fad875d644a231c26926a),
  [9a58939](https://github.com/CatalogueOfLife/backend/commit/9a58939c9f9bee8db6ad43b849918f7e8fc1f1df),
  [ea640f8](https://github.com/CatalogueOfLife/backend/commit/ea640f80c06496f8a216474a347665ac4fdf4957),
  [ab14b42](https://github.com/CatalogueOfLife/backend/commit/ab14b42a873498b565f9ed670be09943bb583860))
- **name `label`, `labelHtml`, `scientificName` and `authorship` rendering, text tree exports:** Name labels and
  authorships are rendered by the name parser's formatter: botanical authorships keep their year, author initials get a
  dot, and infraspecific rank markers such as `subsp.` are shown unless the name is explicitly zoological (previously
  hidden when the code was unknown). An informal name already spelling out `species N` no longer gets a second `sp.`.
  ([53f700b](https://github.com/CatalogueOfLife/backend/commit/53f700b582773b36bc33844346e6bf69220b5ef1),
  [d36f27f](https://github.com/CatalogueOfLife/backend/commit/d36f27fd3b650b4b9b29d8b78b95583218d742d5),
  [3795000](https://github.com/CatalogueOfLife/backend/commit/3795000c7b4c1a63772fad875d644a231c26926a),
  [0e9f72a](https://github.com/CatalogueOfLife/backend/commit/0e9f72accea5eb3f98f63148cf34e6f272551310))

### Fixed
- **`GET /nidx/{key}`:** The response includes `normalizedName`, the normalised key the names index groups names by.
  ([65f9be7](https://github.com/CatalogueOfLife/backend/commit/65f9be756384c92cc79ab805114fab6c598ac20b),
  [3d15e27](https://github.com/CatalogueOfLife/backend/commit/3d15e27561d15d6ffdfc9b1b1952e319f1140fe2))
- **`POST /dataset/{key}/sector`:** Creating a merge sector without a subject no longer answers 400 just because another
  merge sector from the same source dataset has a subject; only other subject-less merge sectors block it. *(editors)*
  ([ae6d650](https://github.com/CatalogueOfLife/backend/commit/ae6d6508cb310316c256fbdb16237e433d139a10),
  [#1560](https://github.com/CatalogueOfLife/backend/issues/1560))

## 2026-08-13 · 04e76cf (approximate)
Live since 2026-08-13 07:13 UTC (commit inferred from the deploy time). Diff:
[c902380…04e76cf](https://github.com/CatalogueOfLife/backend/compare/c902380fac27...04e76cfb2e8c).

### Breaking
- **`GET /dataset/{key}/diff`, `GET /dataset/{key}/diff/{key2}`, `GET /dataset/{key}/sector/{id}/diff`:** The names diff
  endpoints answer with JSON instead of a `text/plain` unified diff: `label1` and `label2` name the two sides, `removed`
  and `added` list names found on one side only, and `changed` pairs a `before` and `after` name with a `similarity` and
  character level `chunks` (`op` of `EQUAL`, `DELETE` or `INSERT`, plus `text`), next to `removedCount`, `addedCount`,
  `changedCount`, `identical` and `truncated`. A removed and an added name are paired as changed when their canonical
  names without authorship differ by at most one edit, so added or corrected authorships show up as changes rather than
  as a removal plus an addition. Each list is capped (10,000 entries by default), in which case `truncated` is `true`;
  clients parsing the unified diff must switch to the JSON.
  ([374387a](https://github.com/CatalogueOfLife/backend/commit/374387aaba04ebf4968e1e4a651cee103d1101cc),
  [bf9308b](https://github.com/CatalogueOfLife/backend/commit/bf9308beb6e83796ba0fea40b54872527682c41d),
  [feaddf8](https://github.com/CatalogueOfLife/backend/commit/feaddf8486bbbdb94cc7ba0b0f372f8711c64cb4),
  [9b877dc](https://github.com/CatalogueOfLife/backend/commit/9b877dc22636fd1e392160b2163451240b07739b),
  [ffed262](https://github.com/CatalogueOfLife/backend/commit/ffed26222b0ab72c36689eadad020ec078277d2c),
  [6948fba](https://github.com/CatalogueOfLife/backend/commit/6948fba4093bb4280285bb709177ea1a50eeebe7),
  [e8a96f1](https://github.com/CatalogueOfLife/backend/commit/e8a96f155ef5d4e85e459b8267a15601f7bb99a4),
  [49312c3](https://github.com/CatalogueOfLife/backend/commit/49312c31f280c5ec12eac11d9322bf6d86b11c24),
  [bce09f7](https://github.com/CatalogueOfLife/backend/commit/bce09f73671188c5cef5cd27206339c974c74968),
  [1499d85](https://github.com/CatalogueOfLife/backend/commit/1499d85782d9327934ee32f3f5a1bf3ff5e3070a),
  [510a98c](https://github.com/CatalogueOfLife/backend/commit/510a98cdb844aa0fed49bfda6a4fa7ef3bbf3f37))
- The hidden and deprecated `GET /dataset/{key}/nameusage/{id}/info` is removed. Use `GET
  /dataset/{key}/taxon/{id}/info`, which returns the same usage info for taxa and synonyms.
  ([d67fa45](https://github.com/CatalogueOfLife/backend/commit/d67fa4578abe8039b2bb32ef62cb9902e8ec3fe3))

### Added
- **`GET /dataset/{key}/nameusage/{id}/match`:** New endpoint returning the names index match stored for the name of a
  usage: the matched names index entry as `name` and the match `type`.
  ([0cc1680](https://github.com/CatalogueOfLife/backend/commit/0cc16806ee0da25281c43aebdfadc812df07af2f))
- **`POST /validator`, `POST /importer/{key}`, `POST /importer/{key}/reimport`, `POST /importer`:** The validator and
  importer endpoints accept an optional `callback` URL (query parameter, or a `callback` field of the JSON import
  request), which receives one POST of the final import JSON, the body of `GET /dataset/{key}/import`, when the import
  succeeds or fails, so clients no longer need to poll. Import request responses include `callback`, and a validator
  upload that fails no longer leaves an orphaned temporary dataset behind. *(editors)*
  ([1aeee98](https://github.com/CatalogueOfLife/backend/commit/1aeee983d61195e66dd7cab3be61bb5a28e975bb),
  [#1552](https://github.com/CatalogueOfLife/backend/issues/1552))

### Changed
- **`GET /dataset/{key}/import/{attempt}/names`, `GET /dataset/{key}/sector/{id}/sync/{attempt}/names`:** The stored
  name lists of import and sync attempts are sorted in byte order (C collation) rather than by the database locale.
  ([80e5368](https://github.com/CatalogueOfLife/backend/commit/80e53688424c0c1f017742c3e6e9658248c8aeba))

### Fixed
- **`GET /vocab/speciesinteractiontype`:** `HAS_KLEPTOPARASITE` maps to its own OBO relation
  `http://purl.obolibrary.org/obo/RO_0008504` instead of the one of `KLEPTOPARASITE_OF`.
  ([a2da591](https://github.com/CatalogueOfLife/backend/commit/a2da591a3b46b9222151fa5092bbdc7eb7a889a1))
- `GET /nameusage?nidx=` no longer returns usages from projects, deleted or temporary datasets, and its `total` counts
  the same set. The `total` of `GET /dataset/{key}/nameusage?nidx=` now counts the usages of that dataset only; it used
  to include usages of other datasets matching the exact names index id.
  ([13fc092](https://github.com/CatalogueOfLife/backend/commit/13fc09232edc4c89402d3fa2f4ec002af96ffb3a),
  [checklistbank#1709](https://github.com/CatalogueOfLife/checklistbank/issues/1709))
- For an id that existed in an earlier release but not in the requested one, `GET /dataset/{key}/taxon/{id}/info`
  answers 404 with the archived `usage` in the body, like `GET /dataset/{key}/taxon/{id}`, instead of a bare 404.
  ([946c3f1](https://github.com/CatalogueOfLife/backend/commit/946c3f19e87119315865bc808039e6f930520e9f),
  [data#1644](https://github.com/CatalogueOfLife/data/issues/1644))
- **Extended ColDP and DwC-A exports (extended=true):** Extended ColDP exports of datasets with media and extended DwC-A
  exports of datasets with taxon properties no longer abort. ColDP media carry their MIME type in `type`, and DwC-A
  archives now include media as a GBIF Simple Multimedia extension and declare the MeasurementOrFact file in `meta.xml`.
  ([7db2a14](https://github.com/CatalogueOfLife/backend/commit/7db2a14716717b21429a46650c05ed34ec82e08c),
  [checklistbank#1711](https://github.com/CatalogueOfLife/checklistbank/issues/1711))
- **`POST /validator`:** The user who uploads an archive to the validator can read the resulting temporary dataset right
  away; it used to answer 403 until the user's cached permissions expired. *(editors)*
  ([ffb894c](https://github.com/CatalogueOfLife/backend/commit/ffb894c575576700bb8309d621cdba532a54004e))

## 2026-07-10 · c902380 (approximate)
Live since 2026-07-10 02:54 UTC (2 deploys folded together, commit inferred from the deploy time). Diff:
[f8bf886…c902380](https://github.com/CatalogueOfLife/backend/compare/f8bf886369c3...c902380fac27).

### Added
- **`GET /nidx/{key}/usages`:** New paged endpoint listing the usages in all datasets whose name matches the names index
  id `key`, directly or through its canonical name; projects, deleted and temporary datasets are left out. Each result
  has the usage with its `datasetKey`, `datasetTitle` and `datasetAlias`, the `classification`, the `accepted` name of a
  synonym and the inferred taxonomic `group`.
  ([d553333](https://github.com/CatalogueOfLife/backend/commit/d553333ca046e68a8578538a4f010f941703de2a),
  [6f9d810](https://github.com/CatalogueOfLife/backend/commit/6f9d8100aeb6cf163282290f1fc12cb1c82d39e6),
  [6a7aa8d](https://github.com/CatalogueOfLife/backend/commit/6a7aa8d6880053145e587b1f704d1f603817a8c1),
  [c902380](https://github.com/CatalogueOfLife/backend/commit/c902380fac2766947f39bca83a11786490b632c9))

### Changed
- **`GET /vocab/taxgroup`:** Every taxonomic group has a description now, mostly naming example taxa, and the
  descriptions of `Bacteria` and `OtherFungi` were extended.
  ([cadbfd4](https://github.com/CatalogueOfLife/backend/commit/cadbfd47d203a0256d652f3d141c03db2552d2a6))
- **`POST /dataset/{key}/sector/{id}/sync`, `POST /dataset/{key}/sector/sync`:** In projects that block merge syncs,
  syncing a single merge sector answers 400, while bulk syncs skip merge sectors instead of recording them as failed
  sync attempts. *(editors)*
  ([9ea0a76](https://github.com/CatalogueOfLife/backend/commit/9ea0a76bcb0d3be4602c89b024535bef27fb8b26))

## 2026-07-02 · f8bf886 (approximate)
Live since 2026-07-02 11:48 UTC (2 deploys folded together, commit inferred from the deploy time). Diff:
[1bc7273…f8bf886](https://github.com/CatalogueOfLife/backend/compare/1bc727303ab8...f8bf886369c3).

### Added
- Dataset search and `GET /dataset/keys` accept a `publisher` parameter that filters by the publisher organisation (or
  family name for a person), matched exactly but case insensitively.
  ([ca9aaf3](https://github.com/CatalogueOfLife/backend/commit/ca9aaf33aec201000207f5ef076a681e60fc38e7))
- **`GET /dataset/publishers`:** New suggest endpoint for the publishers of existing datasets. It returns the publisher
  organisation (or family name for a person) as `key` with the number of datasets as `count`, most frequent first,
  filtered by `q` (case and accent insensitive substring) and limited by `limit` (default 25); private datasets only
  count for users allowed to see them.
  ([8dac0b5](https://github.com/CatalogueOfLife/backend/commit/8dac0b58cced45b61616db9c78f5e52f7d2bd651))
- **`GET /vocab/issue`:** New issue `RELATION_SYNONYM` (warning) flags taxon concept relations and species interactions
  that referenced a synonym; on import they are relinked to the accepted taxon, or dropped if there is none.
  ([f38b5ba](https://github.com/CatalogueOfLife/backend/commit/f38b5ba1fd3aa5d809ac83cacb9baf21357559b2),
  [f8bf886](https://github.com/CatalogueOfLife/backend/commit/f8bf886369c35a791726d2d47a0c39ffc179d3d2))

### Fixed
- **`GET /dataset/{key}/taxon/{id}/info`:** The taxon info no longer fails with a 500 for taxa whose taxon concept
  relations or species interactions point to a synonym.
  ([f38b5ba](https://github.com/CatalogueOfLife/backend/commit/f38b5ba1fd3aa5d809ac83cacb9baf21357559b2))

## 2026-06-30 · 1bc7273 (approximate)
Live since 2026-06-30 13:38 UTC (commit inferred from the deploy time). Diff:
[e62ca47…1bc7273](https://github.com/CatalogueOfLife/backend/compare/e62ca47f13ac...1bc727303ab8).

### Breaking
- The undocumented matcher endpoints changed: `GET /matcher` returns only `pgMatcherThreshold` instead of listing all
  matchers, and building a matcher with `POST /matcher/{key}` now requires the admin role, as matchers are maintained
  automatically. `GET /matcher/{key}` adds `nidxCreated`, the names index build time the matcher was built against.
  *(editors)* ([967e94c](https://github.com/CatalogueOfLife/backend/commit/967e94c0a210d3875b40befc90a80d4709468804),
  [b728c00](https://github.com/CatalogueOfLife/backend/commit/b728c00d2e06fb54a85c7f9103ba858fd6a616e1),
  [3b6e6c0](https://github.com/CatalogueOfLife/backend/commit/3b6e6c011216877e297787d6d086ae36832c250d),
  [6aeaccb](https://github.com/CatalogueOfLife/backend/commit/6aeaccbec68d63f539dc7419eb0652d5156663d0),
  [69620e3](https://github.com/CatalogueOfLife/backend/commit/69620e3b994c7307e9129f9b9e03bea697920ae9))

### Added
- **`POST /dataset/{key}/source/{id}/feedback`:** New endpoint to send feedback about an entire source dataset of a
  project or release, taking the same body as the taxon feedback endpoint. It opens an issue in the CatalogueOfLife/data
  GitHub repository and returns the issue URL; anonymous submissions are allowed.
  ([1bc7273](https://github.com/CatalogueOfLife/backend/commit/1bc727303ab82dc152d457413737d69464977e4d))

### Changed
- **`GET|POST /dataset/{key}/match/nameusage`, `POST /dataset/{key}/match/nameusage/job`, `/dataset/{key}/reconcile`:**
  Matching against a dataset answers `503 Service Unavailable` (retry shortly) while the dataset's persistent matcher is
  being built for the first time, instead of blocking the request. Matchers of published datasets are built and rebuilt
  automatically after imports and releases, and a rebuild keeps serving from the previous matcher.
  ([ab1096e](https://github.com/CatalogueOfLife/backend/commit/ab1096e860b6b10d605142ad2ac8528c091a8fdd),
  [3c71057](https://github.com/CatalogueOfLife/backend/commit/3c71057de3896adad8dc80b20c331e0ff0670af5),
  [1d949d7](https://github.com/CatalogueOfLife/backend/commit/1d949d7b343ae317a218e62ec8b813f4e04db8ad))

### Fixed
- **identifier fields of name usages:** Identifiers whose scope contains digits or hyphens, such as `african-plant:5192`
  or `tela-botanica:50284`, are read as that scope instead of as a local identifier `local:african-plant:5192`. Data
  imported before needs a reimport to change.
  ([4f9b80b](https://github.com/CatalogueOfLife/backend/commit/4f9b80b4154945d6935928e976c4e973cadb0271))

## 2026-06-25 · e62ca47 (approximate)
Live since 2026-06-25 15:44 UTC (3 deploys folded together, commit inferred from the deploy time). Diff:
[d3c2c0d…e62ca47](https://github.com/CatalogueOfLife/backend/compare/d3c2c0d171eb...e62ca47f13ac).

### Added
- The parsers are also offered as OpenRefine reconciliation services with manifest, reconciliation, data extension and
  entity suggest: `/parser/{type}/reconcile` for every controlled vocabulary parser, plus dedicated services for
  scientific names (with code and rank hints), geological time, taxonomic groups and areas. Unparsable names reconcile
  to an empty result.
  ([bbbb949](https://github.com/CatalogueOfLife/backend/commit/bbbb94951e187bd5f01cfe6b4a0319eb1304cc9b),
  [ffeef52](https://github.com/CatalogueOfLife/backend/commit/ffeef52a8ad37289ec4f8b319a1c4fdb29a9318d),
  [5fcad1e](https://github.com/CatalogueOfLife/backend/commit/5fcad1e0293392d7bcd7bb525344115075dd91ff),
  [e210810](https://github.com/CatalogueOfLife/backend/commit/e2108101709be9d7d4d57f5e95e9acc11b05e672),
  [a666d5e](https://github.com/CatalogueOfLife/backend/commit/a666d5eebc83a31d6d956f5ee4d43f670d50c143),
  [aa53969](https://github.com/CatalogueOfLife/backend/commit/aa53969025afedfd46ecd8964584298f3f1e5189),
  [8bdcf6a](https://github.com/CatalogueOfLife/backend/commit/8bdcf6acd80ce78ea3b42a5f733639a8b31b3c1f),
  [a43e4c0](https://github.com/CatalogueOfLife/backend/commit/a43e4c0e9c2f3e04ff57e51c789887cad0ac7d2c),
  [66dbe06](https://github.com/CatalogueOfLife/backend/commit/66dbe060e9a2ffbb0b45a912bc9215ca14be841e),
  [a94c0a9](https://github.com/CatalogueOfLife/backend/commit/a94c0a9d4ce0ee93fc661c6ce83f2a65719a4bd2))
- A new `area` parser is available at `/parser/area` and listed by `GET /parser`, which now returns the parser names
  sorted. Parser types are matched case insensitively.
  ([f327b95](https://github.com/CatalogueOfLife/backend/commit/f327b9505e4899def25be198f2bdf8a50df32193),
  [f582d8f](https://github.com/CatalogueOfLife/backend/commit/f582d8ff8c282c168cdc43188845cf4a87b6179d),
  [74ba5cb](https://github.com/CatalogueOfLife/backend/commit/74ba5cb4b6790084afa84076d5a07eafacecdd39))
- **`GET /vocab/identifier-scope`:** The identifier scope registry grows to 442 scopes, harvested from the Wikidata
  external identifier properties, with cleaned up titles. Scopes have a new `wikidataProperty` field with the Wikidata
  property they correspond to, e.g. `P846`.
  ([40b0a91](https://github.com/CatalogueOfLife/backend/commit/40b0a911d906d191014c9d7fa0310e0649a62dd1),
  [cc3bf43](https://github.com/CatalogueOfLife/backend/commit/cc3bf4307f5a234317269436aa767c189fdd1ff4),
  [9a22fa0](https://github.com/CatalogueOfLife/backend/commit/9a22fa0ca0d52658c5d4f5506792781102eb12d7))

### Changed
- **`GET|POST /dataset/{key}/match/nameusage`, `POST /dataset/{key}/match/nameusage/job`, `/reconcile`:** When a name
  cannot be matched, name matching falls back to the lowest unambiguous higher taxon, taken from the supplied
  classification or from the genus or species of the name itself, and returns it with match type `HIGHERRANK`. Such
  names previously came back without a match.
  ([a8dea85](https://github.com/CatalogueOfLife/backend/commit/a8dea85ff3bf933061599daebd3bfeceed7f85fe))

### Fixed
- **Extended ColDP export (extended=true):** The `alternativeID` and `nameAlternativeID` columns of the NameUsage file
  in extended ColDP exports are filled with the usage and name identifiers instead of being left empty.
  ([7c8fce1](https://github.com/CatalogueOfLife/backend/commit/7c8fce16e2be2781f957b446b8362205ebb7c028),
  [checklistbank#1698](https://github.com/CatalogueOfLife/checklistbank/issues/1698))

## 2026-06-23 · d3c2c0d (approximate)
Live since 2026-06-23 13:49 UTC (2 deploys folded together, commit inferred from the deploy time). Diff:
[2413c68…d3c2c0d](https://github.com/CatalogueOfLife/backend/compare/2413c687ed86...d3c2c0d171eb).

### Breaking
- **`GET /nameusage/search`:** A search without `q`, without any filter and without `sortBy` returns results in index
  order instead of taxonomic order, which makes the first page fast. Pass `sortBy=TAXONOMIC` explicitly to keep the
  previous order.
  ([42d8e1e](https://github.com/CatalogueOfLife/backend/commit/42d8e1e78635304a8bd817f2aef5672fccc520f4))
- `POST /nidx/export`, which exported the names index matches of a set of datasets as a background job, is removed
  without replacement. *(editors)*
  ([372c547](https://github.com/CatalogueOfLife/backend/commit/372c54741207399925331f2d35515f72fb961824),
  [2cd4468](https://github.com/CatalogueOfLife/backend/commit/2cd44680272025589014cde68b6b4879c2881e61))

### Added
- **`GET /nameusage/property`, `GET /nameusage/distribution`, `GET /nameusage/media`, `GET /nameusage/vernacular`:** New
  endpoints, not listed in the OpenAPI documentation, that list the taxon properties, distributions, media or vernacular
  names of all usages across datasets whose name matches the names index id given as the required `nidx` parameter
  (paged with `offset` and `limit`). Each item is the extension record plus the `taxonID` it belongs to; media items
  include thumbnail URLs.
  ([2cd4468](https://github.com/CatalogueOfLife/backend/commit/2cd44680272025589014cde68b6b4879c2881e61),
  [9cbe628](https://github.com/CatalogueOfLife/backend/commit/9cbe628ddd067c3df9a50017a8c4d8a8ef61d0e7),
  [5d4c69d](https://github.com/CatalogueOfLife/backend/commit/5d4c69d85d7c28b81eae6fa7344e4d57f91e7ad4))
- New OpenRefine reconciliation service (Reconciliation Service API 0.2) over the name matcher:
  `/dataset/{key}/reconcile` reconciles against any dataset or release (keys like `3LXR` work), `/reconcile` against the
  latest COL extended release. It offers the service manifest (`GET`), batch reconciliation (`queries` by GET, form or
  JSON POST), data extension with taxon properties and classification columns (`POST extend`, `GET extend/propose`) and
  `suggest/entity` and `suggest/property`; see `docs/OPENREFINE.md`.
  ([fed8df4](https://github.com/CatalogueOfLife/backend/commit/fed8df411d75b30d2c3e6bc608dcddcc390edda5),
  [7d28a1d](https://github.com/CatalogueOfLife/backend/commit/7d28a1d4599d50da29245633722dbb244a284b89),
  [3b331b7](https://github.com/CatalogueOfLife/backend/commit/3b331b70711f477935833b6ee28441aaf4ba9fee),
  [b087b75](https://github.com/CatalogueOfLife/backend/commit/b087b751eb579de9cd320d696c192093cd663e01),
  [5d94cad](https://github.com/CatalogueOfLife/backend/commit/5d94cad5f99dee3b11551a6657e6510cd16461c4),
  [4e68759](https://github.com/CatalogueOfLife/backend/commit/4e687598a07403167fe10fff4d1e06043c8b22a1))

### Changed
- **labelHtml of names and usages:** HTML labels of hybrid names keep the hybrid marker outside the italics, e.g.
  `<i>Ophrys</i> × <i>varvarae</i> Faller & Kreutz`, and nothospecies written without a rank marker are now italicised
  at all. ([e2873d8](https://github.com/CatalogueOfLife/backend/commit/e2873d81218ade314d6001133b19fc9f4d447812))

### Deprecated
- `GET /nidx/match` is deprecated and no longer listed in the OpenAPI documentation. It may be removed in a later
  version; match names against a dataset with `/dataset/{key}/match/nameusage` instead.
  ([2cd4468](https://github.com/CatalogueOfLife/backend/commit/2cd44680272025589014cde68b6b4879c2881e61))

## 2026-06-18 · 2413c68 (approximate)
Live since 2026-06-18 11:06 UTC (3 deploys folded together, commit inferred from the deploy time). Diff:
[a45a41b…2413c68](https://github.com/CatalogueOfLife/backend/compare/a45a41b9ce7a...2413c687ed86).

### Added
- **`GET /vocab/gazetteer`:** New gazetteer `WDPA`, the World Database on Protected Areas, with numeric area ids
  (`wdpa:<id>`). ([a002540](https://github.com/CatalogueOfLife/backend/commit/a0025404b89330de83bc586fa7e996277a27a3d3))

### Changed
- **`GET /nameusage/search`, `GET /dataset/{key}/nameusage/search`:** Relevance sorted searches put exact scientific
  name matches first regardless of status and rank, with accepted names before synonyms among them. Exact matching is
  case insensitive, including searches with `type=EXACT`.
  ([2413c68](https://github.com/CatalogueOfLife/backend/commit/2413c687ed86df11032a5d019a9e4e8df3aafc8b),
  [checklistbank#1688](https://github.com/CatalogueOfLife/checklistbank/issues/1688))

### Fixed
- **`GET /dataset/{key}/issues`, `GET /dataset/{key}/reference/orphans`, `GET /dataset/{key}/duplicate`:** The dataset
  issues export, the orphaned references list and the duplicate search no longer fail with a 500 on the read-only API
  server. ([0342fb1](https://github.com/CatalogueOfLife/backend/commit/0342fb18f1aba101112710c96fbc5931fd6e1485),
  [08b75c4](https://github.com/CatalogueOfLife/backend/commit/08b75c43353ea46c8f4fec2a46c8074a4910b3b5),
  [#1532](https://github.com/CatalogueOfLife/backend/issues/1532),
  [#1533](https://github.com/CatalogueOfLife/backend/issues/1533))

## 2026-06-17 · a45a41b (approximate)
Live since 2026-06-17 06:12 UTC (commit inferred from the deploy time). Diff:
[9d28438…a45a41b](https://github.com/CatalogueOfLife/backend/compare/9d28438fb015...a45a41b9ce7a).

### Changed
- **Stable usage ids of releases:** In releases, usages of BOLD BINs and UNITE species hypotheses take their code as id
  instead of a generated short id: UNITE codes verbatim (e.g. `SH19186714.17FU`) and BOLD codes with the colon replaced
  by a dot so they work in URLs (`BOLD:AAA3374` becomes `BOLD.AAA3374`).
  ([a45a41b](https://github.com/CatalogueOfLife/backend/commit/a45a41b9ce7a9ba3f1003e06c41635bb69717aa9))

## 2026-06-15 · 9d28438 (approximate)
Live since 2026-06-15 09:35 UTC (3 deploys folded together, commit inferred from the deploy time). Diff:
[7fc3b33…9d28438](https://github.com/CatalogueOfLife/backend/compare/7fc3b33048db...9d28438fb015).

### Added
- **`GET /dataset/{key}/taxon/{id}/breakdown`:** New optional `countRank` parameter (default `species`) selects the rank
  counted for each node of the breakdown; the count is emitted under a property named after that rank, e.g. `genus` for
  groups without species.
  ([50b9d69](https://github.com/CatalogueOfLife/backend/commit/50b9d69e23a09737fe935c50369296bfe2423aeb),
  [#1584](https://github.com/CatalogueOfLife/backend/issues/1584))

### Fixed
- **Create and update endpoints:** Writes that violate a unique constraint answer 400 with a readable message such as
  `Decision with dataset_key, subject_dataset_key, subject_id='3, 11, foo' already exists` instead of the raw database
  error. *(editors)*
  ([9a4e7cd](https://github.com/CatalogueOfLife/backend/commit/9a4e7cdcd1e234c4cf6ff703c4b3a46cfc3e6588),
  [#1526](https://github.com/CatalogueOfLife/backend/issues/1526))

## 2026-06-10 · 15d4a4f (approximate)
Live since 2026-06-10 08:57 UTC (2 deploys folded together, commit inferred from the deploy time). Diff:
[ce22b94…15d4a4f](https://github.com/CatalogueOfLife/backend/compare/ce22b940a93f...15d4a4f3f2dc).

### Breaking
- **GET /vocab/rank, `rank` fields and parameters, GET /parser/rank:** The ranks `SUPERSERIES`, `SERIES` and `SUBSERIES`
  are replaced by code specific ranks: existing data uses the botanical `SUPERSERIES_BOTANY`, `SERIES_BOTANY` and
  `SUBSERIES_BOTANY`, and the new zoological `SUPERSERIES_ZOOLOGY`, `SERIES_ZOOLOGY` and `SUBSERIES_ZOOLOGY` sit below
  the zoological sections. The rank parser picks the variant by nomenclatural code. Requests using the old values must
  switch to the new ones.
  ([f067b4d](https://github.com/CatalogueOfLife/backend/commit/f067b4d37908c4f7751e7fdf10943a787259a92a),
  [3e0c4ce](https://github.com/CatalogueOfLife/backend/commit/3e0c4ce01c82e7286e801aa3fdc277a10f4242df))

### Added
- **`POST|PUT /dataset/{key}/sector`, `GET /vocab/sector$mode`, `GET /vocab/sector$authorshipupdate`:** New sector mode
  `HIERARCHY` takes the higher classification of a project from the dataset given as `subjectDatasetKey`; it needs no
  subject or target taxon, and a project can have only one such sector (a second answers 400). Sectors gain
  `useXRelease` (default `true`), choosing the latest extended release over the latest release when that source is a
  project, and `authorshipUpdate` (`NONE`, `MISSING` or `ALWAYS`, default `NONE`), which controls whether matched
  project names take the source authorship. *(editors)*
  ([69759dd](https://github.com/CatalogueOfLife/backend/commit/69759ddbb3420023bec9529625b71bcd55249315),
  [19e6a0d](https://github.com/CatalogueOfLife/backend/commit/19e6a0d1b79b82a5eedd3bd8677a442fc93022cf),
  [6976bf0](https://github.com/CatalogueOfLife/backend/commit/6976bf0f09429e4e6acf4673de7e18bb3b717499),
  [fe50d4b](https://github.com/CatalogueOfLife/backend/commit/fe50d4b03410abcb48f4b9116d2ebce99e39a910),
  [b7b779b](https://github.com/CatalogueOfLife/backend/commit/b7b779bade94e3f6c45d2151d55020a8f5d0f743),
  [007a032](https://github.com/CatalogueOfLife/backend/commit/007a032192a3d5dacc167da72f7609a5fdc9e274),
  [b435d73](https://github.com/CatalogueOfLife/backend/commit/b435d7357151e1da879151e0b5a5534859cd2e3f),
  [checklistbank#1686](https://github.com/CatalogueOfLife/checklistbank/issues/1686))

### Changed
- **`GET|POST /dataset/{key}/nameusage/search`, `GET|POST /nameusage/search`:** The search types `WHOLE_WORDS` and
  `PREFIX` are merged into the new default `STANDARD`, which finds names containing the query as a whole word or as the
  start of any word, not only the first; `WHOLE_WORDS` and `PREFIX` are still accepted as aliases of it. Hyphenated
  epithets are found by each part (`sinensis` finds *Hibiscus rosa-sinensis*), words starting with a common Latin or
  Greek formation prefix such as `pseudo`, `sub` or `neo` also by their stem, and punctuation such as `?` can be
  searched for. ([a09d3e8](https://github.com/CatalogueOfLife/backend/commit/a09d3e83bb284ff30e5384f99188cbc6adfb6d51),
  [669c154](https://github.com/CatalogueOfLife/backend/commit/669c154d46753eb679d9dec365c7cee67c85161a),
  [96643bc](https://github.com/CatalogueOfLife/backend/commit/96643bcf3d05cbec4afa3ca9198839f06eaba8db),
  [#1179](https://github.com/CatalogueOfLife/backend/issues/1179),
  [#1508](https://github.com/CatalogueOfLife/backend/issues/1508),
  [#1509](https://github.com/CatalogueOfLife/backend/issues/1509))
- **Name matching (`GET /dataset/{key}/match/nameusage`), FUZZY search:** Epithets ending in `-gous` and `-gus` are
  treated as spelling variants of each other, e.g. *Larus heterozygous* and *Larus heterozygus*.
  ([7a53abb](https://github.com/CatalogueOfLife/backend/commit/7a53abbda33d739e3e714a544f2137a701745bb7),
  [data#1358](https://github.com/CatalogueOfLife/data/issues/1358))
- **`GET|POST /dataset/{key}/nameusage/search`, `GET|POST /nameusage/search`:** Without `sortBy`, results are sorted by
  `RELEVANCE` when `q` is given and by `TAXONOMIC` otherwise; it used to be `RELEVANCE` always. `RELEVANCE` and
  `TAXONOMIC` put accepted names first, then synonyms, then bare names, so browsing below a taxon no longer mixes
  synonyms in between accepted names.
  ([5e35f0c](https://github.com/CatalogueOfLife/backend/commit/5e35f0c24c8a040aea1d762bbf437b45f24cdf62),
  [24e8875](https://github.com/CatalogueOfLife/backend/commit/24e8875dd9caf119a74cc3a9137f16ceed6d195f),
  [#1513](https://github.com/CatalogueOfLife/backend/issues/1513))
- **`DELETE /job/{key}`:** The user who started a job, a download for example, can cancel it; this used to be admin
  only, and other users get 403. A cancelled export stops promptly and ends as `CANCELED`, and a job cancelled while
  still waiting or blocked is removed entirely, leaving no export record behind. *(editors)*
  ([fea0bfb](https://github.com/CatalogueOfLife/backend/commit/fea0bfb3b5dc1f8b1c67433ad2a82f8ffab85faf),
  [726baf4](https://github.com/CatalogueOfLife/backend/commit/726baf4d3bf558637a019ab5fb8b2ec9ddd8f871),
  [db5ed6e](https://github.com/CatalogueOfLife/backend/commit/db5ed6ece82ab6395a9775d58b41876353960f03),
  [checklistbank#1654](https://github.com/CatalogueOfLife/checklistbank/issues/1654))

### Removed
- **`/portal/{env}/metadata`, `/portal/{env}/dataset/{id}`, `/portal/{env}/taxon/{id}`, `/portal/{env}/release`:** The
  undocumented `/portal/{env}` endpoints, which served server rendered HTML pages for the COL portal, are removed.
  ([249fbd8](https://github.com/CatalogueOfLife/backend/commit/249fbd87f4256c2baa531967c192ee92b9d3c45c))

### Fixed
- **`POST /importer/{key}`:** Forced imports (`force=true`) of an archive identical to the previous import no longer
  fail with a missing file error. *(editors)*
  ([140275d](https://github.com/CatalogueOfLife/backend/commit/140275db9280a32ff1fe7160cbddbd51a1474599))

## 2026-06-02 · ce22b94 (approximate)
Live since 2026-06-02 13:41 UTC (2 deploys folded together, commit inferred from the deploy time). Diff:
[e924367…ce22b94](https://github.com/CatalogueOfLife/backend/compare/e92436771038...ce22b940a93f).

### Added
- **`POST /parser/metadata`:** Citations, e.g. the `source` entries of ColDP metadata, accept and return an `alias`,
  used as the short title of the citation.
  ([a95005b](https://github.com/CatalogueOfLife/backend/commit/a95005ba9f99457be3963cb42a61bf1534b6fe2a),
  [c83927f](https://github.com/CatalogueOfLife/backend/commit/c83927fbb0cc938e289b2e9dd1cac69904b78710))
- **`GET /dataset`, `GET /dataset/keys`:** New `sortBy=ISSUED` orders datasets by publication date, newest first.
  `releasedFrom=3` (COL) also lists the COL releases that predate ChecklistBank and were imported as external datasets,
  recognised by their alias, e.g. `COL19` or `COL20 XR`.
  ([ce22b94](https://github.com/CatalogueOfLife/backend/commit/ce22b940a93f41245b8737e80f29a01b49cdcca9))

### Changed
- **`GET /parser/country`:** The country parser recognises more non-standard country abbreviations.
  ([24b2ada](https://github.com/CatalogueOfLife/backend/commit/24b2adaedc2a9e44228609041b653c0f554ec147))

### Fixed
- **Dataset key aliases COL{yy}XR and COL{yy}.{m}XR, e.g. `/dataset/COL24XR`:** Aliases of COL extended releases resolve
  to the matching extended release; they used to answer 404.
  ([ce22b94](https://github.com/CatalogueOfLife/backend/commit/ce22b940a93f41245b8737e80f29a01b49cdcca9))

## 2026-05-27 · e924367 (approximate)
Live since 2026-05-27 16:58 UTC (4 deploys folded together, commit inferred from the deploy time). Diff:
[6625b97…e924367](https://github.com/CatalogueOfLife/backend/compare/6625b9765c7b...e92436771038).

### Breaking
- **Name JSON (names and usages, `GET|POST /parser/name`, names index `/nidx`):** Names no longer include the derived
  `basionymOrCombinationAuthorship` property; read `basionymAuthorship` and `combinationAuthorship` instead.
  ([bb73b5e](https://github.com/CatalogueOfLife/backend/commit/bb73b5ec9f14e2a3bb20685e290e15ea77c7c7f9))
- **`GET /dataset/{key}/taxon/{id}/breakdown`:** New parameter `level`, 1 or 2, sets the depth of the breakdown. The
  default is now a single level, e.g. only the orders of a class; pass `level=2` for the previous two levels, e.g.
  orders and families. Other values answer 400.
  ([e2ed26b](https://github.com/CatalogueOfLife/backend/commit/e2ed26b566390651ee4d7f6cb5be6568b1ae7ff8),
  [eb04978](https://github.com/CatalogueOfLife/backend/commit/eb049789d5ccf4f769b92942cd619f893d34e193),
  [64d3d4f](https://github.com/CatalogueOfLife/backend/commit/64d3d4f84affa5968c9762716019cb713fb9be64))

### Added
- Bulk lookups returning minimal dataset records (`key`, `sourceKey`, `origin`, `alias`, `title`, `version`, `private`,
  `deleted`, `gbifPublisherKey`) for the datasets given as repeated `id` parameters, e.g.
  `/dataset/simple?id=1010&id=1011`. `/dataset/{key}/source/simple?id=…` does the same for the sources of a project or
  release. ([c108dd1](https://github.com/CatalogueOfLife/backend/commit/c108dd1e1ffbe09be73cc70d0bc1187b413b2fa0),
  [07e8162](https://github.com/CatalogueOfLife/backend/commit/07e8162d2ec29200921e0ca9ad6752bb8f35e560),
  [e924367](https://github.com/CatalogueOfLife/backend/commit/e9243677103806a855e6676f4fa52d16c5a61c9a))

### Changed
- **`GET /dataset/{key}/taxon/{id}/interaction`, `GET /dataset/{key}/taxon/{id}/relation`:** Both lists also include the
  species interactions and taxon concept relations in which the taxon is the related taxon, not only those in which it
  is the subject.
  ([90f83e7](https://github.com/CatalogueOfLife/backend/commit/90f83e71d4762592b97a80b45ec9da1f23f0207d),
  [a882030](https://github.com/CatalogueOfLife/backend/commit/a88203094a8461cc5dad0552ec914a3dd8c8144c))

### Fixed
- **`GET|POST /dataset/{key}/nameusage/search`, `GET|POST /nameusage/search`:** Faceted searches no longer fail with a
  server error when the index holds a facet value that the current vocabulary does not know; such values are left out of
  the facet counts.
  ([c75adb9](https://github.com/CatalogueOfLife/backend/commit/c75adb964fb0ad6793bc0126bf41c05307c7c3c8))

## 2026-05-20 · 6625b97 (approximate)
Live since 2026-05-20 07:09 UTC (commit inferred from the deploy time). Diff:
[404d8c7…6625b97](https://github.com/CatalogueOfLife/backend/compare/404d8c722168...6625b9765c7b).

### Breaking
- **Area objects, e.g. `area` of distributions:** Areas no longer include a `link` property.
  ([16cc3d0](https://github.com/CatalogueOfLife/backend/commit/16cc3d01263ed710ed7d43129bfad045f7008e8b))

### Added
- **`GET /vocab/establishmentmeans`:** Establishment means values have a `description`, and the more specific ones a
  `parent`, e.g. `NATIVE_ENDEMIC` has the parent `NATIVE`.
  ([3618263](https://github.com/CatalogueOfLife/backend/commit/3618263bf58e68953363c5d6eafa05ae6aec9135))

## 2026-05-18 · 404d8c7 (approximate)
Live since 2026-05-18 10:42 UTC (4 deploys folded together, commit inferred from the deploy time). Diff:
[d04fa99…404d8c7](https://github.com/CatalogueOfLife/backend/compare/d04fa99c5064...404d8c722168).

### Breaking
- **`GET /vocab/area?gazetteer={gazetteer}`:** Area lists come from the CoL gazetteers
  (https://catalogueoflife.github.io/col-gazetteers) and are available for every gazetteer that has labels there, not
  only `ISO`, `TDWG`, `LONGHURST` and `REALM`. Apart from `ISO` countries and `REALM` realms, which are returned as full
  objects, entries are plain `{gazetteer, id, name}` objects sorted by `id`; `TDWG` areas no longer carry `parent` and
  `level`. ([e00f932](https://github.com/CatalogueOfLife/backend/commit/e00f93206a5e2d4fc27980e95d6d39833ccad6df),
  [44a1787](https://github.com/CatalogueOfLife/backend/commit/44a1787d3e05dc32762c7d5328f3d97303884669),
  [404d8c7](https://github.com/CatalogueOfLife/backend/commit/404d8c72216800dc45f4daaa8f72ceacc7a63611),
  [2687fcc](https://github.com/CatalogueOfLife/backend/commit/2687fccb631c6d690f93ce777095bebdae51bf33),
  [a221403](https://github.com/CatalogueOfLife/backend/commit/a2214036561f8872c93e511123a7233706fc3328))
- **`GET /vocab/area/{gazetteer}`:{id}:** Area lookups require the gazetteer prefix, e.g. `/vocab/area/tdwg:AGS` or
  `/vocab/area/fao:27.3.d`. ISO countries and realms are returned as full objects instead of a bare code. With `Accept:
  application/geo+json` or the `.geojson` suffix the endpoint returns the GeoJSON feature of the area from the CoL
  gazetteers, or 404 if there is none. FAO ids with upper case letter segments and IHO ids with a letter suffix are
  recognised. ([2c40c84](https://github.com/CatalogueOfLife/backend/commit/2c40c84a839ddeff2fd8bb0bf689221330767555),
  [cbf55f3](https://github.com/CatalogueOfLife/backend/commit/cbf55f3ec04026e1d555ec82c76bf7b40b82bbde),
  [a221403](https://github.com/CatalogueOfLife/backend/commit/a2214036561f8872c93e511123a7233706fc3328),
  [d218253](https://github.com/CatalogueOfLife/backend/commit/d218253daba373eac15416a6e5ac8f4069c65175),
  [53c6644](https://github.com/CatalogueOfLife/backend/commit/53c6644d48ecc84bed678471888eaa7cef270fa9))
- **`GET /dataset/{key}/tree`, `/dataset/{key}/tree/{id}`, `/dataset/{key}/tree/{id}/children`,
  `/dataset/{key}/duplicate`, `GET|POST /dataset/{key}/nameusage/search`, `GET|POST /nameusage/search`:** The parameter
  `catalogueKey` is renamed to `projectKey`, and the search parameter value `CATALOGUE_KEY` to `PROJECT_KEY`. On the
  tree endpoints the old name is ignored and the default project (COL) is used; name usage searches answer 400 for
  `catalogueKey`.
  ([e089b12](https://github.com/CatalogueOfLife/backend/commit/e089b1260895d60856eb0e0d1db7fec1459767d9),
  [6625b97](https://github.com/CatalogueOfLife/backend/commit/6625b9765c7b3c047ead30146136f5a04f071c99))

### Added
- **`GET /vocab/gazetteer`:** New gazetteer `TEOW` (Terrestrial Ecoregions of the World). Gazetteer entries also expose
  the `pattern` (and `regex`) their area ids must match, `caseSensitive` and `areaCLass`.
  ([e00f932](https://github.com/CatalogueOfLife/backend/commit/e00f93206a5e2d4fc27980e95d6d39833ccad6df),
  [44a1787](https://github.com/CatalogueOfLife/backend/commit/44a1787d3e05dc32762c7d5328f3d97303884669))

## 2026-05-15 · d04fa99 (approximate)
Live since 2026-05-15 12:47 UTC (3 deploys folded together, commit inferred from the deploy time). Diff:
[7388dd6…d04fa99](https://github.com/CatalogueOfLife/backend/compare/7388dd68ca20...d04fa99c5064).

### Added
- **`GET|POST /dataset/{key}/nameusage/search`, `GET|POST /nameusage/search`:** New parameter `facetIncludeSelf`, also
  accepted in the POST body. By default the counts of a facet ignore the filter on that same parameter so that all its
  values stay selectable; with `facetIncludeSelf=true` the counts honour every filter, the facet's own included.
  ([c058a4c](https://github.com/CatalogueOfLife/backend/commit/c058a4c6c7615c31fd3e6f57676c703b02511e57),
  [gbif/taxon-ws#58](https://github.com/gbif/taxon-ws/issues/58))
- **`GET /dataset/{key}/taxon/{id}/info`:** Distribution areas given only as a gazetteer id get their `name` filled in
  from the CoL gazetteers.
  ([2c40c84](https://github.com/CatalogueOfLife/backend/commit/2c40c84a839ddeff2fd8bb0bf689221330767555),
  [f0f4afd](https://github.com/CatalogueOfLife/backend/commit/f0f4afd5b374a81f4927743168bf8991caffa4e1))
- **`GET /vocab/nomreltype`:** Name relation types have a short `label`, e.g. `Has basionym` or `Later homonym of`, and
  their `description` no longer starts with that label.
  ([d04fa99](https://github.com/CatalogueOfLife/backend/commit/d04fa99c50649e112199b2570cc0b54a2aed3c0e))

## 2026-04-29 · 1ce30cd (approximate)
Live since 2026-04-29 18:19 UTC (6 deploys folded together, commit inferred from the deploy time). Diff:
[8a6e96d…1ce30cd](https://github.com/CatalogueOfLife/backend/compare/8a6e96d23ade...1ce30cd6ee48).

### Breaking
- **`GET /dataset`:** Dataset search returns slim records by default: `key`, `title`, `alias`, `issued`, `version`,
  `publisher`, `license`, `doi`, `versionDoi`, `gbifKey`, `gbifPublisherKey`, `attempt`, `origin`, `type`, `sourceKey`,
  `taxonomicGroupScope`, `lastImportAttempt`, `lastImportState`, `created`, `modified`, `imported`, `private` and
  `size`. Descriptions, contacts, creators, editors, contributors, sources and the other metadata are only included with
  the new parameter `full=true`.
  ([ee8d18c](https://github.com/CatalogueOfLife/backend/commit/ee8d18c2f313a57b1f6e5e98745ed578b9aba832),
  [398cb68](https://github.com/CatalogueOfLife/backend/commit/398cb686a72afd853c3991cdb45cc43b427e19ee))

### Added
- **`GET /vocab/identifier-scope`, `GET /vocab/identifier-scope/{scope}`:** New registry of identifier scopes, the
  prefixes of `scope:id` identifiers such as `col`, `gbif`, `worms`, `ipni`, `ncbi` or `orcid`. Each entry has `scope`,
  `title`, `description`, `link`, `resolver`, `example`, `regex` and, where the scope belongs to a ChecklistBank
  dataset, its `datasetKey`. An unknown scope answers 404.
  ([10eedbc](https://github.com/CatalogueOfLife/backend/commit/10eedbc2e40bedfbeda99a41b522ce58109762be),
  [aa72ae3](https://github.com/CatalogueOfLife/backend/commit/aa72ae384ee807527a4546a02f67dd025bc959fb),
  [cda7ebb](https://github.com/CatalogueOfLife/backend/commit/cda7ebbbadac72f7b5174206d6ecd282070d809c),
  [eafd77b](https://github.com/CatalogueOfLife/backend/commit/eafd77b8bbaa509a7bc98de2b2c5594f5b506193))
- **`GET /vocab/issue`:** New issues `DUPLICATE_DISTRIBUTIONS`, `DUPLICATE_MEDIA`, `DUPLICATE_VERNACULAR_NAMES`,
  `DUPLICATE_ESTIMATES` and `DUPLICATE_TAXON_PROPERTIES` flag usages carrying the same extension record several times.
  `MATCHING_NONE`, `MATCHING_AMBIGUOUS`, `MATCHING_UNSUPPORTED` and `MATCHING_HIGHERRANK` report usages that the
  `ADD_IDENTIFIERS_FROM` matching could not match, or matched only to a higher rank.
  ([c935258](https://github.com/CatalogueOfLife/backend/commit/c9352584a3676038af44f1ec8752521f7bc539c6),
  [10eedbc](https://github.com/CatalogueOfLife/backend/commit/10eedbc2e40bedfbeda99a41b522ce58109762be))
- **Dataset setting ADD_IDENTIFIERS_FROM (`PUT /dataset/{key}/settings`, `GET /vocab/setting`):** New setting for
  external datasets and projects: a dataset key, or a project key followed by `LR` or `LXR` for its latest public
  release or extended release (e.g. `3LXR`). Every imported usage is then matched against that dataset and the matched
  usage id is added to the usage's identifiers, prefixed with the scope registered for the target dataset or
  `clb{datasetKey}`. Usages without a clear match are flagged with one of the new `MATCHING_*` issues. The matcher of
  the target dataset must exist, otherwise the import fails. *(editors)*
  ([10eedbc](https://github.com/CatalogueOfLife/backend/commit/10eedbc2e40bedfbeda99a41b522ce58109762be),
  [3b8fd01](https://github.com/CatalogueOfLife/backend/commit/3b8fd01c186711b11d1c331c6b50b88c1cce1972),
  [44fa9c4](https://github.com/CatalogueOfLife/backend/commit/44fa9c49388f68d262f5c579380a9452725b5602),
  [039b0b3](https://github.com/CatalogueOfLife/backend/commit/039b0b3dae1090ba2135428560166653e2637131))
- **Dataset setting DONT_INFER_RANKS (`PUT /dataset/{key}/settings`, `GET /vocab/setting`):** New setting for external
  datasets. When true, imports do not infer ranks from the structure of a name and names without an explicit rank stay
  `UNRANKED`, which suits NCBI or ENA style data with placeholder names such as 'cellular organisms'. *(editors)*
  ([a44af30](https://github.com/CatalogueOfLife/backend/commit/a44af30ed68b3e3f597fe173de195d6a7fef437c))

## 2026-04-20 · 8a6e96d (approximate)
Live since 2026-04-20 10:19 UTC (9 deploys folded together, commit inferred from the deploy time). Diff:
[0343d4e…8a6e96d](https://github.com/CatalogueOfLife/backend/compare/0343d4ecd39a...8a6e96d23ade).

### Breaking
- The usage matcher endpoints moved from `/admin/matcher` to `/matcher`. `GET /matcher` lists the matchers and `GET
  /matcher/{key}` describes the matcher of one dataset, both without login, and any logged in user can request a matcher
  to be built with `POST /matcher/{key}`. Deleting a matcher and `POST /matcher/reload` stay admin only. *(editors)*
  ([05d8259](https://github.com/CatalogueOfLife/backend/commit/05d8259715409dd5a55a069a92979cc421873ca1),
  [e6fe015](https://github.com/CatalogueOfLife/backend/commit/e6fe0153ebed78d09d180429d9a94028f72ac750),
  [b36ed36](https://github.com/CatalogueOfLife/backend/commit/b36ed36cf5160c7eb55d48b692a14d9ed66640c6),
  [62b9877](https://github.com/CatalogueOfLife/backend/commit/62b9877ac0f1e63b2017515cd9fee1411cafd22a))

### Added
- **`GET /dataset/{key}/export` (Accept: text/csv or text/tab-separated-values):** With `countBy={rank}` the CSV and TSV
  name exports add a column named after the rank, e.g. `speciesCount`, with the number of taxa of that rank below each
  row. ([648531e](https://github.com/CatalogueOfLife/backend/commit/648531eb673d43d6ff0815d80857a278a43e903f))

### Changed
- **Extended text tree exports (format=TEXT_TREE, extended=true):** Vernacular names (`VERN`) and distributions (`DIST`)
  are listed for accepted taxa only, no longer for synonyms.
  ([5c27eac](https://github.com/CatalogueOfLife/backend/commit/5c27eaca6b7ba87c52e884bb95bc2b4699240e0d))
- **`POST /dataset/{key}/match/nameusage/job`:** Matching jobs no longer lock the dataset they match against, so several
  matching jobs for the same dataset run at the same time instead of waiting for each other or for other jobs on that
  dataset. The returned job no longer has a `retry` property. *(editors)*
  ([216854d](https://github.com/CatalogueOfLife/backend/commit/216854d9d393d6b6be3edf76659fea08040d9959))

## 2026-04-17 · 0343d4e (approximate)
Live since 2026-04-17 15:37 UTC (commit inferred from the deploy time). Diff:
[5d75b1b…0343d4e](https://github.com/CatalogueOfLife/backend/compare/5d75b1b8add0...0343d4ecd39a).

### Added
- **`GET /job/{key}`:** Requesting a job with `Accept: text/plain` redirects (302) to its gzipped log file
  `job-{key}.log.gz` on the download server.
  ([dbcb02e](https://github.com/CatalogueOfLife/backend/commit/dbcb02e0437526d68cab4aa76632548a453ff289))

### Fixed
- **`POST /dataset/{key}/match/nameusage/job`:** Uploaded files are read as CSV or TSV depending on their content (comma
  or tab delimiter in the first lines), and their character encoding is detected, including UTF-8 and UTF-16 files with
  a byte order mark such as Excel's Unicode Text export. The `format` parameter now only selects the format of the
  result file. *(editors)*
  ([0343d4e](https://github.com/CatalogueOfLife/backend/commit/0343d4ecd39a19c79a752f31d12e869c077df5e1),
  [#1490](https://github.com/CatalogueOfLife/backend/issues/1490))

## 2026-04-13 · 5d75b1b (approximate)
Live since 2026-04-13 07:23 UTC (3 deploys folded together, commit inferred from the deploy time). Diff:
[d85f6b9…5d75b1b](https://github.com/CatalogueOfLife/backend/compare/d85f6b9a860e...5d75b1b8add0).

### Changed
- **GET /parser/taxgroup, `group` of usages (taxon info, search results and the `group` filter and facet):** Taxonomic
  group (`TaxGroup`) detection knows about 1000 more frequently used higher taxon names and ignores synonyms in a
  classification, so more usages get a `group` and fewer get a wrong one.
  ([5d75b1b](https://github.com/CatalogueOfLife/backend/commit/5d75b1b8add065110d5cf49b93f217b9646913d7),
  [710f83d](https://github.com/CatalogueOfLife/backend/commit/710f83d9ea68c83c1f80db94d8fe4df54f95756a),
  [1dd35bc](https://github.com/CatalogueOfLife/backend/commit/1dd35bcaee9ceda350e1c50194fa1c1d525212df),
  [4d899e0](https://github.com/CatalogueOfLife/backend/commit/4d899e0678b75983a2fa18031140fb5401ef4df9))

### Fixed
- **`GET|POST /dataset/{key}/nameusage/search`, `GET|POST /nameusage/search`:** `type=FUZZY` searches work for queries
  of several words: each word is matched fuzzily against the normalised scientific name and all of them have to match.
  ([ee53c1d](https://github.com/CatalogueOfLife/backend/commit/ee53c1d295a0439a76d9162e8295c8f3a727e534),
  [#1498](https://github.com/CatalogueOfLife/backend/issues/1498))

## 2026-04-08 · d85f6b9 (approximate)
Live since 2026-04-08 14:33 UTC (6 deploys folded together, commit inferred from the deploy time). Diff:
[31cff89…d85f6b9](https://github.com/CatalogueOfLife/backend/compare/31cff8984378...d85f6b9a860e).

### Breaking
- **`GET|POST /dataset/{key}/nameusage/search`, `GET|POST /nameusage/search`:** The `sectorMode` filter and facet work
  again. Search results no longer carry a top-level `sectorMode` field.
  ([861cdc3](https://github.com/CatalogueOfLife/backend/commit/861cdc39399b2c98495eee1909fcfb79675f2c22),
  [#1499](https://github.com/CatalogueOfLife/backend/issues/1499))

### Added
- **`GET /dataset/{key}/breakdown`:** New endpoint that breaks a dataset down by taxonomic group (`TaxGroup`) as a
  nested tree of `{group, count, breakdown}` entries, ordered by group. `rank` restricts the counts to one rank, e.g.
  `rank=SPECIES`, echoed as `countBy`; without it all ranks are counted. Only accepted and provisionally accepted names
  are counted unless `inclSynonyms=true`. Where the subgroups of a group add up to less than the group itself, the
  remainder is listed under a `null` group.
  ([19f80fc](https://github.com/CatalogueOfLife/backend/commit/19f80fc08aa4489223a95c6c73b6e65b5df07085),
  [271baa4](https://github.com/CatalogueOfLife/backend/commit/271baa449f5e07404878070bca99ce1ac5910e2d),
  [69c8f23](https://github.com/CatalogueOfLife/backend/commit/69c8f23fe33ca44087da51bcd8d88f63c61e2dbe),
  [c18e2b1](https://github.com/CatalogueOfLife/backend/commit/c18e2b123f68dda5ecaa1b34999780693d62b202),
  [e9bd731](https://github.com/CatalogueOfLife/backend/commit/e9bd73158b428aa6efda0d6cab76012ff6556f3f))

### Deprecated
- **`GET /dataset/{key}/nameusage/{id}/info`:** Deprecated and hidden from the API documentation. It still works for
  existing clients; use `GET /dataset/{key}/taxon/{id}/info` instead.
  ([4445a01](https://github.com/CatalogueOfLife/backend/commit/4445a0117ed16c5bbbfdf1beaa3f34d56a56ff51),
  [579731e](https://github.com/CatalogueOfLife/backend/commit/579731e8a79fc78fc839bfac6bc680df8fed14be))

### Fixed
- **`GET /dataset/{key}/match/nameusage`:** Matched usages in name matching responses include their `label` again.
  ([c7f3bb2](https://github.com/CatalogueOfLife/backend/commit/c7f3bb2add24429d321dd6e1d6925bb68669f4de),
  [checklistbank#1643](https://github.com/CatalogueOfLife/checklistbank/issues/1643))
- **`GET /dataset/{key}/nameusage/{id}`:** Returns synonyms as well as accepted taxa. Synonym ids used to answer 404 on
  this endpoint. ([4445a01](https://github.com/CatalogueOfLife/backend/commit/4445a0117ed16c5bbbfdf1beaa3f34d56a56ff51))

## 2026-04-07 · 31cff89 (approximate)
Live since 2026-04-07 08:41 UTC (commit inferred from the deploy time). Diff:
[6085b8a…31cff89](https://github.com/CatalogueOfLife/backend/compare/6085b8a1d262...31cff8984378).

### Breaking
- **`GET|POST /dataset/{key}/nameusage/search`, `GET|POST /nameusage/search`, `GET /dataset/{key}/nameusage/suggest`:**
  Search results and suggestions no longer include the Elasticsearch relevance `score` field.
  ([52e1582](https://github.com/CatalogueOfLife/backend/commit/52e158288e50c0bd980a45c92fe2c640f0533043))

## 2026-03-27 · 6085b8a (approximate)
Live since 2026-03-27 20:19 UTC (commit inferred from the deploy time). Diff:
[17d4e97…6085b8a](https://github.com/CatalogueOfLife/backend/compare/17d4e978c8ac...6085b8a1d262).

### Breaking
- **`GET /datapackage`:** The ColDP data package descriptor follows ColDP 1.2. Entity descriptions moved from
  `resources[].schema.description` to `resources[].description`. All `NameUsage` fields are now documented, the default
  resource list includes a `treatment` resource pointing at the `treatments/` directory, Reference gains the fields
  `authorID`, `editorID`, `containerAuthorID` and `collectionEditorID`, and empty enum constraints are omitted.
  ([c699230](https://github.com/CatalogueOfLife/backend/commit/c699230c5079b9f3efb63499d2873516e34635ff),
  [298dfbe](https://github.com/CatalogueOfLife/backend/commit/298dfbedc70e2afb2cee62f00b02ef661450a339))
- **Extended ColDP exports (`POST /dataset/{key}/export` with format=COLDP, extended=true):** In `NameUsage.tsv` the
  publication columns of the name are called `col:namePublishedInYear`, `col:namePublishedInPage` and
  `col:namePublishedInPageLink` instead of `col:publishedInYear`, `col:publishedInPage` and `col:publishedInPageLink`.
  `Reference.tsv` gains the columns `col:authorID`, `col:editorID`, `col:containerAuthorID` and
  `col:collectionEditorID`, and `Media.tsv` loses `col:format`. Known issue: in this version extended ColDP exports of
  datasets with media records fail; this was fixed in a later release.
  ([c699230](https://github.com/CatalogueOfLife/backend/commit/c699230c5079b9f3efb63499d2873516e34635ff),
  [checklistbank#1711](https://github.com/CatalogueOfLife/checklistbank/issues/1711))

### Changed
- **`GET /dataset/{key}/nameusage/suggest`:** Suggestions match the query as a phrase prefix of the scientific name:
  every word is required, in order, so `Puma con` finds *Puma concolor* and `Phoca vit` no longer returns the genus
  *Phoca* on its own. Results are ranked by status and rank instead of text relevance, accepted names before synonyms
  and higher ranks before lower ones.
  ([d0cbd17](https://github.com/CatalogueOfLife/backend/commit/d0cbd17bf0d4cdc476ca8d0ced4db7723010fba5),
  [9ca36a7](https://github.com/CatalogueOfLife/backend/commit/9ca36a7b04703cbc6757328a14de160273bc833c),
  [33701f9](https://github.com/CatalogueOfLife/backend/commit/33701f9b20e2eef4b742526b267a0ee796e0ff31),
  [#1497](https://github.com/CatalogueOfLife/backend/issues/1497))

### Fixed
- **`GET /parser/license`, `POST /parser/metadata`:** License parsing recognises SPDX style identifiers and URLs such as
  `CC-BY-4.0`, `CC0-1.0` or `https://spdx.org/licenses/CC-BY-NC-4.0`, and EML documents that declare their license in a
  `<licensed>` element with an `<identifier>` get that license.
  ([298dfbe](https://github.com/CatalogueOfLife/backend/commit/298dfbedc70e2afb2cee62f00b02ef661450a339))

## 2026-03-26 · 17d4e97 (approximate)
Live since 2026-03-26 12:59 UTC (commit inferred from the deploy time). Diff:
[ea24426…17d4e97](https://github.com/CatalogueOfLife/backend/compare/ea24426856ed...17d4e978c8ac).

### Breaking
- **`GET /dataset/{key}/taxon/{id}/classification`, `GET /dataset/{key}/taxon/{id}/info`:** Classifications are returned
  top down, from the highest rank (e.g. kingdom) down to the direct parent. They used to be returned bottom up, starting
  with the parent. In the `classification` of a synonym's usage info the accepted name remains the last entry. Clients
  that read the first element as the parent must read the last one instead.
  ([17d4e97](https://github.com/CatalogueOfLife/backend/commit/17d4e978c8acdc59d10a8d665eb31448634bf7bc),
  [gbif/taxon-ws#24](https://github.com/gbif/taxon-ws/issues/24))
