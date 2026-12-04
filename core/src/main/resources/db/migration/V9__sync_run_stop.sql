-- Stopping a running sync. The dashboard or the MCP server sets stop_requested_at; whichever process runs the sync
-- checks it before each step (one post, one day) and ends the run as STOPPED. It lives in the table because the
-- sync may run in the other process. stop_requested_by: ui or mcp.
ALTER TABLE sync_run ADD COLUMN stop_requested_at TIMESTAMPTZ;
ALTER TABLE sync_run ADD COLUMN stop_requested_by VARCHAR(32);
