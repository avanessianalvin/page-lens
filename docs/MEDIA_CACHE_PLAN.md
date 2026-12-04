# Plan: local media cache for visual analysis (Option A)

Status: **built and verified live on 2026-12-03** (CHANGELOG "Local media cache"; API_NOTES "Verified 2026-12-03: media links"). The owner approved Option A with video frames on 2026-12-03 and answered the open questions the same day (see "Owner decisions" at the end).

Differences from the plan below, as built:
- The cache step runs **last** in a FULL sync (not straight after `media`), so a rate limit hits the optional downloads rather than the insights.
- **Not built:** a `hasMedia` flag on `get_top_posts`/`get_bottom_posts` (only `list_posts` and `get_post_details` have it), and a dedicated "cache full" alert. A full cache shows as an error on the sync run, which makes the run PARTIAL.
- Settings are stored in a generic `app_setting` table.
- **Added 2026-12-04, manual actions** (owner request): per-post Cache / Re-cache (any post, any age), Keep original video, Delete cache (status `CLEARED`, skipped by syncs), Cache selected (background queue), a Media column with badges and a cache-status filter on the Posts page, file locations on Post detail. `get_post_media` names a kept video (size, duration, file) but doesn't send it. Migration `V6__media_cache_video.sql`. Kept videos are also the starting point for a possible future feature: audio extraction and a transcript for Claude, or more frames without a new download.

## Goal

Let Claude see what was posted, as well as the numbers, so it can relate visual features to performance (faces, text on the first frame, colours, product shots vs lifestyle, Reel openings).

To do that, sync downloads each post's visuals into a local folder, and a new MCP tool hands them to Claude as images. As a side effect, the dashboard serves thumbnails from the local copies, so they stop breaking when Meta's links expire.

## What is cached

| Post type | Stored |
|---|---|
| Image | The image, resized: longest side ≤ 1568 px, JPEG |
| Video / Reel | The cover (`thumbnail_url`), the first frame (the "hook"), and **one frame at each scene change** (ffmpeg scene detection, see below). |
| Carousel | **Every item** (up to 20): images as above, video items with their frames. Carousel items need the `children` field, which sync doesn't request yet. |
| Story | The same as image or video. Stories have to be cached during the 3-hourly stories run, because they disappear after 24 h. |

- **The MP4 itself is not kept** (owner decision). It's downloaded to a temp file, frames are extracted, then it's deleted. A new download is possible later only while the post still exists on Instagram and the token is valid: a fresh link costs one Graph call. Deleted posts and expired stories can't be fetched again.
- **Audio and speech are out of scope.** A transcript would need a speech-to-text tool; that's a separate decision.

## Design

### Storage

- Folder: `PAGELENS_MEDIA_DIR`, default `media-cache/` in the working directory, added to `.gitignore`. Layout: `media-cache/<account_id>/<ig_media_id>/cover.jpg`, `frame-1.jpg` … and `item-<n>/...` for carousels.
- **New migration `V5__media_cache.sql`** adds a table `media_asset`:
  - columns: `media_id` FK, `kind` (`IMAGE`, `COVER`, `FRAME`), `item_index`, `frame_index`, `position_ms`, `path` (relative to the media folder), `width`, `height`, `bytes`, `sha256`, `fetched_at`
  - a `media_cache_status` on `media` (`PENDING`, `CACHED`, `PARTIAL`, `UNAVAILABLE`, `FAILED`) plus `cache_error`
  - the DB holds metadata only; the files live on disk.
- Cap: `PAGELENS_MEDIA_MAX_GB` (default 5). When it's exceeded, new downloads stop with an alert. Nothing is deleted automatically.

### Sync: a new `media-cache` step in `core/.../media/`

