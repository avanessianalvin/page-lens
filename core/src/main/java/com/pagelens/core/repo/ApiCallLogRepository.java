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

import com.pagelens.core.instagram.ApiCallRecorder;
import com.pagelens.core.instagram.ApiUsage;

/** api_call_log: one row per Graph API attempt. Endpoints arrive already secret-masked. */
@Repository
public class ApiCallLogRepository implements ApiCallRecorder {

    public record ApiCallEntry(long id, Long accountId, String correlationId, String method, String endpoint,
                               Integer httpStatus, Long durationMs, Integer usagePercent, String rateUsageHeader,
                               String errorCode, Instant regainAccessAt, Instant createdAt) {
    }

    public record Filter(Long accountId, Boolean errorsOnly, String endpointContains, String correlationId,
                         Instant before, int limit) {
    }

    private final JdbcClient jdbc;

    /** The newest usage header recorded for an account since a time, with when it was recorded. */
    public record UsageReading(int percent, String header, Instant at, Instant regainAt) {
    }

    public Optional<UsageReading> latestReading(long accountId, Instant since) {
        return jdbc.sql("""
                        SELECT usage_percent, rate_usage_header, created_at, regain_access_at FROM api_call_log
                        WHERE account_id = :acc AND created_at > :since AND usage_percent IS NOT NULL
                        ORDER BY created_at DESC, id DESC LIMIT 1
                        """)
                .param("acc", accountId).param("since", ts(since))
                .query((rs, n) -> new UsageReading(rs.getInt("usage_percent"), rs.getString("rate_usage_header"),
                        instant(rs, "created_at"), instant(rs, "regain_access_at")))
                .optional();
    }

    public ApiCallLogRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void record(ApiCall c) {
        jdbc.sql("""
                        INSERT INTO api_call_log (account_id, correlation_id, http_method, endpoint, http_status, duration_ms,
                            rate_usage_header, usage_percent, regain_access_at, error_code)
                        VALUES (:acc, :cid, :method, :endpoint, :status, :ms, :header, :pct, :regain, :error)
                        """)
                .param("acc", c.accountId()).param("cid", c.correlationId()).param("method", c.method())
                .param("endpoint", c.endpoint()).param("status", c.httpStatus()).param("ms", c.durationMs())
                .param("header", c.usage() == null ? null : c.usage().rawHeader())
                .param("pct", c.usage() == null ? null : c.usage().percent())
                .param("regain", c.usage() == null ? null : ts(c.usage().regainAt()))
                .param("error", c.errorCode())
                .update();
    }

    @Override
    public Optional<ApiUsage> latestUsage(Long accountId, Instant since) {
        String acc = accountId == null ? "account_id IS NULL" : "account_id = :acc";
        var spec = jdbc.sql("""
                SELECT usage_percent, regain_access_at,
                       (SELECT max(regain_access_at) FROM api_call_log WHERE %s AND created_at > :since) AS max_regain
                FROM api_call_log WHERE %s AND created_at > :since AND usage_percent IS NOT NULL
                ORDER BY created_at DESC, id DESC LIMIT 1
                """.formatted(acc, acc)).param("since", ts(since));
        if (accountId != null) {
            spec = spec.param("acc", accountId);
        }
        return spec.query((rs, n) -> new ApiUsage(rs.getInt("usage_percent"), instant(rs, "max_regain"), null))
                .optional();
    }

    /** Calls per endpoint shape since a time. */
    public record PathStats(long calls, long errors, Instant lastAt) {
    }

    /**
     * Calls since {@code since} grouped by "METHOD /path", where the path drops the host, the query and the
     * version segment and turns numeric ids into {id}: {@code graph.facebook.com/v27.0/1784…/insights?…} →
     * {@code GET /{id}/insights}. Matches {@code logPath} in meta-api-catalog.json.
     */
    public Map<String, PathStats> pathStats(Instant since) {
        Map<String, PathStats> out = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT http_method, p, count(*) AS calls,
                               count(*) FILTER (WHERE error_code IS NOT NULL OR http_status >= 400) AS errors,
                               max(created_at) AS last_at
                        FROM (SELECT http_method, error_code, http_status, created_at,
                                     regexp_replace(regexp_replace(regexp_replace(split_part(endpoint, '?', 1),
                                         '^(https?://)?[^/]+', ''), '/v[0-9]+\\.[0-9]+', ''), '/[0-9]{5,}', '/{id}', 'g') AS p
                              FROM api_call_log WHERE created_at > :since) x
                        GROUP BY http_method, p
                        """)
                .param("since", ts(since))
                .query((rs, n) -> out.put(rs.getString("http_method") + " " + rs.getString("p"),
                        new PathStats(rs.getLong("calls"), rs.getLong("errors"), instant(rs, "last_at"))))
                .list();
        return out;
    }

    public List<ApiCallEntry> search(Filter f) {
        StringBuilder sql = new StringBuilder("SELECT * FROM api_call_log WHERE 1 = 1");
        Map<String, Object> p = new LinkedHashMap<>();
        if (f.accountId() != null) {
            sql.append(" AND account_id = :acc");
            p.put("acc", f.accountId());
        }
        if (Boolean.TRUE.equals(f.errorsOnly())) {
            sql.append(" AND (error_code IS NOT NULL OR http_status >= 400)");
        }
        if (f.endpointContains() != null && !f.endpointContains().isBlank()) {
            sql.append(" AND endpoint LIKE :ep");
            p.put("ep", "%" + f.endpointContains() + "%");
        }
        if (f.correlationId() != null && !f.correlationId().isBlank()) {
            sql.append(" AND correlation_id = :cid");
            p.put("cid", f.correlationId());
        }
        if (f.before() != null) {
            sql.append(" AND created_at < :before");
            p.put("before", ts(f.before()));
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :limit");
        p.put("limit", Math.min(Math.max(f.limit(), 1), 1000));
        var spec = jdbc.sql(sql.toString());
        for (var e : p.entrySet()) {
            spec = spec.param(e.getKey(), e.getValue());
        }
        return spec.query(ApiCallLogRepository::map).list();
    }

    private static ApiCallEntry map(ResultSet rs, int row) throws SQLException {
        return new ApiCallEntry(rs.getLong("id"), lng(rs, "account_id"), rs.getString("correlation_id"),
                rs.getString("http_method"), rs.getString("endpoint"), integer(rs, "http_status"),
                lng(rs, "duration_ms"), integer(rs, "usage_percent"), rs.getString("rate_usage_header"),
                rs.getString("error_code"), instant(rs, "regain_access_at"), instant(rs, "created_at"));
    }
}
