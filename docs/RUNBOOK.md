| Paste a token: "Cannot parse access token" under Instagram Login | The token starts with `EAA`, so it is a Facebook token. Choose Facebook Login. |
| Paste a token: "No Instagram professional account is linked to a Facebook Page this token can see" | The token can't see any Page with a linked Instagram account. In Graph API Explorer, regenerate it and tick the Page (Edit previous settings). For a token from the Unified Login page (a system user token), also enter the Instagram account ID (META_CONNECT_GUIDE "Alternative"). |
# PageLens Runbook

First-time install: [SETUP.md](SETUP.md). All commands run from the repo root with `JAVA_HOME` pointing to JDK 21.

## Build and test

```
./mvnw verify                                  # full build + all tests
./mvnw -pl core test                           # one module
./mvnw -pl core test -Dtest=FlywayMigrationTest                       # one test class
./mvnw -pl core test -Dtest=FlywayMigrationTest#baselineCreatesAllCoreTables   # one test method
./mvnw -pl app-web -am test -Dtest=PageLensWebApplicationTest -Dsurefire.failIfNoSpecifiedTests=false  # app test, rebuilding core first
```

Integration tests start a throwaway `postgres:17-alpine` container and a fake Graph API (`FakeGraphApi`, JSON fixtures in `core/src/test/resources/fixtures/graph`). When Docker isn't running they are **skipped** (reported as "Skipped" in the summary), so check the skip count before trusting a green build.

## Frontend

```
cd frontend
npm run dev        # http://localhost:5173 with hot reload; proxies /api, /auth, /actuator to :8015
npm run build      # type-check + build into app-web/src/main/resources/static (git-ignored)
npm run gen:api    # regenerate src/api/schema.d.ts from app-web/target/openapi.json
```

`app-web/target/openapi.json` is written by `PageLensWebApplicationTest#exportsOpenApiSpec`, so after changing a controller or DTO run `./mvnw -pl app-web -am test` and then `npm run gen:api`. The type-check step catches any frontend code that no longer matches. In dev mode the Spring app must be running too. Log in via the Vite URL: the session cookie is proxied.

## Start and stop

| What | Start | Stop |
|---|---|---|
| Dashboard / REST API / scheduler / backups | `PageLens.bat` (Windows, double-click: starts it and opens the browser once it's up; if it's already running, only opens the browser), `scripts/pagelens-web.cmd` or `scripts/pagelens-web.sh` (or `java -jar app-web/target/pagelens-web.jar`). Rebuild the frontend first if it changed. | Ctrl+C |
| MCP server | Launched by Claude (SETUP.md §8). It runs while the Claude session is open. | Claude closes stdin; the server finishes in-flight calls (max 15 s) and exits |

The dashboard listens on `http://127.0.0.1:8015` only. Only app-web runs scheduled syncs. A sync left `RUNNING` by a crashed process is marked `FAILED` after 2 hours.

**Running on another machine:** jars and `.env` are not in git. After a build, run `scripts/make-dist.cmd` (double-click). It writes `dist/PageLens-<date>.zip` holding only `PageLens.bat`, `.env.example`, the launch scripts, `scripts/db/create-schema.sql`, both jars, SETUP.md and RUNBOOK.md, and warns if source changed after the jars were built. It never packs `.env`. On the target machine you need Java 21+ and PostgreSQL (new schema via `create-schema.sql`, or a restored backup). Copy `.env` privately and fix its paths. Use the same `PAGELENS_ENCRYPTION_KEY` if the data is yours, or the stored tokens can't be decrypted. Run only one app-web per database.

- Health: `curl http://127.0.0.1:8015/actuator/health`
- API docs (logged in): `http://127.0.0.1:8015/swagger-ui.html`

## Syncing

