# Numeral and umlaut spelling variants in the names index

Date: 2026-12-07, reworked 2026-12-08
Status: implemented on branch `feat/zoo-spelling`, not yet deployed. Issue:
[data#1916](https://github.com/CatalogueOfLife/data/issues/1916)

## Why

COL26.11 XR (317037) had 73 accepted or provisionally accepted zoological names with a numeral in an epithet, such as
`Libellula 4-maculata Linnæus, 1758`, and about 440 zoological synonyms like it. Nearly all came from merge sectors
(sector 2278 of source 2037 above all). ICZN Art. 11.2 allows the 26 letters of the Latin alphabet only, and
Art. 32.5.2.6 corrects a numeral to its Latin word: `10-lineata` is `decemlineata`, author and year stay.

The correct spelling was often in COL already (Libellula quadrimaculata accepted, Cimex quadrispinosus a synonym). The
names index kept digits (`libellula 4maculat`), so the merge never matched the two and added the numeral spelling as a
new, provisionally accepted taxon. The same holds for German umlauts and their transcription: `mülleri` was keyed
`muler`, `muelleri` `mueler`, so the two never met either, although ICZN Art. 32.5.2.1 makes `muelleri` the correct
spelling of a `mülleri` published before 1985, and `mulleri` that of one published later.

## Goals

- Matching through the names index - merges, `/match`, reconciliation, the canonical groups of stable ids, homotypic
  grouping - treats a numeral epithet and its Latin spelling, and an umlaut, its transcription and its plain vowel, as
  the same name.
- An extended release writes out numerals in the zoological names it merges; on by default, switched off with
  `numeralEpithetCorrection: false` in the XRelease config.

## Non-goals

- Merges do not correct any other spelling (decided with Markus 2026-12-08): a name keeps the spelling it first came in
  with, from the highest priority sector, `Helix mülleri` included. Art. 32.5.2.1 turns an umlaut into vowel + `e` only
  for names based on a German word, which cannot be told from the name; `güzeldereense` is Turkish.
- No synonyms for old spellings. The names index finds them, and released ids of numeral spellings are superseded by the
  stable id machinery.
- Names of the base release are not changed: they get fixed in the project or its sources.
- Attach syncs and project merges are not touched; `TreeBaseHandler.correctNumerals()` is a hook only the XRelease's
  `TreeMergeHandler` turns on.

## The codes on epithets from persons and places

- ICZN Art. 31.1.2: a modern personal name adds `-i`, `-ae`, `-orum` or `-arum`; Art. 31.1 also allows adjectives.
  Art. 32.5.2.1: diacritics are deleted, but in a name published before 1985 and based on a German word ä, ö, ü become
  ae, oe, ue.
- ICN Art. 60.8: personal names give `-i`/`-ii`, `-ae`/`-iae`, `-orum`, `-arum`, adjectival `-(i)anus/-a/-um`.
  Rec. 60D.1: place names usually end in `-ensis`, `-(a)nus`, `-inus` or `-icus`. Art. 60.7: ä, ö, ü always become
  ae, oe, ue.

## Decisions

- **Numerals 1 to 39** in the key and in merges (`LatinNumerals` in the api module), with the spellings COL already uses
  most: 14 `quatuordecim` (88 epithets against 36 `quattuordecim`, which share a key anyway), 16 `sedecim`,
  19 `novemdecim`, tens plus cardinal units above 20 (`vigintiduo`, `vigintiquatuor`). The numeral needs at least three
  letters after it, so labels like `2a` stay as they are. A larger number leaves the epithet alone, and in a merge the
  whole name.
- **`ue` and `oe` folded to `u` and `o` in epithets with a personal or place name ending only**
  (`-i -ae -orum -arum -anus -ana -anum -ensis -ense -icus -ica -icum -inus -ina -inum`), after stemming and before the
  repeated letter collapse, in `SciNameNormalizer`. A precomposed ü was already folded to u. Sampled on the 5.75 million
  usages of COL26.11 XR, by the ending of the epithet carrying the digraph:

  | ending | `ue` merges | `oe` merges | sample |
  |---|---|---|---|
  | personal genitive | 863 | 662 | all true: rueppelli, guentheri, kuesteri, moebiusi, schoenherri, loewi |
  | personal adjective | 77 | 46 | all true: muehlenbergianum, kuetzingiana, moelleriana |
  | geographic | 58 | 44 | nearly all true: yuennanensis, lueneburgensis, groenlandicum; fuegiensis = fugiens |
  | anything else | 64 | 75 | mostly false, Latin words: puella = pullus (23), amoenus = ammon (8), phoebe = phobos |

  So the ending keeps 94% (`ue`) and 91% (`oe`) of the merges and drops nearly all false ones. 72,737 (`ue`) and
  66,461 (`oe`) usages of that release get a new key, with or without a merge.
- **Merges write out numerals only**, in `TreeBaseHandler.processCommon` before matching, and flag the name with the new
  issue `NUMERAL_EPITHET_CORRECTED` (INFO). A source name that matches an existing usage leaves its spelling alone.

## Rejected alternatives

- **Correct the spelling in merges only** (the first version of this branch): all of Art. 32.5.2 applied before
  matching, a fallback match in the original spelling for base release names, the original kept as a synonym. It needed
  a lot of merge code to make up for the names index, and fixed nothing outside merges.
- **Full Art. 32.5.2 in merges**: hyphens, apostrophes, ligatures, diacritics and umlauts. Merges keep the first
  spelling instead; umlaut → e would also hit non German words.
- **Fold every `ue` and `oe`**: merges Latin words, puella and pullus, amoenus and ammon. A list of protected stems was
  considered and dropped for the ending rule.
- **Fold `ae`**: a Latin diphthong far too often (laetus = latus, caesia = cassia), and even among genitives it merges
  different people (aelleni = alleni, kraemeri = krameri).
- **Fold genus names**: Boa = Boea, Bero = Beroe, Bothus = Boethus (87 `ue` and 228 `oe` merges of genera).

## Outcome

`LatinNumerals` and `SciNameNormalizer` (api) hold the rules, `TreeBaseHandler`/`TreeMergeHandler` write out numerals.
Tests: `LatinNumeralsTest`, `SciNameNormalizerTest`, the `numerals` and `numerals-off` scenarios of `SectorSyncMergeIT`.
Prod needs `ALTER TYPE ISSUE ADD VALUE 'NUMERAL_EPITHET_CORRECTED'` before the deploy and a rematch of the re-keyed
names after it, in the archive of COL before the next release, see `dbschema.md`. GBIF's matching-ws uses
`SciNameNormalizer` too and picks the change up with its next clb version and index rebuild.
