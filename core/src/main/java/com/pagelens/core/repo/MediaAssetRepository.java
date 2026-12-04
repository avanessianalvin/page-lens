package com.pagelens.core.repo;

import static com.pagelens.core.repo.Db.instant;
import static com.pagelens.core.repo.Db.integer;
import static com.pagelens.core.repo.Db.lng;
import static com.pagelens.core.repo.Db.ts;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** Metadata of cached media files ({@code media_asset}) and the cache state on {@code media}. */
@Repository
public class MediaAssetRepository {

    /** VIDEO: the original MP4, kept only on request (V6). Not an image: {@link #forMedia} leaves it out. */
    public enum Kind { IMAGE, COVER, FRAME, VIDEO }

    /** CLEARED: the owner deleted the cache; automatic syncs skip the post until it is cached by hand. */
    public enum CacheStatus { PENDING, CACHED, PARTIAL, UNAVAILABLE, FAILED, CLEARED }

    public record Asset(long id, long mediaId, Kind kind, Integer itemIndex, Integer frameIndex, Long positionMs,
                        String path, Integer width, Integer height, long bytes, String sha256, Instant fetchedAt,
                        Long durationMs) {
    }

    public record NewAsset(Kind kind, Integer itemIndex, Integer frameIndex, Long positionMs, String path,
                           Integer width, Integer height, long bytes, String sha256) {
    }

    /** A post the cache step should work on. */
    public record CacheTarget(long id, long accountId, String igMediaId, String mediaType, boolean story,
                              Instant postedAt) {
    }

    /** Cache state of one post, for the MCP tool and the dashboard. */
    public record PostCache(String status, String error, Instant cachedAt) {
    }

    private final JdbcClient jdbc;

    public MediaAssetRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Replaces the image rows of a post (the files are replaced by the caller). A kept VIDEO row stays. */
    public void replaceAll(long mediaId, List<NewAsset> assets, Instant at) {
        jdbc.sql("DELETE FROM media_asset WHERE media_id = :m AND kind <> 'VIDEO'").param("m", mediaId).update();
        insert(mediaId, assets, at);
    }

    /** Replaces only the frame rows of a single (non-carousel) post; its cover and video rows stay. */
    public void replaceFrames(long mediaId, List<NewAsset> frames, Instant at) {
        jdbc.sql("DELETE FROM media_asset WHERE media_id = :m AND kind = 'FRAME' AND item_index IS NULL")
                .param("m", mediaId).update();
        insert(mediaId, frames, at);
    }

    private void insert(long mediaId, List<NewAsset> assets, Instant at) {
        for (NewAsset a : assets) {
            jdbc.sql("""
                            INSERT INTO media_asset (media_id, kind, item_index, frame_index, position_ms, path, width,
                                                     height, bytes, sha256, fetched_at)
                            VALUES (:m, :kind, :item, :frame, :pos, :path, :w, :h, :bytes, :sha, :at)
                            """)
                    .param("m", mediaId).param("kind", a.kind().name()).param("item", a.itemIndex())
                    .param("frame", a.frameIndex()).param("pos", a.positionMs()).param("path", a.path())
                    .param("w", a.width()).param("h", a.height()).param("bytes", a.bytes()).param("sha", a.sha256())
                    .param("at", ts(at)).update();
        }
    }

    /**
     * A post's images in display order: item by item; per item the image or cover first, then frames in time order.
     * A kept video is not included ({@link #video}).
     */
    public List<Asset> forMedia(long mediaId) {
        return jdbc.sql("""
                        SELECT * FROM media_asset WHERE media_id = :m AND kind <> 'VIDEO'
                        ORDER BY COALESCE(item_index, -1), CASE kind WHEN 'FRAME' THEN 1 ELSE 0 END,
                                 COALESCE(frame_index, -1)
                        """)
                .param("m", mediaId).query(MediaAssetRepository::asset).list();
    }

    /** The kept original video of a post, if any. */
    public Optional<Asset> video(long mediaId) {
        return jdbc.sql("SELECT * FROM media_asset WHERE media_id = :m AND kind = 'VIDEO' ORDER BY id DESC LIMIT 1")
                .param("m", mediaId).query(MediaAssetRepository::asset).optional();
    }

    /** Stores (or replaces) the kept original video row of a post. */
    public void putVideo(long mediaId, NewAsset video, Long durationMs, Instant at) {
        deleteVideo(mediaId);
        jdbc.sql("""
                        INSERT INTO media_asset (media_id, kind, item_index, frame_index, position_ms, path, width, height,
                                                 bytes, sha256, fetched_at, duration_ms)
                        VALUES (:m, 'VIDEO', NULL, NULL, NULL, :path, :w, :h, :bytes, :sha, :at, :dur)
                        """)
                .param("m", mediaId).param("path", video.path()).param("w", video.width()).param("h", video.height())
                .param("bytes", video.bytes()).param("sha", video.sha256()).param("at", ts(at)).param("dur", durationMs)
                .update();
    }

    public void deleteVideo(long mediaId) {
        jdbc.sql("DELETE FROM media_asset WHERE media_id = :m AND kind = 'VIDEO'").param("m", mediaId).update();
    }

