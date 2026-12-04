# Merges match uninomials at the rank of their suffix

Date: 2026-12-03
Status: implemented on master, not yet deployed. Matches other than families and subfamilies need more evidence since 2026-12-04.
Issue: https://github.com/CatalogueOfLife/data/issues/1920

## Problem

Merges created uninomials at a rank their ending contradicts, next to the same name at the rank of that ending.
COL26.11 XR (317037):

- *Callianopsidae* Manning & Felder, 1991, a provisionally accepted genus `VRBJY` from ZooBank (2037) under Animalia,
  next to the family `BMJWZ`.
- *Alvinocaridinae*, a ZooBank genus `VR8S7`, next to the subfamily `9FN8D`.
- *Pteridaceae* Reichenb. and *Tectariaceae* Lellinger, synonym genera `RCZS9` and `T4J4G` from source 2004, next to
  the family synonyms of the same names from WFO.

All of them carry `RANK_NAME_SUFFIX_CONFLICT` from the interpretation of their source. The matcher compares ranks, so a
genus never matched the family and was created.

## Decision

`TreeMergeHandler` matches a usage that found no match a second time at the rank its suffix implies, if that rank
contradicts the given one (`NameValidator.suffixRank`, the very rule behind the issue flag, which now calls it too).
A match there is snapped to: the source name is neither created nor used to update the matched name, its children
attach to it and its synonyms are dropped with it, counted as `IgnoreReason.RANK_SUFFIX`. Placeholders already snap to
their anchor the same way.

The second match runs for every status, as the plant cases are synonyms, but not after an ambiguous match or an
unresolved homonym.

### More than the name below and above the family (2026-12-04)

Only a match at family or subfamily rank is taken on the name alone, as no real genus ends in their suffixes (`-idae`,
`-inae`; `-aceae`, `-oideae`). Any other match needs an `EQUAL` authorship or, if one of the two lacks an authorship, a
shared name at the next main rank above the match: the family of a tribe or subtribe, the order of a superfamily. A
different authorship never reaches the second match, the matcher keeps those apart already.

Tribe and subtribe names are formed from a genus stem with `-ini` or `-ina`, endings many real genera have, so a genus
can be spelled just like a tribe or subtribe of another family. The superfamily suffix `-oidea` ends real genera as
well: *Discoidea* Agassiz, 1835, *Nuculoidea* or *Ephemeroidea* Hampson, 1893, a moth.

Pairs in COL26.11 XR (317037) of a genus flagged `RANK_NAME_SUFFIX_CONFLICT` with a family group usage of the same
name, counted in distinct genera. Merged genera are those the XR added, the ones the second match is for:

| rank of the name | merged genera | outcome |
|---|---|---|
| family, subfamily | 62 | snapped on the name, most lacking a family of their own (ZooBank) or an authorship on one side. All are the family group name itself but the synonym genus *Belidae* under Tachinidae of source 2041, likely a misspelled tachinid genus, which the snap drops |
| family, subfamily | 9 | authorship differs, no match |
| superfamily | 2 | snapped: *Draconematoidea* Filipjev, 1918 by its equal authorship, *Corixoidea* without authorship by the shared order |
| superfamily | 1 | no authorship and no shared order, created as before: *Acavoidea* |
| superfamily | 6 | authorship differs, no match |
| tribe, subtribe | 24 | equal authorship, snapped: *Bidessini* Sharp, 1880, *Paederina* Fleming, 1821 |
| tribe, subtribe | 18 | authorship on one side only, same family, snapped: 12 tribes of Cerambycidae without authorship and their genera like *Lamiini* Latreille, 1825 |
| tribe, subtribe | 1 | authorship on one side only and no family, created as before: ZooBank's *Plectoderini* |
| tribe, subtribe | 33 | authorship differs, no match |

So of the 108 merged genera the second match can take, 2 stay duplicated that the name alone would have caught.

The base release COL26.11 (317005) shows what the evidence guards against. It has 135 such genera. Seven are real
genera next to a family group name of another family or order, each missing an authorship on one side, which a merge
would have taken for that name, dropping the genus and attaching its species there: the clearwing moth genera
*Melittina* Le Cerf, 1917 and *Halictina* Bartsch, 2016 next to the bee subtribes *Melittina* and *Halictina*, the
ostracod *Bolbina* Henningsmoen, 1953 and the cockroach *Pseudomantina* Sendi & Vršanský, 2021 next to mantis
subtribes, the psyllid *Allophorina* next to the tachinid tribe *Allophorina* Dupuis, 1949, the moth *Ephemeroidea*
Hampson, 1893 next to the mayfly superfamily and the limpet genus *Patelloidea* next to the superfamily *Patelloidea*
Rafinesque, 1815.

## Not done

- The suffix alone never stops a name. 16,898 usages of 317037 are flagged, 12,243 of them genera, mostly real genera
  ending in the zoological subtribe and tribe suffixes `-ina` and `-ini`.
- The matched name is not updated from the wrongly ranked record. Its authorship or references might add to it, but
  the record's own rank already shows it is not reliable.
- The suffixes per code are the ones of name-parser-api `RankUtils.SUFFICES_RANK_MAP`, unchanged. Without a code only
  suffixes longer than four letters that mean the same rank in every code count.

## Outcome

`SectorSyncMergeIT[suffixrank]` merges the four kinds of names: both ZooBank genera and the synonym genus snap to the
project names, while the genus *Carina*, whose ending is that of a zoological subtribe, is still created as there is no
subtribe *Carina*. Before the change all three names were created again.
Since 2026-12-04 it also has a genus *Lamiini* Latreille, 1825 and ZooBank's *Bidessini* Sharp, 1880 snapping to the
tribes, the first without authorship in the same family, the second with an equal one, while the genus *Melittina* Le
Cerf, 1917 of Sesiidae and ZooBank's *Plectoderini* without authorship are created next to the subtribe and tribe. The
genus *Corixoidea* snaps to the superfamily of its order Hemiptera, while the moth genus *Ephemeroidea* Hampson, 1893 is
created next to the mayfly superfamily.
