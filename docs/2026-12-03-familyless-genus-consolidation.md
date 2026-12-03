# Subfamilies, tribes and genera outside any family are consolidated too

Date: 2026-12-03
Status: implemented on master, not yet deployed.

## Problem

COL26.11 XR (317037) has *Trichobius johnsonae* Wenzel, 1966 (`7D2FK`, Systema Dipterorum in the base release) and the
misspelt *Trichobius jonhsonae* Wenzel, 1966 (`TMXGK`, merged from TAXREF) both accepted in the genus `BYS2D`. The
pair is a textbook case for both passes of the homotypic consolidation: the same rank, the identical authorship and a
single transposition, `nh`/`hn`. The two sources differ in priority too.

Neither pass ever looked at it. `HomotypicConsolidator.entireDataset()` built one group per accepted family, and both
the homotypic and the misspelling pass only walk the names of a group. Systema Dipterorum places *Trichobius* directly
in Diptera and COL keeps Streblidae as a synonym, so the genus belongs to no family. `XRELEASE.md` said as much: names
outside any family are never grouped. In 317037, Diptera alone holds 72 genera directly under the order, with 371
children, 75 of them in *Trichobius*.

`HomotypicConsolidationJob` with a root taxon had the same gap. It collected the families below the root, so a genus
or tribe as the root consolidated nothing at all.

## Decision

A consolidation group is an accepted family, or else the highest accepted taxon ranked between family and genus with
no family above it: a subfamily, tribe or genus. `NameUsageMapper.consolidationGroups` finds them walking down the
accepted tree, from all roots or from the given taxon, and stopping at the first usage ranked from `FAMILY` down to
`GENUS`. That rules out overlapping groups, which parallel tasks would otherwise consolidate twice. The walk passes
through unranked placeholders and BOLD BINs. Only accepted and provisionally accepted usages count: bare names have no
parent and would otherwise be roots of their own.

`SUPRAGENERIC_NAME` sits between `INFRATRIBE` and `SUPERGENUS` in the rank enum, but it stands for a name of any rank
above the genus, often a clade above the family. Stopping there would turn a whole clade into one group with its
families nested inside, so the walk passes through it like an unranked name.

A family-less tribe or subfamily as the group, rather than each of its genera, still finds homotypy across its
genera, as a family group does. Only a family-less genus is limited to its own names.

`entireDataset()` and the job's root taxon variant both take their groups from it, so a root ranked from family down to
genus is a single group, also inside a family, and a higher root yields the groups below it.

## Not done

- Species placed directly in a higher taxon without any genus (320 in Diptera, mostly fossils) still belong to no
  group. They have no genus to group by, and their higher taxon also holds families, which already form their own
  groups.
- A family-less subgenus is no group either: its species are left ungrouped like species without a genus.
- Grouping the order itself with its families excluded would cover the genus-less species too, but needs a traversal
  that prunes families, for little gain.

## Outcome

`HomotypicConsolidatorFamilylessIT` holds the *Trichobius* pair. The homotypic pass catches it, as both epithets fall
into one orthographic variant key, and the misspelling pass catches *T. tugesii* next to *T. dugesii*, whose initials
differ. Before the change both stayed accepted. A family-less tribe holds *Strebla phyllostomatis* Perty, 1833 and
*Aspidoptera phyllostomatis* (Perty, 1833) of two of its genera, which only a tribe group relates, and a genus below a
`SUPRAGENERIC_NAME` is a group of its own.

A first version stopped at families and genera only, so a family-less tribe split into one group per genus. Review
widened it to any rank between family and genus before it was pushed.