- `MediaCacheService` runs as a **sync step after `media`**, for posts whose cache status is `PENDING` or `FAILED`, at most `PAGELENS_MEDIA_CACHE_BATCH` posts (default 20) per run.
  - **Scope: the latest `PAGELENS_MEDIA_CACHE_LAST` posts per account** (default 50), plus stories. Older posts aren't cached. Raising the number later makes the next runs fill in the gap.
  - The step fails independently, like every other step: a failure makes the run `PARTIAL`, never stops the run.
- **Downloads from Meta's CDN** (`*.cdninstagram.com`, `*.fbcdn.net`), not from the Graph API:
  - use a separate HTTP client with timeouts and a size limit per file
  - follow redirects only to those hosts
  - **mask the signed query strings in logs** via `SecretMasker`
  - CDN downloads don't count against the Graph rate limit; the `/children` calls do, and go through `GraphApiClient` as usual.
- **Expired links:**
  - Recent posts have fresh links from the `media` step.
  - For older posts, the cache step first re-reads the post's fields (`GET /{media-id}?fields=media_url,thumbnail_url,children{media_type,media_url,thumbnail_url}`) to get fresh links. Carousel items come in the same call through field expansion, so it's **one Graph call per post**, counted against the rate limit and capped by the batch.
  - When Meta omits `media_url` (copyright), the post is marked `UNAVAILABLE`, and the cover is still cached if there is one.
- **Images:** decoded and resized with Java ImageIO, so no extra dependency.
- **Video frames:**
  - Extracted with **ffmpeg/ffprobe**, called as external programs. `PAGELENS_FFMPEG_DIR` names the folder holding `ffmpeg.exe` and `ffprobe.exe`; empty means use PATH. On this machine it's `C:\ROOT\ffmpeg\bin` (ffmpeg 9.1, gyan.dev essentials build, installed 2026-12-03).
  - **Scene detection:**
    - one ffmpeg pass with `select='eq(n,0)+gt(scene,T)'`, `-fps_mode vfr`, scaled to ≤ `max-px`; `showinfo` gives each frame's timestamp
    - `T` = `scene-threshold`, default 0.3 (0–1; lower catches more cuts)
    - cuts closer than `min-gap` (default 1 s) to the previous kept frame are dropped
    - if more than `max-frames` remain (default 10), keep the highest scene scores, in time order
    - a video with no detected cut (one static shot) falls back to `fallback-frames` evenly spaced frames (default 3)
  - Without ffmpeg (folder wrong or missing), videos keep only the cover. The status is `PARTIAL`, with one warning per run, not per post.
  - The process gets argument lists only (no shell) and a timeout. The temp files are always deleted.

### MCP: a new read tool `get_post_media`

- Input: `post_id` (required), `max_images` (default 5, max 10), `include` (`cover`, `frames`, `items`; default all).
- Output: a short text block (post id, type, what each image is, e.g. "frame 2 at 0:07 of 0:21"), then the images as **MCP `ImageContent`** (base64 JPEG). The SDK supports it; today every tool returns text only.
- **It reads local files only** and never calls Instagram, keeping the rule for read tools.
  - If nothing is cached, it says so and suggests `sync_now`.
  - Its description tells Claude that images are expensive, so it should take a few posts (e.g. the top 3 and bottom 3), not all of them.
- Optional: `list_posts`, `get_top_posts` and `get_bottom_posts` gain a `has_media` flag, so Claude knows which posts it can look at.
- An MCP prompt `visual_analysis`, a ready-made "compare the visuals of the top and bottom posts" workflow (built 2026-12-03, after the rest).

### Dashboard

- `GET /api/media/{id}/assets` lists a post's assets; `GET /api/media/assets/{assetId}` streams one file (logged-in only; path resolved from the DB, never from user input).
- The Posts page and Post detail use the local cover when one exists and fall back to Meta's link otherwise. Post detail gets a small strip showing the frames.
- Settings: the cache folder, its size and post counts by status, and a "Re-cache failed" button.

### Purge, backup, export

