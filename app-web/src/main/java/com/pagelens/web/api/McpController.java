package com.pagelens.web.api;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.pagelens.core.mcp.McpControl;
import com.pagelens.core.mcp.McpToolCatalog;
import com.pagelens.core.mcp.McpToolCatalog.Group;
import com.pagelens.core.repo.AuditLogRepository;
import com.pagelens.core.repo.AuditLogRepository.Actor;
import com.pagelens.core.repo.McpCallRepository;
import com.pagelens.core.repo.McpCallRepository.McpCall;
import com.pagelens.core.repo.McpCallRepository.ToolStats;

/**
 * The MCP page: which tools Claude has, the owner's switches and limits over them, and what Claude called. The
 * MCP server (a separate process) reads the same settings on every tool call.
 */
@RestController
@RequestMapping("/api/mcp")
public class McpController {

    /** One tool as the page shows it. {@code locked}: the config doesn't allow it, whatever the switch says. */
    public record McpToolRow(String name, String title, Group group, McpToolCatalog.Access access, String summary,
                             boolean enabled, boolean locked, String lockReason, long calls30d, long errors30d,
                             Instant lastCalledAt) {
    }

    public record McpOverview(McpControl.McpSettings settings, McpControl.McpSettings defaults, McpControl.McpRuntime runtime,
                              int syncsStartedToday, Instant lastCallAt, List<McpToolRow> tools) {
    }

    /** All fields optional; a missing one keeps its current value. */
    public record McpSettingsRequest(Boolean paused, List<String> disabledTools, List<Long> hiddenAccounts,
                                     Integer syncNowPerDay, Integer maxPostsPerAnswer) {
    }

    private final McpControl control;
    private final McpCallRepository calls;
    private final AuditLogRepository audit;

    public McpController(McpControl control, McpCallRepository calls, AuditLogRepository audit) {
        this.control = control;
        this.calls = calls;
        this.audit = audit;
    }

    @GetMapping
    public McpOverview overview() {
        McpControl.McpSettings s = control.current();
        McpControl.McpRuntime rt = control.runtime();
        Map<String, ToolStats> stats = calls.stats(Instant.now().minus(Duration.ofDays(30)));
        List<McpToolRow> rows = McpToolCatalog.TOOLS.stream().map(t -> {
            String lock = lockReason(t.group(), rt);
            ToolStats st = stats.get(t.name());
            return new McpToolRow(t.name(), t.title(), t.group(), t.access(), t.summary(),
                    !s.disabledTools().contains(t.name()), lock != null, lock,
                    st == null ? 0 : st.calls(), st == null ? 0 : st.errors(), st == null ? null : st.lastCalledAt());
        }).toList();
        Instant last = stats.values().stream().map(ToolStats::lastCalledAt).max(Instant::compareTo).orElse(null);
        return new McpOverview(s, McpControl.DEFAULTS, rt, control.syncsStartedToday(), last, rows);
    }

    /** Why the config keeps a group's tools away from Claude, or null if it allows them. */
    static String lockReason(Group group, McpControl.McpRuntime rt) {
        return switch (group) {
            case DB_READ -> null;
            case INSTAGRAM_READ -> Boolean.FALSE.equals(rt.syncToolEnabled())
                    ? "Off in the config (PAGELENS_MCP_SYNC_TOOL=false)" : null;
            case INSTAGRAM_WRITE -> Boolean.TRUE.equals(rt.writeToolsEnabled()) ? null
                    : rt.writeToolsEnabled() == null ? "Unknown until the MCP server starts once more"
                    : "Off in the config (needs PAGELENS_WRITE_ACTIONS_ENABLED and PAGELENS_MCP_WRITE_TOOLS)";
        };
    }

    @PutMapping("/settings")
    public McpControl.McpSettings update(@RequestBody McpSettingsRequest req) {
        McpControl.McpSettings cur = control.current();
        McpControl.McpSettings next = new McpControl.McpSettings(
                req.paused() == null ? cur.paused() : req.paused(),
                req.disabledTools() == null ? cur.disabledTools() : Set.copyOf(new LinkedHashSet<>(req.disabledTools())),
                req.hiddenAccounts() == null ? cur.hiddenAccounts() : Set.copyOf(new LinkedHashSet<>(req.hiddenAccounts())),
                req.syncNowPerDay() == null ? cur.syncNowPerDay() : req.syncNowPerDay(),
                req.maxPostsPerAnswer() == null ? cur.maxPostsPerAnswer() : req.maxPostsPerAnswer());
        McpControl.McpSettings saved = control.update(next);
        audit.record(Actor.UI, "mcp.settings", "mcp", "paused=" + saved.paused() + " disabled=" + saved.disabledTools()
                + " hiddenAccounts=" + saved.hiddenAccounts() + " syncNowPerDay=" + saved.syncNowPerDay()
                + " maxPostsPerAnswer=" + saved.maxPostsPerAnswer(), false, "ok");
        return saved;
    }

    /** Recent tool calls, newest first; {@code before} (an ISO instant) loads older ones. */
    @GetMapping("/activity")
    public List<McpCall> activity(@RequestParam(required = false) String tool,
                                  @RequestParam(required = false) String outcome,
                                  @RequestParam(required = false) Instant before,
                                  @RequestParam(defaultValue = "100") int limit) {
        return calls.recent(tool, outcome, before, limit);
    }
}
