# Project status and handoff

The state of PageLens for whoever picks up next (a new session or a person). Read this first, then the documents it links to. Last updated: **2026-12-05**.

## Where things stand

| Area | State |
|---|---|
| Plan phases 0–4 (foundation, read-only core, MCP + analysis, write actions, hardening) | **Done and committed** by the owner (commits `phase 1` … `phase 4`). Details: [CHANGELOG.md](../CHANGELOG.md). |
| Meta developer app | **Exists since 2026-12-02** (app "Testing01", Unified Login dashboard). How the owner got access despite the Armenia block isn't recorded; see [META_ACCESS.md](META_ACCESS.md) for the background. |
| First live account | **@kafka.kaffee connected 2026-12-03 via Facebook Login** (Page "Scubert.sian", pasted Graph API Explorer token). The first full sync SUCCEEDED (91 daily rows, 194 Meta calls, all 200). The account had 3 posts by the evening of 2026-12-03 (photo, story, Reel). Findings are in [API_NOTES.md](API_NOTES.md) "Verified 2026-12-03". |
| Read-only sources: Windsor.ai sync and Meta Business Suite CSV import | **Built, tested, reviewed and committed** by the owner (commits `7e54ab2` and `88f5a40`, 2026-11-07/08). A pre-commit code review on 2026-11-07 found 10 issues; 1–8 are fixed (CHANGELOG lists them), 9–10 are open below. Not yet tried against the real services. |
| Tests | Last full run 2026-12-05 (after the MCP control page): core 139, app-web 28, app-mcp 22. All passed, none skipped (Docker up, `PAGELENS_FFMPEG_DIR` set so the ffmpeg tests ran). Line coverage: core 82.9 %, app-web 84.1 %, app-mcp 90.6 % (floor 70 %). |
| Media cache (visual analysis) | **Built and verified live 2026-12-03.** Syncs keep local copies of the latest posts' images and video frames. Claude sees them through the MCP tool `get_post_media`; the dashboard shows them on Post detail. First live run: 3 posts CACHED (photo, story, Reel with cover and 4 frames). [MEDIA_CACHE_PLAN.md](MEDIA_CACHE_PLAN.md), CHANGELOG. |

## Timeline

1. **Phase 0, foundation.** Maven multi-module project: `core`, `app-web`, `app-mcp`, plus `frontend/`.
   - Spring Boot 4.1.2 on Java 21.
   - PostgreSQL 17, with a `pagelens` schema inside the existing `postgres` database (`scripts/db/create-schema.sql`).
   - Flyway, token encryption, logging, SETUP and RUNBOOK docs.
2. **Phase 1, read-only core.** Graph API client (Instagram Login and Facebook Login), OAuth, the sync engine and scheduler, REST API, Vue dashboard, and form login.
3. **Phase 2, MCP and analysis.** A stdio MCP server named `pagelens` with 14 read tools plus `sync_now`, the analysis rules, and the Overview, Analysis and Audience pages.
4. **Phase 3, write actions.** Reply to, hide and delete comments, and publish (image, Reel, story, carousel).
   - Guarded by `PAGELENS_WRITE_ACTIONS_ENABLED`; the MCP write tools also need `PAGELENS_MCP_WRITE_TOOLS`.
   - Every action has a dry run and is audited. Publish jobs are idempotent.
5. **Phase 4, hardening.**
   - Nightly `pg_dump` backups, alerts, CSV/JSON export, purge per account.
   - Settings page, dark theme, "Sync all".
   - Pre-commit secrets hook, JaCoCo coverage floor.
6. **Meta access problem.** Meta's App Dashboard is blocked in Armenia. The Graph API hosts themselves are reachable (tested). The analysis, options and risks (a VPN, an app owned by a trusted person, Meta support) are in [META_ACCESS.md](META_ACCESS.md). The owner was told a VPN probably breaks Meta's terms; that decision is theirs.
7. **Read-only sources (owner-approved scope change).**
   - **A. Windsor.ai:** login type `WINDSOR`, code in `core/.../windsor/`.
     - It syncs through the Windsor connector API using `WINDSOR_API_KEY`.
     - Accounts → "Add from Windsor.ai" adds the accounts from your Windsor workspace.
   - **D. CSV import:** login type `IMPORT`, `core/.../importer/BusinessSuiteImporter`.
     - Accounts → "Import CSV" loads a Meta Business Suite content export.
   - Both are read-only. REST endpoints are under `/api/sources`.