    /** Removes every asset row of a post and marks it CLEARED (the caller deletes the files). */
    public void clear(long mediaId, Instant at) {
        jdbc.sql("DELETE FROM media_asset WHERE media_id = :m").param("m", mediaId).update();
        jdbc.sql("""
                        UPDATE media SET cache_status = 'CLEARED', cache_error = NULL, cache_attempts = 0, cached_at = :at
                        WHERE id = :id
                        """)
                .param("at", ts(at)).param("id", mediaId).update();
    }

    /** One post as a cache target (manual actions), whatever its age or status. */
    public Optional<CacheTarget> target(long mediaId) {
        return jdbc.sql("SELECT id, account_id, ig_media_id, media_type, is_story, posted_at FROM media WHERE id = :id")
                .param("id", mediaId)
                .query((rs, n) -> new CacheTarget(rs.getLong("id"), rs.getLong("account_id"),
                        rs.getString("ig_media_id"), rs.getString("media_type"), rs.getBoolean("is_story"),
                        instant(rs, "posted_at")))
                .optional();
    }

    public Optional<Asset> find(long assetId) {
        return jdbc.sql("SELECT * FROM media_asset WHERE id = :id").param("id", assetId)
                .query(MediaAssetRepository::asset).optional();
    }

    public long totalBytes() {
        return jdbc.sql("SELECT COALESCE(SUM(bytes), 0) FROM media_asset").query(Long.class).single();
    }

    public long assetCount() {
        return jdbc.sql("SELECT count(*) FROM media_asset").query(Long.class).single();
    }

    /**
     * Posts to cache, newest first: among the latest {@code last} non-story posts and the stories posted since
     * {@code storiesSince}, those not cached yet, or failed fewer than {@code maxAttempts} times.
     */
    public List<CacheTarget> pending(long accountId, int last, Instant storiesSince, int maxAttempts, int limit,
                                     boolean storiesOnly) {
        return jdbc.sql("""
                        SELECT id, account_id, ig_media_id, media_type, is_story, posted_at FROM (
                            SELECT * FROM (
                                SELECT * FROM media WHERE account_id = :acc AND is_story = FALSE AND NOT :storiesOnly
                                ORDER BY posted_at DESC NULLS LAST LIMIT :last
                            ) latest
                            UNION ALL
                            SELECT * FROM media WHERE account_id = :acc AND is_story = TRUE AND posted_at >= :since
                        ) c
                        WHERE cache_status IS NULL OR cache_status = 'PENDING'
                           OR (cache_status = 'FAILED' AND cache_attempts < :maxAttempts)
                        ORDER BY posted_at DESC NULLS LAST
                        LIMIT :limit
                        """)
                .param("acc", accountId).param("storiesOnly", storiesOnly).param("last", Math.max(last, 0))
                .param("since", ts(storiesSince)).param("maxAttempts", maxAttempts).param("limit", limit)
                .query((rs, n) -> new CacheTarget(rs.getLong("id"), rs.getLong("account_id"),
                        rs.getString("ig_media_id"), rs.getString("media_type"), rs.getBoolean("is_story"),
                        instant(rs, "posted_at")))
                .list();
    }

    /** Records a cache attempt. FAILED counts towards the retry limit; any other outcome resets it. */
    public void markResult(long mediaId, CacheStatus status, String error, Instant at) {
        jdbc.sql("""
                        UPDATE media SET cache_status = :status, cache_error = :error,
                            cache_attempts = CASE WHEN :status = 'FAILED' THEN cache_attempts + 1 ELSE 0 END,
                            cached_at = CASE WHEN :status = 'FAILED' THEN cached_at ELSE :at END
                        WHERE id = :id
                        """)
                .param("status", status.name()).param("error", error).param("at", ts(at)).param("id", mediaId).update();
    }

    /** Makes failed posts eligible again ("Re-cache failed"). Returns how many. */
    public int resetFailed() {
        return jdbc.sql("UPDATE media SET cache_status = NULL, cache_attempts = 0 WHERE cache_status = 'FAILED'")
                .update();
    }

    public PostCache postCache(long mediaId) {
        return jdbc.sql("SELECT cache_status, cache_error, cached_at FROM media WHERE id = :id").param("id", mediaId)
                .query((rs, n) -> new PostCache(rs.getString("cache_status"), rs.getString("cache_error"),
                        instant(rs, "cached_at")))
                .optional().orElse(new PostCache(null, null, null));
    }

    /** Post counts by cache status (NULL reported as PENDING). */
    public Map<String, Long> statusCounts() {
        Map<String, Long> out = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT COALESCE(cache_status, 'PENDING') AS s, count(*) AS n FROM media
                        GROUP BY COALESCE(cache_status, 'PENDING') ORDER BY 1
                        """)
                .query((rs, n) -> out.put(rs.getString("s"), rs.getLong("n"))).list();
        return out;
    }

    private static Asset asset(ResultSet rs, int row) throws SQLException {
        return new Asset(rs.getLong("id"), rs.getLong("media_id"), Kind.valueOf(rs.getString("kind")),
                integer(rs, "item_index"), integer(rs, "frame_index"), lng(rs, "position_ms"), rs.getString("path"),
                integer(rs, "width"), integer(rs, "height"), rs.getLong("bytes"), rs.getString("sha256"),
                instant(rs, "fetched_at"), lng(rs, "duration_ms"));
    }
}
