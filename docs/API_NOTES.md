# Instagram API Notes

Findings from Meta's official docs, recorded **before** writing the code that relies on them (plan section 14, rule 2).
Each entry has a verification date. Meta renames and deprecates metrics and permissions often, so re-verify anything older than a few months before using it.

## Verified 2026-11-05 (Phase 0)

Sources: [Instagram Platform overview](https://developers.facebook.com/docs/instagram-platform/overview), [Business Login for Instagram](https://developers.facebook.com/docs/instagram-platform/instagram-api-with-instagram-login/business-login), [Insights](https://developers.facebook.com/docs/instagram-platform/insights).

### Two API setups (PageLens supports both, per account: `ig_account.login_type`)

- **Instagram Login.** Host `graph.instagram.com`. No Facebook Page needed.
  Scopes: `instagram_business_basic`, `instagram_business_manage_insights`, `instagram_business_manage_comments`, `instagram_business_content_publish`, `instagram_business_manage_messages`.
  The old `business_*` scope names were deprecated on 2025-01-27.
- **Facebook Login.** Host `graph.facebook.com`. Needs a linked Facebook Page, and the user must be able to administer it.
  Permissions: `instagram_basic`, `instagram_manage_insights`, `instagram_manage_comments`, `instagram_content_publish`, `pages_show_list`, `pages_read_engagement`.
- The Insights page says some fields (e.g. `total_comments`, `total_likes`, `total_views`) are **only available with Facebook Login**. Model metrics as nullable and per-setup.
- The overview mentions a newer **"Instagram API with Unified Login"** recommended for new integrations. It was evaluated in Phase 1 and not adopted (see below).

### Access level

- Standard Access is enough for accounts the owner owns or manages and that have a role on the app. No App Review is needed for our use.

### OAuth: Instagram Login

| Step | Endpoint |
|---|---|
| Authorize | `GET https://www.instagram.com/oauth/authorize?client_id&redirect_uri&response_type=code&scope=...` |
| Code → short-lived token | `POST https://api.instagram.com/oauth/access_token` |
| Short → long-lived (60 days) | `GET https://graph.instagram.com/access_token?grant_type=ig_exchange_token` |
| Refresh long-lived | `GET https://graph.instagram.com/refresh_access_token?grant_type=ig_refresh_token` |

- The authorization code is valid for 1 hour and works once. Strip a trailing `#_` from the code in the redirect.
- The short-lived token lasts 1 hour. Long-lived tokens last 60 days.
- Refresh only works when the token is ≥ 24 h old, not yet expired, and `instagram_business_basic` was granted. A token that isn't refreshed within 60 days can't be recovered, so the account must be reconnected (`status = NEEDS_RECONNECT`).
- Long-lived token calls include the app secret and **must be server-side**.

### Data retention / limits

- User (account) metrics are stored by Meta for up to **90 days**. Snapshot them daily or the history is lost.
- Some metrics are unavailable for accounts with **fewer than 100 followers**.

## Verified 2026-11-05 (Phase 1)

Sources: Meta's machine-readable docs index (`developers.facebook.com/documentation/instagram-platform/llms.txt`) and the reference pages it links to: IG Media Insights, IG User Insights, IG User media/stories, IG Media comments, IG Media, IG User, Instagram Login get-started, Unified Login authentication, Facebook Login get-started, Facebook Login manual flow, Graph API rate limiting.

### Version

- **Pinned: `v27.0`**, the latest per the reference pages. It's configurable as `pagelens.meta.api-version`. Same version on both hosts.

### Login setups: decision

- **Instagram Login** and **Facebook Login** are both implemented, chosen per account.
- **Unified Login** is *not* implemented. It needs a business portfolio, Facebook Login for Business `config_id` configurations, and "Business Integration System User" tokens with a separate management API, and its docs are incomplete (no dialog URL, no refresh endpoint). Revisit if Meta deprecates the other two.

### Instagram Login

- `GET /me?fields=user_id,username`: **`user_id` is the IG professional account id** to use in `/<IG_ID>/media` and `/insights`. `id` is only app-scoped.
- Dashboard shortcut: *Instagram → API setup with Instagram business login → Generate token* yields a **60-day token** directly. PageLens accepts a pasted token as an alternative connect path (it avoids the redirect URI question below).
- The auth dialog accepts `state`, `enable_fb_login`, `force_reauth`. The code exchange (`POST api.instagram.com/oauth/access_token`) responds `{"data":[{"access_token","user_id","permissions"}]}`, and the response may also come unwrapped, so the client accepts both. Long-lived and refresh responses are `{access_token, token_type, expires_in}`.

### Facebook Login

- Dialog `https://www.facebook.com/v27.0/dialog/oauth?client_id&redirect_uri&state&scope&response_type=code`.
- Code exchange `GET graph.facebook.com/v27.0/oauth/access_token?client_id&redirect_uri&client_secret&code` → `{access_token, token_type, expires_in}`.
- Long-lived: `grant_type=fb_exchange_token&client_id&client_secret&fb_exchange_token` (the standard Graph flow; not on the IG pages, verify on first live connect). About 60 days, and it can't be refreshed silently: the user reconnects.
- IG account lookup: `GET /me/accounts` (Pages the user can MANAGE/CREATE_CONTENT/MODERATE/ADVERTISE) → `GET /{page-id}?fields=instagram_business_account` → `instagram_business_account.id` is the IG user id. PageLens requests both in one call: `/me/accounts?fields=id,name,instagram_business_account{id,username}`.
- Scopes requested: `instagram_basic, instagram_manage_insights, instagram_manage_comments, pages_show_list, pages_read_engagement`.

### Media fields (`/<IG_ID>/media`, max 10K most recent; stories excluded)

- Requested: `id,caption,media_type,media_product_type,permalink,thumbnail_url,media_url,timestamp,like_count,comments_count,shortcode`.
- `media_type` ∈ `IMAGE`, `VIDEO`, `CAROUSEL_ALBUM`. `media_product_type` ∈ `AD`, `FEED`, `STORY`, `REELS`, but the reference marks it (and oddly `caption`) **"Facebook Login only"**. PageLens requests them anyway. If the field request fails it retries without the flagged fields, and infers product type (`VIDEO` → `REELS`, else `FEED`) when it's missing. **Verify on first Instagram Login sync.**
- `timestamp` is ISO 8601 in the form `2026-11-01T10:00:00+0000` (no colon in the offset).
- `like_count` and other counts are omitted if the owner hid them. `media_url` can be omitted (copyright). Treat all as optional.

### Media insights (`/<IG_MEDIA_ID>/insights`, period is always `lifetime`)

| Product type | Metrics PageLens requests |
|---|---|
| FEED (image, carousel) | `reach, views, likes, comments, shares, saved, total_interactions, follows, profile_visits` |
| REELS | `reach, views, likes, comments, shares, saved, total_interactions, ig_reels_avg_watch_time, ig_reels_video_view_total_time` |
| STORY | `reach, views, shares, total_interactions, follows, profile_visits, replies` |

- **`impressions` is deprecated** (media after 2024-07-02; account-level removed 2025-04-21). Don't use it.
- `total_comments`, `total_likes`, `total_views` are Facebook Login only (optional, configured separately).
- `views`, `total_interactions`, `ig_reels_video_view_total_time` are marked "in development", so expect occasional errors. A failing multi-metric request is retried **per metric**; failing metrics are logged as unsupported, never stored as 0.
- Missing data comes back as an empty set, not 0. Data can lag up to **48 h**. Metrics are kept **2 years**. There are **no insights for album children**.
- Stories: metrics are available for **24 h** only. Fewer than 5 viewers → error `(#10) Not enough viewers`. The `story_insights` webhook is Facebook Login only.
- Requesting a breakdown on a metric that doesn't support it returns the generic `An unknown error has occurred.`

### Account insights (`/<IG_ID>/insights`)

- Daily, `period=day&metric_type=total_value&since&until` (Unix, inclusive; default is the last 24 h): `reach, views, accounts_engaged, total_interactions, likes, comments, shares, saves, replies, profile_links_taps`.
- `follows_and_unfollows` (needs `breakdown=follow_type`, and not returned under 100 followers). It's stored in `extra_metrics`.
- **`follower_count` and `profile_views` are not on the current reference page.** PageLens snapshots `followers_count` from the profile on every sync and derives `follower_delta` from consecutive days (the plan's "daily-snapshot fallback"). `profile_views` stays NULL.
- Demographics: `follower_demographics`, `period=lifetime&metric_type=total_value&timeframe=this_month&breakdown=<age|city|country|gender>`. Top **45** results only. Not returned under **100 followers**. Values only count users with demographic data, so they won't sum to the follower count. `last_14_days`, `last_30_days`, `last_90_days` and `prev_month` are unsupported from v20.0.
- Response: `data[].total_value.value`, with breakdowns in `total_value.breakdowns[].results[].{dimension_values[], value}`.
- Meta's docs don't say which time zone the API's day boundaries use. PageLens queries UTC days.

### Comments (`/<IG_MEDIA_ID>/comments`)

- Top-level only, reverse chronological, **at most 50 per query**. Replies come via field expansion `replies{...}`. There's no timestamp filtering.
- The IG Comment reference page returns 404. PageLens requests `id,text,timestamp,username,like_count,hidden` (plus the same inside `replies{...}`, so a reply's parent is known from nesting) and falls back to `id,text,timestamp,username` if that's rejected. **Verify on first sync.**

### Stories (`/<IG_ID>/stories`)

- Documented for Facebook Login only. Instagram Login support is unconfirmed: PageLens tries, and on an error disables story polling for that account in memory and logs it once.

### Rate limits

- Instagram budget: **4800 × impressions calls / 24 h**, per app + app-user, rolling.
- Header `X-Business-Use-Case-Usage`: `{"<business-id>":[{"type":"instagram","call_count":n,"total_cputime":n,"total_time":n,"estimated_time_to_regain_access":minutes}]}`. Header `X-App-Usage`: `{"call_count","total_time","total_cputime"}`. Values are percentages.
- Throttle error codes: `80002` (Instagram BUC), `4`, `17`, `32`, `613`. Failed calls still count, so stop until the time in `estimated_time_to_regain_access`.

## Verified 2026-11-05 (Phase 3: write actions)

Sources: Comment Moderation guide, IG Comment, IG Comment replies, IG Media (Updating/Deleting), Content Publishing guide, IG User media (POST), IG User media_publish, IG Container, content_publishing_limit, Resumable Uploads (all `.md` pages under `developers.facebook.com/documentation/instagram-platform/`). The Instagram Login "Upload Media" page returned *Page not found*.

### Comments

- Permissions: Instagram Login `instagram_business_basic` + `instagram_business_manage_comments`; Facebook Login `instagram_basic` + `instagram_manage_comments` + `pages_read_engagement`. These are already requested in Phase 1.
- **Reply** `POST /<IG_COMMENT_ID>/replies` with `message` → `{"id": "<new comment id>"}`.
  - Only **top-level** comments: "replies to a reply will be added to the top-level comment". PageLens targets the top-level comment explicitly.
  - No replies to **hidden** comments, and none on live video.
  - Meta states no length limit. PageLens caps replies at 2200 characters, the caption limit.
- **Hide/unhide** `POST /<IG_COMMENT_ID>?hide=true|false` → `{"success": true}`. The token must belong to the media owner. The owner's own comments always stay visible, even when hidden.
- **Delete** `DELETE /<IG_COMMENT_ID>` → `{"success": true}`. The page contradicts itself about who can delete; the Limitations section says the **media owner** can. Treat that as unconfirmed until it's tried on a live account.
- `comment_enabled` toggling (`POST /<IG_MEDIA_ID>?comment_enabled=`) exists but is not in the plan. Not implemented.

### Posts: what is and isn't possible

- **Caption editing** is not documented (the IG Media "Updating" section covers only `comment_enabled`), so it's shown in the UI as unsupported.
- **Deleting a post** *is* documented, but only for Facebook Login (`instagram_manage_contents`; posts, Reels, stories and whole carousels). By owner decision it is **not** implemented; the UI shows it as a limitation.

### Publishing

- Permissions: Instagram Login `instagram_business_content_publish`; Facebook Login `instagram_content_publish` (+ `pages_read_engagement`, and the user needs MANAGE or CREATE_CONTENT on the Page). **Accounts connected before Phase 3 must reconnect** to grant them.
- **Flow:**
  1. `POST /<IG_ID>/media` → `{"id": container}`.
  2. Poll `GET /<container>?fields=status_code,status` until `FINISHED`.
  3. `POST /<IG_ID>/media_publish?creation_id=<container>` → `{"id": media}`.
- `status_code` values: `IN_PROGRESS`, `FINISHED`, `PUBLISHED`, `ERROR` (`status` then holds a subcode), `EXPIRED` (not published within **24 h**). Meta recommends polling once a minute for up to 5 minutes.
- **Container parameters:**
  - Image: `image_url` (no `media_type`).
  - Reel: `media_type=REELS`, `video_url`; optional `share_to_feed`, `cover_url`, `thumb_offset` (ms).
  - Story: `media_type=STORIES` + `image_url` or `video_url`.
  - Carousel: one child per item with `is_carousel_item=true` (`image_url`, or `media_type=VIDEO` + `video_url`), then the parent with `media_type=CAROUSEL&children=<ids>`. **2–20 items**; Reels can't be children, and caption, location and tags go on the parent only.
  - `alt_text`: images only, ≤ 1000 characters.
  - Caption: **≤ 2200 characters, ≤ 30 hashtags, ≤ 20 @-tags**. Stories don't support collaborators or `alt_text`, and PageLens sends no caption for stories.
- **Media must be reachable at a public URL** ("We cURL media"), with US-ASCII URLs.
  - Images: JPEG only, ≤ 8 MB, aspect 4:5 to 1.91:1, sRGB.
  - Reels: MP4/MOV (H.264/HEVC, AAC), 3 s – 15 min, ≤ 300 MB.
  - Story video: 3–60 s, ≤ 100 MB.
- **Resumable upload** (local video files), **Facebook Login only**:
  1. `POST /<IG_ID>/media` with `upload_type=resumable&media_type=REELS|STORIES|VIDEO` → `{"id", "uri": "https://rupload.facebook.com/ig-api-upload/v27.0/<container>"}`.
  2. `POST <uri>` with headers `Authorization: OAuth <token>`, `offset`, `file_size` and the raw file as the body → `{"success": true}`.

  To resume, check `video_status.uploading_phase.bytes_transferred` and continue from that offset. **Images can't be uploaded**; they always need a public `image_url`.
- **Limits:**
  - **50 published posts per rolling 24 h** (a carousel counts as one; one guide line says 100, which looks stale). Check with `GET /<IG_ID>/content_publishing_limit?fields=config,quota_usage`, which returns `quota_total` and `quota_duration`.
  - **400 containers per rolling 24 h**.
- Behaviour when publishing an already-published container is not documented. PageLens therefore checks the container's `status_code` before calling `media_publish`, never calls `media_publish` twice for a job, and never retries write calls automatically.

## Verified 2026-11-06: Windsor.ai connector API (read-only fallback)

Sources: [Windsor API docs](https://windsor.ai/api-documentation/), [pricing](https://windsor.ai/pricing/), [data sources and accounts](https://windsor.ai/pricing/data-sources-and-accounts/), and the public field catalogue `https://connectors.windsor.ai/instagram/fields` (137 fields, each with its `table`).

- **Request:** `GET https://connectors.windsor.ai/instagram?api_key=…&fields=a,b&date_from=YYYY-MM-DD&date_to=YYYY-MM-DD`.
  - The key is accepted **only as a query parameter**; header auth answers `{"error":"Not authorized"}`.
  - Other parameters: `date_preset` (`last_7d`…), `select_accounts`, `_renderer`, `refresh_interval` (default 6h).
  - Response: `{"data":[{...}]}`. Errors: `{"error":"..."}` or `{"error":{"code","message"}}`, with 400/401/403/404/429/500.
  - Limits: 600 requests a minute and 10,000 a day.
- **`date`:** for media, story and comment rows, `date` is the **publish date**, so `date_from`/`date_to` filter posts by publish date. On daily insight rows it is the metric day; still to confirm live.
- **Field tables PageLens requests separately:**
  - `user_info`: `account_id`, `username`, `followers_count` (today only)…
  - `user_insights_day`: `reach`, `follower_count` (new followers; none under 100 followers)
  - `user_insights_day_total_value`: `views`, `accounts_engaged`, `total_interactions`, `likes`, `comments`, `shares`, `saves`, `replies`, `profile_links_taps`
  - `media_info` + `media_insights`: `media_*`. `media_type` uses `REEL` for Reels, which PageLens maps to `VIDEO` + `REELS`.
  - `comments`: `comment_*`
  - stories: `story_*`
  - one table per audience breakdown: `audience_age_*`, `audience_gender_*`, `audience_country_*`, `city` + `audience_city_size`
- **Deprecated** (not requested): `impressions*`, `profile_views*`, `website_clicks_1d`, `media_impressions`, `media_plays`.
- **Plans:** Free is "1 user, 1 data source, 1 account", with 30 days of history and no backfill. One Instagram profile is one account, and organic Instagram is one data source. Basic costs $19/month (annual) or $23/month and covers 3 sources and 75 accounts. Windsor's pricing page **doesn't say whether the REST API works on the free plan**.

## Meta Business Suite content export (CSV import)

- Assumed columns: `Post ID, Account ID, Account username, Account name, Description, Duration (sec), Publish time, Permalink, Post type, Data comment, Date, Views, Reach, Likes, Shares, Follows, Comments, Saves`. Publish time is `MM/DD/YYYY HH:MM` in the viewer's local time, "Post type" is `IG image`, `IG carousel`, `IG reel` or `IG story`, and "Date" is `Lifetime`.
- This comes from community descriptions of the export, **not** from a Meta reference page (none exists). The importer matches headers by name and reports the columns it used, so a real export will show whether it fits.

## Verified 2026-12-03: first live account (Facebook Login)

The first real connection: @kafka.kaffee via Facebook Login, Graph API v27.0, app "Testing01". It's a new account (0 posts, 0 followers), so it confirms the connection and the call shapes, not real metric values.

- **App Dashboard (new apps):** the app's Instagram page is titled "Instagram API (Unified Login)". It shows a Facebook Login for Business *configuration ID*, but **no Instagram app ID or secret**, so PageLens's Instagram Login "Connect" can't be configured from it. Its step 2 "Generate access tokens" issues a **Facebook** user token (`EAA…`). `graph.instagram.com/me` rejects that token with `Invalid OAuth access token - Cannot parse access token`.
- **Use cases gate the Explorer's permissions:** the default Instagram use case offered only `instagram_basic`, `instagram_manage_messages`, `instagram_manage_comments` and `instagram_content_publish`. `instagram_manage_insights`, `pages_show_list`, `pages_read_engagement` and `business_management` had to be added to the app's use cases before the Graph API Explorer offered them.
- **A working token:** Graph API Explorer → *Get User Access Token* with `instagram_basic, instagram_manage_insights, pages_show_list, pages_read_engagement, business_management`, ticking the Page and the IG account in the popup. System-user tokens (Business Suite → System users) don't fit PageLens's Facebook flow.
- **`/me/accounts?fields=name,instagram_business_account{username}`** lists the Page *without* `instagram_business_account` until the IG account is connected to that Page. Here it was connected in Business Suite (IG account → Connected assets → Facebook Page). That needed the Page in the business portfolio first; with the Page outside the portfolio, Business Suite says "No Pages available to connect". The Page-side "Linked accounts" menu and the Instagram app's Edit profile → Page entry weren't present for this owner.
- **`fb_exchange_token` works** with `META_APP_ID`/`META_APP_SECRET` (200). The resulting token expires after about 60 days (stored expiry 2027-02-01).
- **Sync calls (all 200):** IG User profile, `/media` (empty), and 186 `/insights` calls (daily account insights 2026-09-03 → 2026-12-02, 91 days).
  - For this zero-activity account, daily metrics came back as **0, not missing**: reach, views, accounts_engaged, total_interactions, likes, comments, shares, saves, replies, profile_links_taps. `followers_count` was stored for the latest day only.
  - Audience demographics stored nothing and logged no warning (expected under 100 followers).
  - `account_type` is NULL for this Facebook Login account.

## Verified 2026-12-03: media links for the media cache

Docs read: IG Media (`reference/instagram-media.md`), IG Media children (`instagram-graph-api/reference/ig-media/children.md`), IG User stories. Then tried live on @kafka.kaffee (Facebook Login, v27.0) with one photo, one story and one Reel.

- **Fields:**
  - `media_type` is `CAROUSEL_ALBUM`, `IMAGE` or `VIDEO`; Reels are `VIDEO` with `media_product_type` `REELS`.
  - `thumbnail_url` is "only available on VIDEO media".
- **`media_url` can be omitted:**
  - for any video with copyrighted or licensed audio (including Instagram library audio), or flagged for copyright, even for the owner
  - for Reels whose owner turned off downloads, but only on endpoints reading *other* users' media
  - not for images or carousel containers, though a carousel's video children can be affected
  - Meta's advice: treat it as optional and fall back to `thumbnail_url` or `permalink`. PageLens keeps the cover and marks the post PARTIAL ("withheld by Meta").
- **`children`** is a public edge, "returned through field expansion". The children page doesn't list child fields; `permalink` can't be used on children.
  - PageLens requests `GET /{media-id}?fields=id,media_type,media_url,thumbnail_url,children{id,media_type,media_url,thumbnail_url}`, and retries without `children` if rejected.
  - **Not yet tried on a real carousel**: the account has none.
- **Live results:**
  - The single-media call returned 200 for the photo, the story and the Reel, during both a FULL and a STORIES run.
  - The Reel's `media_url` was a downloadable MP4. ffmpeg read it; it found no scene cut in this clip, so the fallback produced 4 evenly spaced frames.
  - The covers and images came from `*.cdninstagram.com` / `*.fbcdn.net`, and none redirected elsewhere.
  - A story's insights returned 400 ("not enough data"-type), but its links were fine.
- **The docs say nothing about how long CDN links stay valid, or about caching media.** PageLens fetches fresh links just before each download.

## Verified 2026-12-03: system user tokens from the "Unified Login" page

Checked live on @biaynainfantmassage, whose Facebook Page can't be linked to the developer's Page.

- App Dashboard → Use cases → Instagram API (Unified Login) → **Generate access tokens** lists Instagram accounts that have the Instagram Tester role, each with its Instagram account ID and a **Generate token** button.
- The token starts with `EAA` even when you choose "Continue with Instagram". Meta's Access Token Debugger shows: **Type System User**, app Testing01, **Expires Never**, **Data Access Expires Never**, scopes `instagram_basic`, `instagram_manage_comments`, `instagram_manage_insights`, `instagram_content_publish`, `instagram_manage_messages`, `public_profile`, every granular scope "Applies to all objects". There is no Page scope.
- It works on `graph.facebook.com` with the Instagram account ID: `GET /v27.0/{ig-id}?fields=id,username,followers_count,media_count` returned the account. `/me/accounts` returns an empty list, so the Page-based lookup can't find it, and `graph.instagram.com` rejects it ("Cannot parse access token").
- **PageLens:** Accounts → Paste a token → Facebook Login, plus the Instagram account ID. It skips the long-lived exchange and the Page lookup, stores the token with no expiry, and syncs it like any Facebook Login account (same hosts and metrics).
- Still to check: whether every Facebook Login metric and the stories, comments and media-link calls work with this token type (see the first sync).

## Verified 2026-12-03: subcode 2108006 (media without insights)

Seen live on @biaynainfantmassage's first sync (run 10, 339 posts). **Not in Meta's docs**: the media insights reference and the insights guide (both read 2026-12-03) don't mention it. They only say missing data comes back as an empty data set, and that media of personal accounts has no insights.

- `GET /{media-id}/insights` returned HTTP 400, code 100, **subcode 2108006** for 29 of the account's oldest posts. Every metric failed: the combined request and each metric on its own (377 calls, no exceptions). The message is commonly reported as "Media Posted Before Business Account Conversion", but that meaning is unconfirmed.
- **PageLens:** on this subcode it skips the per-metric retries for that post and records all requested metrics as unsupported (`extra_metrics._unsupported`), never as 0. That saves 13 calls per such post on a first sync.

## Verified 2026-12-04: `reposts` media metric

Sources: [Media insights reference](https://developers.facebook.com/docs/instagram-platform/reference/instagram-media/insights) and the [Instagram Platform changelog](https://developers.facebook.com/docs/instagram-platform/changelog), read 2026-12-04.

- `GET /{media-id}/insights?metric=reposts`: "The number of reposts on the IG media minus the number of deleted reposts." Media types `FEED`, `REELS`, `STORY`; lifetime only; no login-type restriction (unlike `total_likes` etc.). Added in the changelog entry of 2025-12-03, "applies to all versions".
- The same entry adds `reposts` to user (account) insights. Not used by PageLens yet.
- 2026-04-22: `reposts_count` is also an IG Media **field** (`?fields=reposts_count`), for Facebook Login apps. Not used; the insights metric covers both login types.
- **PageLens:** `reposts` is requested for FEED, REELS and STORY (`instagram-metrics.yml`) and stored in the snapshot column `reposts` (V7), so the posts list can sort by it. If a media item rejects it, the usual fallback records it as unsupported, never 0.
- Still to check live: that both accounts return it, including carousels.

## Verified 2026-12-04: single-post refresh

- The per-post Refresh reads `GET /{ig-media-id}?fields=id,caption,media_type,media_product_type,permalink,thumbnail_url,media_url,timestamp,like_count,comments_count,shortcode`: the IG Media node with the same fields as the `/{ig-user-id}/media` edge (IG Media reference, read 2026-12-03 for the media cache). It retries with the minimal field set if Meta rejects a field. Both login types. Then the usual `/{ig-media-id}/insights` and `/{ig-media-id}/comments` calls.

## Verified 2026-12-04: usage headers and comment limits

Sources: [Rate limiting](https://developers.facebook.com/docs/graph-api/overview/rate-limiting/) (Instagram section, anchor `#instagram-platform`) and the [IG Media comments reference](https://developers.facebook.com/documentation/instagram-platform/instagram-graph-api/reference/ig-media/comments.md), read 2026-12-04.

- Instagram Platform calls (except messaging) count against the app's call count: "Calls within 24 hours = 4800 * Number of Impressions" (impressions of the account's content in the last 24 h). The general text says BUC limits apply to the Instagram Platform; the docs don't split Facebook Login and Instagram Login here.
- `X-Business-Use-Case-Usage` entries (`type: instagram`): `call_count` = percentage of allowed calls (the field text says "rolling one hour window", the Instagram section says 24 h), `total_cputime` and `total_time` = percentages of the processing budget, `estimated_time_to_regain_access` in minutes. "When total_cputime reaches 100, calls may begin to be throttled" (same for total_time). No recommended slow-down threshold; failed calls still count.
- Live: the 342-post insights refresh of  (system user token) peaked at 6 % (`call_count` 3, `total_cputime` 6).
- **PageLens:** `GET /api/usage` returns the newest recorded header per account (last 24 h), split into the three percentages; the UI shows the highest as a bar (Overview, Accounts) with the slow-down (75 %) and stop (95 %) thresholds. A reading older than an hour is labelled "earlier".
- Comments edge: "Returns a maximum of 50 comments per query", newest first, top-level only (replies via the `replies` field), "Comments cannot be filtered by timestamp". **No time window**: the 14 days are PageLens's own `pagelens.sync.comment-days`.
- Live: comments of a biayna post were read with the system user token (per-post refresh, 2026-12-04), so the token's scopes cover comments.

## Verified 2026-12-04: API catalog (dashboard "Meta API" page)

Sources, read 2026-12-04 (Graph API v27.0, "The latest version is: v27.0"): the Instagram Platform `llms.txt` index, `reference.md`, and the reference pages for IG User, IG Media, IG Comment, IG User media, IG Container, IG Hashtag Search and IG Hashtag. The edge lists on the IG User and IG Media pages supplied the rest.

- Each catalog entry is in `core/src/main/resources/meta-api-catalog.json`. Entries marked `inferred` come only from the index or the edge lists, so their method and permissions are unconfirmed. Read the reference page before building one.
- From the reference pages:
  - `POST /{ig-media-id}?comment_enabled=` toggles comments on a post (not on live video). It needs `instagram_manage_comments`.
  - `DELETE /{ig-media-id}` works with Facebook Login only and needs `instagram_manage_contents`. The page's syntax line says POST, but its example uses DELETE.
  - The hashtag endpoints (`ig_hashtag_search`, `/{ig-hashtag-id}` and its `top_media` and `recent_media` edges) work with Facebook Login only.
    - They need the "Instagram Public Content Access" feature.
    - At most 30 unique hashtags per 7 days.
    - They return no view, save, share or repost counts.
  - Containers expire after 24 h. An account can create 400 containers per rolling 24 h. `copyright_check_status` is a container field PageLens doesn't request.
  - `live_media`, `collaborative_media`, `collaborators` and `ordered_comments` are Facebook Login only.
- The IG User and IG Media pages list three setups:
  - Unified Login: graph.facebook.com with a Business Integration System User token.
  - Instagram Login: graph.instagram.com.
  - Facebook Login: graph.facebook.com.
- Messaging and the Conversations API appear under the Instagram Login section of the index. No Facebook Login variant was confirmed, so the catalog leaves them out.
- No page read marked an endpoint deprecated.

## Still to verify (needs a live account)

- [ ] **Windsor:** each field group (profile, daily, daily totals, media, comments, stories, audience) works with a real key; `date` on daily rows is the metric day; the API works on the free plan.
- [ ] **Business Suite CSV:** real column names and the time format of an actual export.

- [ ] Who may delete a comment (media owner vs comment author); the reference contradicts itself.
- [ ] Error returned when `media_publish` is called for a container that is already `PUBLISHED`.
- [ ] Whether Instagram Login supports resumable (local file) upload. Its Upload Media page was missing; PageLens allows local upload only for Facebook Login.

- [ ] Whether Instagram Login and Facebook Login accept `http://localhost:8080/auth/callback`. Fallback: paste a dashboard-generated token. (Still open: the first account, 2026-12-03, was connected with a pasted Graph API Explorer token.)
- [ ] Media fields, media insights and comments on real posts. The first live account has had 3 posts since 2026-12-03 (photo, story, Reel); the metrics themselves are still to be reviewed.
- [ ] `children{…}` field expansion on a real carousel (media cache).
- [ ] What `media_url` looks like for a Reel with copyrighted music (expect: omitted, cover only).
- [ ] `media_product_type` and `caption` availability with Instagram Login.
- [ ] IG Comment fields `like_count`, `hidden`.
- [ ] `/stories` with Instagram Login.
- [ ] Day boundary time zone of account insights.
- [ ] Replace hand-written test fixtures with recorded real responses (tokens and personal data scrubbed).
- [ ] Webhooks as an alternative to polling for comments and stories (optional, later).
