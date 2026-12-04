-- Reposts get their own snapshot column so the posts list can sort by them (Meta's `reposts` media metric,
-- API_NOTES "Verified 2026-12-04"). Before this, they were stored in extra_metrics JSON; copy those values over.
ALTER TABLE media_insight_snapshot ADD COLUMN reposts BIGINT;

-- One-time backfill (PostgreSQL JSON operators; extra_metrics is TEXT holding a JSON object).
UPDATE media_insight_snapshot
SET reposts = CAST(CAST(extra_metrics AS jsonb) ->> 'reposts' AS BIGINT)
WHERE extra_metrics LIKE '%"reposts"%'
  AND jsonb_typeof(CAST(extra_metrics AS jsonb) -> 'reposts') = 'number';
