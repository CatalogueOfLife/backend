# Merges match uninomials at the rank of their suffix

Date: 2026-12-03
Status: implemented on master, not yet deployed.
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
