-- Manual media cache actions (Posts page): kept original videos and cleared posts.
--   media_asset.kind gains VIDEO: the original MP4 of a video post, kept only when the owner asks for it.
--     It lives next to the post's frames (video.mp4), counts toward the cache size cap, and survives a re-cache.
--   media.cache_status gains CLEARED: the owner deleted the post's cache; automatic syncs leave it alone until
--     it is cached again by hand.
ALTER TABLE media_asset ADD COLUMN duration_ms BIGINT;