- **Sync now**: Accounts page, or `POST /api/accounts/{id}/sync?job=FULL|BACKFILL|STORIES|INSIGHTS|COMMENTS`. One run per account at a time, across processes (409 if one is running). While it runs, the account card shows a progress bar (phase and done/total, from `sync_run.progress_*`).
- **Stop**: while a sync runs, Sync now becomes **Stop** (`POST /api/accounts/{id}/sync/stop`; MCP `stop_sync`). It sets `sync_run.stop_requested_at`; the process running the sync checks it before each step (one post, one day, one media download) and ends the run as `STOPPED`, keeping what it fetched (`error_message` says who stopped it and where). It works for any job and either process; a STOPPED run doesn't count as a sync for "last synced". Running INSIGHTS or COMMENTS again continues with the posts least recently updated. Windsor syncs can't be stopped part-way.
- **FULL** (scheduled, `PAGELENS_SYNC_CRON`): profile + follower snapshot, new posts, insights for posts < 7 days (and up to 25 stale older posts), comments for posts < 14 days, the last 3 days of account metrics, audience once a day.
- **BACKFILL**: every post Meta returns (max 10K), insights for up to 500 posts without any, 90 days of account metrics. A new account's first FULL sync behaves like this automatically.
- **INSIGHTS** (Accounts → **Refresh insights**): insights of every post, up to 500 per run, least recently refreshed first; nothing else. Use it after adding a metric to `instagram-metrics.yml`, since FULL only refreshes recent posts plus 25 stale older ones.
- **COMMENTS** (Accounts → **Refresh comments**): comments and replies of every post that has comments, up to 500 per run, least recently fetched first. FULL only fetches comments for posts < 14 days (`pagelens.sync.comment-days`).
- **One post**: Posts row replay icon or Post detail → **Refresh** (`POST /api/posts/{id}/refresh`): details, insights and comments of that post, right away; works during a sync. Post detail → Comments → **Refresh comments** fetches only its comments (`POST /api/posts/{id}/comments/refresh`).
- **STORIES** (`PAGELENS_STORIES_CRON`, every 3 h): live stories and their insights. Shows `SKIPPED` if Meta refuses the stories edge for the account (expected for some Instagram Login accounts).
- Run outcomes: `SUCCEEDED`, `PARTIAL` (some steps failed; see the error text), `FAILED` (token invalid, rate-limited, or crashed), `SKIPPED`.
- **Media cache** (last step of FULL; also in STORIES while stories are live). It keeps local copies of the latest posts (Settings → Media cache, default 50 per account): photos, video covers, a frame at each scene change (a frame that lands on a fade to black is retaken up to 3 s later), and every carousel item. One Graph call per post for fresh links; the files come from Meta's CDN.
  - 20 posts per run, so a large account fills in over several syncs. Raising "latest posts" fills in older ones the same way.
  - Post states: `CACHED`, `PARTIAL` (e.g. Meta withheld a video with copyrighted audio, or ffmpeg is missing: cover only), `UNAVAILABLE` (post deleted), `FAILED` (retried at most 3 times; Settings → Media cache → **Retry failed** resets them).
  - Without ffmpeg (`PAGELENS_FFMPEG_DIR`, or on PATH) videos keep their cover only, and app.log warns once per run.
  - "media cache full" in a run's errors: the folder reached `PAGELENS_MEDIA_MAX_GB`. Raise it or delete the folder: it is a cache, and the next syncs re-download what Meta still serves.

### Read-only sources (no Meta app; see docs/META_ACCESS.md)

- **Windsor.ai accounts** (`WINDSOR`).
  - Setup: set `WINDSOR_API_KEY` in `.env`, restart app-web, then Accounts → **Add from Windsor.ai**. The Instagram account must already be connected inside your Windsor.ai workspace.
  - **FULL** and **BACKFILL** run the same way. They re-fetch posts published in the last `PAGELENS_WINDSOR_HISTORY_DAYS` days (with fresh insight snapshots) and their comments. They also fetch daily metrics (the full window on the first sync, then the usual 3-day lookback), the profile and followers, and the audience once a day. **STORIES** fetches live stories.
  - Insights of posts older than the window stop updating. Their stored history stays.
  - Each sync is about 10 Windsor requests. Windsor allows 10,000 a day.
  - `FAILED` with "Windsor rejected the API key" means the key in `.env` is wrong or revoked.
- **Imported accounts** (`IMPORT`).
  - Accounts → **Import CSV**, using Meta Business Suite → Insights → Content → Export data → Instagram → Posts or Stories, as CSV.
  - Sync now is disabled for them, and the scheduler skips them. Import a newer export to update them.
  - Each import adds a snapshot dated at import time.
  - If the file has no "Account ID" column, pick the account in the dialog.
- Both are read-only. Comment moderation and publishing need an Instagram Login or Facebook Login account.

## MCP server