8. **First live Meta connection (2026-12-02/03).** The owner got a Meta developer app. Connecting took these steps:
   - The app's dashboard has no Instagram app secret, so the token route was used.
   - A Facebook token was pasted, which needs `META_APP_ID`/`META_APP_SECRET` for the 60-day exchange.
   - Insights and Pages permissions were added to the app's use cases.
   - @kafka.kaffee was connected to the Page in Business Suite.
   - The `.env` encryption key had to be regenerated: it had held a copy of the dashboard password hash.
9. **Media cache (2026-12-03).** The owner approved local copies of post images and video frames for Claude (Option A, with scene-change frames). ffmpeg was installed, the feature was built and tested, and it ran live on @kafka.kaffee. While verifying it, a scheduler collision was found and fixed: the 18:00 stories run blocked the 18:00 FULL sync, which used to be skipped. The `visual_analysis` MCP prompt was added the same day.
10. **Second account, system user token (2026-12-03).** @biaynainfantmassage's Facebook Page belongs to a portfolio that can't be added to the developer's, so the Page route didn't work. The App Dashboard's Unified Login page generated a never-expiring **system user token** for it, which reads the account directly on `graph.facebook.com`. PageLens got an optional "Instagram account ID" on Paste a token → Facebook Login for this (CHANGELOG, API_NOTES, META_CONNECT_GUIDE "Alternative").
11. **Media cache manual actions (2026-12-04).** The owner asked for cache status badges and buttons per post. A Reel without frames turned out to be one whose video Meta withholds (copyrighted audio). Built: the Media column with badges, Cache / Re-cache for any post, Keep original video (an owner-approved change to "videos not kept", manual only), Delete cache, Cache selected (background queue), a cache filter, and file paths on Post detail (CHANGELOG, MEDIA_CACHE_PLAN, RUNBOOK "Media cache folder").
12. **Later on 2026-12-04.** Built at the owner's request, details in CHANGELOG:
    - Reposts metric, Refresh insights, per-post Refresh, the API usage bar.
    - Refresh comments, which ran live on @biaynainfantmassage: 1,869 comments on 266 posts.
    - Stop sync (status `STOPPED`, MCP `stop_sync`); the Posts table keeps its place.
    - The Meta API page: endpoints used and not yet implemented, with call counts.
    - Attach your own video to a post, for videos Meta withholds; checked live on 2 withheld Reels.
    - Dark frames are retaken a little later: 2 posts had black frames at fades.
    - Post detail Previous/Next and an image popup.
    - Owner question answered: Unified Login (system user) tokens need a professional (Business or Creator) Instagram account but no linked Facebook Page.
13. **2026-12-05: logo, launcher, MCP control page.** The logo and `PageLens.bat` (its console stays visible; Ctrl+C or closing it stops PageLens). Then the owner asked for control over Claude's MCP tools: the new **MCP** dashboard page has per-tool switches, Pause all, accounts hidden from Claude, a daily `sync_now` cap, a posts-per-answer cap and an activity log of every tool call (`mcp_call`, `V10`). The MCP server reads the settings on every call, so no Claude Desktop restart is needed; the `.env` switches stay the upper limit. Correction made to the owner: Claude never syncs on its own when data is missing; it can only call `sync_now`.

## Open items

### Owner actions

