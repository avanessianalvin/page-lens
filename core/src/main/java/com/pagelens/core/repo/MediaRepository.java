package com.pagelens.core.repo;

import static com.pagelens.core.repo.Db.instant;
import static com.pagelens.core.repo.Db.lng;
import static com.pagelens.core.repo.Db.ts;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.pagelens.core.instagram.IgModels.IgMedia;

@Repository
public class MediaRepository {

    /**
     * Media row plus its latest insight snapshot (nullable), its local cover image (media cache; nullable) and
     * what the media cache holds for it.
     */
    public record Post(long id, long accountId, String igMediaId, String mediaType, String productType, String caption,
                       String permalink, String thumbnailUrl, String mediaUrl, Instant postedAt, boolean story,
                       Long likeCount, Long commentsCount, Instant lastInsightsAt, InsightRepository.Snapshot latest,
                       Long coverAssetId, CacheSummary cache) {
    }

    /**
     * What the media cache holds for one post. {@code status} is NULL until the first attempt. {@code newerPosts}
     * counts the account's newer non-story posts, so the post is within the "latest N" sync scope when it is
     * below N.
     */
    public record CacheSummary(String status, String error, Instant cachedAt, int images, int covers, int frames,
                               Long videoAssetId, Long videoBytes, Long videoDurationMs, long newerPosts) {
    }

    /** What the sync engine needs to decide what to refresh. */
    public record SyncCandidate(long id, String igMediaId, String productType, boolean story, Instant postedAt,
                                Instant lastInsightsAt) {
    }

    /**
     * {@code cache} filters by media cache state: CACHED, PARTIAL, NOT_CACHED (never tried, pending or cleared),
     * FAILED, UNAVAILABLE or HAS_VIDEO (a kept original video); null = all.
     */
    public record PostQuery(long accountId, Instant from, Instant to, String type, String sort, boolean ascending,
                            int limit, int offset, String cache) {
        public PostQuery(long accountId, Instant from, Instant to, String type, String sort, boolean ascending,
                         int limit, int offset) {
            this(accountId, from, to, type, sort, ascending, limit, offset, null);
        }
    }

    public static final Set<String> CACHE_FILTERS = Set.of("CACHED", "PARTIAL", "NOT_CACHED", "FAILED", "UNAVAILABLE",
            "HAS_VIDEO");

    public record Page<T>(List<T> items, long total) {
    }

    /** API sort keys → SQL expressions (whitelist, never interpolate user input). */
    private static final Map<String, String> SORTS = Map.of(
            "posted_at", "m.posted_at", "reach", "s.reach", "views", "s.views", "likes", "COALESCE(s.likes, m.like_count)",
            "comments", "COALESCE(s.comments, m.comments_count)", "shares", "s.shares", "saves", "s.saves",
            "follows", "s.follows", "total_interactions", "s.total_interactions", "reposts", "s.reposts");
    public static final Set<String> SORT_KEYS = SORTS.keySet();

    private static final String POST_SELECT = """
            SELECT m.id, m.account_id, m.ig_media_id, m.media_type, m.media_product_type, m.caption, m.permalink,
                   m.thumbnail_url, m.media_url, m.posted_at, m.is_story, m.like_count, m.comments_count,
                   m.last_insights_at,
                   (SELECT a.id FROM media_asset a WHERE a.media_id = m.id
                    AND a.kind <> 'VIDEO'
                    ORDER BY COALESCE(a.item_index, -1), CASE a.kind WHEN 'FRAME' THEN 1 ELSE 0 END,
                             COALESCE(a.frame_index, -1) LIMIT 1) AS cover_asset_id,
                   m.cache_status, m.cache_error, m.cached_at, c.c_images, c.c_covers, c.c_frames, c.c_video_id,
                   c.c_video_bytes, c.c_video_ms,
                   (SELECT count(*) FROM media n WHERE n.account_id = m.account_id AND n.is_story = FALSE
                      AND n.posted_at > m.posted_at) AS c_newer,
                   s.id AS s_id, s.captured_at AS s_captured_at, s.reach AS s_reach, s.views AS s_views,
                   s.likes AS s_likes, s.comments AS s_comments, s.shares AS s_shares, s.saves AS s_saves,
                   s.follows AS s_follows, s.total_interactions AS s_total_interactions,
                   s.profile_visits AS s_profile_visits, s.avg_watch_time_ms AS s_avg_watch_time_ms, s.reposts AS s_reposts,
                   s.extra_metrics AS s_extra_metrics
            FROM media m
            LEFT JOIN LATERAL (
                SELECT * FROM media_insight_snapshot x WHERE x.media_id = m.id ORDER BY x.captured_at DESC LIMIT 1
            ) s ON TRUE
            LEFT JOIN LATERAL (
                SELECT count(CASE WHEN a.kind = 'IMAGE' THEN 1 END) AS c_images,
                       count(CASE WHEN a.kind = 'COVER' THEN 1 END) AS c_covers,
                       count(CASE WHEN a.kind = 'FRAME' THEN 1 END) AS c_frames,
                       max(CASE WHEN a.kind = 'VIDEO' THEN a.id END) AS c_video_id,
                       max(CASE WHEN a.kind = 'VIDEO' THEN a.bytes END) AS c_video_bytes,
                       max(CASE WHEN a.kind = 'VIDEO' THEN a.duration_ms END) AS c_video_ms
                FROM media_asset a WHERE a.media_id = m.id
            ) c ON TRUE
            """;

