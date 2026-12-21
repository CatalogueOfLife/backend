
## DB Schema Changes
are to be applied manually to prod.
Dev can usually be wiped and started from scratch.

We maintain here a log list of DDL statements executed on prod 
so we a) know the current state and b) can reproduce the same migration.

We could have used Liquibase, but we would not have trusted the automatic updates anyways
and done it manually. So we can as well log changes here.

### PROD changes

#### 2026-12-21 fuzzy matching issue
The FUZZY matching mode flags a name it matched to a slightly differently spelled one with a new issue, see #1475.
It is only part of matching results, never stored with a usage, but the java enum and the pg enum have to agree.
Run before the deploy:
```sql
ALTER TYPE ISSUE ADD VALUE 'MATCHING_FUZZY';
```

#### 2026-12-17 name match key to names deferred
Prod had the foreign key of `name_match` to `name` as `DEFERRABLE INITIALLY IMMEDIATE`, not deferred as `dbschema.sql`
declares it, and XRelease 672 of COL failed on it when removing the orphan names of its temporary project, which then
still had their matches. `NameDao.deleteOrphans` now deletes matches, relations and type material links before the
names, so it works either way. Run on prod on 2026-12-17; check that every trigger of the key reports `tginitdeferred`:
```sql
ALTER TABLE name_match ALTER CONSTRAINT name_match_dataset_key_name_id_fkey DEFERRABLE INITIALLY DEFERRED;
SELECT t.tgrelid::regclass, c.conname, t.tginitdeferred
FROM pg_trigger t JOIN pg_constraint c ON c.oid = t.tgconstraint
WHERE c.conname LIKE 'name_match_dataset_key_name_id_fkey%';
```

#### 2026-12-07 numeral and umlaut spelling variants
Extended releases write out numerals in the epithets of merged zoological names, e.g. Libellula 4-maculata becomes
Libellula quadrimaculata, and flag them with a new issue, see data#1916. Run before the deploy:
```sql
ALTER TYPE ISSUE ADD VALUE 'NUMERAL_EPITHET_CORRECTED';
```
The names index key of an epithet now writes out a numeral (`4maculat` = `quadrimaculat`) and folds `ue`/`oe` to `u`/`o`
in epithets ending like a personal or place name (`muelleri` = `mulleri`, `groenlandicus` = `gronlandicus`). Names
matched before keep their old entry until rematched, so after the deploy drop their matches and let the missing-only
rematch give them the new ones, as for the hybrid formulas of 2026-11-17 below. The regex is wider than the rule (any
`ue`, `oe`, `œ` or digit after the first word): the extra names just rematch to the entry they had. The archive of COL
(dataset 3) has to be rematched before the next base or extended release, or the re-keyed archived names cannot hand
their ids on. Count first:
```sql
SELECT count(*) FROM names_index WHERE scientific_name ~ ' .*(ue|oe|œ|[0-9])';
SELECT count(*) FROM name_match nm JOIN names_index ni ON ni.id = nm.index_id WHERE ni.scientific_name ~ ' .*(ue|oe|œ|[0-9])';
SELECT count(*) FROM name_usage_archive_match m JOIN names_index ni ON ni.id = m.index_id WHERE ni.scientific_name ~ ' .*(ue|oe|œ|[0-9])';
```
then
```sql
DELETE FROM name_usage_archive_match m USING names_index ni
  WHERE ni.id = m.index_id AND ni.scientific_name ~ ' .*(ue|oe|œ|[0-9])';
DELETE FROM name_match nm USING names_index ni
  WHERE ni.id = nm.index_id AND ni.scientific_name ~ ' .*(ue|oe|œ|[0-9])';
```
then `POST /admin/rematch?datasetKey=3&missingOnly=true` for the COL archive first, then `POST /admin/rematch/missing`
on the rw server for all other datasets. Both publish DatasetDataChanged for the datasets they touched, which rebuilds
their matchers. Afterwards this should be close to 0:
```sql
SELECT count(*) FROM name_usage_archive a WHERE a.dataset_key = 3 AND NOT EXISTS
  (SELECT 1 FROM name_usage_archive_match m WHERE m.dataset_key = 3 AND m.usage_id = a.id);
```

#### 2026-12-05 declared name types
Sources can declare a name type (COLDP `Name.type` / `NameUsage.nameType`, DwC-A `col:nameType`, TextTree `NT=`), and
a name declared of a type that is no parsable name, e.g. OTHER for "Large mammal", is no longer parsed, see
checklistbank#1769. An unreadable declared type is flagged. Run before the deploy.
```sql
ALTER TYPE ISSUE ADD VALUE 'NAME_TYPE_INVALID';
```

#### 2026-12-04 sector settings as one jsonb object
The 15 sync settings of a sector move from their own columns into `sector.settings`, a jsonb object stored exactly like
`sector_profile.settings`, so a new setting needs no DDL. The API serves them nested as `settings`. The app checks every
stored settings object of sectors, profiles and datasets at startup and on `POST /admin/settings/check`, reports what
does not fit the code in the `settings` health check, and a sync refuses settings that do not fit. taxon-ws does not read
`sector`.

Order per environment: deploy the checklistbank UI that edits nested settings first, as the new API ignores flat setting
properties and a `PUT` of the old shape would empty a sector's settings. Then step 1, the deploy, and step 2 once the old
app is gone. On test, read `GET /admin/settings/check` after the deploy, fix what it lists and `POST` it until it is
empty, before doing prod.

Step 1, before the deploy. Adds the column, fills it from the old columns the way the app writes it - enum values in lower
case with every run of underscores as one space, no key for null, an empty array or an empty string, false kept - and
removes the keys of dataset settings that are no setting anymore, which the check would report.
```sql
ALTER TABLE sector ADD COLUMN settings JSONB NOT NULL DEFAULT '{}';

UPDATE sector SET settings = jsonb_strip_nulls(jsonb_build_object(
  'ranks', (SELECT jsonb_agg(DISTINCT regexp_replace(lower(x::text), '_+', ' ', 'g')) FROM unnest(ranks) x WHERE x IS NOT NULL),
  'entities', (SELECT jsonb_agg(DISTINCT regexp_replace(lower(x::text), '_+', ' ', 'g')) FROM unnest(entities) x WHERE x IS NOT NULL),
  'nameTypes', (SELECT jsonb_agg(DISTINCT regexp_replace(lower(x::text), '_+', ' ', 'g')) FROM unnest(name_types) x WHERE x IS NOT NULL),
  'nameStatusExclusion', (SELECT jsonb_agg(DISTINCT regexp_replace(lower(x::text), '_+', ' ', 'g')) FROM unnest(name_status_exclusion) x WHERE x IS NOT NULL),
  'taxonomicStatusExclusion', (SELECT jsonb_agg(DISTINCT regexp_replace(lower(x::text), '_+', ' ', 'g')) FROM unnest(taxonomic_status_exclusion) x WHERE x IS NOT NULL),
  'nameFilter', nullif(name_filter, ''),
  'extinctFilter', extinct_filter,
  'copyAccordingTo', copy_according_to,
  'removeOrdinals', remove_ordinals,
  'createImplicitNames', create_implicit_names,
  'code', regexp_replace(lower(code::text), '_+', ' ', 'g'),
  'authorshipUpdate', regexp_replace(lower(authorship_update::text), '_+', ' ', 'g'),
  'issueExclusion', (SELECT jsonb_agg(DISTINCT regexp_replace(lower(x::text), '_+', ' ', 'g')) FROM unnest(issue_exclusion) x WHERE x IS NOT NULL),
  'blockedNames', (SELECT jsonb_agg(DISTINCT x) FROM unnest(blocked_names) x WHERE x IS NOT NULL),
  'blockedNamePatterns', (SELECT jsonb_agg(DISTINCT x) FROM unnest(blocked_name_patterns) x WHERE x IS NOT NULL)
))
WHERE settings = '{}'::jsonb;

-- dataset setting keys that are no setting anymore, listed first, then removed.
-- Normalised the way the app looks them up (VocabularyUtils.normEnumName): upper case without any dot, space,
-- underscore or hyphen, so csvDelimiter, dont-infer-ranks and importfrequency are kept.
WITH known(n) AS (VALUES ('CSVDELIMITER'), ('CSVQUOTE'), ('CSVQUOTEESCAPE'), ('DISTRIBUTIONGAZETTEER'),
  ('NOMENCLATURALCODE'), ('EXTINCT'), ('ENVIRONMENT'), ('REMATCHDECISIONS'), ('LOCKMETADATA'), ('MERGEMETADATA'),
  ('RELEASECONFIG'), ('XRELEASECONFIG'), ('SOURCEMAXCONTAINERAUTHORS'), ('IMPORTFREQUENCY'), ('DATAACCESS'),
  ('DATAFORMAT'), ('SYNCSCHEDULER'), ('SYNCSCHEDULERSOURCES'), ('GBIFSYNCLOCK'), ('DOIRESOLUTION'),
  ('EPITHETADDHYPHEN'), ('PREFERNAMEATOMS'), ('DONTINFERRANKS'), ('BLOCKMERGESYNCS'), ('ADDIDENTIFIERSFROM'))
SELECT d.key, k FROM dataset d, jsonb_object_keys(d.settings) k
WHERE upper(regexp_replace(k, '[. _-]', '', 'g')) NOT IN (SELECT n FROM known);

WITH known(n) AS (VALUES ('CSVDELIMITER'), ('CSVQUOTE'), ('CSVQUOTEESCAPE'), ('DISTRIBUTIONGAZETTEER'),
  ('NOMENCLATURALCODE'), ('EXTINCT'), ('ENVIRONMENT'), ('REMATCHDECISIONS'), ('LOCKMETADATA'), ('MERGEMETADATA'),
  ('RELEASECONFIG'), ('XRELEASECONFIG'), ('SOURCEMAXCONTAINERAUTHORS'), ('IMPORTFREQUENCY'), ('DATAACCESS'),
  ('DATAFORMAT'), ('SYNCSCHEDULER'), ('SYNCSCHEDULERSOURCES'), ('GBIFSYNCLOCK'), ('DOIRESOLUTION'),
  ('EPITHETADDHYPHEN'), ('PREFERNAMEATOMS'), ('DONTINFERRANKS'), ('BLOCKMERGESYNCS'), ('ADDIDENTIFIERSFROM'))
UPDATE dataset d SET settings = d.settings - ARRAY(
    SELECT k FROM jsonb_object_keys(d.settings) k WHERE upper(regexp_replace(k, '[. _-]', '', 'g')) NOT IN (SELECT n FROM known)
  )
WHERE EXISTS (
  SELECT 1 FROM jsonb_object_keys(d.settings) k WHERE upper(regexp_replace(k, '[. _-]', '', 'g')) NOT IN (SELECT n FROM known)
);
```

Step 2, once the old app is gone.
```sql
ALTER TABLE sector
  DROP COLUMN authorship_update,
  DROP COLUMN code,
  DROP COLUMN ranks,
  DROP COLUMN entities,
  DROP COLUMN name_types,
  DROP COLUMN name_status_exclusion,
  DROP COLUMN taxonomic_status_exclusion,
  DROP COLUMN extinct_filter,
  DROP COLUMN name_filter,
  DROP COLUMN copy_according_to,
  DROP COLUMN remove_ordinals,
  DROP COLUMN create_implicit_names,
  DROP COLUMN issue_exclusion,
  DROP COLUMN blocked_names,
  DROP COLUMN blocked_name_patterns;
DROP TYPE SECTOR_AUTHORSHIPUPDATE;
```

#### 2026-12-04 deploy history
The rw server records itself in `deploy` at the start-all of a blue-green deploy, and `GET /version/history` serves
the table, see `docs/2026-12-04-deploy-history.md`. Create it before the deploy, so the deploy that introduces it
records itself. An app without the table only logs a warning. All times are UTC. taxon-ws does not touch it.
```sql
CREATE TABLE deploy (
  id SERIAL PRIMARY KEY,
  started TIMESTAMP WITHOUT TIME ZONE NOT NULL DEFAULT (now() AT TIME ZONE 'UTC'),
  commit_id TEXT NOT NULL,
  commit_time TIMESTAMP WITHOUT TIME ZONE,
  build_version TEXT
);
CREATE INDEX ON deploy (started);
```
Backfill, prod only: the deploys from 2026-08-20, the first since the oldest snapshot Nexus still has (2026-08-18), to
2026-12-03. They come from the start-all calls in `api_logs`, the snapshot each deploy downloaded, and the commit in
that snapshot's `git.properties`; a redeploy of the running commit is left out, as the app would not record it either.
It can run before or after the deploy, as the history is read ordered by `started`. A deploy after 2026-12-03 that
precedes this change records nothing, add it from `api_logs` and Jenkins.
```sql
INSERT INTO deploy (started, commit_id, commit_time, build_version) VALUES
  ('2026-08-20 19:37:38', '02776acf8b3405dde608b05111d048f05b51e4e7', '2026-08-20 16:35:46', '1.4.1-SNAPSHOT'),
  ('2026-08-21 08:42:44', '010faed28206a4111953ebabb897219a4a21070f', '2026-08-21 03:04:07', '1.4.1-SNAPSHOT'),
  ('2026-08-21 15:26:54', '8bfd913c0ab083c16a45a58332d34b250f2c316d', '2026-08-21 13:49:18', '1.4.2-SNAPSHOT'),
  ('2026-08-24 14:07:26', '37d9913b4a23849fb5e3ea04f1d793b9ef011590', '2026-08-22 10:39:11', '1.4.2-SNAPSHOT'),
  ('2026-08-24 17:13:36', 'c446e37b11b301329a1c3747ad08013513dc24ed', '2026-08-24 14:59:07', '1.4.2-SNAPSHOT'),
  ('2026-08-25 23:37:08', '45a0adfef45f6acf66e306b83fcf54b92bce86d1', '2026-08-25 15:20:24', '1.5.1-SNAPSHOT'),
  ('2026-08-26 00:15:13', '336b3ba242ce040f87e964ba0b6fea6b108b5436', '2026-08-26 00:09:14', '1.5.1-SNAPSHOT'),
  ('2026-08-27 08:02:49', '8407a44b3bad7e7a8e6a8d4505026fad91276f32', '2026-08-27 02:28:11', '1.5.1-SNAPSHOT'),
  ('2026-08-27 09:00:58', '83f4f877c7d00b60e789579219732a6fc98a93c7', '2026-08-27 08:33:44', '1.5.1-SNAPSHOT'),
  ('2026-08-31 14:17:18', '3e35743dd177b6d80f9b8f8088671545c3c75fb8', '2026-08-31 09:22:08', '1.5.2-SNAPSHOT'),
  ('2026-09-01 14:48:05', 'feba46c95c428b70abd916d24893c61513ee2eac', '2026-09-01 10:25:20', '1.5.2-SNAPSHOT'),
  ('2026-09-01 18:33:25', '2936effe65fa84db27afef49236be7fc07154c61', '2026-09-01 18:27:12', '1.5.2-SNAPSHOT'),
  ('2026-09-02 15:55:53', 'c192d033b8bcf577ec8d4f92e1e5397c4b679992', '2026-09-02 11:02:54', '1.5.2-SNAPSHOT'),
  ('2026-09-03 10:38:49', '92b1bd9c6c56c693b0a40fecb112dc2d910fcfb1', '2026-09-03 07:04:36', '1.5.2-SNAPSHOT'),
  ('2026-09-04 13:13:34', 'cc7b7668bfde9a1df470b3d1057fa8a66975e89a', '2026-09-03 14:25:53', '1.5.2-SNAPSHOT'),
  ('2026-09-07 09:56:42', 'f34a844113b7c61c8ae114eb707f62c3b6b43f8f', '2026-09-07 09:13:57', '1.5.2-SNAPSHOT'),
  ('2026-09-07 20:43:55', '3ca2a60e0d09eb9d6f39eebd1cfe1ab2afd7db7c', '2026-09-07 20:00:55', '1.5.2-SNAPSHOT'),
  ('2026-09-08 10:41:40', '307cb81aa00536ad5280519e8df5546e1bc5dd95', '2026-09-08 10:22:20', '1.5.2-SNAPSHOT'),
  ('2026-09-09 12:29:19', '5c85a915319cdb28d30e2ea4c372d12b64bfdc2f', '2026-09-09 11:48:03', '1.5.3-SNAPSHOT'),
  ('2026-09-09 15:59:26', 'cb04a6f9f1f7587e12a517700498706288103dd5', '2026-09-09 15:54:06', '1.5.3-SNAPSHOT'),
  ('2026-09-10 14:19:41', '56a1a031f599d18efcec214d8ffa0ef4bd8bd0e5', '2026-09-10 13:36:32', '1.5.3-SNAPSHOT'),
  ('2026-09-10 16:31:01', '7fef8814c157b5d427bab16c312fa4de709b0fac', '2026-09-10 16:23:39', '1.5.3-SNAPSHOT'),
  ('2026-09-10 17:48:39', '9d23dd3870b6acab3727c31e23c16d6ec714eab9', '2026-09-10 17:40:16', '1.5.3-SNAPSHOT'),
  ('2026-09-16 15:16:01', '4ecb24982251162f4a5f3bb7b83578977817c329', '2026-09-16 09:52:12', '1.5.3-SNAPSHOT'),
  ('2026-09-16 16:20:01', '1635c19247243f8508bbaf86842488d5b62fc771', '2026-09-16 15:49:33', '1.5.3-SNAPSHOT'),
  ('2026-09-18 13:54:41', '87916afa6155b9fccc19a1cb265affd342907a63', '2026-09-18 09:24:03', '1.5.3-SNAPSHOT'),
  ('2026-09-18 14:36:29', '3d864637028b8d1c11f89c12c41879aa297df8b2', '2026-09-18 14:14:06', '1.5.3-SNAPSHOT'),
  ('2026-09-18 17:37:15', '924c2a8d5364d7361cbbac0295c0236907cc88c1', '2026-09-18 16:36:24', '1.5.3-SNAPSHOT'),
  ('2026-09-22 19:36:07', '2ccfc5cc31108a86a3455350d72067dfd57dd9d6', '2026-09-22 12:08:36', '1.5.3-SNAPSHOT'),
  ('2026-09-22 20:02:33', '298430e61157acf93f0d8ec72fb99642c0513ce3', '2026-09-22 19:58:06', '1.5.3-SNAPSHOT'),
  ('2026-09-23 09:07:49', '4ca241de279eed35a215582feac42751b6db1c85', '2026-09-23 09:01:56', '1.5.3-SNAPSHOT'),
  ('2026-09-25 15:42:48', '68b294a7f4e64a376b69e7bfcd106f5c489881b2', '2026-09-25 15:29:08', '1.5.3-SNAPSHOT'),
  ('2026-10-05 09:59:43', 'a71e9871f50650213dfa28a078879bfac74a0da6', '2026-10-05 08:16:18', '1.5.4-SNAPSHOT'),
  ('2026-10-05 12:02:44', 'c988b17b4cb0fad79cfba0062198f9df7ba813e0', '2026-10-05 11:54:30', '1.5.4-SNAPSHOT'),
  ('2026-10-07 10:42:24', '4939ec1a2b7159ea6b3b97e43a2921085eecb7f4', '2026-10-07 09:29:22', '1.5.4-SNAPSHOT'),
  ('2026-10-09 00:34:40', 'f092984fb6fbe188d61f93299b0e7ec91ab52e30', '2026-10-08 19:03:15', '1.6.0-SNAPSHOT'),
  ('2026-10-09 05:39:44', '1e853c739eeae90322c779e9e330b5751d2cc531', '2026-10-09 01:45:54', '1.6.0-SNAPSHOT'),
  ('2026-10-12 07:47:28', '322768e66f81d6285fc6eddedccfb6fac2036b1a', '2026-10-11 23:03:22', '1.6.0-SNAPSHOT'),
  ('2026-10-12 08:08:16', '4dea720a4c8bf4125970e2fc2dcb4b4794ed4153', '2026-10-12 07:58:59', '1.6.0-SNAPSHOT'),
  ('2026-10-12 11:09:28', 'acb31020aa2c408874c57d9df42f9913bc9619af', '2026-10-12 10:35:28', '1.6.0-SNAPSHOT'),
  ('2026-10-12 21:05:48', '665a912792bd8114dc52204965969381a80a9b1f', '2026-10-12 20:03:27', '1.6.0-SNAPSHOT'),
  ('2026-10-12 21:17:30', '5b1866ea109da84c9beacc167a5c9ecd997cc3bb', '2026-10-12 21:06:32', '1.6.0-SNAPSHOT'),
  ('2026-10-13 10:33:29', '17fc9a37fd20d56c9a04ef76e39abd934a5b58dc', '2026-10-13 10:23:03', '1.6.0-SNAPSHOT'),
  ('2026-10-16 14:53:33', 'f77f79cb5ad98ed03059a6fb9271e5f5a31d11ce', '2026-10-16 02:08:34', '1.7.0-SNAPSHOT'),
  ('2026-10-21 12:46:16', '884eae3e5e7943bf187144cab513632c44cf9d70', '2026-10-21 11:12:57', '1.7.0-SNAPSHOT'),
  ('2026-10-22 14:02:03', 'd23d58b64c8c57ed58a7230eb0e1b05b2a56ee80', '2026-10-22 13:13:19', '1.7.0-SNAPSHOT'),
  ('2026-10-23 19:15:15', '3250d1e8e93afabb9795ec4e120b81275bc9695d', '2026-10-23 19:04:04', '1.7.0-SNAPSHOT'),
  ('2026-10-23 20:00:28', '81055c7037a74eedd3a9e5667c5011f25e815e52', '2026-10-23 19:29:04', '1.7.0-SNAPSHOT'),
  ('2026-10-30 16:41:34', '0a76374d4e9bd03ae770e0296c6d3745bee84862', '2026-10-30 13:15:30', '1.7.0-SNAPSHOT'),
  ('2026-10-30 17:05:51', '22da51c59eb59eccaaef321eda722d94a68b9809', '2026-10-30 17:00:54', '1.7.0-SNAPSHOT'),
  ('2026-11-02 11:34:54', 'e8c24142f1af03f25ad1fd013f6e03d2bf1817ac', '2026-11-02 00:48:05', '1.7.0-SNAPSHOT'),
  ('2026-11-05 07:52:19', 'e0a9933b11f7f2e41c5373026e5bd64cbe0033dc', '2026-11-03 17:02:45', '1.7.0-SNAPSHOT'),
  ('2026-11-06 17:04:55', 'c66e03f8b97996dd21a188e12568c3216b9d6899', '2026-11-06 15:50:52', '1.7.0-SNAPSHOT'),
  ('2026-11-06 18:08:56', 'aef21ac1badb58d48b917d8118930e4bd30f49e2', '2026-11-06 17:56:27', '1.7.0-SNAPSHOT'),
  ('2026-11-06 19:53:42', '292e8ac3b93b2443a99d14ac18d8cdaf33d322fc', '2026-11-06 19:27:39', '1.7.0-SNAPSHOT'),
  ('2026-11-06 20:54:57', '12b58ac07ffc2d282af01de3e822704ae5cf27bd', '2026-11-06 20:38:12', '1.7.0-SNAPSHOT'),
  ('2026-11-09 10:25:11', '758ba27a72e7d9c95c810c343fc0ca949adadc2f', '2026-11-09 09:42:43', '1.7.0-SNAPSHOT'),
  ('2026-11-10 11:55:43', '429fa0dbf246997320e8f3e39452745539f2ff93', '2026-11-09 20:39:32', '1.7.0-SNAPSHOT'),
  ('2026-11-10 13:47:41', '7483dcb9e66bf97ca70f0a344975d5cb4be10e5e', '2026-11-10 13:43:24', '1.7.0-SNAPSHOT'),
  ('2026-11-10 16:30:30', '53dbdb7a08fe7d031d34ab7b800c6b2e84907c11', '2026-11-10 15:10:17', '1.7.0-SNAPSHOT'),
  ('2026-11-11 10:33:50', '80b7a9eccc1f38e0d7c7497ea3c2fe3b48c007aa', '2026-11-11 09:20:24', '1.7.0-SNAPSHOT'),
  ('2026-11-16 21:21:54', 'a8e5665f9110d8bfaa20f3a7c4d6da642ce8a1e7', '2026-11-16 20:25:19', '1.7.1-SNAPSHOT'),
  ('2026-11-17 07:25:01', '0de79e16df795df4b763952ca549de229b12a777', '2026-11-16 23:07:22', '1.7.1-SNAPSHOT'),
  ('2026-11-17 12:56:19', 'c9ace96905bd24b39f0f254b308038f719ca4569', '2026-11-17 12:51:54', '1.7.1-SNAPSHOT'),
  ('2026-11-17 13:43:42', '54131d6d6fa858e81437a4cbf7963cd829e10aae', '2026-11-17 13:38:31', '1.7.1-SNAPSHOT'),
  ('2026-11-19 13:52:05', '89cfdeaadd43e259b2e32d0c717e89c39b0e8e10', '2026-11-19 13:44:52', '1.7.2-SNAPSHOT'),
  ('2026-11-19 15:43:32', '4fb7421fade73a73cc56e17fa02df0a0afce6132', '2026-11-19 15:12:52', '1.7.2-SNAPSHOT'),
  ('2026-11-19 19:09:16', '3b09190b7460c84649b2efed585f245c614fde30', '2026-11-19 18:59:06', '1.7.2-SNAPSHOT'),
  ('2026-11-24 09:29:58', 'e901c7c304e6b4217bb6a02576121c4c2388cdb4', '2026-11-24 07:02:59', '1.7.2-SNAPSHOT'),
  ('2026-11-27 13:03:55', '3d8e1a917cff4940f753e1079fc7f9d8959875e5', '2026-11-26 17:15:32', '1.7.2-SNAPSHOT'),
  ('2026-11-30 13:41:10', 'e30092af75994b718ca953a453b3c717a99b84bd', '2026-11-29 00:10:14', '1.7.3-SNAPSHOT'),
  ('2026-11-30 21:58:41', 'e7006e593af281c5b89d39625223666e8b1e0730', '2026-11-30 16:30:26', '1.7.3-SNAPSHOT'),
  ('2026-12-03 09:36:34', '29eb2eb5ae369e4b8906cd14c4418ecd16f1fd61', '2026-12-03 09:31:18', '1.7.3-SNAPSHOT'),
  ('2026-12-03 11:43:41', '02b7b245bb5d99a90fd96123f303b29041bc0dd4', '2026-12-03 09:43:55', '1.7.4-SNAPSHOT'),
  ('2026-12-03 15:03:45', 'd8ef58397b2f5c29f047e2e0d817191295ef27df', '2026-12-03 12:32:59', '1.7.4-SNAPSHOT');
```

#### 2026-12-03 TaxGroup Crustacean renamed to Crustaceans
Every other group is named in the plural. The API keeps accepting `Crustacean` in any case as a `@JsonAlias` of
`Crustaceans`, and so does the dataset type handler reading pg, so the new app reads both spellings, while an old app
cannot read `Crustaceans`. Order per environment: deploy the backend, deploy taxon-ws bumped to the same CLB version
(it reads `dataset` through `DatasetMapper` and searches the same index), then run both steps below right after the
switch. Until the rename, writes of the new value fail: the dataset group scope set after indexing and dataset searches
filtering by `group=crustaceans`.
```sql
ALTER TYPE TAXGROUP RENAME VALUE 'Crustacean' TO 'Crustaceans';
```
The name usage index stores the group by its name. Rewrite the group of the crustacean documents in place instead of
reindexing, which runs as a task in the background. Until it is done, searches filtering by the group miss the
documents not yet rewritten and their facet bucket is dropped, while reading them works.
```bash
curl -H "Content-Type: application/json" -X POST \
  "$ES/$INDEX/_update_by_query?conflicts=proceed&slices=auto&wait_for_completion=false" -d'
{
  "query": {"term": {"group": "Crustacean"}},
  "script": {"lang": "painless", "source": "ctx._source.group = \"Crustaceans\""}
}'
curl "$ES/_tasks/<task id from the answer>"
curl "$ES/$INDEX/_count?q=group:Crustacean"   # 0 once done
```

#### 2026-11-26 genus of infrageneric names from the classification
The importer gives an infrageneric name without a genus the genus of its classification and flags it, see
checklistbank#1763. Run before the deploy. Existing names only change on re-import.
```sql
ALTER TYPE ISSUE ADD VALUE 'GENUS_FROM_CLASSIFICATION';
```

#### 2026-11-17 hybrid formulas rematched
No DDL. The names index key of a hybrid formula keeps its cross now, "Corvus corone x cornix" used to share the entry of
the trinomial Corvus corone cornix (checklistbank#1755). Existing formulas keep their old entry until rematched, so after
the deploy drop their matches and let the missing-only rematch give them their own entries. It also publishes
DatasetDataChanged for every dataset it touched, which rebuilds their matchers. The archive has to be rematched before
the next release, or its formulas cannot hand their ids on.
```sql
DELETE FROM name_match nm USING name n
  WHERE nm.dataset_key = n.dataset_key AND nm.name_id = n.id AND n.type = 'FORMULA';
DELETE FROM name_usage_archive_match m USING name_usage_archive a
  WHERE m.dataset_key = a.dataset_key AND m.usage_id = a.id AND a.n_type = 'FORMULA';
```
then `POST /admin/rematch/missing` on the rw server.
On prod that rematch failed on 2026-11-24 after 4 minutes (`temporary file size exceeds temp_file_limit`): it searched
the whole `name` table for names without a match in one query and never reached the archive, so the next base release
(667) skipped 12,154 archived formula ids. `/admin/rematch/missing` now goes dataset by dataset and carries on past a
failing one. To repair the COL archive alone run `POST /admin/rematch?datasetKey=3&missingOnly=true`, which also
matches the missing archived names of the project, then check that this is close to 0:
```sql
SELECT count(*) FROM name_usage_archive a WHERE a.dataset_key = 3 AND NOT EXISTS
  (SELECT 1 FROM name_usage_archive_match m WHERE m.dataset_key = 3 AND m.usage_id = a.id);
```

#### 2026-11-17 leftovers of earlier migrations removed
Building the release bundle of COL26.10 XR copies prod data into a database made from dbschema.sql, which found
columns earlier migrations left behind on prod: the old release keys of the archive, whose 2025-08-15 migration copied
them into `release_keys` but never dropped them, and `distribution.status` (see the enum entry below).
A column diff against a database built from dbschema.sql showed no other difference. Done already.
```sql
SELECT count(*) FROM name_usage_archive WHERE release_keys IS NULL; -- 0
ALTER TABLE name_usage_archive DROP COLUMN first_release_key, DROP COLUMN last_release_key;
```

#### 2026-11-17 enum types named as generated
The enum types of dbschema.sql are the output of `PrintPgEnumSql.pgEnumSql()`, and `PgSetupRuleTest.pgEnums` checks
them against the java enums. Two hand written types did not follow the generated names and were therefore not
covered: `TABFORMAT` for `TabularFormat` and `SECTOR_AUTHORSHIP_UPDATE` for `Sector.AuthorshipUpdate`. `GAZETTEER`
fell out of the generator when `Gazetteer` moved into the `vocab.area` subpackage. All three are generated again.
The renames only change the type names, the columns keep their data. The mappers cast to the new names, so run this
when the new app takes over - in between, creating exports and saving sectors fail on the old app's casts.
`DISTRIBUTIONSTATUS` was meant to be dropped with `distribution.status` in 2025 and was still on prod until today.
```sql
ALTER TYPE TABFORMAT RENAME TO TABULARFORMAT;
ALTER TYPE SECTOR_AUTHORSHIP_UPDATE RENAME TO SECTOR_AUTHORSHIPUPDATE;
-- done 2026-11-17 already
ALTER TABLE distribution DROP COLUMN status;
DROP TYPE DISTRIBUTIONSTATUS;
```

#### 2026-11-11 GBIF registration of ChecklistBank datasets
ChecklistBank registers external datasets in the GBIF registry itself (#1438). The single per user organisation
right `publisher` is split into `org_editor` (edit all external datasets of the organisation, what `publisher` meant)
and `org_publisher` (register your own datasets under the organisation). Run the first block before the deploy, the
old app still reads `publisher` until it is stopped, and drop the old column once it is gone.
Also run before the deploy, taxon-ws shares the db but reads neither table.
```sql
ALTER TABLE "user" ADD COLUMN org_editor UUID[];
ALTER TABLE "user" ADD COLUMN org_publisher UUID[];
UPDATE "user" SET org_editor = publisher WHERE publisher IS NOT NULL;
ALTER TYPE OUTBOXTYPE ADD VALUE 'GBIF_REGISTRY';

CREATE TABLE gbif_registration (
  dataset_key INTEGER PRIMARY KEY REFERENCES dataset,
  gbif_key UUID NOT NULL UNIQUE,
  created_by INTEGER NOT NULL,
  created TIMESTAMP WITHOUT TIME ZONE NOT NULL DEFAULT now()
);
```
After the deploy, once the old apps are stopped:
```sql
ALTER TABLE "user" DROP COLUMN publisher;
```

#### 2026-11-09 durable outbox commands
DOI changes, sector deletions and the work of publishing a release no longer travel over the Chronicle event queue,
which lost them whenever no app was listening, e.g. between stop-all and start-all of a deploy, and ran them on both
apps of a deploy. They are now rows of the outbox table, written in the transaction of the change and run once by the
Outbox component. Run before the deploy, taxon-ws shares the db.
```sql
CREATE TYPE OUTBOXSTATUS AS ENUM ('PENDING', 'RUNNING', 'FAILED');
CREATE TYPE OUTBOXTYPE AS ENUM ('DOI', 'SECTOR_DELETE', 'RELEASE_PUBLISHED');

CREATE TABLE outbox (
  id BIGSERIAL PRIMARY KEY,
  type OUTBOXTYPE NOT NULL,
  key TEXT NOT NULL,
  params JSONB NOT NULL DEFAULT '{}',
  status OUTBOXSTATUS NOT NULL DEFAULT 'PENDING',
  due TIMESTAMP WITHOUT TIME ZONE NOT NULL DEFAULT now(),
  version INTEGER NOT NULL DEFAULT 0,
  attempts INTEGER NOT NULL DEFAULT 0,
  last_error TEXT,
  claimed_by TEXT,
  created_by INTEGER NOT NULL,
  created TIMESTAMP WITHOUT TIME ZONE NOT NULL DEFAULT now(),
  modified TIMESTAMP WITHOUT TIME ZONE NOT NULL DEFAULT now(),
  UNIQUE (type, key)
);
CREATE INDEX ON outbox (due) WHERE status = 'PENDING';
```

#### 2026-11-09 absent distributions
Distribution records stating absence (occurrenceStatus absent, excluded, not present...) are no longer imported as
distributions but flagged on their verbatim record. Run before the deploy. Existing absent rows only go on re-import.
```sql
ALTER TYPE ISSUE ADD VALUE 'DISTRIBUTION_ABSENT';
```

#### 2026-10-30 new Costello Marine Realms Gazetteer
```sql
ALTER TYPE GAZETTEER ADD VALUE 'COSTELLO' AFTER 'GI';
```

#### 2026-10-30 source contributions and finer publishedIn credits
A source merged into a release is now credited separately for the reference, the page and the page link of a name, and
what it gave to records of other sources is stored per release, as source metrics only counted records a sector owns:
BHL showed no names although it gave 324,695 usages of COL26.10 XR their page link.
Run before the deploy, taxon-ws shares the db. Rows written so far keep their PUBLISHED_IN, which then covers all three.
```sql
ALTER TYPE INFOGROUP ADD VALUE 'PUBLISHED_IN_PAGE';
ALTER TYPE INFOGROUP ADD VALUE 'PUBLISHED_IN_PAGE_LINK';

CREATE TABLE dataset_source_contribution (
  dataset_key INTEGER NOT NULL REFERENCES dataset,
  source_dataset_key INTEGER NOT NULL REFERENCES dataset,
  enriched INTEGER NOT NULL,
  by_info HSTORE NOT NULL,
  PRIMARY KEY (dataset_key, source_dataset_key)
);
```
Run once after the deploy and off peak, it scans the secondary sources of all releases. New releases snapshot their own.
```sql
INSERT INTO dataset_source_contribution (dataset_key, source_dataset_key, enriched, by_info)
SELECT e.dataset_key, e.source_dataset_key, e.enriched, hstore(array_agg(c.type::text), array_agg(c.cnt::text))
FROM (
    SELECT dataset_key, source_dataset_key, count(DISTINCT verbatim_source_key) AS enriched
    FROM verbatim_source_secondary
    WHERE source_dataset_key IS NOT NULL
    GROUP BY 1, 2
  ) e
  JOIN (
    SELECT dataset_key, source_dataset_key, type, count(*) AS cnt
    FROM verbatim_source_secondary
    WHERE source_dataset_key IS NOT NULL
    GROUP BY 1, 2, 3
  ) c ON c.dataset_key = e.dataset_key AND c.source_dataset_key = e.source_dataset_key
  JOIN dataset r ON r.key = e.dataset_key AND r.origin IN ('RELEASE', 'XRELEASE')
  JOIN dataset src ON src.key = e.source_dataset_key
GROUP BY e.dataset_key, e.source_dataset_key, e.enriched
ON CONFLICT DO NOTHING;
```

#### 2026-10-29 name relation conflicts
Two new issues for name relations that contradict each other or merely repeat another one, e.g. WoRMS relating a
misspelling both as basionym and as spelling correction: https://github.com/CatalogueOfLife/data/issues/1815
Imports only flag them, extended releases drop the relation that does not fit the names.
Run before the deploy, taxon-ws shares the db. Sources only get the issues once re-imported.
```sql
ALTER TYPE ISSUE ADD VALUE 'NAME_RELATION_CONFLICT';
ALTER TYPE ISSUE ADD VALUE 'NAME_RELATION_REDUNDANT';
```

#### 2026-10-23 new validation issues
Six new issues flagged on import, in releases and project validation:
duplicate accepted names (#1218), homotypic names outside the synonymy (#1158), inconsistent extinct flags (#1349),
unusually long values (#1233), DOIs embedded in references (#1159) and ambiguous red list status (#1480).
Run before the deploy, taxon-ws shares the db. Existing data only gets the issues once re-imported, released or validated.
```sql
ALTER TYPE ISSUE ADD VALUE 'DUPLICATE_ACCEPTED_NAME';
ALTER TYPE ISSUE ADD VALUE 'HOMOTYPIC_NAME_OUTSIDE_SYNONYMY';
ALTER TYPE ISSUE ADD VALUE 'EXTINCT_INCONSISTENT';
ALTER TYPE ISSUE ADD VALUE 'UNUSUAL_VALUE_LENGTH';
ALTER TYPE ISSUE ADD VALUE 'EMBEDDED_DOI';
ALTER TYPE ISSUE ADD VALUE 'REDLIST_STATUS_AMBIGUOUS';
```

#### 2026-10-23 taxonomic status exclusion on sectors
A new sector setting excludes usages by their taxonomic status from a sync, e.g. misapplied names:
https://github.com/CatalogueOfLife/checklistbank/issues/1685
Sector profiles keep it in their settings JSON and need no change. Run before the deploy, the old app ignores the column.
```sql
ALTER TABLE sector ADD COLUMN taxonomic_status_exclusion TAXONOMICSTATUS[] DEFAULT NULL;
```

#### 2026-10-20 nomenclatural status for misspellings
Incorrect spellings and orthographic variants get their own status instead of the broad NOT_ESTABLISHED, so they can
be told apart from homotypic synonyms and are never chosen as the original name of a homotypic group:
https://github.com/CatalogueOfLife/backend/issues/1662
Spelling corrections between names that differ in far more than their spelling are dropped on import and flagged.
Run before the deploy, taxon-ws shares the db. Existing names only get the status once their dataset is re-imported.
```sql
ALTER TYPE NOMSTATUS ADD VALUE 'ORTHOGRAPHIC_VARIANT';
ALTER TYPE ISSUE ADD VALUE 'SPELLING_CORRECTION_IMPLAUSIBLE';
```

#### 2026-10-20 graft-chimaera flag on names
name-parser 6.0 flags a graft-chimaera (`+Crataegomespilus`) with `graftChimaera` instead of notho GENERIC, so names
keep the `+` marker only if the flag is stored. Run before the deploy, taxon-ws shares the db. Existing graft-chimaeras
are only flagged once their dataset is re-imported.
```sql
ALTER TABLE name ADD COLUMN graft_chimaera BOOLEAN DEFAULT FALSE;
ALTER TABLE name_usage_archive ADD COLUMN n_graft_chimaera BOOLEAN DEFAULT FALSE;
```

#### 2026-10-16 empty author lists are stored as NULL
Names wrote an empty `TEXT[]` for every author list without authors, about 16 bytes per column and row where a NULL
costs a bit in the null bitmap. Ex authors in particular are rarely used: https://github.com/CatalogueOfLife/backend/issues/1664
The app now writes NULL for empty lists and reads NULL and `'{}'` alike, so this can run before or after the deploy.
Names written through the app from now on carry NULL, while releases copy their names in SQL and keep what the
project has.
```sql
ALTER TABLE name
  ALTER COLUMN basionym_authors DROP DEFAULT,
  ALTER COLUMN basionym_ex_authors DROP DEFAULT,
  ALTER COLUMN combination_authors DROP DEFAULT,
  ALTER COLUMN combination_ex_authors DROP DEFAULT;
ALTER TABLE name_usage_archive
  ALTER COLUMN n_basionym_authors DROP DEFAULT,
  ALTER COLUMN n_basionym_ex_authors DROP DEFAULT,
  ALTER COLUMN n_combination_authors DROP DEFAULT,
  ALTER COLUMN n_combination_ex_authors DROP DEFAULT;
```
Optional backfill, one partition at a time and off peak, as it rewrites nearly every row. A plain `VACUUM` only makes
the space reusable for new rows, `VACUUM FULL` or `pg_repack` returns it to the OS. List the partitions with
`SELECT inhrelid::regclass FROM pg_inherits WHERE inhparent = 'name'::regclass` and run for each:
```sql
UPDATE <partition> SET
  basionym_authors = nullif(basionym_authors, '{}'),
  basionym_ex_authors = nullif(basionym_ex_authors, '{}'),
  combination_authors = nullif(combination_authors, '{}'),
  combination_ex_authors = nullif(combination_ex_authors, '{}')
WHERE basionym_authors = '{}' OR basionym_ex_authors = '{}' OR combination_authors = '{}' OR combination_ex_authors = '{}';
```

#### 2026-10-14 type material typifies several names
A type specimen can typify several names, each with its own type status, as ColDP allows with comma concatenated
`nameID` and `status` values: https://github.com/CatalogueOfLife/backend/issues/1645
The name links and their status move from `type_material` into the new partitioned `type_material_name` table.
Two steps, as the old and the new app run side by side during a deploy.

**1. Before the deploy.** Creates the link table with as many hash partitions as `type_material` has and copies the
existing links. The old app keeps writing `type_material.name_id` and never sees the new table. `name_id` loses its
NOT NULL here, as the new app inserts type material without it until step 2 drops the column.
The foreign keys and the name index are only added after the copy: checked per row, the millions of links take hours
in RI trigger lookups against the partitioned `name` and `type_material`, while `ADD FOREIGN KEY` validates each
partition with a single join. That validation holds a SHARE ROW EXCLUSIVE lock on both, which blocks writes from the
old app for its few minutes. Postgres 17 cannot add a `NOT VALID` foreign key to a partitioned table.
```sql
CREATE TABLE type_material_name (
  dataset_key INTEGER NOT NULL,
  type_material_id TEXT NOT NULL,
  name_id TEXT NOT NULL,
  status TYPESTATUS,
  PRIMARY KEY (dataset_key, type_material_id, name_id)
) PARTITION BY HASH (dataset_key);
DO $$
DECLARE
  num INTEGER := (SELECT count(*) FROM pg_inherits WHERE inhparent = 'type_material'::regclass);
BEGIN
  FOR i IN 0..num-1 LOOP
    EXECUTE format('CREATE TABLE type_material_name_mod%s PARTITION OF type_material_name FOR VALUES WITH (modulus %s, remainder %s)', i, num, i);
  END LOOP;
END $$;
ALTER TABLE type_material ALTER COLUMN name_id DROP NOT NULL;

INSERT INTO type_material_name (dataset_key, type_material_id, name_id, status)
SELECT dataset_key, id, name_id, status FROM type_material;

CREATE INDEX ON type_material_name (dataset_key, name_id);
ALTER TABLE type_material_name ADD FOREIGN KEY (dataset_key, type_material_id) REFERENCES type_material ON DELETE CASCADE;
ALTER TABLE type_material_name ADD FOREIGN KEY (dataset_key, name_id) REFERENCES name DEFERRABLE INITIALLY DEFERRED;
```

**2. After the deploy**, once the old app is gone. Copies the links the old app wrote since step 1, then drops the
old columns, which the new app neither reads nor writes. Type material the old app deleted in between takes its links
with it through the cascade.
```sql
INSERT INTO type_material_name (dataset_key, type_material_id, name_id, status)
SELECT dataset_key, id, name_id, status FROM type_material
ON CONFLICT DO NOTHING;
ALTER TABLE type_material DROP COLUMN name_id, DROP COLUMN status;
```
Existing copies of one specimen made per name are not merged; a re-import of a source that concatenates its name ids
yields one specimen with all its names.

#### 2026-10-12 placement conflict issue
Imports flag accepted genera whose placement contradicts every genus of that name in the COL base release, e.g. a
fungus filed under the plant family of its host, and the extended release merge no longer trusts their placement:
https://github.com/CatalogueOfLife/backend/issues/1608
Run before the deploy, the new app writes the value on its first import.
```sql
ALTER TYPE ISSUE ADD VALUE 'PLACEMENT_CONFLICT';
```

#### 2026-10-12 decision subjects carry their parent
A decision rematch after a source changed its ids moved a block made for a stray onto the real homonym, as the UI
never sent the subject's parent: https://github.com/CatalogueOfLife/backend/issues/1639
New decisions copy their subject, parent name included, from the usage. This backfills the parent name and a missing
authorship of existing decisions whose subject still resolves to a usage of the same name. Run after the deploy:
the old app compares the parent strictly to the direct parent and would break decisions on the next re-import of a
source that inserted a rank level.
```sql
UPDATE decision d SET
  subject_parent = pn.scientific_name,
  subject_authorship = coalesce(d.subject_authorship, n.authorship)
FROM name_usage u
  JOIN name n ON n.dataset_key=u.dataset_key AND n.id=u.name_id
  JOIN name_usage p ON p.dataset_key=u.dataset_key AND p.id=u.parent_id
  JOIN name pn ON pn.dataset_key=p.dataset_key AND pn.id=p.name_id
WHERE u.dataset_key=d.subject_dataset_key AND u.id=d.subject_id
  AND d.subject_parent IS NULL
  AND lower(n.scientific_name) = lower(d.subject_name);
```

#### 2026-10-12 col may set session_replication_role
`DatasetDao.deleteData` deletes a dataset from all partitioned tables with `session_replication_role = replica`,
skipping the per row foreign key checks. They picked the wrong index over the dead rows of already deleted children
and stalled the re-imports of WFO (44h) and Wikidata (2 weeks projected). Without the grant the deletes run with
checks as before and log a warning, so it can be run before or after the deploy. Run as superuser on prod and test.
It also lets the repartition command run without temporary superuser rights.
```sql
GRANT SET ON PARAMETER session_replication_role TO col;
```

#### 2026-10-12 issue for an inferred nomenclatural code
Names whose code neither their record nor the dataset gave are flagged with a new INFO issue,
see https://github.com/CatalogueOfLife/backend/issues/1624. Run before the deploy.
```sql
ALTER TYPE ISSUE ADD VALUE 'NOMENCLATURAL_CODE_INFERRED';
```

#### 2026-10-11 bracketed authorship years
name-parser-api 5.4 flags a year given in square brackets (`Authorship.bracketedYear`), a year known only from
evidence outside the work: "Toleria aegerides (Strand, [1916])". The year itself stays plain, the flag brings the
brackets back in the label. Run before the deploy, like the still pending 2026-10-07 change it can go together with:
the old app's column lists ignore the new columns, and a constant default only touches the catalog. No backfill - rows
get the flag when their dataset is re-imported or re-synced.
```sql
ALTER TABLE name
  ADD COLUMN basionym_bracketed_year BOOLEAN NOT NULL DEFAULT FALSE,
  ADD COLUMN combination_bracketed_year BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE name_usage_archive
  ADD COLUMN n_basionym_bracketed_year BOOLEAN NOT NULL DEFAULT FALSE,
  ADD COLUMN n_combination_bracketed_year BOOLEAN NOT NULL DEFAULT FALSE;
```

#### 2026-10-08 exports drop excel, tax groups and truncation
Excel exports are gone, and a classification export always comes with taxonomic groups, so `dataset_export` loses
`excel`, `add_tax_group` and `truncated`, which only the Excel row limit ever filled. Two steps, as the old and the
new app run side by side during a deploy.

**1. Before the deploy.** The new app no longer writes the two NOT NULL flags.
```sql
ALTER TABLE dataset_export
  ALTER COLUMN excel SET DEFAULT FALSE,
  ALTER COLUMN add_tax_group SET DEFAULT FALSE;
```

**2. After the deploy, once the old app is gone.** Without the column the export lookup would hand out an Excel
archive for a TSV request, so the remaining Excel exports are deleted. Remove the zips of the listed keys from the
download directory first, at `<downloadDir>/<first 2 characters of key>/<key>.zip`.
```sql
SELECT de.key FROM dataset_export de JOIN job j ON j.key = de.key WHERE de.excel AND j.result_deleted IS NULL;
UPDATE job SET result_deleted = now()
WHERE result_deleted IS NULL AND key IN (SELECT key FROM dataset_export WHERE excel);
-- also drops the index on (dataset_key, attempt, format, excel, synonyms, min_rank)
ALTER TABLE dataset_export
  DROP COLUMN excel,
  DROP COLUMN add_tax_group,
  DROP COLUMN truncated;
CREATE INDEX ON dataset_export (dataset_key, attempt, format, synonyms, min_rank);
```

#### 2026-10-07 anonymous authorship, basionym sanctioning author
name-parser-api 5.1 flags a name or act published anonymously (`Authorship.anonymous`) instead of keeping an `anon.`
author string, see #1611. name-parser-api 5.2 moves the sanctioning author onto `Authorship`, so a sanctioned
basionym keeps one too: "Merulius lacrimans (Wulfen : Fr.) Schum.". The existing `sanctioning_author` column stays
the combination's. Run before the deploy: the old app's column lists ignore the new columns, and a constant default
only touches the catalog. No backfill - rows get the new values when their dataset is re-imported or re-synced.
```sql
ALTER TABLE name
  ADD COLUMN basionym_anonymous BOOLEAN NOT NULL DEFAULT FALSE,
  ADD COLUMN basionym_sanctioning_author TEXT,
  ADD COLUMN combination_anonymous BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE name_usage_archive
  ADD COLUMN n_basionym_anonymous BOOLEAN NOT NULL DEFAULT FALSE,
  ADD COLUMN n_basionym_sanctioning_author TEXT,
  ADD COLUMN n_combination_anonymous BOOLEAN NOT NULL DEFAULT FALSE;
```

#### 2026-10-05 sector profiles
Sector settings for large groups of sectors, see `docs/SECTOR-SETTINGS.md` and `docs/2026-10-05-sector-profiles.md`.
The new app reads its sector settings from profiles only; the old one keeps reading the dataset settings and the
sector columns. Hence two steps, so that both apps behave the same while they run side by side and a rollback to the
old app stays possible until the second step.

**1. Before the deploy.** Changes nothing for the running app: it ignores the new table and columns.
```sql
ALTER TABLE sector
  ALTER COLUMN authorship_update DROP NOT NULL,
  ALTER COLUMN authorship_update DROP DEFAULT,
  ADD COLUMN copy_according_to BOOLEAN,
  ADD COLUMN remove_ordinals BOOLEAN,
  ADD COLUMN create_implicit_names BOOLEAN,
  ADD COLUMN issue_exclusion ISSUE[],
  ADD COLUMN blocked_names TEXT[],
  ADD COLUMN blocked_name_patterns TEXT[];

-- NONE was only ever the column default. NULL inherits it, and lets a profile set something else.
-- Releases are immutable copies and keep theirs.
UPDATE sector s SET authorship_update = NULL
FROM dataset d
WHERE d.key = s.dataset_key AND d.origin = 'PROJECT' AND s.authorship_update = 'NONE';

-- a release copies its projects profiles with their ids, so an id is only unique together with the dataset key
CREATE TABLE sector_profile (
  id SERIAL,
  dataset_key INTEGER NOT NULL REFERENCES dataset,
  title TEXT NOT NULL,
  description TEXT,
  position INTEGER NOT NULL DEFAULT 0,
  modes SECTOR_MODE[] NOT NULL DEFAULT '{}',
  dataset_types DATASETTYPE[] NOT NULL DEFAULT '{}',
  publisher_keys UUID[] NOT NULL DEFAULT '{}',
  any_sector_publisher BOOLEAN NOT NULL DEFAULT FALSE,
  subject_dataset_keys INTEGER[] NOT NULL DEFAULT '{}',
  sector_keys INTEGER[] NOT NULL DEFAULT '{}',
  settings JSONB NOT NULL DEFAULT '{}',
  created_by INTEGER NOT NULL,
  modified_by INTEGER NOT NULL,
  created TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  modified TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  PRIMARY KEY (dataset_key, id)
);
CREATE INDEX ON sector_profile (dataset_key);

-- the former SECTOR_* settings become a "Project defaults" profile, in every dataset holding them
INSERT INTO sector_profile (dataset_key, title, description, position, settings, created_by, modified_by)
SELECT key, 'Project defaults', 'Migrated from the former SECTOR_* dataset settings', 0,
  jsonb_strip_nulls(jsonb_build_object(
    'ranks', settings -> 'sector ranks',
    'entities', settings -> 'sector entities',
    'nameTypes', settings -> 'sector name types',
    'nameStatusExclusion', settings -> 'sector name status exclusion',
    'copyAccordingTo', settings -> 'sector copy according to',
    'removeOrdinals', settings -> 'sector remove ordinals',
    'createImplicitNames', settings -> 'sector create implicit names'
  )), 0, 0
FROM dataset
WHERE settings ?| ARRAY['sector ranks', 'sector entities', 'sector name types', 'sector name status exclusion',
                        'sector copy according to', 'sector remove ordinals', 'sector create implicit names'];

-- merge sectors always ignored SECTOR_RANKS and merged from family down. Where the project defaults now carry ranks,
-- a merge only profile above them restores that. Without SECTOR_RANKS the built-in merge default does the same already
INSERT INTO sector_profile (dataset_key, title, description, position, modes, settings, created_by, modified_by)
SELECT key, 'Merge ranks', 'Merge sectors ignored the former SECTOR_RANKS dataset setting', 1,
  '{MERGE}'::SECTOR_MODE[], '{"ranks": ["family", "genus", "species", "subspecies", "variety", "form"]}'::JSONB, 0, 0
FROM dataset
WHERE settings ? 'sector ranks';

-- hand curated merge sectors without ranks of their own on a sector publisher's dataset merged from family down.
-- The publisher sectors profile below would narrow them to genus and below, so pin what they had (expected: none or few)
UPDATE sector s SET ranks = '{FAMILY,GENUS,SPECIES,SUBSPECIES,VARIETY,FORM}'
FROM dataset src, sector_publisher sp, dataset prj
WHERE src.key = s.subject_dataset_key
  AND sp.dataset_key = s.dataset_key AND sp.id = src.gbif_publisher_key
  AND prj.key = s.dataset_key AND prj.origin = 'PROJECT'
  AND s.mode = 'MERGE' AND coalesce(cardinality(s.ranks), 0) = 0;

-- one profile supplies the ranks every publisher sector carries a copy of
INSERT INTO sector_profile (dataset_key, title, description, position, modes, any_sector_publisher, settings, created_by, modified_by)
SELECT DISTINCT dataset_key, 'Publisher sectors', 'Merge sectors of the datasets of all sector publishers', 2,
  '{MERGE}'::SECTOR_MODE[], TRUE, '{"ranks": ["genus", "species", "subspecies", "variety", "form"]}'::JSONB, 0, 0
FROM sector_publisher;
```
The name and issue exclusions of the xrelease config (`issueExclusion`, `blockedNames`, `blockedNamePatterns`) moved
into sector profiles too, so they now also apply to attach and union sectors. Before the deploy, turn them into a merge
only "Merge exclusions" profile for every project with an xrelease config. List the projects with
`SELECT key, settings->>'xrelease config' FROM dataset WHERE origin='PROJECT' AND settings ? 'xrelease config'`, then
generate and run the INSERT from each live config. Dollar quoting keeps the backslashes of the patterns intact:
```bash
KEY=3; URL=https://catalogueoflife.github.io/data/xrelease/xrelease-config.yaml
curl -s "$URL" | python3 -c 'import sys,yaml,json; d=yaml.safe_load(sys.stdin); s={k:d[k] for k in ("issueExclusion","blockedNames","blockedNamePatterns") if d.get(k)}; print("INSERT INTO sector_profile (dataset_key,title,description,position,modes,settings,created_by,modified_by) VALUES (%s,$t$Merge exclusions$t$,$t$Moved from the xrelease config$t$,3,$m${MERGE}$m$::SECTOR_MODE[],$json$%s$json$::JSONB,0,0);" % (sys.argv[1], json.dumps(s)) if s else "-- nothing to move")' $KEY
```
The new app ignores the three keys in the config files, so they can be removed there at any time afterwards.

Verify: `SELECT dataset_key, title, settings FROM sector_profile ORDER BY 1, position` lists the migrated profiles.
COL (3) gets "Project defaults" (entities, name types, `createImplicitNames=false`) and "Publisher sectors".

**2. After the switch**, once the new app owns the components (`stop-all` ran on the old one) and no rollback is
planned. The new app does not need this step: it ignores stale settings keys with a warning, and an explicit
GENUS..FORM equals the profile. It only removes what is now duplicated, which makes a rollback to the old app lossy.
```sql
-- the publisher sectors drop their copies of the profile's ranks. Projects only, releases are immutable records.
UPDATE sector s SET ranks = '{}'
FROM dataset src, sector_publisher sp, dataset prj
WHERE src.key = s.subject_dataset_key
  AND sp.dataset_key = s.dataset_key AND sp.id = src.gbif_publisher_key
  AND prj.key = s.dataset_key AND prj.origin = 'PROJECT'
  AND s.mode = 'MERGE'
  AND s.ranks @> '{GENUS,SPECIES,SUBSPECIES,VARIETY,FORM}' AND s.ranks <@ '{GENUS,SPECIES,SUBSPECIES,VARIETY,FORM}';

-- the settings are profiles now
UPDATE dataset SET settings = settings - ARRAY['sector entities', 'sector ranks', 'sector name types', 'sector name status exclusion',
  'sector copy according to', 'sector remove ordinals', 'sector create implicit names']
WHERE settings ?| ARRAY['sector entities', 'sector ranks', 'sector name types', 'sector name status exclusion',
  'sector copy according to', 'sector remove ordinals', 'sector create implicit names'];
```
Verify: `SELECT count(*) FROM dataset WHERE settings ?| ARRAY[...]` returns 0. About 62,332 COL sectors drop their
ranks; the 17 whose publisher is no sector publisher anymore keep theirs.
The extension-only sources (TPL, BHL, IPNI Literature, BioNames) can be grouped in a profile by hand through the API.

#### 2026-10-01 merges fill in missing environments, flag potentially extinct taxa
```sql
ALTER TYPE INFOGROUP ADD VALUE 'ENVIRONMENT';
ALTER TYPE ISSUE ADD VALUE 'POTENTIALLY_EXTINCT';
```
A merge sector now gives an existing taxon the environments and temporal range of a source if it has none,
recorded as an `ENVIRONMENT` or `TEMPORAL_RANGE` secondary source. It never changes the extinct flag, but marks a
taxon a source claims to be extinct with `POTENTIALLY_EXTINCT` for review. Run before the deploy; no backfill,
the next sync or release fills them in.

#### 2026-09-15 record which id superseded a deleted one
```sql
ALTER TABLE name_usage_archive ADD COLUMN superseded_by TEXT;

CREATE TABLE usage_id_superseded (
  dataset_key INTEGER NOT NULL,
  id TEXT NOT NULL,
  superseded_by TEXT NOT NULL,
  PRIMARY KEY (dataset_key, id),
  FOREIGN KEY (dataset_key) REFERENCES dataset ON DELETE CASCADE
);
```
When one name ends up in a release twice and the erroneous duplicate is later removed, the id it had simply
disappeared and every link to it broke. The release now records which id took over, and publishing the release folds
that into `name_usage_archive.superseded_by` so an old id can be resolved to its survivor.

`usage_id_superseded` is keyed by the RELEASE and is staging only: the release writes it while it is built, and
`NameUsageArchiver.archiveRelease` drops it when the release goes public. Redirects are decided by the newest release
generation: only its highest ranked supplying base release and its highest ranked supplying extended release apply
their pairs first, skipping ids another supplying release of that generation carries. A release that is never
published, or is deleted again, therefore leaves no redirect behind on an id that is still live - hence the cascade.
An id a supplying release of the newest generation carries has its `superseded_by` cleared again.

No backfill: the pairing is release time knowledge and cannot be reconstructed from the archive afterwards.

#### 2026-09-15 name usage archive holds the newest version of an id, not the first
No DDL, but a **data refresh per project before its first release after this deploy**, done by an admin job.

`name_usage_archive` only ever inserted an id and then appended release keys to it, so every archived usage carried
the name, authorship, rank, status and classification of the release that first minted its id - for COL often a
decade out of date. That is the snapshot the id provider scores the next release against. Publishing now runs
`NameUsageArchiver.archiveRelease`, which keeps every id at the version of its highest ranked release, see
`docs/2026-09-15-name-usage-archive-migration.md`.

Existing archives are refreshed in place, never deleted: deleting one loses every id only deleted releases carried, and
can start the id sequence below an already published id.

Publish no release during the deploy itself, while the old app's listener still runs the old archiving code. The first
run rewrites most rows in place, which can roughly double the size of the table and its indexes until they are vacuumed,
plus as much WAL to the standby: check the free disk first. It takes hours for COL, whose release jobs wait on the
project lock meanwhile. The projects to refresh:

```sql
SELECT DISTINCT dataset_key FROM name_usage_archive ORDER BY dataset_key;
```

Per project, COL first:

```sql
-- 1. back up the project's archive and the superseded pairs staged for its releases
CREATE TABLE name_usage_archive_bak_3 AS SELECT * FROM name_usage_archive WHERE dataset_key = 3;
CREATE TABLE name_usage_archive_match_bak_3 AS SELECT * FROM name_usage_archive_match WHERE dataset_key = 3;
CREATE TABLE usage_id_superseded_bak_3 AS
  SELECT s.* FROM usage_id_superseded s JOIN dataset d ON d.key = s.dataset_key WHERE d.source_key = 3;
```

2. `POST /admin/archive/refresh?projectKey=3&dryRun=true`, then check the release ranking in the job log and the counts
   in the job's step
3. `POST /admin/archive/refresh?projectKey=3`. Do not publish a release of the project while it runs; if one was
   published meanwhile, run the refresh again after it finished
4. `VACUUM (ANALYZE) name_usage_archive;` and `VACUUM (ANALYZE) name_usage_archive_match;` - the first run rewrites
   most rows
5. before publishing the first release afterwards, diff its created, deleted and resurrected reports against the
   previous attempt
6. once that release looks right, drop the backups:
   `DROP TABLE name_usage_archive_bak_3, name_usage_archive_match_bak_3, usage_id_superseded_bak_3;`

The release start check does not detect an archive that is complete but not refreshed yet, because an archive written
by the old code already carries every release key. Hold every release of a project until its refresh has finished, and
after a failed or cancelled refresh run it again before starting a release.
Do not use deploy's `archive.sh`: the `archive` command refuses a non empty archive, and emptying it first is exactly
what loses ids. Rollback, with releases and publishing paused:

```sql
BEGIN;
DELETE FROM name_usage_archive_match WHERE dataset_key = 3;
DELETE FROM name_usage_archive WHERE dataset_key = 3;
INSERT INTO name_usage_archive SELECT * FROM name_usage_archive_bak_3;
INSERT INTO name_usage_archive_match SELECT * FROM name_usage_archive_match_bak_3;
INSERT INTO usage_id_superseded SELECT * FROM usage_id_superseded_bak_3 ON CONFLICT DO NOTHING;
COMMIT;
```

The two archive tables are replaced wholesale, `usage_id_superseded` is only topped up. It is staging for releases that
have not published yet, the refresh merely consumes rows from it, and a release built after the backup stages its pairs
there and nowhere else in the database - deleting the project's rows before restoring would throw that release's
redirects away. The pairs the refresh consumed come back, anything newer is left alone.

#### 2026-09-14 allow sectors sharing a subject
Sectors with entity or rank filters can legitimately share a subject, e.g. an ATTACH sector and a vernacular only
MERGE sector on the same source taxon. The unique constraint rejected the second one with `Sector already exists`,
see https://github.com/CatalogueOfLife/backend/issues/1581. Potential duplicates are now reported by
`GET /dataset/{key}/sector?duplicates=true` and `GET /dataset/{key}/sector/duplicate` instead.

Dropping the constraint also drops its unique index, and the plain index on the same columns was dropped earlier in this
log, so it is recreated. Old code never relied on the constraint, so this can run before the deploy.
Verify the constraint name with `\d sector` first.

```sql
ALTER TABLE sector DROP CONSTRAINT sector_dataset_key_subject_dataset_key_subject_id_key;
CREATE INDEX IF NOT EXISTS sector_dataset_key_subject_dataset_key_subject_id_idx ON sector (dataset_key, subject_dataset_key, subject_id);
```

#### 2026-09-10 split authorship out of sector subject and target names
Editing a sector in the UI sent the picked subject or target as `{id, name}` with the suggestion label as the name,
which carries the authorship since the ES suggest rewrite (2026-02-23). `SectorDao.updateBefore` stored it verbatim,
leaving e.g. `target_name='Rhodophyta Wettstein, 1901'` with a NULL `target_authorship`. The new `?stale=true`
filter wrongly reports those sectors, and a rematch cannot match such a name at all, so it would break the sector.
Sector updates now copy subject and target from the linked usage whenever the id changes and ignore client names.

This repairs the rows already written, in projects and releases alike (releases copy sectors verbatim). It only
touches names that equal the full label of the usage their id still links to, so sectors whose id really moved to a
different name stay stale. Run it before anyone rematches the affected sectors.

```sql
-- step 1: what is affected
SELECT s.dataset_key, s.id, s.subject_name, n.scientific_name, n.authorship
FROM sector s
  JOIN dataset d ON d.key=s.dataset_key
  JOIN name_usage u ON u.dataset_key=s.subject_dataset_key AND u.id=s.subject_id
  JOIN name n ON n.dataset_key=u.dataset_key AND n.id=u.name_id
WHERE d.origin='PROJECT' 
  AND s.subject_authorship IS NULL AND n.authorship IS NOT NULL
  AND lower(s.subject_name) = lower(n.scientific_name || ' ' || n.authorship);

SELECT s.dataset_key, s.id, s.target_name, n.scientific_name, n.authorship
FROM sector s
  JOIN dataset d ON d.key=s.dataset_key
  JOIN name_usage u ON u.dataset_key=s.dataset_key AND u.id=s.target_id
  JOIN name n ON n.dataset_key=u.dataset_key AND n.id=u.name_id
WHERE d.origin='PROJECT'
  AND s.target_authorship IS NULL AND n.authorship IS NOT NULL
  AND lower(s.target_name) = lower(n.scientific_name || ' ' || n.authorship);

-- step 2: subjects
UPDATE sector s SET subject_name = n.scientific_name, subject_authorship = n.authorship
FROM name_usage u JOIN name n ON n.dataset_key=u.dataset_key AND n.id=u.name_id
WHERE s.dataset_key IN (3,315654) 
  AND u.dataset_key=s.subject_dataset_key AND u.id=s.subject_id
  AND s.subject_authorship IS NULL AND n.authorship IS NOT NULL
  AND lower(s.subject_name) = lower(n.scientific_name || ' ' || n.authorship);

-- step 3: targets
UPDATE sector s SET target_name = n.scientific_name, target_authorship = n.authorship
FROM name_usage u JOIN name n ON n.dataset_key=u.dataset_key AND n.id=u.name_id
WHERE s.dataset_key IN (3,315654)
  AND u.dataset_key=s.dataset_key AND u.id=s.target_id
  AND s.target_authorship IS NULL AND n.authorship IS NOT NULL
  AND lower(s.target_name) = lower(n.scientific_name || ' ' || n.authorship);
```

#### 2026-09-10 remove empty name matches
A `name_match` or `name_usage_archive_match` row with a NULL `index_id` carries no information since the stored
match type was dropped (2026-07-09 canonical-only names index). Yet imports, sector syncs, `NameDao` and the nidx
rebuild wrote one for every name without a match, and a rematch that lost a match updated its row to NULL.
Such a row hides its name from every missing-only rematch (`RematchMissing` in the XRelease preparation,
`POST /admin/rematch/missing`), which only looks for names without any match row. So the names that got no match
in the 2026-08-20 rebuild were never retried - that is why ~21.7k ICTV virus names entered COL26.8 without a nidx
and kept temporary ids. In Sept 2026 prod held millions of them, 3.1M in each 25.x XR alone.

The code no longer stores empty matches: a name without a match has no match row. Run this right after deploying
that code, before the next release copies matches, then `POST /admin/rematch/missing` to retry all those names.
For the large releases delete per dataset (`AND dataset_key = ...`) to keep transactions short.

```sql
DELETE FROM name_match WHERE index_id IS NULL;
DELETE FROM name_usage_archive_match WHERE index_id IS NULL;
```

#### 2026-09-08 new Global Islands Gazetteer
```sql
ALTER TYPE GAZETTEER ADD VALUE 'GI' AFTER 'WDPA';
```

#### 2026-09-07 count taxon properties in the import metrics
`taxon_property` was the only entity the importer writes, the exporter exports and the sector sync
copies that never got counted: `ImportMetrics` had no field, and neither metrics table a column.
The archive exporters now skip an entity the dataset holds no record of, and without a count a
dataset with no taxon properties still pays for the pass.

Existing rows stay NULL, which reads as "not measured" everywhere: the export gate only skips on a
count that is explicitly zero, and the Excel row check only rejects on a count that exceeds the
limit. Both fall back to the old behaviour until a dataset is next imported or released, so no
backfill is needed and none is possible - the counts of past attempts are not recoverable.

```sql
ALTER TABLE dataset_import ADD COLUMN taxon_property_count INTEGER;
ALTER TABLE sector_import ADD COLUMN taxon_property_count INTEGER;
```

#### 2026-09-07 backfill dataset_export.tab_format
The lookup for an already existing export, and the public `tabFormat` search filter, now compare
`dataset_export.tab_format` - until now the column was written on insert but never read back, so a
CSV request was happily answered with a pre-existing TSV export.

`tab_format` was added on 2025-02-12 without a `DEFAULT` and without a backfill, so every export
created before that date holds NULL and would no longer match any request once the filter is live -
silently orphaning the older export history and re-running those exports once each. `TSV` is and
always was the `ExportRequest` default, so that is the correct value for those rows.

Run before or together with the deploy.

```sql
UPDATE dataset_export SET tab_format = 'TSV' WHERE tab_format IS NULL;
```

#### 2026-09-02 derived nomenclatural status issue
Sources frequently squeeze a nomenclatural statement into their single taxonomic status column -
WoRMS publishes `dwc:taxonomicStatus=nomen nudum`, `junior homonym` or `nomen rejiciendum` while
leaving `dwc:nomenclaturalStatus` empty. The interpreter now derives a `NomStatus` from that raw
value when neither the explicit column nor the authorship note supplied one, and flags it.
See https://github.com/CatalogueOfLife/backend/issues/1571

No backfill and no ordering constraint: the value is only ever written by a new import, so the
`ALTER TYPE` merely has to run before the deploy that starts using it.

```sql
ALTER TYPE ISSUE ADD VALUE 'DERIVED_NOMENCLATURAL_STATUS';
```

#### 2026-09-01 record the attempt a job produced
`ImportJob`, `SectorRunnable` and `AbstractProjectCopy` all create an import or sync metrics record
with a fresh attempt, but the generic job row never carried it - the only attempt reachable through
`/job` was the one a release happened to put into its `params` jsonb. It is now a column of its own,
so the live queue (served from executor memory, never from the db) shows it too.
See https://github.com/CatalogueOfLife/checklistbank/issues/1723

```sql
ALTER TABLE job ADD COLUMN attempt INTEGER;
-- backfill from the metrics tables, the source of truth for every historical job.
-- both job_key columns are indexed, so these are two index driven passes.
UPDATE job j SET attempt = di.attempt FROM dataset_import di WHERE di.job_key = j.key;
UPDATE job j SET attempt = si.attempt FROM sector_import si WHERE si.job_key = j.key;
```

#### 2026-09-01 flag authorship that is only an indetermination marker
```sql
ALTER TYPE ISSUE ADD VALUE 'AUTHORSHIP_INDET_MARKER';
```

#### 2026-08-26 backfill the import metrics lost by v1.5.0
`ImportJob` computed its metrics but never wrote them: `updateMetrics` only fills the object, and the
trailing `updateState(FINISHED)` that used to persist it was dropped as redundant in da0db59f9. Every
import that *succeeded* while v1.5.0 ran therefore kept the empty row `updateState(ANALYZING)` wrote
just before, with a NULL `finished` and NULL counts. Cancelled and failed imports were never affected -
they finalize through `updateImportCancelled`/`updateImportFailure`. Fixed in e01b83bb4; this repairs
the rows already written. **Deploy the fix first**, otherwise new imports keep breaking.

On prod the damage runs from the v1.5.0 deploy on 2026-08-25 (last good import 13:44, first broken
23:37) to the redeploy - 26 public imports, of which 24 were still the dataset's current attempt.

```sql
-- step 1: what is broken. NULL name_count is the signature - a real updateMetrics always writes a
-- number, so it cannot be confused with a dataset that genuinely has no names.
SELECT di.dataset_key, di.attempt, d.attempt AS current_attempt, di.started, j.finished AS job_finished
FROM dataset_import di
  JOIN job j ON j.key = di.job_key
  JOIN dataset d ON d.key = di.dataset_key
WHERE j.job_class = 'ImportJob' AND j.status = 'FINISHED' AND di.name_count IS NULL
ORDER BY j.finished;

-- step 2: restore the finish dates from the job record, which kept them all along.
-- Covers every broken row, including the superseded attempts step 3 cannot reach.
UPDATE dataset_import di
SET finished = j.finished
FROM job j
WHERE j.key = di.job_key
  AND j.job_class = 'ImportJob' AND j.status = 'FINISHED'
  AND di.finished IS NULL AND j.finished IS NOT NULL;

-- step 3: the counts have to be recomputed from the live data, so only an attempt that is still the
-- dataset's current one can be repaired - an attempt that has since been superseded has had its data
-- overwritten and keeps NULL counts. This emits the argument for the command below excluding temp (validation) datasets.
SELECT string_agg(DISTINCT di.dataset_key::text, ',')
FROM dataset_import di
  JOIN job j ON j.key = di.job_key
  JOIN dataset d ON d.key = di.dataset_key
WHERE j.job_class = 'ImportJob' AND j.status = 'FINISHED' AND di.name_count IS NULL
  AND di.attempt = d.attempt AND di.dataset_key < 100000000;
```

Then rebuild those counts with the CLI, which reruns the very code path the import should have
persisted (`--datasets` was added for this - unlike `--all` it sweeps nothing else):

```
java -jar colws.jar updMetrics --user xyz --datasets 2214,315949,316101,316104,316106,316107,316146,316148,316149,316150,316151,316152,316153,316154,316155,316156,316157,316158,316159,316160,316161,316162 config.yml
```

Step 2 is idempotent and independent of step 3; running it first is deliberate, as `updMetrics` reads
the row before rewriting it and would otherwise write the NULL `finished` straight back.

#### 2026-08-22 unified background jobs (feature/unified-jobs branch)
Generic `job` table holding one record per background job of any kind.
`dataset_import` and `sector_import` become pure metrics tables linking to `job` via a new `job_key` column;
their `state`, `job` and `error` columns move to the job table, with the fine grained running states
replaced by the generic JOBSTATUS plus a free text `step`.
One job record is backfilled for every existing import and sync attempt.

**Scale (prod, Aug 2026):** unpruned this would be ~6.93M sector syncs + ~0.93M dataset imports + ~3k
exports = **~7.9M job rows**, growing ~63k/week with the fleet sync. Syncs are ~88% of that, so step 0
prunes them first and only what survives is backfilled. All of it is pre-deploy work against tables the
running app only appends to. Job table retention itself is tracked in
[#1562](https://github.com/CatalogueOfLife/backend/issues/1562).

```sql
-- step 0: prune the sector sync history before converting it to job records.
-- Same rule as SectorImportRetentionJob: drop attempts older than the project's last live release
-- that no sector.sync_attempt pins. started IS NULL means the sync is queued or running right now.
-- Cutoff counts live releases only; the pin check does not, a deleted public release keeps its sectors.
-- sector_import_pruned records what went, so the names files can be swept later by
-- POST /admin/sector-retention/sweep-files (SectorImportPrunedSweepJob). Drop the table after that ran.
CREATE TABLE sector_import_pruned (
  dataset_key INTEGER NOT NULL,
  sector_key INTEGER NOT NULL,
  attempt INTEGER NOT NULL,
  PRIMARY KEY (dataset_key, sector_key, attempt)
);

INSERT INTO sector_import_pruned (dataset_key, sector_key, attempt)
SELECT si.dataset_key, si.sector_key, si.attempt
FROM sector_import si
JOIN (
  SELECT source_key AS project_key, max(created) AS cutoff
  FROM dataset
  WHERE origin IN ('RELEASE','XRELEASE') AND deleted IS NULL AND source_key IS NOT NULL
  GROUP BY source_key
) c ON c.project_key = si.dataset_key
WHERE si.started IS NOT NULL
  AND si.started < c.cutoff
  AND NOT EXISTS (
    SELECT 1 FROM sector s
    WHERE s.id = si.sector_key
      AND s.sync_attempt = si.attempt
      AND (s.dataset_key = si.dataset_key
           OR s.dataset_key IN (SELECT key FROM dataset
                                WHERE source_key = si.dataset_key
                                  AND origin IN ('RELEASE','XRELEASE')))
  );

DELETE FROM sector_import si
USING sector_import_pruned p
WHERE si.dataset_key = p.dataset_key AND si.sector_key = p.sector_key AND si.attempt = p.attempt;

SELECT count(*) AS pruned FROM sector_import_pruned;
SELECT count(*) AS remaining FROM sector_import;

-- step 1: new enums and the generic job table
CREATE TYPE JOBPRIORITY AS ENUM ('HIGH', 'MEDIUM', 'LOW');
CREATE TYPE JOBLANE AS ENUM ('DEFAULT', 'IMPORT', 'SYNC');

CREATE TABLE job (
  key UUID PRIMARY KEY,
  job_class TEXT NOT NULL,
  lane JOBLANE NOT NULL,
  status JOBSTATUS NOT NULL,
  step TEXT,
  priority JOBPRIORITY NOT NULL,
  dataset_key INTEGER,
  sector_key INTEGER,
  created_by INTEGER NOT NULL,
  created TIMESTAMP WITHOUT TIME ZONE NOT NULL,
  started TIMESTAMP WITHOUT TIME ZONE,
  finished TIMESTAMP WITHOUT TIME ZONE,
  error TEXT,
  params JSONB,
  result_md5 TEXT,
  result_size BIGINT,
  result_deleted TIMESTAMP WITHOUT TIME ZONE
);

ALTER TABLE dataset_import ADD COLUMN job_key UUID;
ALTER TABLE sector_import  ADD COLUMN job_key UUID;

-- step 2: backfill one job record per dataset import.
-- Final states are kept, running ones become CANCELED with the substate as the step.
-- dataset_import also holds release metrics, and releases run on the default lane.
-- Ordinary tables, not TEMP, so the migration can be run in more than one session. Dropped in step 7.
CREATE TABLE di_jobmap AS
  SELECT dataset_key, attempt, gen_random_uuid() AS key FROM dataset_import;

INSERT INTO job (key, job_class, lane, status, step, priority, dataset_key, created_by, created, started, finished, error)
SELECT m.key, di.job,
  CASE WHEN di.job = 'ImportJob' THEN 'IMPORT' ELSE 'DEFAULT' END::JOBLANE,
  CASE WHEN di.state IN ('FINISHED','FAILED','CANCELED') THEN di.state::text ELSE 'CANCELED' END::JOBSTATUS,
  CASE WHEN di.state IN ('WAITING','FINISHED','FAILED','CANCELED') THEN NULL ELSE lower(di.state::text) END,
  'MEDIUM', di.dataset_key, di.created_by,
  coalesce(di.started, di.finished, now()), di.started, di.finished, di.error
FROM dataset_import di JOIN di_jobmap m USING (dataset_key, attempt);

UPDATE dataset_import di SET job_key = m.key
FROM di_jobmap m WHERE di.dataset_key=m.dataset_key AND di.attempt=m.attempt;

-- step 3: the same per sector import, all on the sync lane
CREATE TABLE si_jobmap AS
  SELECT dataset_key, sector_key, attempt, gen_random_uuid() AS key FROM sector_import;

INSERT INTO job (key, job_class, lane, status, step, priority, dataset_key, sector_key, created_by, created, started, finished, error)
SELECT m.key, si.job, 'SYNC'::JOBLANE,
  CASE WHEN si.state IN ('FINISHED','FAILED','CANCELED') THEN si.state::text ELSE 'CANCELED' END::JOBSTATUS,
  CASE WHEN si.state IN ('WAITING','FINISHED','FAILED','CANCELED') THEN NULL ELSE lower(si.state::text) END,
  'MEDIUM', si.dataset_key, si.sector_key, si.created_by,
  coalesce(si.started, si.finished, now()), si.started, si.finished, si.error
FROM sector_import si JOIN si_jobmap m USING (dataset_key, sector_key, attempt);

UPDATE sector_import si SET job_key = m.key
FROM si_jobmap m WHERE si.dataset_key=m.dataset_key AND si.sector_key=m.sector_key AND si.attempt=m.attempt;

-- exports keep their own key. Ones the new code already persisted are skipped.
INSERT INTO job (key, job_class, lane, status, priority, dataset_key, created_by, created, started, finished, error, result_md5, result_size, result_deleted)
SELECT e.key, 'DatasetExportJob', 'DEFAULT', e.status, 'LOW', e.dataset_key, e.created_by, e.created, e.started, e.finished, e.error, e.md5, e.size, e.deleted
FROM dataset_export e
ON CONFLICT (key) DO NOTHING;

-- step 4: restore the original job keys of release jobs.
-- AbstractProjectCopy.modifyDataset writes "Created by <Job>#<attempt> <jobKey>." into the notes of the
-- dataset it creates, so the key the job actually ran under survives there. Releases log to file under
-- that key, so restoring it makes the log and result of a past release reachable via /job/{key} again.
-- Only a few hundred rows, hence a plain update rather than a change to the backfill above.
CREATE TABLE release_keymap AS
SELECT j.key AS old_key,
       ((regexp_match(d.notes, 'Created by [A-Za-z]+#[0-9]+ ([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})\.'))[1])::uuid AS orig_key
FROM job j
JOIN dataset_import di ON di.job_key = j.key
JOIN dataset d ON d.source_key = di.dataset_key AND d.attempt = di.attempt
              AND d.origin IN ('RELEASE','XRELEASE')
WHERE j.job_class <> 'ImportJob'
  AND d.notes ~ 'Created by [A-Za-z]+#[0-9]+ [0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.';

-- key is the primary key, so drop anything that would collide before touching a row
DELETE FROM release_keymap m
WHERE EXISTS (SELECT 1 FROM job j WHERE j.key = m.orig_key AND j.key <> m.old_key)
   OR m.orig_key IN (SELECT orig_key FROM release_keymap GROUP BY orig_key HAVING count(*) > 1);

SELECT count(*) AS release_keys_restored FROM release_keymap;

UPDATE job j SET key = m.orig_key FROM release_keymap m WHERE j.key = m.old_key;
UPDATE dataset_import di SET job_key = m.orig_key FROM release_keymap m WHERE di.job_key = m.old_key;
DROP TABLE release_keymap;

-- step 5: params, i.e. what each job's getParams() would have written.
-- Kept apart from the backfill above so it can be re-run on its own if a shape needs correcting.
-- All three are idempotent. ImportJob gets none: force, priority and the request timestamp are
-- unknowable for a past import and the rest is already a column on the job row.

-- releases: AbstractProjectCopy.CopyParams. newDatasetKey identifies the dataset the job produced,
-- which its dataset_key does not - that is the project. baseReleaseKey is only in the release's own
-- notes, which XRelease appends "Base release <key>." to; absent for a plain release or edited notes.
UPDATE job j SET params = jsonb_strip_nulls(jsonb_build_object(
  'projectKey', di.dataset_key,
  'attempt', di.attempt,
  'newDatasetKey', d.key,
  'baseReleaseKey', (regexp_match(d.notes, 'Base release (\d+)'))[1]::int
))
FROM dataset_import di
LEFT JOIN dataset d ON d.source_key = di.dataset_key AND d.attempt = di.attempt
                   AND d.origin IN ('RELEASE','XRELEASE')
WHERE di.job_key = j.key AND j.job_class <> 'ImportJob';

-- syncs: SectorRunnable.SyncParams. subjectDatasetKey is absent for a sector deleted since.
UPDATE job j SET params = jsonb_strip_nulls(jsonb_build_object(
  'datasetKey', si.dataset_key,
  'sectorKey', si.sector_key,
  'subjectDatasetKey', s.subject_dataset_key
))
FROM sector_import si
LEFT JOIN sector s ON s.dataset_key = si.dataset_key AND s.id = si.sector_key
WHERE si.job_key = j.key;

-- exports: the jackson form of ExportRequest - enums lower cased with _ as a space, nulls dropped,
-- root without its computed labelHtml.
UPDATE job j SET params = jsonb_strip_nulls(jsonb_build_object(
  'datasetKey', e.dataset_key,
  'root', CASE WHEN e.root IS NULL THEN NULL ELSE jsonb_strip_nulls(jsonb_build_object(
            'id', (e.root).id,
            'name', (e.root).name,
            'authorship', (e.root).authorship,
            'rank', lower(replace((e.root).rank::text,'_',' ')))) END,
  'synonyms', e.synonyms,
  'extinct', e.extinct,
  'bareNames', e.bare_names,
  'minRank', lower(replace(e.min_rank::text,'_',' ')),
  'format', lower(replace(e.format::text,'_',' ')),
  'tabFormat', lower(replace(e.tab_format::text,'_',' ')),
  'excel', e.excel,
  'extended', e.extended,
  'classification', e.add_classification,
  'taxGroups', e.add_tax_group
))
FROM dataset_export e
WHERE e.key = j.key;

-- step 6: indexes, built after the backfill so the inserts above maintain none of them.
-- The composites all order by created DESC, as the job search does.
CREATE INDEX ON job (dataset_key, created DESC);
CREATE INDEX ON job (sector_key, created DESC) WHERE sector_key IS NOT NULL;
CREATE INDEX ON job (created_by);
CREATE INDEX ON job (lower(job_class));  -- job_class is only ever filtered case insensitively
CREATE INDEX ON job (lane, created DESC);
CREATE INDEX ON job (created DESC);
CREATE INDEX ON job (status) WHERE status IN ('WAITING','BLOCKED','RUNNING');
-- no GIN on params: nothing filters on it

-- step 7: drop the moved columns, the old enum and the backfill maps.
-- job_key stays nullable, admin tools can rebuild metrics without a job record.
ALTER TABLE dataset_import DROP COLUMN state, DROP COLUMN job, DROP COLUMN error;
CREATE INDEX ON dataset_import (job_key);

ALTER TABLE sector_import DROP COLUMN state, DROP COLUMN job, DROP COLUMN error;
CREATE INDEX ON sector_import (job_key);

-- the request columns stay as the search and dedup surface
ALTER TABLE dataset_export
  DROP COLUMN created_by, DROP COLUMN created, DROP COLUMN started, DROP COLUMN finished,
  DROP COLUMN deleted, DROP COLUMN status, DROP COLUMN error, DROP COLUMN md5, DROP COLUMN size;
-- the old indexes went with the dropped columns, only the search one comes back without status
CREATE INDEX ON dataset_export (dataset_key, attempt, format, excel, synonyms, min_rank);

DROP TABLE di_jobmap;
DROP TABLE si_jobmap;
DROP TYPE IMPORTSTATE;
```

#### 2026-07-14 name-parser v4 → v5 schema changes
Consolidates every schema change from the name-parser v4 → v5 upgrade (originally logged separately
2026-06-04 … 2026-07-14) into one migration — prod applies them together in a single deploy off this
branch, so the intermediate states never need to materialise. Doing it all at once lets several steps be
skipped or simplified:
- `parser_config` is **dropped** outright (v4's parser is stateless), so the `notho`/`type` column
  migrations that table would otherwise need are omitted entirely.
- the `NameType` enum ends up **exactly matching `dbschema.sql`** (`SCIENTIFIC, FORMULA, INFORMAL,
  PLACEHOLDER, IDENTIFIER, OTHER`): `HYBRID_FORMULA` → `FORMULA`, `OTU` → `IDENTIFIER`, and both `NO_NAME`
  and `VIRUS` → `OTHER` (the virus signal preserved in `code` first). None of these use an in-place
  `RENAME VALUE` — that would relabel the very column the still-running old app reads and break it.
- instead `name.type`/`name_usage_archive.n_type` are moved onto a fresh `NAMETYPE2` via an **add-column
  swap** whose long row copy writes only *new* columns and remaps the labels inline, so it takes only
  `ROW EXCLUSIVE` and runs **online** while the old app keeps serving reads; the breaking catalog swaps
  are deferred to a brief cutover with the deploy. `notho` → `NAMEPART[]` rides along in the same copy.

Deploy notes: the work is split into an **online phase** (step 1) and a brief **cutover** (step 2).
Everything in the online phase leaves the columns and enum the running (pre-v4) app uses untouched, so it
can run well ahead of the deploy under `ROW EXCLUSIVE`; only the cutover — drop/rename of the swapped
columns, the `sector` retype and the enum replacement — breaks the old app, and it is all fast catalog
work. Speed/robustness: split the huge `name` copy per hash partition and run the parts in parallel, then
`VACUUM` (the copy bloats the table); if the old app can still write these tables during the window,
quiesce those writers or re-copy `WHERE type2 IS NULL` just before cutover. The name-usage ES index and
the `nidx` are rebuilt on this branch anyway, so the enum changes are picked up automatically; `notho` is
not indexed. Afterwards prod's `NAMETYPE` matches a fresh install exactly. **Breaking API change:** the
`notho` JSON field is now an array (e.g. `["SPECIFIC"]`).

**1. Online copy — safe to run ahead of the deploy while the old (pre-v4) app keeps serving reads.**
Nothing here touches the columns or enum the running app uses (`name.type`/`notho`, `sector.name_types`,
the old `NAMETYPE`), so no read breaks and the long copies take only `ROW EXCLUSIVE`. Create the final
enum as `NAMETYPE2`, preserve the virus signal in `code`, add the new columns, then copy every row into
them — remapping the labels inline (`HYBRID_FORMULA`→`FORMULA`, `OTU`→`IDENTIFIER`, `NO_NAME`/`VIRUS`→
`OTHER`) so the live `type`/`notho` columns are never rewritten. **Split the `name` copy per hash
partition and run the parts in parallel** to cut wall-clock, then `VACUUM` (the copy bloats the table with
dead tuples). If the old app may still write these tables during the window, quiesce those writers or
re-copy `WHERE type2 IS NULL` just before cutover.

**Run the copy at most once against the scalar `notho`.** `ARRAY[notho]` is only correct while `notho`
is still the scalar `NAMEPART`. Applied a second time — after the cutover rename, or on a database that
already got the earlier separately-logged 2026-06-04…07-14 entries — it wraps an array in another array
and yields a *two-dimensional* `NAMEPART[]`. Postgres does not enforce dimensionality on array columns,
so this is accepted silently and only surfaces much later on read, as
`No enum constant org.gbif.nameparser.api.NamePart.[Ljava.lang.String;@…`. The guard below aborts
instead; the `WHERE type2 IS NULL` predicates make the copy resumable and double as the concurrent-write
catch-up.
```
-- abort unless the schema is in the expected pre-migration state
DO $$
BEGIN
  IF (SELECT format_type(atttypid, atttypmod) FROM pg_attribute
       WHERE attrelid = 'name'::regclass AND attname = 'notho' AND NOT attisdropped)
     IS DISTINCT FROM 'namepart' THEN
    RAISE EXCEPTION 'name.notho is not the scalar NAMEPART - this migration already ran, do not re-run it';
  END IF;
END $$;

CREATE TYPE NAMETYPE2 AS ENUM ('SCIENTIFIC', 'FORMULA', 'INFORMAL', 'PLACEHOLDER', 'IDENTIFIER', 'OTHER');

UPDATE name SET code = 'VIRUS' WHERE type = 'VIRUS' AND code IS DISTINCT FROM 'VIRUS';
UPDATE name_usage_archive SET n_code = 'VIRUS' WHERE n_type = 'VIRUS' AND n_code IS DISTINCT FROM 'VIRUS';

ALTER TABLE name ADD COLUMN IF NOT EXISTS type2 NAMETYPE2, ADD COLUMN IF NOT EXISTS notho2 NAMEPART[];
ALTER TABLE name_usage_archive ADD COLUMN IF NOT EXISTS n_type2 NAMETYPE2, ADD COLUMN IF NOT EXISTS n_notho2 NAMEPART[];

-- the long copies — reads stay online; run the `name` copy once per hash partition in parallel
UPDATE name SET
  type2  = (CASE type::text WHEN 'HYBRID_FORMULA' THEN 'FORMULA' WHEN 'OTU' THEN 'IDENTIFIER'
                            WHEN 'NO_NAME' THEN 'OTHER' WHEN 'VIRUS' THEN 'OTHER' ELSE type::text END)::NAMETYPE2,
  notho2 = CASE WHEN notho IS NULL THEN NULL ELSE ARRAY[notho] END
  WHERE type2 IS NULL;
UPDATE name_usage_archive SET
  n_type2  = (CASE n_type::text WHEN 'HYBRID_FORMULA' THEN 'FORMULA' WHEN 'OTU' THEN 'IDENTIFIER'
                                WHEN 'NO_NAME' THEN 'OTHER' WHEN 'VIRUS' THEN 'OTHER' ELSE n_type::text END)::NAMETYPE2,
  n_notho2 = CASE WHEN n_notho IS NULL THEN NULL ELSE ARRAY[n_notho] END
  WHERE n_type2 IS NULL;
```

Once the copy is done — whichever form was used — vacuum the two tables it rewrote. Every row was updated,
so both are heavily bloated and their planner stats are stale. Name the tables rather than issuing a bare
`VACUUM`: an unqualified one walks the whole database, which here means every partition of every partitioned
table for no benefit. Naming the partitioned parent `name` is enough —
postgres vacuums and analyzes all of its partitions, and collects the parent-level stats too.
```
VACUUM (ANALYZE) name, name_usage_archive;
```

*Repair, if a database already has two-dimensional `notho`* — dev hit this in July 2026, having received the
earlier separately-logged entries before the consolidated one. `unnest` flattens row-major and is a no-op on
rows that are already flat, so the update is safe to run repeatedly. Check first, since `array_ndims` returns
NULL for the empty arrays the app writes and those are fine:
```
SELECT array_ndims(notho) AS dims, count(*) FROM name WHERE notho IS NOT NULL GROUP BY 1;
UPDATE name               SET notho   = ARRAY(SELECT unnest(notho))   WHERE array_ndims(notho)   > 1;
UPDATE name_usage_archive SET n_notho = ARRAY(SELECT unnest(n_notho)) WHERE array_ndims(n_notho) > 1;
VACUUM ANALYZE name;
```
Element order is irrelevant — the field maps to an `EnumSet`. `sector.name_types` is unaffected: its retype
uses `array_replace(…)::NAMETYPE2[]`, which never wraps. Rebuild the ES index afterwards.

**2. Cutover — runs with the new-app deploy; briefly breaks the old app.** All catalog-only and fast
except the tiny `sector` retype. Swap the copied columns into place, drop the originals, retype `sector`
(remapping its array the same way), and replace the enum. `SET NOT NULL` scans `name`/`name_usage_archive`
under `ACCESS EXCLUSIVE`; if that scan is too long for the cutover window, pre-seed it during step 1 with
`ADD CONSTRAINT … CHECK (type2 IS NOT NULL) NOT VALID` + `VALIDATE CONSTRAINT` (online), which lets
`SET NOT NULL` skip the scan here.
```
ALTER TABLE name DROP COLUMN type, DROP COLUMN notho;
ALTER TABLE name RENAME COLUMN type2 TO type;
ALTER TABLE name RENAME COLUMN notho2 TO notho;
ALTER TABLE name ALTER COLUMN type SET NOT NULL;

ALTER TABLE name_usage_archive DROP COLUMN n_type, DROP COLUMN n_notho;
ALTER TABLE name_usage_archive RENAME COLUMN n_type2 TO n_type;
ALTER TABLE name_usage_archive RENAME COLUMN n_notho2 TO n_notho;
ALTER TABLE name_usage_archive ALTER COLUMN n_type SET NOT NULL;

-- sector is tiny: remap its array elements and retype in one in-place cast.
-- ALTER ... USING forbids subqueries, so remap element-wise with chained array_replace on the text[]
-- form, then cast the whole array to the new enum ARRAY type (NAMETYPE2[], not scalar NAMETYPE2).
ALTER TABLE sector ALTER COLUMN name_types TYPE NAMETYPE2[] USING
  array_replace(array_replace(array_replace(array_replace(
    name_types::text[],
    'HYBRID_FORMULA','FORMULA'), 'OTU','IDENTIFIER'),
    'NO_NAME','OTHER'), 'VIRUS','OTHER')::NAMETYPE2[];

-- array_replace maps element-wise, so a sector listing two values that collapse onto the same target
-- (VIRUS and NO_NAME both -> OTHER) ends up with a duplicate. Dedupe in a second pass - the subquery
-- the DISTINCT needs is exactly what ALTER ... USING above could not take. Element order is irrelevant:
-- the column is read into an EnumSet. The guard makes this a no-op on already-clean rows, so it is safe
-- to re-run.
UPDATE sector SET name_types = ARRAY(SELECT DISTINCT unnest(name_types))::NAMETYPE2[]
  WHERE name_types IS NOT NULL
    AND cardinality(name_types) > (SELECT count(DISTINCT e) FROM unnest(name_types) e);

-- parser_config.type is the LAST remaining dependency on the old enum, so the table has to go before
-- DROP TYPE or that statement aborts (see 3. below). It is dropped for good, not migrated.
DROP TABLE IF EXISTS parser_config;

DROP TYPE NAMETYPE;
ALTER TYPE NAMETYPE2 RENAME TO NAMETYPE;
```

**3. Dropping parser_config (cutover — the pre-v4 app still reads this table).** v4's parser is stateless
and no longer supports runtime overrides; the few names the curated overrides corrected are zoological
binomials v4 now parses directly. Dropping the table also makes its `notho`/`type` migrations moot.

**The `DROP TABLE` is deliberately placed inside step 2 above, immediately before `DROP TYPE NAMETYPE`** —
it is not a separate step you can run afterwards. `parser_config.type` is one of the four columns typed
`NAMETYPE` (with `name.type`, `name_usage_archive.n_type` and `sector.name_types`), and it is the only one
the swap above does not retype, so while the table exists postgres refuses the drop:

```text
ERROR:  cannot drop type nametype because other objects depend on it
DETAIL:  column type of table parser_config depends on type nametype
```

That abort lands on the *last* statement of the cutover, after the destructive column swaps have already
committed, leaving `name.type` on `NAMETYPE2` with the old `NAMETYPE` still present — a half-migrated
schema the new app cannot read, in the middle of the deploy window. Verified by replaying this migration
against a PG 17 copy of the current prod schema (2026-08-19). Note a database that received the earlier
separately-logged 2026-06-04…07-14 entries has already lost `parser_config` and so never hits this — dev
passed for exactly that reason. Prod still has the table.

**4. Stored import metrics (online — the old app silently drops keys it no longer knows).**
`names_by_type_count` (NameType keys) and `ignored_by_reason_count`
(IgnoreReason keys) are plain-text HSTORE maps untouched by the enum changes above; rewrite their keys
so historical import reports stay readable. New target keys (`IDENTIFIER`, `NAME_*`) cannot collide;
merges into `FORMULA`/`OTHER` sum on collision. The mybatis handler silently drops keys that no longer
resolve, so the leftover `NAME_VIRUS` reason is simply kept as a historical orphan.
```
-- names_by_type_count: HYBRID_FORMULA->FORMULA, OTU->IDENTIFIER, NO_NAME/VIRUS->OTHER
UPDATE dataset_import SET names_by_type_count =
    (names_by_type_count - ARRAY['HYBRID_FORMULA','OTU','NO_NAME','VIRUS']::text[])
    || CASE WHEN names_by_type_count ? 'HYBRID_FORMULA' THEN hstore('FORMULA',
         (COALESCE((names_by_type_count->'FORMULA')::int,0) + (names_by_type_count->'HYBRID_FORMULA')::int)::text) ELSE ''::hstore END
    || CASE WHEN names_by_type_count ? 'OTU' THEN hstore('IDENTIFIER', names_by_type_count -> 'OTU') ELSE ''::hstore END
    || CASE WHEN (names_by_type_count ? 'NO_NAME' OR names_by_type_count ? 'VIRUS') THEN hstore('OTHER',
         (COALESCE((names_by_type_count->'OTHER')::int,0) + COALESCE((names_by_type_count->'NO_NAME')::int,0) + COALESCE((names_by_type_count->'VIRUS')::int,0))::text) ELSE ''::hstore END
  WHERE names_by_type_count ?| ARRAY['HYBRID_FORMULA','OTU','NO_NAME','VIRUS'];
UPDATE sector_import SET names_by_type_count =
    (names_by_type_count - ARRAY['HYBRID_FORMULA','OTU','NO_NAME','VIRUS']::text[])
    || CASE WHEN names_by_type_count ? 'HYBRID_FORMULA' THEN hstore('FORMULA',
         (COALESCE((names_by_type_count->'FORMULA')::int,0) + (names_by_type_count->'HYBRID_FORMULA')::int)::text) ELSE ''::hstore END
    || CASE WHEN names_by_type_count ? 'OTU' THEN hstore('IDENTIFIER', names_by_type_count -> 'OTU') ELSE ''::hstore END
    || CASE WHEN (names_by_type_count ? 'NO_NAME' OR names_by_type_count ? 'VIRUS') THEN hstore('OTHER',
         (COALESCE((names_by_type_count->'OTHER')::int,0) + COALESCE((names_by_type_count->'NO_NAME')::int,0) + COALESCE((names_by_type_count->'VIRUS')::int,0))::text) ELSE ''::hstore END
  WHERE names_by_type_count ?| ARRAY['HYBRID_FORMULA','OTU','NO_NAME','VIRUS'];

-- ignored_by_reason_count: NAME_HYBRID_FORMULA->NAME_FORMULA, NAME_OTU->NAME_IDENTIFIER, NAME_NO_NAME->NAME_OTHER
UPDATE dataset_import SET ignored_by_reason_count =
    (ignored_by_reason_count - ARRAY['NAME_HYBRID_FORMULA','NAME_OTU','NAME_NO_NAME']::text[])
    || CASE WHEN ignored_by_reason_count ? 'NAME_HYBRID_FORMULA' THEN hstore('NAME_FORMULA',    ignored_by_reason_count -> 'NAME_HYBRID_FORMULA') ELSE ''::hstore END
    || CASE WHEN ignored_by_reason_count ? 'NAME_OTU'            THEN hstore('NAME_IDENTIFIER', ignored_by_reason_count -> 'NAME_OTU')            ELSE ''::hstore END
    || CASE WHEN ignored_by_reason_count ? 'NAME_NO_NAME'        THEN hstore('NAME_OTHER',      ignored_by_reason_count -> 'NAME_NO_NAME')        ELSE ''::hstore END
  WHERE ignored_by_reason_count ?| ARRAY['NAME_HYBRID_FORMULA','NAME_OTU','NAME_NO_NAME'];
UPDATE sector_import SET ignored_by_reason_count =
    (ignored_by_reason_count - ARRAY['NAME_HYBRID_FORMULA','NAME_OTU','NAME_NO_NAME']::text[])
    || CASE WHEN ignored_by_reason_count ? 'NAME_HYBRID_FORMULA' THEN hstore('NAME_FORMULA',    ignored_by_reason_count -> 'NAME_HYBRID_FORMULA') ELSE ''::hstore END
    || CASE WHEN ignored_by_reason_count ? 'NAME_OTU'            THEN hstore('NAME_IDENTIFIER', ignored_by_reason_count -> 'NAME_OTU')            ELSE ''::hstore END
    || CASE WHEN ignored_by_reason_count ? 'NAME_NO_NAME'        THEN hstore('NAME_OTHER',      ignored_by_reason_count -> 'NAME_NO_NAME')        ELSE ''::hstore END
  WHERE ignored_by_reason_count ?| ARRAY['NAME_HYBRID_FORMULA','NAME_OTU','NAME_NO_NAME'];
```
These four tables are small; the bloat that needs a `VACUUM` comes from the step 1 row copy, which is
where the scoped `VACUUM (ANALYZE)` now sits.

**5. Rank & issue enums (name-parser v4 additions, folded in from the v4→v5 upgrade).** v4 split the
ambiguous generic `DIVISION` rank into code-specific ranks and added two authorship issues. The generic
`DIVISION` sat in the **zoological** block (between `SUPERDIVISION` and `SUBDIVISION`) — so, mirroring the
2026-06-04 series migration, we rename it in place to `DIVISION_ZOOLOGY` (keeps its ordinal, migrates every
existing division row instantly, leaves no dead enum value) and add the botanical `DIVISION_BOTANY` after
`INFRAGENUS`. The three `ADD VALUE`s are non-breaking and **online-safe** — no existing row uses them and
the old app maps ranks/issues by name, not ordinal — so they run ahead with step 1; the `RENAME VALUE`
relabels a value the running old app reads, so it goes in the **cutover** with step 2. Rank ordinals shift,
but the ES name-usage index and nidx are rebuilt on this branch anyway (see above), so no extra reindex is
needed.

Online-safe (run ahead, with step 1):
```
ALTER TYPE RANK  ADD VALUE 'DIVISION_BOTANY'        AFTER 'INFRAGENUS';
ALTER TYPE ISSUE ADD VALUE 'AUTHORSHIP_UNCERTAIN'   AFTER 'DUPLICATE_TAXON_PROPERTIES';
ALTER TYPE ISSUE ADD VALUE 'SUPERFLUOUS_AUTHORSHIP' AFTER 'AUTHORSHIP_UNCERTAIN';
```
Cutover (run with step 2):
```
ALTER TYPE RANK RENAME VALUE 'DIVISION' TO 'DIVISION_ZOOLOGY';
```

**6. Dataset settings (cutover — `SECTOR_NAME_TYPES` stores NameType labels inside JSONB).** The enum work
above only reaches typed columns, never inside `dataset.settings`. That JSONB map holds the
`SECTOR_NAME_TYPES` project default under the key `sector name types`, as a list of NameType values
serialized by `PermissiveEnumSerde` — lower case, underscores as spaces (`VIRUS` → `"virus"`,
`HYBRID_FORMULA` → `"hybrid formula"`). A project left holding a legacy label makes
`DatasetMapper.getSettings` throw `Unable to convert value virus for setting SECTOR_NAME_TYPES` and takes
down every caller that reads settings, e.g. `SyncSchedulerJob`. Remap the elements with the same mapping
used for `sector.name_types` in step 2. `dataset` is the only table to fix: `dataset_archive` drops the
`settings` column, and `dataset_source`/`dataset_patch` are cloned from it. `SECTOR_NAME_TYPES` is also the
only setting typed as a NameType, so no other key needs touching.

This belongs in the **cutover**, not the online phase: `virus`/`no name` → `other` would still be readable by
the old app, but `formula` and `identifier` do not exist in its NameType (name-parser 3.16), so writing those
ahead of the deploy would break its settings read with the very same error. The `DISTINCT` dedupes merges —
`virus` → `other` beside an already present `other` collapses to one element.
```
UPDATE dataset SET settings = jsonb_set(settings, '{sector name types}', (
    SELECT jsonb_agg(DISTINCT CASE elem
             WHEN 'virus'          THEN 'other'
             WHEN 'no name'        THEN 'other'
             WHEN 'otu'            THEN 'identifier'
             WHEN 'hybrid formula' THEN 'formula'
             ELSE elem END)
    FROM jsonb_array_elements_text(settings -> 'sector name types') AS elem
  ))
  WHERE settings -> 'sector name types' ?| ARRAY['virus','no name','otu','hybrid formula'];
```
Verify nothing is left behind — both of these must return 0:
```
SELECT count(*) FROM dataset
  WHERE settings -> 'sector name types' ?| ARRAY['virus','no name','otu','hybrid formula'];
SELECT count(*) FROM sector
  WHERE name_types IS NOT NULL
    AND cardinality(name_types) > (SELECT count(DISTINCT e) FROM unnest(name_types) e);
```

#### 2026-07-09 canonical-only names index
The names index collapses to a single-tier, canonical-only `normalized -> id` registry — every row is a
canonical name (rank `UNRANKED`, no authorship) and the table keeps only `(id, scientific_name,
normalized, created)`. Dropped: `canonical_id` (always equalled `id`); `rank` and every authorship column
(constant/empty once `IndexName` was slimmed to the canonical parts); the leftover parsed-name-part
columns `uninomial`/`genus`/`infrageneric_epithet`/`specific_epithet`/`infraspecific_epithet`/
`cultivar_epithet`/`remarks`; and `modified` (never updated — a changed canonical name always gets a new
`id`). Added: `normalized`, the bucket key (`NameIndexImpl.key(...)`: decomposed + gender-stemmed +
lower-cased + non-ASCII-folded canonical name) with a unique index. In Java, `IndexName.getRank()` now
returns `UNRANKED`, `getCanonicalId()` returns the key, and the authorship accessors return null/empty;
mappers derive the former `canonical_id` from `name_match.index_id` (or the row's own `id`).

`name_match` also loses its stored match type (`EXACT`/`VARIANT`/`NONE`/...) on both `name_match` and
`name_usage_archive_match`: homonym/authorship discrimination is done live by `UsageMatcher`/
`AuthorComparator`, and with the single-tier index the type was redundant with `index_id` (present vs.
absent already tells upsert from delete). Its `names_by_match_type_count` import metric (and Hstore type
handler) is dropped and replaced by a plain `name_matches_count` integer — the "N of M names matched"
coverage figure, re-derived from `name_match.index_id IS NOT NULL` and persisted so historical
(DB-loaded) imports still show it. `Name.namesIndexType` and the derived match-count accessors are removed
from the Java model; `NameMatch.getType()` and `SimpleNameWithNidx.namesIndexMatchType` are unaffected
(the latter still feeds `IdProvider` release-ID scoring).

**Deploy ordering:** all of this rides the single mandatory `nidx` rebuild on this branch, not an
in-place migration. The rebuild clones each table via `CREATE TABLE nidx.… (LIKE public.… )`, rebuilds
`names_index` and both match tables from scratch and promotes them, so the existing rows are disposable —
only the `public` column shape has to be right beforehand. That makes an in-place reshape both pointless
and impossible (`ADD COLUMN normalized TEXT NOT NULL` fails on the populated table), so instead just drop
and recreate `names_index` at its final shape and truncate the matches that reference it. Run this before
deploying the new code and before the rebuild.
```
-- names_index and both match tables are rebuilt from scratch by the nidx rebuild, so their data is
-- disposable; recreate names_index at its final shape instead of reshaping the populated table in place.
TRUNCATE name_match, name_usage_archive_match;
DROP TABLE names_index CASCADE;          -- CASCADE also drops the two match -> names_index FKs
CREATE TABLE names_index (
  id SERIAL PRIMARY KEY,
  scientific_name TEXT NOT NULL,
  normalized TEXT NOT NULL,
  created TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW()
);
CREATE INDEX ON names_index (scientific_name);
CREATE UNIQUE INDEX names_index_normalized_idx ON names_index (normalized);

-- match tables: drop the stored match type and re-add the FK the CASCADE removed (instant on the now-empty
-- tables); swap the per-type import metric for a plain match-coverage count
ALTER TABLE name_match DROP COLUMN type, ADD FOREIGN KEY (index_id) REFERENCES names_index;
ALTER TABLE name_usage_archive_match DROP COLUMN type, ADD FOREIGN KEY (index_id) REFERENCES names_index;
ALTER TABLE dataset_import DROP COLUMN names_by_match_type_count, ADD COLUMN name_matches_count INTEGER;
ALTER TABLE sector_import DROP COLUMN names_by_match_type_count, ADD COLUMN name_matches_count INTEGER;
```

#### 2026-07-07 sector name_filter regex
Adds an optional regular-expression filter to sectors: when set, only source usages whose scientific name
fully matches the pattern are synced. Complements the coarser `name_types` enum filter.
```
ALTER TABLE sector ADD COLUMN name_filter TEXT;
```

#### 2026-07-03 relation synonym issue
```
ALTER TYPE ISSUE ADD VALUE 'RELATION_SYNONYM';
```

#### 2026-07-01 WDPA gazetteer
```
ALTER TYPE GAZETTEER ADD VALUE 'WDPA' AFTER 'TEOW';
```

#### 2026-06-17 hierarchy sync authorship update setting
```sql
CREATE TYPE SECTOR_AUTHORSHIP_UPDATE AS ENUM ('NONE', 'MISSING', 'ALWAYS');
ALTER TABLE sector ADD COLUMN authorship_update SECTOR_AUTHORSHIP_UPDATE NOT NULL DEFAULT 'NONE';
```

#### 2026-06-10 rank series metrics update
```sql
-- update dataset metrics
UPDATE dataset_import SET names_by_rank_count = names_by_rank_count - ARRAY['SUPERSERIES','SERIES','SUBSERIES'] 
  || hstore('SUPERSERIES_BOTANY', names_by_rank_count -> 'SUPERSERIES') 
  || hstore('SERIES_BOTANY', names_by_rank_count -> 'SERIES') 
  || hstore('SUBSERIES_BOTANY', names_by_rank_count -> 'SUBSERIES') 
  WHERE names_by_rank_count ?| ARRAY['SUPERSERIES','SERIES','SUBSERIES'];

UPDATE dataset_import SET synonyms_by_rank_count = synonyms_by_rank_count - ARRAY['SUPERSERIES','SERIES','SUBSERIES'] 
  || hstore('SUPERSERIES_BOTANY', synonyms_by_rank_count -> 'SUPERSERIES') 
  || hstore('SERIES_BOTANY', synonyms_by_rank_count -> 'SERIES') 
  || hstore('SUBSERIES_BOTANY', synonyms_by_rank_count -> 'SUBSERIES') 
  WHERE synonyms_by_rank_count ?| ARRAY['SUPERSERIES','SERIES','SUBSERIES'];

UPDATE dataset_import SET taxa_by_rank_count = taxa_by_rank_count - ARRAY['SUPERSERIES','SERIES','SUBSERIES'] 
  || hstore('SUPERSERIES_BOTANY', taxa_by_rank_count -> 'SUPERSERIES') 
  || hstore('SERIES_BOTANY', taxa_by_rank_count -> 'SERIES') 
  || hstore('SUBSERIES_BOTANY', taxa_by_rank_count -> 'SUBSERIES') 
  WHERE taxa_by_rank_count ?| ARRAY['SUPERSERIES','SERIES','SUBSERIES'];

UPDATE dataset_import SET extinct_taxa_by_rank_count = extinct_taxa_by_rank_count - ARRAY['SUPERSERIES','SERIES','SUBSERIES'] 
  || hstore('SUPERSERIES_BOTANY', extinct_taxa_by_rank_count -> 'SUPERSERIES') 
  || hstore('SERIES_BOTANY', extinct_taxa_by_rank_count -> 'SERIES') 
  || hstore('SUBSERIES_BOTANY', extinct_taxa_by_rank_count -> 'SUBSERIES') 
  WHERE extinct_taxa_by_rank_count ?| ARRAY['SUPERSERIES','SERIES','SUBSERIES'];


-- update sector metrics
UPDATE sector_import SET names_by_rank_count = names_by_rank_count - ARRAY['SUPERSERIES','SERIES','SUBSERIES'] 
  || hstore('SUPERSERIES_BOTANY', names_by_rank_count -> 'SUPERSERIES') 
  || hstore('SERIES_BOTANY', names_by_rank_count -> 'SERIES') 
  || hstore('SUBSERIES_BOTANY', names_by_rank_count -> 'SUBSERIES') 
  WHERE names_by_rank_count ?| ARRAY['SUPERSERIES','SERIES','SUBSERIES'];

UPDATE sector_import SET synonyms_by_rank_count = synonyms_by_rank_count - ARRAY['SUPERSERIES','SERIES','SUBSERIES'] 
  || hstore('SUPERSERIES_BOTANY', synonyms_by_rank_count -> 'SUPERSERIES') 
  || hstore('SERIES_BOTANY', synonyms_by_rank_count -> 'SERIES') 
  || hstore('SUBSERIES_BOTANY', synonyms_by_rank_count -> 'SUBSERIES') 
  WHERE synonyms_by_rank_count ?| ARRAY['SUPERSERIES','SERIES','SUBSERIES'];

UPDATE sector_import SET taxa_by_rank_count = taxa_by_rank_count - ARRAY['SUPERSERIES','SERIES','SUBSERIES'] 
  || hstore('SUPERSERIES_BOTANY', taxa_by_rank_count -> 'SUPERSERIES') 
  || hstore('SERIES_BOTANY', taxa_by_rank_count -> 'SERIES') 
  || hstore('SUBSERIES_BOTANY', taxa_by_rank_count -> 'SUBSERIES') 
  WHERE taxa_by_rank_count ?| ARRAY['SUPERSERIES','SERIES','SUBSERIES'];

UPDATE sector_import SET extinct_taxa_by_rank_count = extinct_taxa_by_rank_count - ARRAY['SUPERSERIES','SERIES','SUBSERIES'] 
  || hstore('SUPERSERIES_BOTANY', extinct_taxa_by_rank_count -> 'SUPERSERIES') 
  || hstore('SERIES_BOTANY', extinct_taxa_by_rank_count -> 'SERIES') 
  || hstore('SUBSERIES_BOTANY', extinct_taxa_by_rank_count -> 'SUBSERIES') 
  WHERE extinct_taxa_by_rank_count ?| ARRAY['SUPERSERIES','SERIES','SUBSERIES'];

-- update taxon metrics
UPDATE taxon_metrics SET taxa_by_rank_count = taxa_by_rank_count - ARRAY['SUPERSERIES','SERIES','SUBSERIES']
 || hstore('SUPERSERIES_BOTANY', taxa_by_rank_count -> 'SUPERSERIES')
 || hstore('SERIES_BOTANY', taxa_by_rank_count -> 'SERIES')
 || hstore('SUBSERIES_BOTANY', taxa_by_rank_count -> 'SUBSERIES')
WHERE taxa_by_rank_count ?| ARRAY['SUPERSERIES','SERIES','SUBSERIES'];

CREATE INDEX name_series_zoo_rank_idx ON name(rank) WHERE rank IN ( 'SUPERSERIES_BOTANY', 'SERIES_BOTANY', 'SUBSERIES_BOTANY', 'SUPERSERIES_ZOOLOGY', 'SERIES_ZOOLOGY', 'SUBSERIES_ZOOLOGY' ); 
CREATE INDEX name_usage_archive_series_zoo_rank_idx ON name_usage_archive(n_rank) WHERE n_rank IN ( 'SUPERSERIES_BOTANY', 'SERIES_BOTANY', 'SUBSERIES_BOTANY', 'SUPERSERIES_ZOOLOGY', 'SERIES_ZOOLOGY', 'SUBSERIES_ZOOLOGY' ); 
  
UPDATE name SET rank = 'SUPERSERIES_ZOOLOGY' WHERE rank = 'SUPERSERIES_BOTANY' AND code = 'ZOOLOGICAL';  
UPDATE name SET rank = 'SERIES_ZOOLOGY' WHERE rank = 'SERIES_BOTANY' AND code = 'ZOOLOGICAL';  
UPDATE name SET rank = 'SUBSERIES_ZOOLOGY' WHERE rank = 'SUBSERIES_BOTANY' AND code = 'ZOOLOGICAL';  

UPDATE name_usage_archive SET n_rank = 'SUPERSERIES_ZOOLOGY' WHERE n_rank = 'SUPERSERIES_BOTANY' AND n_code = 'ZOOLOGICAL';  
UPDATE name_usage_archive SET n_rank = 'SERIES_ZOOLOGY' WHERE n_rank = 'SERIES_BOTANY' AND n_code = 'ZOOLOGICAL';  
UPDATE name_usage_archive SET n_rank = 'SUBSERIES_ZOOLOGY' WHERE n_rank = 'SUBSERIES_BOTANY' AND n_code = 'ZOOLOGICAL';  

DROP INDEX name_series_zoo_rank_idx; 
DROP INDEX name_usage_archive_series_zoo_rank_idx; 
```

#### 2026-06-10 GBIF sync delta tracking
Track the GBIF registry `modified` timestamp we last synced per dataset, so the incremental sync can
skip datasets that have not changed since the previous run and we can poll the registry far more often.
Note this timestamp is only a coarse gate: GBIF does not bump a datasets `modified` when only a sub
entity such as an endpoint changes, so `GbifSyncJob` additionally compares the data access url and
format by value and never skips a dataset whose access has drifted.
```
ALTER TABLE dataset ADD COLUMN gbif_modified TIMESTAMP WITHOUT TIME ZONE;
```

#### 2026-06-04 name-parser 3.16 code-specific series ranks
name-parser 3.16 replaced the ambiguous generic series ranks (`SUPERSERIES`, `SERIES`, `SUBSERIES`)
with code-specific ones. The generic ranks sat in the botanical block, so we rename them in place to
their botanical equivalents — this keeps their ordinal position, migrates every existing row
instantly and leaves no dead enum values. Only the new zoological series ranks need adding (no
existing rows use them). The Rank ordinals shift, so the **ES name usage index must be rebuilt**
after deploying.
```
ALTER TYPE RANK RENAME VALUE 'SUPERSERIES' TO 'SUPERSERIES_BOTANY';
ALTER TYPE RANK RENAME VALUE 'SERIES' TO 'SERIES_BOTANY';
ALTER TYPE RANK RENAME VALUE 'SUBSERIES' TO 'SUBSERIES_BOTANY';
ALTER TYPE RANK ADD VALUE 'SUPERSERIES_ZOOLOGY' AFTER 'SUBSECTION_ZOOLOGY';
ALTER TYPE RANK ADD VALUE 'SERIES_ZOOLOGY' AFTER 'SUPERSERIES_ZOOLOGY';
ALTER TYPE RANK ADD VALUE 'SUBSERIES_ZOOLOGY' AFTER 'SERIES_ZOOLOGY';
```

#### 2026-05-16 add TEOW gazetteer
```
ALTER TYPE GAZETTEER ADD VALUE 'TEOW' AFTER 'MRGID';
```

#### 2026-05-07 hierarchy sync sector mode
```
ALTER TYPE SECTOR_MODE ADD VALUE 'HIERARCHY';
ALTER TABLE sector ADD COLUMN use_x_release BOOLEAN NOT NULL DEFAULT TRUE;
```

#### 2026-05-04 redundant data issues
```
ALTER TYPE ISSUE ADD VALUE 'DUPLICATE_DISTRIBUTIONS';
ALTER TYPE ISSUE ADD VALUE 'DUPLICATE_MEDIA';
ALTER TYPE ISSUE ADD VALUE 'DUPLICATE_VERNACULAR_NAMES';
ALTER TYPE ISSUE ADD VALUE 'DUPLICATE_ESTIMATES';
ALTER TYPE ISSUE ADD VALUE 'DUPLICATE_TAXON_PROPERTIES';
```

#### 2026-04-28 import-time matching issues
```
ALTER TYPE ISSUE ADD VALUE 'MATCHING_AMBIGUOUS';
ALTER TYPE ISSUE ADD VALUE 'MATCHING_NONE';
ALTER TYPE ISSUE ADD VALUE 'MATCHING_UNSUPPORTED';
ALTER TYPE ISSUE ADD VALUE 'MATCHING_HIGHERRANK';
```

#### 2026-04-27 special query planer stats: https://github.com/CatalogueOfLife/backend/issues/1503
```
CREATE STATISTICS name_usage_corr_0 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod0;
CREATE STATISTICS name_usage_corr_1 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod1;
CREATE STATISTICS name_usage_corr_2 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod2;
CREATE STATISTICS name_usage_corr_3 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod3;
CREATE STATISTICS name_usage_corr_4 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod4;
CREATE STATISTICS name_usage_corr_5 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod5;
CREATE STATISTICS name_usage_corr_6 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod6;
CREATE STATISTICS name_usage_corr_7 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod7;
CREATE STATISTICS name_usage_corr_8 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod8;
CREATE STATISTICS name_usage_corr_9 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod9;
CREATE STATISTICS name_usage_corr_10 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod10;
CREATE STATISTICS name_usage_corr_11 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod11;
CREATE STATISTICS name_usage_corr_12 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod12;
CREATE STATISTICS name_usage_corr_13 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod13;
CREATE STATISTICS name_usage_corr_14 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod14;
CREATE STATISTICS name_usage_corr_15 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod15;
CREATE STATISTICS name_usage_corr_16 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod16;
CREATE STATISTICS name_usage_corr_17 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod17;
CREATE STATISTICS name_usage_corr_18 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod18;
CREATE STATISTICS name_usage_corr_19 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod19;
CREATE STATISTICS name_usage_corr_20 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod20;
CREATE STATISTICS name_usage_corr_21 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod21;
CREATE STATISTICS name_usage_corr_22 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod22;
CREATE STATISTICS name_usage_corr_23 (dependencies, ndistinct) ON dataset_key, parent_id, status FROM name_usage_mod23;
```

#### 2026-03-11 distribution area_id & extant species taxon metrics
```
ALTER TABLE distribution ADD COLUMN area_id TEXT;
ALTER TABLE distribution ALTER COLUMN area DROP NOT NULL;
UPDATE distribution SET area_id=area, area=null WHERE gazetteer IN ('TDWG', 'ISO', 'IHO');
UPDATE distribution SET area_id=area, area=null WHERE gazetteer='MRGID' AND area ~ '^[0-9]+$';

ALTER TYPE ISSUE ADD VALUE 'DISTRIBUTION_GAZETTEER_CONFLICT';

ALTER TABLE taxon_metrics ADD COLUMN species_extant_count INTEGER;
UPDATE taxon_metrics SET species_extant_count=species_count;
```

#### 2025-12-18 version DOIs
```
ALTER TABLE dataset ADD COLUMN version_doi TEXT;
ALTER TABLE dataset_archive ADD COLUMN version_doi TEXT;
ALTER TABLE dataset_source ADD COLUMN version_doi TEXT;
ALTER TABLE dataset_patch DROP COLUMN doi;

ALTER TABLE dataset ADD COLUMN identifier_txt TEXT[];
ALTER TABLE dataset_archive ADD COLUMN identifier_txt TEXT[];
ALTER TABLE dataset_source ADD COLUMN identifier_txt TEXT[];
ALTER TABLE dataset_patch ADD COLUMN identifier_txt TEXT[];

-- migrate identifier hstore to text array
UPDATE dataset SET identifier_txt=(select array_agg(key || ':' || value) from each(identifier)) WHERE identifier IS NOT NULL;
UPDATE dataset_archive SET identifier_txt=(select array_agg(key || ':' || value) from each(identifier)) WHERE identifier IS NOT NULL;
UPDATE dataset_source SET identifier_txt=(select array_agg(key || ':' || value) from each(identifier)) WHERE identifier IS NOT NULL;
UPDATE dataset_patch SET identifier_txt=(select array_agg(key || ':' || value) from each(identifier)) WHERE identifier IS NOT NULL;
-- move doi to identifiers if not COL or TEST
UPDATE dataset SET identifier_txt = array_prepend('doi:' || doi, identifier_txt)  WHERE doi IS NOT NULL AND NOT (doi ~ '^10.48580/' OR doi ~ '^10.80631/');
UPDATE dataset_archive SET identifier_txt = array_prepend('doi:' || doi, identifier_txt)  WHERE doi IS NOT NULL AND NOT (doi ~ '^10.48580/' OR doi ~ '^10.80631/');
UPDATE dataset_source SET identifier_txt = array_prepend('doi:' || doi, identifier_txt)  WHERE doi IS NOT NULL AND NOT (doi ~ '^10.48580/' OR doi ~ '^10.80631/');

-- drop old columns
ALTER TABLE dataset DROP COLUMN doc;
ALTER TABLE dataset DROP COLUMN identifier;
ALTER TABLE dataset_archive DROP COLUMN identifier;
ALTER TABLE dataset_source DROP COLUMN identifier;
ALTER TABLE dataset_patch DROP COLUMN identifier;
-- rename new columns
ALTER TABLE dataset RENAME COLUMN identifier_txt TO identifier;
ALTER TABLE dataset_archive RENAME COLUMN identifier_txt TO identifier;
ALTER TABLE dataset_source RENAME COLUMN identifier_txt TO identifier;
ALTER TABLE dataset_patch RENAME COLUMN identifier_txt TO identifier;

-- add doc column for searching
ALTER TABLE dataset ADD COLUMN doc tsvector GENERATED ALWAYS AS (
      setweight(to_tsvector('dataset', f_unaccent(coalesce(alias,''))), 'A') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(key::text, ''))), 'A') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(doi, ''))), 'B') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(version_doi, ''))), 'B') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(title,''))), 'B') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(array_str(keyword),''))), 'B') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(geographic_scope,''))), 'C') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(taxonomic_scope,''))), 'C') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(temporal_scope,''))), 'C') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(issn, ''))), 'C') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(gbif_key::text,''))), 'C')  ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(array_str(identifier), ''))), 'C') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(agent_str(contact), ''))), 'C') ||
      setweight(to_tsvector('dataset', f_unaccent( left(
        coalesce(description, '') ||
        coalesce(agent_str(publisher), '') ||
        coalesce(agent_str(creator), '') ||
        coalesce(agent_str(editor), '') ||
        coalesce(agent_str(contributor), '')
      , 1024*1024))), 'D')
  ) STORED; 
```

#### 2025-12-17 identifier list
Migrate identifiers from hstore to list
```
ALTER TABLE dataset ADD COLUMN identifier2 TEXT[];
UPDATE dataset SET identifier2=(select array_agg(key || ':' || value) from each(identifier)) WHERE identifier IS NOT NULL;
ALTER TABLE dataset DROP COLUMN identifier;
ALTER TABLE dataset RENAME COLUMN identifier2 TO identifier;

ALTER TABLE dataset_archive ADD COLUMN identifier2 TEXT[];
UPDATE dataset_archive SET identifier2=(select array_agg(key || ':' || value) from each(identifier)) WHERE identifier IS NOT NULL;
ALTER TABLE dataset_archive DROP COLUMN identifier;
ALTER TABLE dataset_archive RENAME COLUMN identifier2 TO identifier;

ALTER TABLE dataset_source ADD COLUMN identifier2 TEXT[];
UPDATE dataset_source SET identifier2=(select array_agg(key || ':' || value) from each(identifier)) WHERE identifier IS NOT NULL;
ALTER TABLE dataset_source DROP COLUMN identifier;
ALTER TABLE dataset_source RENAME COLUMN identifier2 TO identifier;

ALTER TABLE dataset_patch ADD COLUMN identifier2 TEXT[];
UPDATE dataset_patch SET identifier2=(select array_agg(key || ':' || value) from each(identifier)) WHERE identifier IS NOT NULL;
ALTER TABLE dataset_patch DROP COLUMN identifier;
ALTER TABLE dataset_patch RENAME COLUMN identifier2 TO identifier;
```

#### 2025-12-08 new basionym issue
```
ALTER TYPE ISSUE ADD VALUE 'BAD_BASIONYM_AUTHORSHIP';
```

#### 2025-12-02 add more issues
```
ALTER TYPE ISSUE ADD VALUE 'NOMINOTYPICAL_AUTHORSHIP_DIFFERS';
ALTER TYPE ISSUE ADD VALUE 'NOMENCLATURAL_CODE_DIFFERS';
ALTER TYPE ISSUE ADD VALUE 'MISSING_AUTHORSHIP';
ALTER TYPE ISSUE ADD VALUE 'MISSPELLING_CONSOLIDATION';
```

#### 2025-11-13 feedback_url
```
ALTER TABLE dataset ADD COLUMN feedback_url TEXT;
ALTER TABLE dataset_archive ADD COLUMN feedback_url TEXT;
ALTER TABLE dataset_source ADD COLUMN feedback_url TEXT;
ALTER TABLE dataset_patch ADD COLUMN feedback_url TEXT;
```

#### 2025-11-13 add info group values
```
ALTER TYPE INFOGROUP ADD VALUE 'ETYMOLOGY';
ALTER TYPE INFOGROUP ADD VALUE 'GENDER';
```

#### 2025-11-13 add global gbif publisher table
```
CREATE TABLE publisher (
  key UUID PRIMARY KEY,
  title TEXT,
  description TEXT,
  homepage TEXT,
  city TEXT,
  province TEXT,
  country TEXT,
  latitude NUMERIC(8, 5),
  longitude NUMERIC(8, 5),
  doc tsvector GENERATED ALWAYS AS (
    setweight(to_tsvector('dataset', key::text), 'A') ||
    setweight(to_tsvector('dataset', f_unaccent(title)), 'A') ||
    setweight(to_tsvector('dataset', f_unaccent(coalesce(description,''))), 'B') ||
    setweight(to_tsvector('dataset', f_unaccent(coalesce(city,''))), 'B') ||
    setweight(to_tsvector('dataset', f_unaccent(coalesce(province,''))), 'B') ||
    setweight(to_tsvector('dataset', f_unaccent(coalesce(country,''))), 'B')
  ) STORED
);
```

#### 2025-09-01 XR hangs on copy
```
CREATE TYPE DEGREEOFESTABLISHMENT AS ENUM (
  'NATIVE',
  'CAPTIVE',
  'CULTIVATED',
  'RELEASED',
  'FAILING',
  'CASUAL',
  'REPRODUCING',
  'ESTABLISHED',
  'COLONISING',
  'INVASIVE',
  'WIDESPREAD_INVASIVE'
);

CREATE TYPE ESTABLISHMENTMEANS AS ENUM (
  'NATIVE',
  'NATIVE_ENDEMIC',
  'NATIVE_REINTRODUCED',
  'INTRODUCED',
  'INTRODUCED_ASSISTED_COLONISATION',
  'VAGRANT',
  'UNCERTAIN'
);

DROP TYPE IDREPORTTYPE;

CREATE TYPE SEASON AS ENUM (
  'SPRING',
  'SUMMER',
  'AUTUMN',
  'WINTER',
  'WET',
  'DRY'
);

CREATE TYPE THREATSTATUS AS ENUM (
  'EXTINCT',
  'EXTINCT_IN_THE_WILD',
  'CRITICALLY_ENDANGERED',
  'ENDANGERED',
  'VULNERABLE',
  'NEAR_THREATENED',
  'LEAST_CONCERN',
  'DATA_DEFICIENT',
  'NOT_EVALUATED'
);

ALTER TABLE distribution 
  ADD COLUMN establishment_means ESTABLISHMENTMEANS,
  ADD COLUMN degree_of_establishment DEGREEOFESTABLISHMENT,
  ADD COLUMN pathway TEXT,
  ADD COLUMN threat_status THREATSTATUS,
  ADD COLUMN year Integer,
  ADD COLUMN season SEASON,
  ADD COLUMN life_stage TEXT;

UPDATE distribution SET establishment_means='NATIVE', degree_of_establishment='NATIVE' WHERE status='NATIVE';
UPDATE distribution SET establishment_means='INTRODUCED', degree_of_establishment='CULTIVATED' WHERE status='DOMESTICATED';
UPDATE distribution SET establishment_means='INTRODUCED', degree_of_establishment=NULL WHERE status='ALIEN';
UPDATE distribution SET establishment_means='UNCERTAIN', degree_of_establishment=NULL WHERE status='UNCERTAIN';

ALTER TABLE distribution DROP COLUMN status;
DROP TYPE DISTRIBUTIONSTATUS;
```


#### 2025-09-01 XR hangs on copy
```
ALTER TABLE verbatim_source_secondary drop constraint verbatim_source_secondary_dataset_key_verbatim_source_key_fkey;
```

#### 2025-08-28 XR metrics
```
ALTER TABLE dataset_import
  ADD COLUMN merged_taxa_by_rank_count HSTORE,
  ADD COLUMN merged_synonyms_by_rank_count HSTORE,
  ADD COLUMN secondary_source_by_info_count HSTORE;
```

#### 2025-08-21 verbatim_source refactoring
```
CREATE SCHEMA vs;

CREATE TABLE vs.holotypes AS (
  SELECT dataset_key, source_dataset_key, source_id, id as usage_id
  FROM verbatim_source_secondary 
  WHERE type='HOLOTYPE'
);
create index on vs.holotypes (dataset_key, usage_id);
DELETE FROM verbatim_source_secondary WHERE type='HOLOTYPE';

ALTER TABLE verbatim_source_secondary ALTER COLUMN type TYPE TEXT;
DROP TYPE INFOGROUP;
CREATE TYPE INFOGROUP AS ENUM (
  'AUTHORSHIP',
  'PUBLISHED_IN',
  'PARENT',
  'BASIONYM',
  'EXTINCT',
  'TEMPORAL_RANGE',
  'RANK'
);
ALTER TABLE verbatim_source_secondary ALTER COLUMN type TYPE INFOGROUP USING type::INFOGROUP;

CREATE TABLE vs.verbatim_source (
   id INTEGER NOT NULL,
   dataset_key INTEGER NOT NULL,
   sector_key INTEGER,
   source_id TEXT,
   source_entity ENTITYTYPE,
   source_dataset_key INTEGER,
   issues ISSUE[] DEFAULT '{}',
   usage_id TEXT,
   PRIMARY KEY (dataset_key, id)
) PARTITION BY HASH (dataset_key);

CREATE TABLE vs.verbatim_source_secondary (
   verbatim_source_key INTEGER NOT NULL,
   dataset_key INTEGER NOT NULL,
   type INFOGROUP NOT NULL,
   source_id TEXT,
   source_dataset_key INTEGER,
   FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES vs.verbatim_source
) PARTITION BY HASH (dataset_key);
```
In the existing dbs we then need to create the actual partition tables.
We can use the partition command for that, i.e. to create 24 partitions:
> ./partition.sh vs.verbatim_source 24
> ./partition.sh vs.verbatim_source_secondary 24

Now further changes and data migration...
```
ALTER TABLE reference ADD COLUMN verbatim_source_key INTEGER;
ALTER TABLE name ADD COLUMN verbatim_source_key INTEGER;
ALTER TABLE name_usage ADD COLUMN verbatim_source_key INTEGER;
ALTER TABLE name_rel ADD COLUMN verbatim_source_key INTEGER;
ALTER TABLE type_material ADD COLUMN verbatim_source_key INTEGER;
ALTER TABLE taxon_concept_rel ADD COLUMN verbatim_source_key INTEGER;
ALTER TABLE species_interaction ADD COLUMN verbatim_source_key INTEGER;
ALTER TABLE vernacular_name ADD COLUMN verbatim_source_key INTEGER;
ALTER TABLE distribution ADD COLUMN verbatim_source_key INTEGER;
ALTER TABLE treatment ADD COLUMN verbatim_source_key INTEGER;
ALTER TABLE estimate ADD COLUMN verbatim_source_key INTEGER;
ALTER TABLE media ADD COLUMN verbatim_source_key INTEGER;
ALTER TABLE taxon_property ADD COLUMN verbatim_source_key INTEGER;

CREATE SEQUENCE vs.tmp_verbatim_source_id_seq START 1;
INSERT INTO vs.verbatim_source (id, usage_id, dataset_key, sector_key, source_id, source_entity, source_dataset_key, issues) 
SELECT nextval('vs.tmp_verbatim_source_id_seq'::regclass), v.id, v.dataset_key, u.sector_key, v.source_id, 'NAME_USAGE', v.source_dataset_key, v.issues
FROM public.verbatim_source v LEFT JOIN name_usage u ON u.dataset_key=v.dataset_key AND u.id=v.id;

CREATE INDEX ON vs.verbatim_source (dataset_key, usage_id);

INSERT INTO vs.verbatim_source_secondary (verbatim_source_key, dataset_key, type, source_id, source_dataset_key) 
SELECT v.id, v.dataset_key, vs.type, vs.source_id, vs.source_dataset_key
FROM verbatim_source_secondary vs 
  JOIN vs.verbatim_source v ON vs.dataset_key=v.dataset_key AND vs.id=v.usage_id;

UPDATE name_usage SET verbatim_source_key=v.id 
FROM vs.verbatim_source v
WHERE name_usage.dataset_key=v.dataset_key AND name_usage.id=v.usage_id;
CREATE TABLE vs.tmp_nvs AS (
  SELECT distinct on (n.dataset_key, n.id) n.dataset_key, n.id, u.verbatim_source_key 
  FROM name_usage u JOIN name n ON u.dataset_key=n.dataset_key AND u.name_id=n.id
);

CREATE INDEX ON vs.tmp_nvs (dataset_key,id);
ANALYZE vs.tmp_nvs;
UPDATE name n SET verbatim_source_key=vs.verbatim_source_key 
 FROM vs.tmp_nvs vs 
 WHERE n.dataset_key=vs.dataset_key AND n.id=vs.id;
DROP TABLE vs.tmp_nvs;

UPDATE type_material tm SET verbatim_source_key = n.verbatim_source_key 
FROM vs.holotypes h 
  JOIN name_usage u ON u.dataset_key=h.dataset_key AND h.usage_id=u.id
  JOIN name n ON n.dataset_key=h.dataset_key AND n.id=u.name_id
WHERE tm.dataset_key=h.dataset_key AND tm.name_id=n.id;

ALTER TABLE vs.verbatim_source DROP COLUMN usage_id;

CREATE INDEX ON vs.verbatim_source USING GIN(dataset_key, issues);
CREATE INDEX on vs.verbatim_source (dataset_key, id) WHERE array_length(issues, 1) > 0;
CREATE INDEX on vs.verbatim_source (dataset_key, sector_key);
CREATE INDEX on vs.verbatim_source (dataset_key, source_entity);
CREATE INDEX on vs.verbatim_source (dataset_key, source_dataset_key);

CREATE INDEX ON vs.verbatim_source_secondary (dataset_key, verbatim_source_key);
CREATE INDEX ON vs.verbatim_source_secondary (dataset_key, source_dataset_key);
CREATE INDEX ON vs.verbatim_source_secondary (dataset_key, type);

CREATE INDEX ON reference (dataset_key, verbatim_source_key);
CREATE INDEX ON name (dataset_key, verbatim_source_key);
CREATE INDEX ON name_usage (dataset_key, verbatim_source_key);
CREATE INDEX ON name_rel (dataset_key, verbatim_source_key);
CREATE INDEX ON type_material (dataset_key, verbatim_source_key);
CREATE INDEX ON taxon_concept_rel (dataset_key, verbatim_source_key);
CREATE INDEX ON species_interaction (dataset_key, verbatim_source_key);
CREATE INDEX ON vernacular_name (dataset_key, verbatim_source_key);
CREATE INDEX ON distribution (dataset_key, verbatim_source_key);
CREATE INDEX ON treatment (dataset_key, verbatim_source_key);
CREATE INDEX ON estimate (dataset_key, verbatim_source_key);
CREATE INDEX ON media (dataset_key, verbatim_source_key);
CREATE INDEX ON taxon_property (dataset_key, verbatim_source_key);
```

bring the schema live.
the next step is disruptive!
Deploy the new application
```
CREATE SCHEMA vsold;
ALTER TABLE verbatim_source set schema vsold;
ALTER TABLE verbatim_source_secondary set schema vsold;
ALTER TABLE vs.verbatim_source set schema public;
ALTER TABLE vs.verbatim_source_secondary set schema public;

ALTER TABLE verbatim_source_mod0  set schema vsold;
ALTER TABLE verbatim_source_mod1  set schema vsold;
ALTER TABLE verbatim_source_mod10 set schema vsold;
ALTER TABLE verbatim_source_mod11 set schema vsold;
ALTER TABLE verbatim_source_mod12 set schema vsold;
ALTER TABLE verbatim_source_mod13 set schema vsold;
ALTER TABLE verbatim_source_mod14 set schema vsold;
ALTER TABLE verbatim_source_mod15 set schema vsold;
ALTER TABLE verbatim_source_mod16 set schema vsold;
ALTER TABLE verbatim_source_mod17 set schema vsold;
ALTER TABLE verbatim_source_mod18 set schema vsold;
ALTER TABLE verbatim_source_mod19 set schema vsold;
ALTER TABLE verbatim_source_mod2  set schema vsold;
ALTER TABLE verbatim_source_mod20 set schema vsold;
ALTER TABLE verbatim_source_mod21 set schema vsold;
ALTER TABLE verbatim_source_mod22 set schema vsold;
ALTER TABLE verbatim_source_mod23 set schema vsold;
ALTER TABLE verbatim_source_mod3  set schema vsold;
ALTER TABLE verbatim_source_mod4  set schema vsold;
ALTER TABLE verbatim_source_mod5  set schema vsold;
ALTER TABLE verbatim_source_mod6  set schema vsold;
ALTER TABLE verbatim_source_mod7  set schema vsold;
ALTER TABLE verbatim_source_mod8  set schema vsold;
ALTER TABLE verbatim_source_mod9  set schema vsold;
ALTER TABLE verbatim_source_secondary_mod0  set schema vsold;
ALTER TABLE verbatim_source_secondary_mod1  set schema vsold;
ALTER TABLE verbatim_source_secondary_mod10 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod11 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod12 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod13 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod14 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod15 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod16 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod17 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod18 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod19 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod2  set schema vsold;
ALTER TABLE verbatim_source_secondary_mod20 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod21 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod22 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod23 set schema vsold;
ALTER TABLE verbatim_source_secondary_mod3  set schema vsold;
ALTER TABLE verbatim_source_secondary_mod4  set schema vsold;
ALTER TABLE verbatim_source_secondary_mod5  set schema vsold;
ALTER TABLE verbatim_source_secondary_mod6  set schema vsold;
ALTER TABLE verbatim_source_secondary_mod7  set schema vsold;
ALTER TABLE verbatim_source_secondary_mod8  set schema vsold;
ALTER TABLE verbatim_source_secondary_mod9  set schema vsold;

ALTER TABLE vs.verbatim_source_mod0  set schema public;
ALTER TABLE vs.verbatim_source_mod1  set schema public;
ALTER TABLE vs.verbatim_source_mod10 set schema public;
ALTER TABLE vs.verbatim_source_mod11 set schema public;
ALTER TABLE vs.verbatim_source_mod12 set schema public;
ALTER TABLE vs.verbatim_source_mod13 set schema public;
ALTER TABLE vs.verbatim_source_mod14 set schema public;
ALTER TABLE vs.verbatim_source_mod15 set schema public;
ALTER TABLE vs.verbatim_source_mod16 set schema public;
ALTER TABLE vs.verbatim_source_mod17 set schema public;
ALTER TABLE vs.verbatim_source_mod18 set schema public;
ALTER TABLE vs.verbatim_source_mod19 set schema public;
ALTER TABLE vs.verbatim_source_mod2  set schema public;
ALTER TABLE vs.verbatim_source_mod20 set schema public;
ALTER TABLE vs.verbatim_source_mod21 set schema public;
ALTER TABLE vs.verbatim_source_mod22 set schema public;
ALTER TABLE vs.verbatim_source_mod23 set schema public;
ALTER TABLE vs.verbatim_source_mod3  set schema public;
ALTER TABLE vs.verbatim_source_mod4  set schema public;
ALTER TABLE vs.verbatim_source_mod5  set schema public;
ALTER TABLE vs.verbatim_source_mod6  set schema public;
ALTER TABLE vs.verbatim_source_mod7  set schema public;
ALTER TABLE vs.verbatim_source_mod8  set schema public;
ALTER TABLE vs.verbatim_source_mod9  set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod0  set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod1  set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod10 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod11 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod12 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod13 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod14 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod15 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod16 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod17 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod18 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod19 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod2  set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod20 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod21 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod22 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod23 set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod3  set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod4  set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod5  set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod6  set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod7  set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod8  set schema public;
ALTER TABLE vs.verbatim_source_secondary_mod9  set schema public;
```

finally some new constraints & cleanup
```
ALTER TABLE name ADD CONSTRAINT name_dataset_key_verbatim_source_key_fkey FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES verbatim_source DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE name_usage ADD CONSTRAINT name_usage_dataset_key_verbatim_source_key_fkey FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES verbatim_source DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE name_rel ADD CONSTRAINT name_rel_dataset_key_verbatim_source_key_fkey FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES verbatim_source DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE type_material ADD CONSTRAINT type_material_dataset_key_verbatim_source_key_fkey FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES verbatim_source DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE taxon_concept_rel ADD CONSTRAINT taxon_concept_rel_dataset_key_verbatim_source_key_fkey FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES verbatim_source DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE species_interaction ADD CONSTRAINT species_interaction_dataset_key_verbatim_source_key_fkey FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES verbatim_source DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE vernacular_name ADD CONSTRAINT vernacular_name_dataset_key_verbatim_source_key_fkey FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES verbatim_source DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE distribution ADD CONSTRAINT distribution_dataset_key_verbatim_source_key_fkey FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES verbatim_source DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE treatment ADD CONSTRAINT treatment_dataset_key_verbatim_source_key_fkey FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES verbatim_source DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE estimate ADD CONSTRAINT estimate_dataset_key_verbatim_source_key_fkey FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES verbatim_source DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE media ADD CONSTRAINT media_dataset_key_verbatim_source_key_fkey FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES verbatim_source DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE taxon_property ADD CONSTRAINT taxon_property_dataset_key_verbatim_source_key_fkey FOREIGN KEY (dataset_key, verbatim_source_key) REFERENCES verbatim_source DEFERRABLE INITIALLY DEFERRED;


DROP SEQUENCE vs.tmp_verbatim_source_id_seq;
DROP TABLE vs.holotypes;
DROP SCHEMA vs;

DROP TABLE verbatim_source_secondary_old;
DROP TABLE verbatim_source_old;
```

#### 2025-08-15 store all release keys in archive
```sql
ALTER TABLE name_usage_archive ADD COLUMN release_keys INT[];
UPDATE name_usage_archive SET release_keys = array[first_release_key] WHERE first_release_key = last_release_key;
UPDATE name_usage_archive SET release_keys = array[first_release_key, last_release_key] WHERE release_keys IS NULL;
CREATE INDEX ON name_usage_archive using GIN (dataset_key, release_keys);
```

#### 2025-07-11 add tax groups to export props
```sql
ALTER TABLE dataset_export ADD COLUMN add_tax_group BOOLEAN NOT NULL DEFAULT FALSE;
DROP INDEX taxon_metrics_dataset_key_taxon_id_idx;
ALTER TABLE taxon_metrics ADD PRIMARY KEY (dataset_key, taxon_id);
```

#### 2025-07-07 dataset groups
```sql
CREATE TYPE TAXGROUP AS ENUM (
  'Viruses',
  'Prokaryotes',
  'Bacteria',
  'Archaea',
  'Eukaryotes',
  'Protists',
  'Plants',
  'Algae',
  'Bryophytes',
  'Pteridophytes',
  'Angiosperms',
  'Gymnosperms',
  'Fungi',
  'Ascomycetes',
  'Basidiomycetes',
  'Pseudofungi',
  'OtherFungi',
  'Animals',
  'Arthropods',
  'Insects',
  'Coleoptera',
  'Diptera',
  'Lepidoptera',
  'Hymenoptera',
  'Hemiptera',
  'Orthoptera',
  'Trichoptera',
  'OtherInsects',
  'Arachnids',
  'Crustacean',
  'OtherArthropods',
  'Molluscs',
  'Gastropods',
  'Bivalves',
  'OtherMolluscs',
  'Chordates',
  'OtherAnimals'
  );
ALTER TABLE dataset ADD COLUMN taxonomic_group_scope TAXGROUP[];
CREATE INDEX ON dataset USING GIN (taxonomic_group_scope);
```

#### 2025-06-27 new issues
```sql
ALTER TYPE ISSUE ADD VALUE 'SYNONYM_WITH_TAXON_PROPERTY';
```

#### 2025-06-19 log table
```sql
ALTER TYPE TREATMENTFORMAT ADD VALUE 'PDF';

CREATE TYPE APILOG_HTTPMETHOD AS ENUM (
  'GET',
  'HEAD',
  'POST',
  'PUT',
  'DELETE',
  'CONNECT',
  'OPTIONS',
  'TRACE',
  'PATCH',
  'OTHER'
);

CREATE TABLE api_logs(
  date TIMESTAMP WITHOUT TIME ZONE NOT NULL,
  duration INT,
  method APILOG_HTTPMETHOD,
  response_code INT,
  dataset_key INT,
  "user" INT,
  request TEXT,
  agent TEXT
) PARTITION BY RANGE (date);

CREATE INDEX ON api_logs(date);
CREATE INDEX ON api_logs(duration);
CREATE INDEX ON api_logs(method);
CREATE INDEX ON api_logs(response_code);
CREATE INDEX ON api_logs(dataset_key);
CREATE INDEX ON api_logs("user");
CREATE INDEX ON api_logs(request text_pattern_ops);

CREATE TABLE api_logs_2025 PARTITION OF api_logs FOR VALUES FROM (timestamp '2025-01-01 00:00:00') TO (timestamp '2026-01-01 00:00:00');
CREATE TABLE api_logs_2026 PARTITION OF api_logs FOR VALUES FROM (timestamp '2026-01-01 00:00:00') TO (timestamp '2027-01-01 00:00:00');
CREATE TABLE api_logs_default PARTITION OF api_logs DEFAULT;

-- drop old analytics tables
DROP TABLE api_analytics;
```

#### 2025-06-05 sector index for sources
```sql
CREATE INDEX ON sector (dataset_key, subject_dataset_key);
```

#### 2025-05-25 new issue
```sql
ALTER TYPE ISSUE ADD VALUE 'SYNONYM_RANK_DIFFERS';
```

#### 2025-05-21 add infrageneric field to ES mappings
```bash
curl -H "Content-Type: application/json" -X PUT "http://esm.checklistbank.org:9200/clb/_mapping" -d'
{
  "properties": {
    "nameStrings": {
      "properties": {
        "infragenericEpithet": {
          "type": "keyword",
          "index": false,
          "fields": {
            "sac": {
              "type": "text",
              "analyzer": "sciname_autocomplete_indextime",
              "search_analyzer": "sciname_whole_words"
            },
            "sic": {
              "type": "text",
              "analyzer": "sciname_ignore_case"
            }
          }
        }
      }
    }
  }
}'
```

#### 2025-05-13 new NO_SPECIES_INCLUDED issue

```sql
ALTER TYPE ISSUE ADD VALUE 'PARENT_GENUS_MISSING';
ALTER TYPE ISSUE ADD VALUE 'NO_SPECIES_INCLUDED';
```

### 2025-04-30 make all foreign keys to name_usage deferrable and all deferrable FKs initially deferred
```sql
-- name related
ALTER TABLE name_match DROP CONSTRAINT name_match_dataset_key_name_id_fkey; 
ALTER TABLE name_match ADD CONSTRAINT name_match_dataset_key_name_id_fkey FOREIGN KEY (dataset_key, name_id) REFERENCES name(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE name_rel DROP CONSTRAINT name_rel_dataset_key_name_id_fkey;
ALTER TABLE name_rel ADD CONSTRAINT name_rel_dataset_key_name_id_fkey FOREIGN KEY (dataset_key, name_id) REFERENCES name(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE name_rel DROP CONSTRAINT name_rel_dataset_key_related_name_id_fkey; 
ALTER TABLE name_rel ADD CONSTRAINT name_rel_dataset_key_related_name_id_fkey FOREIGN KEY (dataset_key, related_name_id) REFERENCES name(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE type_material DROP CONSTRAINT type_material_dataset_key_name_id_fkey; 
ALTER TABLE type_material ADD CONSTRAINT type_material_dataset_key_name_id_fkey FOREIGN KEY (dataset_key, name_id) REFERENCES name(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE name_usage DROP CONSTRAINT name_usage_dataset_key_name_id_fkey;
ALTER TABLE name_usage ADD CONSTRAINT name_usage_dataset_key_name_id_fkey FOREIGN KEY (dataset_key, name_id) REFERENCES name(dataset_key, id) NOT DEFERRABLE;

-- name usage related
ALTER TABLE verbatim_source DROP CONSTRAINT verbatim_source_dataset_key_id_fkey;
ALTER TABLE verbatim_source ADD CONSTRAINT verbatim_source_dataset_key_id_fkey FOREIGN KEY (dataset_key, id) REFERENCES name_usage(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE verbatim_source_secondary DROP CONSTRAINT verbatim_source_secondary_dataset_key_id_fkey;
ALTER TABLE verbatim_source_secondary ADD CONSTRAINT verbatim_source_secondary_dataset_key_id_fkey FOREIGN KEY (dataset_key, id) REFERENCES name_usage(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE taxon_concept_rel DROP CONSTRAINT taxon_concept_rel_dataset_key_taxon_id_fkey;
ALTER TABLE taxon_concept_rel ADD CONSTRAINT taxon_concept_rel_dataset_key_taxon_id_fkey FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE taxon_concept_rel DROP CONSTRAINT taxon_concept_rel_dataset_key_related_taxon_id_fkey;
ALTER TABLE taxon_concept_rel ADD CONSTRAINT taxon_concept_rel_dataset_key_related_taxon_id_fkey FOREIGN KEY (dataset_key, related_taxon_id) REFERENCES name_usage(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE species_interaction DROP CONSTRAINT species_interaction_dataset_key_taxon_id_fkey;
ALTER TABLE species_interaction ADD CONSTRAINT species_interaction_dataset_key_taxon_id_fkey FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE species_interaction DROP CONSTRAINT species_interaction_dataset_key_related_taxon_id_fkey;
ALTER TABLE species_interaction ADD CONSTRAINT species_interaction_dataset_key_related_taxon_id_fkey FOREIGN KEY (dataset_key, related_taxon_id) REFERENCES name_usage(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE vernacular_name DROP CONSTRAINT vernacular_name_dataset_key_taxon_id_fkey;
ALTER TABLE vernacular_name ADD CONSTRAINT vernacular_name_dataset_key_taxon_id_fkey FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE distribution DROP CONSTRAINT distribution_dataset_key_taxon_id_fkey;
ALTER TABLE distribution ADD CONSTRAINT distribution_dataset_key_taxon_id_fkey FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE media DROP CONSTRAINT media_dataset_key_taxon_id_fkey;
ALTER TABLE media ADD CONSTRAINT media_dataset_key_taxon_id_fkey FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE taxon_property DROP CONSTRAINT taxon_property_dataset_key_taxon_id_fkey;
ALTER TABLE taxon_property ADD CONSTRAINT taxon_property_dataset_key_taxon_id_fkey FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE treatment DROP CONSTRAINT treatment_dataset_key_id_fkey;
ALTER TABLE treatment ADD CONSTRAINT treatment_dataset_key_id_fkey FOREIGN KEY (dataset_key, id) REFERENCES name_usage(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;
```

#### 2025-04-14 add 2nd source entity
```
ALTER TABLE verbatim_source_secondary ADD COLUMN source_entity ENTITYTYPE;
UPDATE verbatim_source_secondary SET source_entity='NAME_USAGE' WHERE source_id IS NOT NULL;
```

#### 2025-04-10 remove id reports
```
DROP TABLE id_report;
CREATE INDEX ON name_usage_archive (dataset_key, first_release_key);
ALTER TABLE name_usage_archive ADD COLUMN accepted SIMPLE_NAME;
```
Then rebuild all name archives for all projects!

#### 2025-04-08 new sector merge metrics
```
ALTER TABLE sector_import ADD COLUMN secondary_source_by_info_count HSTORE;
```

#### 2025-04-08 new gazeteer
```
ALTER TABLE distribution ALTER COLUMN GAZETTEER TYPE TEXT;
DROP TYPE GAZETTEER;
CREATE TYPE GAZETTEER AS ENUM (
  'TDWG',
  'ISO',
  'FAO',
  'LONGHURST',
  'REALM',
  'IHO',
  'MRGID',
  'TEXT'
);
ALTER TABLE distribution ALTER COLUMN GAZETTEER TYPE GAZETTEER USING GAZETTEER::GAZETTEER;
```

#### 2025-04-04 new vernacular issue
```
ALTER TYPE ISSUE ADD VALUE 'VERNACULAR_NAME_UNLIKELY';
```

#### 2025-03-25 classification desimple function
```
-- transform a simple name array into an array of just names
CREATE OR REPLACE FUNCTION sn2text_array(v_classification simple_name[]) RETURNS text[] AS $$
  SELECT array_agg((n).name) FROM unnest(v_classification) AS n
$$ LANGUAGE SQL;
```

#### 2025-02-12 add missing export fields
```
CREATE TYPE TABFORMAT AS ENUM (
  'CSV',
  'TSV'
);

ALTER TABLE dataset_export ADD COLUMN add_classification BOOLEAN NOT NULL DEFAULT false; 
ALTER TABLE dataset_export ADD COLUMN tab_format TABFORMAT; 
```

#### 2025-01-20 move release settings to file
```
UPDATE dataset SET settings = ((((((((((settings - 'release alias template') 
 - 'release title template')
 - 'release version template') 
 - 'release description template')
 - 'release remove bare names')
 - 'release add source authors')
 - 'release add contributors')
 - 'release author source exclusion')
 - 'release issue source dois')
 - 'release prepare downloads');
```

#### 2025-01-14 new name issue
```
ALTER TYPE ISSUE ADD VALUE 'NAME_PHRASE_UNLIKELY';
```

#### 2024-12-05 taxon metrics
```
ALTER TABLE name_usage DROP COLUMN dataset_sectors;

CREATE TABLE taxon_metrics (
  taxon_id TEXT NOT NULL,
  dataset_key INTEGER NOT NULL,
  depth INTEGER,
  max_depth INTEGER,
  taxon_count INTEGER,
  species_count INTEGER,
  child_count INTEGER,
  child_extant_count INTEGER,
  lft INTEGER,
  rgt INTEGER,
  taxa_by_rank_count HSTORE,
  species_by_source_count HSTORE,
  classification SIMPLE_NAME[],
  source_dataset_keys INTEGER[]
) PARTITION BY HASH (dataset_key);
CREATE INDEX ON taxon_metrics (dataset_key, taxon_id);
CREATE INDEX ON taxon_metrics (dataset_key, lft);
CREATE INDEX ON taxon_metrics (dataset_key, rgt);
```
In the existing dbs we then need to create the actual partition tables.
We can use the partition command for that, i.e. to create 24 partitions:
> ./partition.sh taxon_metrics 24


#### 2024-11-20 new extinct_filter on sector
```
ALTER TABLE sector ADD COLUMN extinct_filter BOOLEAN;
```

#### 2024-11-18 new name validation issue
```
ALTER TYPE ISSUE ADD VALUE 'AUTHORSHIP_UNLIKELY';
```

#### 2024-11-13 license enum
```
ALTER TABLE dataset ALTER COLUMN license TYPE TEXT;
ALTER TABLE dataset_archive ALTER COLUMN license TYPE TEXT;
ALTER TABLE dataset_source ALTER COLUMN license TYPE TEXT;
ALTER TABLE dataset_patch ALTER COLUMN license TYPE TEXT;

ALTER TABLE media ALTER COLUMN license TYPE TEXT;

DROP TYPE LICENSE;

CREATE TYPE LICENSE AS ENUM (
  'CC0',
  'CC_BY',
  'CC_BY_NC',
  'UNSPECIFIED',
  'OTHER'
);


UPDATE dataset SET license='OTHER' WHERE license NOT IN ('CC0','CC_BY','CC_BY_NC','UNSPECIFIED','OTHER');
UPDATE dataset_archive SET license='OTHER' WHERE license NOT IN ('CC0','CC_BY','CC_BY_NC','UNSPECIFIED','OTHER');
UPDATE dataset_source SET license='OTHER' WHERE license NOT IN ('CC0','CC_BY','CC_BY_NC','UNSPECIFIED','OTHER');
UPDATE dataset_patch SET license='OTHER' WHERE license NOT IN ('CC0','CC_BY','CC_BY_NC','UNSPECIFIED','OTHER');

ALTER TABLE dataset ALTER COLUMN license TYPE LICENSE using license::LICENSE;
ALTER TABLE dataset_archive ALTER COLUMN license TYPE LICENSE using license::LICENSE;
ALTER TABLE dataset_source ALTER COLUMN license TYPE LICENSE using license::LICENSE;
ALTER TABLE dataset_patch ALTER COLUMN license TYPE LICENSE using license::LICENSE;

UPDATE media SET license='OTHER' WHERE license NOT IN ('CC0','CC_BY','CC_BY_NC','UNSPECIFIED','OTHER');
ALTER TABLE media ALTER COLUMN license TYPE LICENSE using license::LICENSE;
```

#### 2024-09-26 conversion_description
```
ALTER TABLE dataset ADD COLUMN conversion_description TEXT,
                    ADD COLUMN conversion_url TEXT;
ALTER TABLE dataset_archive ADD COLUMN conversion_description TEXT,
                            ADD COLUMN conversion_url TEXT;
ALTER TABLE dataset_source ADD COLUMN conversion_description TEXT,
                           ADD COLUMN conversion_url TEXT;
ALTER TABLE dataset_patch ADD COLUMN conversion_description TEXT,
                          ADD COLUMN conversion_url TEXT;  
```

#### 2024-09-24 holotype infogroup
```
ALTER TYPE INFOGROUP ADD VALUE 'HOLOTYPE';
```

#### 2024-09-19 add more entities to vocab
```
ALTER TYPE ENTITYTYPE ADD VALUE 'SYNONYM' AFTER 'NAME_USAGE';
ALTER TYPE ENTITYTYPE ADD VALUE 'TAXON' AFTER 'NAME_USAGE';
```

#### 2024-09-05 remove UPDATE RECURSIVE
```
ALTER TABLE decision ALTER COLUMN mode TYPE text;
DROP TYPE EDITORIALDECISION_MODE;
CREATE TYPE EDITORIALDECISION_MODE AS ENUM (
'BLOCK',
'REVIEWED',
'UPDATE',
'IGNORE'
);
ALTER TABLE decision ALTER COLUMN mode TYPE EDITORIALDECISION_MODE USING mode::EDITORIALDECISION_MODE;
```


#### 2024-08-14 update legacy issue values
!!! This caused the prod server to crash with 360g of wal logs !!!
we have NOT EXECUTED THIS ON PROD !

remove IDENTIFIER_WITHOUT_SCHEME in favor over IDENTIFIER_WITHOUT_SCOPE
```
UPDATE verbatim SET issues = array_remove(issues, 'IDENTIFIER_WITHOUT_SCHEME'::ISSUE) WHERE issues && ARRAY['IDENTIFIER_WITHOUT_SCHEME'::ISSUE];
UPDATE verbatim_source SET issues = array_remove(issues, 'IDENTIFIER_WITHOUT_SCHEME'::ISSUE) WHERE issues && ARRAY['IDENTIFIER_WITHOUT_SCHEME'::ISSUE];
UPDATE dataset_import SET issues_by_issue_count = delete(issues_by_issue_count, array['IDENTIFIER_WITHOUT_SCHEME']);
UPDATE sector_import SET issues_by_issue_count = delete(issues_by_issue_count, array['IDENTIFIER_WITHOUT_SCHEME']);
```

now change the issue enumeration in pg
```
ALTER TYPE ISSUE RENAME TO ISSUE_OLD;

CREATE TYPE ISSUE AS ENUM (
  'NOT_INTERPRETED',
  'ESCAPED_CHARACTERS',
  'REFERENCE_ID_INVALID',
  'ID_NOT_UNIQUE',
  'URL_INVALID',
  'PARTIAL_DATE',
  'PREVIOUS_LINE_SKIPPED',
  'SELF_REFERENCED_RELATION',
  'UNPARSABLE_NAME',
  'PARTIALLY_PARSABLE_NAME',
  'UNPARSABLE_AUTHORSHIP',
  'DOUBTFUL_NAME',
  'INCONSISTENT_AUTHORSHIP',
  'INCONSISTENT_NAME',
  'PARSED_NAME_DIFFERS',
  'UNUSUAL_NAME_CHARACTERS',
  'MULTI_WORD_EPITHET',
  'UPPERCASE_EPITHET',
  'CONTAINS_REFERENCE',
  'NULL_EPITHET',
  'BLACKLISTED_EPITHET',
  'SUBSPECIES_ASSIGNED',
  'LC_MONOMIAL',
  'INDETERMINED',
  'HIGHER_RANK_BINOMIAL',
  'QUESTION_MARKS_REMOVED',
  'REPL_ENCLOSING_QUOTE',
  'MISSING_GENUS',
  'NOMENCLATURAL_STATUS_INVALID',
  'AUTHORSHIP_CONTAINS_NOMENCLATURAL_NOTE',
  'CONFLICTING_NOMENCLATURAL_STATUS',
  'NOMENCLATURAL_CODE_INVALID',
  'BASIONYM_AUTHOR_MISMATCH',
  'BASIONYM_DERIVED',
  'HOMOTYPIC_CONSOLIDATION_UNRESOLVED',
  'CHAINED_BASIONYM',
  'NAME_NOT_UNIQUE',
  'POTENTIAL_CHRESONYM',
  'PUBLISHED_BEFORE_GENUS',
  'BASIONYM_ID_INVALID',
  'RANK_INVALID',
  'UNMATCHED_NAME_BRACKETS',
  'TRUNCATED_NAME',
  'DUPLICATE_NAME',
  'NAME_VARIANT',
  'AUTHORSHIP_CONTAINS_TAXONOMIC_NOTE',
  'TYPE_STATUS_INVALID',
  'LAT_LON_INVALID',
  'ALTITUDE_INVALID',
  'COUNTRY_INVALID',
  'TAXON_VARIANT',
  'TAXON_ID_INVALID',
  'NAME_ID_INVALID',
  'PARENT_ID_INVALID',
  'ACCEPTED_ID_INVALID',
  'ACCEPTED_NAME_MISSING',
  'PARENT_SPECIES_MISSING',
  'TAXONOMIC_STATUS_INVALID',
  'PROVISIONAL_STATUS_INVALID',
  'ENVIRONMENT_INVALID',
  'IS_EXTINCT_INVALID',
  'NAME_CONTAINS_EXTINCT_SYMBOL',
  'GEOTIME_INVALID',
  'SCRUTINIZER_DATE_INVALID',
  'CHAINED_SYNONYM',
  'PARENT_CYCLE',
  'SYNONYM_PARENT',
  'CLASSIFICATION_RANK_ORDER_INVALID',
  'CLASSIFICATION_NOT_APPLIED',
  'PARENT_NAME_MISMATCH',
  'DERIVED_TAXONOMIC_STATUS',
  'TAXONOMIC_STATUS_DOUBTFUL',
  'SYNONYM_DATA_MOVED',
  'SYNONYM_DATA_REMOVED',
  'REFTYPE_INVALID',
  'ACCORDING_TO_CONFLICT',
  'VERNACULAR_NAME_INVALID',
  'VERNACULAR_LANGUAGE_INVALID',
  'VERNACULAR_SEX_INVALID',
  'VERNACULAR_COUNTRY_INVALID',
  'VERNACULAR_NAME_TRANSLITERATED',
  'DISTRIBUTION_INVALID',
  'DISTRIBUTION_AREA_INVALID',
  'DISTRIBUTION_STATUS_INVALID',
  'DISTRIBUTION_GAZETEER_INVALID',
  'MEDIA_CREATED_DATE_INVALID',
  'UNPARSABLE_YEAR',
  'UNLIKELY_YEAR',
  'MULTIPLE_PUBLISHED_IN_REFERENCES',
  'UNPARSABLE_REFERENCE',
  'UNPARSABLE_REFERENCE_TYPE',
  'UNMATCHED_REFERENCE_BRACKETS',
  'CITATION_CONTAINER_TITLE_UNPARSED',
  'CITATION_DETAILS_UNPARSED',
  'CITATION_AUTHORS_UNPARSED',
  'CITATION_UNPARSED',
  'UNPARSABLE_TREATMENT',
  'UNPARSABLE_TREAMENT_FORMAT',
  'ESTIMATE_INVALID',
  'ESTIMATE_TYPE_INVALID',
  'INVISIBLE_CHARACTERS',
  'HOMOGLYPH_CHARACTERS',
  'RELATED_NAME_MISSING',
  'DIACRITIC_CHARACTERS',
  'MULTI_WORD_MONOMIAL',
  'WRONG_MONOMIAL_CASE',
  'AUTHORSHIP_REMOVED',
  'DOI_NOT_FOUND',
  'DOI_UNRESOLVED',
  'TYPE_MATERIAL_SEX_INVALID',
  'IDENTIFIER_WITHOUT_SCOPE',
  'HOMOTYPIC_CONSOLIDATION',
  'SYNC_OUTSIDE_TARGET',
  'MULTIPLE_BASIONYMS',
  'PUBLISHED_YEAR_CONFLICT',
  'MULTILINE_RECORD',
  'NOTHO_INVALID',
  'ORIGINAL_SPELLING_INVALID',
  'UNINOMIAL_FIELD_MISPLACED',
  'INFRAGENERIC_FIELD_MISPLACED',
  'ORDINAL_INVALID',
  'GENDER_INVALID',
  'GENDER_AGREEMENT_NOT_APPLICABLE',
  'NOTHO_NOT_APPLICABLE',
  'VERNACULAR_PREFERRED',
  'DOI_INVALID',
  'RANK_NAME_SUFFIX_CONFLICT'
);

ALTER TABLE verbatim_source ADD COLUMN issues2 ISSUE[];
UPDATE verbatim_source SET issues2 = (issues::text[])::ISSUE[];
CREATE INDEX ON verbatim_source USING GIN(dataset_key, issues2);
ALTER TABLE verbatim_source RENAME COLUMN issues TO issues_old;
ALTER TABLE verbatim_source RENAME COLUMN issues2 TO issues;
ALTER TABLE verbatim_source DROP COLUMN issues_old;

ALTER TABLE verbatim ADD COLUMN issues2 ISSUE[];
UPDATE verbatim SET issues2 = (issues::text[])::ISSUE[];
CREATE INDEX ON verbatim USING GIN (dataset_key, issues2);
ALTER TABLE verbatim RENAME COLUMN issues TO issues_old;
ALTER TABLE verbatim RENAME COLUMN issues2 TO issues;
ALTER TABLE verbatim DROP COLUMN issues_old;

DROP TYPE ISSUE_OLD;
```

#### 2024-07-15 new info group 
```
ALTER TYPE INFOGROUP ADD VALUE 'RANK';
```

#### 2024-07-08 new match type for ported GBIF matching
```
ALTER TYPE MATCHTYPE ADD VALUE 'HIGHERRANK';
```

#### 2024-06-11 limit full text search dataset content
```
ALTER TABLE dataset ADD column
doc2 tsvector GENERATED ALWAYS AS (
setweight(to_tsvector('dataset', f_unaccent(coalesce(alias,''))), 'A') ||
setweight(to_tsvector('dataset', f_unaccent(coalesce(key::text, ''))), 'A') ||
setweight(to_tsvector('dataset', f_unaccent(coalesce(doi, ''))), 'B') ||
setweight(to_tsvector('dataset', f_unaccent(coalesce(title,''))), 'B') ||
setweight(to_tsvector('dataset', f_unaccent(coalesce(array_str(keyword),''))), 'B') ||
setweight(to_tsvector('dataset', f_unaccent(coalesce(geographic_scope,''))), 'C') ||
setweight(to_tsvector('dataset', f_unaccent(coalesce(taxonomic_scope,''))), 'C') ||
setweight(to_tsvector('dataset', f_unaccent(coalesce(temporal_scope,''))), 'C') ||
setweight(to_tsvector('dataset', f_unaccent(coalesce(issn, ''))), 'C') ||
setweight(to_tsvector('dataset', f_unaccent(coalesce(gbif_key::text,''))), 'C')  ||
setweight(to_tsvector('dataset', f_unaccent(coalesce(identifier::text, ''))), 'C') ||
setweight(to_tsvector('dataset', f_unaccent(coalesce(agent_str(contact), ''))), 'C') ||
setweight(to_tsvector('dataset', f_unaccent( left(
coalesce(description, '') ||
coalesce(agent_str(publisher), '') ||
coalesce(agent_str(creator), '') ||
coalesce(agent_str(editor), '') ||
coalesce(agent_str(contributor), '')
, 1024*1024))), 'D')
) STORED;

ALTER TABLE dataset DROP column doc;
ALTER TABLE dataset RENAME column doc2 to doc;
```

#### 2024-05-08 new code
```
ALTER TYPE NOMCODE ADD VALUE 'PHYLOGENETIC';
ALTER TYPE NOMCODE RENAME VALUE 'PHYTOSOCIOLOGICAL' to 'PHYTO';
ALTER TYPE NOMCODE RENAME VALUE 'PHYLOGENETIC' to 'PHYLO';
```

### 2024-04-24 latest dataset attempt state
```sql
ALTER TABLE dataset_export DROP COLUMN modified_by;
ALTER TABLE dataset_export DROP COLUMN modified;
ALTER TABLE dataset_export ADD COLUMN extinct BOOLEAN;
```


### 2024-04-24 latest dataset attempt state
```sql
CREATE VIEW v_last_dataset_import AS
 SELECT distinct on (dataset_key) dataset_key, attempt
 FROM dataset_import
 ORDER BY dataset_key, attempt DESC;
```

### 2024-04-24 change info group
```sql
ALTER TABLE verbatim_source_secondary ALTER COLUMN type TYPE text;
DROP TYPE INFOGROUP;
CREATE TYPE INFOGROUP AS ENUM (
  'AUTHORSHIP',
  'PUBLISHED_IN',
  'PARENT',
  'BASIONYM',
  'EXTINCT',
  'TEMPORAL_RANGE'
);
ALTER TABLE verbatim_source_secondary ALTER COLUMN type TYPE INFOGROUP USING type::INFOGROUP;
```

### 2024-02-14 add keep_original_name to decisions
```sql
ALTER TABLE decision ADD COLUMN keep_original_name BOOLEAN;
```

### 2024-01-24 keep gbif keys on dataset source archive
```sql
ALTER TABLE dataset ADD COLUMN last_import_attempt TIMESTAMP WITHOUT TIME ZONE;

CREATE TABLE _last_imports AS (
  SELECT dataset_key, MAX(attempt) AS attempt FROM dataset_import GROUP BY dataset_key
);
UPDATE dataset d SET last_import_attempt = di.finished 
 FROM _last_imports li, dataset_import di 
 WHERE li.dataset_key = d.key
  AND di.dataset_key=d.key
  AND li.attempt=di.attempt
;
DROP TABLE _last_imports;
DELETE from dataset_import where state='UNCHANGED';


ALTER TABLE dataset_import ALTER COLUMN state TYPE text;
ALTER TABLE sector_import ALTER COLUMN state TYPE text;
DROP TYPE IMPORTSTATE;
CREATE TYPE IMPORTSTATE AS ENUM (
  'WAITING',
  'PREPARING',
  'DOWNLOADING',
  'PROCESSING',
  'DELETING',
  'INSERTING',
  'MATCHING',
  'INDEXING',
  'ANALYZING',
  'ARCHIVING',
  'EXPORTING',
  'FINISHED',
  'CANCELED',
  'FAILED'
);
ALTER TABLE dataset_import ALTER COLUMN state TYPE IMPORTSTATE using state::IMPORTSTATE;
ALTER TABLE sector_import ALTER COLUMN state TYPE IMPORTSTATE using state::IMPORTSTATE;



ALTER TABLE dataset_archive
 ADD COLUMN gbif_key UUID,
 ADD COLUMN gbif_publisher_key UUID;

ALTER TABLE dataset_source
 ADD COLUMN gbif_key UUID,
 ADD COLUMN gbif_publisher_key UUID;
 
 
UPDATE dataset_archive a SET gbif_key = d.gbif_key, gbif_publisher_key = d.gbif_publisher_key
  FROM dataset d
  WHERE d.key=a.key;

UPDATE dataset_source a SET gbif_key = d.gbif_key, gbif_publisher_key = d.gbif_publisher_key
  FROM dataset d
  WHERE d.key=a.key;
```

### 2024-01-19 publisher
```sql
CREATE TABLE sector_publisher (
id UUID NOT NULL,
dataset_key INTEGER NOT NULL REFERENCES dataset,
alias TEXT,
title TEXT,
description TEXT,
created_by INTEGER NOT NULL,
modified_by INTEGER NOT NULL,
created TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
modified TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
PRIMARY KEY (dataset_key, id)
);
CREATE INDEX ON sector_publisher (dataset_key);
```

### 2023-12-07 global id index
```sql
CREATE INDEX ON name_usage(id);
```

### 2023-11-24 RANK_NAME_SUFFIX_CONFLICT issue
```sql
ALTER TYPE ISSUE ADD VALUE 'RANK_NAME_SUFFIX_CONFLICT';
```

### 2023-11-23 adjust deferrable constraints
some constraints need to be deferrable to delete orphans. These have gone in the live dbs, so this will make sure they are all deferrable:
```sql
ALTER TABLE name_match ALTER CONSTRAINT name_match_dataset_key_name_id_fkey DEFERRABLE;
ALTER TABLE type_material ALTER CONSTRAINT type_material_dataset_key_name_id_fkey DEFERRABLE;
ALTER TABLE name_rel ALTER CONSTRAINT name_rel_dataset_key_name_id_fkey DEFERRABLE;
ALTER TABLE name_rel ALTER CONSTRAINT name_rel_dataset_key_related_name_id_fkey DEFERRABLE;
```

### 2023-11-22 missing export filter props
```sql
ALTER TABLE dataset_export ADD COLUMN bare_names BOOLEAN NOT NULL DEFAULT FALSE;
ALTER TABLE dataset_export ADD COLUMN extended BOOLEAN NOT NULL DEFAULT FALSE;
-- we put the simple feature live on that day
UPDATE dataset_export SET extended=TRUE WHERE created < '2023-11-07' AND format IN ('DWCA','COLDP');  
```

### 2023-11-20 publisher aliases
```sql
UPDATE dataset SET alias='PLZ' || key WHERE deleted is null and (alias is null OR alias LIKE 'Plazi%') and gbif_publisher_key=plaziGbifKey();
UPDATE dataset SET alias='ZK' || key WHERE deleted is null and (alias is null OR alias LIKE 'ZooKey%') and gbif_publisher_key='bb922300-7ddb-11de-a300-90ac77aa923f';
UPDATE dataset SET alias='BDJ' || key WHERE deleted is null and alias is null and gbif_publisher_key='750a8724-fa66-4c27-b645-bd58ac5ee010';
UPDATE dataset SET alias='ISSG' || key WHERE deleted is null and alias is null and gbif_publisher_key='cdef28b1-db4e-4c58-aa71-3c5238c2d0b5';
UPDATE dataset SET alias='SNSB' || key WHERE deleted is null and alias is null and gbif_publisher_key='0674aea0-a7e1-11d8-9534-b8a03c50a862';
```

### 2023-11-08 invalid DOI issue
```sql
ALTER TYPE ISSUE ADD VALUE 'DOI_INVALID';
```

### 2023-11-06 scrutinizer_id
```sql
ALTER TABLE name_usage ADD COLUMN scrutinizer_id TEXT;
ALTER TABLE dataset_import ADD COLUMN taxa_by_scrutinizer_count HSTORE;
ALTER TABLE sector_import ADD COLUMN taxa_by_scrutinizer_count HSTORE;
```

### 2023-10-31 classification max depth metrics
```sql
ALTER TABLE dataset_import ADD COLUMN max_classification_depth INTEGER;
```

### 2023-11-01 etymology and urlFormatter
```sql
ALTER TABLE name ADD COLUMN etymology TEXT;
ALTER TABLE name_usage_archive ADD COLUMN n_etymology TEXT;

ALTER TABLE dataset ADD COLUMN url_formatter HSTORE;
ALTER TABLE dataset_archive ADD COLUMN url_formatter HSTORE;
ALTER TABLE dataset_source ADD COLUMN url_formatter HSTORE;
ALTER TABLE dataset_patch ADD COLUMN url_formatter HSTORE;

ALTER TYPE ENTITYTYPE ADD VALUE 'AUTHOR' AFTER 'ANY';
```

### 2023-10-31 name match metrics
```sql
ALTER TABLE dataset_import ADD COLUMN names_by_match_type_count HSTORE;
ALTER TABLE sector_import ADD COLUMN names_by_match_type_count HSTORE;
```

### 2023-10-26 store no match results
```sql
ALTER TABLE name_match ALTER COLUMN index_id DROP NOT NULL,
                       ALTER COLUMN type SET NOT NULL;
ALTER TABLE name_usage_archive_match ALTER COLUMN index_id DROP NOT NULL,
                       ALTER COLUMN type SET NOT NULL;                       
```

### 2023-10-25 section ranks
```sql
DROP FUNCTION IF EXISTS ambiguousRanks;

ALTER TYPE RANK ADD VALUE 'SUBDOMAIN' AFTER 'DOMAIN';
ALTER TYPE RANK ADD VALUE 'INFRADOMAIN' AFTER 'SUBDOMAIN';
ALTER TYPE RANK ADD VALUE 'EMPIRE' AFTER 'INFRADOMAIN';
ALTER TYPE RANK ADD VALUE 'CLAUDIUS' BEFORE 'GIGACLASS';
ALTER TYPE RANK ADD VALUE 'GIGAFAMILY' BEFORE 'MEGAFAMILY';
ALTER TYPE RANK ADD VALUE 'SUPERSECTION_ZOOLOGY' AFTER 'PARVORDER';
ALTER TYPE RANK ADD VALUE 'SECTION_ZOOLOGY' AFTER 'SUPERSECTION_ZOOLOGY';
ALTER TYPE RANK ADD VALUE 'SUBSECTION_ZOOLOGY' AFTER 'SECTION_ZOOLOGY';

ALTER TYPE RANK RENAME VALUE 'SUPERSECTION' TO 'SUPERSECTION_BOTANY';
ALTER TYPE RANK RENAME VALUE 'SECTION' TO 'SECTION_BOTANY';
ALTER TYPE RANK RENAME VALUE 'SUBSECTION' TO 'SUBSECTION_BOTANY';

-- update dataset metrics
UPDATE dataset_import SET names_by_rank_count = names_by_rank_count - ARRAY['SUPERSECTION','SECTION','SUBSECTION'] 
  || hstore('SUPERSECTION_BOTANY', names_by_rank_count -> 'SUPERSECTION') 
  || hstore('SECTION_BOTANY', names_by_rank_count -> 'SECTION') 
  || hstore('SUBSECTION_BOTANY', names_by_rank_count -> 'SUBSECTION') 
  WHERE names_by_rank_count ?| ARRAY['SUPERSECTION','SECTION','SUBSECTION'];

UPDATE dataset_import SET synonyms_by_rank_count = synonyms_by_rank_count - ARRAY['SUPERSECTION','SECTION','SUBSECTION'] 
  || hstore('SUPERSECTION_BOTANY', synonyms_by_rank_count -> 'SUPERSECTION') 
  || hstore('SECTION_BOTANY', synonyms_by_rank_count -> 'SECTION') 
  || hstore('SUBSECTION_BOTANY', synonyms_by_rank_count -> 'SUBSECTION') 
  WHERE synonyms_by_rank_count ?| ARRAY['SUPERSECTION','SECTION','SUBSECTION'];

UPDATE dataset_import SET taxa_by_rank_count = taxa_by_rank_count - ARRAY['SUPERSECTION','SECTION','SUBSECTION'] 
  || hstore('SUPERSECTION_BOTANY', taxa_by_rank_count -> 'SUPERSECTION') 
  || hstore('SECTION_BOTANY', taxa_by_rank_count -> 'SECTION') 
  || hstore('SUBSECTION_BOTANY', taxa_by_rank_count -> 'SUBSECTION') 
  WHERE taxa_by_rank_count ?| ARRAY['SUPERSECTION','SECTION','SUBSECTION'];

UPDATE dataset_import SET extinct_taxa_by_rank_count = extinct_taxa_by_rank_count - ARRAY['SUPERSECTION','SECTION','SUBSECTION'] 
  || hstore('SUPERSECTION_BOTANY', extinct_taxa_by_rank_count -> 'SUPERSECTION') 
  || hstore('SECTION_BOTANY', extinct_taxa_by_rank_count -> 'SECTION') 
  || hstore('SUBSECTION_BOTANY', extinct_taxa_by_rank_count -> 'SUBSECTION') 
  WHERE extinct_taxa_by_rank_count ?| ARRAY['SUPERSECTION','SECTION','SUBSECTION'];


-- update sector metrics
UPDATE sector_import SET names_by_rank_count = names_by_rank_count - ARRAY['SUPERSECTION','SECTION','SUBSECTION'] 
  || hstore('SUPERSECTION_BOTANY', names_by_rank_count -> 'SUPERSECTION') 
  || hstore('SECTION_BOTANY', names_by_rank_count -> 'SECTION') 
  || hstore('SUBSECTION_BOTANY', names_by_rank_count -> 'SUBSECTION') 
  WHERE names_by_rank_count ?| ARRAY['SUPERSECTION','SECTION','SUBSECTION'];

UPDATE sector_import SET synonyms_by_rank_count = synonyms_by_rank_count - ARRAY['SUPERSECTION','SECTION','SUBSECTION'] 
  || hstore('SUPERSECTION_BOTANY', synonyms_by_rank_count -> 'SUPERSECTION') 
  || hstore('SECTION_BOTANY', synonyms_by_rank_count -> 'SECTION') 
  || hstore('SUBSECTION_BOTANY', synonyms_by_rank_count -> 'SUBSECTION') 
  WHERE synonyms_by_rank_count ?| ARRAY['SUPERSECTION','SECTION','SUBSECTION'];

UPDATE sector_import SET taxa_by_rank_count = taxa_by_rank_count - ARRAY['SUPERSECTION','SECTION','SUBSECTION'] 
  || hstore('SUPERSECTION_BOTANY', taxa_by_rank_count -> 'SUPERSECTION') 
  || hstore('SECTION_BOTANY', taxa_by_rank_count -> 'SECTION') 
  || hstore('SUBSECTION_BOTANY', taxa_by_rank_count -> 'SUBSECTION') 
  WHERE taxa_by_rank_count ?| ARRAY['SUPERSECTION','SECTION','SUBSECTION'];

UPDATE sector_import SET extinct_taxa_by_rank_count = extinct_taxa_by_rank_count - ARRAY['SUPERSECTION','SECTION','SUBSECTION'] 
  || hstore('SUPERSECTION_BOTANY', extinct_taxa_by_rank_count -> 'SUPERSECTION') 
  || hstore('SECTION_BOTANY', extinct_taxa_by_rank_count -> 'SECTION') 
  || hstore('SUBSECTION_BOTANY', extinct_taxa_by_rank_count -> 'SUBSECTION') 
  WHERE extinct_taxa_by_rank_count ?| ARRAY['SUPERSECTION','SECTION','SUBSECTION'];

CREATE INDEX name_section_zoo_rank_idx ON name(rank) WHERE rank IN ( 'SUPERSECTION_BOTANY', 'SECTION_BOTANY', 'SUBSECTION_BOTANY', 'SUPERSECTION_ZOOLOGY', 'SECTION_ZOOLOGY', 'SUBSECTION_ZOOLOGY' ); 
CREATE INDEX name_usage_archive_section_zoo_rank_idx ON name_usage_archive(n_rank) WHERE n_rank IN ( 'SUPERSECTION_BOTANY', 'SECTION_BOTANY', 'SUBSECTION_BOTANY', 'SUPERSECTION_ZOOLOGY', 'SECTION_ZOOLOGY', 'SUBSECTION_ZOOLOGY' ); 
  
UPDATE name SET rank = 'SUPERSECTION_ZOOLOGY' WHERE rank = 'SUPERSECTION_BOTANY' AND code = 'ZOOLOGICAL';  
UPDATE name SET rank = 'SECTION_ZOOLOGY' WHERE rank = 'SECTION_BOTANY' AND code = 'ZOOLOGICAL';  
UPDATE name SET rank = 'SUBSECTION_ZOOLOGY' WHERE rank = 'SUBSECTION_BOTANY' AND code = 'ZOOLOGICAL';  

UPDATE name_usage_archive SET n_rank = 'SUPERSECTION_ZOOLOGY' WHERE n_rank = 'SUPERSECTION_BOTANY' AND n_code = 'ZOOLOGICAL';  
UPDATE name_usage_archive SET n_rank = 'SECTION_ZOOLOGY' WHERE n_rank = 'SECTION_BOTANY' AND n_code = 'ZOOLOGICAL';  
UPDATE name_usage_archive SET n_rank = 'SUBSECTION_ZOOLOGY' WHERE n_rank = 'SUBSECTION_BOTANY' AND n_code = 'ZOOLOGICAL';  

DROP INDEX name_section_zoo_rank_idx; 
DROP INDEX name_usage_archive_section_zoo_rank_idx; 
```

### 2023-10-20 add taxon property table
```sql
CREATE TABLE taxon_property (
  id INTEGER NOT NULL,
  dataset_key INTEGER NOT NULL,
  sector_key INTEGER,
  verbatim_key INTEGER,
  taxon_id TEXT NOT NULL,
  property TEXT NOT NULL,
  value TEXT NOT NULL,
  reference_id TEXT,
  page TEXT,
  ordinal INTEGER,
  remarks TEXT,
  created_by INTEGER NOT NULL,
  modified_by INTEGER NOT NULL,
  created TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  modified TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  PRIMARY KEY (dataset_key, id),
  FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim,
  FOREIGN KEY (dataset_key, sector_key) REFERENCES sector,
  FOREIGN KEY (dataset_key, reference_id) REFERENCES reference,
  FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage
) PARTITION BY HASH (dataset_key);

CREATE INDEX ON taxon_property (dataset_key, taxon_id);
CREATE INDEX ON taxon_property (dataset_key, sector_key);
CREATE INDEX ON taxon_property (dataset_key, verbatim_key);
CREATE INDEX ON taxon_property (dataset_key, reference_id);
CREATE INDEX ON taxon_property (dataset_key, property);

ALTER TYPE ENTITYTYPE ADD VALUE 'TAXON_PROPERTY' AFTER 'TAXON_CONCEPT_RELATION';
```

In the existing dbs we then need to create the actual partition tables.
We can use the partition command for that, i.e. to create 24 partitions::
> ./partition.sh taxon_property 24

Finally run the `updSequence --all true` command to create project sequences for the new table.
Make sure you use the latest jar already with support for the TaxonProperty table.
> ./sequence-update.sh --all true

### 2023-10-20 add ordinal ordering, gender, remarks and more interpreting issues
```sql
ALTER TABLE name ADD COLUMN gender GENDER;
ALTER TABLE name ADD COLUMN gender_agreement BOOLEAN;
ALTER TABLE name_usage ADD COLUMN ordinal INTEGER;

ALTER TABLE name_usage_archive ADD COLUMN n_gender GENDER;
ALTER TABLE name_usage_archive ADD COLUMN n_gender_agreement BOOLEAN;
ALTER TABLE name_usage_archive ADD COLUMN ordinal INTEGER;

ALTER TABLE media ADD COLUMN remarks TEXT;
ALTER TABLE distribution ADD COLUMN remarks TEXT;
ALTER TABLE vernacular_name ADD COLUMN remarks TEXT;
ALTER TABLE estimate RENAME COLUMN note TO remarks;

ALTER TYPE ISSUE ADD VALUE 'NOTHO_INVALID';
ALTER TYPE ISSUE ADD VALUE 'ORIGINAL_SPELLING_INVALID';
ALTER TYPE ISSUE ADD VALUE 'UNINOMIAL_FIELD_MISPLACED';
ALTER TYPE ISSUE ADD VALUE 'INFRAGENERIC_FIELD_MISPLACED';
ALTER TYPE ISSUE ADD VALUE 'ORDINAL_INVALID';
ALTER TYPE ISSUE ADD VALUE 'GENDER_INVALID';
ALTER TYPE ISSUE ADD VALUE 'GENDER_AGREEMENT_NOT_APPLICABLE';
ALTER TYPE ISSUE ADD VALUE 'NOTHO_NOT_APPLICABLE';
ALTER TYPE ISSUE ADD VALUE 'VERNACULAR_PREFERRED';
```

### 2023-10-18 add original spelling flag
```sql
ALTER TABLE name ADD COLUMN original_spelling BOOLEAN;
ALTER TABLE name_usage_archive ADD COLUMN n_original_spelling BOOLEAN;
```

### 2023-10-13 add api analytics table
```sql
CREATE TABLE api_analytics(
  key bigserial NOT NULL PRIMARY KEY,
  from_datetime TIMESTAMP NOT NULL,
  to_datetime TIMESTAMP NOT NULL,
  request_count INTEGER NOT NULL,
  country_agg HSTORE,
  response_code_agg HSTORE,
  agent_agg HSTORE,
  request_pattern_agg HSTORE,
  dataset_agg HSTORE,
  other_metrics HSTORE
);

CREATE UNIQUE INDEX unique_date_range ON api_analytics(from_datetime, to_datetime);
CREATE INDEX api_analytics_from_idx ON api_analytics(from_datetime);
CREATE INDEX api_analytics_to_idx ON api_analytics(to_datetime);
```

### 2023-09-26 provide classification functions a maximum depth to search for to avoid loops 
```sql
-- return all parent names as an array
CREATE OR REPLACE FUNCTION classification(v_dataset_key INTEGER, v_id TEXT, v_inc_self BOOLEAN default false, v_max_depth INTEGER default 100) RETURNS TEXT[] AS $$
WITH RECURSIVE x AS (
  SELECT t.id, n.scientific_name, t.parent_id, 1 distance FROM name_usage t
  JOIN name n ON n.dataset_key=v_dataset_key AND n.id=t.name_id
  WHERE t.dataset_key=v_dataset_key AND t.id = v_id
UNION ALL
  SELECT t.id, n.scientific_name, t.parent_id, x.distance+1 FROM x, name_usage t
  JOIN name n ON n.dataset_key=v_dataset_key AND n.id=t.name_id
  WHERE t.dataset_key=v_dataset_key AND t.id = x.parent_id AND x.distance <= v_max_depth
) SELECT array_reverse(array_agg(scientific_name)) FROM x WHERE v_inc_self OR id != v_id;
$$ LANGUAGE SQL;


-- return all parent usage ids as an array
CREATE OR REPLACE FUNCTION classification_id(v_dataset_key INTEGER, v_id TEXT, v_max_depth INTEGER default 100) RETURNS TEXT[] AS $$
WITH RECURSIVE x AS (
SELECT t.id, t.parent_id, 1 distance FROM name_usage t
WHERE t.dataset_key=v_dataset_key AND t.id = v_id
UNION ALL
SELECT t.id, t.parent_id, x.distance+1 FROM x, name_usage t
WHERE t.dataset_key=v_dataset_key AND t.id = x.parent_id AND x.distance <= v_max_depth
) SELECT array_reverse(array_agg(id)) FROM x WHERE id != v_id;
$$ LANGUAGE SQL;


-- return all parent name usages as a simple_name array
CREATE OR REPLACE FUNCTION classification_sn(v_dataset_key INTEGER, v_id TEXT, v_inc_self BOOLEAN default false, v_max_depth INTEGER default 100) RETURNS simple_name[] AS $$
WITH RECURSIVE x AS (
SELECT t.id, t.parent_id, 1 distance, (t.id,n.rank,n.scientific_name,n.authorship)::simple_name AS sn FROM name_usage t
JOIN name n ON n.dataset_key=v_dataset_key AND n.id=t.name_id
WHERE t.dataset_key=v_dataset_key AND t.id = v_id
UNION ALL
SELECT t.id, t.parent_id, x.distance+1, (t.id,n.rank,n.scientific_name,n.authorship)::simple_name FROM x, name_usage t
JOIN name n ON n.dataset_key=v_dataset_key AND n.id=t.name_id
WHERE t.dataset_key=v_dataset_key AND t.id = x.parent_id AND x.distance <= v_max_depth
) SELECT array_reverse(array_agg(sn)) FROM x WHERE v_inc_self OR id != v_id;
$$ LANGUAGE SQL;
```


### 2023-09-26 prevent parents to be the usage itself
```sql
ALTER TABLE name_usage ADD CONSTRAINT check_parent_not_self CHECK (parent_id <> id);
```

For manual cycle detection use this per dataset:
```sql
CREATE TABLE _loops AS  
WITH RECURSIVE parents(id, depth) AS (
    SELECT u.id, 1
    FROM name_usage u
    WHERE u.dataset_key=268159
  UNION ALL
    SELECT c.id, p.depth + 1
    FROM name_usage c, parents p
    WHERE p.id = c.parent_id AND c.dataset_key=268159
) CYCLE id SET is_cycle USING path 
SELECT id FROM parents WHERE is_cycle;


INSERT into name (id,dataset_key,rank,origin,type,scientific_name, scientific_name_normalized, created_by, modified_by) 
 VALUES ('loop',268159,'UNRANKED','USER','INFORMAL', 'Loop holder', 'loopholder', 102, 102);

INSERT into name_usage (id,name_id,dataset_key,origin,status,created_by, modified_by) 
 VALUES ('loop','loop',268159,'USER','ACCEPTED', 102,102);

UPDATE name_usage u set parent_id='loop' FROM _loops l WHERE u.dataset_key=268159 and u.id=l.id; 


INSERT into name (id,dataset_key,rank,origin,type,scientific_name, scientific_name_normalized, created_by, modified_by) 
 VALUES ('missingParent',268557,'UNRANKED','USER','INFORMAL', 'missing parent', 'missing parent', 102, 102);

INSERT into name_usage (id,name_id,dataset_key,origin,status,created_by, modified_by) 
 VALUES ('missingParent','missingParent',268557,'USER','ACCEPTED', 102,102);

UPDATE name_usage set parent_id='missingParent' WHERE dataset_key=268557 and id IN (); 

```

### 2023-09-21 changed user roles
```sql
UPDATE "user" SET roles = '{}';
-- we only keep markus as the admin
UPDATE "user" SET roles = array['ADMIN'::user_role] WHERE key = 101;
-- we make thomas, yuri, geoff, olaf, donald, camila, diana & tim  global editors
UPDATE "user" SET roles = array['EDITOR'::user_role] WHERE key in (100,102,103,155,117,728,643,115);
-- we make walter,daveN & leenv global reviwers
UPDATE "user" SET roles = array['REVIEWER'::user_role] WHERE key in (737,318,130);
```

### 2023-09-15 dataset import indices to support more filters
```sql
CREATE INDEX ON dataset_import (format);
CREATE INDEX ON dataset_import (lower(job));
CREATE INDEX ON dataset_import (created_by);
```

### 2023-09-15 add user publisher rights
```sql
ALTER TABLE "user" ADD COLUMN publisher UUID[];
```

### 2023-09-15 remove unused enums
```sql
DROP TYPE KINGDOM; 
DROP TYPE MATCHINGMODE; 
DROP TYPE NAMECATEGORY; 
DROP TYPE NAMEFIELD; 

CREATE TYPE GENDER AS ENUM (
  'MASCULINE',
  'FEMININE',
  'NEUTER'
);
```

### 2023-09-06 mark name constraints deferred to allow deletion & existance of orphans
```sql
ALTER TABLE name_match DROP CONSTRAINT name_match_dataset_key_name_id_fkey; 
ALTER TABLE name_match ADD CONSTRAINT name_match_dataset_key_name_id_fkey FOREIGN KEY (dataset_key, name_id) REFERENCES name(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE name_rel DROP CONSTRAINT name_rel_dataset_key_name_id_fkey;
ALTER TABLE name_rel ADD CONSTRAINT name_rel_dataset_key_name_id_fkey FOREIGN KEY (dataset_key, name_id) REFERENCES name(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE name_rel DROP CONSTRAINT name_rel_dataset_key_related_name_id_fkey; 
ALTER TABLE name_rel ADD CONSTRAINT name_rel_dataset_key_related_name_id_fkey FOREIGN KEY (dataset_key, related_name_id) REFERENCES name(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE type_material DROP CONSTRAINT type_material_dataset_key_name_id_fkey; 
ALTER TABLE type_material ADD CONSTRAINT type_material_dataset_key_name_id_fkey FOREIGN KEY (dataset_key, name_id) REFERENCES name(dataset_key, id) DEFERRABLE INITIALLY DEFERRED;
```

### 2023-09-01 email domain extract function

```sql
create or replace function get_domainname(_value text)
returns text
as $$
begin
_value := reverse(_value);

return nullif(reverse(substring(_value, 0, strpos(_value, '@'))), '');
end;
$$ language plpgsql
immutable returns null on null input
;
```
### 2023-08-21 migrate partitioning
This is a serious change, removing the list partitioning and replacing it with just the hash one and 24 fixed partitions.
First dump the current db:
> nohup pg_dump -Fc -Z 7 -U postgres -f clb-prod.dump clb &

Then restore it into the empty public schema of a new database;
> CREATE DATABASE clb OWNER col;
nohup pg_restore -j 12 -U postgres -d clb ~/clb-prod.dump &

Then alter its schema to be "old", but reuse its enum types in the public schema (for simpler copying later on witout casts):
> ALTER SCHEMA public RENAME TO old;
 CREATE SCHEMA public;
 ALTER EXTENSION btree_gin SET SCHEMA public;
 ALTER EXTENSION hstore SET SCHEMA public;
 ALTER EXTENSION pg_trgm SET SCHEMA public;
 ALTER EXTENSION unaccent SET SCHEMA public;

>ALTER TYPE old.agent SET SCHEMA public;
ALTER TYPE old.continent SET SCHEMA public;
ALTER TYPE old.cslname SET SCHEMA public;
ALTER TYPE old.dataformat SET SCHEMA public;
ALTER TYPE old.datasetorigin SET SCHEMA public;
ALTER TYPE old.datasettype SET SCHEMA public;
ALTER TYPE old.distributionstatus SET SCHEMA public;
ALTER TYPE old.editorialdecision_mode SET SCHEMA public;
ALTER TYPE old.entitytype SET SCHEMA public;
ALTER TYPE old.environment SET SCHEMA public;
ALTER TYPE old.estimatetype SET SCHEMA public;
ALTER TYPE old.gazetteer SET SCHEMA public;
ALTER TYPE old.idreporttype SET SCHEMA public;
ALTER TYPE old.importstate SET SCHEMA public;
ALTER TYPE old.infogroup SET SCHEMA public;
ALTER TYPE old.issue SET SCHEMA public;
ALTER TYPE old.jobstatus SET SCHEMA public;
ALTER TYPE old.kingdom SET SCHEMA public;
ALTER TYPE old.license SET SCHEMA public;
ALTER TYPE old.matchingmode SET SCHEMA public;
ALTER TYPE old.matchtype SET SCHEMA public;
ALTER TYPE old.mediatype SET SCHEMA public;
ALTER TYPE old.namecategory SET SCHEMA public;
ALTER TYPE old.namefield SET SCHEMA public;
ALTER TYPE old.namepart SET SCHEMA public;
ALTER TYPE old.nametype SET SCHEMA public;
ALTER TYPE old.nomcode SET SCHEMA public;
ALTER TYPE old.nomreltype SET SCHEMA public;
ALTER TYPE old.nomstatus SET SCHEMA public;
ALTER TYPE old.origin SET SCHEMA public;
ALTER TYPE old.rank SET SCHEMA public;
ALTER TYPE old.sector_mode SET SCHEMA public;
ALTER TYPE old.sex SET SCHEMA public;
ALTER TYPE old.simple_name SET SCHEMA public;
ALTER TYPE old.speciesinteractiontype SET SCHEMA public;
ALTER TYPE old.taxgroup SET SCHEMA public;
ALTER TYPE old.taxonconceptreltype SET SCHEMA public;
ALTER TYPE old.taxonomicstatus SET SCHEMA public;
ALTER TYPE old.treatmentformat SET SCHEMA public;
ALTER TYPE old.typestatus SET SCHEMA public;
ALTER TYPE old.user_role SET SCHEMA public;

Then run the sql scripts in the given order found in the migration subfolder.
This takes a long time to complete.

At the end, drop the old schema with:
>DROP SCHEMA old;

Finally run the new `updSequence --all true` command to create/update required project sequences.


### 2023-08-15 add new issue
```
ALTER TYPE ISSUE ADD VALUE 'MULTILINE_RECORD';
```

### 2023-07-20 add new issue
```
ALTER TYPE ISSUE ADD VALUE 'PUBLISHED_YEAR_CONFLICT';
```

### 2023-06-28 add new match type
```
ALTER TYPE MATCHTYPE ADD VALUE 'UNSUPPORTED';
```

### 2023-06-08 improve import scheduler sql for large import table 
```
-- used by import scheduler:
CREATE INDEX ON dataset (key)
  WHERE deleted IS NULL
  AND NOT private  
  AND origin = 'EXTERNAL'
  AND settings ->> 'data access' IS NOT NULL
  AND coalesce((settings ->> 'import frequency')::int, 0) >= 0;
  
CREATE INDEX ON dataset_import (dataset_key, attempt) WHERE finished IS NOT NULL;  
```

### 2023-06-02 unique doi only for non deleted datasets
```
ALTER TABLE dataset ADD CONSTRAINT dataset_doi_unique EXCLUDE (doi WITH =) WHERE (deleted IS null);
ALTER TABLE dataset DROP CONSTRAINT dataset_doi_key;
```

### 2023-05-23 new dataset type 
```
ALTER TYPE DATASETTYPE ADD VALUE 'IDENTIFICATION' BEFORE 'OTHER';
```

### 2023-03-24 replace is_synonym column with function and index
```
CREATE OR REPLACE FUNCTION is_synonym(status TAXONOMICSTATUS) RETURNS BOOLEAN AS $$
  SELECT status IN ('SYNONYM','AMBIGUOUS_SYNONYM','MISAPPLIED')
$$
LANGUAGE SQL
IMMUTABLE PARALLEL SAFE;

CREATE INDEX ON name_usage (dataset_key, is_synonym(status));
ALTER TABLE name_usage DROP COLUMN is_synonym;
ALTER TABLE name_usage_archive DROP COLUMN is_synonym;
```

### 2023-03-16 new merge sector issues
```
ALTER TYPE ISSUE RENAME VALUE 'HOMOTYPIC_MULTI_ACCEPTED' TO 'HOMOTYPIC_CONSOLIDATION';
ALTER TYPE ISSUE RENAME VALUE 'CONFLICTING_BASIONYM_COMBINATION' TO 'HOMOTYPIC_CONSOLIDATION_UNRESOLVED';

ALTER TYPE ISSUE ADD VALUE 'SYNC_OUTSIDE_TARGET';
ALTER TYPE ISSUE ADD VALUE 'MULTIPLE_BASIONYMS';
```

### 2023-03-15 better postgres full text search configs
```
CREATE TEXT SEARCH CONFIGURATION public.dataset ( COPY = pg_catalog.english );
CREATE TEXT SEARCH CONFIGURATION public.reference ( COPY = pg_catalog.english );
CREATE TEXT SEARCH CONFIGURATION public.verbatim ( COPY = pg_catalog.simple );
CREATE TEXT SEARCH CONFIGURATION public.vernacular ( COPY = pg_catalog.simple );

ALTER TABLE dataset ADD COLUMN doc2 tsvector GENERATED ALWAYS AS (
      setweight(to_tsvector('dataset', f_unaccent(coalesce(alias,''))), 'A') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(key::text, ''))), 'A') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(doi, ''))), 'B') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(title,''))), 'B') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(array_str(keyword),''))), 'B') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(geographic_scope,''))), 'C') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(taxonomic_scope,''))), 'C') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(temporal_scope,''))), 'C') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(issn, ''))), 'C') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(gbif_key::text,''))), 'C')  ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(identifier::text, ''))), 'C') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(agent_str(contact), ''))), 'C') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(agent_str(creator), ''))), 'D') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(agent_str(publisher), ''))), 'D') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(agent_str(editor), ''))), 'D') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(agent_str(contributor), ''))), 'D') ||
      setweight(to_tsvector('dataset', f_unaccent(coalesce(description,''))), 'D')
  ) STORED;
ALTER TABLE dataset DROP COLUMN doc;
ALTER TABLE dataset RENAME COLUMN doc2 TO doc;
  
ALTER TABLE verbatim ADD COLUMN doc2 tsvector GENERATED ALWAYS AS (jsonb_to_tsvector('verbatim', coalesce(terms,'{}'::jsonb), '["string", "numeric"]')) STORED;
ALTER TABLE verbatim DROP COLUMN doc;
ALTER TABLE verbatim RENAME COLUMN doc2 TO doc;

ALTER TABLE reference ADD COLUMN doc2 tsvector GENERATED ALWAYS AS (
    jsonb_to_tsvector('reference', coalesce(csl,'{}'::jsonb), '["string", "numeric"]') ||
          to_tsvector('reference', coalesce(citation,'')) ||
          to_tsvector('reference', coalesce(year::text,''))
  ) STORED;
ALTER TABLE reference DROP COLUMN doc;
ALTER TABLE reference RENAME COLUMN doc2 TO doc;

ALTER TABLE vernacular_name ADD COLUMN doc2 tsvector GENERATED ALWAYS AS (to_tsvector('vernacular', coalesce(name, '') || ' ' || coalesce(latin, ''))) STORED;
ALTER TABLE vernacular_name DROP COLUMN doc;
ALTER TABLE vernacular_name RENAME COLUMN doc2 TO doc;
```

### 2023-03-06 new release bot user
```
ALTER TYPE ISSUE ADD VALUE 'HOMOTYPIC_MULTI_ACCEPTED';

INSERT INTO "user" (key, username, firstname, lastname, roles, created) VALUES
 (13, 'releaser', 'Release', 'Bot', '{}', now()),
 (14, 'homotypic_grouper', 'Homotypic', 'Grouper', '{}', now());
```

### 2023-03-02 more sector configs
```
ALTER TABLE sector ADD COLUMN name_types NAMETYPE[] DEFAULT NULL;
ALTER TABLE sector ADD COLUMN name_status_exclusion NOMSTATUS[] DEFAULT NULL;
```

### 2023-03-01 decision indices
```
CREATE INDEX ON decision (subject_dataset_key);
CREATE INDEX ON decision (subject_dataset_key, subject_id);
```

### 2023-02-20 PROLES FIX
```
ALTER TYPE RANK RENAME VALUE 'PROLE' TO 'PROLES';
```

### 2023-01-24 verbatim index
change verbatim terms index to support has key queries which we use in mappers.
The jsonb_ops index is larger and slower for value queries, but it is the only one that supports has key ? queries
```
CREATE INDEX ON verbatim USING GIN (dataset_key, terms jsonb_ops);
DROP INDEX verbatim_dataset_key_terms_idx;
```

### 2023-01-24 new ranks
```
ALTER TYPE RANK ADD VALUE 'SUPERDOMAIN' BEFORE 'DOMAIN';
ALTER TYPE RANK ADD VALUE 'FALANX' BEFORE 'MEGAFAMILY';
ALTER TYPE RANK ADD VALUE 'SUPERGENUS' BEFORE 'GENUS';
ALTER TYPE RANK ADD VALUE 'KLEPTON' BEFORE 'SUBSPECIES';
ALTER TYPE RANK ADD VALUE 'SUPERVARIETY' BEFORE 'VARIETY';
ALTER TYPE RANK ADD VALUE 'SUPERFORM' BEFORE 'FORM';
ALTER TYPE RANK ADD VALUE 'LUSUS' BEFORE 'CULTIVAR';
ALTER TYPE RANK ADD VALUE 'MUTATIO' BEFORE 'STRAIN';

ALTER TYPE RANK RENAME VALUE 'PROLES' TO 'PROLE';
```

### 2023-01-06 Add array concatenation aggregate function
```
CREATE AGGREGATE array_cat_agg(anycompatiblearray) (
  SFUNC=array_cat,
  STYPE=anycompatiblearray
);

CREATE INDEX on verbatim(dataset_key, id) WHERE array_length(issues, 1) > 0;
```

### 2023-01-04 Improved classification functions using SQL only
```
-- return all parent names as an array
CREATE OR REPLACE FUNCTION classification(v_dataset_key INTEGER, v_id TEXT, v_inc_self BOOLEAN default false) RETURNS TEXT[] AS $$
  WITH RECURSIVE x AS (
  SELECT t.id, n.scientific_name, t.parent_id FROM name_usage t 
    JOIN name n ON n.dataset_key=v_dataset_key AND n.id=t.name_id 
    WHERE t.dataset_key=v_dataset_key AND t.id = v_id
   UNION ALL 
  SELECT t.id, n.scientific_name, t.parent_id FROM x, name_usage t 
    JOIN name n ON n.dataset_key=v_dataset_key AND n.id=t.name_id 
    WHERE t.dataset_key=v_dataset_key AND t.id = x.parent_id
  ) SELECT array_reverse(array_agg(scientific_name)) FROM x WHERE v_inc_self OR id != v_id;
$$ LANGUAGE SQL;


-- return all parent name usages as a simple_name array
CREATE OR REPLACE FUNCTION classification_sn(v_dataset_key INTEGER, v_id TEXT, v_inc_self BOOLEAN default false) RETURNS simple_name[] AS $$
  WITH RECURSIVE x AS (
  SELECT t.id, t.parent_id, (t.id,n.rank,n.scientific_name,n.authorship)::simple_name AS sn FROM name_usage t 
    JOIN name n ON n.dataset_key=v_dataset_key AND n.id=t.name_id 
    WHERE t.dataset_key=v_dataset_key AND t.id = v_id
   UNION ALL 
  SELECT t.id, t.parent_id, (t.id,n.rank,n.scientific_name,n.authorship)::simple_name FROM x, name_usage t 
    JOIN name n ON n.dataset_key=v_dataset_key AND n.id=t.name_id 
    WHERE t.dataset_key=v_dataset_key AND t.id = x.parent_id
  ) SELECT array_reverse(array_agg(sn)) FROM x WHERE v_inc_self OR id != v_id;
$$ LANGUAGE SQL;
```

### 2022-12-14 coldwc term changes
```
UPDATE verbatim SET type = 'col:NameRelation' WHERE type = 'coldwc:NameRelation';
  
UPDATE verbatim SET terms = terms - 'coldwc:relatedNameUsageID' || jsonb_build_object('col:relatedNameID', terms->'coldwc:relatedNameUsageID') WHERE terms ? 'coldwc:relatedNameUsageID';
UPDATE verbatim SET terms = terms - 'coldwc:relationType' || jsonb_build_object('dc:type', terms->'coldwc:relationType') WHERE terms ? 'coldwc:relationType'; 
UPDATE verbatim SET terms = terms - 'coldwc:relationPublishedIn' || jsonb_build_object('dc:bibliographicCitation', terms->'coldwc:relationPublishedIn') WHERE terms ? 'coldwc:relationPublishedIn'; 
UPDATE verbatim SET terms = terms - 'coldwc:relationPublishedInID' || jsonb_build_object('col:referenceID', terms->'coldwc:relationPublishedInID') WHERE terms ? 'coldwc:relationPublishedInID'; 
UPDATE verbatim SET terms = terms - 'coldwc:relationRemarks' || jsonb_build_object('col:remarks', terms->'coldwc:relationRemarks') WHERE terms ? 'coldwc:relationRemarks';
 
UPDATE verbatim SET terms = terms - 'coldwc:superkingdom' || jsonb_build_object('col:superkingdom', terms->'coldwc:superkingdom') WHERE terms ? 'coldwc:superkingdom'; 
UPDATE verbatim SET terms = terms - 'coldwc:subkingdom' || jsonb_build_object('col:subkingdom', terms->'coldwc:subkingdom') WHERE terms ? 'coldwc:subkingdom'; 
UPDATE verbatim SET terms = terms - 'coldwc:superphylum' || jsonb_build_object('col:superphylum', terms->'coldwc:superphylum') WHERE terms ? 'coldwc:superphylum'; 
UPDATE verbatim SET terms = terms - 'coldwc:subphylum' || jsonb_build_object('col:subphylum', terms->'coldwc:subphylum') WHERE terms ? 'coldwc:subphylum'; 
UPDATE verbatim SET terms = terms - 'coldwc:superclass' || jsonb_build_object('col:superclass', terms->'coldwc:superclass') WHERE terms ? 'coldwc:superclass'; 
UPDATE verbatim SET terms = terms - 'coldwc:subclass' || jsonb_build_object('col:subclass', terms->'coldwc:subclass') WHERE terms ? 'coldwc:subclass'; 
UPDATE verbatim SET terms = terms - 'coldwc:superorder' || jsonb_build_object('col:superorder', terms->'coldwc:superorder') WHERE terms ? 'coldwc:superorder'; 
UPDATE verbatim SET terms = terms - 'coldwc:suborder' || jsonb_build_object('col:suborder', terms->'coldwc:suborder') WHERE terms ? 'coldwc:suborder'; 
UPDATE verbatim SET terms = terms - 'coldwc:superfamily' || jsonb_build_object('col:superfamily', terms->'coldwc:superfamily') WHERE terms ? 'coldwc:superfamily'; 
UPDATE verbatim SET terms = terms - 'coldwc:tribe' || jsonb_build_object('col:tribe', terms->'coldwc:tribe') WHERE terms ? 'coldwc:tribe'; 
```

### 2022-10-20 dataset keywords
```
ALTER TABLE dataset ADD COLUMN keyword TEXT[];
ALTER TABLE dataset_archive ADD COLUMN keyword TEXT[];
ALTER TABLE dataset_source ADD COLUMN keyword TEXT[];
ALTER TABLE dataset_patch ADD COLUMN keyword TEXT[];

ALTER TABLE dataset DROP COLUMN doc;
ALTER TABLE dataset ADD COLUMN doc tsvector GENERATED ALWAYS AS (
      setweight(to_tsvector('simple2', f_unaccent(coalesce(alias,''))), 'A') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(doi, ''))), 'A') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(key::text, ''))), 'A') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(title,''))), 'B') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(array_str(keyword),''))), 'B') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(issn, ''))), 'C') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(gbif_key::text,''))), 'C')  ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(identifier::text, ''))), 'C') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(agent_str(creator), ''))), 'C') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(agent_str(publisher), ''))), 'C') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(agent_str(contact), ''))), 'C') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(agent_str(editor), ''))), 'C') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(agent_str(contributor), ''))), 'D') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(geographic_scope,''))), 'D') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(taxonomic_scope,''))), 'D') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(temporal_scope,''))), 'D') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(description,''))), 'D')
  ) STORED;
```

### 2022-09-17 verbatim_source_secondary
Add verbatim_source_secondary to all projects and releases!

```
CREATE TYPE INFOGROUP AS ENUM (
  'NAME',
  'AUTHORSHIP',
  'PUBLISHED_IN',
  'BASIONYM',
  'STATUS',
  'PARENT',
  'EXTINCT',
  'DOI',
  'LINK'
);

CREATE TABLE verbatim_source_secondary (
  id TEXT NOT NULL,
  dataset_key INTEGER NOT NULL,
  type INFOGROUP NOT NULL,
  source_id TEXT,
  source_dataset_key INTEGER,
  FOREIGN KEY (dataset_key, id) REFERENCES name_usage
) PARTITION BY LIST (dataset_key);

CREATE INDEX ON verbatim_source_secondary (dataset_key, id);
CREATE INDEX ON verbatim_source_secondary (dataset_key, source_dataset_key);
```

Now you can add partition tables for all projects and releases by executing the following template with the CLI:
```
./exec-sql.sh sql/create_vss.sql --origin PROJECT
./exec-sql.sh sql/create_vss.sql --origin RELEASE
./exec-sql.sh sql/create_vss.sql --origin XRELEASE

CREATE TABLE verbatim_source_secondary_{KEY} (LIKE verbatim_source_secondary INCLUDING DEFAULTS INCLUDING CONSTRAINTS);
ALTER TABLE verbatim_source_secondary ATTACH PARTITION verbatim_source_secondary_{KEY} FOR VALUES IN ( {KEY} );
```

### 2022-09-17 extended catalogue
```
ALTER TABLE sector ADD COLUMN priority INTEGER;

ALTER TABLE dataset ALTER COLUMN origin TYPE text;
ALTER TABLE dataset_archive ALTER COLUMN origin TYPE text;
ALTER TABLE dataset_source ALTER COLUMN origin TYPE text;
ALTER TABLE dataset_import ALTER COLUMN origin TYPE text;
UPDATE dataset SET origin = 'PROJECT' WHERE origin = 'MANAGED';
UPDATE dataset SET origin = 'RELEASE' WHERE origin = 'RELEASED';
UPDATE dataset_archive SET origin = 'PROJECT' WHERE origin = 'MANAGED';
UPDATE dataset_archive SET origin = 'RELEASE' WHERE origin = 'RELEASED';
UPDATE dataset_source SET origin = 'PROJECT' WHERE origin = 'MANAGED';
UPDATE dataset_source SET origin = 'RELEASE' WHERE origin = 'RELEASED';
UPDATE dataset_import SET origin = 'PROJECT' WHERE origin = 'MANAGED';
UPDATE dataset_import SET origin = 'RELEASE' WHERE origin = 'RELEASED';
DROP TYPE DATASETORIGIN;
CREATE TYPE DATASETORIGIN AS ENUM (
  'EXTERNAL',
  'PROJECT',
  'RELEASE',
  'XRELEASE'
);
ALTER TABLE dataset ALTER COLUMN origin TYPE DATASETORIGIN USING origin::DATASETORIGIN;
ALTER TABLE dataset_archive ALTER COLUMN origin TYPE DATASETORIGIN USING origin::DATASETORIGIN;
ALTER TABLE dataset_source ALTER COLUMN origin TYPE DATASETORIGIN USING origin::DATASETORIGIN;
ALTER TABLE dataset_import ALTER COLUMN origin TYPE DATASETORIGIN USING origin::DATASETORIGIN;
```

### 2022-09-16 alternative identifiers
```
ALTER TYPE ISSUE ADD VALUE 'IDENTIFIER_WITHOUT_SCOPE';

ALTER TABLE name ADD COLUMN identifier TEXT[];
ALTER TABLE name_usage ADD COLUMN identifier TEXT[];
ALTER TABLE name_usage_archive 
  ADD COLUMN n_identifier TEXT[],
  ADD COLUMN n_link TEXT,
  ADD COLUMN identifier TEXT[];
```

### 2022-09-07 drop verbatim key constraint for treatments
```
ALTER TABLE treatment ALTER verbatim_key DROP NOT NULL;
```

### 2022-08-25 fine tune dataset search ranking, keep plazi articles lower
```
ALTER TABLE dataset DROP COLUMN doc;
ALTER TABLE dataset ADD COLUMN doc tsvector GENERATED ALWAYS AS (
      setweight(to_tsvector('simple2', f_unaccent(coalesce(alias,''))), 'A') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(doi, ''))), 'A') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(key::text, ''))), 'A') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(title,''))), 'B') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(issn, ''))), 'C') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(gbif_key::text,''))), 'C')  ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(identifier::text, ''))), 'C') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(agent_str(creator), ''))), 'C') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(agent_str(publisher), ''))), 'C') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(agent_str(contact), ''))), 'C') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(agent_str(editor), ''))), 'C') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(agent_str(contributor), ''))), 'D') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(geographic_scope,''))), 'D') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(taxonomic_scope,''))), 'D') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(temporal_scope,''))), 'D') ||
      setweight(to_tsvector('simple2', f_unaccent(coalesce(description,''))), 'D')
  ) STORED;
```

### 2022-05-17 extend TypeMaterial
```
ALTER TYPE ISSUE ADD VALUE 'TYPE_MATERIAL_SEX_INVALID';

ALTER TABLE type_material ADD COLUMN sex SEX;
ALTER TABLE type_material ADD COLUMN institution_code TEXT;
ALTER TABLE type_material ADD COLUMN catalog_number TEXT;
ALTER TABLE type_material ADD COLUMN associated_sequences TEXT;
ALTER TABLE type_material ADD COLUMN coordinate POINT;
UPDATE type_material SET coordinate = POINT(longitude, latitude) WHERE latitude IS NOT NULL AND longitude IS NOT NULL;
ALTER TABLE type_material DROP CONSTRAINT type_material_latitude_check;
ALTER TABLE type_material DROP CONSTRAINT type_material_longitude_check;
ALTER TABLE type_material ALTER COLUMN altitude type TEXT;
ALTER TABLE type_material ALTER COLUMN latitude type TEXT;
ALTER TABLE type_material ALTER COLUMN longitude type TEXT;
```

### 2022-05-10 add DOI issues & publishedPageLink
```
ALTER TYPE ISSUE ADD VALUE 'DOI_NOT_FOUND';
ALTER TYPE ISSUE ADD VALUE 'DOI_UNRESOLVED';

ALTER TABLE name ADD COLUMN published_in_page_link TEXT;
ALTER TABLE name_usage_archive ADD COLUMN n_published_in_page_link TEXT;
```

### 2022-04-27 fix reference partition & data integrity
Somehow the reference and vernacular name default partition contains the latest project data since March 21st 
while there is an unattached reference_3 table with most of the old data.

Merging data and attaching to the main table:
```
--
-- REFERENCE
--

-- make sure we only have the project in the default partitions
SELECT DISTINCT dataset_key FROM reference WHERE dataset_key IN (3,2056,2082,2142,2149,2153,2161,2242,2274,2296,2303,2315,2328,2332,2344,2349,2351,2366,2368,2369,2370);

-- move old unused data out of the way, keep it just in case
ALTER TABLE reference_3 RENAME TO reference_3_old;

-- migrate project data out of shared partitions
CREATE TABLE reference_3 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
INSERT INTO reference_3 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference WHERE dataset_key=3;
INSERT INTO reference_3 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_3_old;
ALTER TABLE reference_3 ADD CONSTRAINT reference_3_dataset_key_check CHECK (dataset_key = 3);
ALTER TABLE reference ATTACH PARTITION reference_3 FOR VALUES IN ( 3 );
DELETE FROM reference WHERE dataset_key=3;

-- do similar for all releases
ALTER TABLE reference_2056 RENAME TO reference_2056_old;
ALTER TABLE reference_2082 RENAME TO reference_2082_old;
ALTER TABLE reference_2142 RENAME TO reference_2142_old;
ALTER TABLE reference_2149 RENAME TO reference_2149_old;
ALTER TABLE reference_2153 RENAME TO reference_2153_old;
ALTER TABLE reference_2161 RENAME TO reference_2161_old;
ALTER TABLE reference_2242 RENAME TO reference_2242_old;
ALTER TABLE reference_2274 RENAME TO reference_2274_old;
ALTER TABLE reference_2296 RENAME TO reference_2296_old;
ALTER TABLE reference_2303 RENAME TO reference_2303_old;
ALTER TABLE reference_2315 RENAME TO reference_2315_old;
ALTER TABLE reference_2328 RENAME TO reference_2328_old;
ALTER TABLE reference_2332 RENAME TO reference_2332_old;
ALTER TABLE reference_2344 RENAME TO reference_2344_old;
ALTER TABLE reference_2349 RENAME TO reference_2349_old;
ALTER TABLE reference_2351 RENAME TO reference_2351_old;
ALTER TABLE reference_2366 RENAME TO reference_2366_old;
ALTER TABLE reference_2368 RENAME TO reference_2368_old;
ALTER TABLE reference_2369 RENAME TO reference_2369_old;
ALTER TABLE reference_2370 RENAME TO reference_2370_old;

CREATE TABLE reference_2056 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2082 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2142 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2149 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2153 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2161 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2242 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2274 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2296 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2303 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2315 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2328 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2332 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2344 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2349 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2351 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2366 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2368 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2369 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE reference_2370 (LIKE reference INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);

INSERT INTO reference_2056 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2056_old;
INSERT INTO reference_2082 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2082_old;
INSERT INTO reference_2142 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2142_old;
INSERT INTO reference_2149 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2149_old;
INSERT INTO reference_2153 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2153_old;
INSERT INTO reference_2161 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2161_old;
INSERT INTO reference_2242 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2242_old;
INSERT INTO reference_2274 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2274_old;
INSERT INTO reference_2296 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2296_old;
INSERT INTO reference_2303 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2303_old;
INSERT INTO reference_2315 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2315_old;
INSERT INTO reference_2328 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2328_old;
INSERT INTO reference_2332 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2332_old;
INSERT INTO reference_2344 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2344_old;
INSERT INTO reference_2349 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2349_old;
INSERT INTO reference_2351 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2351_old;
INSERT INTO reference_2366 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2366_old;
INSERT INTO reference_2368 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2368_old;
INSERT INTO reference_2369 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2369_old;
INSERT INTO reference_2370 (id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation) SELECT id,dataset_key,sector_key,verbatim_key,year,created_by,modified_by,created,modified,csl,citation FROM reference_2370_old;

ALTER TABLE reference ATTACH PARTITION reference_2056 FOR VALUES IN (2056);
ALTER TABLE reference ATTACH PARTITION reference_2082 FOR VALUES IN (2082);
ALTER TABLE reference ATTACH PARTITION reference_2142 FOR VALUES IN (2142);
ALTER TABLE reference ATTACH PARTITION reference_2149 FOR VALUES IN (2149);
ALTER TABLE reference ATTACH PARTITION reference_2153 FOR VALUES IN (2153);
ALTER TABLE reference ATTACH PARTITION reference_2161 FOR VALUES IN (2161);
ALTER TABLE reference ATTACH PARTITION reference_2242 FOR VALUES IN (2242);
ALTER TABLE reference ATTACH PARTITION reference_2274 FOR VALUES IN (2274);
ALTER TABLE reference ATTACH PARTITION reference_2296 FOR VALUES IN (2296);
ALTER TABLE reference ATTACH PARTITION reference_2303 FOR VALUES IN (2303);
ALTER TABLE reference ATTACH PARTITION reference_2315 FOR VALUES IN (2315);
ALTER TABLE reference ATTACH PARTITION reference_2328 FOR VALUES IN (2328);
ALTER TABLE reference ATTACH PARTITION reference_2332 FOR VALUES IN (2332);
ALTER TABLE reference ATTACH PARTITION reference_2344 FOR VALUES IN (2344);
ALTER TABLE reference ATTACH PARTITION reference_2349 FOR VALUES IN (2349);
ALTER TABLE reference ATTACH PARTITION reference_2351 FOR VALUES IN (2351);
ALTER TABLE reference ATTACH PARTITION reference_2366 FOR VALUES IN (2366);
ALTER TABLE reference ATTACH PARTITION reference_2368 FOR VALUES IN (2368);
ALTER TABLE reference ATTACH PARTITION reference_2369 FOR VALUES IN (2369);
ALTER TABLE reference ATTACH PARTITION reference_2370 FOR VALUES IN (2370);

DROP TABLE reference_2056_old;
DROP TABLE reference_2082_old;
DROP TABLE reference_2142_old;
DROP TABLE reference_2149_old;
DROP TABLE reference_2153_old;
DROP TABLE reference_2161_old;
DROP TABLE reference_2242_old;
DROP TABLE reference_2274_old;
DROP TABLE reference_2296_old;
DROP TABLE reference_2303_old;
DROP TABLE reference_2315_old;
DROP TABLE reference_2328_old;
DROP TABLE reference_2332_old;
DROP TABLE reference_2344_old;
DROP TABLE reference_2349_old;
DROP TABLE reference_2351_old;
DROP TABLE reference_2366_old;
DROP TABLE reference_2368_old;
DROP TABLE reference_2369_old;
DROP TABLE reference_2370_old;

--
-- VERBATIM
-- the doc field is generated and the indices not derived from the parent tables.
-- So we better create new tables to be safe and copy data to them before attaching
--
SELECT DISTINCT dataset_key FROM verbatim WHERE dataset_key IN (3,2056,2082,2142,2149,2153,2161,2242,2274,2296,2303,2315,2328,2332,2344,2349,2351,2366,2368,2369,2370);
-- nothing is in there, so we just attach the old tables!

ALTER TABLE verbatim_3 RENAME TO verbatim_3_old;
ALTER TABLE verbatim_2056 RENAME TO verbatim_2056_old;
ALTER TABLE verbatim_2082 RENAME TO verbatim_2082_old;
ALTER TABLE verbatim_2142 RENAME TO verbatim_2142_old;
ALTER TABLE verbatim_2149 RENAME TO verbatim_2149_old;
ALTER TABLE verbatim_2153 RENAME TO verbatim_2153_old;
ALTER TABLE verbatim_2161 RENAME TO verbatim_2161_old;
ALTER TABLE verbatim_2242 RENAME TO verbatim_2242_old;
ALTER TABLE verbatim_2274 RENAME TO verbatim_2274_old;
ALTER TABLE verbatim_2296 RENAME TO verbatim_2296_old;
ALTER TABLE verbatim_2303 RENAME TO verbatim_2303_old;
ALTER TABLE verbatim_2315 RENAME TO verbatim_2315_old;
ALTER TABLE verbatim_2328 RENAME TO verbatim_2328_old;
ALTER TABLE verbatim_2332 RENAME TO verbatim_2332_old;
ALTER TABLE verbatim_2344 RENAME TO verbatim_2344_old;
ALTER TABLE verbatim_2349 RENAME TO verbatim_2349_old;
ALTER TABLE verbatim_2351 RENAME TO verbatim_2351_old;
ALTER TABLE verbatim_2366 RENAME TO verbatim_2366_old;
ALTER TABLE verbatim_2368 RENAME TO verbatim_2368_old;
ALTER TABLE verbatim_2369 RENAME TO verbatim_2369_old;
ALTER TABLE verbatim_2370 RENAME TO verbatim_2370_old;

CREATE TABLE verbatim_3 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2056 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2082 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2142 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2149 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2153 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2161 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2242 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2274 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2296 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2303 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2315 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2328 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2332 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2344 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2349 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2351 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2366 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2368 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2369 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE verbatim_2370 (LIKE verbatim INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);

INSERT INTO verbatim_3 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_3_old;
INSERT INTO verbatim_2056 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2056_old;
INSERT INTO verbatim_2082 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2082_old;
INSERT INTO verbatim_2142 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2142_old;
INSERT INTO verbatim_2149 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2149_old;
INSERT INTO verbatim_2153 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2153_old;
INSERT INTO verbatim_2161 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2161_old;
INSERT INTO verbatim_2242 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2242_old;
INSERT INTO verbatim_2274 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2274_old;
INSERT INTO verbatim_2296 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2296_old;
INSERT INTO verbatim_2303 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2303_old;
INSERT INTO verbatim_2315 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2315_old;
INSERT INTO verbatim_2328 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2328_old;
INSERT INTO verbatim_2332 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2332_old;
INSERT INTO verbatim_2344 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2344_old;
INSERT INTO verbatim_2349 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2349_old;
INSERT INTO verbatim_2351 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2351_old;
INSERT INTO verbatim_2366 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2366_old;
INSERT INTO verbatim_2368 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2368_old;
INSERT INTO verbatim_2369 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2369_old;
INSERT INTO verbatim_2370 (id,dataset_key,line,file,type,terms,issues) SELECT id,dataset_key,line,file,type,terms,issues FROM verbatim_2370_old;

-- for speedy attaching
ALTER TABLE verbatim_default ADD CONSTRAINT verbatim_default_dataset_key_not_known CHECK (dataset_key!=3 AND dataset_key!=2056 AND dataset_key!=2082 AND dataset_key!=2142 AND dataset_key!=2149 AND dataset_key!=2153 AND dataset_key!=2161 AND dataset_key!=2242 AND dataset_key!=2274 AND dataset_key!=2296 AND dataset_key!=2303 AND dataset_key!=2315 AND dataset_key!=2328 AND dataset_key!=2332 AND dataset_key!=2344 AND dataset_key!=2349 AND dataset_key!=2351 AND dataset_key!=2366 AND dataset_key!=2368 AND dataset_key!=2369 AND dataset_key!=2370);

ALTER TABLE verbatim ATTACH PARTITION verbatim_3 FOR VALUES IN (3);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2056 FOR VALUES IN (2056);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2082 FOR VALUES IN (2082);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2142 FOR VALUES IN (2142);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2149 FOR VALUES IN (2149);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2153 FOR VALUES IN (2153);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2161 FOR VALUES IN (2161);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2242 FOR VALUES IN (2242);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2274 FOR VALUES IN (2274);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2296 FOR VALUES IN (2296);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2303 FOR VALUES IN (2303);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2315 FOR VALUES IN (2315);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2328 FOR VALUES IN (2328);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2332 FOR VALUES IN (2332);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2344 FOR VALUES IN (2344);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2349 FOR VALUES IN (2349);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2351 FOR VALUES IN (2351);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2366 FOR VALUES IN (2366);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2368 FOR VALUES IN (2368);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2369 FOR VALUES IN (2369);
ALTER TABLE verbatim ATTACH PARTITION verbatim_2370 FOR VALUES IN (2370);

DROP TABLE verbatim_3_old;
DROP TABLE verbatim_2056_old;
DROP TABLE verbatim_2082_old;
DROP TABLE verbatim_2142_old;
DROP TABLE verbatim_2149_old;
DROP TABLE verbatim_2153_old;
DROP TABLE verbatim_2161_old;
DROP TABLE verbatim_2242_old;
DROP TABLE verbatim_2274_old;
DROP TABLE verbatim_2296_old;
DROP TABLE verbatim_2303_old;
DROP TABLE verbatim_2315_old;
DROP TABLE verbatim_2328_old;
DROP TABLE verbatim_2332_old;
DROP TABLE verbatim_2344_old;
DROP TABLE verbatim_2349_old;
DROP TABLE verbatim_2351_old;
DROP TABLE verbatim_2366_old;
DROP TABLE verbatim_2368_old;
DROP TABLE verbatim_2369_old;
DROP TABLE verbatim_2370_old;

--
-- DATA INTEGRITY ISSUES
-- sector_key is missing in some old project tables - update based on the usage or remove

-- DISTRIBUTION
UPDATE distribution_3 d SET sector_key=u.sector_key FROM name_usage_3 u WHERE u.id=d.taxon_id AND d.sector_key IS NULL;
UPDATE distribution x SET sector_key=u.sector_key FROM dataset d, name_usage u 
    WHERE x.dataset_key=d.key AND x.dataset_key=u.dataset_key AND d.origin='RELEASED' AND d.source_key=3 AND u.id=x.taxon_id AND x.sector_key IS NULL;
DELETE FROM distribution_3 WHERE sector_key IS NULL;
DELETE FROM distribution x USING dataset d, name_usage u 
    WHERE x.dataset_key=d.key AND x.dataset_key=u.dataset_key AND d.origin='RELEASED' AND d.source_key=3 AND u.id=x.taxon_id AND x.sector_key IS NULL;
DELETE FROM distribution x WHERE NOT EXISTS (SELECT TRUE FROM name_usage u WHERE u.dataset_key=x.dataset_key AND u.id=x.taxon_id);

-- VERNACULAR NAME
UPDATE vernacular_name_3 v SET sector_key=u.sector_key FROM name_usage_3 u WHERE u.id=v.taxon_id AND v.sector_key IS NULL;
UPDATE vernacular_name x SET sector_key=u.sector_key FROM dataset d, name_usage u 
    WHERE x.dataset_key=d.key AND x.dataset_key=u.dataset_key AND d.origin='RELEASED' AND d.source_key=3 AND u.id=x.taxon_id AND x.sector_key IS NULL;
DELETE FROM vernacular_name_3 WHERE sector_key IS NULL;
DELETE FROM vernacular_name x USING dataset d, name_usage u 
    WHERE x.dataset_key=d.key AND x.dataset_key=u.dataset_key AND d.origin='RELEASED' AND d.source_key=3 AND u.id=x.taxon_id AND x.sector_key IS NULL;

-- NAME REL
DELETE FROM name_rel x WHERE NOT EXISTS (SELECT TRUE FROM name n WHERE n.dataset_key=x.dataset_key AND n.id=x.name_id);
DELETE FROM name_rel x WHERE NOT EXISTS (SELECT TRUE FROM name n WHERE n.dataset_key=x.dataset_key AND n.id=x.related_name_id);

-- VERBATIM SOURCE (projects only)
DELETE FROM verbatim_source x WHERE NOT EXISTS (SELECT TRUE FROM name_usage u WHERE u.dataset_key=x.dataset_key AND u.id=x.id);

-- References had data integrity problems because the table was not attached for some weeks. Remove unused refs:
CREATE TABLE md_ref_fks AS
    SELECT dataset_key,published_in_id AS id FROM name WHERE published_in_id IS NOT NULL
      UNION
    SELECT dataset_key,reference_id FROM name_rel WHERE reference_id IS NOT NULL
      UNION
    SELECT dataset_key,reference_id FROM type_material WHERE reference_id IS NOT NULL
      UNION
    SELECT dataset_key,unnest(reference_ids) FROM name_usage WHERE reference_ids IS NOT NULL
      UNION
    SELECT dataset_key,according_to_id FROM name_usage WHERE according_to_id IS NOT NULL
      UNION
    SELECT dataset_key,reference_id FROM taxon_concept_rel WHERE reference_id IS NOT NULL
      UNION
    SELECT dataset_key,reference_id FROM species_interaction WHERE reference_id IS NOT NULL
      UNION
    SELECT dataset_key,reference_id FROM vernacular_name WHERE reference_id IS NOT NULL
      UNION
    SELECT dataset_key,reference_id FROM media WHERE reference_id IS NOT NULL
      UNION
    SELECT dataset_key,reference_id FROM distribution WHERE reference_id IS NOT NULL
      UNION
    SELECT dataset_key,reference_id FROM estimate WHERE reference_id IS NOT NULL;
CREATE UNIQUE INDEX ON md_ref_fks (dataset_key,id);
SELECT dataset_key, count(*) from reference r join dataset d on d.key=r.dataset_key where d.source_key=3 AND NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE r.dataset_key=rfk.dataset_key AND r.id=rfk.id) GROUP BY 1; 

delete from reference_2242 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=2242 AND r.id=rfk.id); 
delete from reference_2296 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=2296 AND r.id=rfk.id); 
delete from reference_2303 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=2303 AND r.id=rfk.id); 
delete from reference_2315 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=2315 AND r.id=rfk.id); 
delete from reference_2328 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=2328 AND r.id=rfk.id); 
delete from reference_2332 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=2332 AND r.id=rfk.id); 
delete from reference_2344 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=2344 AND r.id=rfk.id); 
delete from reference_2349 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=2349 AND r.id=rfk.id); 
delete from reference_2351 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=2351 AND r.id=rfk.id); 
delete from reference_2366 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=2366 AND r.id=rfk.id); 
delete from reference_2368 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=2368 AND r.id=rfk.id); 
delete from reference_9804 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=9804 AND r.id=rfk.id); 
delete from reference_9812 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=9812 AND r.id=rfk.id); 
delete from reference_9817 r where NOT EXISTS (SELECT TRUE FROM md_ref_fks rfk WHERE rfk.dataset_key=9817 AND r.id=rfk.id); 

DROP TABLE md_ref_fks;


--
-- FOREIGN KEYS
ALTER TABLE name_match ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector;
-- establish missing foreign key constraints (takes long time) which we should have created when the partitioning went live
--
ALTER TABLE verbatim_source ADD FOREIGN KEY (dataset_key, id) REFERENCES name_usage;
ALTER TABLE reference ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE reference ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector;
ALTER TABLE name ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE name ADD FOREIGN KEY (dataset_key, published_in_id) REFERENCES reference;
ALTER TABLE name ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector;
ALTER TABLE name_rel ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE name_rel ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector;
ALTER TABLE name_rel ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE name_rel ADD FOREIGN KEY (dataset_key, name_id) REFERENCES name;
ALTER TABLE name_rel ADD FOREIGN KEY (dataset_key, related_name_id) REFERENCES name;
ALTER TABLE type_material ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE type_material ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector;
ALTER TABLE type_material ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE type_material ADD FOREIGN KEY (dataset_key, name_id) REFERENCES name;
ALTER TABLE name_usage ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE name_usage ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector;
ALTER TABLE name_usage ADD FOREIGN KEY (dataset_key, according_to_id) REFERENCES reference;
ALTER TABLE name_usage ADD FOREIGN KEY (dataset_key, parent_id) REFERENCES name_usage DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE name_usage ADD FOREIGN KEY (dataset_key, name_id) REFERENCES name;
ALTER TABLE taxon_concept_rel ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE taxon_concept_rel ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector;
ALTER TABLE taxon_concept_rel ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE taxon_concept_rel ADD FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage;
ALTER TABLE taxon_concept_rel ADD FOREIGN KEY (dataset_key, related_taxon_id) REFERENCES name_usage;
ALTER TABLE species_interaction ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE species_interaction ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector;
ALTER TABLE species_interaction ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE species_interaction ADD FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage;
ALTER TABLE species_interaction ADD FOREIGN KEY (dataset_key, related_taxon_id) REFERENCES name_usage;
ALTER TABLE vernacular_name ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE vernacular_name ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector;
ALTER TABLE vernacular_name ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE vernacular_name ADD FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage;
ALTER TABLE distribution ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE distribution ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector;
ALTER TABLE distribution ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE distribution ADD FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage;
ALTER TABLE treatment ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE treatment ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector;
ALTER TABLE treatment ADD FOREIGN KEY (dataset_key, id) REFERENCES name_usage;
ALTER TABLE media ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE media ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector;
ALTER TABLE media ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE media ADD FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage;

-- INDEX UPDATE
DROP INDEX name_rel_dataset_key_name_id_type_idx;
CREATE INDEX ON name_rel (dataset_key, name_id);
CREATE INDEX ON name_rel (dataset_key, related_name_id);
DROP INDEX taxon_concept_rel_dataset_key_taxon_id_type_idx;
CREATE INDEX ON taxon_concept_rel (dataset_key, taxon_id);
CREATE INDEX ON taxon_concept_rel (dataset_key, related_taxon_id);
DROP INDEX species_interaction_dataset_key_taxon_id_type_idx;
CREATE INDEX ON species_interaction (dataset_key, taxon_id);
CREATE INDEX ON species_interaction (dataset_key, related_taxon_id);
```

### 2022-03-30 changed dataset types
```
ALTER TABLE dataset ALTER COLUMN type SET DEFAULT null;
ALTER TABLE dataset ALTER COLUMN type TYPE text;
ALTER TABLE dataset_archive ALTER COLUMN type TYPE text;
ALTER TABLE dataset_source ALTER COLUMN type TYPE text;
DROP TYPE DATASETTYPE;
CREATE TYPE DATASETTYPE AS ENUM (
  'NOMENCLATURAL',
  'TAXONOMIC',
  'PHYLOGENETIC',
  'ARTICLE',
  'LEGAL',
  'THEMATIC',
  'OTHER'
);
ALTER TABLE dataset ALTER COLUMN type TYPE DATASETTYPE USING type::DATASETTYPE;
ALTER TABLE dataset_archive ALTER COLUMN type TYPE DATASETTYPE USING type::DATASETTYPE;
ALTER TABLE dataset_source ALTER COLUMN type TYPE DATASETTYPE USING type::DATASETTYPE;
ALTER TABLE dataset ALTER COLUMN type SET DEFAULT 'OTHER'::DATASETTYPE;
```

### 2022-03-28 new issue
```
ALTER TYPE ISSUE ADD VALUE 'AUTHORSHIP_REMOVED';
```

### 2022-03-25 missing names index indices for pattern search
```
CREATE INDEX ON names_index (scientific_name);
CREATE INDEX ON names_index (scientific_name) WHERE id = canonical_id;
```

### 2022-03-11 dataset attempt stored with sector import 
```
ALTER TABLE sector_import ADD COLUMN dataset_attempt INTEGER;

-- update dataset_attempt in existing imports
CREATE TABLE s_source_attempts as SELECT dataset_key as source_key, attempt, finished, state 
FROM dataset_import di 
WHERE job='ImportJob' and state ='FINISHED';
ALTER TABLE s_source_attempts ADD PRIMARY KEY (source_key, attempt);

CREATE TABLE s_sector AS SELECT DISTINCT p.key as project_key, subject_dataset_key AS source_key, s.id AS sector_key 
FROM sector s JOIN dataset d on d.key=s.dataset_key LEFT JOIN dataset p on p.key=coalesce(d.source_key,d.key) ORDER BY 1,2,3;
ALTER TABLE s_sector ADD PRIMARY KEY (project_key, sector_key);

CREATE TABLE s_sync AS SELECT si.dataset_key,si.sector_key,si.attempt,si.state,si.finished, s.source_key, max(a.attempt) as dataset_attempt
FROM sector_import si 
 LEFT JOIN s_sector s ON s.sector_key=si.sector_key AND s.project_key=si.dataset_key
 LEFT JOIN s_source_attempts a ON s.source_key=a.source_key AND a.finished < si.started 
WHERE job='SectorSync'
GROUP BY 1,2,3,4,5,6;
ALTER TABLE s_sync ADD PRIMARY KEY (dataset_key, sector_key, attempt);

UPDATE sector_import i SET dataset_attempt=s.dataset_attempt 
FROM s_sync s
WHERE s.dataset_key=i.dataset_key AND s.sector_key=i.sector_key AND s.attempt=i.attempt;

-- check syncs without dataset_attempt
SELECT dataset_key, sector_key, attempt, job, state, started from sector_import WHERE dataset_attempt IS NULL ORDER BY 1,2,3;

DROP TABLE s_sync;
DROP TABLE s_sector;
DROP TABLE s_source_attempts;
```

### 2022-03-09 new higher ranks
```
ALTER TYPE RANK ADD VALUE 'PARVPHYLUM' AFTER 'INFRAPHYLUM';
ALTER TYPE RANK ADD VALUE 'MICROPHYLUM' AFTER 'PARVPHYLUM';
ALTER TYPE RANK ADD VALUE 'NANOPHYLUM' AFTER 'MICROPHYLUM';
ALTER TYPE RANK ADD VALUE 'GIGACLASS' AFTER 'NANOPHYLUM';
ALTER TYPE RANK ADD VALUE 'MEGACLASS' AFTER 'GIGACLASS';
ALTER TYPE RANK ADD VALUE 'MEGACOHORT' BEFORE 'SUPERCOHORT';
```

### 2022-03-07 dataset keys based on origin
The dataset key based partitioning differs between external datasets that live on the default partition
and managed & released datasets that live on their own, dedicated partition.
When a new non external dataset is created, new tables need to be created and finally attached to the main tables.
For this to happen quick the default partition needs to have a check constraint that excludes those expected new keys.
```
-- find out the current maximum dataset key to replace $MAX below:
SELECT max(key) FROM dataset;
-- gives 9812 ON PROD 22th March 2022. With config minExternalDatasetKey: 20000 this then becomes: 
ALTER TABLE verbatim_default ADD CONSTRAINT verbatim_default_dataset_key_no_project_check CHECK (dataset_key < 9812 OR dataset_key >= 20000);
ALTER TABLE reference_default ADD CONSTRAINT reference_default_dataset_key_no_project_check CHECK (dataset_key < 9812 OR dataset_key >= 20000);
ALTER TABLE name_default ADD CONSTRAINT name_default_dataset_key_no_project_check CHECK (dataset_key < 9812 OR dataset_key >= 20000);
ALTER TABLE name_rel_default ADD CONSTRAINT name_rel_default_dataset_key_no_project_check CHECK (dataset_key < 9812 OR dataset_key >= 20000);
ALTER TABLE type_material_default ADD CONSTRAINT type_material_default_dataset_key_no_project_check CHECK (dataset_key < 9812 OR dataset_key >= 20000);
ALTER TABLE name_usage_default ADD CONSTRAINT name_usage_default_dataset_key_no_project_check CHECK (dataset_key < 9812 OR dataset_key >= 20000);
ALTER TABLE taxon_concept_rel_default ADD CONSTRAINT taxon_concept_rel_default_dataset_key_no_project_check CHECK (dataset_key < 9812 OR dataset_key >= 20000);
ALTER TABLE species_interaction_default ADD CONSTRAINT species_interaction_default_dataset_key_no_project_check CHECK (dataset_key < 9812 OR dataset_key >= 20000);
ALTER TABLE distribution_default ADD CONSTRAINT distribution_default_dataset_key_no_project_check CHECK (dataset_key < 9812 OR dataset_key >= 20000);
ALTER TABLE media_default ADD CONSTRAINT media_default_dataset_key_no_project_check CHECK (dataset_key < 9812 OR dataset_key >= 20000);
ALTER TABLE treatment_default ADD CONSTRAINT treatment_default_dataset_key_no_project_check CHECK (dataset_key < 9812 OR dataset_key >= 20000);
ALTER TABLE vernacular_name_default ADD CONSTRAINT vernacular_name_default_dataset_key_no_project_check CHECK (dataset_key < 9812 OR dataset_key >= 20000);
```

### 2022-02-22 new issues
```
ALTER TYPE ISSUE ADD VALUE 'MULTI_WORD_MONOMIAL';
ALTER TYPE ISSUE ADD VALUE 'WRONG_MONOMIAL_CASE';
```

### 2022-02-22 names archive
```
CREATE TYPE IDREPORTTYPE AS ENUM (
  'DELETED',
  'RESURRECTED',
  'CREATED'
);

ALTER TABLE dataset DROP COLUMN doc;
ALTER TABLE dataset ADD COLUMN doc tsvector GENERATED ALWAYS AS (
      setweight(to_tsvector('simple2', coalesce(alias,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(title,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(doi, '')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(key::text, '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(issn, '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(identifier::text, '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(agent_str(creator), '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(agent_str(publisher), '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(version, '')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(description,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(geographic_scope,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(taxonomic_scope,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(temporal_scope,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(agent_str(contact), '')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(agent_str(editor), '')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(agent_str(contributor), '')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(gbif_key::text,'')), 'C')
  ) STORED;


CREATE TABLE id_report (
  id INTEGER NOT NULL,
  dataset_key INTEGER NOT NULL,
  type IDREPORTTYPE NOT NULL,
  PRIMARY KEY (dataset_key, id)
);
CREATE INDEX ON id_report (dataset_key);

CREATE TABLE name_usage_archive (
  id TEXT NOT NULL,
  n_id TEXT NOT NULL,
  dataset_key INTEGER NOT NULL,
  -- shared with name table, keep manually in sync!
  n_rank RANK NOT NULL,
  n_candidatus BOOLEAN DEFAULT FALSE,
  n_notho NAMEPART,
  n_code NOMCODE,
  n_nom_status NOMSTATUS,
  n_origin ORIGIN NOT NULL,
  n_type NAMETYPE NOT NULL,
  n_scientific_name TEXT NOT NULL,
  n_authorship TEXT,
  n_uninomial TEXT,
  n_genus TEXT,
  n_infrageneric_epithet TEXT,
  n_specific_epithet TEXT,
  n_infraspecific_epithet TEXT,
  n_cultivar_epithet TEXT,
  n_basionym_authors TEXT[] DEFAULT '{}',
  n_basionym_ex_authors TEXT[] DEFAULT '{}',
  n_basionym_year TEXT,
  n_combination_authors TEXT[] DEFAULT '{}',
  n_combination_ex_authors TEXT[] DEFAULT '{}',
  n_combination_year TEXT,
  n_sanctioning_author TEXT,
  n_published_in_id TEXT,
  n_published_in_page TEXT,
  n_nomenclatural_note TEXT,
  n_unparsed TEXT,
  n_remarks TEXT,
  -- common with name_usage, keep in sync!
  extinct BOOLEAN,
  status TAXONOMICSTATUS NOT NULL,
  origin ORIGIN NOT NULL,
  parent_id TEXT,
  name_phrase TEXT,
  link TEXT,
  remarks TEXT,
  -- archive specifics, will be dropped from partitioned name table
  according_to TEXT,
  basionym SIMPLE_NAME,
  classification SIMPLE_NAME[],
  published_in TEXT,
  first_release_key INTEGER,
  last_release_key INTEGER,

  PRIMARY KEY (dataset_key, id),
  FOREIGN KEY (dataset_key) REFERENCES dataset,
  FOREIGN KEY (first_release_key) REFERENCES dataset,
  FOREIGN KEY (last_release_key) REFERENCES dataset
);

CREATE TABLE name_usage_archive_match (
  dataset_key INTEGER NOT NULL,
  index_id INTEGER NOT NULL REFERENCES names_index,
  usage_id TEXT NOT NULL,
  type MATCHTYPE,
  PRIMARY KEY (dataset_key, usage_id)
);
CREATE INDEX ON name_usage_archive_match (dataset_key, index_id);
CREATE INDEX ON name_usage_archive_match (index_id);

-- insert id mapping file generated by IdConverterTest.writeMappingFile !!!
CREATE TABLE latin29 (
  id TEXT,
  idnum INTEGER,
  PRIMARY KEY (id)
);
\copy latin29 (idnum,id) from 'latin29.txt' 

---
-- populate id reports
---
CREATE SCHEMA idr;

-- track releases in sequential order
CREATE TABLE idr.releases (
	key int PRIMARY KEY,
	first boolean,
	seq serial,
	attempt int,
	project_key int
);
INSERT INTO idr.releases (project_key,key,attempt,first)
SELECT p.key AS project_key, r.key AS release_key, r.attempt, (
  SELECT r.key = min(key) FROM dataset 
  WHERE origin='RELEASED' AND deleted IS NULL AND NOT private AND source_key=p.key
)  
FROM dataset p JOIN dataset r ON r.source_key=p.key 
WHERE p.origin='PROJECT' AND r.origin='RELEASED' AND r.deleted IS NULL AND NOT r.private
ORDER BY p.key, r.created;

-- copy ids into a faster temp table
CREATE TABLE idr.ids (
  dataset_key INTEGER,
  id TEXT,
  idnum INTEGER,
  PRIMARY KEY (dataset_key, id)
);
INSERT INTO idr.ids (dataset_key,id) 
SELECT u.dataset_key, u.id
FROM idr.releases d JOIN name_usage u ON d.key=u.dataset_key;

CREATE INDEX ON idr.ids (id);
CREATE INDEX ON idr.ids (dataset_key);

-- insert all first releases
INSERT INTO id_report (type,dataset_key,id) 
SELECT 'CREATED', i.dataset_key, l.idnum
FROM idr.releases r 
  JOIN idr.ids i ON i.dataset_key=r.key 
  JOIN latin29 l ON l.id=i.id  
WHERE r.first;

-- now each event type for all subsequent releases
-- DELETED
INSERT INTO id_report (type,dataset_key,id) 
SELECT 'DELETED', r2.key, l.idnum
FROM idr.releases r1 
  JOIN idr.releases r2 ON r1.project_key=r2.project_key AND r2.seq=r1.seq+1    
  JOIN idr.ids i1 ON i1.dataset_key=r1.key 
  JOIN latin29 l ON l.id=i1.id   
WHERE NOT EXISTS (
  SELECT NULL FROM idr.ids i2
  WHERE i2.id = i1.id AND i2.dataset_key=r2.key
);

-- RESURRECTED
INSERT INTO id_report (type,dataset_key,id) 
SELECT 'RESURRECTED', i.dataset_key, l.idnum
FROM idr.releases r
  JOIN idr.releases rp ON rp.project_key=r.project_key AND rp.seq=r.seq-1    
  JOIN idr.ids i ON i.dataset_key=r.key 
  JOIN latin29 l ON l.id=i.id   
  LEFT JOIN idr.ids ip ON ip.dataset_key=rp.key AND ip.id=i.id 
WHERE NOT r.first AND ip.id IS NULL AND EXISTS (
  SELECT NULL 
  FROM idr.ids prev
    JOIN idr.releases prev_r ON prev_r.key=prev.dataset_key    
  WHERE prev.id=i.id AND prev_r.project_key=r.project_key AND prev_r.seq<r.seq
  LIMIT 1
) ;

-- CREATED
INSERT INTO id_report (type,dataset_key,id) 
SELECT 'CREATED', i.dataset_key, map.idnum
FROM idr.releases r
  JOIN idr.ids i ON i.dataset_key=r.key 
  JOIN latin29 map ON map.id=i.id    
WHERE NOT r.first AND NOT EXISTS (
  SELECT NULL 
  FROM idr.ids prev
    JOIN idr.releases prev_r ON prev_r.key=prev.dataset_key    
  WHERE prev.id=i.id AND prev_r.project_key=r.project_key AND prev_r.seq<r.seq
  LIMIT 1
);
```

With id reports in place you can now run the Migration tool.
Finally the temp schema can be dropped:

```
DROP SCHEMA idr;
```

### 2022-02-09 add DIACRITIC_CHARACTERS issue
```
ALTER TYPE ISSUE ADD VALUE 'DIACRITIC_CHARACTERS';
```

### 2022-02-09 add regex search to name index
```
DROP INDEX names_index_lower_idx;
DROP INDEX estimate_dataset_key_target_id_idx1;
CREATE INDEX ON name (dataset_key, scientific_name text_pattern_ops);
```

### 2022-01-17 dataset partitioning without cascading deletes
```
-- general table changes first
ALTER TABLE name DROP COLUMN homotypic_name_id CASCADE;
DROP FUNCTION homotypic_name_id_default CASCADE;

CREATE EXTENSION IF NOT EXISTS btree_gin;

DROP INDEX verbatim_doc_idx;
DROP INDEX verbatim_issues_idx;
DROP INDEX verbatim_terms_idx;
DROP INDEX verbatim_type_idx;
DROP INDEX verbatim_source_issues_idx;
DROP INDEX reference_doc_idx;
DROP INDEX reference_sector_key_idx;
DROP INDEX reference_verbatim_key_idx;
DROP INDEX name_lower_idx;
DROP INDEX name_published_in_id_idx;
DROP INDEX name_scientific_name_normalized_idx;
DROP INDEX name_sector_key_idx;
DROP INDEX name_verbatim_key_idx;
DROP INDEX name_rel_name_id_idx;
DROP INDEX name_rel_reference_id_idx;
DROP INDEX name_rel_published_in_id_idx;
DROP INDEX name_rel_related_name_id_idx;
DROP INDEX name_rel_sector_key_idx;
DROP INDEX name_rel_verbatim_key_idx;
DROP INDEX type_material_name_id_idx;
DROP INDEX type_material_reference_id_idx;
DROP INDEX type_material_sector_key_idx;
DROP INDEX type_material_verbatim_key_idx;
DROP INDEX name_usage_according_to_id_idx;
DROP INDEX name_usage_name_id_idx;
DROP INDEX name_usage_parent_id_idx;
DROP INDEX name_usage_sector_key_idx;
DROP INDEX name_usage_verbatim_key_idx;
DROP INDEX taxon_concept_rel_reference_id_idx;
DROP INDEX taxon_concept_rel_sector_key_idx;
DROP INDEX taxon_concept_rel_taxon_id_type_idx;
DROP INDEX taxon_concept_rel_verbatim_key_idx;
DROP INDEX species_interaction_reference_id_idx;
DROP INDEX species_interaction_sector_key_idx;
DROP INDEX species_interaction_taxon_id_type_idx;
DROP INDEX species_interaction_verbatim_key_idx;
DROP INDEX vernacular_name_doc_idx;
DROP INDEX vernacular_name_reference_id_idx;
DROP INDEX vernacular_name_sector_key_idx;
DROP INDEX vernacular_name_taxon_id_idx;
DROP INDEX vernacular_name_verbatim_key_idx;
DROP INDEX distribution_reference_id_idx;
DROP INDEX distribution_sector_key_idx;
DROP INDEX distribution_taxon_id_idx;
DROP INDEX distribution_verbatim_key_idx;
DROP INDEX treatment_sector_key_idx;
DROP INDEX treatment_verbatim_key_idx;
DROP INDEX media_reference_id_idx;
DROP INDEX media_sector_key_idx;
DROP INDEX media_taxon_id_idx;
DROP INDEX media_verbatim_key_idx;

CREATE OR REPLACE FUNCTION classification_sn(v_dataset_key INTEGER, v_id TEXT, v_inc_self BOOLEAN default false) RETURNS simple_name[] AS $$
	declare seql TEXT;
	declare parents simple_name[];
BEGIN
    seql := 'WITH RECURSIVE x AS ('
        || 'SELECT t.id, t.parent_id, (t.id,n.rank,n.scientific_name,n.authorship)::simple_name AS sn FROM name_usage t '
        || '  JOIN name n ON n.dataset_key=$1 AND n.id=t.name_id WHERE t.dataset_key=$1 AND t.id = $2'
        || ' UNION ALL '
        || 'SELECT t.id, t.parent_id, (t.id,n.rank,n.scientific_name,n.authorship)::simple_name FROM x, name_usage t '
        || '  JOIN name n ON n.dataset_key=$1 AND n.id=t.name_id WHERE t.dataset_key=$1 AND t.id = x.parent_id'
        || ') SELECT array_agg(sn) FROM x';

    IF NOT v_inc_self THEN
        seql := seql || ' WHERE id != $1';
    END IF;

    EXECUTE seql
    INTO parents
    USING v_dataset_key, v_id;
    RETURN (array_reverse(parents));
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION track_usage_count()
RETURNS TRIGGER AS
$$
  DECLARE
  BEGIN
      -- making use of the special variable TG_OP to work out the operation.
      -- we assume we never mix records from several datasets in an insert or delete statement !!!
      IF (TG_OP = 'DELETE') THEN
        EXECUTE 'UPDATE usage_count set counter=counter+(select count(*) from deleted) where dataset_key=(SELECT dataset_key FROM deleted LIMIT 1)';
      ELSIF (TG_OP = 'INSERT') THEN
        EXECUTE 'UPDATE usage_count set counter=counter-(select count(*) from inserted) where dataset_key=(SELECT dataset_key FROM inserted LIMIT 1)';
      END IF;

    RETURN NULL;
  END;
$$
LANGUAGE 'plpgsql';
```

execute the following to clean project tables for managed and released datasets each:
```
./exec-sql.sh sql/partitioning1.sql --origin PROJECT
./exec-sql.sh sql/partitioning1.sql --origin RELEASED

ALTER TABLE verbatim_source_{KEY} DROP CONSTRAINT IF EXISTS verbatim_source_{KEY}_id_fkey;
ALTER TABLE verbatim_source_{KEY} DROP CONSTRAINT IF EXISTS verbatim_source_{KEY}_pkey;
```


Then for all partition suffices execute the following to remove previous triggers, indices, primary and foreign keys:
```
./exec-sql.sh sql/partitioning2.sql

--
-- TRIGGER
--
DROP TRIGGER IF EXISTS name_trigger_{KEY} ON name_{KEY};

DROP TRIGGER IF EXISTS trg_name_usage_{KEY}_insert ON name_usage_{KEY};
CREATE TRIGGER trg_name_usage_{KEY}_insert AFTER INSERT ON name_usage_{KEY}
REFERENCING NEW TABLE AS inserted
FOR EACH STATEMENT EXECUTE FUNCTION track_usage_count();

DROP TRIGGER IF EXISTS trg_name_usage_{KEY}_delete ON name_usage_{KEY};
CREATE TRIGGER trg_name_usage_{KEY}_delete AFTER DELETE ON name_usage_{KEY}
REFERENCING OLD TABLE AS deleted
FOR EACH STATEMENT EXECUTE FUNCTION track_usage_count();

--
-- FOREIGN KEYS
--
ALTER TABLE reference_{KEY} DROP CONSTRAINT IF EXISTS reference_{KEY}_verbatim_key_fkey;
ALTER TABLE name_{KEY} DROP CONSTRAINT IF EXISTS name_{KEY}_verbatim_key_fkey;
ALTER TABLE name_{KEY} DROP CONSTRAINT IF EXISTS name_{KEY}_published_in_id_fkey;
ALTER TABLE name_rel_{KEY} DROP CONSTRAINT IF EXISTS name_rel_{KEY}_verbatim_key_fkey;
ALTER TABLE name_rel_{KEY} DROP CONSTRAINT IF EXISTS name_rel_{KEY}_reference_id_fkey;
ALTER TABLE name_rel_{KEY} DROP CONSTRAINT IF EXISTS name_rel_{KEY}_published_in_id_fkey;
ALTER TABLE name_rel_{KEY} DROP CONSTRAINT IF EXISTS name_rel_{KEY}_name_id_fkey;
ALTER TABLE name_rel_{KEY} DROP CONSTRAINT IF EXISTS name_rel_{KEY}_related_name_id_fkey;
ALTER TABLE type_material_{KEY} DROP CONSTRAINT IF EXISTS type_material_{KEY}_verbatim_key_fkey;
ALTER TABLE type_material_{KEY} DROP CONSTRAINT IF EXISTS type_material_{KEY}_reference_id_fkey;
ALTER TABLE type_material_{KEY} DROP CONSTRAINT IF EXISTS type_material_{KEY}_name_id_fkey;
ALTER TABLE name_usage_{KEY} DROP CONSTRAINT IF EXISTS name_usage_{KEY}_verbatim_key_fkey;
ALTER TABLE name_usage_{KEY} DROP CONSTRAINT IF EXISTS name_usage_{KEY}_according_to_id_fkey;
ALTER TABLE name_usage_{KEY} DROP CONSTRAINT IF EXISTS name_usage_{KEY}_parent_id_fkey;
ALTER TABLE name_usage_{KEY} DROP CONSTRAINT IF EXISTS name_usage_{KEY}_name_id_fkey;
ALTER TABLE taxon_concept_rel_{KEY} DROP CONSTRAINT IF EXISTS taxon_concept_rel_{KEY}_verbatim_key_fkey;
ALTER TABLE taxon_concept_rel_{KEY} DROP CONSTRAINT IF EXISTS taxon_concept_rel_{KEY}_reference_id_fkey;
ALTER TABLE taxon_concept_rel_{KEY} DROP CONSTRAINT IF EXISTS taxon_concept_rel_{KEY}_taxon_id_fkey;
ALTER TABLE taxon_concept_rel_{KEY} DROP CONSTRAINT IF EXISTS taxon_concept_rel_{KEY}_related_taxon_id_fkey;
ALTER TABLE species_interaction_{KEY} DROP CONSTRAINT IF EXISTS species_interaction_{KEY}_verbatim_key_fkey;
ALTER TABLE species_interaction_{KEY} DROP CONSTRAINT IF EXISTS species_interaction_{KEY}_reference_id_fkey;
ALTER TABLE species_interaction_{KEY} DROP CONSTRAINT IF EXISTS species_interaction_{KEY}_taxon_id_fkey;
ALTER TABLE species_interaction_{KEY} DROP CONSTRAINT IF EXISTS species_interaction_{KEY}_related_taxon_id_fkey;
ALTER TABLE distribution_{KEY} DROP CONSTRAINT IF EXISTS distribution_{KEY}_verbatim_key_fkey;
ALTER TABLE distribution_{KEY} DROP CONSTRAINT IF EXISTS distribution_{KEY}_reference_id_fkey;
ALTER TABLE distribution_{KEY} DROP CONSTRAINT IF EXISTS distribution_{KEY}_taxon_id_fkey;
ALTER TABLE media_{KEY} DROP CONSTRAINT IF EXISTS media_{KEY}_verbatim_key_fkey;
ALTER TABLE media_{KEY} DROP CONSTRAINT IF EXISTS media_{KEY}_reference_id_fkey;
ALTER TABLE media_{KEY} DROP CONSTRAINT IF EXISTS media_{KEY}_taxon_id_fkey;
ALTER TABLE treatment_{KEY} DROP CONSTRAINT IF EXISTS treatment_{KEY}_verbatim_key_fkey;
ALTER TABLE treatment_{KEY} DROP CONSTRAINT IF EXISTS treatment_{KEY}_id_fkey;
ALTER TABLE vernacular_name_{KEY} DROP CONSTRAINT IF EXISTS vernacular_name_{KEY}_verbatim_key_fkey;
ALTER TABLE vernacular_name_{KEY} DROP CONSTRAINT IF EXISTS vernacular_name_{KEY}_reference_id_fkey;
ALTER TABLE vernacular_name_{KEY} DROP CONSTRAINT IF EXISTS vernacular_name_{KEY}_taxon_id_fkey;

--
-- PRIMARY KEYS
--
ALTER TABLE verbatim_{KEY} DROP CONSTRAINT IF EXISTS verbatim_{KEY}_pkey;
ALTER TABLE reference_{KEY} DROP CONSTRAINT IF EXISTS reference_{KEY}_pkey;
ALTER TABLE name_{KEY} DROP CONSTRAINT IF EXISTS name_{KEY}_pkey;
ALTER TABLE name_rel_{KEY} DROP CONSTRAINT IF EXISTS name_rel_{KEY}_pkey;
ALTER TABLE type_material_{KEY} DROP CONSTRAINT IF EXISTS type_material_{KEY}_pkey;
ALTER TABLE name_usage_{KEY} DROP CONSTRAINT IF EXISTS name_usage_{KEY}_pkey;
ALTER TABLE distribution_{KEY} DROP CONSTRAINT IF EXISTS distribution_{KEY}_pkey;
ALTER TABLE taxon_concept_rel_{KEY} DROP CONSTRAINT IF EXISTS taxon_concept_rel_{KEY}_pkey;
ALTER TABLE species_interaction_{KEY} DROP CONSTRAINT IF EXISTS species_interaction_{KEY}_pkey;
ALTER TABLE taxon_concept_rel_{KEY} DROP CONSTRAINT IF EXISTS taxon_concept_rel_{KEY}_pkey;
ALTER TABLE vernacular_name_{KEY} DROP CONSTRAINT IF EXISTS vernacular_name_{KEY}_pkey;
ALTER TABLE media_{KEY} DROP CONSTRAINT IF EXISTS media_{KEY}_pkey;
ALTER TABLE treatment_{KEY} DROP CONSTRAINT IF EXISTS treatment_{KEY}_pkey;
```

Now we can create default subpartitions with a configurable number of shards using the repartition command.
Note that the postgres user that runs this must have (temporary) SUPERUSER rights to change the session_replication_role environment setting!
```
ALTER USER col WITH SUPERUSER;
./repartition.sh {PORT} --num 12
```

Finally Run:
```
DROP FUNCTION count_usage_on_insert;

--
-- PRIMARY KEYS
--
ALTER TABLE verbatim ADD PRIMARY KEY (dataset_key, id);
ALTER TABLE reference ADD PRIMARY KEY (dataset_key, id);
ALTER TABLE name ADD PRIMARY KEY (dataset_key, id);
ALTER TABLE name_rel ADD PRIMARY KEY (dataset_key, id);
ALTER TABLE type_material ADD PRIMARY KEY (dataset_key, id);
ALTER TABLE name_usage ADD PRIMARY KEY (dataset_key, id);
ALTER TABLE distribution ADD PRIMARY KEY (dataset_key, id);
ALTER TABLE taxon_concept_rel ADD PRIMARY KEY (dataset_key, id);
ALTER TABLE species_interaction ADD PRIMARY KEY (dataset_key, id);
ALTER TABLE vernacular_name ADD PRIMARY KEY (dataset_key, id);
ALTER TABLE media ADD PRIMARY KEY (dataset_key, id);
ALTER TABLE treatment ADD PRIMARY KEY (dataset_key, id);
ALTER TABLE verbatim_source ADD PRIMARY KEY (dataset_key, id);

--
-- FOREIGN KEYS
--
ALTER TABLE reference ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE name ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE name ADD FOREIGN KEY (dataset_key, published_in_id) REFERENCES reference;
ALTER TABLE name_rel ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE name_rel ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE name_rel ADD FOREIGN KEY (dataset_key, name_id) REFERENCES name;
ALTER TABLE name_rel ADD FOREIGN KEY (dataset_key, related_name_id) REFERENCES name;
ALTER TABLE type_material ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE type_material ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE type_material ADD FOREIGN KEY (dataset_key, name_id) REFERENCES name;
ALTER TABLE name_usage ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE name_usage ADD FOREIGN KEY (dataset_key, according_to_id) REFERENCES reference;
ALTER TABLE name_usage ADD FOREIGN KEY (dataset_key, parent_id) REFERENCES name_usage DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE name_usage ADD FOREIGN KEY (dataset_key, name_id) REFERENCES name;
ALTER TABLE taxon_concept_rel ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE taxon_concept_rel ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE taxon_concept_rel ADD FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage;
ALTER TABLE taxon_concept_rel ADD FOREIGN KEY (dataset_key, related_taxon_id) REFERENCES name_usage;
ALTER TABLE species_interaction ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE species_interaction ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE species_interaction ADD FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage;
ALTER TABLE species_interaction ADD FOREIGN KEY (dataset_key, related_taxon_id) REFERENCES name_usage;
ALTER TABLE distribution ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE distribution ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE distribution ADD FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage;
ALTER TABLE media ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE media ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE media ADD FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage;
ALTER TABLE treatment ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE treatment ADD FOREIGN KEY (dataset_key, id) REFERENCES name_usage;
ALTER TABLE vernacular_name ADD FOREIGN KEY (dataset_key, verbatim_key) REFERENCES verbatim;
ALTER TABLE vernacular_name ADD FOREIGN KEY (dataset_key, reference_id) REFERENCES reference;
ALTER TABLE vernacular_name ADD FOREIGN KEY (dataset_key, taxon_id) REFERENCES name_usage;
ALTER TABLE verbatim_source ADD FOREIGN KEY (dataset_key, id) REFERENCES name_usage;

--
-- INDICES
--
CREATE INDEX ON verbatim (dataset_key, type);
CREATE INDEX ON verbatim USING GIN (dataset_key, doc);
CREATE INDEX ON verbatim USING GIN (dataset_key, issues);
CREATE INDEX ON verbatim USING GIN (dataset_key, terms jsonb_path_ops);
CREATE INDEX ON verbatim_source USING GIN(dataset_key, issues);
CREATE INDEX ON reference (dataset_key, verbatim_key);
CREATE INDEX ON reference (dataset_key, sector_key);
CREATE INDEX ON reference USING GIN (dataset_key, doc);
CREATE INDEX ON name (dataset_key, sector_key);
CREATE INDEX ON name (dataset_key, verbatim_key);
CREATE INDEX ON name (dataset_key, published_in_id);
CREATE INDEX ON name (dataset_key, lower(scientific_name));
CREATE INDEX ON name (dataset_key, scientific_name_normalized);
CREATE INDEX ON name_rel (dataset_key, sector_key);
CREATE INDEX ON name_rel (dataset_key, verbatim_key);
CREATE INDEX ON name_rel (dataset_key, reference_id);
CREATE INDEX ON name_rel (dataset_key, name_id);
CREATE INDEX ON name_rel (dataset_key, related_name_id);
CREATE INDEX ON type_material (dataset_key, name_id);
CREATE INDEX ON type_material (dataset_key, sector_key);
CREATE INDEX ON type_material (dataset_key, verbatim_key);
CREATE INDEX ON type_material (dataset_key, reference_id);
CREATE INDEX ON name_usage (dataset_key, name_id);
CREATE INDEX ON name_usage (dataset_key, parent_id);
CREATE INDEX ON name_usage (dataset_key, verbatim_key);
CREATE INDEX ON name_usage (dataset_key, sector_key);
CREATE INDEX ON name_usage (dataset_key, according_to_id);
CREATE INDEX ON taxon_concept_rel (dataset_key, taxon_id, type);
CREATE INDEX ON taxon_concept_rel (dataset_key, sector_key);
CREATE INDEX ON taxon_concept_rel (dataset_key, verbatim_key);
CREATE INDEX ON taxon_concept_rel (dataset_key, reference_id);
CREATE INDEX ON species_interaction (dataset_key, taxon_id, type);
CREATE INDEX ON species_interaction (dataset_key, sector_key);
CREATE INDEX ON species_interaction (dataset_key, verbatim_key);
CREATE INDEX ON species_interaction (dataset_key, reference_id);
CREATE INDEX ON vernacular_name (dataset_key, taxon_id);
CREATE INDEX ON vernacular_name (dataset_key, sector_key);
CREATE INDEX ON vernacular_name (dataset_key, verbatim_key);
CREATE INDEX ON vernacular_name (dataset_key, reference_id);
CREATE INDEX ON vernacular_name USING GIN (dataset_key, doc);
CREATE INDEX ON distribution (dataset_key, taxon_id);
CREATE INDEX ON distribution (dataset_key, sector_key);
CREATE INDEX ON distribution (dataset_key, verbatim_key);
CREATE INDEX ON distribution (dataset_key, reference_id);
CREATE INDEX ON treatment (dataset_key, sector_key);
CREATE INDEX ON treatment (dataset_key, verbatim_key);
CREATE INDEX ON media (dataset_key, taxon_id);
CREATE INDEX ON media (dataset_key, sector_key);
CREATE INDEX ON media (dataset_key, verbatim_key);
CREATE INDEX ON media (dataset_key, reference_id);

ALTER USER col WITH NOSUPERUSER;
```

### 2022-01-14 blocking user
```
ALTER TABLE "user" ADD COLUMN blocked TIMESTAMP WITHOUT TIME ZONE;
ALTER TABLE "user" DROP COLUMN deleted;
```

### 2022-01-13 reviewer role
```
ALTER TABLE dataset RENAME COLUMN access_control TO acl_editor;
ALTER TABLE dataset ADD COLUMN acl_reviewer INT[];
ALTER TYPE USER_ROLE ADD VALUE 'REVIEWER' BEFORE 'EDITOR';
```

### 2021-12-15 new issue
```
ALTER TYPE ISSUE ADD VALUE 'RELATED_NAME_MISSING';
```

### 2021-11-04 non dropping particle in cslname
```
ALTER TYPE cslname DROP ATTRIBUTE literal;
ALTER TYPE cslname ADD ATTRIBUTE particle text;

CREATE OR REPLACE FUNCTION text2cslname(text) RETURNS cslname AS
$$
SELECT ROW(null, $1, null)::cslname
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;
```

### 2021-10-15 new issue
```
ALTER TYPE ISSUE ADD VALUE 'INVISIBLE_CHARACTERS';
ALTER TYPE ISSUE ADD VALUE 'HOMOGLYPH_CHARACTERS';

ALTER TYPE DATAFORMAT ADD VALUE 'NEWICK';
ALTER TYPE DATAFORMAT ADD VALUE 'DOT';
```

### 2021-06-14 dataset NG
```
CREATE TYPE agent AS (orcid text, given text, family text,
  rorid text, organisation text, department text, city text, state text, country CHAR(2),
  email text, url text, note text
);

CREATE TYPE cslname AS (given text, family text, literal text);

CREATE OR REPLACE FUNCTION cslname_str(cslname) RETURNS text AS
$$
SELECT $1::text
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE OR REPLACE FUNCTION cslname_str(cslname[]) RETURNS text AS
$$
SELECT array_to_string($1, ' ')
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE OR REPLACE FUNCTION text2cslname(text) RETURNS cslname AS
$$
SELECT ROW(null, null, $1)::cslname
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE CAST (text AS cslname) WITH FUNCTION text2cslname;


CREATE OR REPLACE FUNCTION agent_str(agent) RETURNS text AS
$$
SELECT $1::text
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE OR REPLACE FUNCTION agent_str(agent[]) RETURNS text AS
$$
SELECT array_to_string($1, ' ')
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE OR REPLACE FUNCTION text2agent(text) RETURNS agent AS
$$
SELECT ROW(null, null, $1, null, null, null, null, null, null, null, null, null)::agent
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE CAST (text AS agent) WITH FUNCTION text2agent;

CREATE OR REPLACE FUNCTION p2agent(person) RETURNS agent AS
$$
SELECT ROW($1.orcid, $1.given, $1.family, null, null, null, null, null, null, $1.email, null, null)::agent
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE OR REPLACE FUNCTION o2agent(organisation) RETURNS agent AS
$$
SELECT ROW(null, null, null,  null, $1.name, $1.department, $1.city, $1.state, $1.country, null, null, null)::agent
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE CAST (person AS agent) WITH FUNCTION p2agent;
CREATE CAST (organisation AS agent) WITH FUNCTION o2agent;

--
-- DATASET TABLE
--
ALTER TABLE dataset RENAME COLUMN contact TO contact_old;
ALTER TABLE dataset 
  ADD COLUMN identifier HSTORE,
  ADD COLUMN issn TEXT,
  ADD COLUMN temporal_scope TEXT,
  ADD COLUMN contact agent,
  ADD COLUMN creator agent[],
  ADD COLUMN editor agent[],
  ADD COLUMN publisher agent,
  ADD COLUMN contributor agent[];
  
UPDATE dataset SET contact=contact_old::agent, creator=authors::agent[], editor=editors::agent[], contributor=organisations::agent[];

ALTER TABLE dataset RENAME COLUMN website TO url;
ALTER TABLE dataset RENAME COLUMN released TO issued;
ALTER TABLE dataset ALTER COLUMN issued TYPE TEXT;

ALTER TABLE dataset RENAME COLUMN "group" TO taxonomic_scope;
ALTER TABLE dataset RENAME COLUMN import_attempt TO attempt;
ALTER TABLE dataset DROP COLUMN doc;
ALTER TABLE dataset 
  DROP COLUMN contact_old,
  DROP COLUMN authors,
  DROP COLUMN editors,
  DROP COLUMN organisations,
  DROP COLUMN citation;
ALTER TABLE dataset ALTER COLUMN alias DROP NOT NULL;
ALTER TABLE dataset ADD COLUMN doc tsvector GENERATED ALWAYS AS (
      setweight(to_tsvector('simple2', coalesce(alias,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(title,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(issn, '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(identifier::text, '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(agent_str(creator), '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(version, '')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(description,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(geographic_scope,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(taxonomic_scope,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(temporal_scope,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(agent_str(contact), '')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(agent_str(editor), '')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(agent_str(publisher), '')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(agent_str(contributor), '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(gbif_key::text,'')), 'C')
  ) STORED;

CREATE TABLE dataset_citation (
  dataset_key INTEGER REFERENCES dataset,
  id TEXT,
  type TEXT,
  doi TEXT,
  author cslname[],
  editor cslname[],
  title TEXT,
  container_author cslname[],
  container_title TEXT,
  issued TEXT,
  accessed TEXT,
  collection_editor cslname[],
  collection_title TEXT,
  volume TEXT,
  issue TEXT,
  edition TEXT,
  page TEXT,
  publisher TEXT,
  publisher_place TEXT,
  version TEXT,
  isbn TEXT,
  issn TEXT,
  url TEXT,
  note TEXT
);
CREATE INDEX ON dataset_citation (dataset_key);


--
-- DATASET_ARCHIVE TABLE
--
ALTER TABLE dataset_archive RENAME COLUMN contact TO contact_old;
ALTER TABLE dataset_archive 
  ADD COLUMN identifier HSTORE,
  ADD COLUMN issn TEXT,
  ADD COLUMN temporal_scope TEXT,
  ADD COLUMN contact agent,
  ADD COLUMN creator agent[],
  ADD COLUMN editor agent[],
  ADD COLUMN publisher agent,
  ADD COLUMN contributor agent[];
  
UPDATE dataset_archive SET contact=contact_old::agent, creator=authors::agent[], editor=editors::agent[], contributor=organisations::agent[];

ALTER TABLE dataset_archive RENAME COLUMN website TO url;
ALTER TABLE dataset_archive RENAME COLUMN released TO issued;
ALTER TABLE dataset_archive ALTER COLUMN issued TYPE TEXT;
ALTER TABLE dataset_archive RENAME COLUMN "group" TO taxonomic_scope;
ALTER TABLE dataset_archive RENAME COLUMN import_attempt TO attempt;
ALTER TABLE dataset_archive 
  DROP COLUMN contact_old,
  DROP COLUMN authors,
  DROP COLUMN editors,
  DROP COLUMN organisations,
  DROP COLUMN citation;

ALTER TABLE dataset_archive ALTER COLUMN attempt SET NOT NULL;
ALTER TABLE dataset_archive ADD FOREIGN KEY (key) REFERENCES dataset;
ALTER TABLE dataset_archive DROP CONSTRAINT dataset_archive_key_import_attempt_key;
ALTER TABLE dataset_archive ADD PRIMARY KEY (key, attempt);

CREATE TABLE dataset_archive_citation (LIKE dataset_citation INCLUDING INDEXES);
ALTER TABLE dataset_archive_citation
  ADD COLUMN attempt INTEGER NOT NULL;
CREATE INDEX ON dataset_archive_citation (dataset_key, attempt);


--
-- DATASET_SOURCE TABLE
--
ALTER TABLE project_source DROP CONSTRAINT project_source_key_dataset_key_key;
ALTER TABLE project_source RENAME TO dataset_source;
ALTER TABLE dataset_source RENAME COLUMN contact TO contact_old;
ALTER TABLE dataset_source 
  ADD COLUMN identifier HSTORE,
  ADD COLUMN issn TEXT,
  ADD COLUMN temporal_scope TEXT,
  ADD COLUMN contact agent,
  ADD COLUMN creator agent[],
  ADD COLUMN editor agent[],
  ADD COLUMN publisher agent,
  ADD COLUMN contributor agent[];
  
UPDATE dataset_source SET contact=contact_old::agent, creator=authors::agent[], editor=editors::agent[], contributor=organisations::agent[];

ALTER TABLE dataset_source RENAME COLUMN website TO url;
ALTER TABLE dataset_source RENAME COLUMN released TO issued;
ALTER TABLE dataset_source ALTER COLUMN issued TYPE TEXT;
ALTER TABLE dataset_source RENAME COLUMN "group" TO taxonomic_scope;
ALTER TABLE dataset_source RENAME COLUMN import_attempt TO attempt;
ALTER TABLE dataset_source 
  DROP COLUMN contact_old,
  DROP COLUMN authors,
  DROP COLUMN editors,
  DROP COLUMN organisations,
  DROP COLUMN citation;

ALTER TABLE dataset_source ADD PRIMARY KEY (key, dataset_key);
ALTER TABLE dataset_source ADD FOREIGN KEY (key) REFERENCES dataset;

CREATE TABLE dataset_source_citation (LIKE dataset_citation INCLUDING INDEXES);
ALTER TABLE dataset_source_citation
  ADD COLUMN release_key INTEGER REFERENCES dataset;
CREATE INDEX ON dataset_source_citation (dataset_key, release_key);

--
-- DATASET_PATCH TABLE
--
ALTER TABLE dataset_patch RENAME COLUMN contact TO contact_old;
ALTER TABLE dataset_patch 
  ADD COLUMN identifier HSTORE,
  ADD COLUMN issn TEXT,
  ADD COLUMN temporal_scope TEXT,
  ADD COLUMN contact agent,
  ADD COLUMN creator agent[],
  ADD COLUMN editor agent[],
  ADD COLUMN publisher agent,
  ADD COLUMN contributor agent[];
  
UPDATE dataset_patch SET contact=contact_old::agent, creator=authors::agent[], editor=editors::agent[], contributor=organisations::agent[];

ALTER TABLE dataset_patch RENAME COLUMN website TO url;
ALTER TABLE dataset_patch RENAME COLUMN released TO issued;
ALTER TABLE dataset_patch ALTER COLUMN issued TYPE TEXT;
ALTER TABLE dataset_patch RENAME COLUMN "group" TO taxonomic_scope;
ALTER TABLE dataset_patch 
  DROP COLUMN type,
  DROP COLUMN contact_old,
  DROP COLUMN authors,
  DROP COLUMN editors,
  DROP COLUMN organisations,
  DROP COLUMN citation;

ALTER TABLE dataset_patch ADD COLUMN notes TEXT;


--
-- OTHER
--
ALTER TABLE dataset_export RENAME COLUMN import_attempt TO attempt;
ALTER TABLE sector RENAME COLUMN dataset_import_attempt TO dataset_attempt;


DROP FUNCTION p2agent CASCADE;
DROP FUNCTION o2agent CASCADE; 
DROP TYPE person CASCADE;
DROP TYPE organisation CASCADE;
```

### 2021-05-19 dataset dois
```
ALTER TABLE dataset ADD COLUMN doi TEXT;
ALTER TABLE dataset ADD UNIQUE (doi);
ALTER TABLE dataset_archive ADD COLUMN doi TEXT;
ALTER TABLE project_source ADD COLUMN doi TEXT;
ALTER TABLE dataset_patch ADD COLUMN doi TEXT;
```

### 2021-05-07 truncated exports
```
ALTER TABLE dataset_export ADD COLUMN truncated TEXT[];
```

### 2021-05-05 dataset exports
```
DROP FUNCTION classification_sn;
DROP TYPE simple_name;

CREATE TYPE simple_name AS (id text, rank rank, name text, authorship text);

CREATE OR REPLACE FUNCTION classification_sn(v_dataset_key INTEGER, v_id TEXT, v_inc_self BOOLEAN default false) RETURNS simple_name[] AS $$
	declare seql TEXT;
	declare parents simple_name[];
BEGIN
    seql := 'WITH RECURSIVE x AS ('
        || 'SELECT t.id, t.parent_id, (t.id,n.rank,n.scientific_name,n.authorship)::simple_name AS sn FROM name_usage_' || v_dataset_key || ' t '
        || '  JOIN name_' || v_dataset_key || ' n ON n.id=t.name_id WHERE t.id = $1'
        || ' UNION ALL '
        || 'SELECT t.id, t.parent_id, (t.id,n.rank,n.scientific_name,n.authorship)::simple_name FROM x, name_usage_' || v_dataset_key || ' t '
        || '  JOIN name_' || v_dataset_key || ' n ON n.id=t.name_id WHERE t.id = x.parent_id'
        || ') SELECT array_agg(sn) FROM x';

    IF NOT v_inc_self THEN
        seql := seql || ' WHERE id != $1';
    END IF;

    EXECUTE seql
    INTO parents
    USING v_id;
    RETURN (array_reverse(parents));
END;
$$ LANGUAGE plpgsql;

CREATE TYPE JOBSTATUS AS ENUM (
  'WAITING',
  'BLOCKED',
  'RUNNING',
  'FINISHED',
  'CANCELED',
  'FAILED'
);

CREATE TABLE dataset_export (
  key UUID PRIMARY KEY,
  -- request
  dataset_key INTEGER NOT NULL REFERENCES dataset,
  format DATAFORMAT NOT NULL,
  excel BOOLEAN NOT NULL,
  root SIMPLE_NAME,
  synonyms BOOLEAN NOT NULL,
  min_rank RANK,
  created_by INTEGER NOT NULL REFERENCES "user",
  created TIMESTAMP WITHOUT TIME ZONE NOT NULL,
  modified_by INTEGER,
  modified TIMESTAMP WITHOUT TIME ZONE,
  -- results
  import_attempt INTEGER,
  started TIMESTAMP WITHOUT TIME ZONE,
  finished TIMESTAMP WITHOUT TIME ZONE,
  deleted TIMESTAMP WITHOUT TIME ZONE,
  classification SIMPLE_NAME[],
  status JOBSTATUS NOT NULL,
  error TEXT,
  md5 TEXT,
  size INTEGER,
  synonym_count INTEGER,
  taxon_count INTEGER,
  taxa_by_rank_count HSTORE
);

CREATE INDEX ON dataset_export (created);
CREATE INDEX ON dataset_export (created_by, created);
CREATE INDEX ON dataset_export (dataset_key, import_attempt, format, excel, synonyms, min_rank, status);
```

### 2021-04-20 All CC licenses
```
ALTER TYPE LICENSE ADD VALUE 'CC_BY_SA' AFTER 'CC_BY';
ALTER TYPE LICENSE ADD VALUE 'CC_BY_ND' AFTER 'CC_BY_NC';
ALTER TYPE LICENSE ADD VALUE 'CC_BY_NC_SA' AFTER 'CC_BY_ND';
ALTER TYPE LICENSE ADD VALUE 'CC_BY_NC_ND' AFTER 'CC_BY_NC_SA';
```

### 2021-04-01 add missing nidx index
```
CREATE INDEX ON names_index (canonical_id);
```

### 2021-03-31 fix sector metrics
```
ALTER TABLE sector_import DROP CONSTRAINT sector_import_dataset_key_sector_key_fkey;
```

The COL prod data should be fixed by running the UpdReleaseMetricCmd !!!


### 2021-03-23 ignore decision
```
ALTER TYPE EDITORIALDECISION_MODE ADD VALUE 'IGNORE' AFTER 'UPDATE_RECURSIVE';
```

### 2021-03-16 like escape function
```
CREATE OR REPLACE FUNCTION escape_like(text) RETURNS text AS $$
SELECT replace(replace(replace($1
, '\', '\\')  -- must come 1st
, '%', '\%')
, '_', '\_');
$$
LANGUAGE SQL IMMUTABLE STRICT PARALLEL SAFE;
```


### 2021-03-11 remove match type INSERTED
```
ALTER TYPE RANK ADD VALUE 'SUBTERCLASS' AFTER 'INFRACLASS';

UPDATE name_match SET type = 'EXACT' WHERE type = 'INSERTED';
ALTER TABLE name_match ALTER COLUMN type TYPE text;
DROP TYPE MATCHTYPE;
CREATE TYPE MATCHTYPE AS ENUM (
  'EXACT',
  'VARIANT',
  'CANONICAL',
  'AMBIGUOUS',
  'NONE'
);
ALTER TABLE name_match ALTER COLUMN type TYPE MATCHTYPE USING type::MATCHTYPE;
```

### 2021-03-01 add SELF_REFERENCED_RELATION
```
ALTER TYPE ISSUE ADD VALUE 'SELF_REFERENCED_RELATION' AFTER 'PREVIOUS_LINE_SKIPPED';
```

### 2021-02-01 remove 4 name match issues
```
UPDATE dataset_import SET issues_by_issue_count = delete(issues_by_issue_count, array['NAME_MATCH_INSERTED', 'NAME_MATCH_VARIANT', 'NAME_MATCH_AMBIGUOUS', 'NAME_MATCH_NONE']);
UPDATE sector_import SET issues_by_issue_count = delete(issues_by_issue_count, array['NAME_MATCH_INSERTED', 'NAME_MATCH_VARIANT', 'NAME_MATCH_AMBIGUOUS', 'NAME_MATCH_NONE']);

UPDATE verbatim SET issues = array_remove(array_remove(array_remove(array_remove(issues, 'NAME_MATCH_INSERTED'::ISSUE), 'NAME_MATCH_VARIANT'::ISSUE), 'NAME_MATCH_AMBIGUOUS'::ISSUE), 'NAME_MATCH_NONE'::ISSUE)
 WHERE issues && ARRAY['NAME_MATCH_INSERTED'::ISSUE, 'NAME_MATCH_VARIANT'::ISSUE, 'NAME_MATCH_AMBIGUOUS'::ISSUE, 'NAME_MATCH_NONE'::ISSUE];
DROP INDEX verbatim_issues_idx;
ALTER TABLE verbatim ALTER COLUMN issues DROP DEFAULT;
ALTER TABLE verbatim ALTER COLUMN issues TYPE text[];

UPDATE verbatim_source SET issues = array_remove(array_remove(array_remove(array_remove(issues, 'NAME_MATCH_INSERTED'::ISSUE), 'NAME_MATCH_VARIANT'::ISSUE), 'NAME_MATCH_AMBIGUOUS'::ISSUE), 'NAME_MATCH_NONE'::ISSUE)
 WHERE issues && ARRAY['NAME_MATCH_INSERTED'::ISSUE, 'NAME_MATCH_VARIANT'::ISSUE, 'NAME_MATCH_AMBIGUOUS'::ISSUE, 'NAME_MATCH_NONE'::ISSUE];
DROP INDEX verbatim_source_issues_idx;
ALTER TABLE verbatim_source ALTER COLUMN issues DROP DEFAULT;
ALTER TABLE verbatim_source ALTER COLUMN issues TYPE text[];

DROP TYPE ISSUE;
CREATE TYPE ISSUE AS ENUM (
  'NOT_INTERPRETED',
  'ESCAPED_CHARACTERS',
  'REFERENCE_ID_INVALID',
  'ID_NOT_UNIQUE',
  'URL_INVALID',
  'PARTIAL_DATE',
  'PREVIOUS_LINE_SKIPPED',
  'UNPARSABLE_NAME',
  'PARTIALLY_PARSABLE_NAME',
  'UNPARSABLE_AUTHORSHIP',
  'DOUBTFUL_NAME',
  'INCONSISTENT_AUTHORSHIP',
  'INCONSISTENT_NAME',
  'PARSED_NAME_DIFFERS',
  'UNUSUAL_NAME_CHARACTERS',
  'MULTI_WORD_EPITHET',
  'UPPERCASE_EPITHET',
  'CONTAINS_REFERENCE',
  'NULL_EPITHET',
  'BLACKLISTED_EPITHET',
  'SUBSPECIES_ASSIGNED',
  'LC_MONOMIAL',
  'INDETERMINED',
  'HIGHER_RANK_BINOMIAL',
  'QUESTION_MARKS_REMOVED',
  'REPL_ENCLOSING_QUOTE',
  'MISSING_GENUS',
  'NOMENCLATURAL_STATUS_INVALID',
  'AUTHORSHIP_CONTAINS_NOMENCLATURAL_NOTE',
  'CONFLICTING_NOMENCLATURAL_STATUS',
  'NOMENCLATURAL_CODE_INVALID',
  'BASIONYM_AUTHOR_MISMATCH',
  'BASIONYM_DERIVED',
  'CONFLICTING_BASIONYM_COMBINATION',
  'CHAINED_BASIONYM',
  'NAME_NOT_UNIQUE',
  'POTENTIAL_CHRESONYM',
  'PUBLISHED_BEFORE_GENUS',
  'BASIONYM_ID_INVALID',
  'RANK_INVALID',
  'UNMATCHED_NAME_BRACKETS',
  'TRUNCATED_NAME',
  'DUPLICATE_NAME',
  'NAME_VARIANT',
  'AUTHORSHIP_CONTAINS_TAXONOMIC_NOTE',
  'TYPE_STATUS_INVALID',
  'LAT_LON_INVALID',
  'ALTITUDE_INVALID',
  'COUNTRY_INVALID',
  'TAXON_VARIANT',
  'TAXON_ID_INVALID',
  'NAME_ID_INVALID',
  'PARENT_ID_INVALID',
  'ACCEPTED_ID_INVALID',
  'ACCEPTED_NAME_MISSING',
  'PARENT_SPECIES_MISSING',
  'TAXONOMIC_STATUS_INVALID',
  'PROVISIONAL_STATUS_INVALID',
  'ENVIRONMENT_INVALID',
  'IS_EXTINCT_INVALID',
  'NAME_CONTAINS_EXTINCT_SYMBOL',
  'GEOTIME_INVALID',
  'SCRUTINIZER_DATE_INVALID',
  'CHAINED_SYNONYM',
  'PARENT_CYCLE',
  'SYNONYM_PARENT',
  'CLASSIFICATION_RANK_ORDER_INVALID',
  'CLASSIFICATION_NOT_APPLIED',
  'PARENT_NAME_MISMATCH',
  'DERIVED_TAXONOMIC_STATUS',
  'TAXONOMIC_STATUS_DOUBTFUL',
  'SYNONYM_DATA_MOVED',
  'SYNONYM_DATA_REMOVED',
  'REFTYPE_INVALID',
  'ACCORDING_TO_CONFLICT',
  'VERNACULAR_NAME_INVALID',
  'VERNACULAR_LANGUAGE_INVALID',
  'VERNACULAR_SEX_INVALID',
  'VERNACULAR_COUNTRY_INVALID',
  'VERNACULAR_NAME_TRANSLITERATED',
  'DISTRIBUTION_INVALID',
  'DISTRIBUTION_AREA_INVALID',
  'DISTRIBUTION_STATUS_INVALID',
  'DISTRIBUTION_GAZETEER_INVALID',
  'MEDIA_CREATED_DATE_INVALID',
  'UNPARSABLE_YEAR',
  'UNLIKELY_YEAR',
  'MULTIPLE_PUBLISHED_IN_REFERENCES',
  'UNPARSABLE_REFERENCE',
  'UNPARSABLE_REFERENCE_TYPE',
  'UNMATCHED_REFERENCE_BRACKETS',
  'CITATION_CONTAINER_TITLE_UNPARSED',
  'CITATION_DETAILS_UNPARSED',
  'CITATION_AUTHORS_UNPARSED',
  'CITATION_UNPARSED',
  'UNPARSABLE_TREATMENT',
  'UNPARSABLE_TREAMENT_FORMAT',
  'ESTIMATE_INVALID',
  'ESTIMATE_TYPE_INVALID'
);

ALTER TABLE verbatim ALTER COLUMN issues TYPE ISSUE[] USING issues::ISSUE[];
CREATE INDEX ON verbatim using GIN (issues);

ALTER TABLE verbatim_source ALTER COLUMN issues TYPE ISSUE[] USING issues::ISSUE[];
CREATE INDEX ON verbatim_source using GIN (issues);
```


### 2021-01-13 new types
```
ALTER TYPE ISSUE ADD VALUE 'PARENT_SPECIES_MISSING' AFTER 'ACCEPTED_NAME_MISSING';
ALTER TYPE TYPESTATUS ADD VALUE 'PLESIOTYPE' AFTER 'PLASTOTYPE';
ALTER TYPE TYPESTATUS ADD VALUE 'HOMOEOTYPE' AFTER 'PLESIOTYPE';
```


### 2020-12-13 add missing GIN indices
```
CREATE INDEX ON dataset USING GIN (doc);
CREATE INDEX ON vernacular_name USING GIN (doc);
CREATE INDEX ON reference USING GIN (doc);
CREATE INDEX ON verbatim USING GIN (doc);
```

### 2020-11-12 separate name match table
```
CREATE TABLE verbatim_source (
  id TEXT NOT NULL,
  dataset_key INTEGER NOT NULL,
  source_id TEXT,
  source_dataset_key INTEGER,  
  issues ISSUE[] DEFAULT '{}'
) PARTITION BY LIST (dataset_key);

CREATE INDEX ON verbatim_source USING GIN(issues);
```

and for all PROJECT data partitions `./exec-sql {YOURFILE} --managed true`
```
CREATE TABLE verbatim_source_{KEY} (LIKE verbatim_source INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
ALTER TABLE verbatim_source_{KEY} ADD PRIMARY KEY (id);
ALTER TABLE verbatim_source_{KEY} ADD FOREIGN KEY (id) REFERENCES name_usage_{KEY} ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED;
ALTER TABLE verbatim_source ATTACH PARTITION verbatim_source_{KEY} FOR VALUES IN ( {KEY} );

INSERT INTO verbatim_source_{KEY} (dataset_key, id, source_dataset_key, source_id)
  SELECT distinct {KEY}, u.id, (terms->>'dwc:datasetID')::int, terms->>'col:ID' FROM name_{KEY} n JOIN name_usage_{KEY} u ON n.id=u.name_id JOIN verbatim_{KEY} v ON n.verbatim_key=v.id
  WHERE u.sector_key IS NOT NULL;
```

### 2020-11-12 separate name match table
```
ALTER TABLE name DROP COLUMN name_index_id;
ALTER TABLE name DROP COLUMN name_index_match_type;
TRUNCATE names_index RESTART IDENTITY CASCADE;

CREATE TABLE name_match (
  dataset_key INTEGER NOT NULL,
  sector_key INTEGER,
  type MATCHTYPE,
  index_id INTEGER NOT NULL REFERENCES names_index,
  name_id TEXT NOT NULL,
  PRIMARY KEY (dataset_key, name_id)
);
CREATE INDEX ON name_match (dataset_key, sector_key);
CREATE INDEX ON name_match (dataset_key, index_id);
CREATE INDEX ON name_match (index_id);
```

### 2020-11-03 concept rels and species interactions
```
DROP TYPE AREASTANDARD;
ALTER TYPE ENTITYTYPE RENAME VALUE 'TAXON_RELATION' TO 'TAXON_CONCEPT_RELATION';
ALTER TYPE ENTITYTYPE ADD VALUE 'SPECIES_INTERACTION';

CREATE TYPE SPECIESINTERACTIONTYPE AS ENUM (
  'RELATED_TO',
  'CO_OCCURS_WITH',
  'INTERACTS_WITH',
  'ADJACENT_TO',
  'SYMBIONT_OF',
  'EATS',
  'EATEN_BY',
  'KILLS',
  'KILLED_BY',
  'PREYS_UPON',
  'PREYED_UPON_BY',
  'HOST_OF',
  'HAS_HOST',
  'PARASITE_OF',
  'HAS_PARASITE',
  'PATHOGEN_OF',
  'HAS_PATHOGEN',
  'VECTOR_OF',
  'HAS_VECTOR',
  'ENDOPARASITE_OF',
  'HAS_ENDOPARASITE',
  'ECTOPARASITE_OF',
  'HAS_ECTOPARASITE',
  'HYPERPARASITE_OF',
  'HAS_HYPERPARASITE',
  'KLEPTOPARASITE_OF',
  'HAS_KLEPTOPARASITE',
  'PARASITOID_OF',
  'HAS_PARASITOID',
  'HYPERPARASITOID_OF',
  'HAS_HYPERPARASITOID',
  'VISITS',
  'VISITED_BY',
  'VISITS_FLOWERS_OF',
  'FLOWERS_VISITED_BY',
  'POLLINATES',
  'POLLINATED_BY',
  'LAYS_EGGS_ON',
  'HAS_EGGS_LAYED_ON_BY',
  'EPIPHYTE_OF',
  'HAS_EPIPHYTE',
  'COMMENSALIST_OF',
  'MUTUALIST_OF'
);

CREATE TYPE TAXONCONCEPTRELTYPE AS ENUM (
  'EQUALS',
  'INCLUDES',
  'INCLUDED_IN',
  'OVERLAPS',
  'EXCLUDES'
);

ALTER TABLE dataset_import ADD COLUMN species_interactions_by_type_count HSTORE;
ALTER TABLE dataset_import ADD COLUMN taxon_concept_relations_by_type_count HSTORE;
ALTER TABLE dataset_import DROP COLUMN taxon_relations_by_type_count;

ALTER TABLE sector_import ADD COLUMN species_interactions_by_type_count HSTORE;
ALTER TABLE sector_import ADD COLUMN taxon_concept_relations_by_type_count HSTORE;
ALTER TABLE sector_import DROP COLUMN taxon_relations_by_type_count;

CREATE INDEX ON estimate (dataset_key, target_id);
CREATE INDEX ON estimate (dataset_key, reference_id);

ALTER TABLE name_rel RENAME COLUMN published_in_id TO reference_id;
CREATE INDEX ON name_rel (reference_id);

CREATE TABLE taxon_concept_rel (
  id INTEGER NOT NULL,
  dataset_key INTEGER NOT NULL,
  sector_key INTEGER,
  verbatim_key INTEGER,
  type TAXONCONCEPTRELTYPE NOT NULL,
  created_by INTEGER NOT NULL,
  modified_by INTEGER NOT NULL,
  created TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  modified TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  taxon_id TEXT NOT NULL,
  related_taxon_id TEXT NOT NULL,
  reference_id TEXT,
  remarks TEXT
) PARTITION BY LIST (dataset_key);

CREATE INDEX ON taxon_concept_rel (taxon_id, type);
CREATE INDEX ON taxon_concept_rel (sector_key);
CREATE INDEX ON taxon_concept_rel (verbatim_key);
CREATE INDEX ON taxon_concept_rel (reference_id);

CREATE TABLE species_interaction (
  id INTEGER NOT NULL,
  dataset_key INTEGER NOT NULL,
  sector_key INTEGER,
  verbatim_key INTEGER,
  type SPECIESINTERACTIONTYPE NOT NULL,
  created_by INTEGER NOT NULL,
  modified_by INTEGER NOT NULL,
  created TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  modified TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  taxon_id TEXT NOT NULL,
  related_taxon_id TEXT,
  related_taxon_scientific_name TEXT,
  reference_id TEXT,
  remarks TEXT
) PARTITION BY LIST (dataset_key);

CREATE INDEX ON species_interaction (taxon_id, type);
CREATE INDEX ON species_interaction (sector_key);
CREATE INDEX ON species_interaction (verbatim_key);
CREATE INDEX ON species_interaction (reference_id);

CREATE INDEX ON vernacular_name (reference_id);
CREATE INDEX ON distribution (reference_id);
CREATE INDEX ON media (reference_id);
```

and for all data partitions
```
DROP TABLE taxon_rel_{KEY};
CREATE TABLE taxon_concept_rel_{KEY} (LIKE taxon_concept_rel INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
CREATE TABLE species_interaction_{KEY} (LIKE species_interaction INCLUDING DEFAULTS INCLUDING CONSTRAINTS INCLUDING GENERATED);
``` 

And then once:
```
DROP TABLE taxon_rel;
DROP TYPE TAXRELTYPE;
```

### 2020-10-29 new gazetteer 
```
ALTER TYPE GAZETTEER ADD VALUE 'MRGID' AFTER 'IHO';
ALTER TYPE ENTITYTYPE ADD VALUE 'ESTIMATE';
ALTER TYPE ISSUE ADD VALUE 'ESTIMATE_INVALID';
ALTER TYPE ISSUE ADD VALUE 'ESTIMATE_TYPE_INVALID';
```

### 2020-10-29 estimate imports
```
ALTER TABLE dataset_import ADD COLUMN estimate_count INTEGER;
ALTER TABLE sector_import ADD COLUMN estimate_count INTEGER;
ALTER TABLE estimate ADD COLUMN verbatim_key INTEGER;
ALTER TABLE estimate ALTER COLUMN target_name DROP NOT NULL;
``` 

We also need estimate id sequences on all tables, not just for managed datasets.
Run the following with the `execSql --sqlfile add-estimate-seq.sql` command using this template:

```
CREATE SEQUENCE IF NOT EXISTS estimate_{KEY}_id_seq START 1;
```

### 2020-10-28 new type status 
```
ALTER TYPE TYPESTATUS ADD VALUE 'ISOPARATYPE' AFTER 'ISONEOTYPE';
```

### 2020-10-26 project sources not requiring import attempt 
```
ALTER TABLE project_source ALTER COLUMN import_attempt DROP NOT NULL;
```

### 2020-10-21 organisations class 
https://github.com/CatalogueOfLife/backend/issues/882
```
CREATE TYPE organisation AS (name text, department text, city text, state text, country CHAR(2));

CREATE OR REPLACE FUNCTION organisation_str(organisation[]) RETURNS text AS
$$
SELECT array_to_string($1, ' ')
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE OR REPLACE FUNCTION text2person(text) RETURNS person AS
$$
SELECT ROW(null, $1, null, null)::person
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE OR REPLACE FUNCTION text2organisation(text) RETURNS organisation AS
$$
SELECT ROW($1, null, null, null, null)::organisation
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE CAST (text AS person) WITH FUNCTION text2person;
CREATE CAST (text AS organisation) WITH FUNCTION text2organisation;

-- DATASET TABLE
ALTER TABLE dataset DROP COLUMN doc;
ALTER TABLE dataset ALTER COLUMN organisations SET DEFAULT NULL;
ALTER TABLE dataset ALTER COLUMN organisations TYPE organisation[] USING organisations::organisation[];
ALTER TABLE dataset ADD COLUMN doc tsvector GENERATED ALWAYS AS (
      setweight(to_tsvector('simple2', coalesce(alias,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(title,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(organisation_str(organisations), '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(description,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(person_str(contact), '')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(person_str(authors), '')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(person_str(editors), '')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(gbif_key::text,'')), 'C')
  ) STORED;

-- others
ALTER TABLE dataset_archive ALTER COLUMN organisations TYPE organisation[] USING organisations::organisation[];
ALTER TABLE dataset_patch ALTER COLUMN organisations TYPE organisation[] USING organisations::organisation[];
ALTER TABLE project_source ALTER COLUMN organisations TYPE organisation[] USING organisations::organisation[];
```

### 2020-10-15 bare names and sectors for all
https://github.com/CatalogueOfLife/checklistbank/issues/749
```
ALTER TYPE TAXONOMICSTATUS ADD VALUE 'BARE_NAME' AFTER 'MISAPPLIED';

-- missing reference_id and name_id indices caused (cascading) deletions from references, usages or name to be really slow
-- also need to delete orphaned refs 
CREATE INDEX ON distribution (reference_id);
CREATE INDEX ON media (reference_id);
CREATE INDEX ON taxon_rel (reference_id);
--CREATE INDEX ON type_material (reference_id);
CREATE INDEX ON vernacular_name (reference_id);
--CREATE INDEX ON name_usage (according_to_id);
--CREATE INDEX ON name (published_in_id);
CREATE INDEX ON name_rel (published_in_id);
CREATE INDEX ON name_rel (name_id);
CREATE INDEX ON name_rel (related_name_id);
CREATE INDEX ON taxon_rel (taxon_id);
CREATE INDEX ON taxon_rel (related_taxon_id);

-- add sector_key to all entities
-- https://github.com/CatalogueOfLife/backend/issues/335
ALTER TABLE name_rel ADD COLUMN sector_key INTEGER;
CREATE INDEX ON name_rel (sector_key);

CREATE INDEX ON type_material (sector_key);

ALTER TABLE taxon_rel ADD COLUMN sector_key INTEGER;
CREATE INDEX ON taxon_rel (sector_key);

ALTER TABLE vernacular_name ADD COLUMN sector_key INTEGER;
CREATE INDEX ON vernacular_name (sector_key);

ALTER TABLE distribution ADD COLUMN sector_key INTEGER;
CREATE INDEX ON distribution (sector_key);

ALTER TABLE treatment ADD COLUMN sector_key INTEGER;
CREATE INDEX ON treatment (sector_key);
CREATE INDEX ON treatment (verbatim_key);

ALTER TABLE media ADD COLUMN sector_key INTEGER;
CREATE INDEX ON media (sector_key); 
```

### 2020-10-15 partition indices
per dataset via `execSql --sqlfile indices.sql`:
```
DROP INDEX IF EXISTS taxon_rel_{KEY}_taxon_id_type_idx;
DROP INDEX IF EXISTS taxon_rel_{KEY}_verbatim_key_idx;
DROP INDEX IF EXISTS distribution_{KEY}_taxon_id_idx;
DROP INDEX IF EXISTS distribution_{KEY}_verbatim_key_idx;
DROP INDEX IF EXISTS media_{KEY}_taxon_id_idx;
DROP INDEX IF EXISTS media_{KEY}_verbatim_key_idx;
DROP INDEX IF EXISTS vernacular_name_{KEY}_lower_idx;
DROP INDEX IF EXISTS vernacular_name_{KEY}_taxon_id_idx;
DROP INDEX IF EXISTS vernacular_name_{KEY}_verbatim_key_idx;
DROP INDEX IF EXISTS name_usage_{KEY}_name_id_idx;
DROP INDEX IF EXISTS name_usage_{KEY}_parent_id_idx;
DROP INDEX IF EXISTS name_usage_{KEY}_sector_key_idx;
DROP INDEX IF EXISTS name_usage_{KEY}_verbatim_key_idx;
DROP INDEX IF EXISTS name_rel_{KEY}_name_id_type_idx;
DROP INDEX IF EXISTS name_rel_{KEY}_verbatim_key_idx;
DROP INDEX IF EXISTS type_material_{KEY}_name_id_idx;
DROP INDEX IF EXISTS type_material_{KEY}_reference_id_idx;
DROP INDEX IF EXISTS type_material_{KEY}_verbatim_key_idx;
DROP INDEX IF EXISTS name_{KEY}_homotypic_name_id_idx;
DROP INDEX IF EXISTS name_{KEY}_lower_idx;
DROP INDEX IF EXISTS name_{KEY}_published_in_id_idx;
DROP INDEX IF EXISTS name_{KEY}_scientific_name_normalized_idx;
DROP INDEX IF EXISTS name_{KEY}_sector_key_idx;
DROP INDEX IF EXISTS name_{KEY}_verbatim_key_idx;
DROP INDEX IF EXISTS name_{KEY}_name_index_id_idx;
DROP INDEX IF EXISTS reference_{KEY}_sector_key_idx;
DROP INDEX IF EXISTS reference_{KEY}_verbatim_key_idx;
DROP INDEX IF EXISTS verbatim_{KEY}_issues_idx;
DROP INDEX IF EXISTS verbatim_{KEY}_terms_idx;
DROP INDEX IF EXISTS verbatim_{KEY}_type_idx;
```

then once:
```
CREATE INDEX ON verbatim USING GIN(issues);
CREATE INDEX ON verbatim (type);
CREATE INDEX ON verbatim USING GIN (terms jsonb_path_ops);
CREATE INDEX ON reference (verbatim_key);
CREATE INDEX ON reference (sector_key);
CREATE INDEX ON name (sector_key);
CREATE INDEX ON name (verbatim_key);
CREATE INDEX ON name (homotypic_name_id);
CREATE INDEX ON name (name_index_id);
CREATE INDEX ON name (published_in_id);
CREATE INDEX ON name (lower(scientific_name));
CREATE INDEX ON name (scientific_name_normalized);
CREATE INDEX ON name_rel (name_id, type);
CREATE INDEX ON name_rel (verbatim_key);
CREATE INDEX ON type_material (name_id);
CREATE INDEX ON type_material (reference_id);
CREATE INDEX ON type_material (verbatim_key);
CREATE INDEX ON name_usage (name_id);
CREATE INDEX ON name_usage (parent_id);
CREATE INDEX ON name_usage (verbatim_key);
CREATE INDEX ON name_usage (sector_key);
CREATE INDEX ON name_usage (according_to_id);
CREATE INDEX ON taxon_rel (taxon_id, type);
CREATE INDEX ON taxon_rel (verbatim_key);
CREATE INDEX ON distribution (taxon_id);
CREATE INDEX ON distribution (verbatim_key);
CREATE INDEX ON media (taxon_id);
CREATE INDEX ON media (verbatim_key);
CREATE INDEX ON vernacular_name (taxon_id);
CREATE INDEX ON vernacular_name (verbatim_key);
```

### 2020-10-13 generated doc cols
```
-- immutable person casts to text function to be used in indexes
CREATE OR REPLACE FUNCTION person_str(person) RETURNS text AS
$$
SELECT $1::text
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE OR REPLACE FUNCTION person_str(person[]) RETURNS text AS
$$
SELECT array_to_string($1, ' ')
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

CREATE OR REPLACE FUNCTION array_str(text[]) RETURNS text AS
$$
SELECT array_to_string($1, ' ')
$$  LANGUAGE sql IMMUTABLE PARALLEL SAFE;

DROP TRIGGER dataset_trigger ON dataset;
DROP FUNCTION dataset_doc_update;
ALTER TABLE  DROP COLUMN doc;
ALTER TABLE dataset ADD COLUMN doc tsvector GENERATED ALWAYS AS (
  setweight(to_tsvector('simple2', coalesce(alias,'')), 'A') ||
  setweight(to_tsvector('simple2', coalesce(title,'')), 'A') ||
  setweight(to_tsvector('simple2', coalesce(array_str(organisations), '')), 'B') ||
  setweight(to_tsvector('simple2', coalesce(description,'')), 'C') ||
  setweight(to_tsvector('simple2', coalesce(person_str(contact), '')), 'C') ||
  setweight(to_tsvector('simple2', coalesce(person_str(authors), '')), 'C') ||
  setweight(to_tsvector('simple2', coalesce(person_str(editors), '')), 'C') ||
  setweight(to_tsvector('simple2', coalesce(gbif_key::text,'')), 'C')
) STORED;
CREATE INDEX ON dataset USING gin(doc);

DROP FUNCTION verbatim_doc_update CASCADE;
ALTER TABLE verbatim DROP COLUMN doc;
ALTER TABLE verbatim ADD COLUMN doc tsvector GENERATED ALWAYS AS (jsonb_to_tsvector('simple2', coalesce(terms,'{}'::jsonb), '["string", "numeric"]')) STORED;
CREATE INDEX ON verbatim USING gin(doc);

DROP FUNCTION reference_doc_update CASCADE;
ALTER TABLE reference DROP COLUMN doc;
ALTER TABLE reference ADD COLUMN doc tsvector GENERATED ALWAYS AS (
    jsonb_to_tsvector('simple2', coalesce(csl,'{}'::jsonb), '["string", "numeric"]') ||
          to_tsvector('simple2', coalesce(citation,'')) ||
          to_tsvector('simple2', coalesce(year::text,''))
) STORED;
CREATE INDEX ON reference USING gin(doc);
```

### 2020-10-13 vernacular search
```
ALTER TABLE vernacular_name ADD COLUMN doc tsvector GENERATED ALWAYS AS (to_tsvector('simple2', coalesce(name, '') || ' ' || coalesce(latin, ''))) STORED;
```

### 2020-10-09 person custom type
```
CREATE TYPE person AS (given text, family text, email text, orcid text);

CREATE OR REPLACE FUNCTION dataset_doc_update() RETURNS trigger AS $$
BEGIN
    NEW.doc :=
      setweight(to_tsvector('simple2', coalesce(NEW.alias,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(NEW.title,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(array_to_string(NEW.organisations, '|'), '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(NEW.description,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(NEW.gbif_key::text,'')), 'C');
    RETURN NEW;
END
$$
LANGUAGE plpgsql;

--
-- DATASET TABLE
--
ALTER TABLE dataset ADD COLUMN contact2 person;
UPDATE dataset SET contact2=ROW(contact->>'givenName', contact->>'familyName', contact->>'email', contact->>'orcid')::person WHERE contact IS NOT NULL;
ALTER TABLE dataset DROP COLUMN contact;
ALTER TABLE dataset RENAME COLUMN contact2 TO contact;

ALTER TABLE dataset ADD COLUMN authors2 person[];
CREATE TABLE people AS (
  SELECT key, array_agg(ROW(a->>'givenName', a->>'familyName', a->>'email', a->>'orcid')::person) AS ps FROM (
    SELECT key, jsonb_array_elements(authors) AS a  
    FROM dataset WHERE authors IS NOT NULL
  ) AS a GROUP BY key
);
UPDATE dataset d SET authors2=p.ps FROM people p WHERE p.key=d.key;
ALTER TABLE dataset DROP COLUMN authors;
ALTER TABLE dataset RENAME COLUMN authors2 TO authors;
DROP TABLE people;

ALTER TABLE dataset ADD COLUMN editors2 person[];
CREATE TABLE people AS (
  SELECT key, array_agg(ROW(a->>'givenName', a->>'familyName', a->>'email', a->>'orcid')::person) AS ps FROM (
    SELECT key, jsonb_array_elements(editors) AS a  
    FROM dataset WHERE editors IS NOT NULL
  ) AS a GROUP BY key
);
UPDATE dataset d SET editors2=p.ps FROM people p WHERE p.key=d.key;
ALTER TABLE dataset DROP COLUMN editors;
ALTER TABLE dataset RENAME COLUMN editors2 TO editors;
DROP TABLE people;


--
-- DATASET_ARCHIVE TABLE
--
ALTER TABLE dataset_archive ADD COLUMN contact2 person;
UPDATE dataset_archive SET contact2=ROW(contact->>'givenName', contact->>'familyName', contact->>'email', contact->>'orcid')::person WHERE contact IS NOT NULL;
ALTER TABLE dataset_archive DROP COLUMN contact;
ALTER TABLE dataset_archive RENAME COLUMN contact2 TO contact;

ALTER TABLE dataset_archive ADD COLUMN authors2 person[];
CREATE TABLE people AS (
  SELECT key, array_agg(ROW(a->>'givenName', a->>'familyName', a->>'email', a->>'orcid')::person) AS ps FROM (
    SELECT key, jsonb_array_elements(authors) AS a  
    FROM dataset_archive WHERE authors IS NOT NULL
  ) AS a GROUP BY key
);
UPDATE dataset_archive d SET authors2=p.ps FROM people p WHERE p.key=d.key;
ALTER TABLE dataset_archive DROP COLUMN authors;
ALTER TABLE dataset_archive RENAME COLUMN authors2 TO authors;
DROP TABLE people;

ALTER TABLE dataset_archive ADD COLUMN editors2 person[];
CREATE TABLE people AS (
  SELECT key, array_agg(ROW(a->>'givenName', a->>'familyName', a->>'email', a->>'orcid')::person) AS ps FROM (
    SELECT key, jsonb_array_elements(editors) AS a  
    FROM dataset_archive WHERE editors IS NOT NULL
  ) AS a GROUP BY key
);
UPDATE dataset_archive d SET editors2=p.ps FROM people p WHERE p.key=d.key;
ALTER TABLE dataset_archive DROP COLUMN editors;
ALTER TABLE dataset_archive RENAME COLUMN editors2 TO editors;
DROP TABLE people;

--
-- PROJECT_SOURCE TABLE
--
ALTER TABLE project_source ADD COLUMN contact2 person;
UPDATE project_source SET contact2=ROW(contact->>'givenName', contact->>'familyName', contact->>'email', contact->>'orcid')::person WHERE contact IS NOT NULL;
ALTER TABLE project_source DROP COLUMN contact;
ALTER TABLE project_source RENAME COLUMN contact2 TO contact;

ALTER TABLE project_source ADD COLUMN authors2 person[];
CREATE TABLE people AS (
  SELECT key, array_agg(ROW(a->>'givenName', a->>'familyName', a->>'email', a->>'orcid')::person) AS ps FROM (
    SELECT key, jsonb_array_elements(authors) AS a  
    FROM project_source WHERE authors IS NOT NULL
  ) AS a GROUP BY key
);
UPDATE project_source d SET authors2=p.ps FROM people p WHERE p.key=d.key;
ALTER TABLE project_source DROP COLUMN authors;
ALTER TABLE project_source RENAME COLUMN authors2 TO authors;
DROP TABLE people;

ALTER TABLE project_source ADD COLUMN editors2 person[];
CREATE TABLE people AS (
  SELECT key, array_agg(ROW(a->>'givenName', a->>'familyName', a->>'email', a->>'orcid')::person) AS ps FROM (
    SELECT key, jsonb_array_elements(editors) AS a  
    FROM project_source WHERE editors IS NOT NULL
  ) AS a GROUP BY key
);
UPDATE project_source d SET editors2=p.ps FROM people p WHERE p.key=d.key;
ALTER TABLE project_source DROP COLUMN editors;
ALTER TABLE project_source RENAME COLUMN editors2 TO editors;
DROP TABLE people;


--
-- DATASET_PATCH TABLE
--
ALTER TABLE dataset_patch ADD COLUMN contact2 person;
UPDATE dataset_patch SET contact2=ROW(contact->>'givenName', contact->>'familyName', contact->>'email', contact->>'orcid')::person WHERE contact IS NOT NULL;
ALTER TABLE dataset_patch DROP COLUMN contact;
ALTER TABLE dataset_patch RENAME COLUMN contact2 TO contact;

ALTER TABLE dataset_patch ADD COLUMN authors2 person[];
CREATE TABLE people AS (
  SELECT key, array_agg(ROW(a->>'givenName', a->>'familyName', a->>'email', a->>'orcid')::person) AS ps FROM (
    SELECT key, jsonb_array_elements(authors) AS a  
    FROM dataset_patch WHERE authors IS NOT NULL
  ) AS a GROUP BY key
);
UPDATE dataset_patch d SET authors2=p.ps FROM people p WHERE p.key=d.key;
ALTER TABLE dataset_patch DROP COLUMN authors;
ALTER TABLE dataset_patch RENAME COLUMN authors2 TO authors;
DROP TABLE people;

ALTER TABLE dataset_patch ADD COLUMN editors2 person[];
CREATE TABLE people AS (
  SELECT key, array_agg(ROW(a->>'givenName', a->>'familyName', a->>'email', a->>'orcid')::person) AS ps FROM (
    SELECT key, jsonb_array_elements(editors) AS a  
    FROM dataset_patch WHERE editors IS NOT NULL
  ) AS a GROUP BY key
);
UPDATE dataset_patch d SET editors2=p.ps FROM people p WHERE p.key=d.key;
ALTER TABLE dataset_patch DROP COLUMN editors;
ALTER TABLE dataset_patch RENAME COLUMN editors2 TO editors;
DROP TABLE people;


CREATE OR REPLACE FUNCTION dataset_doc_update() RETURNS trigger AS $$
BEGIN
    NEW.doc :=
      setweight(to_tsvector('simple2', coalesce(NEW.alias,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(NEW.title,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(array_to_string(NEW.organisations, '|'), '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(NEW.description,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(((NEW.contact).family)::text,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(((NEW.authors[1]).family)::text,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(((NEW.editors[1]).family)::text,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(NEW.gbif_key::text,'')), 'C');
    RETURN NEW;
END
$$
LANGUAGE plpgsql;
```

### 2020-10-07 author & editor
```
ALTER TABLE dataset RENAME COLUMN editors TO access_control;
ALTER TABLE dataset ADD COLUMN authors JSONB;
ALTER TABLE dataset ADD COLUMN editors JSONB;
UPDATE dataset set authors = authors_and_editors WHERE authors_and_editors IS NOT NULL;
ALTER TABLE dataset DROP COLUMN authors_and_editors;

ALTER TABLE dataset_archive ADD COLUMN authors JSONB;
ALTER TABLE dataset_archive ADD COLUMN editors JSONB;
UPDATE dataset_archive set authors = authors_and_editors WHERE authors_and_editors IS NOT NULL;
ALTER TABLE dataset_archive DROP COLUMN authors_and_editors;

ALTER TABLE project_source ADD COLUMN authors JSONB;
ALTER TABLE project_source ADD COLUMN editors JSONB;
UPDATE project_source set authors = authors_and_editors WHERE authors_and_editors IS NOT NULL;
ALTER TABLE project_source DROP COLUMN authors_and_editors;

ALTER TABLE dataset_patch ADD COLUMN authors JSONB;
ALTER TABLE dataset_patch ADD COLUMN editors JSONB;
UPDATE dataset_patch set authors = authors_and_editors WHERE authors_and_editors IS NOT NULL;
ALTER TABLE dataset_patch DROP COLUMN authors_and_editors;

ALTER TABLE dataset_patch ADD COLUMN contact2 JSONB;
UPDATE dataset_patch SET contact2 = json_build_object('familyName',contact) WHERE contact IS NOT NULL;
ALTER TABLE dataset_patch DROP COLUMN contact;
ALTER TABLE dataset_patch RENAME COLUMN contact2 TO contact;


CREATE OR REPLACE FUNCTION dataset_doc_update() RETURNS trigger AS $$
BEGIN
    NEW.doc :=
      setweight(to_tsvector('simple2', coalesce(NEW.alias,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(NEW.title,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(array_to_string(NEW.organisations, '|'), '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(NEW.description,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce((NEW.contact->'familyName')::text,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce((NEW.authors->0->'familyName')::text,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce((NEW.editors->0->'familyName')::text,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(NEW.gbif_key::text,'')), 'C');
    RETURN NEW;
END
$$
LANGUAGE plpgsql;
```

### 2020-09-27 require single names index match sine code
```
ALTER TABLE names_index DROP COLUMN code;
ALTER TABLE names_index DROP COLUMN type;
ALTER TABLE names_index DROP COLUMN notho;
ALTER TABLE names_index DROP COLUMN candidatus;

ALTER TABLE name DROP COLUMN name_index_ids; 
ALTER TABLE name ADD COLUMN name_index_id INTEGER;

ALTER TYPE MATCHTYPE ADD VALUE 'CANONICAL' before 'INSERTED';
```

### 2020-09-25 names index canonical
```
ALTER TYPE IMPORTSTATE ADD VALUE 'ARCHIVING' before 'EXPORTING';
TRUNCATE names_index;
ALTER TABLE names_index ADD COLUMN canonical_id INTEGER NOT NULL REFERENCES names_index;
```

Run the following to update all foreign keys to on update cascade 
with the `execSql --sqlfile upd-cascade.sql` command using the following sql template:

```
ALTER TABLE name_{KEY} DROP CONSTRAINT IF EXISTS name_{KEY}_publishedin_id_fk;
ALTER TABLE name_{KEY} ADD CONSTRAINT name_{KEY}_publishedin_id_fk FOREIGN KEY (published_in_id) REFERENCES reference_{KEY} (id) ON UPDATE CASCADE;

ALTER TABLE name_rel_{KEY} DROP CONSTRAINT IF EXISTS name_rel_{KEY}_name_id_fk;
ALTER TABLE name_rel_{KEY} ADD CONSTRAINT name_rel_{KEY}_name_id_fk FOREIGN KEY (name_id) REFERENCES name_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;
ALTER TABLE name_rel_{KEY} DROP CONSTRAINT IF EXISTS name_rel_{KEY}_related_name_id_fk;
ALTER TABLE name_rel_{KEY} ADD CONSTRAINT name_rel_{KEY}_related_name_id_fk FOREIGN KEY (related_name_id) REFERENCES name_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;
ALTER TABLE name_rel_{KEY} DROP CONSTRAINT IF EXISTS name_rel_{KEY}_published_in_id_fk;
ALTER TABLE name_rel_{KEY} ADD CONSTRAINT name_rel_{KEY}_published_in_id_fk FOREIGN KEY (published_in_id) REFERENCES reference_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;

ALTER TABLE type_material_{KEY} DROP CONSTRAINT IF EXISTS type_material_{KEY}_name_id_fk;
ALTER TABLE type_material_{KEY} ADD CONSTRAINT type_material_{KEY}_name_id_fk FOREIGN KEY (name_id) REFERENCES name_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;
ALTER TABLE type_material_{KEY} DROP CONSTRAINT IF EXISTS type_material_{KEY}_reference_id_fk;
ALTER TABLE type_material_{KEY} ADD CONSTRAINT type_material_{KEY}_reference_id_fk FOREIGN KEY (reference_id) REFERENCES reference_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;

ALTER TABLE name_usage_{KEY} DROP CONSTRAINT IF EXISTS name_usage_{KEY}_name_id_fk;
ALTER TABLE name_usage_{KEY} ADD CONSTRAINT name_usage_{KEY}_name_id_fk FOREIGN KEY (name_id) REFERENCES name_{KEY} (id) ON UPDATE CASCADE;
ALTER TABLE name_usage_{KEY} DROP CONSTRAINT IF EXISTS name_usage_{KEY}_parent_id_fk;
ALTER TABLE name_usage_{KEY} ADD CONSTRAINT name_usage_{KEY}_parent_id_fk FOREIGN KEY (parent_id) REFERENCES name_usage_{KEY} (id) ON UPDATE CASCADE DEFERRABLE INITIALLY DEFERRED;

ALTER TABLE taxon_rel_{KEY} DROP CONSTRAINT IF EXISTS taxon_rel_{KEY}_taxon_id_fk;
ALTER TABLE taxon_rel_{KEY} ADD CONSTRAINT taxon_rel_{KEY}_taxon_id_fk FOREIGN KEY (taxon_id) REFERENCES name_usage_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;
ALTER TABLE taxon_rel_{KEY} DROP CONSTRAINT IF EXISTS taxon_rel_{KEY}_related_taxon_id_fk;
ALTER TABLE taxon_rel_{KEY} ADD CONSTRAINT taxon_rel_{KEY}_related_taxon_id_fk FOREIGN KEY (related_taxon_id) REFERENCES name_usage_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;
ALTER TABLE taxon_rel_{KEY} DROP CONSTRAINT IF EXISTS taxon_rel_{KEY}_reference_id_fk;
ALTER TABLE taxon_rel_{KEY} ADD CONSTRAINT taxon_rel_{KEY}_reference_id_fk FOREIGN KEY (reference_id) REFERENCES reference_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;

ALTER TABLE treatment_{KEY} DROP CONSTRAINT IF EXISTS treatment_{KEY}_id_fk;
ALTER TABLE treatment_{KEY} ADD CONSTRAINT treatment_{KEY}_id_fk FOREIGN KEY (id) REFERENCES name_usage_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;

ALTER TABLE distribution_{KEY} DROP CONSTRAINT IF EXISTS distribution_{KEY}_taxon_id_fk;
ALTER TABLE distribution_{KEY} ADD CONSTRAINT distribution_{KEY}_taxon_id_fk FOREIGN KEY (taxon_id) REFERENCES name_usage_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;
ALTER TABLE distribution_{KEY} DROP CONSTRAINT IF EXISTS distribution_{KEY}_reference_id_fk;
ALTER TABLE distribution_{KEY} ADD CONSTRAINT distribution_{KEY}_reference_id_fk FOREIGN KEY (reference_id) REFERENCES reference_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;

ALTER TABLE media_{KEY} DROP CONSTRAINT IF EXISTS media_{KEY}_taxon_id_fk;
ALTER TABLE media_{KEY} ADD CONSTRAINT media_{KEY}_taxon_id_fk FOREIGN KEY (taxon_id) REFERENCES name_usage_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;
ALTER TABLE media_{KEY} DROP CONSTRAINT IF EXISTS media_{KEY}_reference_id_fk;
ALTER TABLE media_{KEY} ADD CONSTRAINT media_{KEY}_reference_id_fk FOREIGN KEY (reference_id) REFERENCES reference_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;

ALTER TABLE vernacular_name_{KEY} DROP CONSTRAINT IF EXISTS vernacular_name_{KEY}_taxon_id_fk;
ALTER TABLE vernacular_name_{KEY} ADD CONSTRAINT vernacular_name_{KEY}_taxon_id_fk FOREIGN KEY (taxon_id) REFERENCES name_usage_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;
ALTER TABLE vernacular_name_{KEY} DROP CONSTRAINT IF EXISTS vernacular_name_{KEY}_reference_id_fk;
ALTER TABLE vernacular_name_{KEY} ADD CONSTRAINT vernacular_name_{KEY}_reference_id_fk FOREIGN KEY (reference_id) REFERENCES reference_{KEY} (id) ON DELETE CASCADE ON UPDATE CASCADE;
``` 

### 2020-09-18 dataset person
```
--
-- dataset
--

CREATE OR REPLACE FUNCTION dataset_doc_update() RETURNS trigger AS $$
BEGIN
    NEW.doc :=
      setweight(to_tsvector('simple2', coalesce(NEW.alias,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(NEW.title,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(array_to_string(NEW.organisations, '|'), '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(NEW.description,'')), 'C') ||
      --setweight(to_tsvector('simple2', coalesce((NEW.contact->'familyName')::text,'')), 'C') ||
      --setweight(to_tsvector('simple2', coalesce((NEW.authors_and_editors->0->'familyName')::text,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(NEW.gbif_key::text,'')), 'C');
    RETURN NEW;
END
$$
LANGUAGE plpgsql;


ALTER TABLE dataset ADD contact2 JSONB;
UPDATE dataset SET contact2 = json_build_object('familyName',contact) WHERE contact IS NOT NULL;
ALTER TABLE dataset DROP COLUMN contact;
ALTER TABLE dataset RENAME COLUMN contact2 TO contact;

ALTER TABLE dataset ADD authors2 JSONB;
CREATE TABLE dataset_authors AS (
    SELECT key, unnest(authors_and_editors) AS "author"  
    FROM dataset WHERE authors_and_editors IS NOT NULL AND array_length(authors_and_editors,1)>0
); 
CREATE TABLE dataset_authors2 AS (
 SELECT key, array_to_json(array_agg(json_build_object('familyName',author)))::jsonb as authors from dataset_authors
 GROUP BY key
); 
UPDATE dataset d SET authors2=a.authors FROM dataset_authors2 a WHERE a.key=d.key;
ALTER TABLE dataset DROP COLUMN authors_and_editors;
ALTER TABLE dataset RENAME COLUMN authors2 TO authors_and_editors;
DROP TABLE dataset_authors;
DROP TABLE dataset_authors2;

CREATE OR REPLACE FUNCTION dataset_doc_update() RETURNS trigger AS $$
BEGIN
    NEW.doc :=
      setweight(to_tsvector('simple2', coalesce(NEW.alias,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(NEW.title,'')), 'A') ||
      setweight(to_tsvector('simple2', coalesce(array_to_string(NEW.organisations, '|'), '')), 'B') ||
      setweight(to_tsvector('simple2', coalesce(NEW.description,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce((NEW.contact->'familyName')::text,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce((NEW.authors_and_editors->0->'familyName')::text,'')), 'C') ||
      setweight(to_tsvector('simple2', coalesce(NEW.gbif_key::text,'')), 'C');
    RETURN NEW;
END
$$
LANGUAGE plpgsql;


--
-- dataset_archive
--

ALTER TABLE dataset_archive ADD contact2 JSONB;
UPDATE dataset_archive SET contact2 = json_build_object('familyName',contact) WHERE contact IS NOT NULL;
ALTER TABLE dataset_archive DROP COLUMN contact;
ALTER TABLE dataset_archive RENAME COLUMN contact2 TO contact;

ALTER TABLE dataset_archive ADD authors2 JSONB;
CREATE TABLE dataset_authors AS (
    SELECT key, unnest(authors_and_editors) AS "author"  
    FROM dataset_archive WHERE authors_and_editors IS NOT NULL AND array_length(authors_and_editors,1)>0
); 
CREATE TABLE dataset_authors2 AS (
 SELECT key, array_to_json(array_agg(json_build_object('familyName',author)))::jsonb as authors from dataset_authors
 GROUP BY key
); 
UPDATE dataset_archive d SET authors2=a.authors FROM dataset_authors2 a WHERE a.key=d.key;
ALTER TABLE dataset_archive DROP COLUMN authors_and_editors;
ALTER TABLE dataset_archive RENAME COLUMN authors2 TO authors_and_editors;
DROP TABLE dataset_authors;
DROP TABLE dataset_authors2;


--
-- project_source
--

ALTER TABLE project_source ADD contact2 JSONB;
UPDATE project_source SET contact2 = json_build_object('familyName',contact) WHERE contact IS NOT NULL;
ALTER TABLE project_source DROP COLUMN contact;
ALTER TABLE project_source RENAME COLUMN contact2 TO contact;

ALTER TABLE project_source ADD authors2 JSONB;
CREATE TABLE dataset_authors AS (
    SELECT key, unnest(authors_and_editors) AS "author"  
    FROM project_source WHERE authors_and_editors IS NOT NULL AND array_length(authors_and_editors,1)>0
); 
CREATE TABLE dataset_authors2 AS (
 SELECT key, array_to_json(array_agg(json_build_object('familyName',author)))::jsonb as authors from dataset_authors
 GROUP BY key
); 
UPDATE project_source d SET authors2=a.authors FROM dataset_authors2 a WHERE a.key=d.key;
ALTER TABLE project_source DROP COLUMN authors_and_editors;
ALTER TABLE project_source RENAME COLUMN authors2 TO authors_and_editors;
DROP TABLE dataset_authors;
DROP TABLE dataset_authors2;
```

### 2020-09-16 lifezone -> environment
```
ALTER TYPE LIFEZONE RENAME TO ENVIRONMENT;
ALTER TYPE ISSUE RENAME VALUE 'LIFEZONE_INVALID' TO 'ENVIRONMENT_INVALID';
UPDATE dataset_import SET issues_by_issue_count = delete(issues_by_issue_count, 'LIFEZONE_INVALID') || hstore('ENVIRONMENT_INVALID', issues_by_issue_count -> 'LIFEZONE_INVALID')
  WHERE issues_by_issue_count ? 'LIFEZONE_INVALID';
UPDATE sector_import SET issues_by_issue_count = delete(issues_by_issue_count, 'LIFEZONE_INVALID') || hstore('ENVIRONMENT_INVALID', issues_by_issue_count -> 'LIFEZONE_INVALID')
  WHERE issues_by_issue_count ? 'LIFEZONE_INVALID';
ALTER TABLE name_usage RENAME COLUMN lifezones TO environments;
ALTER TABLE decision RENAME COLUMN lifezones TO environments;
```

### 2020-09-02 renamed estimate types
```
ALTER TYPE ESTIMATETYPE RENAME VALUE 'DESCRIBED_SPECIES_LIVING' TO 'SPECIES_LIVING';
ALTER TYPE ESTIMATETYPE RENAME VALUE 'DESCRIBED_SPECIES_EXTINCT' TO 'SPECIES_EXTINCT';
```

### 2020-08-27 usage counter
```
CREATE TABLE usage_count (
  dataset_key int PRIMARY KEY,
  counter int
);

CREATE OR REPLACE FUNCTION count_usage_on_insert()
RETURNS TRIGGER AS
$$
  DECLARE
  BEGIN
    EXECUTE 'UPDATE usage_count set counter=counter+(select count(*) from inserted) where dataset_key=' || TG_ARGV[0];
    RETURN NULL;
  END;
$$
LANGUAGE 'plpgsql';

CREATE OR REPLACE FUNCTION count_usage_on_delete()
RETURNS TRIGGER AS
$$
  DECLARE
  BEGIN
  EXECUTE 'UPDATE usage_count set counter=counter-(select count(*) from deleted) where dataset_key=' || TG_ARGV[0];
  RETURN NULL;
  END;
$$
LANGUAGE 'plpgsql';
```


Then run this script against all managed datasets with the `execSql --managed --sqlfile YOUR_FILE.sql` command using the following sql template:
```
INSERT INTO usage_count (dataset_key, counter) VALUES ({KEY}, (SELECT count(*) from name_usage_{KEY}));

CREATE TRIGGER trg_name_usage_{KEY}_insert
AFTER INSERT ON name_usage_{KEY}
REFERENCING NEW TABLE AS inserted
FOR EACH STATEMENT
EXECUTE FUNCTION count_usage_on_insert({KEY});

CREATE TRIGGER trg_name_usage_{KEY}_delete
AFTER DELETE ON name_usage_{KEY}
REFERENCING OLD TABLE AS deleted
FOR EACH STATEMENT
EXECUTE FUNCTION count_usage_on_delete({KEY});
```

### 2020-08-27 ignored_usage_count metrics

```
ALTER TABLE dataset_import ADD COLUMN ignored_by_reason_count HSTORE; 
ALTER TABLE dataset_import ADD COLUMN applied_decision_count INTEGER; 

ALTER TABLE sector_import ADD COLUMN ignored_by_reason_count HSTORE; 
ALTER TABLE sector_import ADD COLUMN applied_decision_count INTEGER; 
ALTER TABLE sector_import DROP COLUMN ignored_usage_count; 
```


### 2020-08-24 nom code metrics

```
ALTER TABLE dataset_import DROP COLUMN names_by_origin_count; 
ALTER TABLE dataset_import ADD COLUMN usages_by_origin_count HSTORE; 
ALTER TABLE dataset_import ADD COLUMN names_by_code_count HSTORE; 

ALTER TABLE sector_import DROP COLUMN names_by_origin_count; 
ALTER TABLE sector_import ADD COLUMN usages_by_origin_count HSTORE; 
ALTER TABLE sector_import ADD COLUMN names_by_code_count HSTORE;

ALTER TABLE name ALTER COLUMN origin TYPE text;
ALTER TABLE name_usage ALTER COLUMN origin TYPE text;
DROP TYPE ORIGIN;
CREATE TYPE ORIGIN AS ENUM (
  'SOURCE',
  'DENORMED_CLASSIFICATION',
  'VERBATIM_PARENT',
  'VERBATIM_ACCEPTED',
  'VERBATIM_BASIONYM',
  'AUTONYM',
  'IMPLICIT_NAME',
  'MISSING_ACCEPTED',
  'BASIONYM_PLACEHOLDER',
  'EX_AUTHOR_SYNONYM',
  'USER',
  'OTHER'
);
ALTER TABLE name ALTER COLUMN origin TYPE origin using origin::origin;
ALTER TABLE name_usage ALTER COLUMN origin TYPE origin using origin::origin;
```

### 2020-08-20 track extinct and synonym counts per rank
```
ALTER TABLE dataset_import ADD COLUMN extinct_taxa_by_rank_count HSTORE; 
ALTER TABLE dataset_import ADD COLUMN synonyms_by_rank_count HSTORE; 
ALTER TABLE dataset_import RENAME COLUMN issues_count TO issues_by_issue_count;
ALTER TABLE dataset_import RENAME COLUMN verbatim_by_term_count TO verbatim_by_row_type_count;
ALTER TABLE dataset_import RENAME COLUMN verbatim_by_type_count TO verbatim_by_term_count;

ALTER TABLE sector_import ADD COLUMN extinct_taxa_by_rank_count HSTORE; 
ALTER TABLE sector_import ADD COLUMN synonyms_by_rank_count HSTORE;
ALTER TABLE sector_import RENAME COLUMN issues_count TO issues_by_issue_count;
-- missing from earlier changes
ALTER TABLE sector_import ADD COLUMN type_material_count INTEGER;
ALTER TABLE sector_import ADD COLUMN type_material_by_status_count HSTORE;
ALTER TABLE sector_import DROP COLUMN verbatim_by_type_count;
```

### 2020-08-19 track bare name counts
```
ALTER TABLE dataset_import ADD COLUMN bare_name_count INTEGER; 
ALTER TABLE sector_import ADD COLUMN bare_name_count INTEGER; 
DROP INDEX dataset_gbif_key_idx;
ALTER TABLE dataset ADD UNIQUE (gbif_key);
ALTER TABLE dataset ADD UNIQUE (alias); 
-- to list duplicate aliases
-- SELECT alias, array_agg(key) from dataset where alias is not null group by alias having count(*) > 1; 
```

### 2020-08-14 division ranks
```
ALTER TYPE RANK ADD VALUE 'SUPERDIVISION' before 'SUPERLEGION';
ALTER TYPE RANK ADD VALUE 'DIVISION' before 'SUPERLEGION';
ALTER TYPE RANK ADD VALUE 'SUBDIVISION' before 'SUPERLEGION';
ALTER TYPE RANK ADD VALUE 'INFRADIVISION' before 'SUPERLEGION';
```

### 2020-08-06 sector key compression for CoL
Turned out to be more difficult and initial statements failed, so the solution became much longer 
but is documented here. The June release 2140 now has a few bad sectors wrongly linked to data and import metrics.
The latest releases and the CoL draft itself are fine.
```
CREATE SEQUENCE sector_3NG_id_seq START 1;
ALTER TABLE sector ADD COLUMN id2 integer;
UPDATE sector SET id2=nextval('sector_3NG_id_seq'::regclass) WHERE dataset_key=3;
UPDATE sector s SET id2=s2.id2 FROM sector s2 WHERE s.dataset_key IN (2079,2081,2083,2123,2140,2165,2166) AND s2.dataset_key=3 AND s.id=s2.id;
DROP SEQUENCE sector_3ng_id_seq;

UPDATE name n SET sector_key = s.id2 FROM sector s WHERE n.sector_key=s.id AND n.dataset_key=s.dataset_key AND n.sector_key IS NOT NULL AND s.id2 IS NOT NULL; 
UPDATE name_usage n SET sector_key = s.id2 FROM sector s WHERE n.sector_key=s.id AND n.dataset_key=s.dataset_key AND n.sector_key IS NOT NULL AND s.id2 IS NOT NULL;
UPDATE reference n SET sector_key = s.id2 FROM sector s WHERE n.sector_key=s.id AND n.dataset_key=s.dataset_key AND n.sector_key IS NOT NULL AND s.id2 IS NOT NULL;
UPDATE type_material n SET sector_key = s.id2 FROM sector s WHERE n.sector_key=s.id AND n.dataset_key=s.dataset_key AND n.sector_key IS NOT NULL AND s.id2 IS NOT NULL;

ALTER TABLE sector_import ADD COLUMN id2 integer;
UPDATE sector_import i SET id2=s.id2 FROM sector s WHERE i.sector_key=s.id AND i.dataset_key=s.dataset_key;
ALTER TABLE sector_import ADD CONSTRAINT sector_import_id2_unique UNIQUE (dataset_key, id2, attempt);

ALTER TABLE sector_import ADD COLUMN id3 integer;
UPDATE sector_import SET id3=coalesce(id2,sector_key);
ALTER TABLE sector_import ALTER COLUMN id3 SET NOT NULL;
ALTER TABLE sector_import ADD CONSTRAINT sector_import_id3_unique UNIQUE (dataset_key, id3, attempt);

ALTER TABLE sector_import DROP CONSTRAINT sector_import_pkey;
ALTER TABLE sector_import DROP CONSTRAINT sector_import_dataset_key_sector_key_fkey;
UPDATE sector_import SET sector_key=id3;
ALTER TABLE sector_import DROP COLUMN id2;
ALTER TABLE sector_import DROP COLUMN id3;
ALTER TABLE sector_import ADD PRIMARY KEY(dataset_key, sector_key, attempt);


ALTER TABLE sector DROP CONSTRAINT sector_pkey;
ALTER TABLE sector ADD COLUMN id_orig integer;
UPDATE sector SET id_orig=id;
UPDATE sector SET id=coalesce(id2,id);
ALTER TABLE sector ADD PRIMARY KEY(dataset_key, id);
-- failed !!!

SELECT s1.dataset_key, s1.id, s1.id2, s1.id_orig, s2.id2 as id2_b, s2.id_orig AS id_orig_B FROM sector s1, sector s2 WHERE s1.dataset_key=s2.dataset_key AND s1.id=s2.id AND s1.id_orig!=s2.id_orig AND s1.id2 IS NULL ORDER BY s1.dataset_key, s1.id;
select max(id) from sector where dataset_key =2140;
-- 77766
select max(id_orig) from sector where dataset_key =2140;
-- 101780
select max(id2) from sector where dataset_key =2140;
-- 672
SELECT id,id2,id_orig FROM sector s1 WHERE dataset_key=2140 AND id_orig <= 672 AND EXISTS (SELECT 1 FROM sector s2 WHERE s1.dataset_key=s2.dataset_key AND s1.id=s2.id AND s1.id_orig!=s2.id_orig AND s1.id2 IS NOT NULL) order by id;

UPDATE sector SET id=1000000+id_orig WHERE dataset_key=2140 AND id2 IS NULL AND id_orig <= 672 AND id<=672;
UPDATE sector s1 SET id=1000000+id_orig  WHERE dataset_key=2140 AND id_orig <= 672 AND EXISTS (SELECT 1 FROM sector s2 WHERE s1.dataset_key=s2.dataset_key AND s1.id=s2.id AND s1.id_orig!=s2.id_orig AND s1.id2 IS NOT NULL);
ALTER TABLE sector ADD PRIMARY KEY(dataset_key, id);
ALTER TABLE sector_import ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector ON DELETE CASCADE;
SELECT setval('sector_3_id_seq',   (SELECT MAX(id)+1 FROM sector   WHERE dataset_key=3));

ALTER TABLE sector DROP COLUMN id2;
ALTER TABLE sector DROP COLUMN id_orig;
```


#### 2020-08-05 sector truely dataset scoped 

We have 7 releases currently:
```
 2079 | Catalogue of Life - February 2020
 2081 | Catalogue of Life - February 2020 Rev2
 2083 | Catalogue of Life - March 2020
 2123 | Catalogue of Life - April 2020
 2140 | Catalogue of Life - June 2020
 2165 | Catalogue of Life - July 2020
 2166 | Catalogue of Life - August 2020
```

```
DELETE FROM "user" WHERE key=-1;
DELETE FROM "user" WHERE key=13;

UPDATE name n SET sector_key = s.copied_from_id FROM sector s WHERE n.sector_key=s.id AND n.dataset_key IN (2079,2081,2083,2123,2140,2165,2166) AND n.sector_key IS NOT NULL; 
UPDATE name_usage n SET sector_key = s.copied_from_id FROM sector s WHERE n.sector_key=s.id AND n.dataset_key IN (2079,2081,2083,2123,2140,2165,2166) AND n.sector_key IS NOT NULL; 
UPDATE reference n SET sector_key = s.copied_from_id FROM sector s WHERE n.sector_key=s.id AND n.dataset_key IN (2079,2081,2083,2123,2140,2165,2166) AND n.sector_key IS NOT NULL; 
UPDATE type_material n SET sector_key = s.copied_from_id FROM sector s WHERE n.sector_key=s.id AND n.dataset_key IN (2079,2081,2083,2123,2140,2165,2166) AND n.sector_key IS NOT NULL; 

ALTER TABLE sector_import DROP CONSTRAINT sector_import_pkey;
ALTER TABLE sector_import ADD COLUMN dataset_key INTEGER;
UPDATE sector_import i SET dataset_key=s.dataset_key, sector_key=s.copied_from_id  FROM sector s WHERE i.sector_key=s.id AND s.copied_from_id IS NOT NULL;
UPDATE sector_import i SET dataset_key=s.dataset_key FROM sector s WHERE i.sector_key=s.id AND s.copied_from_id IS NULL;
ALTER TABLE sector_import ALTER COLUMN dataset_key SET NOT NULL;
ALTER TABLE sector_import ADD PRIMARY KEY (dataset_key, sector_key, attempt);
DROP INDEX sector_import_sector_key_idx;

ALTER TABLE sector DROP CONSTRAINT sector_pkey CASCADE;
DROP SEQUENCE sector_id_seq CASCADE;
UPDATE sector SET id=copied_from_id WHERE copied_from_id IS NOT NULL;
ALTER TABLE sector DROP COLUMN copied_from_id;
ALTER TABLE sector ADD PRIMARY KEY (dataset_key, id);
DROP INDEX sector_dataset_key_subject_dataset_key_subject_id_idx;

ALTER TABLE sector_import ADD FOREIGN KEY (dataset_key, sector_key) REFERENCES sector ON DELETE CASCADE;

ALTER TABLE decision DROP CONSTRAINT decision_pkey CASCADE;
DROP SEQUENCE decision_id_seq CASCADE;
ALTER TABLE decision ADD PRIMARY KEY (dataset_key, id);
DROP INDEX decision_dataset_key_subject_dataset_key_subject_id_idx;

ALTER TABLE estimate DROP CONSTRAINT estimate_pkey CASCADE;
DROP SEQUENCE estimate_id_seq CASCADE;
ALTER TABLE estimate ADD PRIMARY KEY (dataset_key, id);

-- managed sequences
CREATE SEQUENCE sector_3_id_seq START 1;
CREATE SEQUENCE decision_3_id_seq START 1;
CREATE SEQUENCE estimate_3_id_seq START 1;
SELECT setval('sector_3_id_seq',   (SELECT MAX(id)+1 FROM sector   WHERE dataset_key=3));
SELECT setval('decision_3_id_seq', (SELECT MAX(id)+1 FROM decision WHERE dataset_key=3));
SELECT setval('estimate_3_id_seq', (SELECT MAX(id)+1 FROM estimate WHERE dataset_key=3));

-- release imports moved to mother project
CREATE SEQUENCE dataset_import_col3_seq START 1;
CREATE TABLE _release_attempts AS SELECT di.dataset_key, nextval('dataset_import_col3_seq') as attempt FROM dataset d JOIN dataset_import di ON di.dataset_key=d.key 
    WHERE d.source_key=3;
ALTER TABLE _release_attempts ADD PRIMARY KEY (dataset_key);
UPDATE dataset_import di SET attempt=r.attempt FROM _release_attempts r WHERE r.dataset_key=di.dataset_key; 
DROP TABLE _release_attempts;
DROP SEQUENCE dataset_import_col3_seq;

ALTER TABLE vernacular_name ALTER COLUMN id DROP DEFAULT;

DROP VIEW table_size;
CREATE VIEW table_size AS (
    SELECT oid, TABLE_NAME, row_estimate, pg_size_pretty(total_bytes) AS total
        , pg_size_pretty(index_bytes) AS INDEX
        , pg_size_pretty(toast_bytes) AS toast
        , pg_size_pretty(table_bytes) AS TABLE
      FROM (
      SELECT *, total_bytes-index_bytes-COALESCE(toast_bytes,0) AS table_bytes FROM (
          SELECT c.oid, relname AS TABLE_NAME
                  , c.reltuples AS row_estimate
                  , pg_total_relation_size(c.oid) AS total_bytes
                  , pg_indexes_size(c.oid) AS index_bytes
                  , pg_total_relation_size(reltoastrelid) AS toast_bytes
              FROM pg_class c
              LEFT JOIN pg_namespace n ON n.oid = c.relnamespace
              WHERE relkind = 'r' AND nspname='public'
      ) a
    ) a
);
```

#### 2020-07-10 names index intset 
```
ALTER TABLE name DROP COLUMN name_index_id; 
ALTER TABLE name ADD COLUMN name_index_ids INTEGER[];

CREATE TABLE names_index (
  id SERIAL PRIMARY KEY,
  candidatus BOOLEAN DEFAULT FALSE,
  rank RANK NOT NULL,
  notho NAMEPART,
  code NOMCODE,
  type NAMETYPE NOT NULL,
  created TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  modified TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  scientific_name TEXT NOT NULL,
  authorship TEXT,
  uninomial TEXT,
  genus TEXT,
  infrageneric_epithet TEXT,
  specific_epithet TEXT,
  infraspecific_epithet TEXT,
  cultivar_epithet TEXT,
  basionym_authors TEXT[] DEFAULT '{}',
  basionym_ex_authors TEXT[] DEFAULT '{}',
  basionym_year TEXT,
  combination_authors TEXT[] DEFAULT '{}',
  combination_ex_authors TEXT[] DEFAULT '{}',
  combination_year TEXT,
  sanctioning_author TEXT,
  remarks TEXT
);

CREATE INDEX ON names_index (lower(scientific_name));
```

Then run this script against all datasets with the `execSql --sql` command using the following sql template
```
CREATE INDEX ON name_{KEY} USING GIN(name_index_ids);
```

#### 2020-07-07 treatment imports 
```
ALTER TABLE treatment DROP COLUMN reference_id; 
ALTER TABLE treatment ADD COLUMN verbatim_key INTEGER NOT NULL;

ALTER TYPE TREATMENTFORMAT ADD VALUE 'MARKDOWN' before 'XML';
ALTER TYPE TREATMENTFORMAT ADD VALUE 'PLAIN_TEXT' before 'MARKDOWN'; 

ALTER TYPE ISSUE ADD VALUE 'UNPARSABLE_TREATMENT' after 'CITATION_UNPARSED'; 
ALTER TYPE ISSUE ADD VALUE 'UNPARSABLE_TREAMENT_FORMAT' after 'UNPARSABLE_TREATMENT'; 
```

#### 2020-07-02 project sources 
```
ALTER TABLE dataset_archive DROP CONSTRAINT dataset_archive_key_import_attempt_dataset_key_key; 
ALTER TABLE dataset_archive DROP COLUMN dataset_key;
DELETE FROM dataset_archive WHERE import_attempt IS NULL;
ALTER TABLE dataset_archive ALTER COLUMN import_attempt set not null;

CREATE TABLE project_source (LIKE dataset_archive);
ALTER TABLE project_source
  ADD COLUMN dataset_key INTEGER REFERENCES dataset,
  ADD UNIQUE (key, dataset_key);

ALTER TABLE dataset_archive ADD UNIQUE (key, import_attempt);
```

#### 2020-06-22 scrutiny changes 

```
ALTER TABLE dataset_import 
    DROP COLUMN description_count,
    ADD COLUMN treatment_count INTEGER,
    ADD COLUMN taxon_relations_by_type_count HSTORE;

ALTER TABLE sector_import 
    DROP COLUMN description_count,
    ADD COLUMN treatment_count INTEGER,
    ADD COLUMN taxon_relations_by_type_count HSTORE;

ALTER TABLE name DROP COLUMN appended_phrase;
ALTER TABLE name ADD COLUMN nomenclatural_note TEXT;
ALTER TABLE name ADD COLUMN unparsed TEXT;

ALTER TABLE parser_config DROP COLUMN appended_phrase;
ALTER TABLE parser_config ADD COLUMN unparsed TEXT;
ALTER TABLE parser_config ADD COLUMN remarks TEXT;

ALTER TABLE name_usage RENAME COLUMN according_to TO scrutinizer;
ALTER TABLE name_usage RENAME COLUMN according_to_date TO scrutinizer_date;
ALTER TABLE name_usage ADD COLUMN name_phrase TEXT;
ALTER TABLE name_usage ADD COLUMN according_to_id TEXT;

CREATE TYPE TAXRELTYPE AS ENUM (
  'EQUALS',
  'INCLUDES',
  'INCLUDED_IN',
  'OVERLAPS',
  'EXCLUDES',
  'INTERACTS_WITH',
  'VISITS',
  'INHABITS',
  'SYMBIONT_OF',
  'ASSOCIATED_WITH',
  'EATS',
  'POLLINATES',
  'PARASITE_OF',
  'PATHOGEN_OF',
  'HOST_OF'
);

CREATE TABLE taxon_rel (
  id INTEGER NOT NULL,
  verbatim_key INTEGER,
  dataset_key INTEGER NOT NULL,
  type TAXRELTYPE NOT NULL,
  created_by INTEGER NOT NULL,
  modified_by INTEGER NOT NULL,
  created TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  modified TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  taxon_id TEXT NOT NULL,
  related_taxon_id TEXT NULL,
  reference_id TEXT,
  remarks TEXT
) PARTITION BY LIST (dataset_key);

DROP TABLE description;
DROP TYPE DESCRIPTIONCATEGORY;
DROP TYPE TEXTFORMAT;

CREATE TYPE TREATMENTFORMAT AS ENUM (
  'XML',
  'HTML',
  'TAX_PUB',
  'TAXON_X',
  'RDF'
);

CREATE TABLE treatment (
  id TEXT NOT NULL,
  dataset_key INTEGER NOT NULL,
  format TREATMENTFORMAT,
  created_by INTEGER NOT NULL,
  modified_by INTEGER NOT NULL,
  created TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  modified TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  document TEXT NOT NULL,
  reference_id TEXT
) PARTITION BY LIST (dataset_key);

ALTER TABLE parser_config ADD COLUMN published_in TEXT;
ALTER TABLE parser_config ADD COLUMN extinct BOOLEAN;


ALTER TYPE ENTITYTYPE ADD VALUE 'TAXON_RELATION' after 'NAME_USAGE';
ALTER TYPE ENTITYTYPE RENAME VALUE 'DESCRIPTION' to 'TREATMENT';

ALTER TYPE ISSUE ADD VALUE 'AUTHORSHIP_CONTAINS_NOMENCLATURAL_NOTE' after 'NOMENCLATURAL_STATUS_INVALID';
ALTER TYPE ISSUE ADD VALUE 'CONFLICTING_NOMENCLATURAL_STATUS' after 'AUTHORSHIP_CONTAINS_NOMENCLATURAL_NOTE';
ALTER TYPE ISSUE ADD VALUE 'AUTHORSHIP_CONTAINS_TAXONOMIC_NOTE' after 'NAME_VARIANT';
ALTER TYPE ISSUE ADD VALUE 'NAME_CONTAINS_EXTINCT_SYMBOL' after 'IS_EXTINCT_INVALID';
ALTER TYPE ISSUE RENAME VALUE 'ACCORDING_TO_DATE_INVALID' to 'SCRUTINIZER_DATE_INVALID';
ALTER TYPE ISSUE ADD VALUE 'ACCORDING_TO_CONFLICT' after 'REFTYPE_INVALID';

DROP TYPE NAMEFIELD;
CREATE TYPE NAMEFIELD AS ENUM (
  'UNINOMIAL',
  'GENUS',
  'INFRAGENERIC_EPITHET',
  'SPECIFIC_EPITHET',
  'INFRASPECIFIC_EPITHET',
  'CULTIVAR_EPITHET',
  'CANDIDATUS',
  'NOTHO',
  'BASIONYM_AUTHORS',
  'BASIONYM_EX_AUTHORS',
  'BASIONYM_YEAR',
  'COMBINATION_AUTHORS',
  'COMBINATION_EX_AUTHORS',
  'COMBINATION_YEAR',
  'SANCTIONING_AUTHOR',
  'CODE',
  'NOM_STATUS',
  'PUBLISHED_IN',
  'PUBLISHED_IN_PAGE',
  'NOMENCLATURAL_NOTE',
  'UNPARSED',
  'REMARKS',
  'NAME_PHRASE',
  'ACCORDING_TO'
);
```

It is also required to run the `execSql --sql` command using the following sql template
in order to drop all description partitions and update existing name & name_usage partitions: 
```
CREATE TABLE treatment_{KEY} (LIKE treatment INCLUDING DEFAULTS INCLUDING CONSTRAINTS);
ALTER TABLE treatment ATTACH PARTITION treatment_{KEY} FOR VALUES IN ( {KEY} );
ALTER TABLE treatment_{KEY} ADD PRIMARY KEY (id);
ALTER TABLE treatment_{KEY} ADD CONSTRAINT treatment_{KEY}_id_fk FOREIGN KEY (id) REFERENCES name_usage_{KEY} (id) ON DELETE CASCADE;
ALTER TABLE treatment_{KEY} ADD CONSTRAINT treatment_{KEY}_reference_id_fk FOREIGN KEY (reference_id) REFERENCES reference_{KEY} (id) ON DELETE CASCADE;

CREATE TABLE taxon_rel_{KEY} (LIKE taxon_rel INCLUDING DEFAULTS INCLUDING CONSTRAINTS);
ALTER TABLE taxon_rel ATTACH PARTITION taxon_rel_{KEY} FOR VALUES IN ( {KEY} );
CREATE SEQUENCE taxon_rel_{KEY}_id_seq START 1;
ALTER TABLE taxon_rel_{KEY} ALTER COLUMN id SET DEFAULT nextval('taxon_rel_{KEY}_id_seq');

ALTER TABLE name_rel_{KEY} ADD CONSTRAINT name_rel_{KEY}_published_in_id_fk FOREIGN KEY (published_in_id) REFERENCES reference_{KEY} (id) ON DELETE CASCADE;
ALTER TABLE name_rel_{KEY} ADD CONSTRAINT name_rel_{KEY}_verbatim_key_fk FOREIGN KEY (verbatim_key) REFERENCES verbatim_{KEY} (id) ON DELETE CASCADE; 
ALTER TABLE media_{KEY} ADD CONSTRAINT media_{KEY}_reference_id_fk FOREIGN KEY (reference_id) REFERENCES reference_{KEY} (id) ON DELETE CASCADE;
ALTER TABLE vernacular_name_{KEY} ADD CONSTRAINT vernacular_name_{KEY}_reference_id_fk FOREIGN KEY (reference_id) REFERENCES reference_{KEY} (id) ON DELETE CASCADE;
```

#### 2020-05-25 merge import states
```
ALTER TABLE dataset_import ALTER COLUMN state TYPE text;
ALTER TABLE sector_import ALTER COLUMN state TYPE text;
DROP TYPE IMPORTSTATE;
DROP TYPE SECTORIMPORT_STATE;

CREATE TYPE IMPORTSTATE AS ENUM (
  'WAITING',
  'PREPARING',
  'DOWNLOADING',
  'PROCESSING',
  'DELETING',
  'INSERTING',
  'MATCHING',
  'INDEXING',
  'BUILDING_METRICS',
  'EXPORTING',
  'UNCHANGED',
  'FINISHED',
  'CANCELED',
  'FAILED'
);
ALTER TYPE IMPORTSTATE RENAME VALUE 'BUILDING_METRICS' to 'ANALYZING';

UPDATE sector_import SET state='INSERTING' WHERE state='COPYING';
UPDATE sector_import SET state='MATCHING' WHERE state='RELINKING';
UPDATE dataset_import SET state='FINISHED' WHERE state='RELEASED';

ALTER TABLE dataset_import ALTER COLUMN state TYPE IMPORTSTATE USING state::IMPORTSTATE;
ALTER TABLE sector_import ALTER COLUMN state TYPE IMPORTSTATE USING state::IMPORTSTATE;
```

#### 2020-05-21 duplicate job sql
```
ALTER TABLE sector ADD COLUMN copied_from_id INTEGER;
ALTER TABLE sector ADD UNIQUE (dataset_key, copied_from_id);
```

#### 2020-05-18 duplication job
```
ALTER TABLE sector_import RENAME COLUMN type TO job;
ALTER TABLE dataset_import ADD COLUMN job text;
```

#### 2020-05-13 new order ranks
```
ALTER TYPE NOMCODE ADD VALUE 'PHYTOSOCIOLOGICAL' after 'CULTIVARS';

ALTER TYPE RANK ADD VALUE 'GIGAORDER' after 'INFRACOHORT';
ALTER TYPE RANK ADD VALUE 'MIRORDER' after 'GRANDORDER';
ALTER TYPE RANK ADD VALUE 'NANORDER' after 'ORDER';
ALTER TYPE RANK ADD VALUE 'HYPOORDER' after 'NANORDER';
ALTER TYPE RANK ADD VALUE 'MINORDER' after 'HYPOORDER';
```

#### 2020-05-12 remove locked
```
ALTER TABLE dataset DROP COLUMN locked;
```
  
#### 2020-04-29 metadata archive
See https://github.com/CatalogueOfLife/backend/issues/689
```
UPDATE dataset SET settings = coalesce(settings, jsonb_build_object()) || jsonb_build_object('import frequency',  import_frequency) WHERE import_frequency IS NOT NULL;
UPDATE dataset SET settings = coalesce(settings, jsonb_build_object()) || jsonb_build_object('data access', data_access) WHERE data_access IS NOT NULL;
UPDATE dataset SET settings = coalesce(settings, jsonb_build_object()) || jsonb_build_object('data format', data_format) WHERE data_format IS NOT NULL;

ALTER TABLE dataset
  DROP COLUMN import_frequency,
  DROP COLUMN data_access,
  DROP COLUMN data_format;
ALTER TABLE dataset 
    RENAME COLUMN last_data_import_attempt TO import_attempt;

ALTER TABLE dataset_archive
  DROP COLUMN import_frequency,
  DROP COLUMN data_access,
  DROP COLUMN data_format,
  DROP COLUMN deleted,
  DROP COLUMN gbif_key,
  DROP COLUMN gbif_publisher_key,
  DROP COLUMN locked,
  DROP COLUMN private;
ALTER TABLE dataset_archive RENAME COLUMN catalogue_key TO dataset_key;
ALTER TABLE dataset_archive RENAME COLUMN last_data_import_attempt TO import_attempt;
UPDATE dataset_archive a SET import_attempt=d.import_attempt
    FROM dataset d WHERE a.import_attempt IS NULL AND d.key=a.key;
ALTER TABLE dataset_archive ADD UNIQUE (key, import_attempt, dataset_key);

ALTER TABLE sector ADD COLUMN dataset_import_attempt INTEGER;
ALTER TABLE sector RENAME COLUMN last_sync_attempt TO sync_attempt;
UPDATE sector s SET dataset_import_attempt=d.import_attempt
    FROM dataset d 
    WHERE s.sync_attempt IS NOT NULL AND d.key=s.subject_dataset_key;
```


!!! make sure all current sector imports exist in the archive !!!
```
  SELECT s.dataset_key AS project_key, s.subject_dataset_key AS key, max(s.dataset_import_attempt) AS attempt, d.import_attempt AS curr_attempt
  FROM sector s
    JOIN dataset d ON d.key=s.subject_dataset_key
  WHERE s.dataset_import_attempt IS NOT NULL
  GROUP BY s.dataset_key, s.subject_dataset_key, d.import_attempt
  ORDER BY s.dataset_key, s.subject_dataset_key
```

#### 2020-04-27 dataset patches
```
CREATE TABLE dataset_patch AS SELECT * FROM dataset LIMIT 0;
ALTER TABLE dataset_patch
  DROP COLUMN source_key,
  DROP COLUMN gbif_key,
  DROP COLUMN gbif_publisher_key,
  DROP COLUMN data_format,
  DROP COLUMN origin,
  DROP COLUMN import_frequency,
  DROP COLUMN last_data_import_attempt,
  DROP COLUMN deleted,
  DROP COLUMN locked,
  DROP COLUMN private,
  DROP COLUMN data_access,
  DROP COLUMN notes,
  DROP COLUMN settings,
  DROP COLUMN editors,
  DROP COLUMN doc,
  ADD COLUMN dataset_key INTEGER NOT NULL REFERENCES dataset;
ALTER TABLE dataset_patch ADD PRIMARY KEY (key, dataset_key);
```

#### 2020-04-17 remove cascading delete from taxon.parent_id
It is required to run the `execSql --sql` command using the following sql template
in order to update all existing name_usage partitions: 
```
ALTER TABLE name_usage_{KEY} DROP CONSTRAINT name_usage_{KEY}_parent_id_fk, 
ADD CONSTRAINT name_usage_{KEY}_parent_id_fk FOREIGN KEY (parent_id) REFERENCES name_usage_{KEY}(id) DEFERRABLE INITIALLY DEFERRED;
```

#### 2020-04-17 move editors to dataset, not user 
```
ALTER TABLE dataset ADD COLUMN editors INT[];
UPDATE dataset SET editors = (SELECT array_agg(u.key) FROM "user" u WHERE u.datasets @> array[key] OR created_by=u.key); 
ALTER TABLE "user" DROP COLUMN datasets;
```

#### 2020-04-15 dataset scope for decision, estimate & sector 
```
ALTER TABLE decision RENAME COLUMN key TO id;
ALTER TABLE estimate RENAME COLUMN key TO id;
ALTER TABLE sector RENAME COLUMN key TO id;
```

#### 2020-04-14 remove nomcode and user role
```
UPDATE dataset SET settings = coalesce(settings, '{}'::jsonb) || jsonb_build_object('NOMENCLATURAL_CODE', code) WHERE code IS NOT NULL;
ALTER TABLE dataset DROP COLUMN code;
UPDATE dataset_archive SET settings = coalesce(settings, '{}'::jsonb) || jsonb_build_object('NOMENCLATURAL_CODE', code) WHERE code IS NOT NULL;
ALTER TABLE dataset_archive DROP COLUMN code;

ALTER TYPE COLUSER_ROLE RENAME to USER_ROLE;
ALTER TABLE coluser RENAME to "user";
ALTER sequence coluser_key_seq RENAME TO user_key_seq;
UPDATE "user" SET roles = array_remove(roles, 'USER');  
ALTER TABLE "user" ALTER COLUMN roles TYPE text[];
DROP TYPE USER_ROLE;
CREATE TYPE USER_ROLE AS ENUM (
  'EDITOR',
  'ADMIN'
);
ALTER TABLE "user" ALTER COLUMN roles TYPE USER_ROLE[] USING roles::user_role[];
```

#### 2020-04-09 user datasets
```
ALTER TABLE coluser ADD COLUMN datasets INT[];
ALTER TABLE dataset ADD COLUMN private BOOLEAN DEFAULT FALSE;
```

#### 2020-04-04 text tree
```
ALTER TYPE DATAFORMAT RENAME VALUE 'TCS' to 'TEXT_TREE';
```

#### 2020-03-31 original_subject_id
```
ALTER TABLE sector ADD COLUMN original_subject_id TEXT;
UPDATE sector SET original_subject_id = subject_id;
ALTER TABLE decision ADD COLUMN original_subject_id TEXT;
UPDATE decision SET original_subject_id = subject_id;
```

#### 2020-03-27 sector virtual minRank
```
ALTER TABLE sector ADD COLUMN placeholder_rank RANK;
```

#### 2020-03-20 dataset origin
```
ALTER TABLE dataset ADD COLUMN source_key INTEGER REFERENCES dataset;
ALTER TABLE dataset_archive ADD COLUMN source_key INTEGER REFERENCES dataset;

ALTER TABLE dataset ALTER COLUMN origin TYPE text;
ALTER TABLE dataset_archive ALTER COLUMN origin TYPE text;
ALTER TABLE dataset_import ALTER COLUMN origin TYPE text;
DROP TYPE DATASETORIGIN;
CREATE TYPE DATASETORIGIN AS ENUM (
  'EXTERNAL',
  'PROJECT',
  'RELEASED'
);
UPDATE dataset SET origin='EXTERNAL' WHERE origin='UPLOADED' AND data_access IS NOT NULL;
UPDATE dataset SET origin='PROJECT' WHERE origin='UPLOADED';
UPDATE dataset SET origin='RELEASED' WHERE origin='PROJECT' AND locked;
UPDATE dataset SET source_key=3 WHERE origin='RELEASED';
UPDATE dataset_archive SET origin='EXTERNAL' WHERE origin='UPLOADED' AND data_access IS NOT NULL;
UPDATE dataset_archive SET origin='PROJECT' WHERE origin='UPLOADED';
UPDATE dataset_archive SET origin='RELEASED' WHERE origin='PROJECT' AND locked;
UPDATE dataset_archive SET source_key=3 WHERE origin='RELEASED';
UPDATE dataset_import SET origin='EXTERNAL' WHERE origin='UPLOADED' AND download_uri IS NOT NULL;
UPDATE dataset_import SET origin='PROJECT' WHERE origin='UPLOADED';
ALTER TABLE dataset ALTER COLUMN origin TYPE DATASETORIGIN USING origin::DATASETORIGIN;
ALTER TABLE dataset_archive ALTER COLUMN origin TYPE DATASETORIGIN USING origin::DATASETORIGIN;
ALTER TABLE dataset_import ALTER COLUMN origin TYPE DATASETORIGIN USING origin::DATASETORIGIN;
```

#### 2020-03-12 parser_config & sectors
```
CREATE TABLE parser_config (LIKE name INCLUDING DEFAULTS INCLUDING CONSTRAINTS);
ALTER TABLE parser_config DROP COLUMN dataset_key;
ALTER TABLE parser_config DROP COLUMN sector_key;
ALTER TABLE parser_config DROP COLUMN verbatim_key;
ALTER TABLE parser_config DROP COLUMN name_index_match_type;
ALTER TABLE parser_config DROP COLUMN nom_status;
ALTER TABLE parser_config DROP COLUMN origin;
ALTER TABLE parser_config DROP COLUMN modified_by;
ALTER TABLE parser_config DROP COLUMN modified;
ALTER TABLE parser_config DROP COLUMN homotypic_name_id;
ALTER TABLE parser_config DROP COLUMN name_index_id;
ALTER TABLE parser_config DROP COLUMN published_in_id;
ALTER TABLE parser_config DROP COLUMN published_in_page;
ALTER TABLE parser_config DROP COLUMN link;
ALTER TABLE parser_config DROP COLUMN scientific_name;
ALTER TABLE parser_config DROP COLUMN scientific_name_normalized;
ALTER TABLE parser_config DROP COLUMN authorship;
ALTER TABLE parser_config DROP COLUMN authorship_normalized;
ALTER TABLE parser_config RENAME COLUMN remarks TO nomenclatural_note;
ALTER TABLE parser_config ADD COLUMN taxonomic_note TEXT;
ALTER TABLE parser_config ADD PRIMARY KEY (id);

ALTER TABLE sector RENAME COLUMN last_data_import_attempt TO last_sync_attempt;
WITH finished AS (
    SELECT sector_key, max(attempt) AS maxa FROM sector_import WHERE state='FINISHED' GROUP BY sector_key
)
UPDATE sector SET last_sync_attempt=f.maxa FROM finished f WHERE key=f.sector_key;
DROP index sector_target_id_idx;
CREATE index ON sector (dataset_key, target_id);
```

#### 2020-03-09 dataest_import 
```
ALTER TABLE dataset_import add column format DATAFORMAT;
ALTER TABLE dataset_import add column origin DATASETORIGIN;
UPDATE dataset_import i SET origin=d.origin, format=d.data_format FROM dataset d WHERE d.key=i.dataset_key;
ALTER TABLE dataset_import ALTER column origin SET NOT NULL;
```

#### 2020-02-25 import state changes 
```
ALTER TYPE IMPORTSTATE RENAME VALUE 'DECISION_MATCHING' to 'MATCHING';
ALTER TYPE IMPORTSTATE ADD VALUE 'EXPORTING' after 'BUILDING_METRICS';
ALTER TYPE IMPORTSTATE ADD VALUE 'RELEASED' after 'FINISHED';

ALTER TABLE dataset_import add column created_by INTEGER NOT NULL DEFAULT 10;
ALTER TABLE dataset_import alter column created_by DROP DEFAULT;

ALTER TABLE sector_import add column created_by INTEGER NOT NULL DEFAULT 10;
ALTER TABLE sector_import alter column created_by DROP DEFAULT;
```

#### 2020-02-24 ranks & entities for sectors 
```
ALTER TABLE sector add column ranks RANK[] DEFAULT '{}';
ALTER TABLE sector add column entities ENTITYTYPE[];
```

#### 2020-02-07 add matching state
```
ALTER TYPE IMPORTSTATE ADD VALUE 'DECISION_MATCHING' after 'INDEXING';
```

#### add type material
```
ALTER TYPE ENTITYTYPE add value 'TYPE_MATERIAL' after 'NAME_USAGE';
ALTER TYPE NAMEFIELD RENAME value 'WEBPAGE' to 'LINK';
ALTER TYPE NAMEFIELD add value 'CODE' after 'PUBLISHED_IN_PAGE';

ALTER TYPE ISSUE add value 'COUNTRY_INVALID' after 'TYPE_STATUS_INVALID'; 
ALTER TYPE ISSUE add value 'ALTITUDE_INVALID' after 'TYPE_STATUS_INVALID'; 
ALTER TYPE ISSUE add value 'LAT_LON_INVALID' after 'TYPE_STATUS_INVALID';

ALTER TABLE dataset_import add column type_material_count INTEGER;
ALTER TABLE dataset_import add column type_material_by_status_count HSTORE;

ALTER TABLE name drop column type_status;
ALTER TABLE name drop column type_material;
ALTER TABLE name drop column type_reference_id;
ALTER TABLE name rename column webpage to link;

ALTER TABLE name_rel rename column note to remarks;
ALTER TABLE name_usage rename column webpage to link;

CREATE TABLE type_material (
  id TEXT NOT NULL,
  dataset_key INTEGER NOT NULL,
  sector_key INTEGER,
  verbatim_key INTEGER,
  created_by INTEGER NOT NULL,
  modified_by INTEGER NOT NULL,
  created TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  modified TIMESTAMP WITHOUT TIME ZONE DEFAULT NOW(),
  name_id TEXT NOT NULL,
  citation TEXT,
  status TYPESTATUS,
  locality TEXT,
  country TEXT,
  latitude NUMERIC(8, 6) CHECK (latitude >= -90 AND latitude <= 90),
  longitude NUMERIC(9, 6) CHECK (longitude >= -180 AND longitude <= 180),
  altitude INTEGER,
  host TEXT,
  date TEXT,
  collector TEXT,
  reference_id TEXT,
  link TEXT,
  remarks TEXT
) PARTITION BY LIST (dataset_key);
```

Afterwards it is required to run the `AddTableCmd`` -t type_material` using the cli tools
in order to create partitions for all existing datasets. 