- [x] **Commit** the read-only sources work. Done 2026-11-08 (`88f5a40`). The owner always commits; never commit for them.
- [x] **Commit** the media cache, visual analysis and Unified Login work. Done (`52e2d02`, `4ae8473`, `d9381f1`).
- [x] **Commit** the media cache manual actions, reposts, sync progress, Refresh insights/post and the API usage bar. Done (`b3b1ce2` … `39c795d`).
- [x] **Commit** Refresh comments, Stop sync (`V9__sync_run_stop.sql`, status `STOPPED`, `POST /api/accounts/{id}/sync/stop`, MCP `stop_sync`), the Posts table keeping its place and the confirm dialog width (2026-12-04). Done (`86c83ca` … `f465d1f`). Refresh comments: `JobType.COMMENTS`, `MediaRepository.commentTargets`/`commentsFetchedAt`, `POST /api/posts/{id}/comments/refresh`, MCP `sync_now` jobs INSIGHTS/COMMENTS and `get_post_comments` commentCount/commentsFetchedAt, Accounts and Post detail buttons, tests and docs.
- [ ] **Add `http://localhost:8015/auth/callback`** to the Meta app's Valid OAuth Redirect URIs (Facebook Login settings), if you use the Connect button. The dashboard moved from 8080 to 8015 (2026-12-04). Pasted tokens don't need it.
- [x] **Commit** the MCP control page (2026-12-05). Done (`53ee765`): `V10__mcp_call.sql`, `core/mcp/McpControl` and `McpToolCatalog`, `McpCallRepository`, the checks in `PageLensTools.call` (plus `McpDenied`, account visibility in the write tools, the server-start report), `AnalysisService.resolveAccount(key, visible)`, `McpController`, `McpView.vue` with its route and menu link, tests (`McpControlTest`, `PageLensMcpControlTest`, a web test) and docs.
- [ ] **Commit** the packaging script (2026-12-05): `scripts/make-dist.cmd`, `scripts/make-dist.ps1`, `dist/` in .gitignore, RUNBOOK and CHANGELOG notes.
- [ ] **Restart Claude Desktop once** after rebuilding the MCP jar (`./mvnw -q -pl app-mcp -am package -DskipTests`), so the MCP server reports its config to the MCP page and starts logging calls.
- [x] **Commit** the logo (`assets/`, `frontend/src/assets/logo.png`, `frontend/public/favicon.ico`), `PageLens.bat`, the port change (8015), Post detail Previous/Next and the image viewer (`ImageViewer.vue`, `stores/postsTable.ts`), the dark-frame fix (`FrameExtractor.brighten`), attaching your own video to a post (`POST /api/posts/{id}/media/video/attach`, `MediaCacheService.attachVideo`, Re-cache reusing the kept video for withheld posts, upload limit 2 GB), the Meta API page (`/meta-api`, `GET /api/meta-api`, `meta-api-catalog.json`, `ApiCatalog`, `ApiCallLogRepository.pathStats`, `MetaApiView.vue`), the removed Posts button on Accounts and the shared account picker on Posts (2026-12-04, after `f465d1f`). Done (`9617a25` … `d4bffab`).
- [x] **Click Refresh comments for @biaynainfantmassage** (Accounts). Done 2026-12-04 (run 19: 1,869 comments on 266 posts). Syncs only fetch comments for posts from the last 14 days (`comment-days`), so older posts show counts but no text until then.
- [ ] **Try the new Posts page media features** on @biaynainfantmassage: Keep original video on a Reel (check the player, Download and the copied path), Cache an old post, Delete cache, Cache selected. Not yet tried against the live account.
- [ ] **Back up `PAGELENS_ENCRYPTION_KEY`** (regenerated 2026-12-03) somewhere safe, apart from the database. Then delete `.env.bak-before-key` (it holds the old `.env`) and `docs/img.png` (a Graph API Explorer screenshot).
- [x] **Connected @biaynainfantmassage** (2026-12-03) with its system user token. First FULL sync (run 10) SUCCEEDED: 867 items in 10.6 min, 20 of the latest 50 posts cached (the rest fill in over the next syncs). 29 old posts have no insights (subcode 2108006, API_NOTES). The token never expires and can publish: keep it private.
- [ ] **Reconnect @kafka.kaffee before 2027-02-01.** Facebook Login tokens can't be refreshed silently. Use a new Graph API Explorer token with the same permissions, then Accounts → Paste a token → Facebook Login.
- [ ] Review the first real metrics of @kafka.kaffee's 3 posts (2026-12-03), and post a **carousel** and a **Reel with music**, so the media cache's carousel and withheld-video paths get checked live.
- [ ] **Windsor.ai trial** (now optional, since a direct Meta connection works):
  1. Sign up and connect the Instagram account under the "Instagram" source.
  2. Set `WINDSOR_API_KEY` in `.env` and restart app-web.
  3. Click Accounts → Add from Windsor.ai.
  4. Report any `PARTIAL` or `FAILED` sync errors from Logs → Sync runs.
  5. After the 30-day trial, check that syncs still work: Windsor doesn't say whether the free plan includes the API.
- [ ] **CSV import:** try a real Business Suite export. If columns are missing, share only its header row.
- [ ] **Security:**
  - Rotate the DB password; the real one is in `scripts/db/create-schema.sql`, which was pushed.
  - Enable the hook with `git config core.hooksPath .githooks`.
  - The owner **declined** reverting the bcrypt hash in `.env.example` and the password in `create-schema.sql`. Don't ask again. The hook will block the hash line unless it's marked `pagelens:allow-secret` or the commit uses `--no-verify`.