    private final JdbcClient jdbc;

    public MediaRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Idempotent upsert on the Instagram media id; returns the PageLens id. The new raw JSON replaces the stored one. */
    public long upsert(long accountId, IgMedia m, boolean story, String rawJson) {
        return upsert(accountId, m, story, rawJson, true);
    }

    /**
     * Idempotent upsert on the Instagram media id; returns the PageLens id. Values the source didn't return
     * (null, or an UNKNOWN media type) never overwrite stored ones, so a partial source such as a CSV export can
     * run alongside a full one.
     *
     * @param replaceRaw false for a secondary source (CSV import): its raw row is stored only when there is none yet
     */
    public long upsert(long accountId, IgMedia m, boolean story, String rawJson, boolean replaceRaw) {
        String productGiven = m.mediaProductType() == null || m.mediaProductType().isBlank() ? null : m.mediaProductType();
        return jdbc.sql("""
                        INSERT INTO media (account_id, ig_media_id, media_type, media_product_type, caption, permalink,
                                           thumbnail_url, media_url, posted_at, is_story, like_count, comments_count,
                                           shortcode, raw_json)
                        VALUES (:acc, :igId, :type, :product, :caption, :permalink, :thumb, :url, :posted, :story,
                                :likes, :comments, :shortcode, :raw)
                        ON CONFLICT (ig_media_id) DO UPDATE SET
                            media_type = CASE WHEN EXCLUDED.media_type = 'UNKNOWN' THEN media.media_type
                                              ELSE EXCLUDED.media_type END,
                            media_product_type = COALESCE(CAST(:productGiven AS TEXT), media.media_product_type),
                            caption = COALESCE(EXCLUDED.caption, media.caption),
                            permalink = COALESCE(EXCLUDED.permalink, media.permalink),
                            thumbnail_url = COALESCE(EXCLUDED.thumbnail_url, media.thumbnail_url),
                            media_url = COALESCE(EXCLUDED.media_url, media.media_url),
                            posted_at = COALESCE(EXCLUDED.posted_at, media.posted_at),
                            like_count = COALESCE(EXCLUDED.like_count, media.like_count),
                            comments_count = COALESCE(EXCLUDED.comments_count, media.comments_count),
                            shortcode = COALESCE(EXCLUDED.shortcode, media.shortcode),
                            raw_json = CASE WHEN :replaceRaw THEN EXCLUDED.raw_json
                                            ELSE COALESCE(media.raw_json, EXCLUDED.raw_json) END,
                            updated_at = CURRENT_TIMESTAMP
                        RETURNING id
                        """)
                .param("acc", accountId).param("igId", m.id()).param("type", m.mediaType() == null ? "UNKNOWN" : m.mediaType())
                .param("product", m.effectiveProductType()).param("productGiven", productGiven)
                .param("replaceRaw", replaceRaw).param("caption", m.caption()).param("permalink", m.permalink())
                .param("thumb", m.thumbnailUrl()).param("url", m.mediaUrl()).param("posted", ts(m.timestamp()))
                .param("story", story).param("likes", m.likeCount()).param("comments", m.commentsCount())
                .param("shortcode", m.shortcode()).param("raw", rawJson)
                .query(Long.class).single();
    }

    /** The PageLens account a stored post belongs to; empty when the post isn't stored. */
    public Optional<Long> accountOf(String igMediaId) {
        return jdbc.sql("SELECT account_id FROM media WHERE ig_media_id = :id").param("id", igMediaId)
                .query(Long.class).optional();
    }

