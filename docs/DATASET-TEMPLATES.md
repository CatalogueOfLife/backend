# Dataset templates
Projects offer various [template options](https://www.checklistbank.org/catalogue/3/options) to build a title or citation for a release.
The templates can include lower case variables in curly brackets, e.g `{editors} ({date})`.

## Variables
In general all dataset properties are allowed as variables:

 - key
 - sourceKey
 - private
 - type
 - origin
 - attempt # incremental int for imports & releases
 - imported
 - deleted
 - gbifKey
 - gbifPublisherKey
 - size
 - notes
 - doi
 - identifier
 - title
 - alias
 - description
 - issued
 - version
 - issn
 - contact
 - creator
 - editor
 - publisher
 - contributor
 - geographicScope
 - taxonomicScope
 - temporalScope
 - confidence
 - completeness
 - license
 - url
 - logo
 - source

In addition the current `{date}` is supported.
Nested properties are reached with a dot, e.g. `{issued.year}`; a missing intermediate value renders as an empty string.

## Release metadata
The release config of a project (`metadata` section, release or extended release config URL in the project settings)
takes templates for the new release's `alias`, `title`, `version` and `description`.
Plain variables refer to the new release itself, which at that point has no alias yet.
The project is available as `proj`, e.g. `{proj.alias}`, and an extended release's base release as `base`, e.g. `{base.version}`.

### Release metrics
The description can also quote the import metrics of the new release as `metrics`, with the same properties as
`/dataset/{key}/import/{attempt}`. Count maps are reached by their key, the constant name in any case with an
underscore for a space: `{metrics.taxaByRankCount.species}`, `{metrics.usagesByStatusCount.provisionally_accepted}`.
A key without an entry counts as 0, a misspelled constant fails the release before it starts.
The metrics exist only once the release data is complete, so the description is rendered a second time at that point.
Alias, title and version are rendered when the release starts and see every count as 0 or empty.

Numbers take a [DecimalFormat](https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/text/DecimalFormat.html)
pattern after a comma, with english separators: `{metrics.taxaByRankCount.species,#,##0}` renders `2,506,191`.

Useful numbers for a COL release:

| Number | Variable |
|---|---|
| accepted species (accepted and provisionally accepted, without BINs and SHs) | `{metrics.taxaByRankCount.species}` |
| BINs and SHs, molecular identifiers | `{metrics.namesByTypeCount.identifier}` |
| accepted taxa, all ranks | `{metrics.taxonCount}` |
| synonyms | `{metrics.synonymCount}` |
| names merged by an extended release, taxa and synonyms | `{metrics.mergedUsagesCount}` |
| taxa merged by an extended release, by rank | `{metrics.mergedTaxaByRankCount.species}` |
| source datasets of an extended release's merge sectors | `{mergeSources}` |
| source datasets of the base release | `{baseSources}` |
| both | `{allSources}` |

`baseSources`, `mergeSources` and `allSources` exist in extended releases only.

Without a configured template a release uses:

 - alias: `{proj.aliasOrTitle}-{date}`, i.e. the project alias or, if it has none, its title, followed by the ISO date
 - version: `{date}`
 - title and description: copied from the project
All dates are formatted as ISO dates by default, but you can also give a custom date format to the template
that follows after the variable and a comma inside the brackets, e.g. `{created,YYYY}` will render the date the dataset record was created 
in ChecklistBank as a 4 digit year.
 [All patterns from the java DateTimeFormatter](https://docs.oracle.com/javase/8/docs/api/java/time/format/DateTimeFormatter.html#patterns) are supported.
 
## Examples of classic COL templates

 - Release Title Template: `Catalogue of Life - {date,MMMM yyyy}`
 - Release Alias Template: `COL{date,yy.M}`
 - Release Citation Template: `{editors} ({date,yyyy}). Species 2000 & ITIS Catalogue of Life, {date,ddd MMMM yyyy}. Digital resource at www.catalogueoflife.org. Species 2000: Naturalis, Leiden, the Netherlands. ISSN 2405-8858.`
 - Release Source Citation Template: `{editorsOrAuthors} ({project.issued,yyyy}). {alias}: {title} (version {version}). In: {project.title}`