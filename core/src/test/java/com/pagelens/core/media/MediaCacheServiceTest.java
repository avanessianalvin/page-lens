package com.pagelens.core.media;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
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
import com.pagelens.core.auth.AccountPurgeService;
import com.pagelens.core.auth.TokenService;
import com.pagelens.core.instagram.IgModels.AccountRef;
import com.pagelens.core.instagram.IgModels.IgMedia;
import com.pagelens.core.instagram.LoginType;
import com.pagelens.core.repo.AccountRepository;
import com.pagelens.core.repo.AuditLogRepository.Actor;
import com.pagelens.core.repo.MediaAssetRepository;
import com.pagelens.core.repo.MediaAssetRepository.Asset;
import com.pagelens.core.repo.MediaAssetRepository.Kind;
import com.pagelens.core.repo.MediaRepository;
import com.pagelens.core.repo.SyncRunRepository.Status;
import com.pagelens.core.sync.SyncService;
import com.pagelens.testsupport.FakeGraphApi;
import com.pagelens.testsupport.FakeGraphApi.Response;
import com.pagelens.testsupport.PageLensTestProperties;
import com.pagelens.testsupport.PostgresTestcontainer;
import com.pagelens.testsupport.TestMedia;

/** The media cache end to end: Graph call for fresh links → CDN downloads → files + media_asset rows. */
@SpringBootTest
@Import(PostgresTestcontainer.class)
@Testcontainers(disabledWithoutDocker = true)
class MediaCacheServiceTest {