- **Tools:** 14 read tools plus `sync_now` and `stop_sync` (and 4 write tools when enabled, see below). Read tools answer from the local database only and never call Instagram. `sync_now` starts a background sync inside the MCP process (`triggered_by = mcp`, audited as `sync.start`); `stop_sync` stops any running sync of the account (audited as `sync.stop`). If Claude closes the session mid-sync, the run is abandoned and later marked `FAILED`.
- **Resources and prompts:** resources `pagelens://glossary/metrics` and `pagelens://accounts`; prompts `weekly_performance_review` and `visual_analysis` (arguments `account`, `period`, `metric`, `count` 1-5: compares how the top and bottom posts look using `get_post_media`, then relates visual features to the metric).
- **Owner control (dashboard → MCP):** switch tools off, pause all of them, hide accounts from Claude, cap syncs per day and posts per answer. Stored in `app_setting` (`mcp.*`) and read by the MCP server on every call, so no restart is needed. The page can only narrow the config: sync and write tools still need their env switches. The table `mcp_call` logs every call (safe arguments only) for the page's Activity log; rows older than 90 days are deleted when the MCP server starts. The MCP server records which tools its config allows when it starts (`mcp.runtime.*`); until it has started once with this version, the page shows write tools as locked (unknown).
- **Logs:** every tool call is logged as `MCP tool <name> ok in N ms` with its own `mcp-…` correlation id, in the shared `app.log` and on stderr. Claude Desktop also keeps the server's stderr in its own MCP log (Settings → Developer).
- **Manual check** without Claude: pipe JSON-RPC lines into the launcher and read stdout. Every stdout line must be a JSON-RPC message:
  ```
  printf '%s\n' '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"check","version":"1"}}}' \
    '{"jsonrpc":"2.0","method":"notifications/initialized"}' \
    '{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"list_accounts","arguments":{}}}' \
    | PAGELENS_JAVA="/c/Program Files/Java/jdk-21/bin/java" sh scripts/pagelens-mcp.sh
  ```
- **`get_post_media`** returns a post's cached images (photo, cover, video frames, carousel items) as image content, read from the media cache folder. The launch scripts point `PAGELENS_MEDIA_DIR` at the repo's `media-cache/`. If Claude starts the jar directly, set it to that absolute path too, or the MCP process looks in its own working directory and reports posts as not cached.
- Bad tool input (an unknown metric or account) comes back as a tool error listing the valid values, so Claude can correct itself.
- **Write tools** (`reply_to_comment`, `hide_comment`, `publish_post`, `get_publish_status`) appear only when the MCP process has both `PAGELENS_WRITE_ACTIONS_ENABLED=true` and `PAGELENS_MCP_WRITE_TOOLS=true`. They default to `dry_run=true`. Claude can publish from public URLs only, not local uploads.

## Write actions

- **Switch:** `PAGELENS_WRITE_ACTIONS_ENABLED` (default `false`, read at startup). When off, every write returns 403 / a tool error and is audited as `disabled`. Dry runs still work and say why they'd fail. `GET /api/write-status` shows the state.
- **Comments:** reply (top-level threads only; Instagram attaches replies-to-replies to the thread), hide/unhide, delete (permanent, including its replies). Comment text is never logged or audited, only its length.
- **Publishing:** `POST /api/publish` (with `dryRun`) → job → `GET /api/publish/{id}/status`. The job steps are:
  1. `QUEUED`
  2. `CREATING`: containers are created and their ids stored at once.
  3. `PROCESSING`: the container status is polled, starting at 2 s and backing off to once a minute.
  4. `PUBLISHING`
  5. `PUBLISHED`, or `FAILED` with the reason.