    public Optional<Long> idFor(String igMediaId) {
        return jdbc.sql("SELECT id FROM media WHERE ig_media_id = :id").param("id", igMediaId)
                .query(Long.class).optional();
    }

    public boolean exists(String igMediaId) {
        return jdbc.sql("SELECT count(*) FROM media WHERE ig_media_id = :id").param("id", igMediaId)
                .query(Long.class).single() > 0;
    }

    public long countForAccount(long accountId) {
        return jdbc.sql("SELECT count(*) FROM media WHERE account_id = :acc").param("acc", accountId)
                .query(Long.class).single();
    }

    /** Non-story posts newer than {@code since}: insights refreshed every run. */
    public List<SyncCandidate> recentPosts(long accountId, Instant since) {
        return jdbc.sql("""
                        SELECT id, ig_media_id, media_product_type, is_story, posted_at, last_insights_at FROM media
                        WHERE account_id = :acc AND is_story = FALSE AND posted_at >= :since
                        ORDER BY posted_at DESC
                        """)
                .param("acc", accountId).param("since", ts(since)).query(MediaRepository::candidate).list();
    }

    /**
     * Posts for a full comments refresh: non-story posts with comments (or an unknown count), least recently
     * fetched first, so a second run continues where the first stopped.
     */
    public List<SyncCandidate> commentTargets(long accountId, int limit) {
        return jdbc.sql("""
                        SELECT id, ig_media_id, media_product_type, is_story, posted_at, last_insights_at FROM media
                        WHERE account_id = :acc AND is_story = FALSE AND (comments_count IS NULL OR comments_count > 0)
                        ORDER BY last_comments_at NULLS FIRST, posted_at DESC
                        LIMIT :limit
                        """)
                .param("acc", accountId).param("limit", limit).query(MediaRepository::candidate).list();
    }

    /** Older posts whose insights are stale, stalest first, capped at {@code limit}. */
    public List<SyncCandidate> staleOlderPosts(long accountId, Instant postedBefore, Instant insightsBefore, int limit) {
        return jdbc.sql("""
                        SELECT id, ig_media_id, media_product_type, is_story, posted_at, last_insights_at FROM media
                        WHERE account_id = :acc AND is_story = FALSE AND posted_at < :postedBefore
                          AND (last_insights_at IS NULL OR last_insights_at < :insightsBefore)
                        ORDER BY last_insights_at NULLS FIRST, posted_at DESC
                        LIMIT :limit
                        """)
                .param("acc", accountId).param("postedBefore", ts(postedBefore))
                .param("insightsBefore", ts(insightsBefore)).param("limit", limit)
                .query(MediaRepository::candidate).list();
    }

    /** When this post's comments were last fetched from Instagram; empty if never. */
    public Optional<Instant> commentsFetchedAt(long mediaId) {
        return jdbc.sql("SELECT last_comments_at FROM media WHERE id = :id").param("id", mediaId)
                .query((rs, n) -> Optional.ofNullable(instant(rs, "last_comments_at"))).optional().flatMap(o -> o);
    }

    public void markInsightsFetched(long mediaId, Instant at) {
        jdbc.sql("UPDATE media SET last_insights_at = :at WHERE id = :id").param("at", ts(at)).param("id", mediaId).update();
    }

    public void markCommentsFetched(long mediaId, Instant at) {
        jdbc.sql("UPDATE media SET last_comments_at = :at WHERE id = :id").param("at", ts(at)).param("id", mediaId).update();
    }

