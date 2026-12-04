-- Live progress of a running sync, for the dashboard's progress bar. Written by whichever process runs the sync
-- (app-web or the MCP server), so it lives in the table, not in memory. NULL when unknown or for older runs.
-- Phases: media (fetching the post list, no total), insights (posts being updated), comments, daily, audience,
-- media-cache.
ALTER TABLE sync_run ADD COLUMN progress_phase VARCHAR(32);
ALTER TABLE sync_run ADD COLUMN progress_done INT;
ALTER TABLE sync_run ADD COLUMN progress_total INT;
