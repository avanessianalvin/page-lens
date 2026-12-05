package com.pagelens.core.mcp;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.pagelens.core.config.PageLensProperties;
import com.pagelens.core.repo.AppSettingRepository;
import com.pagelens.core.repo.McpCallRepository;

/**
 * The owner's control over Claude's MCP tools, set on the dashboard's MCP page and stored in {@code app_setting}
 * (keys {@code mcp.*}). The MCP server reads it fresh on every tool call, so a change applies at once, without
 * restarting Claude Desktop. These settings can only narrow what the config allows: the sync and write tools
 * still need their switches in {@code .env}, and nothing here can turn those on.
 */
@Component
public class McpControl {

    /**
     * @param paused            every tool refuses while true
     * @param disabledTools     tool names the owner switched off
     * @param hiddenAccounts    account ids Claude can't see (absent from list_accounts, refused everywhere else)
     * @param syncNowPerDay     syncs Claude may start per day (owner's time zone), 1-100
     * @param maxPostsPerAnswer cap on posts in one answer (list_posts, top/bottom posts, per-post growth), 1-100
     */
    public record McpSettings(boolean paused, Set<String> disabledTools, Set<Long> hiddenAccounts, int syncNowPerDay,
                           int maxPostsPerAnswer) {

        public boolean visible(long accountId) {
            return !hiddenAccounts.contains(accountId);
        }
    }

    /** What the MCP server reported when it last started; null fields = it hasn't started since this existed. */
    public record McpRuntime(Boolean syncToolEnabled, Boolean writeToolsEnabled, Instant startedAt, String version) {
    }

    public static final McpSettings DEFAULTS = new McpSettings(false, Set.of(), Set.of(), 5, 100);

    static final String PREFIX = "mcp.";
    private static final String PAUSED = PREFIX + "paused";
    private static final String DISABLED = PREFIX + "disabled-tools";
    private static final String HIDDEN = PREFIX + "hidden-accounts";
    private static final String SYNC_PER_DAY = PREFIX + "sync-now-per-day";
    private static final String MAX_POSTS = PREFIX + "max-posts-per-answer";
    private static final String RT = PREFIX + "runtime.";
    private static final String RT_SYNC = RT + "sync-tool";
    private static final String RT_WRITE = RT + "write-tools";
    private static final String RT_STARTED = RT + "started-at";
    private static final String RT_VERSION = RT + "version";

    private final AppSettingRepository settings;
    private final McpCallRepository calls;
    private final PageLensProperties props;

    public McpControl(AppSettingRepository settings, McpCallRepository calls, PageLensProperties props) {
        this.settings = settings;
        this.calls = calls;
        this.props = props;
    }

    public McpSettings current() {
        Map<String, String> s = settings.withPrefix(PREFIX);
        return new McpSettings(
                Boolean.parseBoolean(s.get(PAUSED)),
                Set.copyOf(list(s.get(DISABLED))),
                list(s.get(HIDDEN)).stream().map(Long::valueOf).collect(Collectors.toUnmodifiableSet()),
                intOr(s.get(SYNC_PER_DAY), DEFAULTS.syncNowPerDay()),
                intOr(s.get(MAX_POSTS), DEFAULTS.maxPostsPerAnswer()));
    }

    /** Validates and saves. Unknown tool names are rejected; values equal to the default remove the override. */
    public McpSettings update(McpSettings v) {
        validate(v);
        put(PAUSED, v.paused() ? "true" : null);
        put(DISABLED, join(v.disabledTools()));
        put(HIDDEN, join(v.hiddenAccounts()));
        put(SYNC_PER_DAY, v.syncNowPerDay() == DEFAULTS.syncNowPerDay() ? null : String.valueOf(v.syncNowPerDay()));
        put(MAX_POSTS, v.maxPostsPerAnswer() == DEFAULTS.maxPostsPerAnswer() ? null
                : String.valueOf(v.maxPostsPerAnswer()));
        return current();
    }

    static void validate(McpSettings v) {
        for (String t : v.disabledTools()) {
            if (!McpToolCatalog.exists(t)) {
                throw new IllegalArgumentException("Unknown MCP tool: " + t);
            }
        }
        if (v.syncNowPerDay() < 1 || v.syncNowPerDay() > 100) {
            throw new IllegalArgumentException("syncNowPerDay must be between 1 and 100 (switch sync_now off to block it)");
        }
        if (v.maxPostsPerAnswer() < 1 || v.maxPostsPerAnswer() > 100) {
            throw new IllegalArgumentException("maxPostsPerAnswer must be between 1 and 100");
        }
    }

    /** Syncs Claude started today, in the owner's time zone. */
    public int syncsStartedToday() {
        return calls.syncsStartedByMcpSince(startOfToday());
    }

    public Instant startOfToday() {
        return LocalDate.now(props.zoneId()).atStartOfDay(props.zoneId()).toInstant();
    }

    public McpRuntime runtime() {
        Map<String, String> s = settings.withPrefix(RT);
        String started = s.get(RT_STARTED);
        return new McpRuntime(bool(s.get(RT_SYNC)), bool(s.get(RT_WRITE)), started == null ? null : Instant.parse(started),
                s.get(RT_VERSION));
    }

    /** Called by the MCP server at startup, so the dashboard can show which tools the config allows. */
    public void recordRuntime(boolean syncToolEnabled, boolean writeToolsEnabled, String version) {
        settings.put(RT_SYNC, String.valueOf(syncToolEnabled));
        settings.put(RT_WRITE, String.valueOf(writeToolsEnabled));
        settings.put(RT_STARTED, Instant.now().toString());
        settings.put(RT_VERSION, version);
    }

    private void put(String key, String value) {
        if (value == null || value.isEmpty()) {
            settings.delete(key);
        } else {
            settings.put(key, value);
        }
    }

    private static Collection<String> list(String csv) {
        if (csv == null || csv.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(csv.split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList();
    }

    private static String join(Collection<?> values) {
        return values.stream().map(String::valueOf).collect(Collectors.toCollection(TreeSet::new)).stream()
                .collect(Collectors.joining(","));
    }

    private static int intOr(String s, int fallback) {
        try {
            return s == null ? fallback : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static Boolean bool(String s) {
        return s == null ? null : Boolean.valueOf(s);
    }
}
