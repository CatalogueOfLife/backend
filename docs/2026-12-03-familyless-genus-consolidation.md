# Genera outside any family are consolidated too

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

A consolidation group is an accepted family, or else an accepted genus without a family above it.
`NameUsageMapper.consolidationGroups` finds them walking down the accepted tree, from all roots or from the given taxon,
and stopping at the first family or genus. That rules out overlapping groups, which parallel tasks would otherwise
consolidate twice. The walk passes through unranked placeholders, BOLD BINs and family-less tribes. Only accepted and
provisionally accepted usages count: bare names have no parent and would otherwise be roots of their own.

`entireDataset()` and the job's root taxon variant both take their groups from it, so a family or genus as root is a
single group and a higher root yields its families and family-less genera.

A genus group cannot detect homotypy across genera, which a family group can. For a genus with no family there is no
better container to offer.

## Not done

- Species placed directly in a higher taxon without any genus (320 in Diptera, mostly fossils) still belong to no
  group. They have no genus to group by, and their higher taxon also holds families, which already form their own
  groups.
- A family-less subfamily or tribe as its own group would allow homotypy across its genera. Stopping at any family
  group rank was rejected: a `SUPRAGENERIC_NAME` sits anywhere above the genus, so whole clades above the family would
  become one group, with their families nested inside.
- Grouping the order itself with its families excluded would cover the genus-less species too, but needs a traversal
  that prunes families, for little gain.

## Outcome

`HomotypicConsolidatorFamilylessIT` holds the *Trichobius* pair. The homotypic pass catches it, as both epithets fall
into one orthographic variant key, and the misspelling pass catches *T. tugesii* next to *T. dugesii*, whose initials
differ. Before the change both stayed accepted.
