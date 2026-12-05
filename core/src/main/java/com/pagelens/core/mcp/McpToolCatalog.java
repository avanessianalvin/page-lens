package com.pagelens.core.mcp;

import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Every tool the PageLens MCP server can offer, for the dashboard's MCP page. The server itself lives in app-mcp,
 * which app-web doesn't depend on; a test there checks that this list matches the tools the server registers.
 */
public final class McpToolCatalog {

    /** What a tool touches. */
    public enum Access { DB_READ, INSTAGRAM_READ, INSTAGRAM_WRITE }

    /** Which config switch the tool also needs: none, the sync tool switch, or both write switches. */
    public enum Group { DB_READ, INSTAGRAM_READ, INSTAGRAM_WRITE }

    public record ToolInfo(String name, String title, Group group, Access access, String summary) {
    }

    public static final List<ToolInfo> TOOLS = List.of(
            db("list_accounts", "List accounts", "Connected accounts, followers, token and last sync."),
            db("get_account_overview", "Account overview", "Followers and their change, 7-day reach and views, best and worst recent posts."),
            db("list_posts", "List posts", "Posts with their latest metrics; filters by date and format."),
            db("get_post_details", "Post details", "One post with all metrics and its snapshot history."),
            db("get_post_comments", "Post comments", "Stored comment threads of a post, with the comment text."),
            db("get_post_media", "Post images and frames", "Cached photos, covers and video frames, sent as images Claude can see."),
            db("get_top_posts", "Top posts", "Best posts by a metric over a period."),
            db("get_bottom_posts", "Bottom posts", "Worst posts by a metric over a period."),
            db("compare_formats", "Compare formats", "Reels vs carousels vs images vs feed videos."),
            db("get_best_posting_times", "Best posting times", "Average performance by weekday and hour."),
            db("get_audience_breakdown", "Audience breakdown", "Followers by country, city, age and gender."),
            db("get_follower_growth", "Follower growth", "Follower count over time, or follows per post."),
            db("get_caption_stats", "Caption statistics", "Performance by caption length, script, hashtags and call to action."),
            db("get_sync_status", "Sync status", "Recent sync runs, alerts, token health and rate-limit use."),
            new ToolInfo("sync_now", "Sync now", Group.INSTAGRAM_READ, Access.INSTAGRAM_READ,
                    "Starts a sync: reads from Instagram and saves to the database. Spends API budget."),
            new ToolInfo("stop_sync", "Stop sync", Group.INSTAGRAM_READ, Access.DB_READ,
                    "Stops an account's running sync after the current post."),
            new ToolInfo("reply_to_comment", "Reply to a comment", Group.INSTAGRAM_WRITE, Access.INSTAGRAM_WRITE,
                    "Posts a public reply as the account (dry run first)."),
            new ToolInfo("hide_comment", "Hide or unhide a comment", Group.INSTAGRAM_WRITE, Access.INSTAGRAM_WRITE,
                    "Hides or unhides a comment on the account's posts (dry run first)."),
            new ToolInfo("publish_post", "Publish a post", Group.INSTAGRAM_WRITE, Access.INSTAGRAM_WRITE,
                    "Publishes a photo, Reel, story or carousel from public URLs (dry run first)."),
            new ToolInfo("get_publish_status", "Publish status", Group.INSTAGRAM_WRITE, Access.DB_READ,
                    "Status of a publish job started by publish_post."));

    private static final Set<String> NAMES = TOOLS.stream().map(ToolInfo::name).collect(Collectors.toUnmodifiableSet());

    private McpToolCatalog() {
    }

    public static boolean exists(String name) {
        return NAMES.contains(name);
    }

    public static Optional<ToolInfo> find(String name) {
        return TOOLS.stream().filter(t -> t.name().equals(name)).findFirst();
    }

    private static ToolInfo db(String name, String title, String summary) {
        return new ToolInfo(name, title, Group.DB_READ, Access.DB_READ, summary);
    }
}