- **Never double-posts:**
  - One job per idempotency key (the dashboard sends a fresh key per Publish click; Claude's default key is a hash of the content).
  - Write calls are never auto-retried.
  - Before and after `media_publish`, Instagram's container status decides whether the post went out.
- **Retry** (Publish page, or `POST /api/publish/{id}/retry`) reuses the container while Instagram still has it (containers expire after 24 h).
- **Interrupted jobs:** if app-web stopped mid-publish, the scheduler resolves the job within about 10 minutes of restart. If Instagram says the container was published, the job becomes `PUBLISHED`. Otherwise it becomes `FAILED`, so you can check Instagram and retry. PageLens never re-publishes on its own.
- **Uploads:** local videos are staged in `PAGELENS_UPLOAD_DIR` (default `data/uploads`, git-ignored) and deleted after a successful publish. Files left behind by failed jobs can be deleted by hand.
- **Quota:** `GET /api/publish/quota?accountId=` shows usage of Instagram's 50 posts per 24 h.

## Logs

All under `PAGELENS_LOG_DIR` (default `./logs`). JSON lines, rotated daily or at 20 MB, gzip-compressed.

| File | Content | Kept |
|---|---|---|
| `app.log` | everything | 14 days |
| `api-calls.log` | one line per Instagram API call (logger `pagelens.api-calls`) | 30 days |
| `audit.log` | every state-changing action, e.g. connect and disconnect (logger `pagelens.audit`) | 90 days |

The same information is in the database (`api_call_log`, `audit_log`, `sync_run`) and on the dashboard's **Logs** page. Click a correlation id there to see every line from that request or sync run. Access tokens and secrets are masked (`access_token=***`) before anything is logged or stored. Comment text is never logged.

The **Meta API** page (`/meta-api`) lists every Graph API endpoint PageLens calls, with its calls and failures in the last 30 days from `api_call_log` (matched by method and path, numeric ids as `{id}`). It also lists the Facebook Login endpoints PageLens does not use yet. To add or change an entry, edit `core/src/main/resources/meta-api-catalog.json`: a used entry needs `logPath`, and `ApiCatalogTest` checks the file.

Every line from one request, sync run or MCP call shares a `correlationId`. HTTP responses return it in the `X-Correlation-Id` header.

Change a log level at runtime (web app):

```
curl -X POST http://127.0.0.1:8015/actuator/loggers/com.pagelens -H "Content-Type: application/json" -d '{"configuredLevel":"DEBUG"}'
```

The MCP process logs to **stderr and the log files only**. stdout is the MCP protocol channel.

## Troubleshooting

| Symptom | Fix |
|---|---|
| Build fails with "PageLens needs JDK 21+" | Set `JAVA_HOME` to JDK 21 (see SETUP.md). |
| `Connection to localhost:5432 refused` | Start PostgreSQL (Windows: Services → `postgresql-x64-17` → Start). |
| `password authentication failed for user "pagelens"` | `.env` password doesn't match the DB role. Fix with `ALTER ROLE pagelens PASSWORD '...'`. |
| `permission denied for schema pagelens` / `schema "pagelens" does not exist` | Run `scripts/db/create-schema.sql` as `postgres` (SETUP.md §2). |
| "Meta for Developers is not available in this location" | Regional block. Use a read-only source instead (Windsor.ai or CSV import); see docs/META_ACCESS.md. |
| Windsor sync `PARTIAL` with `HTTP 400` on a step | Windsor refused that field combination. Note the step and error and report it, so the field list in `WindsorMapper` can be adjusted. |
| CSV import says there is no "Post ID" column | Wrong export. Use Insights → **Content** → Export data, not the overview or audience export. |
| Flyway `Validate failed: Migrations have failed validation` | A migration that already ran was edited. Never edit an applied migration; add a new `V<n>__*.sql`. |
| Integration tests show as skipped | Start Docker Desktop. |
| app-web won't start: `PAGELENS_WEB_PASSWORD_HASH is missing` | Generate it with `--hash-password` (SETUP.md §5). |
| `PAGELENS_ENCRYPTION_KEY is not set` when connecting | Add the key to `.env` (SETUP.md §4 step 10) and restart. |
| `Stored token could not be decrypted` | The encryption key changed. Restore the old key, or reconnect every account. |
| Account shows **Needs reconnect** | Meta rejected the token (expired or revoked). Reconnect from Accounts. Synced data is kept. |
| OAuth returns `redirect_uri` / URL-blocked error | The redirect URI isn't registered exactly as `PAGELENS_OAUTH_REDIRECT_URI`, or Meta refuses `http://localhost`. Use **Paste a token** instead. |
| Sync `FAILED: rate limited` | Meta's budget is used up. Calls pause until the time Meta gives (see Logs → API calls). Don't retry repeatedly: failed calls count too. |
| Metrics show `—` | Instagram didn't return them (hidden counts, under 100 followers, a metric that isn't supported for the format, or a story with fewer than 5 viewers). PageLens never stores these as 0. |
| Dashboard shows "has not been built" | `cd frontend && npm run build`, then repackage. |
| Claude shows the pagelens server as failed | Usually the wrong Java (it must be JDK 21; give the full path) or a missing `PAGELENS_ENV_FILE` (database login fails). Check the server's stderr in Claude's MCP log, or `logs/app.log`. |
| Claude says the data is stale | Is app-web running? Only app-web runs scheduled syncs. Use `get_sync_status`, or ask Claude to call `sync_now`. |
| Write buttons are greyed out / 403 "Write actions are disabled" | Set `PAGELENS_WRITE_ACTIONS_ENABLED=true` in `.env` and restart. For Claude, also set the MCP env vars (SETUP.md §9). |
| "connected without the publishing permission" | Reconnect the account; Phase 3 added the publish scope to the login request. |
| Publish fails "Instagram could not process the media" | The file format is wrong. JPEG only for images; MP4/MOV with H.264/HEVC video and AAC audio, 3 s–15 min (stories 3–60 s). |
| Publish fails with an "is a local/private address" or HTTP 4xx check | Instagram must download the media itself: put it on a public https server (or upload a video file, Facebook Login accounts only). |
| Job stuck in PROCESSING | Large videos can take minutes. After the timeout the job fails with "still processing"; Retry later reuses the same container. |
| Analysis says "smallSample" everywhere | Too few posts in the period. Widen it (`period=all`), or wait for more history. |
| Backup fails "pg_dump not found" | Install the PostgreSQL client tools, or set `PAGELENS_PG_DUMP` to the full path of `pg_dump`(`.exe`). |
| Backup fails "server version mismatch" | `pg_dump` must be the same major version as the server, or newer. Point `PAGELENS_PG_DUMP` at the matching one. |
| A commit is blocked by "possible secret" | Move the value into `.env` (git-ignored). For a deliberate test value, add `pagelens:allow-secret` on that line. |

