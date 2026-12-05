package com.pagelens.core.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.pagelens.core.mcp.McpControl.McpSettings;
import com.pagelens.core.repo.McpCallRepository;
import com.pagelens.testsupport.FakeGraphApi;
import com.pagelens.testsupport.PageLensTestProperties;
import com.pagelens.testsupport.PostgresTestcontainer;

/** The owner's MCP settings in app_setting, and the mcp_call activity log. */
@SpringBootTest
@Import(PostgresTestcontainer.class)
@Testcontainers(disabledWithoutDocker = true)
class McpControlTest {

    static final FakeGraphApi fake = FakeGraphApi.start();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        PageLensTestProperties.apply(r, fake);
    }

    @AfterAll
    static void stop() {
        fake.close();
    }

    @Autowired
    McpControl control;
    @Autowired
    McpCallRepository calls;
    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void clean() {
        jdbc.sql("DELETE FROM app_setting WHERE setting_key LIKE 'mcp.%'").update();
        jdbc.sql("DELETE FROM mcp_call").update();
        jdbc.sql("DELETE FROM ig_account").update();
    }

    @Test
    void defaultsUntilTheOwnerChangesSomethingAndBackToNoRowsWhenReset() {
        assertThat(control.current()).isEqualTo(McpControl.DEFAULTS);

        McpSettings changed = new McpSettings(true, Set.of("sync_now", "get_post_media"), Set.of(7L, 3L), 2, 10);
        assertThat(control.update(changed)).isEqualTo(changed);
        assertThat(control.current().visible(3L)).isFalse();
        assertThat(control.current().visible(4L)).isTrue();
        assertThat(jdbc.sql("SELECT setting_value FROM app_setting WHERE setting_key = 'mcp.hidden-accounts'")
                .query(String.class).single()).isEqualTo("3,7");

        assertThat(control.update(McpControl.DEFAULTS)).isEqualTo(McpControl.DEFAULTS);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM app_setting WHERE setting_key LIKE 'mcp.%'").query(Integer.class)
                .single()).isZero();
    }

    @Test
    void rejectsUnknownToolsAndOutOfRangeLimits() {
        assertThatThrownBy(() -> control.update(new McpSettings(false, Set.of("delete_everything"), Set.of(), 5, 100)))
                .hasMessageContaining("Unknown MCP tool");
        assertThatThrownBy(() -> control.update(new McpSettings(false, Set.of(), Set.of(), 0, 100)))
                .hasMessageContaining("syncNowPerDay");
        assertThatThrownBy(() -> control.update(new McpSettings(false, Set.of(), Set.of(), 5, 101)))
                .hasMessageContaining("maxPostsPerAnswer");
    }

    @Test
    void runtimeIsUnknownUntilTheServerReportsIt() {
        assertThat(control.runtime().writeToolsEnabled()).isNull();
        control.recordRuntime(true, false, "1.2.3");
        McpControl.McpRuntime rt = control.runtime();
        assertThat(rt.syncToolEnabled()).isTrue();
        assertThat(rt.writeToolsEnabled()).isFalse();
        assertThat(rt.version()).isEqualTo("1.2.3");
        assertThat(rt.startedAt()).isCloseTo(Instant.now(), org.assertj.core.api.Assertions.within(Duration.ofMinutes(1)));
        // runtime keys don't leak into the owner's settings
        assertThat(control.current()).isEqualTo(McpControl.DEFAULTS);
    }

    @Test
    void activityLogFiltersPagesAndCounts() {
        calls.record("list_posts", "ok", null, "account=biayna limit=20", 12, 900);
        calls.record("sync_now", "limit", "used today", "account=biayna", 3, null);
        calls.record("list_posts", "invalid", "bad sort", "sort_by=x", 1, null);

        assertThat(calls.recent(null, null, null, 10)).extracting(McpCallRepository.McpCall::tool)
                .containsExactly("list_posts", "sync_now", "list_posts");
        assertThat(calls.recent("list_posts", null, null, 10)).hasSize(2);
        assertThat(calls.recent(null, "limit", null, 10)).singleElement()
                .satisfies(c -> assertThat(c.detail()).isEqualTo("used today"));
        var newest = calls.recent(null, null, null, 1).getFirst();
        assertThat(calls.recent(null, null, newest.createdAt().plusNanos(1000), 10)).hasSize(3);

        var stats = calls.stats(Instant.now().minus(Duration.ofDays(1)));
        assertThat(stats.get("list_posts").calls()).isEqualTo(2);
        assertThat(stats.get("list_posts").errors()).isEqualTo(1);
        assertThat(stats.get("sync_now").errors()).isEqualTo(1);

        assertThat(calls.deleteOlderThan(Instant.now().plus(Duration.ofMinutes(1)))).isEqualTo(3);
        assertThat(control.syncsStartedToday()).isZero();
    }

    @Test
    void everyCatalogNameIsUnique() {
        assertThat(McpToolCatalog.TOOLS).extracting(McpToolCatalog.ToolInfo::name).doesNotHaveDuplicates().hasSize(20);
    }
}
