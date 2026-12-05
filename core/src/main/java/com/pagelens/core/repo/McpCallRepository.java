package com.pagelens.core.repo;

import static com.pagelens.core.repo.Db.instant;
import static com.pagelens.core.repo.Db.ts;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import com.pagelens.core.logging.CorrelationId;

/** {@code mcp_call}: one row per MCP tool call, for the dashboard's activity log and usage counts. */
@Repository
public class McpCallRepository {

    public record McpCall(long id, String tool, String outcome, String detail, String args, Integer durationMs,
                          Integer resultChars, String correlationId, Instant createdAt) {
    }

    public record ToolStats(String tool, long calls, long errors, Instant lastCalledAt) {
    }

    private final JdbcClient jdbc;

    public McpCallRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** {@code args} and {@code detail} must not contain tokens, secrets or comment/caption text. */
    public void record(String tool, String outcome, String detail, String args, Integer durationMs, Integer resultChars) {
        jdbc.sql("""
                        INSERT INTO mcp_call (tool, outcome, detail, args_summary, duration_ms, result_chars, correlation_id)
                        VALUES (:tool, :outcome, :detail, :args, :ms, :chars, :cid)
                        """)
                .param("tool", tool).param("outcome", outcome).param("detail", cut(detail, 500))
                .param("args", cut(args, 500)).param("ms", durationMs).param("chars", resultChars)
                .param("cid", CorrelationId.current())
                .update();
    }

    /** Newest first. {@code tool} and {@code outcome} are optional filters; {@code before} pages backwards. */
    public List<McpCall> recent(String tool, String outcome, Instant before, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM mcp_call WHERE 1 = 1");
        Map<String, Object> params = new LinkedHashMap<>();
        if (tool != null && !tool.isBlank()) {
            sql.append(" AND tool = :tool");
            params.put("tool", tool);
        }
        if (outcome != null && !outcome.isBlank()) {
            sql.append(" AND outcome = :outcome");
            params.put("outcome", outcome);
        }
        if (before != null) {
            sql.append(" AND created_at < :before");
            params.put("before", ts(before));
        }
        sql.append(" ORDER BY created_at DESC, id DESC LIMIT :limit");
        params.put("limit", Math.min(Math.max(limit, 1), 500));
        return jdbc.sql(sql.toString()).params(params).query(McpCallRepository::map).list();
    }

    /** Calls per tool since {@code since}. Errors = anything but ok. */
    public Map<String, ToolStats> stats(Instant since) {
        Map<String, ToolStats> out = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT tool, COUNT(*) AS calls, COUNT(*) FILTER (WHERE outcome <> 'ok') AS errors,
                               MAX(created_at) AS last_at
                        FROM mcp_call WHERE created_at >= :since GROUP BY tool
                        """)
                .param("since", ts(since))
                .query((rs, n) -> out.put(rs.getString("tool"), new ToolStats(rs.getString("tool"),
                        rs.getLong("calls"), rs.getLong("errors"), instant(rs, "last_at"))))
                .list();
        return out;
    }

    /** Syncs Claude started (sync_run rows triggered by MCP) since {@code since}: what the daily cap counts. */
    public int syncsStartedByMcpSince(Instant since) {
        return jdbc.sql("SELECT COUNT(*) FROM sync_run WHERE triggered_by = 'mcp' AND started_at >= :since")
                .param("since", ts(since)).query(Integer.class).single();
    }

    public int deleteOlderThan(Instant cutoff) {
        return jdbc.sql("DELETE FROM mcp_call WHERE created_at < :cutoff").param("cutoff", ts(cutoff)).update();
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private static McpCall map(ResultSet rs, int row) throws SQLException {
        return new McpCall(rs.getLong("id"), rs.getString("tool"), rs.getString("outcome"), rs.getString("detail"),
                rs.getString("args_summary"), (Integer) rs.getObject("duration_ms"),
                (Integer) rs.getObject("result_chars"), rs.getString("correlation_id"), instant(rs, "created_at"));
    }
}