- `AccountPurgeService` also deletes the account's media folder and its `media_asset` rows.
- **Nightly backups don't include the cache** (it can be big). RUNBOOK will say how to back it up separately. Note that it can't always be rebuilt, because deleted posts and expired stories are gone from Meta.
- Exports stay as they are (metadata only).

## Meta API checks before coding

Per the working rules, check Meta's current docs first and record the findings with a date in API_NOTES:

- the `/children` edge fields for carousels with both login types
- whether `media_url` is returned for VIDEO/REELS (it's an MP4) and when it's omitted
- whether `thumbnail_url` is returned for Reels with Instagram Login
- how long CDN links live (to decide how soon the cache step must run)
- stories `media_url` within the 24 h window

## Work steps

1. API_NOTES research (above).
2. `V5` migration, `MediaAssetRepository`, and `MediaCacheProperties` (`dir`, `max-gb`, `last`, `batch`, `scene-threshold`, `min-gap`, `max-frames`, `fallback-frames`, `max-px`, `ffmpeg-dir`, `download-timeout`, `max-file-mb`). The frame settings are also shown, and editable, on the Settings page.
3. `CdnDownloader`: host allowlist, size cap, masked logging.
4. `ImageResizer` (ImageIO) and `FrameExtractor` (ffmpeg wrapper, with the "missing ffmpeg" fallback).
5. `MediaCacheService`, and the step wired into `SyncService.full` and the stories run. Add `/children` to `InstagramApi`.
6. MCP `get_post_media` and the `has_media` flags, plus a glossary note.
7. REST endpoints, dashboard thumbnails, the frame strip and the Settings panel. Then `gen:api` and `npm run build`.
8. Purge integration, `.gitignore`, RUNBOOK (installing ffmpeg, the cache folder, backups) and SETUP; CHANGELOG.
9. **Tests:**
   - `FakeGraphApi` serves fixture images and a tiny test MP4, plus the `/children` fixtures.
   - The ffmpeg tests are **skipped when ffmpeg is missing**, the same pattern as Docker.
   - The MCP test checks that `ImageContent` is well-formed and that stdout stays JSON-RPC only.
   - The tests also cover the size cap, the host allowlist and purge.
   - Keep the 70 % coverage floor.
10. Live check: post one image and one Reel on @kafka.kaffee, sync, and have Claude call `get_post_media`.

Rough size: comparable to a small phase (2–3 sessions).

## Owner decisions (2026-12-03)

1. **ffmpeg:** installed as a standalone exe at `C:\ROOT\ffmpeg\bin`, because winget isn't available on this machine. PageLens calls it as an external program; PATH wasn't changed.
2. **Disk cap:** 5 GB.
3. **Original videos:** not kept, frames only. Changed 2026-12-04: the owner can keep a post's original video by hand (Posts page), stored in the cache next to its frames and counted toward the cap. Syncs still keep frames only. Also 2026-12-04: the owner can attach their own copy of a video post (one Meta withholds, or the original file); it is kept and its frames are taken from it.
4. **Frames:** one per scene change instead of a fixed count. The threshold, minimum gap and maximum frames are settings.
5. **Scope:** the latest X posts per account, as a setting (default 50).

## Meta limits that apply

- **Graph API calls** (the fresh-link reads that include carousel items) count against the Instagram budget: 4800 × impressions per 24 h, rolling, per app and account.
  - PageLens already reads the usage headers, slows down at 75 % and stops at 95 %.
  - The cache adds about one call per post, once.
- **CDN downloads** of the image and video files are not Graph API calls and don't count against that budget.
  - Meta documents no quota or bandwidth limit for them.
  - The links are signed and expire, and heavy automated downloading could be throttled. So downloads run one at a time, in small batches.
- **What Meta keeps:** `/media` returns at most the 10,000 most recent posts, stories are available for 24 h, and account insights go back 90 days.
- **Meta's Platform Terms:** the data is for the owner's own analysis. Don't redistribute the media, and delete the cache when an account is purged.
