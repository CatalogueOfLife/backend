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

## Outcome
Recorded as each part landed. It differs from the decisions above where it says so.

### Response basics
- `environments` are not in the matcher store. The heap of a usage is also serialized by the MapDB usage cache, so a new
  field there was a risk for little gain. The main and bundle servers read them live from Postgres. The matching server,
  which has no database, is to get them from its build artefacts along with the identifier sources.

### Fuzzy matching
- `NameLexicon` holds the names index keys of the store's canonical names: the distinct first words with their names,
  a symmetric delete index of the first words (each word and its deletions of one letter after the first, hashed and
  sorted), and the hashes of every epithet. One little endian layout serves a heap array and a memory mapped
  `fuzzy.bin`. Edits are counted as optimal string alignment on the keys, which are already folded and stemmed, so the
  spelling variants the names index unifies are no typos.
- Budgets, to be tuned by the replay: an epithet key of 4 to 9 letters may be one edit off, 10 or more two, shorter ones
  none. A genus with exact epithets needs 6 letters, a uninomial on its own 8, both one edit. Bi- and trinomials first
  look for another epithet within their genus, then for another genus with the same epithets.
- Names as close to a query are no guess if they lead to one taxon: *Zabideus novemaculeatus* is one letter off both
  *Zabidius novemaculeatus* and its synonym *Zabidus novemaculeatus*, and gets the accepted one.
- Unlike decided above, the higher rank fallback fuzzes the one rank that is a binomial: the species of an
  infraspecific name, or the species of the classification. *Iberus gualterianus minor* gets the species *Iberus
  gualtieranus* as a higher rank match, as with matching-ws, instead of the genus.
- Fuzzy candidates are resolved in STRICT mode, which gives the taxonomic group veto. That mode does not rule out a
  single candidate by its authorship, so `fuzzyPlaced` does: a contradicting authorship rules a fuzzy match out, an
  equal one confirms it.
- The replay of the r9 inputs against COL26.6 XR (178,177 names, 3.46 billion occurrences) showed that a single word
  needs more evidence than the taxonomic group. Of 262 fuzzy matches 37 landed in another kingdom, phylum, class, order,
  family or genus than matching-ws placed the occurrence in, 33 of them single words: *Chthoniobacter* of
  the Verrucomicrobiae to *Chthonobacter* of the Pseudomonadota, *Diapriinae* to the snail subfamily *Diacriinae*,
  *Pedosphaera* to *Pelosphaera*, the class *Cyanobacteriia* to its own phylum. A taxonomic group cannot tell two
  bacteria or two insects apart. A single word is therefore only matched fuzzily to a name within the taxon the higher
  rank walk places the query in, at most one Linnean rank above it (`closelyAbove`), and never to that taxon itself.
  Without a classification placing it a single word gets no fuzzy match, which costs GBIF nothing: its pipelines drop a
  fuzzy match of an occurrence without kingdom to family anyway.
- The same check made bi- and trinomials worse. Their other words are evidence of their own, and the genus the query
  names is no place to check them against: *Herpestes auropunctatus* is a synonym in *Urva*, and COL holds misspelt
  genera such as *Sceletonema* next to *Skeletonema*. So they are not checked against the walk.
- With both rules the replay has 81 fuzzy matches, 4 of them in such a category: three *Cytinus* names their authorship
  shows to be the brooms of *Cytisus*, and *Telina fabula*, given without a classification, as *Tellina fabula*. Agreement
  with matching-ws by occurrences went from 99.277% to 99.281%; most of the matches matching-ws makes and this rejects
  are wrong ones of matching-ws (*Baridinae* to *Beridinae*, *Nymphulinae* to *Nymphalinae*, *Pedosphaera*).
- Only the epithets of accepted and provisionally accepted names are known epithets, not those of synonyms, which keep
  misspellings and orthographic variants. With all epithets, four design examples stayed unmatched because COL XR
  holds their misspelt epithet as a synonym elsewhere: *Streptopelia orietalis* (*Rosa orietalis*), *Duttaphrynus
  melanosticus* (*Psettichthys melanosticus*), *Carex hallerana* (*Bartramia hallerana*) and *Alburnus alburus*.
  4.62 of the 7.32 million canonical names of COL26.6 XR have an accepted usage; about 119,000 epithets occur in
  synonyms only. Re-asking the 14,340 replay rows matched above the species, not at all or fuzzily changed 8 of them,
  all to the answer of matching-ws: 7 new fuzzy matches (*Streptopelia orietalis*, *Alburnus alburus*, *Canis
  familialis*, *Rhynchocypris perenurus*, *Anarrhinum duriminum*, *Nicrophorus quadripuctatus*) and one finer higher
  rank match. Agreement by occurrences went to 99.282%, no row got into a worse category. *Duttaphrynus melanosticus*
  stays unmatched because the accepted *Centroplax melanostica* Horváth, 1932 shares its stem, and *Carex hallerana*
  because the synonym *Carex haleana* Olney is as close as *Carex halleriana*.
