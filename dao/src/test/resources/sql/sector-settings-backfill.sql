-- Fills sector.settings from the 15 setting columns it replaces, see dbschema.md 2026-12-04.
-- Writes them the way the app does (SectorSettingsTypeHandler): enum values in lower case with every run of
-- underscores as one space, sets without duplicates or nulls, no key for a null, an empty array or an empty string,
-- false kept. Only sectors without settings are filled, so it can run again for the sectors an old app created since.
UPDATE sector SET settings = jsonb_strip_nulls(jsonb_build_object(
  'ranks', (SELECT jsonb_agg(DISTINCT regexp_replace(lower(x::text), '_+', ' ', 'g')) FROM unnest(ranks) x WHERE x IS NOT NULL),
  'entities', (SELECT jsonb_agg(DISTINCT regexp_replace(lower(x::text), '_+', ' ', 'g')) FROM unnest(entities) x WHERE x IS NOT NULL),
  'nameTypes', (SELECT jsonb_agg(DISTINCT regexp_replace(lower(x::text), '_+', ' ', 'g')) FROM unnest(name_types) x WHERE x IS NOT NULL),
  'nameStatusExclusion', (SELECT jsonb_agg(DISTINCT regexp_replace(lower(x::text), '_+', ' ', 'g')) FROM unnest(name_status_exclusion) x WHERE x IS NOT NULL),
  'taxonomicStatusExclusion', (SELECT jsonb_agg(DISTINCT regexp_replace(lower(x::text), '_+', ' ', 'g')) FROM unnest(taxonomic_status_exclusion) x WHERE x IS NOT NULL),
  'nameFilter', nullif(name_filter, ''),
  'extinctFilter', extinct_filter,
  'copyAccordingTo', copy_according_to,
  'removeOrdinals', remove_ordinals,
  'createImplicitNames', create_implicit_names,
  'code', regexp_replace(lower(code::text), '_+', ' ', 'g'),
  'authorshipUpdate', regexp_replace(lower(authorship_update::text), '_+', ' ', 'g'),
  'issueExclusion', (SELECT jsonb_agg(DISTINCT regexp_replace(lower(x::text), '_+', ' ', 'g')) FROM unnest(issue_exclusion) x WHERE x IS NOT NULL),
  'blockedNames', (SELECT jsonb_agg(DISTINCT x) FROM unnest(blocked_names) x WHERE x IS NOT NULL),
  'blockedNamePatterns', (SELECT jsonb_agg(DISTINCT x) FROM unnest(blocked_name_patterns) x WHERE x IS NOT NULL)
))
WHERE settings = '{}'::jsonb;