    public Page<Post> query(PostQuery q) {
        StringBuilder where = new StringBuilder(" WHERE m.account_id = :acc");
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("acc", q.accountId());
        if (q.from() != null) {
            where.append(" AND m.posted_at >= :from");
            params.put("from", ts(q.from()));
        }
        if (q.to() != null) {
            where.append(" AND m.posted_at < :to");
            params.put("to", ts(q.to()));
        }
        if (q.type() != null && !q.type().isBlank()) {
            // Matches either product type (FEED, REELS, STORY) or media type (IMAGE, VIDEO, CAROUSEL_ALBUM).
            where.append(" AND (m.media_product_type = :type OR m.media_type = :type)");
            params.put("type", q.type().toUpperCase());
        }
        if (q.cache() != null && !q.cache().isBlank()) {
            where.append(switch (q.cache().toUpperCase()) {
                case "CACHED" -> " AND m.cache_status = 'CACHED'";
                case "PARTIAL" -> " AND m.cache_status = 'PARTIAL'";
                case "FAILED" -> " AND m.cache_status = 'FAILED'";
                case "UNAVAILABLE" -> " AND m.cache_status = 'UNAVAILABLE'";
                case "NOT_CACHED" -> " AND (m.cache_status IS NULL OR m.cache_status IN ('PENDING', 'CLEARED'))";
                case "HAS_VIDEO" -> " AND EXISTS (SELECT 1 FROM media_asset v WHERE v.media_id = m.id AND v.kind = 'VIDEO')";
                default -> throw new IllegalArgumentException("cache must be one of " + CACHE_FILTERS);
            });
        }
        if (!"STORY".equalsIgnoreCase(q.type())) {
            where.append(" AND m.is_story = FALSE");
        }
        String sortExpr = SORTS.getOrDefault(q.sort() == null ? "posted_at" : q.sort(), "m.posted_at");
        String order = " ORDER BY " + sortExpr + (q.ascending() ? " ASC" : " DESC") + " NULLS LAST, m.posted_at DESC";

        long total = bind(jdbc.sql("SELECT count(*) FROM media m" + where), params).query(Long.class).single();
        params.put("limit", Math.clamp(q.limit(), 1, 500));
        params.put("offset", Math.max(q.offset(), 0));
        List<Post> items = bind(jdbc.sql(POST_SELECT + where + order + " LIMIT :limit OFFSET :offset"), params)
                .query(MediaRepository::post).list();
        return new Page<>(items, total);
    }

    /** All non-story posts (with latest snapshot) posted in [from, to), oldest first: input for analysis. */
    public List<Post> postsInRange(long accountId, Instant from, Instant to) {
        return jdbc.sql(POST_SELECT + """
                         WHERE m.account_id = :acc AND m.is_story = FALSE AND m.posted_at >= :from AND m.posted_at < :to
                         ORDER BY m.posted_at
                        """)
                .param("acc", accountId).param("from", ts(from)).param("to", ts(to))
                .query(MediaRepository::post).list();
    }

    public Optional<Post> findPost(long mediaId) {
        return jdbc.sql(POST_SELECT + " WHERE m.id = :id").param("id", mediaId).query(MediaRepository::post).optional();
    }

    private static JdbcClient.StatementSpec bind(JdbcClient.StatementSpec spec, Map<String, Object> params) {
        for (var e : params.entrySet()) {
            spec = spec.param(e.getKey(), e.getValue());
        }
        return spec;
    }

    private static SyncCandidate candidate(ResultSet rs, int row) throws SQLException {
        return new SyncCandidate(rs.getLong("id"), rs.getString("ig_media_id"), rs.getString("media_product_type"),
                rs.getBoolean("is_story"), instant(rs, "posted_at"), instant(rs, "last_insights_at"));
    }

    private static Post post(ResultSet rs, int row) throws SQLException {
        InsightRepository.Snapshot latest = null;
        if (lng(rs, "s_id") != null) {
            latest = new InsightRepository.Snapshot(instant(rs, "s_captured_at"), lng(rs, "s_reach"), lng(rs, "s_views"),
                    lng(rs, "s_likes"), lng(rs, "s_comments"), lng(rs, "s_shares"), lng(rs, "s_saves"),
                    lng(rs, "s_follows"), lng(rs, "s_total_interactions"), lng(rs, "s_profile_visits"),
                    lng(rs, "s_avg_watch_time_ms"), lng(rs, "s_reposts"), rs.getString("s_extra_metrics"));
        }
        return new Post(rs.getLong("id"), rs.getLong("account_id"), rs.getString("ig_media_id"),
                rs.getString("media_type"), rs.getString("media_product_type"), rs.getString("caption"),
                rs.getString("permalink"), rs.getString("thumbnail_url"), rs.getString("media_url"),
                instant(rs, "posted_at"), rs.getBoolean("is_story"), lng(rs, "like_count"),
                lng(rs, "comments_count"), instant(rs, "last_insights_at"), latest, lng(rs, "cover_asset_id"),
                new CacheSummary(rs.getString("cache_status"), rs.getString("cache_error"), instant(rs, "cached_at"),
                        rs.getInt("c_images"), rs.getInt("c_covers"), rs.getInt("c_frames"), lng(rs, "c_video_id"),
                        lng(rs, "c_video_bytes"), lng(rs, "c_video_ms"), rs.getLong("c_newer")));
    }
}
