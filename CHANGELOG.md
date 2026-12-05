# Changelog

## [Unreleased]

### Package for other machines (owner request, 2026-12-05)

- `scripts/make-dist.cmd` / `make-dist.ps1` pack the run-time files (launchers, both jars, schema script, `.env.example`, SETUP/RUNBOOK) into `dist/PageLens-<date>.zip`. The file list is explicit, so `.env` and local data are never included. It warns when sources are newer than the jars. `dist/` is git-ignored.

### MCP control page (owner request, 2026-12-05)

- **New dashboard page MCP** (menu, after Meta API): what Claude can do through the MCP server, the owner's control over it, and what Claude did. Changes apply to Claude's next tool call, without restarting Claude Desktop.
  - **Tools by group:** database reads (14 plus `get_publish_status`), Instagram reads (`sync_now`, `stop_sync`), Instagram writes (3). Each has an on/off switch, an access badge, and its calls, refusals or failures and last use over 30 days. Group **All on / All off** buttons and a **Pause all tools** switch.
  - **The config stays the upper limit:** sync and write tools still need their `.env` switches; the page can only turn tools off. The MCP server reports at startup which tools its config allows (`mcp.runtime.*` in `app_setting`), and the page shows the others as locked.
  - **Accounts Claude can see:** a hidden account is left out of `list_accounts` and the accounts resource; its posts, comments, publish jobs, sync runs and alerts look like they don't exist.
  - **Limits:** syncs Claude may start per day (default 5, counted from `sync_run` rows triggered by MCP, owner's time zone) and max. posts per answer (default 100; `list_posts`, top/bottom posts, per-post follower growth). Claude is told when an answer was cut (`postsCappedAt`).
  - **Activity log:** every tool call (reads too) goes to the new table `mcp_call` (`V10__mcp_call.sql`): tool, outcome (`ok`, `invalid`, `error`, `disabled`, `paused`, `hidden_account`, `limit`), detail, a summary of safe arguments only (ids and options, never reply text, captions or URLs), time taken and answer size. Kept 90 days (trimmed when the MCP server starts). Filter by tool and outcome; load older.
- How it works: settings live in `app_setting` (`mcp.*`, `core/mcp/McpControl`), read fresh by the MCP server on every call. A refused call is a tool error Claude can read. API: `GET /api/mcp`, `PUT /api/mcp/settings` (audited `mcp.settings`), `GET /api/mcp/activity`. `McpToolCatalog` (core) lists the tools for the page; an app-mcp test checks it matches what the server registers.

### Full-width pages (owner request, 2026-12-04)

- The dashboard pages and the header now use the whole window width; the 1280 px cap (which left wide blank margins on large screens) is gone. Side padding stays.
- Logs page: long logger names (e.g. Spring's nested configurer classes) wrap inside the Logger column instead of stretching the table.
- Logs page: times are in small text on one line. Posts page: an Instagram icon in each row opens the post on Instagram in a new tab, without opening Post detail.
- **Reposts:** PageLens now requests Meta's `reposts` media metric (FEED, REELS, STORY; added by Meta 2025-12-03). Stored in a new snapshot column `reposts` (migration `V7__snapshot_reposts.sql`, which also copies any values already in `extra_metrics`), so the Posts list can sort by it (`sort=reposts`, also in MCP `list_posts`). Shown on Posts and Post detail (stats, chart, history). Existing posts get it at their next insights refresh. API_NOTES "Verified 2026-12-04".
- **Compact metric tables:** Posts and the Post detail history table use icon headers (reach, views, likes, comments, shares, saves, reposts…) with the name on hover, narrower metric columns, and small one-line times.
- **Sync progress:** while a sync runs, its Sync now button shows a spinner ("Syncing…") and is disabled, and the account card shows a progress bar with the phase and counts, e.g. "Updating posts… 15% (15/101)" (posts = recent + older ones due for a refresh). Phases: post list (no total), posts, comments, daily metrics, audience, media cache, stories. Stored on the `sync_run` row (`V8__sync_run_progress.sql`: `progress_phase`, `progress_done`, `progress_total`), so syncs started from MCP show up too; `GET /api/sync-runs` returns them. The page polls every 2 s while a sync runs.
- **Refresh insights (Accounts):** a new sync type `INSIGHTS` (`POST /api/accounts/{id}/sync?job=INSIGHTS`) re-reads the insights of every post, up to 500 per run, least recently refreshed first (a second run continues). Nothing else is fetched and nothing is deleted; each post gets a new snapshot. For when Meta adds a metric (reposts, 2026-12-04): regular syncs only refresh posts from the last 7 days plus 25 older posts not refreshed for 7 days. Not offered for Windsor/CSV accounts; not exposed in MCP `sync_now`.
- **Refresh one post:** `POST /api/posts/{id}/refresh` re-reads one post now (details, insights, comments; not the media cache), synchronously and without a sync_run row. Replay icon in the Posts row action row, and a Refresh button on Post detail. 422 for read-only accounts.
- **Refresh comments:** a sync type `COMMENTS` (Accounts → **Refresh comments**, `?job=COMMENTS`) fetches the comment threads and replies of every post that has comments (0-comment posts cost no call), up to 500 per run, least recently fetched first. Post detail → Comments has **Refresh comments** for one post (`POST /api/posts/{id}/comments/refresh`) and says when a post's comments were never fetched. Regular syncs still fetch comments only for posts from the last 14 days (`pagelens.sync.comment-days`, PageLens's own limit; Meta has none).
- **Stop a sync:** while a sync runs, the account card's Sync now button becomes **Stop** (`POST /api/accounts/{id}/sync/stop`, MCP tool `stop_sync`). The run stops after the post it is on and ends as the new status `STOPPED`, keeping what it fetched; its message says who stopped it and at which step (e.g. "comments at 120/272"). Works for every job and for runs started by either process: the request is stored in `sync_run.stop_requested_at` (`V9__sync_run_stop.sql`) and checked before each step. No Pause (owner agreed): a paused run would block scheduled syncs, and running INSIGHTS or COMMENTS again continues where it stopped.
- **Account picker shows the avatar:** the account selector (Overview, Posts, Analysis, Audience, Publish, Settings) shows each account's profile picture next to its name, falling back to the first letter when there is none or the signed Meta link has expired.
- **Logo** (owner's artwork): the dashboard header and the login page show the PageLens logo instead of the chart icon, and the browser tab uses its favicon.
  - Source files live in `assets/` at the project root. The owner added them as `media/`; renamed because "media" already means Instagram posts in PageLens.
  - Copies used by the app: `frontend/src/assets/logo.png` (240 px) and `frontend/public/favicon.ico` (multi-size).
- **`PageLens.bat`** (owner request): a double-click launcher in the project folder.
  - It starts PageLens through `scripts/pagelens-web.cmd` and opens the dashboard in the default browser once `/actuator/health` answers. It checks every second and gives up after 2 minutes.
  - If PageLens is already running, it only opens the browser.
  - The port comes from `PAGELENS_WEB_PORT` (environment or `.env`), otherwise 8015. Closing the window stops PageLens.
- **Dashboard port 8015** (owner request; 8080 clashed with other local servers): the default `PAGELENS_WEB_PORT` and the default OAuth redirect (`http://localhost:8015/auth/callback`) changed. The Vite dev proxy, the launch scripts, `.env.example` and the docs were updated too.
  - Connecting through the Meta login button needs `http://localhost:8015/auth/callback` in the app's Valid OAuth Redirect URIs. Pasted tokens don't use the redirect.
  - `.env` can still override both settings.
- **Post detail: Previous / Next** (owner request):
  - Steps through posts in the Posts table's order, with its sort, filters and page size, and shows "12 of 272".
  - At a page edge it loads the neighbouring page. Back to posts then opens on that page.
  - The buttons appear only when the post was opened from the table.
  - The table's query moved into `stores/postsTable.ts` (`fetchPage`, `neighbor`).
- **Image viewer** (owner request): clicking a cached image or frame on Post detail opens it in a popup instead of a new tab.
  - The popup is 900 px wide (at most 95 % of the window) and 75 % of the window high, on a dark background.
  - Previous/next buttons and the ← → keys browse the post's images. "3 / 5" and an "Open in a new tab" link sit underneath.
  - Shared component `components/ImageViewer.vue`.
- **No more black video frames** (owner report): scene detection fires on fades and dips to black between clips, so the frame it kept there was black. A @biaynainfantmassage Reel had 2 of its 3 frames black.
  - Each frame's average brightness is now checked: per pixel the brightest of R, G and B, so saturated colours aren't mistaken for dark. Under 40 of 255 counts as dark.
  - A dark frame is retaken 0.5, 1, 1.5, 2 and 3 s later. It never goes past the next frame or the end of the video, and the frame is dropped if all tries are dark.
  - Measured on that Reel: the dips last 0.25–0.5 s (ffmpeg brightness 16–22 against about 110), and +0.5 s gave a usable frame both times (16.6 s and 34.8 s).
  - Applies to syncs, Re-cache and attached videos (`FrameExtractor.brighten`).
- **Attach your own video to a post** (owner request): a new upload icon on video posts, in the Posts row and on Post detail.
  - It's for videos Meta withholds (badge "Video withheld", usually copyrighted audio) that you downloaded yourself, or for supplying the original file. Accepts MP4 or MOV up to 2 GB.
  - PageLens stores the copy as the post's kept video, replacing any, and takes its frames with ffmpeg, replacing any. The cover stays and the post becomes Cached.
  - Re-caching a withheld post now takes its frames from the kept video, so they aren't lost.
  - Endpoint: `POST /api/posts/{id}/media/video/attach`. It makes no Instagram call and is audited as `media-cache.attach-video`. Files that aren't a readable video, image posts, and a missing ffmpeg are refused with a clear message.
  - The upload limit (`spring.servlet.multipart`) rose from 300 MB to 2 GB. Publishing still enforces Instagram's 300 MB itself (UploadStore).
- **Meta API page** (`/meta-api`, menu "Meta API"): a Swagger-style list of the Graph API endpoints PageLens calls and of those Facebook Login offers that it doesn't use yet. The list covers hashtags, business discovery, tags and mentions, collaboration, live media, shopping, oEmbed and webhooks.
  - Endpoints are grouped by area, with search and filters for status and login setup.
  - Each row expands to show host, permissions, parameters, where PageLens uses the endpoint (or what it could be used for), notes and a link to Meta's docs.
  - Used endpoints show their calls and failures in the last 30 days from `api_call_log`, matched by method and path. Paths shared by several rows, such as `GET /{id}`, are marked.
  - The catalog lives in `core/src/main/resources/meta-api-catalog.json` and is served at `GET /api/meta-api`. Entries known only from Meta's docs index are flagged as unconfirmed. See API_NOTES "Verified 2026-12-04: API catalog".
- **Accounts page:** the per-account **Posts** button is gone; open Posts from the menu and pick the account there. The Posts page now uses the same account picker (with avatars).
- **Confirm dialogs** have a standard width (30rem) instead of nearly the full screen.
- **Posts table keeps its place:** page, page size, sort, filters and scroll position survive going to a post and back (`stores/postsTable.ts`, kept until a reload; reset to page 1 when another account is selected).
- **MCP:** `sync_now` accepts `INSIGHTS` and `COMMENTS` besides `FULL` and `STORIES`; `get_post_comments` adds `commentCount` (on Instagram) and `commentsFetchedAt` (absent if never fetched).
- **Meta API usage bar:** Overview (KPI card) and each account card show the newest usage Meta reported (the highest of calls, CPU time and total time, in %), coloured at PageLens's slow-down (75 %) and stop (95 %) thresholds; hover for all three and the time of the reading. `GET /api/usage`. Not shown for Windsor/CSV accounts.
- Posts page: metric numbers are centered under their icons; the Open on Instagram icon moved into the Media cell (first in the button row, before Re-cache); captions in the table drop blank lines (Post detail shows them as written); hovering a thumbnail for 1 s shows a 240×240 preview next to it. Post detail does the same for the cover and for cached images and frames (up to 480 px, whole image). Shared as `composables/useHoverPreview.ts` + `components/HoverPreview.vue`.

### Media cache: badges, manual actions and kept videos (owner request, 2026-12-04)

- **Posts page:**
  - New **Media** column: one status badge per post (Cached, Partial, Video withheld, Failed, Gone, Cleared, Next sync, Not cached) and what is stored (images, covers, frames, kept video size). Tooltips explain each.
  - Small icon buttons per row: **Cache / Re-cache** (any post, regardless of age or the latest-N setting), **Keep original video** (video posts; disabled when Meta withholds the video), **Delete cache**.
  - **Cache selected:** checkbox column plus a background queue (one post at a time, progress and Stop in the toolbar).
  - **"Any media" filter**: Cached, Partial, Not cached, Failed, Gone, Video kept.
- **Post detail:** the same badges and buttons; the kept video plays inline (seekable), with Download and Delete video; the post's folder and the video's file path on disk, with copy buttons.
- **Kept original videos** (changes the owner decision "videos not kept", for manual use only): `video.mp4` next to the frames, counted toward the size cap, survives a re-cache, deleted on purge and disconnect. New asset kind `VIDEO` with `duration_ms` (ffprobe). Migration `V6__media_cache_video.sql`.
- **Cleared posts:** Delete cache marks a post `CLEARED`; syncs skip it until it is cached by hand.
- **Core:** `MediaCacheActions` (token, account checks, audit `media-cache.*`), new `MediaCacheService` methods (`cacheOne`, `downloadVideo`, `clear`, `deleteVideo`, `folder`, `location`) and a per-post lock shared with the sync step. `MediaRepository.Post` carries a `CacheSummary`; `PostQuery` takes a `cache` filter.
- **REST:** `POST /api/posts/{id}/media/cache`, `POST|DELETE /api/posts/{id}/media/video`, `DELETE /api/posts/{id}/media`, `POST|GET|DELETE /api/media-cache/queue`, `GET /api/accounts/{id}/posts?cache=…`. `GET /api/media-assets/{id}` serves MP4s with byte ranges and supports `?download=true`. `GET /api/posts/{id}/media` adds file paths, the kept video and the folder.
- **MCP:** `get_post_media` names a kept video (`originalVideo`: size, duration, file); the video itself is not sent.
- Why the 2026-09-28 Reel of @biaynainfantmassage had no frames: Meta withholds its video (copyrighted audio), so only the cover can be cached. It now shows "Video withheld".
- Tests: `MediaCacheServiceTest.manualActionsKeepTheVideoThroughARecacheAndClearedPostsAreLeftAlone`, the web media test (ranges, download, filter, delete, clear, queue) and the MCP media test.

### Connect with a system user token (2026-12-03)

For an Instagram account whose Facebook Page can't be linked to your own (first case: @biaynainfantmassage). API_NOTES "Verified 2026-12-03: system user tokens"; steps in `docs/META_CONNECT_GUIDE.md`.

- **Paste a token → Facebook Login** has a new optional field, **Instagram account ID**. With it, PageLens uses the token as-is to read that account on `graph.facebook.com`: no long-lived exchange, no `/me/accounts` Page lookup, no Page id stored, no expiry (system user tokens from the App Dashboard's Unified Login page never expire). Sync then works as for any Facebook Login account.
- REST: `POST /api/accounts/connect-token` accepts an optional `igUserId` (digits only; Facebook Login only).
- Clearer errors: an `EAA…` token pasted under Instagram Login now says to choose Facebook Login instead of passing on Meta's "Cannot parse access token"; the "no Page" error mentions re-ticking the Page and the account ID field.
- Tests: `SyncServiceTest` (direct connect, argument checks before any call) and the web connect-token test.
- **Faster first syncs for older accounts:** when Meta answers a post's insights with subcode `2108006` (no insights for that media; seen on posts from before the business conversion), PageLens no longer retries each metric separately. On @biaynainfantmassage that was 29 posts × 13 calls. Test: `InstagramApiTest.mediaWithoutInsightsIsNotRetriedPerMetric`. API_NOTES "Verified 2026-12-03: subcode 2108006".

### Local media cache for visual analysis (owner-approved, 2026-12-03)

Claude can now see what was posted, as well as the numbers. Plan and owner decisions: `docs/MEDIA_CACHE_PLAN.md`.

- **New sync step `media-cache`.** It runs last in a FULL sync, so a rate limit hits it rather than the insights, and in the stories job while stories are live.
  - For each pending post it makes **one Graph call** for fresh links: `GET /{media-id}?fields=…,children{…}`, which includes carousel items.
  - It then downloads the files from Meta's CDN. CDN downloads don't count against the rate budget.
  - Scope: the latest *N* posts per account (default 50) plus stories, 20 posts per run, 3 attempts per post.
- **What's stored**, under `PAGELENS_MEDIA_DIR` (default `media-cache/`, git-ignored, capped at `PAGELENS_MEDIA_MAX_GB`, default 5):
  - photos resized to a 1568 px longest side (JPEG, via ImageIO)
  - each video's cover
  - **video frames**: the first frame, plus one per scene change (ffmpeg's scene score). Frames are at least `min-gap` apart, at most `max-frames`, and a video with no cuts gets evenly spaced frames instead.
  - every carousel item
  - Videos themselves are not kept. Metadata goes in the new table `media_asset`, and the cache state in new columns on `media` (`cache_status` CACHED/PARTIAL/UNAVAILABLE/FAILED, `cache_error`, `cache_attempts`, `cached_at`). Migration `V5__media_cache.sql`.
- **ffmpeg** runs as an external program: `PAGELENS_FFMPEG_DIR`, else PATH, with an argument list (no shell) and a timeout. Without ffmpeg, videos keep their cover only (PARTIAL, one warning per run).
- **Safety:**
  - Downloads only from `*.cdninstagram.com` / `*.fbcdn.net`, redirects included.
  - Files are capped at 200 MB each.
  - Only host and path are logged; the signed query string is never logged.
  - Paths are confined to the cache folder.
  - Purge and disconnect delete the account's files.
- **MCP:**
  - New read tool **`get_post_media`** returns a post's cached images as MCP image content, after a short text index (cover, item, "frame at 0:07.5"). Options: `include` (all/covers/frames), `item`, `max_images` (default 5, max 10; frames are sampled evenly).
  - It never calls Instagram.
  - `list_posts` and `get_post_details` mark cached posts `hasMedia`.
  - Read tools: 15.
  - New prompt **`visual_analysis`** (arguments `account`, `period`, `metric`, `count` 1-5, all optional). It tells Claude to rank the top and bottom posts, fetch their images with strict per-post limits, describe each post in a fixed structure (subject, text in the image and its language, framing, colours, branding, the Reel hook and pace, carousel items), compare the two groups, and finish with 3 suggestions and 1 A/B test. It warns that this is correlation in a small sample, and forbids identifying people or guessing sensitive traits. Bad arguments are rejected with the valid values. Tests: `VisualAnalysisPromptTest` and the protocol test.
- **Dashboard and REST:**
  - Thumbnails come from the local copy when there is one, so they no longer break when Meta's links expire.
  - Post detail has an "Images and frames" strip.
  - Settings has a "Media cache" panel: disk use, post counts by status, ffmpeg path, "Retry failed", and the editable settings (latest posts, scene threshold, minimum gap, maximum frames, fallback frames).
  - Those settings are stored in the new `app_setting` table, apply from the next sync in every process, and are audited.
  - `Post` has a new `coverAssetId`.
  - Endpoints: `GET /api/posts/{id}/media`, `GET /api/media-assets/{id}`, `GET /api/media-cache`, `PUT /api/media-cache/settings`, `POST /api/media-cache/retry-failed`.
- The MCP launch scripts set `PAGELENS_MEDIA_DIR` to the project's `media-cache/`, so app-web and app-mcp share one folder wherever Claude starts the server.
- **Scheduler fix:** the FULL (06:00, 18:00) and stories (every 3 h) schedules fire in the same minute. A FULL that found the stories run holding the account used to be skipped until the next schedule. It now waits and retries for up to 20 minutes. Stories runs still skip.
- **Tests:**
  - `MediaCacheServiceTest` (fake CDN; photos, carousels, frames, withheld video, deleted post, expired link, foreign host, retry limit, purge, settings, step order)
  - `FrameExtractorTest`: real ffmpeg, skipped when it isn't installed (set `PAGELENS_FFMPEG_DIR`)
  - `MediaCacheUnitTest`
  - the MCP `get_post_media` protocol test, web endpoint tests, and the scheduler retry test
- **Verified live 2026-12-03** on @kafka.kaffee (photo, story, Reel): see API_NOTES.

### Tests

- `PageLensWebApplicationTest` now waits after each test for background (`ui`) sync runs to finish (`@AfterEach awaitBackgroundSyncs`, 30 s limit). The OAuth callback and sync-all tests start async syncs that used to outlive their test. The next test's cleanup then deleted the account, which logged about 90 foreign-key errors (`api_call_log`, `media`), and `ConnectException`s once the fake API had closed. The tests passed either way; the log is now clean of them.

### Read-only data sources (no Meta developer app needed)

`developers.facebook.com` is blocked in Armenia ("not available in this location"), so without a Meta app the Graph API sync can't be set up. The owner chose two read-only fallbacks, both documented in `docs/META_ACCESS.md`:

- **Windsor.ai (automatic).**
  - New login type `WINDSOR`. Its sync calls the Windsor.ai connector API (`WINDSOR_API_KEY`) instead of Meta, and writes through the same repositories and upsert rules as the Graph sync. Analysis, the dashboard and the MCP tools need no changes.
  - It syncs the profile (and follower history), posts with insights, comments, daily account metrics, audience demographics, and stories (in the stories job).
  - Each request stays within one of Windsor's field tables.
  - Accounts → **Add from Windsor.ai** adds every account in the Windsor workspace. Accounts connected directly through Meta are left as they are.
  - The key is masked in logs and in `api_call_log` (`SecretMasker` now covers `api_key`).
  - `PAGELENS_WINDSOR_HISTORY_DAYS` (default 30, Windsor's free-plan limit) sets the re-fetch window. Older data stays stored locally.
- **Meta Business Suite CSV import (manual).**
  - New login type `IMPORT`. Accounts → **Import CSV** loads the Insights → Content export.
  - Columns are matched by header name. Unknown numeric columns go to `extra_metrics`. Times are read in the owner's zone. The delimiter (comma, semicolon or tab) and UTF-8/UTF-16 are detected.
  - Posts are upserted on the post id, and every import adds a dated snapshot.
  - Imported accounts are never synced, raise no stale-data alert, and are skipped by the scheduler.
- Both are **read-only**: comment moderation and publishing refuse them with a clear message, and `TokenService.ref` refuses them too. An `IMPORT` account upgrades to `WINDSOR` when Windsor returns it. A direct Meta connection is never downgraded.
- REST: `GET /api/sources`, `POST /api/sources/windsor/accounts`, `POST /api/sources/import/business-suite`.
- Tests: `WindsorSyncTest` and `WindsorMapperTest` (fake connector API), `BusinessSuiteImporterTest` and `CsvReaderTest`, `PageLensSourcesApiTest`.
- **Not yet checked against the live services:** the Windsor field combinations and response shapes, and the exact Business Suite column names. See API_NOTES.
- **Fixes from the pre-commit review (2026-11-07):**
  - `MediaRepository.upsert` no longer lets a missing value overwrite a known one: a null `like_count`/`comments_count`/product type or an `UNKNOWN` media type keeps the stored value. CSV imports only fill in `raw_json` when there is none. Windsor stories no longer claim to be `IMAGE`.
  - Windsor rows without an `account_id` are dropped instead of being written to every Windsor account.
  - A CSV row whose post already belongs to another account is skipped and listed in the report, instead of filing its snapshot under that account.
  - Only a 401/403 or an explicit "invalid/expired API key" message counts as a rejected Windsor key. Per-field errors (e.g. "not available for your api key plan") now fail just that step.
  - Windsor error texts are masked (`api_key=…` and the key itself) before they are logged, stored or returned.
  - Fractional extras (e.g. the Reels skip rate, decimal CSV columns) keep their decimals instead of being rounded.
  - `/api/accounts/connect` and `/connect-token` refuse `WINDSOR` and `IMPORT` with a 400.
  - The "Add from Windsor.ai" toast shows the counts again.

### Phase 4: Hardening

- **Backups:** a nightly `pg_dump` of the `pagelens` schema, run by app-web.
  - Configurable time, folder and retention (14 days; always keeps the newest 3). Files are written atomically.
  - The password is passed via `PGPASSWORD`, never on the command line. The connection is read from the live pool.
  - `pg_dump` is auto-detected on PATH or under `C:\Program Files\PostgreSQL`.
  - Runs are recorded in the new `backup_run` table (V4) and audited. Settings → Backups has "Back up now".
  - Restore procedure in RUNBOOK. The test suite runs a real backup → restore round trip.
- **Alerts** (`AlertService`): reconnect needed, token invalid or expiring, **sync failed twice in a row**, no successful sync in 48 h, backup failed or stale, failed publish in 24 h, rate-limit pause. Shown as a header bell, on Overview and on account cards, in `/actuator/health` (`pagelens` component) and in Claude's `get_sync_status`.
- **Export:** `/api/export/posts.csv`, `posts.json` and `daily.csv`. UTF-8 BOM, protected against spreadsheet formula injection, and empty means not returned.
- **Purge per account:** deletes synced data but keeps the account connected. Requires typing the username, and is audited.
- **Settings page:**
  - Appearance (light/dark/system), plus the read-only configuration with the env-var names.
  - Backups (list and run now), export downloads, and purge.
- **Dark theme:** PrimeVue dark mode, plus a chart palette for the dark surface (`#18181b`). The series color and the small-sample grey were validated with the dataviz validator, and the heatmap ramp flips in dark mode.
- **Multi-account:** "Sync all" (`POST /api/accounts/sync-all`) and alerts on each account card.
- **Pre-commit secrets hook** (`.githooks/pre-commit`; enable with `git config core.hooksPath .githooks`). Blocks:
  - `.env` files, keys and database dumps
  - Instagram and Facebook tokens, private keys, bcrypt hashes
  - password/secret assignments and SQL `PASSWORD '...'` (including the doubled-quote form)

  Tested in a throwaway repository.
- **Start scripts:** `scripts/pagelens-web.cmd` and `.sh`.
- **Test coverage:**
  - JaCoCo report per module, with a 70 % line-coverage floor enforced by `verify`. Now core 79 %, web 84 %, MCP 89 %.
  - New tests for the token refresh/expiry job, the app-log reader, publish recovery and retry, backups (unit and real `pg_dump`), alerts, export, purge and the ops endpoints.
- **Docs:** a new README, SETUP §10 (backups and the hook), and RUNBOOK sections for backup/restore, alerts, export/purge and coverage.
- **Tests:** 109, none skipped.

### Phase 4 decisions

- Backups are built into app-web, not Windows Task Scheduler, so there's nothing to install. They need app-web running at the scheduled time.
- Settings stay read-only. The sync schedule and the write switch are still changed in `.env` plus a restart, a deliberate step.
- The secrets hook ships disabled; the owner enables it with one `git config`.
- Dark theme: system default with a manual override, stored in the browser.

### Phase 3: Write actions

- **Meta research** recorded in `docs/API_NOTES.md` (comment moderation, content publishing, resumable upload, limits).
- **Master switch** `PAGELENS_WRITE_ACTIONS_ENABLED`, **off by default**.
  - With it off, real writes are refused (REST 403) and audited as `disabled`; dry runs still validate.
  - Claude's write tools also need `PAGELENS_MCP_WRITE_TOOLS=true`.
- **Comments:** reply, hide/unhide, delete (`CommentActions`). Replies to a reply go to the thread's top-level comment, and replies to hidden comments are refused. New replies are stored locally right away. Comment text never reaches logs or the audit trail.
- **Publishing** (`PublishService`): photo, Reel, story and carousel (2–20) through Meta's container workflow.
  - Validation follows Meta's rules: caption 2200 characters / 30 hashtags / 20 mentions; JPEG ≤ 8 MB; video size limits; alt text and Reel options; the publish permission; the 24-hour quota.
  - Media URLs are pre-checked with a HEAD request. Private and localhost addresses are refused.
  - Local video upload uses Meta's resumable upload, for Facebook Login accounts only, and resumes once from the transferred offset.
  - Never double-publishes:
    - one job per idempotency key, claimed with atomic status transitions
    - container ids stored as soon as Meta returns them
    - container status checked before and after `media_publish`
    - write calls never auto-retried
    - interrupted jobs resolved by checking Instagram, never by publishing again
  - Retry reuses the container. A new post appears in the local database immediately.
- **Migration V3:** `publish_job` table.
- **Scopes:** the OAuth request now includes the publish scope. Existing accounts must reconnect to publish.
- **REST:**
  - `/api/write-status`
  - `/api/comments/{id}/reply`, `/api/comments/{id}/hide`, `DELETE /api/comments/{id}`
  - `/api/publish` (`dryRun`), `/api/publish/{id}/status`, `/api/publish/{id}/retry`, `/api/publish`, `/api/publish/quota`, `/api/publish/uploads`

  All writes accept `dryRun` and return 422 with readable `errors` when rejected.
- **MCP:** `reply_to_comment`, `hide_comment`, `publish_post` (public URLs only) and `get_publish_status`.
  - They default to `dry_run=true` and are annotated as writes.
  - Every call is audited with actor `mcp`.
  - `get_post_comments` now returns `commentId`.
- **Dashboard:**
  - New Publish page with caption counters, a dry-run check, a confirmation dialog, video upload, a job list with Retry and the quota.
  - Comment Reply / Hide / Delete on the post detail page, each behind a confirmation dialog.
  - The UI explains the gaps: no scheduling, no caption edits, no post deletion.
- **Tests:** 87, none skipped. They cover comment actions, the dry run, the disabled default, the full publish flow, idempotency, a lost publish response, carousels, resumable upload, validation rules, the REST write API and the MCP write tools.

### Phase 3 decisions

- **Media:** public URLs for everything, plus local video upload for Facebook Login accounts. Local images would need a public host, which breaks the local-only rule.
- **Publish now only**, with no scheduling.
- **Post deletion** is supported by Meta for Facebook Login but **not implemented** (owner decision). It's shown as a limitation.
- **MCP writes:** the plan's set (reply, hide, publish), plus a read-only `get_publish_status`. Comment deletion is dashboard-only.
- The write switch is an environment variable that needs a restart; there's no runtime toggle in the UI.
- Optional write flags in REST bodies are `Boolean`, because Jackson 3 (Boot 4) rejects a missing primitive.

### Phase 2: MCP and analysis

- **Analysis helpers** (`core/analysis`, local data only, no Instagram calls):
  - Top and bottom posts by any metric.
  - Format comparison: Reels, carousels, photos, feed videos.
  - Best posting times by weekday × hour in the owner's zone.
  - Follower growth, daily or per post.
  - Caption stats by length, script (Farsi / Armenian / Latin / mixed), hashtags and call to action.
  - An account overview: follower deltas, 7-day reach and views vs the previous week, best and worst recent posts.

  Engagement rate is interactions / reach. Missing values are skipped, never counted as 0. Groups with fewer than 5 posts, and time slots with a single post, are flagged `smallSample`.
- **REST:** `/api/accounts/{id}/overview` and `/api/accounts/{id}/analysis/{top-posts,formats,timing,growth,captions}`.
- **MCP server `pagelens`** (official MCP Java SDK 2.1.0, stdio):
  - 14 tools: `list_accounts`, `get_account_overview`, `list_posts`, `get_post_details`, `get_post_comments`, `get_top_posts`, `get_bottom_posts`, `compare_formats`, `get_best_posting_times`, `get_audience_breakdown`, `get_follower_growth`, `get_caption_stats`, `get_sync_status`, `sync_now`.
  - Resources `pagelens://glossary/metrics` and `pagelens://accounts`; prompt `weekly_performance_review`.
  - Compact JSON output: no nulls, times in the owner's zone, trimmed captions.
  - Read tools carry `readOnlyHint`, and bad input returns a readable tool error.
  - After the client closes stdin, the server finishes in-flight calls before exiting. A test covers a request sent right before close.
- **Launchers:** `scripts/pagelens-mcp.cmd` and `.sh`, and Claude Code / Claude Desktop setup in SETUP.md §8.
- **Dashboard:** new Overview (stat tiles, follower, reach and views trends, best and worst recent posts), Audience (ranked bars per dimension, small groups greyed, table view) and Analysis (format bars, posting-time heatmap, caption bars, top/bottom posts) pages. Shared chart components follow the dataviz rules: one hue, one axis, thin marks, hover tooltips and table views.
- **Tests:** 68, none skipped. New ones cover the analysis rules (unit tests), the real MCP JSON-RPC protocol over pipes, and the analysis endpoints. I also checked the real jar end to end over stdio through both launchers.

### Phase 2 decisions

- `get_caption_stats` was added as a 14th MCP tool. It isn't in the plan's list, but caption analysis is part of the plan's Phase 2 analysis helpers.
- `sync_now` is enabled by default but audited. It only reads from Instagram, so the write-action flag doesn't apply; `PAGELENS_MCP_SYNC_TOOL=false` hides it.
- Caption language is detected by Unicode script, not by a language model. Arabic script counts as Farsi.
- Overview reach sums daily reach, which over-counts people reached on several days; the UI and tool output say so.

### Phase 1: Read-only core

- **Meta API research** recorded in `docs/API_NOTES.md` before any client code: Graph API pinned to v27.0, verified endpoints, fields and metrics per media type, deprecations (`impressions`, `follower_count`/`profile_views` no longer documented), rate-limit headers and codes, and a checklist of facts that need a live account to confirm.
- **Instagram client** (`core`, JDK HttpClient + Jackson, no web dependencies): both Instagram Login and Facebook Login. Retries transient errors with exponential backoff and classifies errors (token invalid, permission, rate-limited, invalid request, not enough data). If Meta rejects a field, the request is retried with a minimal field set. If it rejects a metric, the metrics are retried one by one and the rejected ones are reported, never stored as 0.
- **Shared rate limiting:** usage headers are recorded in `api_call_log`. All PageLens processes read them before calling Meta, slow down at 75 % and stop at 95 % or while Meta says access is blocked.
- **Secret masking:** tokens, secrets and OAuth codes are masked in every log line, `api_call_log` row and error message. Tested.
- **OAuth** for both login setups (state-checked callback at `/auth/callback`, long-lived token exchange), plus a paste-a-token fallback for dashboard-generated tokens. Facebook Login connects every IG account linked to the user's Pages.
- **Tokens** are encrypted with AES-256-GCM and bound to their account. A daily check refreshes Instagram Login tokens, warns 7 days before expiry, and marks expired or rejected tokens so the account shows *Needs reconnect*.
- **Sync engine:** idempotent upserts. Covers profile and follower snapshot, posts with paging, insight snapshots (recent posts every run, older ones in batches), comments with replies, daily account metrics (derived follower delta, `follows_and_unfollows`), audience demographics once a day, stories every 3 hours, and backfill. One run per account across processes. Runs abandoned by a crashed process are cleaned up. Scheduled only in app-web.
- **Disconnect purges all account data** (Meta policy) and is audited.
- **Migration V2:** sync columns, shared rate-limit state, audience `metric` column.
- **REST API** under `/api`: accounts, connect, disconnect, sync now, posts (filter, sort, page), post detail with snapshot history, comments, daily insights, audience (small-sample flag under 30), sync runs, rate limit, settings, and logs (API calls, audit, app.log tail). OpenAPI via springdoc 3.2.0.
- **Dashboard security:** single-user form login with a bcrypt hash (`--hash-password` helper), SPA cookie CSRF, 401 for `/api` instead of redirects, a 15-minute lockout after 5 failed logins, health details only when logged in.
- **Vue dashboard** (Vue 3, Vite, TypeScript, Pinia, PrimeVue 4.5.5, ECharts) with a typed client generated from the OpenAPI spec. Pages: Login, Accounts (connect, paste token, token expiry warning, sync now, disconnect), Posts (filters, metric sort, thumbnails), Post detail (latest metrics, snapshot chart with a table view, comment threads), Logs (app/API/audit/sync tabs, correlation-id drill-down, live refresh). Farsi and Armenian text uses `dir="auto"`, times show in the owner's time zone, and missing values show as "—".
- **Tests:** 53, none skipped. They cover unit tests with a fake Graph API and JSON fixtures, the end-to-end sync against PostgreSQL (Testcontainers), and web security and API tests.

### Phase 1 decisions

- **Unified Login not implemented.** It needs a business portfolio and system-user tokens, and its docs are incomplete. Instagram Login and Facebook Login cover the owner's mixed accounts.
- **Persistence uses `JdbcClient` with explicit SQL instead of JPA entities.** Sync is upsert-heavy (`ON CONFLICT`), reads are analytic, and plain SQL keeps the SQLite option visible. Hibernate was removed. The owner confirmed keeping JDBC on 2026-12-03 (see docs/ARCHITECTURE.md).
- **PrimeVue 4.5.5 (MIT) instead of 5.x.** PrimeVue 5, primeicons 8 and `@primeuix/themes` 3 switched to the PrimeUI license, which needs a registered key even for the free Community tier.
- **Account-insight days are UTC days**, because Meta's day boundaries are undocumented. Display uses the owner's zone.

### Phase 0: Foundation

- Maven multi-module build (`core`, `app-web`, `app-mcp`) on Spring Boot 4.1.2 / Java 21, with the Maven wrapper and an enforcer check for JDK 21+.
- Flyway baseline schema `V1` with every table from plan section 6, plus `ig_account.login_type`/`facebook_page_id` so accounts can use either Instagram Login or Facebook Login.
- PageLens uses a dedicated `pagelens` schema in the existing `postgres` database rather than its own database (`scripts/db/create-schema.sql`). Flyway and the connection pool are pinned to that schema.
- Shared configuration in core's `config/application.yml` (auto-loaded by Spring Boot), loading `.env` and env vars. Dashboard bound to `127.0.0.1`.
- Security overrides of Boot-managed versions: jackson-databind 3.1.8, logback 1.6.6 (runtime); json-smart 2.6.1, asm 9.11.1, and org.json in place of android-json (test only).
- Structured JSON logging to `app.log`, `api-calls.log`, `audit.log` with rotation. Correlation ids per HTTP request (`X-Correlation-Id`).
- MCP process logs only to stderr and files; a test guards that stdout stays empty.
- Actuator health and runtime log levels.
- Docs: SETUP (incl. Meta app walkthrough), API_NOTES (verified 2026-11-05), RUNBOOK.

### Phase 0 decisions

- Spring Boot 4.1.x instead of 3.x (3.x is out of OSS support). Java 21 for now; Java 25 is a later one-line change.
- Support both Meta login setups per account (owner's accounts are mixed).
- Dashboard strictly local. Write actions stay in Phase 3, disabled by default. Analysis time zone is the system default, configurable.
