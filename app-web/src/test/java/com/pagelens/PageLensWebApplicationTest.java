package com.pagelens;

import static com.pagelens.testsupport.FakeGraphApi.fixture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.junit.jupiter.Testcontainers;

import com.pagelens.core.auth.AccountConnectionService;
import com.pagelens.core.instagram.LoginType;
import com.pagelens.core.sync.SyncService;
import com.pagelens.testsupport.FakeGraphApi;
import com.pagelens.testsupport.FakeGraphApi.Response;
import com.pagelens.testsupport.PageLensTestProperties;
import com.pagelens.testsupport.PostgresTestcontainer;
import com.pagelens.web.CorrelationIdFilter;

@SpringBootTest
@AutoConfigureMockMvc
@Import(PostgresTestcontainer.class)
@Testcontainers(disabledWithoutDocker = true)
class PageLensWebApplicationTest {

    static final FakeGraphApi fake = FakeGraphApi.start();
    static final String PASSWORD = "correct-horse-battery";
    static final String IG = "17841400000000001";
    static final DateTimeFormatter IG_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ").withZone(ZoneOffset.UTC);
    static final RequestPostProcessor OWNER = user("admin").roles("OWNER");

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        PageLensTestProperties.apply(r, fake);
        String hash = new BCryptPasswordEncoder(4).encode(PASSWORD);
        r.add("pagelens.web.password-hash", () -> hash);
    }

    @AfterAll
    static void stop() {
        fake.close();
    }

    @Autowired
    MockMvcTester mvc;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    AccountConnectionService connections;
    @Autowired
    SyncService sync;
    @Autowired
    com.pagelens.core.media.MediaCacheService mediaCache;
    @Autowired
    com.pagelens.core.repo.MediaAssetRepository mediaAssets;

    @BeforeEach
    void reset() {
        fake.reset();
        jdbc.sql("DELETE FROM ig_account").update();
        jdbc.sql("DELETE FROM api_call_log").update();
        jdbc.sql("DELETE FROM sync_run").update();
    }

    /**
     * Some endpoints (OAuth callback, sync-all) start a sync in the background and return at once.
     * Wait for those runs to finish, so they don't outlive their test and write rows for an account
     * the next test's {@link #reset()} has already deleted (or call the fake API after it closed).
     * Only 'ui' runs are awaited: a test may insert a fake RUNNING row with another trigger.
     */
    @AfterEach
    void awaitBackgroundSyncs() throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(30);
        while (jdbc.sql("SELECT count(*) FROM sync_run WHERE status = 'RUNNING' AND triggered_by = 'ui'")
                .query(Long.class).single() > 0) {
            assertThat(Instant.now()).as("background sync still RUNNING after 30 s").isBefore(deadline);
            Thread.sleep(50);
        }
    }

    // ------------------------------------------------------------------------------------------ security

    @Test
    void healthIsPublicButDetailsAreNot() {
        assertThat(mvc.get().uri("/actuator/health")).hasStatusOk()
                .bodyJson().extractingPath("$.status").isEqualTo("UP");
        assertThat(mvc.get().uri("/actuator/health")).bodyJson().doesNotHavePath("$.components");
        assertThat(mvc.get().uri("/actuator/health").with(OWNER))
                .bodyJson().extractingPath("$.components.db.status").isEqualTo("UP");
    }

    @Test
    void apiRequiresLoginAndAnswers401InsteadOfRedirecting() {
        assertThat(mvc.get().uri("/api/accounts")).hasStatus(401);
        assertThat(mvc.get().uri("/v3/api-docs")).hasStatus(401);
    }

    @Test
    void formLoginWithCsrfCreatesSession() {
        var session = new MockHttpSession();
        assertThat(mvc.post().uri("/api/auth/login").session(session).with(csrf())
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("username", "admin").param("password", PASSWORD))
                .hasStatusOk().bodyJson().extractingPath("$.username").isEqualTo("admin");
        assertThat(mvc.get().uri("/api/accounts").session(session)).hasStatusOk();
        assertThat(mvc.get().uri("/api/auth/session").session(session))
                .bodyJson().extractingPath("$.authenticated").isEqualTo(true);
    }

    @Test
    void loginWithoutCsrfTokenIsRejected() {
        assertThat(mvc.post().uri("/api/auth/login").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("username", "admin").param("password", PASSWORD)).hasStatus(403);
    }

    @Test
    void repeatedLoginFailuresLockTheClientOut() {
        for (int i = 0; i < 5; i++) {
            assertThat(login("wrong-password", "10.0.0.5")).hasStatus(401);
        }
        assertThat(login(PASSWORD, "10.0.0.5")).hasStatus(429); // even the right password, while locked
        assertThat(login(PASSWORD, "10.0.0.6")).hasStatusOk(); // other clients unaffected
    }

    @Test
    void correlationIdHeaderIsGeneratedOrSafelyReused() {
        assertThat(mvc.get().uri("/actuator/health")).headers().hasHeaderSatisfying(CorrelationIdFilter.HEADER,
                v -> assertThat(v.getFirst()).startsWith("http-"));
        assertThat(mvc.get().uri("/actuator/health").header(CorrelationIdFilter.HEADER, "ui-abc123"))
                .headers().hasValue(CorrelationIdFilter.HEADER, "ui-abc123");
        assertThat(mvc.get().uri("/actuator/health").header(CorrelationIdFilter.HEADER, "bad\nvalue"))
                .headers().hasHeaderSatisfying(CorrelationIdFilter.HEADER, v -> assertThat(v.getFirst()).startsWith("http-"));
    }

    @Test
    void spaRoutesAreServedWithoutLogin() {
        assertThat(mvc.get().uri("/accounts")).hasStatusOk();
        assertThat(mvc.get().uri("/posts/12")).hasStatusOk();
    }

    // ------------------------------------------------------------------------------------------ OAuth

    @Test
    void oauthRoundTripValidatesStateAndConnects() throws Exception {
        var session = new MockHttpSession();
        var result = mvc.post().uri("/api/accounts/connect").session(session).with(OWNER).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"loginType\":\"INSTAGRAM_LOGIN\"}").exchange();
        assertThat(result).hasStatusOk();
        String url = com.jayway.jsonpath.JsonPath.read(result.getResponse().getContentAsString(), "$.authorizationUrl");
        String state = FakeGraphApi.parse(url.substring(url.indexOf('?') + 1)).get("state");
        assertThat(state).hasSizeGreaterThan(20);

        // Forged state: rejected.
        assertThat(mvc.get().uri("/auth/callback?code=abc&state=forged").session(session).with(OWNER))
                .hasStatus3xxRedirection().redirectedUrl().startsWith("/accounts?error=");

        // Real round trip.
        mvc.post().uri("/api/accounts/connect").session(session).with(OWNER).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"loginType\":\"INSTAGRAM_LOGIN\"}").exchange();
        String fresh = (String) session.getAttribute("pagelens.oauth.state");
        fake.onFixture("POST", "/oauth/access_token", "oauth-instagram-code.json");
        fake.onFixture("GET", "/access_token", "oauth-long-lived.json");
        stubInstagramAccount();

        assertThat(mvc.get().uri("/auth/callback?code=AQBcode%23_&state=" + fresh).session(session).with(OWNER))
                .hasStatus3xxRedirection().redirectedUrl().isEqualTo("/accounts?connected=1");
        assertThat(jdbc.sql("SELECT username FROM ig_account").query(String.class).single()).isEqualTo("pagelens.test");
        assertThat(session.getAttribute("pagelens.oauth.state")).isNull(); // single use
    }

    @Test
    void tokenPasteConnectNeverEchoesTheToken() {
        stubInstagramAccount();
        var result = mvc.post().uri("/api/accounts/connect-token").with(OWNER).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"loginType\":\"INSTAGRAM_LOGIN\",\"accessToken\":\"TEST-TOKEN-123\"}").exchange();
        assertThat(result).hasStatusOk().bodyJson().extractingPath("$[0].account.username").isEqualTo("pagelens.test");
        assertThat(result).body().asString().doesNotContain("TEST-TOKEN-123");

        // A Unified Login system user token: Facebook Login plus the Instagram account id, no Page lookup.
        fake.onFixture("GET", "/v27.0/17841400000000099", "fb-ig-user.json");
        var direct = mvc.post().uri("/api/accounts/connect-token").with(OWNER).with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"loginType\":\"FACEBOOK_LOGIN\",\"accessToken\":\"TEST-SYSTEM-TOKEN\","
                        + "\"igUserId\":\"17841400000000099\"}").exchange();
        assertThat(direct).hasStatusOk().bodyJson().extractingPath("$[0].account.loginType").isEqualTo("FACEBOOK_LOGIN");
        assertThat(direct).body().asString().doesNotContain("TEST-SYSTEM-TOKEN");
    }

    // ------------------------------------------------------------------------------------------ read API

    @Test
    void readEndpointsServeSyncedData() throws Exception {
        stubInstagramAccount();
        long id = connections.connectWithToken(LoginType.INSTAGRAM_LOGIN, "TEST-TOKEN-123").getFirst().id();
        sync.run(id, SyncService.JobType.FULL, SyncService.Trigger.UI);

        assertThat(mvc.get().uri("/api/accounts").with(OWNER)).hasStatusOk().bodyJson()
                .extractingPath("$[0].token.status").isEqualTo("VALID");

        var posts = mvc.get().uri("/api/accounts/" + id + "/posts?sort=reach&dir=desc").with(OWNER).exchange();
        assertThat(posts).hasStatusOk().bodyJson().extractingPath("$.total").isEqualTo(3);
        assertThat(posts).bodyJson().extractingPath("$.items[0].latest.reach").isEqualTo(900);
        assertThat(posts).bodyJson().extractingPath("$.items[0].postedAt").asString().endsWith("Z");

        assertThat(mvc.get().uri("/api/accounts/" + id + "/posts?type=REELS").with(OWNER))
                .bodyJson().extractingPath("$.total").isEqualTo(1);
        assertThat(mvc.get().uri("/api/accounts/" + id + "/posts?sort=bogus").with(OWNER)).hasStatus(400);

        // Usage bar: the newest recorded usage header, split into its three percentages.
        jdbc.sql("""
                INSERT INTO api_call_log (account_id, http_method, endpoint, http_status, usage_percent, rate_usage_header)
                VALUES (:acc, 'GET', 'graph.instagram.com/v27.0/me', 200, 12,
                        '{"1":[{"type":"instagram","call_count":7,"total_cputime":12,"total_time":3}]}')
                """).param("acc", id).update();
        var usage = mvc.get().uri("/api/usage").with(OWNER).exchange();
        assertThat(usage).hasStatusOk().bodyJson().extractingPath("$[0].usagePercent").isEqualTo(12);
        assertThat(usage).bodyJson().extractingPath("$[0].callCount").isEqualTo(7);
        assertThat(usage).bodyJson().extractingPath("$[0].cpuTime").isEqualTo(12);
        assertThat(usage).bodyJson().extractingPath("$[0].stopAt").isEqualTo(95);

        long reelId = jdbc.sql("SELECT id FROM media WHERE ig_media_id = '18000000000000003'").query(Long.class).single();
        assertThat(mvc.get().uri("/api/posts/" + reelId).with(OWNER)).hasStatusOk().bodyJson()
                .extractingPath("$.history.length()").isEqualTo(1);
        assertThat(mvc.get().uri("/api/posts/" + reelId + "/comments").with(OWNER)).hasStatusOk().bodyJson()
                .extractingPath("$[0].replies[0].username").isEqualTo("pagelens.test");

        assertThat(mvc.get().uri("/api/accounts/" + id + "/insights/daily").with(OWNER)).hasStatusOk()
                .bodyJson().extractingPath("$.length()").isEqualTo(4);
        assertThat(mvc.get().uri("/api/accounts/" + id + "/audience?dimension=country").with(OWNER)).hasStatusOk()
                .bodyJson().extractingPath("$[0].entries[3].smallSample").isEqualTo(true); // FR: 12 < 30

        assertThat(mvc.get().uri("/api/sync-runs").with(OWNER)).bodyJson()
                .extractingPath("$[0].status").isEqualTo("SUCCEEDED");
        // Stop: nothing is running now, so nothing to stop; unknown account 404.
        assertThat(mvc.post().uri("/api/accounts/" + id + "/sync/stop").with(OWNER).with(csrf())).hasStatusOk()
                .bodyJson().extractingPath("$.stopping").isEqualTo(false);
        assertThat(mvc.post().uri("/api/accounts/999999/sync/stop").with(OWNER).with(csrf())).hasStatus(404);
        var calls = mvc.get().uri("/api/logs/api-calls?limit=500").with(OWNER).exchange();
        assertThat(calls).hasStatusOk();
        assertThat(calls).body().asString().contains("access_token=***").doesNotContain("TEST-TOKEN-123");
        assertThat(mvc.get().uri("/api/logs/audit").with(OWNER)).bodyJson()
                .extractingPath("$[0].action").isEqualTo("account.connect");
        assertThat(mvc.get().uri("/api/logs/app?limit=5").with(OWNER)).hasStatusOk();
        assertThat(mvc.get().uri("/api/posts/999999").with(OWNER)).hasStatus(404);

        // Analysis (Phase 2)
        assertThat(mvc.get().uri("/api/accounts/" + id + "/overview").with(OWNER)).hasStatusOk().bodyJson()
                .extractingPath("$.bestRecent[0].reach").isEqualTo(900);
        assertThat(mvc.get().uri("/api/accounts/" + id + "/analysis/top-posts?metric=engagement_rate&period=all&count=2")
                .with(OWNER)).hasStatusOk().bodyJson().extractingPath("$.posts.length()").isEqualTo(2);
        assertThat(mvc.get().uri("/api/accounts/" + id + "/analysis/top-posts?order=bottom&period=all").with(OWNER))
                .bodyJson().extractingPath("$.order").isEqualTo("bottom");
        assertThat(mvc.get().uri("/api/accounts/" + id + "/analysis/formats?period=all").with(OWNER)).hasStatusOk()
                .bodyJson().extractingPath("$.formats[0].format").isEqualTo("REELS");
        assertThat(mvc.get().uri("/api/accounts/" + id + "/analysis/timing?period=all").with(OWNER)).hasStatusOk()
                .bodyJson().extractingPath("$.cells.length()").isEqualTo(3);
        assertThat(mvc.get().uri("/api/accounts/" + id + "/analysis/growth").with(OWNER)).hasStatusOk()
                .bodyJson().extractingPath("$.endFollowers").isEqualTo(1250);
        assertThat(mvc.get().uri("/api/accounts/" + id + "/analysis/captions?period=all").with(OWNER)).hasStatusOk()
                .bodyJson().extractingPath("$.posts").isEqualTo(3);
        assertThat(mvc.get().uri("/api/accounts/" + id + "/analysis/top-posts?metric=impressions").with(OWNER))
                .hasStatus(400);
        assertThat(mvc.get().uri("/api/accounts/" + id + "/analysis/formats?period=last_week").with(OWNER))
                .hasStatus(400);
    }

    @Test
    void mediaCacheEndpointsServeFilesAndSettings() throws Exception {
        stubInstagramAccount();
        long id = connections.connectWithToken(LoginType.INSTAGRAM_LOGIN, "TEST-TOKEN-123").getFirst().id();
        sync.run(id, SyncService.JobType.FULL, SyncService.Trigger.UI);
        long reelId = jdbc.sql("SELECT id FROM media WHERE ig_media_id = '18000000000000003'").query(Long.class).single();

        assertThat(mvc.get().uri("/api/posts/" + reelId + "/media").with(OWNER)).hasStatusOk().bodyJson()
                .extractingPath("$.status").isEqualTo("PENDING");

        // A cached cover, as the sync step would leave it.
        String rel = id + "/18000000000000003/cover.jpg";
        java.nio.file.Path file = mediaCache.root().resolve(rel);
        java.nio.file.Files.createDirectories(file.getParent());
        byte[] jpg = com.pagelens.testsupport.TestMedia.image(90, 160, java.awt.Color.RED, "jpg");
        java.nio.file.Files.write(file, jpg);
        mediaAssets.replaceAll(reelId, java.util.List.of(new com.pagelens.core.repo.MediaAssetRepository.NewAsset(
                com.pagelens.core.repo.MediaAssetRepository.Kind.COVER, null, null, null, rel, 90, 160, jpg.length,
                "a".repeat(64))), java.time.Instant.now());
        long assetId = mediaAssets.forMedia(reelId).getFirst().id();

        assertThat(mvc.get().uri("/api/posts/" + reelId + "/media").with(OWNER)).bodyJson()
                .extractingPath("$.assets[0].kind").isEqualTo("COVER");
        assertThat(mvc.get().uri("/api/accounts/" + id + "/posts?type=REELS").with(OWNER)).bodyJson()
                .extractingPath("$.items[0].coverAssetId").isEqualTo((int) assetId);
        var image = mvc.get().uri("/api/media-assets/" + assetId).with(OWNER).exchange();
        assertThat(image).hasStatusOk().hasContentType(MediaType.IMAGE_JPEG);
        assertThat(image.getResponse().getContentAsByteArray()).isEqualTo(jpg);
        assertThat(mvc.get().uri("/api/media-assets/" + assetId)).hasStatus(401); // login required
        assertThat(mvc.get().uri("/api/media-assets/999999").with(OWNER)).hasStatus(404);

        assertThat(mvc.get().uri("/api/media-cache").with(OWNER)).hasStatusOk().bodyJson()
                .extractingPath("$.stats.files").isEqualTo(1);
        String body = "{\"last\":10,\"sceneThreshold\":0.4,\"minGapMs\":1500,\"maxFrames\":6,\"fallbackFrames\":2}";
        assertThat(mvc.put().uri("/api/media-cache/settings").with(OWNER).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body)).hasStatusOk().bodyJson()
                .extractingPath("$.maxFrames").isEqualTo(6);
        assertThat(mvc.get().uri("/api/media-cache").with(OWNER)).bodyJson()
                .extractingPath("$.settings.last").isEqualTo(10);
        assertThat(mvc.put().uri("/api/media-cache/settings").with(OWNER).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content(body.replace("0.4", "1.5"))).hasStatus(400);
        assertThat(mvc.post().uri("/api/media-cache/retry-failed").with(OWNER).with(csrf())).hasStatusOk()
                .bodyJson().extractingPath("$.reset").isEqualTo(0);
        jdbc.sql("DELETE FROM app_setting").update();

        // A kept original video: listed with its file location, streamed with byte ranges, downloadable.
        String videoRel = id + "/18000000000000003/video.mp4";
        byte[] mp4 = "0123456789-fake-mp4".getBytes();
        java.nio.file.Files.write(mediaCache.root().resolve(videoRel), mp4);
        mediaAssets.putVideo(reelId, new com.pagelens.core.repo.MediaAssetRepository.NewAsset(
                com.pagelens.core.repo.MediaAssetRepository.Kind.VIDEO, null, null, null, videoRel, null, null,
                mp4.length, "b".repeat(64)), 6000L, java.time.Instant.now());
        var media = mvc.get().uri("/api/posts/" + reelId + "/media").with(OWNER).exchange();
        assertThat(media).bodyJson().extractingPath("$.video.durationMs").isEqualTo(6000);
        assertThat(media).bodyJson().extractingPath("$.video.file").asString().endsWith("video.mp4");
        assertThat(media).bodyJson().extractingPath("$.assets.length()").isEqualTo(1); // the video isn't an image
        assertThat(media).bodyJson().extractingPath("$.videoPost").isEqualTo(true);
        long videoId = mediaAssets.video(reelId).orElseThrow().id();
        var range = mvc.get().uri("/api/media-assets/" + videoId).header("Range", "bytes=0-3").with(OWNER).exchange();
        assertThat(range).hasStatus(206);
        assertThat(range.getResponse().getContentAsString()).isEqualTo("0123");
        assertThat(range.getResponse().getContentType()).isEqualTo("video/mp4");
        assertThat(mvc.get().uri("/api/media-assets/" + videoId + "?download=true").with(OWNER).exchange()
                .getResponse().getHeader("Content-Disposition")).contains("attachment").contains("video.mp4");
        assertThat(mvc.get().uri("/api/accounts/" + id + "/posts?cache=HAS_VIDEO").with(OWNER)).bodyJson()
                .extractingPath("$.items[0].cache.videoBytes").isEqualTo(mp4.length);
        assertThat(mvc.get().uri("/api/accounts/" + id + "/posts?cache=bogus").with(OWNER)).hasStatus(400);

        // Manual actions: the cache is disabled in tests, so Cache and Download video are refused readably.
        assertThat(mvc.post().uri("/api/posts/" + reelId + "/media/cache").with(OWNER).with(csrf()))
                .hasStatus(422).bodyJson().extractingPath("$.detail").asString().contains("disabled");
        var upload = new org.springframework.mock.web.MockMultipartFile("file", "mine.mp4", "video/mp4", new byte[16]);
        assertThat(mvc.post().uri("/api/posts/" + reelId + "/media/video/attach").multipart().file(upload)
                .with(OWNER).with(csrf())).hasStatus(422).bodyJson().extractingPath("$.detail").asString().contains("disabled");
        assertThat(mvc.post().uri("/api/posts/999999/media/video/attach").multipart().file(upload)
                .with(OWNER).with(csrf())).hasStatus(404);
        assertThat(mvc.delete().uri("/api/posts/" + reelId + "/media/video").with(OWNER).with(csrf())).hasStatusOk()
                .bodyJson().extractingPath("$.video").isNull();
        assertThat(mvc.delete().uri("/api/posts/" + reelId + "/media").with(OWNER).with(csrf())).hasStatusOk()
                .bodyJson().extractingPath("$.status").isEqualTo("CLEARED");
        assertThat(file).doesNotExist();

        // Bulk queue: runs in the background; here every post fails fast (cache disabled).
        assertThat(mvc.post().uri("/api/media-cache/queue").with(OWNER).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"postIds\":[" + reelId + "]}")).hasStatusOk();
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(mvc.get().uri("/api/media-cache/queue").with(OWNER)).bodyJson()
                        .extractingPath("$.failed").isEqualTo(1));
        assertThat(mvc.post().uri("/api/media-cache/queue").with(OWNER).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"postIds\":[]}")).hasStatus(400);
        assertThat(mvc.delete().uri("/api/media-cache/queue").with(OWNER).with(csrf())).hasStatusOk();
    }

    @Test
    void syncNowReturnsRunIdAndRejectsConcurrentRun() {
        stubInstagramAccount();
        long id = connections.connectWithToken(LoginType.INSTAGRAM_LOGIN, "TEST-TOKEN-123").getFirst().id();
        jdbc.sql("INSERT INTO sync_run (account_id, job_type, triggered_by, status) VALUES (:id, 'FULL', 'mcp', 'RUNNING')")
                .param("id", id).update();
        assertThat(mvc.post().uri("/api/accounts/" + id + "/sync").with(OWNER).with(csrf())).hasStatus(409);
    }

    @Test
    void metaApiCatalogJoinsUsedEndpointsWithTheirCallCounts() {
        jdbc.sql("""
                INSERT INTO api_call_log (http_method, endpoint, http_status, error_code) VALUES
                ('GET', 'graph.facebook.com/v27.0/17841400000000001/comments?fields=id&access_token=***', 200, NULL),
                ('GET', 'https://graph.facebook.com/v27.0/18000000000000003/comments?after=x', 400, 'INVALID_REQUEST'),
                ('POST', 'rupload.facebook.com/ig-api-upload/v27.0/17900000000000001', 200, NULL)
                """).update();
        var body = assertThat(mvc.get().uri("/api/meta-api").with(OWNER)).hasStatusOk().bodyJson();
        body.extractingPath("$.apiVersion").isEqualTo("v27.0");
        body.extractingPath("$.entries[?(@.endpoint.path == '/{ig-media-id}/comments' && @.endpoint.method == 'GET')].calls")
                .asArray().containsExactly(2);
        body.extractingPath("$.entries[?(@.endpoint.path == '/{ig-media-id}/comments' && @.endpoint.method == 'GET')].errors")
                .asArray().containsExactly(1);
        body.extractingPath("$.entries[?(@.endpoint.path == '/ig-api-upload/{ig-container-id}')].calls")
                .asArray().containsExactly(1);
        body.extractingPath("$.entries[?(@.endpoint.status == 'AVAILABLE')].calls").asArray().isNotEmpty()
                .allMatch(c -> ((Number) c).longValue() == 0);
        // GET /{id} serves profile, media node and container reads
        body.extractingPath("$.entries[?(@.endpoint.path == '/{ig-user-id}' && @.endpoint.method == 'GET')].sharedWith")
                .asArray().containsExactly(2);
    }

    @Test
    void mcpPageListsToolsSavesTheOwnersSwitchesAndShowsActivity() {
        jdbc.sql("DELETE FROM app_setting WHERE setting_key LIKE 'mcp.%'").update();
        jdbc.sql("DELETE FROM mcp_call").update();
        jdbc.sql("""
                INSERT INTO mcp_call (tool, outcome, args_summary, duration_ms) VALUES
                ('list_posts', 'ok', 'limit=20', 12), ('list_posts', 'invalid', 'sort_by=x', 1)
                """).update();

        var body = assertThat(mvc.get().uri("/api/mcp").with(OWNER)).hasStatusOk().bodyJson();
        body.extractingPath("$.tools.length()").isEqualTo(20);
        body.extractingPath("$.tools[?(@.name == 'list_posts')].calls30d").asArray().containsExactly(2);
        body.extractingPath("$.tools[?(@.name == 'list_posts')].errors30d").asArray().containsExactly(1);
        // the MCP server hasn't reported its config yet: write tools stay locked
        body.extractingPath("$.tools[?(@.name == 'publish_post')].locked").asArray().containsExactly(true);
        body.extractingPath("$.tools[?(@.name == 'sync_now')].locked").asArray().containsExactly(false);
        body.extractingPath("$.settings.syncNowPerDay").isEqualTo(5);

        assertThat(mvc.put().uri("/api/mcp/settings").with(OWNER).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"disabledTools\":[\"get_post_media\"],\"maxPostsPerAnswer\":25}")).hasStatusOk().bodyJson()
                .extractingPath("$.maxPostsPerAnswer").isEqualTo(25);
        assertThat(mvc.get().uri("/api/mcp").with(OWNER)).bodyJson()
                .extractingPath("$.tools[?(@.name == 'get_post_media')].enabled").asArray().containsExactly(false);
        assertThat(mvc.put().uri("/api/mcp/settings").with(OWNER).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"disabledTools\":[\"nope\"]}")).hasStatus(400);
        assertThat(jdbc.sql("SELECT COUNT(*) FROM audit_log WHERE action = 'mcp.settings'").query(Integer.class).single())
                .isEqualTo(1);

        assertThat(mvc.get().uri("/api/mcp/activity?outcome=invalid").with(OWNER)).hasStatusOk().bodyJson()
                .extractingPath("$[*].args").asArray().containsExactly("sort_by=x");
        jdbc.sql("DELETE FROM app_setting WHERE setting_key LIKE 'mcp.%'").update();
    }

    @Test
    void opsEndpointsAlertsSettingsExportPurgeAndSyncAll() throws Exception {
        stubInstagramAccount();
        long id = connections.connectWithToken(LoginType.INSTAGRAM_LOGIN, "TEST-TOKEN-123").getFirst().id();
        sync.run(id, SyncService.JobType.FULL, SyncService.Trigger.UI);

        assertThat(mvc.get().uri("/api/alerts").with(OWNER)).hasStatusOk().bodyJson()
                .extractingPath("$[*].kind").asArray().contains("backup_stale");
        assertThat(mvc.get().uri("/api/settings").with(OWNER)).hasStatusOk().bodyJson()
                .extractingPath("$.backupEnabled").isEqualTo(true);
        assertThat(mvc.get().uri("/api/backups").with(OWNER)).hasStatusOk();
        assertThat(mvc.get().uri("/actuator/health").with(OWNER)).bodyJson()
                .extractingPath("$.components.pagelens.details.alerts").isEqualTo(1);

        var csv = mvc.get().uri("/api/export/posts.csv?accountId=" + id).with(OWNER).exchange();
        assertThat(csv).hasStatusOk().headers().hasHeaderSatisfying("Content-Disposition",
                v -> assertThat(v.getFirst()).contains("attachment").contains("pagelens-pagelens.test-posts-"));
        byte[] bytes = csv.getResponse().getContentAsByteArray();
        assertThat(new String(bytes, java.nio.charset.StandardCharsets.UTF_8)).startsWith("﻿post_id").contains("سلام");
        assertThat(mvc.get().uri("/api/export/posts.json?accountId=" + id).with(OWNER)).hasStatusOk()
                .bodyJson().extractingPath("$.length()").isEqualTo(3);
        assertThat(mvc.get().uri("/api/export/daily.csv?accountId=" + id).with(OWNER)).hasStatusOk();
        assertThat(mvc.get().uri("/api/export/posts.csv?accountId=999999").with(OWNER)).hasStatus(404);

        assertThat(mvc.post().uri("/api/accounts/" + id + "/purge?confirm=nope").with(OWNER).with(csrf())).hasStatus(400);
        assertThat(mvc.post().uri("/api/accounts/" + id + "/purge?confirm=pagelens.test").with(OWNER).with(csrf()))
                .hasStatusOk().bodyJson().extractingPath("$.posts").isEqualTo(3);

        assertThat(mvc.post().uri("/api/accounts/sync-all").with(OWNER).with(csrf())).hasStatus(202)
                .bodyJson().extractingPath("$.started.length()").isEqualTo(1);
    }

    @Test
    void writeActionsAreForbiddenByDefault() {
        assertThat(mvc.get().uri("/api/write-status").with(OWNER)).bodyJson()
                .extractingPath("$.writeActionsEnabled").isEqualTo(false);
        assertThat(mvc.post().uri("/api/comments/1/reply").with(OWNER).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"hi\"}")).hasStatus(403)
                .bodyJson().extractingPath("$.detail").asString().contains("PAGELENS_WRITE_ACTIONS_ENABLED");
        assertThat(mvc.post().uri("/api/publish").with(OWNER).with(csrf()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"accountId\":1,\"kind\":\"IMAGE\",\"items\":[{\"type\":\"IMAGE\",\"url\":\"https://example.com/a.jpg\"}]}"))
                .hasStatus(403);
        // A dry run is allowed and explains why it would fail.
        assertThat(mvc.post().uri("/api/comments/1/reply").with(OWNER).with(csrf())
                .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"hi\",\"dryRun\":true}")).hasStatus(422);
        // CSRF still applies to writes.
        assertThat(mvc.post().uri("/api/comments/1/reply").with(OWNER)
                .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"hi\"}")).hasStatus(403);
    }

    @Test
    void disconnectDeletesAccount() {
        stubInstagramAccount();
        long id = connections.connectWithToken(LoginType.INSTAGRAM_LOGIN, "TEST-TOKEN-123").getFirst().id();
        assertThat(mvc.delete().uri("/api/accounts/" + id).with(OWNER).with(csrf())).hasStatus(204);
        assertThat(mvc.delete().uri("/api/accounts/" + id).with(OWNER).with(csrf())).hasStatus(404);
    }

    /** Writes the OpenAPI spec for the frontend's typed client (frontend: npm run gen:api). */
    @Test
    void exportsOpenApiSpec() throws Exception {
        var result = mvc.get().uri("/v3/api-docs").with(OWNER).exchange();
        assertThat(result).hasStatusOk().bodyJson().extractingPath("$.paths['/api/accounts/{id}/posts']").isNotNull();
        Path out = Path.of("target", "openapi.json");
        Files.createDirectories(out.getParent());
        Files.writeString(out, result.getResponse().getContentAsString());
    }

    // ------------------------------------------------------------------------------------------ helpers

    private org.springframework.test.web.servlet.assertj.MvcTestResult login(String password, String remoteAddr) {
        return mvc.post().uri("/api/auth/login").with(csrf()).with(r -> {
                    r.setRemoteAddr(remoteAddr);
                    return r;
                })
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("username", "admin").param("password", password).exchange();
    }

    private void stubInstagramAccount() {
        Instant now = Instant.now();
        String page1 = fixture("media-page1.json").replace("${BASE}", fake.url())
                .replace("${RECENT_1}", IG_TS.format(now.minus(1, ChronoUnit.DAYS)))
                .replace("${RECENT_2}", IG_TS.format(now.minus(2, ChronoUnit.DAYS)));
        fake.onFixture("GET", "/v27.0/me", "ig-me.json");
        fake.on("GET", "/v27.0/" + IG + "/media", r -> Response.json(r.query().containsKey("after")
                ? fixture("media-page2.json") : page1));
        fake.onFixture("GET", "/v27.0/18000000000000003/insights", "media-insights-reel.json");
        fake.onFixture("GET", "/v27.0/18000000000000002/insights", "media-insights-feed.json");
        fake.onFixture("GET", "/v27.0/18000000000000001/insights", "media-insights-feed.json");
        fake.onFixture("GET", "/v27.0/18000000000000003/comments", "comments.json");
        fake.onJson("GET", "/v27.0/18000000000000002/comments", "{\"data\":[]}");
        fake.on("GET", "/v27.0/" + IG + "/insights", r -> switch (r.query().get("metric")) {
            case "follows_and_unfollows" -> Response.json(fixture("follows-and-unfollows.json"));
            case "follower_demographics" -> Response.json(fixture("demographics-country.json"));
            default -> Response.json(fixture("account-day.json"));
        });
    }
}