    static final FakeGraphApi fake = FakeGraphApi.start();
    static final String IG = "17841400000000001";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        PageLensTestProperties.apply(r, fake);
        r.add("pagelens.media-cache.enabled", () -> "true");
        r.add("pagelens.media-cache.dir", () -> "target/test-media-cache");
    }

    @AfterAll
    static void stop() {
        fake.close();
    }

    @Autowired
    MediaCacheService cache;
    @Autowired
    MediaCacheSettings settings;
    @Autowired
    FrameExtractor frames;
    @Autowired
    MediaAssetRepository assets;
    @Autowired
    MediaRepository media;
    @Autowired
    AccountConnectionService connections;
    @Autowired
    AccountPurgeService purge;
    @Autowired
    AccountRepository accounts;
    @Autowired
    TokenService tokens;
    @Autowired
    SyncService sync;
    @Autowired
    JdbcClient jdbc;

    long accountId;
    AccountRef ref;

    @BeforeEach
    void reset() {
        fake.reset();
        jdbc.sql("DELETE FROM ig_account").update();
        jdbc.sql("DELETE FROM app_setting").update();
        MediaCacheService.deleteTree(cache.root());
        fake.onFixture("GET", "/v27.0/me", "ig-me.json");
        accountId = connections.connectWithToken(LoginType.INSTAGRAM_LOGIN, "TEST-TOKEN-123").getFirst().id();
        ref = tokens.ref(accounts.findById(accountId).orElseThrow());
    }

    @Test
    void cachesImagesCarouselItemsAndVideoFrames() throws Exception {
        boolean ffmpeg = frames.available();
        fake.onBytes("/cdn/photo.png", "image/png", TestMedia.image(2400, 3000, Color.RED, "png"));
        fake.onBytes("/cdn/item0.jpg", "image/jpeg", TestMedia.image(1080, 1080, Color.GREEN, "jpg"));
        fake.onBytes("/cdn/cover.jpg", "image/jpeg", TestMedia.image(720, 1280, Color.BLUE, "jpg"));
        if (ffmpeg) {
            fake.onBytes("/cdn/reel.mp4", "video/mp4",
                    TestMedia.videoWithCuts(frames.ffmpeg().orElseThrow(), Path.of("target/test-media-gen")));
        }
        long photo = post("m-photo", "IMAGE", 3);
        long carousel = post("m-carousel", "CAROUSEL_ALBUM", 2);
        long reel = post("m-reel", "VIDEO", 1);
        links("m-photo", "{\"id\":\"m-photo\",\"media_type\":\"IMAGE\",\"media_url\":\"" + cdn("photo.png") + "?oh=SIG\"}");
        links("m-carousel", "{\"id\":\"m-carousel\",\"media_type\":\"CAROUSEL_ALBUM\",\"children\":{\"data\":["
                + "{\"id\":\"c0\",\"media_type\":\"IMAGE\",\"media_url\":\"" + cdn("item0.jpg") + "\"},"
                + "{\"id\":\"c1\",\"media_type\":\"VIDEO\",\"media_url\":\"" + cdn("reel.mp4") + "\",\"thumbnail_url\":\""
                + cdn("cover.jpg") + "\"}]}}");
        links("m-reel", "{\"id\":\"m-reel\",\"media_type\":\"VIDEO\",\"media_url\":\"" + cdn("reel.mp4")
                + "\",\"thumbnail_url\":\"" + cdn("cover.jpg") + "\"}");

        MediaCacheService.Outcome o = cache.cacheAccount(ref, accountId, false);

        assertThat(o.errors()).isEmpty();
        assertThat(o.cached()).isEqualTo(3);
        assertThat(o.warnings()).hasSize(ffmpeg ? 0 : 1);

        List<Asset> p = assets.forMedia(photo);
        assertThat(p).singleElement().satisfies(a -> {
            assertThat(a.kind()).isEqualTo(Kind.IMAGE);
            assertThat(a.width()).isEqualTo(1254); // 2400×3000 shrunk to a 1568 px longest side
            assertThat(a.height()).isEqualTo(1568);
            assertThat(a.path()).isEqualTo(accountId + "/m-photo/image.jpg");
            assertThat(a.sha256()).hasSize(64);
        });
        assertThat(cache.file(p.getFirst())).hasValueSatisfying(f -> assertThat(f).isRegularFile());
        assertThat(status(photo)).isEqualTo("CACHED");

        List<Asset> c = assets.forMedia(carousel);
        assertThat(c.getFirst().kind()).isEqualTo(Kind.IMAGE);
        assertThat(c.getFirst().itemIndex()).isZero();
        assertThat(c.get(1).kind()).isEqualTo(Kind.COVER);
        assertThat(c.get(1).itemIndex()).isEqualTo(1);
        assertThat(c.get(1).path()).isEqualTo(accountId + "/m-carousel/item-1/cover.jpg");

        List<Asset> r = assets.forMedia(reel);
        assertThat(r.getFirst().kind()).isEqualTo(Kind.COVER);
        if (ffmpeg) {
            assertThat(r).filteredOn(a -> a.kind() == Kind.FRAME).extracting(Asset::positionMs)
                    .containsExactly(0L, 2000L, 4000L);
            assertThat(c).filteredOn(a -> a.kind() == Kind.FRAME).hasSize(3);
            assertThat(status(reel)).isEqualTo("CACHED");
            assertThat(status(carousel)).isEqualTo("CACHED");
        } else {
            assertThat(r).hasSize(1);
            assertThat(status(reel)).isEqualTo("PARTIAL");
        }
        // No video file is kept, and no staging folder is left behind.
        try (var walk = Files.walk(cache.root())) {
            assertThat(walk.map(Path::toString)).noneMatch(s -> s.endsWith(".mp4") || s.endsWith(".tmp")
                    || s.contains(".staging") || s.endsWith(".download"));
        }
        // The posts list now points at the local cover.
        assertThat(media.findPost(photo).orElseThrow().coverAssetId()).isEqualTo(p.getFirst().id());

        // Nothing left to do: a second pass makes no Graph calls.
        int before = fake.requests().size();
        assertThat(cache.cacheAccount(ref, accountId, false).cached()).isZero();
        assertThat(fake.requests()).hasSize(before);

        // Purge removes rows and files.
        purge.purge(accountId, "pagelens.test", Actor.UI);
        assertThat(jdbc.sql("SELECT count(*) FROM media_asset").query(Long.class).single()).isZero();
        assertThat(cache.root().resolve(String.valueOf(accountId))).doesNotExist();
    }

    @Test
    void withheldVideoDeletedPostExpiredLinkAndForeignHost() {
        fake.onBytes("/cdn/cover.jpg", "image/jpeg", TestMedia.image(720, 1280, Color.BLUE, "jpg"));
        fake.on("GET", "/cdn/expired.jpg", r -> new Response(403, "URL signature expired", java.util.Map.of()));
        long withheld = post("m-withheld", "VIDEO", 4);
        long deleted = post("m-deleted", "IMAGE", 3);
        long expired = post("m-expired", "IMAGE", 2);
        long foreign = post("m-foreign", "IMAGE", 1);
        links("m-withheld", "{\"id\":\"m-withheld\",\"media_type\":\"VIDEO\",\"thumbnail_url\":\"" + cdn("cover.jpg") + "\"}");
        fake.on("GET", "/v27.0/m-deleted", r -> new Response(400, "{\"error\":{\"message\":\"Unsupported get request. "
                + "Object with ID 'm-deleted' does not exist\",\"type\":\"GraphMethodException\",\"code\":100,"
                + "\"error_subcode\":33,\"fbtrace_id\":\"t\"}}", java.util.Map.of()));
        links("m-expired", "{\"id\":\"m-expired\",\"media_type\":\"IMAGE\",\"media_url\":\"" + cdn("expired.jpg")
                + "?oh=SECRET-SIGNATURE\"}");
        links("m-foreign", "{\"id\":\"m-foreign\",\"media_type\":\"IMAGE\",\"media_url\":\"https://evil.example.com/x.jpg\"}");

        MediaCacheService.Outcome o = cache.cacheAccount(ref, accountId, false);

        assertThat(status(withheld)).isEqualTo("PARTIAL");
        assertThat(assets.forMedia(withheld)).extracting(Asset::kind).containsExactly(Kind.COVER);
        assertThat(assets.postCache(withheld).error()).contains("withheld by Meta");
        assertThat(status(deleted)).isEqualTo("UNAVAILABLE");
        assertThat(status(expired)).isEqualTo("FAILED");
        assertThat(assets.postCache(expired).error()).contains("HTTP 403").doesNotContain("SECRET-SIGNATURE");
        assertThat(status(foreign)).isEqualTo("FAILED");
        assertThat(assets.postCache(foreign).error()).contains("not an allowed media host");
        assertThat(o.errors()).hasSize(2);
        assertThat(String.join(" ", o.errors())).doesNotContain("SECRET-SIGNATURE");

        // Failed posts are retried until max-attempts (3), then left alone until "Re-cache failed".
        cache.cacheAccount(ref, accountId, false);
        cache.cacheAccount(ref, accountId, false);
        assertThat(cache.cacheAccount(ref, accountId, false).errors()).isEmpty();
        assertThat(attempts(expired)).isEqualTo(3);
        assertThat(assets.resetFailed()).isEqualTo(2);
        assertThat(cache.cacheAccount(ref, accountId, false).errors()).hasSize(2);
    }

    @Test
    void onlyTheLatestPostsAreCachedAndTheSettingIsShared() {
        fake.onBytes("/cdn/a.jpg", "image/jpeg", TestMedia.image(100, 100, Color.RED, "jpg"));
        long newest = post("m-new", "IMAGE", 1);
        long older = post("m-old", "IMAGE", 5);
        links("m-new", "{\"id\":\"m-new\",\"media_type\":\"IMAGE\",\"media_url\":\"" + cdn("a.jpg") + "\"}");
        links("m-old", "{\"id\":\"m-old\",\"media_type\":\"IMAGE\",\"media_url\":\"" + cdn("a.jpg") + "\"}");

        MediaCacheSettings.Values one = new MediaCacheSettings.Values(1, 0.25, 500, 6, 2);
        assertThat(settings.update(one)).isEqualTo(one);
        cache.cacheAccount(ref, accountId, false);

        assertThat(status(newest)).isEqualTo("CACHED");
        assertThat(assets.postCache(older).status()).isNull();

        // Back to the defaults: overrides are removed, and the older post comes into scope.
        assertThat(settings.update(settings.defaults())).isEqualTo(settings.defaults());
        assertThat(jdbc.sql("SELECT count(*) FROM app_setting").query(Long.class).single()).isZero();
        cache.cacheAccount(ref, accountId, false);
        assertThat(status(older)).isEqualTo("CACHED");
        assertThat(cache.stats().posts()).containsEntry("CACHED", 2L);
        assertThat(cache.stats().files()).isEqualTo(2);
    }

    @Test
    void fullSyncRunsTheCacheStepLast() {
        fake.onBytes("/cdn/a.jpg", "image/jpeg", TestMedia.image(100, 100, Color.RED, "jpg"));
        fake.onJson("GET", "/v27.0/" + IG + "/media", "{\"data\":[{\"id\":\"m-sync\",\"media_type\":\"IMAGE\","
                + "\"timestamp\":\"2026-11-01T10:00:00+0000\",\"media_url\":\"" + cdn("a.jpg") + "\"}]}");
        fake.onJson("GET", "/v27.0/m-sync/insights", "{\"data\":[]}");
        fake.onJson("GET", "/v27.0/" + IG + "/insights", "{\"data\":[]}");
        links("m-sync", "{\"id\":\"m-sync\",\"media_type\":\"IMAGE\",\"media_url\":\"" + cdn("a.jpg") + "\"}");

        Status s = sync.run(accountId, SyncService.JobType.FULL, SyncService.Trigger.UI);

        assertThat(s).isIn(Status.SUCCEEDED, Status.PARTIAL); // audience is unavailable in this stub
        long id = media.idFor("m-sync").orElseThrow();
        assertThat(status(id)).isEqualTo("CACHED");
        List<FakeGraphApi.Request> calls = fake.requests().stream().filter(r -> r.path().startsWith("/v27.0/")).toList();
        assertThat(calls.getLast().path()).isEqualTo("/v27.0/m-sync"); // the cache step comes after everything else
    }

    @Autowired
    MediaCacheActions actions;

    @Test
    void manualActionsKeepTheVideoThroughARecacheAndClearedPostsAreLeftAlone() throws Exception {
        byte[] mp4 = frames.available()
                ? TestMedia.videoWithCuts(frames.ffmpeg().orElseThrow(), Path.of("target/test-media-gen"))
                : "not-really-an-mp4".getBytes();
        fake.onBytes("/cdn/v.mp4", "video/mp4", mp4);
        fake.onBytes("/cdn/cover.jpg", "image/jpeg", TestMedia.image(720, 1280, Color.BLUE, "jpg"));
        long reel = post("m-v", "VIDEO", 400); // old posts can be cached by hand too
        long withheld = post("m-w", "VIDEO", 401);
        links("m-v", "{\"id\":\"m-v\",\"media_type\":\"VIDEO\",\"media_url\":\"" + cdn("v.mp4")
                + "\",\"thumbnail_url\":\"" + cdn("cover.jpg") + "\"}");
        links("m-w", "{\"id\":\"m-w\",\"media_type\":\"VIDEO\",\"thumbnail_url\":\"" + cdn("cover.jpg") + "\"}");

        // Keep the original video: stored next to the frames, not listed as an image.
        Asset video = actions.keepVideo(reel, Actor.UI);
        assertThat(video.kind()).isEqualTo(Kind.VIDEO);
        assertThat(video.bytes()).isEqualTo(mp4.length);
        assertThat(cache.location(video)).isEqualTo(cache.root().resolve(accountId + "/m-v/video.mp4")).isRegularFile();
        assertThat(assets.forMedia(reel)).isEmpty();
        if (frames.available()) {
            assertThat(video.durationMs()).isBetween(5000L, 7000L);
        }

        // Re-cache: images and frames are replaced, the kept video stays.
        assertThat(actions.cache(reel, Actor.UI)).isIn(MediaAssetRepository.CacheStatus.CACHED,
                MediaAssetRepository.CacheStatus.PARTIAL);
        assertThat(assets.forMedia(reel)).isNotEmpty().noneMatch(a -> a.kind() == Kind.VIDEO);
        assertThat(assets.video(reel)).isPresent();
        assertThat(cache.location(video)).isRegularFile();
        MediaRepository.CacheSummary summary = media.findPost(reel).orElseThrow().cache();
        assertThat(summary.videoBytes()).isEqualTo((long) mp4.length);
        assertThat(summary.covers()).isEqualTo(1);
        assertThat(media.query(new MediaRepository.PostQuery(accountId, null, null, null, null, false, 50, 0,
                "HAS_VIDEO")).items()).extracting(MediaRepository.Post::id).containsExactly(reel);

        // Meta withholds this one: a readable error, nothing stored.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> actions.keepVideo(withheld, Actor.UI))
                .hasMessageContaining("withholds this video");
        assertThat(assets.video(withheld)).isEmpty();

        // Delete the video only, then clear the whole post: syncs leave a CLEARED post alone.
        assertThat(actions.deleteVideo(reel, Actor.UI)).isTrue();
        assertThat(cache.location(video)).doesNotExist();
        actions.clear(reel, Actor.UI);
        assertThat(status(reel)).isEqualTo("CLEARED");
        assertThat(cache.root().resolve(accountId + "/m-v")).doesNotExist();
        assertThat(media.query(new MediaRepository.PostQuery(accountId, null, null, null, null, false, 50, 0,
                "NOT_CACHED")).items()).extracting(MediaRepository.Post::id).contains(reel);
        settings.update(new MediaCacheSettings.Values(500, 0.3, 1000, 10, 3));
        int before = fake.requests("/v27.0/m-v").size();
        cache.cacheAccount(ref, accountId, false);
        assertThat(fake.requests("/v27.0/m-v")).hasSize(before);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE action LIKE 'media-cache.%'").query(Long.class)
                .single()).isGreaterThanOrEqualTo(5);
    }

    @Test
    void attachedVideoGivesAWithheldPostItsFramesAndSurvivesARecache() throws Exception {
        fake.onBytes("/cdn/cover.jpg", "image/jpeg", TestMedia.image(720, 1280, Color.BLUE, "jpg"));
        long withheld = post("m-att", "VIDEO", 3);
        long photo = post("m-att-photo", "IMAGE", 2);
        links("m-att", "{\"id\":\"m-att\",\"media_type\":\"VIDEO\",\"thumbnail_url\":\"" + cdn("cover.jpg") + "\"}");
        assertThat(actions.cache(withheld, Actor.UI)).isEqualTo(MediaAssetRepository.CacheStatus.PARTIAL);

        if (!frames.available()) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> actions.attachVideo(withheld,
                    new java.io.ByteArrayInputStream(new byte[] {1}), Actor.UI)).hasMessageContaining("ffmpeg is needed");
            return;
        }
        byte[] mp4 = TestMedia.videoWithCuts(frames.ffmpeg().orElseThrow(), Path.of("target/test-media-gen"));

        // Not a video, an empty file, or an image post: refused, nothing stored.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> actions.attachVideo(withheld,
                new java.io.ByteArrayInputStream("not a video".getBytes()), Actor.UI)).hasMessageContaining("isn't a video");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> actions.attachVideo(withheld,
                new java.io.ByteArrayInputStream(new byte[0]), Actor.UI)).hasMessageContaining("empty");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> actions.attachVideo(photo,
                new java.io.ByteArrayInputStream(mp4), Actor.UI)).hasMessageContaining("Only video posts");
        assertThat(assets.video(withheld)).isEmpty();

        // Attach: kept video plus frames from it; the cover stays and the post counts as cached.
        Asset video = actions.attachVideo(withheld, new java.io.ByteArrayInputStream(mp4), Actor.UI);
        assertThat(video.bytes()).isEqualTo(mp4.length);
        assertThat(video.durationMs()).isBetween(5000L, 7000L);
        assertThat(cache.location(video)).isEqualTo(cache.root().resolve(accountId + "/m-att/video.mp4")).isRegularFile();
        assertThat(assets.forMedia(withheld)).extracting(Asset::kind)
                .containsExactly(Kind.COVER, Kind.FRAME, Kind.FRAME, Kind.FRAME);
        assertThat(status(withheld)).isEqualTo("CACHED");
        assertThat(assets.postCache(withheld).error()).isNull();

        // Re-cache: Meta still withholds the video, so the frames come from the attached copy.
        assertThat(actions.cache(withheld, Actor.UI)).isEqualTo(MediaAssetRepository.CacheStatus.CACHED);
        assertThat(assets.forMedia(withheld)).filteredOn(a -> a.kind() == Kind.FRAME).extracting(Asset::positionMs)
                .containsExactly(0L, 2000L, 4000L);
        assertThat(assets.video(withheld)).isPresent();
        try (var walk = Files.walk(cache.root())) {
            assertThat(walk.map(Path::toString)).noneMatch(s -> s.endsWith(".upload") || s.contains(".frames"));
        }
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE action = 'media-cache.attach-video' AND outcome = 'ok'")
                .query(Long.class).single()).isEqualTo(1);
    }

    // ------------------------------------------------------------------------------------------ helpers

    private long post(String igId, String type, int daysAgo) {
        IgMedia m = new IgMedia(igId, null, type, "FEED", null, null, null,
                Instant.now().minus(daysAgo, ChronoUnit.DAYS), null, null, null, null);
        return media.upsert(accountId, m, false, "{}");
    }

    private void links(String igId, String json) {
        fake.onJson("GET", "/v27.0/" + igId, json);
    }

    private static String cdn(String file) {
        return fake.url() + "/cdn/" + file;
    }

    private String status(long mediaId) {
        return assets.postCache(mediaId).status();
    }

    private int attempts(long mediaId) {
        return jdbc.sql("SELECT cache_attempts FROM media WHERE id = :id").param("id", mediaId).query(Integer.class).single();
    }
}