## Backup / restore

**Backups.**
- Nightly at `PAGELENS_BACKUP_CRON` (03:15), app-web runs `pg_dump --format custom --schema pagelens` into `PAGELENS_BACKUP_DIR` (default `backups/`, git-ignored) as `pagelens-YYYYMMDD-HHMMSS.dump`. Times are UTC.
- Retention deletes dumps older than `PAGELENS_BACKUP_KEEP_DAYS` (14) and always keeps the newest three.
- Every run is recorded (Settings → Backups, `GET /api/backups`) and audited.
- A failed backup, or none in 48 h, raises an alert.
- **Back up now:** Settings, or `POST /api/backups`.
- The dump contains data only. **`PAGELENS_ENCRYPTION_KEY` is not in it.** Keep the key separately: without it the restored tokens can't be decrypted, and every account must be reconnected.

**Restore.** The test suite runs this exact procedure on every build.
1. Stop app-web (Ctrl+C) and close Claude sessions, so nothing writes during the restore.
2. Restore the chosen dump into the `pagelens` schema:
   ```
   # Git Bash / macOS / Linux
   PGPASSWORD='<pagelens db password>' pg_restore --host localhost --port 5432 --username pagelens --dbname postgres \
     --clean --if-exists --no-owner --schema pagelens backups/pagelens-YYYYMMDD-HHMMSS.dump

   # PowerShell
   $env:PGPASSWORD = '<pagelens db password>'
   & "C:\Program Files\PostgreSQL\17\bin\pg_restore.exe" --host localhost --port 5432 --username pagelens --dbname postgres `
     --clean --if-exists --no-owner --schema pagelens backups\pagelens-YYYYMMDD-HHMMSS.dump
   Remove-Item Env:PGPASSWORD
   ```
   `--clean --if-exists` drops and recreates the PageLens tables only. Other schemas in the `postgres` database are untouched.
3. Make sure `.env` has the same `PAGELENS_ENCRYPTION_KEY` as when the backup was taken.
4. Start app-web. Flyway applies any migrations newer than the backup, and the next sync fills in data since the backup.

To inspect a dump without restoring it: `pg_restore --list backups/<file>.dump`.

## Alerts

Shown as the bell in the header, on the Overview page, on each account card, and in Claude's `get_sync_status`. Counts appear in `/actuator/health` → `pagelens` when logged in. They're computed from local state on demand:

| Kind | Severity | Means / do |
|---|---|---|
| `needs_reconnect`, `token_invalid` | critical | Instagram rejected the token. Reconnect the account. |
| `sync_failed_twice` | critical | The last two full syncs failed. Read the error in Logs → Sync runs. |
| `token_expiring` | warning | Expires within 7 days. Facebook Login: reconnect. Instagram Login: refreshes automatically, so reconnect only if this persists. |
| `data_stale` | warning | No successful sync for 48 h. Is app-web running? |
| `backup_failed`, `backup_stale` | warning | See Settings → Backups. Usually `pg_dump` is missing (set `PAGELENS_PG_DUMP`). |
| `publish_failed` | warning | A publish job failed in the last 24 h. Open Publish to retry. |
| `rate_limited` | info | Instagram's budget is used up. Syncs resume by themselves. |
| `backups_disabled` | info | `PAGELENS_BACKUP_ENABLED=false`. |

## Export and purge

- **Export** (Settings → Export, or the API):
  - `GET /api/export/posts.csv|posts.json|daily.csv?accountId=&period=` (default: all time).
  - CSV is UTF-8 with a BOM (Excel-safe for Farsi and Armenian), and formula-like cells are neutralised.
  - Empty means "not returned by Instagram".
- **Purge** (Settings → Purge, or `POST /api/accounts/{id}/purge?confirm=<username>`):
  - Deletes all synced data for one account but keeps it connected; the next sync rebuilds it from Instagram.
  - It's audited, and nothing changes on Instagram.
  - Both purge and disconnect also delete the account's media cache folder.
  - Disconnect (Accounts page) removes the account and token as well.

## Media cache folder

- `media-cache/<account id>/<instagram media id>/`: `image.jpg`, `cover.jpg`, `frame-N.jpg`, `item-N/` for carousels, and `video.mp4` when the original video was kept by hand. Metadata is in the `media_asset` table. Post detail shows each post's folder and video path, with a copy button. Clicking a cached image opens a popup viewer (previous/next, ← →). Previous/Next at the top steps through posts in the Posts table's order.
- **Manual actions** (Posts page, Media column; Post detail):
  - **Cache / Re-cache** (cloud or refresh icon): fetches the post now, whatever its age or the "latest N" setting. One Graph call, then CDN downloads. A re-cache replaces images and frames; a kept video stays.
  - **Keep original video** (video icon, video posts only): downloads the MP4 next to the frames. It counts toward the size cap (`PAGELENS_MEDIA_MAX_GB`) and the per-file limit (`max-file-mb`, 200 MB). Disabled when Meta withholds the video (badge "Video withheld", usually copyrighted audio): PageLens can't download those. Post detail plays it, offers a download, and can delete it.
  - **Attach your video** (upload icon, video posts only): upload your own copy of the video, MP4 or MOV up to 2 GB. Use it for a video Meta withholds that you downloaded yourself, or to supply the original file.
    - PageLens keeps the copy as the post's kept video, replacing any, and takes its frames. The cover stays, and the post becomes `CACHED`.
    - **Re-cache** reuses the attached copy while Meta still withholds the video, so the frames survive.
    - It needs ffmpeg, which also refuses files that aren't a readable video. It counts toward the size cap and makes no Instagram call, so it works for every account type. Audited `media-cache.attach-video`. Endpoint: `POST /api/posts/{id}/media/video/attach` (multipart `file`). Carousel items aren't supported.
  - **Delete cache** (trash icon): removes the post's files and kept video and marks it `CLEARED`, so syncs don't re-cache it until you click Cache.
  - **Cache selected:** tick posts and click it. A background queue in app-web caches them one at a time; the toolbar shows progress and a Stop button. A restart forgets the queue (each post is cached atomically, so nothing is half done). A token or rate-limit error stops the queue.
  - Badges: one status badge (Cached, Partial, Video withheld, Failed, Gone, Cleared, Next sync = within the latest N, Not cached = older than that), then what is stored (images, covers, frames, video size). Hover for details. The "Any media" filter selects by these states.
  - Every action is audited (`media-cache.*`). A manual action and a sync never work on the same post at once.
- **Not in the nightly backup.** To keep it, copy the folder together with a database backup. It can't always be rebuilt: deleted posts and expired stories are gone from Meta.
- Safe to delete as a whole while app-web is stopped. Then run `UPDATE media SET cache_status = NULL; DELETE FROM media_asset;` (this also forgets kept videos and CLEARED marks) in the `pagelens` schema so the next syncs re-cache.

## Test coverage

`./mvnw verify` writes a JaCoCo report per module to `<module>/target/site/jacoco/index.html`. The build fails if a module drops below **70 % line coverage**. If Docker is down, the integration tests skip and coverage falls; then run `./mvnw verify -Djacoco.haltOnFailure=false` for a report without the gate, but don't trust that build.
