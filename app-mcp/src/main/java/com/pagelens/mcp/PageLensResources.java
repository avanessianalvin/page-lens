package com.pagelens.mcp;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.springframework.stereotype.Component;

import com.pagelens.core.analysis.AnalysisModels.Metric;
import com.pagelens.core.analysis.AnalysisService;
import com.pagelens.core.analysis.Periods;

import io.modelcontextprotocol.server.McpServerFeatures.SyncPromptSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncResourceSpecification;
import io.modelcontextprotocol.spec.McpSchema.GetPromptResult;
import io.modelcontextprotocol.spec.McpSchema.Prompt;
import io.modelcontextprotocol.spec.McpSchema.PromptArgument;
import io.modelcontextprotocol.spec.McpSchema.PromptMessage;
import io.modelcontextprotocol.spec.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.spec.McpSchema.Resource;
import io.modelcontextprotocol.spec.McpSchema.Role;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.TextResourceContents;

/** MCP resources (metric glossary, connected accounts) and prompts (weekly performance review, visual analysis). */
@Component
public class PageLensResources {

    static final String GLOSSARY_URI = "pagelens://glossary/metrics";
    static final String ACCOUNTS_URI = "pagelens://accounts";

    private final PageLensTools tools;
    private final String glossary;

    public PageLensResources(PageLensTools tools) {
        this.tools = tools;
        try (InputStream in = getClass().getResourceAsStream("/mcp/metric-glossary.md")) {
            this.glossary = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    String glossary() {
        return glossary;
    }

    public List<SyncResourceSpecification> resources() {
        Resource glossaryRes = Resource.builder().uri(GLOSSARY_URI).name("metric-glossary")
                .title("PageLens metric glossary")
                .description("What each Instagram metric means, why values can be missing, and small-sample rules. "
                        + "Read before interpreting numbers.")
                .mimeType("text/markdown").build();
        Resource accountsRes = Resource.builder().uri(ACCOUNTS_URI).name("accounts").title("Connected accounts")
                .description("Connected Instagram accounts with status and last sync (same as list_accounts).")
                .mimeType("application/json").build();
        return List.of(
                new SyncResourceSpecification(glossaryRes, (exchange, req) -> new ReadResourceResult(
                        List.of(new TextResourceContents(GLOSSARY_URI, "text/markdown", glossary)))),
                new SyncResourceSpecification(accountsRes, (exchange, req) -> new ReadResourceResult(
                        List.of(new TextResourceContents(ACCOUNTS_URI, "application/json", tools.accountsJson())))));
    }

    public List<SyncPromptSpecification> prompts() {
        Prompt weekly = new Prompt("weekly_performance_review", "Weekly performance review",
                "A structured review of the last 7 days for one Instagram account, using PageLens tools.",
                List.of(new PromptArgument("account", "Account username or id (optional with one account)", false)));
        return List.of(new SyncPromptSpecification(weekly, (exchange, req) -> {
            Object acc = req.arguments() == null ? null : req.arguments().get("account");
            String account = acc == null || acc.toString().isBlank() ? "the connected account" : acc.toString();
            String text = """
                    Write a weekly Instagram performance review for %s using the PageLens tools.

                    1. Call get_sync_status and say how fresh the data is (warn if the last sync is over a day old).
                    2. Call get_account_overview: followers and their 7-day change, reach and views vs the previous
                       week, posts published, average engagement rate.
                    3. Call get_top_posts and get_bottom_posts with period last_7_days (metric reach, then
                       engagement_rate). Explain what the best posts have in common.
                    4. Call compare_formats with period last_30_days. Which format works best right now?
                    5. Call get_best_posting_times with period last_90_days. Suggest 2-3 posting slots, and say how
                       many posts back each one.
                    6. Finish with 3 concrete, specific suggestions for next week.

                    Rules: read the pagelens://glossary/metrics resource first. Missing values mean Instagram did
                    not return them, never zero. Call out anything flagged smallSample. Quote numbers exactly as
                    returned. Do not guess metrics that aren't in the data.
                    """.formatted(account);
            return new GetPromptResult("Weekly review for " + account,
                    List.of(new PromptMessage(Role.USER, new TextContent(text))));
        }), new SyncPromptSpecification(visualPrompt(), (exchange, req) -> visualAnalysis(req.arguments())));
    }

    static Prompt visualPrompt() {
        return new Prompt("visual_analysis", "Visual analysis",
                "Compares how the best and worst posts look (photos, Reel frames, carousel items from the media "
                        + "cache) and relates visual features to their metrics.",
                List.of(new PromptArgument("account", "Account username or id (optional with one account)", false),
                        new PromptArgument("period", "Period to rank posts in: " + String.join(", ", Periods.NAMES)
                                + " (default " + AnalysisService.DEFAULT_PERIOD + ")", false),
                        new PromptArgument("metric", "Metric to rank by: " + String.join(", ", METRIC_KEYS)
                                + " (default reach)", false),
                        new PromptArgument("count", "Posts per side, top and bottom (1-5, default 3)", false)));
    }

    private static final List<String> METRIC_KEYS = java.util.Arrays.stream(Metric.values()).map(Metric::key).toList();

    /** Builds the visual-analysis instructions. Bad arguments are rejected so Claude sees the valid values. */
    static GetPromptResult visualAnalysis(java.util.Map<String, Object> args) {
        String account = arg(args, "account", "the connected account");
        String period = arg(args, "period", AnalysisService.DEFAULT_PERIOD);
        String metric = arg(args, "metric", "reach");
        if (!Periods.NAMES.contains(period)) {
            throw new IllegalArgumentException("period must be one of " + Periods.NAMES);
        }
        if (!METRIC_KEYS.contains(metric)) {
            throw new IllegalArgumentException("metric must be one of " + METRIC_KEYS);
        }
        int count;
        try {
            count = Integer.parseInt(arg(args, "count", "3"));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("count must be a number from 1 to 5");
        }
        if (count < 1 || count > 5) {
            throw new IllegalArgumentException("count must be a number from 1 to 5");
        }
        String accountArg = args != null && args.get("account") != null && !args.get("account").toString().isBlank()
                ? ", account \"" + account + "\"" : "";
        String text = """
                Analyse what the best- and worst-performing Instagram posts of %1$s look like, using the PageLens tools.

                1. Call get_sync_status. Say how fresh the data is (warn if the last sync is over a day old).
                2. Call get_top_posts and get_bottom_posts with metric %2$s, period %3$s, count %4$d%5$s. If a post
                   is on both lists (few posts in the period), keep it on one side only. If there are fewer than 4
                   posts in total, say that the comparison will be anecdotal and continue anyway.
                3. For each of those posts, call get_post_media with its postId:
                   - photo: include covers;
                   - carousel: include covers (one image per item), max_images 5;
                   - Reel or video: include all, max_images 5 (the cover, then frames at scene changes; the first
                     frame is the hook).
                   Images are expensive: never request more than this. If cacheStatus is NOT_CACHED or there are no
                   images, note it and go on with the remaining posts. Do not call sync_now yourself: if most posts
                   are not cached, tell the user that a sync fills the cache and stop after step 6 with what you have.
                   Also call get_post_details for each post for the full caption.
                4. Describe each post briefly and in the same structure:
                   - main subject: person or face, product, place, food, text-only graphic, other;
                   - text in the image: none / short / heavy, its language (Farsi, Armenian, Latin script), and
                     a short translation if it is not English;
                   - framing: close-up or wide; colours and brightness; busy or clean background;
                   - branding: logo or product clearly visible or not;
                   - Reels: what the first frame shows (is there a clear hook?), how many scene changes and how fast
                     (from the frame timestamps), whether the cover matches the content;
                   - carousels: number of items, and whether the first item stands out.
                5. Compare the top group with the bottom group. List the visual differences that line up with the
                   metric, each with the posts that support it (for example "3 of 3 top posts open on a face, 0 of 3
                   bottom posts do"). Mention caption length or format only if it clearly confounds the visual
                   pattern.
                6. Finish with 3 concrete creative suggestions for the next posts, and 1 small A/B test the user can
                   run to check the strongest pattern.

                Rules: read the pagelens://glossary/metrics resource first. Missing metric values mean Instagram did
                not return them, never zero. Quote numbers exactly as returned. This is correlation in a small sample,
                not proof: say so, and say how many posts back each pattern. Describe people only by what is visible
                (e.g. "a person smiling at the camera"): never identify who they are, and don't guess age, ethnicity,
                religion or other sensitive traits.
                """.formatted(account, metric, period, count, accountArg);
        return new GetPromptResult("Visual analysis for " + account,
                List.of(new PromptMessage(Role.USER, new TextContent(text))));
    }

    private static String arg(java.util.Map<String, Object> args, String name, String dflt) {
        Object v = args == null ? null : args.get(name);
        return v == null || v.toString().isBlank() ? dflt : v.toString().trim();
    }
}
