# Renamed vocabulary values: TaxGroup Crustacean becomes Crustaceans

Date: 2026-12-03
Status: implemented on `feat/taxgroup-crustaceans`, not deployed. Needs the pg and ES steps of the `dbschema.md` entry
of the same date, and a taxon-ws release on the new CLB version.

## Intent
Every `TaxGroup` is named in the plural except `Crustacean`; the insect orders Coleoptera to Trichoptera are Latin
plurals already. It becomes `Crustaceans`, while every client that sends or stores the old name keeps working. The
mechanism is generic, so the next renamed value of any vocabulary needs nothing but its own annotation and migration.

## Design
The old name is declared once, as `@JsonAlias("Crustacean")` on the constant. It is spelled exactly like the old
constant, because postgres and elasticsearch stored that very name.

- `VocabularyUtils.lookup`/`lookupEnum` register the aliases next to the names, after all of them, so a current name
  always wins. Everything that resolves a vocabulary value through them accepts old names: the permissive Jackson
  value and key deserializers, query parameters (`EnumParamConverterProvider`), search filters, the settings,
  `/vocab/{vocab}/{name}` and the TaxGroup icon urls, which embed the name. `PermissiveEnumSerde` had its own
  `@JsonAlias` fallback for the merged search types, which is now redundant and gone.
- `EnumParser` maps aliases too, before the names, so `TaxGroupParser` reads `crustacean` as the group.
- `BaseEnumSetTypeHandler` falls back to the lookup when `Enum.valueOf` fails, so an app reads a pg enum array both
  before and after the `ALTER TYPE ... RENAME VALUE`. The fast path stays `Enum.valueOf`: issue sets of every row
  go through it.
- The name usage index stores enums by name. Its documents are rewritten once with `_update_by_query`; reading a
  document not yet rewritten works through Jackson's own support of `@JsonAlias` on enum constants.
- Files named after the constant follow it: the icons, `icons.tsv`, the parser dictionary `crustaceans.txt` and the
  group names in `ambiguous.txt`.

## Non-goals
- Singular aliases for every group (`insect`, `plant`, ...). Only renamed values keep their old names.
- Keeping the old name in what the API writes: responses, vocab listings and icon urls use the new one.

## Rejected alternatives
- **Querying both spellings in elasticsearch** - a filter expanding every enum value to its aliases, and facet
  buckets of one constant merged. It works without any migration, but puts the history of a vocabulary into the
  search code forever, for a one-off rename.
- **A full reindex.** `indexAll` starts from an empty index and reloads about 390M documents from postgres; only the
  crustacean documents change. The rewrite in place runs as an ES task, like `EsUtil.updateClassification`, and leaves
  the index usable.
- **Adding the new pg enum value and dropping the old one later.** Postgres cannot drop an enum value without
  recreating the type, and the java enum and `dbschema.sql` would disagree with prod until then (`PgSetupRuleTest.pgEnums`).

## Outcome
- An old app cannot read `Crustaceans`, so the pg rename and the ES rewrite run right after the switch, and only after
  taxon-ws runs the new CLB version: it reads `dataset.taxonomic_group_scope` through CLB's `DatasetMapper` and
  searches the same index. Until the rename, writes of the new value fail: the dataset group scope set after
  indexing and dataset searches filtering by the group.
- Until the ES rewrite is done, searches filtering by the group miss the documents not yet rewritten and their facet
  bucket is dropped.
- Not in this repo: the checklistbank UI keeps a copy of the vocabulary in `src/enumeration/taxGroup.json`, and its
  API guide (`public/about-md/API.md`, Vocabularies) can say that renamed values stay accepted.
