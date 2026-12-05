package com.pagelens.mcp;

import static com.pagelens.testsupport.FakeGraphApi.fixture;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.pagelens.core.auth.AccountConnectionService;
import com.pagelens.core.instagram.LoginType;
import com.pagelens.core.sync.SyncService;
import com.pagelens.core.mcp.McpControl;
import com.pagelens.core.mcp.McpControl.McpSettings;
import com.pagelens.core.mcp.McpToolCatalog;
import com.pagelens.testsupport.FakeGraphApi;
import com.pagelens.testsupport.FakeGraphApi.Response;
import com.pagelens.testsupport.PageLensTestProperties;
import com.pagelens.testsupport.PostgresTestcontainer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The owner's control over Claude's tools (dashboard MCP page), over real MCP JSON-RPC, with every tool registered. */
@SpringBootTest(properties = {"pagelens.mcp.stdio-enabled=false", "pagelens.write-actions-enabled=true",
        "pagelens.mcp.write-tools-enabled=true", "pagelens.publish.poll-initial=10ms"})
@Import(PostgresTestcontainer.class)
@Testcontainers(disabledWithoutDocker = true)
class PageLensMcpControlTest {

    static final FakeGraphApi fake = FakeGraphApi.start();
    static final String IG = "17841400000000001";
    static final DateTimeFormatter IG_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ").withZone(ZoneOffset.UTC);
    static final JsonMapper JSON = JsonMapper.builder().build();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        PageLensTestProperties.apply(r, fake);
    }

    @AfterAll
    static void stop() {
        fake.close();
    }

    @Autowired
    PageLensMcpServer mcp;
    @Autowired
    AccountConnectionService connections;
    @Autowired
    SyncService sync;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    McpControl control;
    long accountId;

    PrintStream toServer;
    BufferedReader fromServer;
    PageLensMcpServer.Running running;
    final AtomicInteger ids = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        fake.reset();
        jdbc.sql("DELETE FROM ig_account").update();
        jdbc.sql("DELETE FROM audit_log").update();
        jdbc.sql("DELETE FROM mcp_call").update();
        jdbc.sql("DELETE FROM sync_run").update();
        jdbc.sql("DELETE FROM app_setting WHERE setting_key LIKE 'mcp.%' AND setting_key NOT LIKE 'mcp.runtime.%'").update();
        stubReadApi();
        accountId = connections.connectWithToken(LoginType.INSTAGRAM_LOGIN, "TEST-TOKEN-123").getFirst().id();
        sync.run(accountId, SyncService.JobType.FULL, SyncService.Trigger.SCHEDULER);
        jdbc.sql("UPDATE ig_token SET scopes = 'instagram_business_content_publish'").update();

        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientOut, 1 << 16);
        PipedOutputStream serverOut = new PipedOutputStream();
        PipedInputStream clientIn = new PipedInputStream(serverOut, 1 << 20);
        toServer = new PrintStream(clientOut, true, StandardCharsets.UTF_8);
        fromServer = new BufferedReader(new InputStreamReader(clientIn, StandardCharsets.UTF_8));
        running = mcp.start(serverIn, serverOut);
        request("initialize", "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}");
        toServer.println("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
    }

    @AfterEach
    void tearDown() throws Exception {
        toServer.close();
        running.awaitClose();
        running.server().closeGracefully();
    }

    @Test
    void catalogListsExactlyTheToolsTheServerRegisters() {
        JsonNode tools = request("tools/list", "{}").path("result").path("tools");
        List<String> names = new ArrayList<>();
        tools.forEach(t -> names.add(t.path("name").asString()));
        assertThat(names).containsExactlyInAnyOrderElementsOf(
                McpToolCatalog.TOOLS.stream().map(McpToolCatalog.ToolInfo::name).toList());
        // the server told the dashboard what the config allows
        assertThat(control.runtime().syncToolEnabled()).isTrue();
        assertThat(control.runtime().writeToolsEnabled()).isTrue();
    }

    @Test
    void aSwitchedOffToolRefusesAtOnceAndTheOthersKeepWorking() {
        control.update(new McpSettings(false, Set.of("list_posts"), Set.of(), 5, 100));
        JsonNode off = callRaw("list_posts", "{}");
        assertThat(off.path("isError").asBoolean()).isTrue();
        assertThat(off.path("content").path(0).path("text").asString()).contains("turned off list_posts");
        assertThat(callTool("list_accounts", "{}").path("accounts")).hasSize(1);

        control.update(new McpSettings(true, Set.of(), Set.of(), 5, 100));
        assertThat(callRaw("list_accounts", "{}").path("content").path(0).path("text").asString()).contains("paused");
        assertThat(outcomes()).isEqualTo("list_posts:disabled,list_accounts:ok,list_accounts:paused");
    }

    @Test
    void aHiddenAccountIsInvisibleToClaude() {
        long post = jdbc.sql("SELECT MIN(id) FROM media").query(Long.class).single();
        control.update(new McpSettings(false, Set.of(), Set.of(accountId), 5, 100));

        assertThat(callTool("list_accounts", "{}").path("accounts")).isEmpty();
        assertThat(callRaw("list_posts", "{\"account\":\"@pagelens.test\"}").path("content").path(0).path("text")
                .asString()).contains("No connected account matches");
        assertThat(callRaw("get_post_details", "{\"post_id\":" + post + "}").path("content").path(0).path("text")
                .asString()).isEqualTo("No post with id " + post);
        long comment = jdbc.sql("SELECT id FROM comment WHERE ig_comment_id = '17900000000000002'").query(Long.class).single();
        assertThat(callRaw("reply_to_comment", "{\"comment_id\":" + comment + ",\"message\":\"Secret words\"}")
                .path("isError").asBoolean()).isTrue();
        assertThat(outcomes()).isEqualTo("list_accounts:ok,list_posts:hidden_account,get_post_details:hidden_account,"
                + "reply_to_comment:hidden_account");
        // the activity log keeps ids and options, never the reply text
        assertThat(jdbc.sql("SELECT string_agg(COALESCE(args_summary, ''), '|') FROM mcp_call").query(String.class).single())
                .contains("comment_id=" + comment).doesNotContain("Secret");
    }

    @Test
    void postsPerAnswerAreCappedAndClaudeIsToldSo() {
        control.update(new McpSettings(false, Set.of(), Set.of(), 5, 1));
        JsonNode posts = callTool("list_posts", "{\"limit\":20}");
        assertThat(posts.path("posts")).hasSize(1);
        assertThat(posts.path("postsCappedAt").asInt()).isEqualTo(1);
        JsonNode top = callTool("get_top_posts", "{\"count\":5,\"period\":\"all\"}");
        assertThat(top.path("posts").size()).isLessThanOrEqualTo(1);
    }

    @Test
    void syncNowStopsAtTheDailyCap() {
        control.update(new McpSettings(false, Set.of(), Set.of(), 1, 100));
        jdbc.sql("INSERT INTO sync_run (account_id, job_type, triggered_by, status, finished_at) "
                + "VALUES (:a, 'FULL', 'mcp', 'SUCCESS', CURRENT_TIMESTAMP)").param("a", accountId).update();
        JsonNode refused = callRaw("sync_now", "{}");
        assertThat(refused.path("isError").asBoolean()).isTrue();
        assertThat(refused.path("content").path(0).path("text").asString()).contains("1 sync a day");
        assertThat(outcomes()).isEqualTo("sync_now:limit");
    }

    @Test
    void argumentSummaryKeepsOnlySafeKeys() {
        assertThat(PageLensTools.summarizeArgs(java.util.Map.of("account", "biayna", "message", "hello there",
                "caption", "x", "limit", 5))).isEqualTo("account=biayna limit=5");
        assertThat(PageLensTools.summarizeArgs(java.util.Map.of())).isNull();
    }

    // ------------------------------------------------------------------------------------------ helpers

    private JsonNode callTool(String name, String args) {
        return JSON.readTree(callToolText(name, args));
    }

    private JsonNode callRaw(String name, String args) {
        return request("tools/call", "{\"name\":\"" + name + "\",\"arguments\":" + args + "}").path("result");
    }

    private String outcomes() {
        return jdbc.sql("SELECT string_agg(tool || ':' || outcome, ',' ORDER BY id) FROM mcp_call").query(String.class).optional().orElse("");
    }

    private String callToolText(String name, String args) {
        JsonNode result = request("tools/call", "{\"name\":\"" + name + "\",\"arguments\":" + args + "}").path("result");
        assertThat(result.path("isError").asBoolean()).as(name + ": " + result).isFalse();
        return result.path("content").path(0).path("text").asString();
    }

    private JsonNode request(String method, String params) {
        int id = ids.incrementAndGet();
        toServer.println("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":" + params + "}");
        try {
            while (true) {
                String line = fromServer.readLine();
                assertThat(line).isNotNull();
                JsonNode msg = JSON.readTree(line);
                if (msg.path("id").asInt(-1) == id) {
                    return msg;
                }
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private void stubReadApi() {
        Instant now = Instant.now();
        String page1 = fixture("media-page1.json").replace("${BASE}", fake.url())
                .replace("${RECENT_1}", IG_TS.format(now.minus(1, ChronoUnit.DAYS)))
                .replace("${RECENT_2}", IG_TS.format(now.minus(2, ChronoUnit.DAYS)));
        fake.onFixture("GET", "/v27.0/me", "ig-me.json");
        fake.on("GET", "/v27.0/" + IG + "/media", r -> Response.json(r.query().containsKey("after")
                ? fixture("media-page2.json") : page1));
        fake.onFixture("GET", "/v27.0/18000000000000003/comments", "comments.json");
        fake.onJson("GET", "/v27.0/18000000000000002/comments", "{\"data\":[]}");
    }
}