- [x] Switch the system `JAVA_HOME` to JDK 21. Done (checked 2026-12-02: `C:\Program Files\Java\jdk-21`, `java -version` 21.0.7).

### Development, once real data arrives

- [ ] Adjust `WindsorMapper` field groups and parsing to Windsor's real responses. Record what you find in API_NOTES ("Verified 2026-11-06: Windsor.ai" and "Still to verify").
- [ ] Adjust the column aliases in `BusinessSuiteImporter` to a real export.
- [ ] Work through the rest of API_NOTES' "Still to verify" list. Most of it needs a direct Meta connection.

### Development, planned

- [x] **Local media cache for visual analysis.** Built 2026-12-03 ([MEDIA_CACHE_PLAN.md](MEDIA_CACHE_PLAN.md)). The `visual_analysis` prompt was added the same day. Left out on purpose: `hasMedia` on the top/bottom tools, and a dedicated "cache full" alert. Add them if wanted.
- [ ] **Open idea (owner, 2026-12-04): audio and more frames from kept videos.** With an original video kept, ffmpeg could extract the audio and a speech-to-text tool could produce a transcript Claude can read (MCP can't carry audio or video), or more frames could be taken without a new download. Needs a decision on the speech-to-text tool (local, such as whisper.cpp, or a paid API). Not started.

### Development, low priority (from the 2026-11-07 review)

- [ ] Windsor quota: each account's sync fetches every account's rows and filters locally, so calls and quota grow with the number of Windsor accounts. Filter per account in the request (if Windsor supports it) or fetch once per scheduler pass.
- [ ] Duplication: the "does this login type sync?" check (`== IMPORT`) is repeated in `SyncScheduler`, `AlertService` and `SyncService`; add `LoginType.syncs()`. The snapshot building is copied in `WindsorSync.snapshot` and `BusinessSuiteImporter`; share one helper.

### Not built (options only)

- Metricool API, Make.com, and Instagram "Download your information" import. Compared in META_ACCESS.md. Each would need the owner's approval.

## Environment facts (this machine)

- Windows 10. The system `JAVA_HOME` is JDK 21 (`C:\Program Files\Java\jdk-21`), which the build needs. Use `.\mvnw.cmd` in PowerShell. Python isn't installed; perl and PowerShell are.
- ffmpeg 9.1 (gyan.dev essentials build, checksum verified) is at `C:\ROOT\ffmpeg\bin`, installed 2026-12-03. It's not on PATH. `.env` points to it (`PAGELENS_FFMPEG_DIR=C:/ROOT/ffmpeg/bin`). Run the build with that variable set, or the ffmpeg tests are skipped. winget isn't available on this machine.
- PostgreSQL 17 runs locally. Docker Desktop is used only by the tests (Testcontainers).
- `.env` (git-ignored) holds the DB settings, `PAGELENS_WEB_USERNAME` and `PAGELENS_WEB_PASSWORD_HASH`. Since 2026-12-03 it also has `META_APP_ID`/`META_APP_SECRET` and a regenerated `PAGELENS_ENCRYPTION_KEY`. There is no Windsor key yet. A copy of the earlier version is at `%TEMP%\env.backup`.
- The owner is in Yerevan, Armenia. A proxy app had once left `127.0.0.1:2080` in the Windows proxy settings.

## Where to look

| Need | Document |
|---|---|
| Big picture: parts, data flow, why Docker, why JDBC | [ARCHITECTURE.md](ARCHITECTURE.md) |
| Rules, architecture, constraints | [CLAUDE.md](../CLAUDE.md) |
| What was built, phase by phase, and why | [CHANGELOG.md](../CHANGELOG.md) |
| Install, Meta app, Claude MCP setup | [SETUP.md](SETUP.md) |
| Connecting an account via Facebook Login, step by step (the route that worked) | [META_CONNECT_GUIDE.md](META_CONNECT_GUIDE.md) |
| Running it: sync, backups, troubleshooting | [RUNBOOK.md](RUNBOOK.md) |
| Meta and Windsor API facts, and what's still unverified | [API_NOTES.md](API_NOTES.md) |
| The Armenia block, alternatives, free-plan limits | [META_ACCESS.md](META_ACCESS.md) |
| The original spec | [Instagram Insights MCP Service Project Plan.md](Instagram%20Insights%20MCP%20Service%20Project%20Plan.md) |