- A review of an earlier run found fuzzy matches ignoring the rank and classification sent: *Verrucomicrobia* as a
  phylum became the class *Verrucomicrobiia*, *Teuthida* as a species the genus *Tethida*, *Ageleninae* of the
  Agelenidae a beetle subfamily, and bacterial genera such as *Chthoniobacter* or *Candidatus Solibacter* other valid
  genera. The placement rule above had fixed all but one: *Bicosoecida* sent as an order with the class *Bigyra*, a
  phylum in COL, still became the subphylum *Bicosoecia* within it, as ranks above the family count as one group in the
  candidate filter. A fuzzy match now has to keep the major rank sent with the name. The replay changes in that one row,
  2,616 occurrences, to *Bigyra* as matching-ws gives it; 16 single words are left fuzzy, all of them misspellings of
  the name they match.
- `FORMAT_VERSION` of the store stays 2. `fuzzy.bin` is optional and a store without one is matched as if FUZZY was
  RELAXED, so a deploy does not rebuild every matcher store for a mode only the matching server uses by default. A
  store gets its lexicon on its next rebuild; a failure to write one is logged and leaves the store without it.
- The lexicon of a build from Postgres comes from the names index entries the dataset's names are matched to
  (`NamesIndexMapper.processDataset`), the one of the matching server build from its own names index. A heap store
  builds one from the names index the first time a fuzzy match needs it, a Postgres store has none.
- Of the 21 ported matching-ws cases that need a fuzzy match, 11 pass. The other 10 are rejected on purpose: a name the
  dataset holds is never a typo (*Daphnia Korth* is no *Dapania Korth.*, *Aneplus* in Diplopoda no *Anelus*), the
  budgets keep *Pica concolor* from *Picea concolor*, *Oenante* from *Oenanthe* and *Stolas* from *Stelis*, and the genus
  *Dinosauria*, classified as far as Reptilia, is no *Dinosaura*, which matching-ws itself calls a bad match.

### Identifier and IUCN sources
- The sources and their defaults live in core (`life.catalogue.matching.sources`, `gbif-sources.yaml`), not in the
  webservice: the build that joins them is core work and only the GBIF response is the webservice's. The defaults are
  matching-ws' `datasets.yaml` with CLB dataset keys, the main dataset being the entry without a key.
- `matchingServerBuild` writes them to `<storageDir>/sources/` while the new matcher is still open: `sources.json` with
  the configuration and counts of every source found in the database, `ids-<key>.bin` per identifier source,
  `iucn-<key>.bin` per IUCN source and `environments.bin` of the main dataset, which gives the matching server its
  environments after all. The files are sorted, memory mapped string maps (`SealedStringMap`). A configured source
  missing from the database is skipped with a warning.
- An identifier source keeps every id, joined or not, so an id the source has but which leads to no usage of the main
  dataset is told apart from one it does not have at all. The id lookup of `/match/gbif/id/{identifier}` lists both.
- The IUCN category comes from `distribution.threat_status` of the accepted taxa of the source. A source taxon with
  several categories is left out (`DistributionMapper.processThreatStatus`), as is a main taxon to which two source taxa
  give different categories; matching-ws takes the first one it finds. A main taxon without a category gets
  NOT_EVALUATED, as in matching-ws.
- An id match is excluded like a name match: an id leading into an excluded taxon is IGNORED and the next id is tried.
  The issues of ids tried before stay with the match, where matching-ws drops them once an id matches.
- `taxonID` is no longer looked up as a CLB usage id: `usageKey` is. Ids of the main dataset need one of its prefixes,
  `col:` or `colxr:`. An id of the main dataset that does not exist is NOT_FOUND, where matching-ws says IGNORED.
- The main and bundle servers have no sources, so every id sent to their GBIF match is IGNORED.
