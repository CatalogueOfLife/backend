# GBIF match parity: fuzzy matching, id sources, IUCN status and the rest of the v2 response

Date: 2026-12-21
Status: in progress on branch `gbif-match-parity`, not yet shipped.

## Intent
`/match/gbif` answers GBIF's v2 species match on top of the CLB usage matcher (see [GBIF-MATCH.md](GBIF-MATCH.md)).
A `WsMatchingServer` for the COL XR, run by GBIF in its own kubernetes cluster without any CLB database, could replace
GBIF's matching-ws behind `api.gbif.org/v2/species/match`. What kept it from doing so was what matching-ws offers and
CLB did not: fuzzy matching (#1475), the lookup of `taxonID`, `scientificNameID` and `taxonConceptID` through id indexes
of secondary datasets listed in the metadata, the IUCN Red List category, `exclude`, `diagnostics.issues`, the parsed
name parts of a usage and its environments. GBIF's occurrence pipelines read the IUCN category, the issues and the
name parts (`TaxonRecordConverter`, `TaxonomyInterpreter`).

GBIF is no gold standard. The goal is to offer the same features with better precision, not to copy every answer.

## Evidence
The r9 comparison of 178,177 GBIF occurrence names with at least 1,000 occurrences against COL26.6 XR has 211 rows with
3.45M occurrences that matching-ws matched fuzzily where CLB gave the genus or nothing. 2.59M of them are *Virgularia
glacialis*, which matching-ws turns into *V. gracilis*, a different species. Many others are wrong as well:
- a rank ending changed: Diapriinae to Diapriidae, Polydesmida to Polydesmidae, Apioninae to Apionidae;
- a real name "corrected": *Varanus varius* to *various*, *Euploea corinna* to *coracina*, *Diplolepis polita* to
  *pallidus*;
- short words: Acari to *Acara*, Sauria to *Saura*.

The good ones are typos in a single word: *Streptopelia orietalis*, *Papilio macahon*, *Alburnus alburus*,
*Duttaphrynus melanosticus*, *Myoxocephalus octodecemspinosu*, *Carex hallerana*, and in the genus *Evonymus
europaeus* and *Brachidinium capitatum*.

matching-ws runs a Lucene `FuzzyQuery` on the whole analysed canonical name, 1 edit up to 10 characters and 2 above with
a fixed first letter, OR'ed with the exact term, and scores the hits. GBIF's pipelines drop a fuzzy (VARIANT) match of a
record that has no classification from kingdom to family.

## Decisions
### Fuzzy matching
- `MatchingMode.FUZZY`, reserved until now, is RELAXED plus a fuzzy retry. The matching server's `/match/gbif` uses it
  unless `strict` is given, as matching-ws does. `/dataset/{key}/match/gbif` and bundles stay RELAXED: the guard
  against correcting real names needs a dataset the size of the COL XR. `/match/nameusage` and matching jobs offer it
  as `mode=FUZZY`. Merges never fuzz.
- A fuzzy match is a CLB `VARIANT` flagged with the new issue `MATCHING_FUZZY`. The GBIF adapter answers VARIANT with a
  confidence from the name similarity, at most 95.
- It only runs for a parsed scientific name whose canonical name has no usage in the store at all. A name whose
  candidates are rejected, for another authorship, rank or group, is a different name and is never fuzzed. The higher
  rank fallback never fuzzes.
- Candidates come from a lexicon of the dataset's own names that the sealed matcher store carries as `fuzzy.bin`.
  Exactly one word may differ, its first letter must agree, and the edit budget depends on its length. An epithet the
  dataset already uses is a real word and is never corrected; that is what keeps *varius*, *polita* and *glacialis*.
  A uninomial is never fuzzed to one that only differs in a rank ending. Candidates then go through the ordinary
  filters of the matcher with a strict taxonomic group veto, and several names left over are no match: near-names are
  not guessed.

### Identifier sources and IUCN
- Only the matching server has them. `matchingServerBuild` joins configured CLB datasets to the main one by matching
  their names strictly, like matching-ws builds its identifier and ancillary indexes. Sources are configured by their
  CLB dataset key; title, alias and GBIF key are read from the dataset. The default list is ported from matching-ws.
- `taxonID`, `taxonConceptID` and `scientificNameID` are resolved by their prefix. Issues follow GBIF's
  `OccurrenceIssue` definitions: an id of an unknown pattern is `*_IGNORED`, a known pattern that is missing from its
  source `*_NOT_FOUND`. matching-ws always says `*_NOT_FOUND`.
- `taxonID` is no longer a CLB usage id, as an occurrence's local taxon id could hit a COL id by accident. `usageKey`
  remains the usage id.
- The IUCN source gives `additionalStatus` from its `distribution.threat_status`, `NOT_EVALUATED` without one.

### The rest of the response
`exclude` rules out a candidate whose id or classification holds an excluded key, so the next best one can win. Usages
carry their parsed name parts and name type. `environments` are those of the accepted usage, kept in the store as
`environments.bin`.

## Rejected alternatives
- **Lucene fuzzy, as matching-ws.** Same candidates as GBIF and quick to build, but a new dependency, a second index
  format in the store and an edit budget on the whole name, which lets two edits land in one short epithet.
- **A coarse phonetic key only.** Smallest and fastest, but it misses transpositions and consonant typos (*macahon*,
  *melanosticus*).
- **Elasticsearch or Postgres trigrams.** The matching server has no database, and fuzzy queries at occurrence scale
  on Elasticsearch risk the pool saturation of 2026-11-06.
- **The global names index as the list of known epithets.** It would protect small datasets on the main server, but
  every misspelling some dataset holds would then count as a real word.

## Non-goals
Nested set `left`/`right`, `processingFlags`, `timings`, matching-ws' POST and v1 APIs, `exclude` on `/match/nameusage`,
fuzzy matching in merges and syncs, the XR's own source identifiers as an id lookup, id sources on the main API, and
serving `/v2/species/match` itself.
