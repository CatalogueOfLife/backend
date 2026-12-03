# Last-Modified and If-Modified-Since for the dataset archive and metadata

Date: 2026-12-03
Status: implemented on `feat/last-modified`, not deployed.

## Intent
Crawlers poll `/dataset/{key}/archive.zip` and `/dataset/{key}.xml`. GBIF's crawler polls them most: they are the data
and EML endpoints of the datasets ChecklistBank registers in GBIF. Until now neither endpoint sent `Last-Modified` or
honoured `If-Modified-Since`, so every poll downloaded the whole response again, and Varnish could not revalidate
either. Both endpoints now send `Last-Modified` and answer an unchanged `If-Modified-Since` with
`304 Not Modified`.

## Design
- **Shared helper:** `LastModified` (webservice `dw.jersey`) takes the latest of some `LocalDateTime`s. It reads them in
  the JVM zone, which is the zone pg `timestamp without time zone` values are written in. It hands the date to Jersey's
  `Request.evaluatePreconditions`, which:
  - compares to the second;
  - applies `If-Modified-Since` to GET and HEAD only;
  - ignores dates it cannot parse;
  - answers a failed `If-Unmodified-Since` with 412.

  A 304 never builds the full response, so it never opens the archive. `CacheControlResponseFilter` puts
  `Cache-Control` on the 304 as on a 200.
- **Archive date:** `dataset_import.finished` of the attempt whose file is served (`DatasetImportMapper.finished`), which
  is the dataset's `imported`. That attempt is the explicit `?attempt=`, else the current attempt, else the attempt of
  the `latest.archive` symlink, which is used when no import ever succeeded.
- **Unfinished attempt:** a `finished` that is still null sends no header and never answers 304.
  - `PgImport` switches `dataset.attempt` to the new attempt before the import is indexed, and `finished` is only
    written once the job ends, so for hours on a large dataset the new archive is served with no finished date.
  - Serving it in full can at worst cost one redundant download. Any earlier date, like `started`, could make a
    client that fetched the old archive during the import miss the new one.
- **Metadata date:** the latest of `created`, `modified`, `imported` and `deleted` of the dataset. It is served by a
  method of its own for EML, YAML, CSL-JSON and BibTeX, split by `@Produces` from the JSON `get()`.
  - Jersey picks the method by `Accept`, as it picked the writer before, so the default `application/json,*/*` of
    `SuffixAcceptRequestFilter` still gets JSON and a browser's `application/xml;q=0.9` still gets XML.
  - `imported` is part of the date because the import sets `version_doi` with `updateLastImport`, which does not
    touch `modified`. With `LOCK_METADATA` set, the import does not update the rest either.

## Non-goals
- **The JSON of `/dataset/{key}`:** it has no date. It carries values that change without any timestamp being touched:
  - `size`, which for a project comes from `usage_count` and moves with every edit;
  - `lastImportState`, which changes when the job of the last attempt ends.

  A date would answer 304 for a stale dataset there.
- **`/dataset/{key}/{attempt}`:** the archived metadata is left unchanged.
- **ETags.**

## Rejected alternatives
- **The file's modification time, or `dataset_import.download`, for the archive:** `DownloadUtil` sets the file's
  modification time to the `Last-Modified` the source server claimed, and `download` is that very value. Neither says
  when ChecklistBank started serving the archive.
- **One method for all formats that sets the header for some of them:** that would need the response type, which Jersey
  only settles after the method has run. The `get()` override has to keep returning `Dataset` anyway, or a second
  JSON route would appear next to the one `AbstractGlobalResource` declares.
