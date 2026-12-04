package com.pagelens.core.sync;

import static com.pagelens.testsupport.FakeGraphApi.fixture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.List;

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

import com.pagelens.core.auth.AccountConnectionService;
import com.pagelens.core.instagram.LoginType;
import com.pagelens.core.repo.AccountRepository;
import com.pagelens.core.repo.AuditLogRepository.Actor;
import com.pagelens.core.repo.SyncRunRepository.Status;
import com.pagelens.core.sync.SyncService.JobType;
import com.pagelens.core.sync.SyncService.Trigger;
import com.pagelens.testsupport.FakeGraphApi;
import com.pagelens.testsupport.FakeGraphApi.Response;
import com.pagelens.testsupport.PageLensTestProperties;
import com.pagelens.testsupport.PostgresTestcontainer;

/** End to end: connect → sync → database, against a fake Graph API and a real PostgreSQL. */
@SpringBootTest
@Import(PostgresTestcontainer.class)
@Testcontainers(disabledWithoutDocker = true)
class SyncServiceTest {

    static final FakeGraphApi fake = FakeGraphApi.start();
    static final String IG = "17841400000000001";
    static final DateTimeFormatter IG_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ").withZone(ZoneOffset.UTC);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        PageLensTestProperties.apply(r, fake);
    }

    @AfterAll
    static void stop() {
        fake.close();
    }

    @Autowired
    SyncService sync;
    @Autowired
    AccountConnectionService connections;
    @Autowired
    AccountRepository accounts;
    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void reset() {
        fake.reset();
        jdbc.sql("DELETE FROM ig_account").update();
        jdbc.sql("DELETE FROM api_call_log").update();
        jdbc.sql("DELETE FROM audit_log").update();
        jdbc.sql("DELETE FROM sync_run").update();
    }

    @Test
    void firstFullSyncStoresEverythingAndRerunIsIdempotent() {
        stubInstagramAccount();
        long id = connectInstagram();

        assertThat(sync.run(id, JobType.FULL, Trigger.UI)).isEqualTo(Status.SUCCEEDED);

        assertThat(count("media")).isEqualTo(3);
        assertThat(count("media_insight_snapshot")).isEqualTo(3);
        // Live progress was recorded on the run row; each phase reports done <= total.
        var progress = jdbc.sql("SELECT progress_phase, progress_done, progress_total FROM sync_run "
                + "ORDER BY id DESC LIMIT 1").query((rs, n) -> new Object[] {rs.getString(1),
                rs.getObject(2), rs.getObject(3)}).single();
        assertThat(progress[0]).isNotNull();
        if (progress[2] != null) {
            assertThat((Integer) progress[1]).isLessThanOrEqualTo((Integer) progress[2]);
        }
        assertThat(count("comment")).isEqualTo(3); // 2 threads + 1 reply
        assertThat(jdbc.sql("SELECT count(*) FROM comment WHERE parent_id IS NOT NULL").query(Long.class).single()).isEqualTo(1);
        assertThat(jdbc.sql("SELECT media_product_type FROM media WHERE ig_media_id = '18000000000000001'")
                .query(String.class).single()).isEqualTo("FEED"); // inferred
        assertThat(jdbc.sql("SELECT avg_watch_time_ms FROM media_insight_snapshot s JOIN media m ON m.id = s.media_id "
                + "WHERE m.ig_media_id = '18000000000000003'").query(Long.class).single()).isEqualTo(7400L);
        assertThat(jdbc.sql("SELECT extra_metrics FROM media_insight_snapshot s JOIN media m ON m.id = s.media_id "
                + "WHERE m.ig_media_id = '18000000000000003'").query(String.class).single())
                .contains("ig_reels_video_view_total_time");
        // Reposts get their own column (sortable), not extra_metrics.
        assertThat(jdbc.sql("SELECT reposts FROM media_insight_snapshot s JOIN media m ON m.id = s.media_id "
                + "WHERE m.ig_media_id = '18000000000000002'").query(Long.class).single()).isEqualTo(7L);
        assertThat(jdbc.sql("SELECT count(*) FROM media_insight_snapshot WHERE extra_metrics LIKE '%reposts%'")
                .query(Long.class).single()).isZero();
        var byReposts = mediaRepository.query(new com.pagelens.core.repo.MediaRepository.PostQuery(id, null, null, null,
                "reposts", false, 10, 0)).items();
        assertThat(byReposts.getFirst().latest().reposts()).isEqualTo(7L);
        assertThat(byReposts.getLast().latest().reposts()).isNull(); // the Reel returned none: last, not 0
        // Feed post insights returned no views: NULL, not 0.
        assertThat(jdbc.sql("SELECT views FROM media_insight_snapshot s JOIN media m ON m.id = s.media_id "
                + "WHERE m.ig_media_id = '18000000000000002'").query(Long.class).optional()).isEmpty();

        assertThat(count("account_daily_metric")).isEqualTo(4); // backfill-days=3 → 3 days + today
        assertThat(jdbc.sql("SELECT followers_count FROM account_daily_metric WHERE day = CURRENT_DATE")
                .query(Long.class).single()).isEqualTo(1250L);
        assertThat(jdbc.sql("SELECT extra_metrics FROM account_daily_metric ORDER BY day LIMIT 1")
                .query(String.class).single()).contains("\"FOLLOWER\":12");
        assertThat(count("audience_snapshot")).isEqualTo(16); // 4 breakdowns × 4 rows (fixture)

        assertThat(accounts.findById(id).orElseThrow().lastSyncedAt()).isNotNull();
        assertThat(jdbc.sql("SELECT count(*) FROM api_call_log WHERE endpoint LIKE '%TEST-TOKEN%' "
                + "OR endpoint LIKE '%SECRET-IN-NEXT-URL%'").query(Long.class).single()).isZero();

        // Second run: upserts, no duplicates; a fresh insight snapshot per refreshed post; audience once per day.
        assertThat(sync.run(id, JobType.FULL, Trigger.SCHEDULER)).isEqualTo(Status.SUCCEEDED);
        assertThat(count("media")).isEqualTo(3);
        assertThat(count("comment")).isEqualTo(3);
        assertThat(count("account_daily_metric")).isEqualTo(4);
        assertThat(count("audience_snapshot")).isEqualTo(16);
        assertThat(count("media_insight_snapshot")).isEqualTo(5); // 2 recent posts refreshed; old post not yet stale
    }

    @Test
    void insightsJobRefreshesEveryPostAndOnePostCanBeRefreshedAlone() {
        stubInstagramAccount();
        long id = connectInstagram();
        assertThat(sync.run(id, JobType.FULL, Trigger.UI)).isEqualTo(Status.SUCCEEDED);
        long snapshots = count("media_insight_snapshot");
        long comments = count("comment");

        // INSIGHTS: all 3 posts, the old one too (a FULL run skips it until it is stale), and nothing else.
        assertThat(sync.run(id, JobType.INSIGHTS, Trigger.UI)).isEqualTo(Status.SUCCEEDED);
        assertThat(count("media_insight_snapshot")).isEqualTo(snapshots + 3);
        var progress = syncRuns.recent(id, 1).getFirst();
        assertThat(progress.jobType()).isEqualTo("INSIGHTS");
        assertThat(progress.progressPhase()).isEqualTo("insights");
        assertThat(progress.progressDone()).isEqualTo(3);
        assertThat(progress.progressTotal()).isEqualTo(3);

        // One post: fresh details, a new snapshot, comments; no sync_run row.
        fake.onJson("GET", "/v27.0/18000000000000003", """
                {"id":"18000000000000003","caption":"Edited caption","media_type":"VIDEO","media_product_type":"REELS",
                 "like_count":99,"comments_count":2,"timestamp":"%s"}
                """.formatted(IG_TS.format(Instant.now().minus(1, ChronoUnit.DAYS))));
        long postId = jdbc.sql("SELECT id FROM media WHERE ig_media_id = '18000000000000003'").query(Long.class).single();
        long runsBefore = count("sync_run");
        var r = sync.refreshPost(postId);
        assertThat(r.errors()).isEmpty();
        assertThat(r.items()).isGreaterThanOrEqualTo(2);
        assertThat(jdbc.sql("SELECT caption FROM media WHERE id = :id").param("id", postId).query(String.class).single())
                .isEqualTo("Edited caption");
        assertThat(jdbc.sql("SELECT like_count FROM media WHERE id = :id").param("id", postId).query(Long.class).single())
                .isEqualTo(99L);
        assertThat(count("media_insight_snapshot")).isEqualTo(snapshots + 4);
        assertThat(count("comment")).isEqualTo(comments); // same threads, upserted
        assertThat(count("sync_run")).isEqualTo(runsBefore);
    }

    @Test
    void commentsJobFetchesEveryPostWithCommentsAndOnePostCanBeRefreshedAlone() {
        stubInstagramAccount();
        long id = connectInstagram();
        assertThat(sync.run(id, JobType.FULL, Trigger.UI)).isEqualTo(Status.SUCCEEDED);
        jdbc.sql("DELETE FROM comment").update();
        jdbc.sql("UPDATE media SET last_comments_at = NULL, comments_count = 0 WHERE ig_media_id = '18000000000000001'").update();
        jdbc.sql("UPDATE media SET last_comments_at = NULL").update();

        // COMMENTS: posts with comments (or an unknown count) only; the post with 0 comments costs no call.
        assertThat(sync.run(id, JobType.COMMENTS, Trigger.UI)).isEqualTo(Status.SUCCEEDED);
        assertThat(count("comment")).isEqualTo(3);
        var run = syncRuns.recent(id, 1).getFirst();
        assertThat(run.progressPhase()).isEqualTo("comments");
        assertThat(run.progressDone()).isEqualTo(run.progressTotal());
        assertThat(jdbc.sql("SELECT last_comments_at FROM media WHERE ig_media_id = '18000000000000001'")
                .query(java.sql.Timestamp.class).optional()).isEmpty();

        // One post: its threads again (upserted, no duplicates).
        long reel = jdbc.sql("SELECT id FROM media WHERE ig_media_id = '18000000000000003'").query(Long.class).single();
        var r = sync.refreshComments(reel);
        assertThat(r.errors()).isEmpty();
        assertThat(r.items()).isPositive();
        assertThat(count("comment")).isEqualTo(3);
        assertThat(mediaRepository.commentsFetchedAt(reel)).isPresent();
    }

    @Test
    void aRunningSyncStopsAfterTheCurrentPostWhenAsked() {
        stubInstagramAccount();
        long id = connectInstagram();
        assertThat(sync.run(id, JobType.FULL, Trigger.UI)).isEqualTo(Status.SUCCEEDED);
        assertThat(sync.requestStop(id, Trigger.UI)).isEmpty(); // nothing running
        jdbc.sql("UPDATE media SET last_comments_at = NULL, comments_count = NULL").update();

        // The first comments request asks for a stop (as the Stop button would, mid-run): no second post is read.
        java.util.concurrent.atomic.AtomicReference<java.util.Optional<Long>> asked = new java.util.concurrent.atomic.AtomicReference<>();
        for (String post : new String[] {"18000000000000001", "18000000000000002", "18000000000000003"}) {
            fake.on("GET", "/v27.0/" + post + "/comments", r -> {
                asked.compareAndSet(null, sync.requestStop(id, Trigger.UI));
                return Response.json("{\"data\":[]}");
            });
        }
        int before = fake.requests().size();
        assertThat(sync.run(id, JobType.COMMENTS, Trigger.UI)).isEqualTo(Status.STOPPED);

        assertThat(asked.get()).isPresent();
        assertThat(fake.requests().size() - before).isEqualTo(1);
        var run = syncRuns.recent(id, 1).getFirst();
        assertThat(run.id()).isEqualTo(asked.get().orElseThrow());
        assertThat(run.status()).isEqualTo("STOPPED");
        assertThat(run.stopRequestedAt()).isNotNull();
        assertThat(run.errorMessage()).startsWith("Stopped from the dashboard during comments at 1/3");
        assertThat(sync.requestStop(id, Trigger.MCP)).isEmpty(); // finished runs can't be stopped again
    }

    @Test
    void progressIsReadBackAndOnlyWrittenWhileRunning() {
        stubInstagramAccount();
        long id = connectInstagram();
        long run = syncRuns.start(id, "FULL", "ui", "test");
        syncRuns.progress(run, "insights", 15, 101);
        var r = syncRuns.find(run).orElseThrow();
        assertThat(r.progressPhase()).isEqualTo("insights");
        assertThat(r.progressDone()).isEqualTo(15);
        assertThat(r.progressTotal()).isEqualTo(101);

        syncRuns.progress(run, "media", null, null);
        assertThat(syncRuns.find(run).orElseThrow().progressTotal()).isNull();

        syncRuns.finish(run, Status.SUCCEEDED, 3, null);
        syncRuns.progress(run, "comments", 1, 2); // late update from a finished run is ignored
        assertThat(syncRuns.find(run).orElseThrow().progressPhase()).isEqualTo("media");
    }

    @Test
    void tokenStoredEncrypted() {
        stubInstagramAccount();
        long id = connectInstagram();
        byte[] stored = jdbc.sql("SELECT encrypted_token FROM ig_token WHERE account_id = :id").param("id", id)
                .query(byte[].class).single();
        assertThat(new String(stored, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("TEST-TOKEN");
    }

    @Test
    void invalidTokenMarksAccountForReconnect() {
        stubInstagramAccount();
        long id = connectInstagram();
        fake.on("GET", "/v27.0/me", r -> Response.error(400, 190, "Error validating access token: Session has expired"));

        assertThat(sync.run(id, JobType.FULL, Trigger.SCHEDULER)).isEqualTo(Status.FAILED);

        var account = accounts.findById(id).orElseThrow();
        assertThat(account.status()).isEqualTo("NEEDS_RECONNECT");
        assertThat(account.statusMessage()).contains("Reconnect");
        assertThat(jdbc.sql("SELECT status FROM ig_token WHERE account_id = :id").param("id", id)
                .query(String.class).single()).isEqualTo("INVALID");
        assertThat(count("media")).isZero(); // aborted before touching media
    }

    @Test
    void onlyOneRunPerAccountAtATime() {
        stubInstagramAccount();
        long id = connectInstagram();
        jdbc.sql("INSERT INTO sync_run (account_id, job_type, triggered_by, status) VALUES (:id, 'FULL', 'mcp', 'RUNNING')")
                .param("id", id).update();

        assertThatThrownBy(() -> sync.run(id, JobType.FULL, Trigger.UI))
                .isInstanceOf(SyncService.AlreadyRunningException.class);
    }

    @Test
    void storiesAreStoredWithInsightsAndUnsupportedEdgeIsSkipped() {
        stubInstagramAccount();
        long id = connectInstagram();
        fake.on("GET", "/v27.0/" + IG + "/stories", r -> Response.json("""
                {"data":[{"id":"18100000000000001","media_type":"IMAGE","timestamp":"%s"}]}"""
                .formatted(IG_TS.format(Instant.now().minus(2, ChronoUnit.HOURS)))));
        fake.onJson("GET", "/v27.0/18100000000000001/insights",
                "{\"data\":[{\"name\":\"reach\",\"period\":\"lifetime\",\"values\":[{\"value\":44}]}]}");

        assertThat(sync.run(id, JobType.STORIES, Trigger.SCHEDULER)).isEqualTo(Status.SUCCEEDED);
        assertThat(jdbc.sql("SELECT is_story FROM media WHERE ig_media_id = '18100000000000001'")
                .query(Boolean.class).single()).isTrue();
        assertThat(count("media_insight_snapshot")).isEqualTo(1);

        // A refused edge (e.g. Instagram Login) disables polling: SKIPPED, not a failure every 3 hours.
        fake.on("GET", "/v27.0/" + IG + "/stories", r -> Response.error(400, 100, "Unsupported get request"));
        assertThat(sync.run(id, JobType.STORIES, Trigger.SCHEDULER)).isEqualTo(Status.SKIPPED);
        int storyCalls = fake.requests("/v27.0/" + IG + "/stories").size();
        assertThat(sync.run(id, JobType.STORIES, Trigger.SCHEDULER)).isEqualTo(Status.SKIPPED);
        assertThat(fake.requests("/v27.0/" + IG + "/stories")).hasSize(storyCalls); // not called again
    }

    @Test
    void disconnectPurgesAllAccountData() {
        stubInstagramAccount();
        long id = connectInstagram();
        sync.run(id, JobType.FULL, Trigger.UI);

        assertThat(connections.disconnect(id, Actor.UI)).isTrue();

        for (String table : List.of("ig_account", "ig_token", "media", "media_insight_snapshot", "comment",
                "account_daily_metric", "audience_snapshot")) {
            assertThat(count(table)).as(table).isZero();
        }
        assertThat(jdbc.sql("SELECT action FROM audit_log ORDER BY id").query(String.class).list())
                .containsExactly("account.connect", "account.disconnect");
    }

    @Test
    void facebookLoginConnectsEveryPageLinkedAccount() {
        fake.on("GET", "/v27.0/oauth/access_token", r -> Response.json(r.query().containsKey("code")
                ? "{\"access_token\":\"FB-SHORT\",\"token_type\":\"bearer\",\"expires_in\":3600}"
                : fixture("oauth-long-lived.json")));
        fake.onFixture("GET", "/v27.0/me/accounts", "fb-me-accounts.json");
        fake.onFixture("GET", "/v27.0/17841400000000099", "fb-ig-user.json");

        var connected = connections.completeAuthorization(LoginType.FACEBOOK_LOGIN, "code123");

        assertThat(connected).singleElement().satisfies(a -> {
            assertThat(a.loginType()).isEqualTo(LoginType.FACEBOOK_LOGIN);
            assertThat(a.facebookPageId()).isEqualTo("100000000000001");
            assertThat(a.followersCount()).isEqualTo(5000L);
        });
        assertThat(jdbc.sql("SELECT expires_at IS NOT NULL FROM ig_token").query(Boolean.class).single()).isTrue();
    }

    @Test
    void systemUserTokenConnectsDirectlyByInstagramIdWithoutPageOrExchange() {
        fake.onFixture("GET", "/v27.0/17841400000000099", "fb-ig-user.json");

        var connected = connections.connectWithToken(LoginType.FACEBOOK_LOGIN, " TEST-SYSTEM-TOKEN ", "17841400000000099");

        assertThat(connected).singleElement().satisfies(a -> {
            assertThat(a.loginType()).isEqualTo(LoginType.FACEBOOK_LOGIN);
            assertThat(a.igUserId()).isEqualTo("17841400000000099");
            assertThat(a.facebookPageId()).isNull();
            assertThat(a.followersCount()).isEqualTo(5000L);
        });
        assertThat(fake.requests("/v27.0/me/accounts")).isEmpty();
        assertThat(fake.requests("/v27.0/oauth/access_token")).isEmpty();
        assertThat(jdbc.sql("SELECT expires_at IS NULL FROM ig_token").query(Boolean.class).single()).isTrue();
        assertThat(tokenService.ref(connected.getFirst()).accessToken()).isEqualTo("TEST-SYSTEM-TOKEN");
    }

    @Test
    void pastedTokenArgumentsAreCheckedBeforeAnyCall() {
        assertThatThrownBy(() -> connections.connectWithToken(LoginType.INSTAGRAM_LOGIN, "EAATEST-TOKEN-123"))
                .hasMessageContaining("Choose Facebook Login");
        assertThatThrownBy(() -> connections.connectWithToken(LoginType.INSTAGRAM_LOGIN, "TEST-TOKEN-123", "1784"))
                .hasMessageContaining("only used with Facebook Login");
        assertThatThrownBy(() -> connections.connectWithToken(LoginType.FACEBOOK_LOGIN, "TEST-TOKEN-123", "../me"))
                .hasMessageContaining("digits only");
        assertThat(fake.requests("/v27.0/me")).isEmpty();
    }

    // ------------------------------------------------------------------------------------------ helpers

    @Autowired
    com.pagelens.core.repo.MediaRepository mediaRepository;
    @Autowired
    com.pagelens.core.repo.SyncRunRepository syncRuns;
    @Autowired
    com.pagelens.core.auth.TokenService tokenService;
    @Autowired
    com.pagelens.core.write.PublishService publishService;

    @Test
    void scheduledFullSyncWaitsForARunningStoriesJobInsteadOfSkipping() throws Exception {
        stubInstagramAccount();
        long id = connectInstagram();
        long busy = jdbc.sql("INSERT INTO sync_run (account_id, job_type, triggered_by, status) "
                + "VALUES (:id, 'STORIES', 'scheduler', 'RUNNING') RETURNING id").param("id", id).query(Long.class).single();
        SyncScheduler scheduler = new SyncScheduler(sync, tokenService, accounts, publishService);
        scheduler.busyRetryDelay = java.time.Duration.ofMillis(50);
        scheduler.busyRetries = 100;
        var account = accounts.findById(id).orElseThrow();

        // STORIES never waits.
        assertThatThrownBy(() -> scheduler.runWhenFree(account, JobType.STORIES))
                .isInstanceOf(SyncService.AlreadyRunningException.class);

        // FULL waits until the other run finishes, then runs.
        Thread finisher = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                return;
            }
            jdbc.sql("UPDATE sync_run SET status = 'SUCCEEDED', finished_at = now() WHERE id = :id").param("id", busy).update();
        });
        scheduler.runWhenFree(account, JobType.FULL);
        finisher.join();
        assertThat(jdbc.sql("SELECT status FROM sync_run WHERE job_type = 'FULL'").query(String.class).single())
                .isEqualTo("SUCCEEDED");

        // Gives up after its retries.
        jdbc.sql("INSERT INTO sync_run (account_id, job_type, triggered_by, status) VALUES (:id, 'FULL', 'ui', 'RUNNING')")
                .param("id", id).update();
        scheduler.busyRetries = 2;
        assertThatThrownBy(() -> scheduler.runWhenFree(account, JobType.FULL))
                .isInstanceOf(SyncService.AlreadyRunningException.class);
    }

    private long connectInstagram() {
        return connections.connectWithToken(LoginType.INSTAGRAM_LOGIN, "TEST-TOKEN-123").getFirst().id();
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

    private long count(String table) {
        return jdbc.sql("SELECT count(*) FROM " + table).query(Long.class).single();
    }
}
