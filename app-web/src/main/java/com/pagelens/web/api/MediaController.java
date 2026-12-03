package com.pagelens.web.api;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.pagelens.core.media.MediaCacheService;
import com.pagelens.core.media.MediaCacheSettings;
import com.pagelens.core.repo.AuditLogRepository;
import com.pagelens.core.repo.AuditLogRepository.Actor;
import com.pagelens.core.repo.MediaAssetRepository;
import com.pagelens.core.repo.MediaAssetRepository.Asset;
import com.pagelens.core.repo.MediaRepository;

/** The local media cache: a post's images and frames, the files themselves, and the cache's settings. */
@RestController
@RequestMapping("/api")
public class MediaController {

    public record AssetView(long id, String kind, Integer itemIndex, Integer frameIndex, Long positionMs,
                            Integer width, Integer height) {
    }

    public record PostMedia(String status, String note, Instant cachedAt, List<AssetView> assets) {
    }

    public record MediaCacheView(MediaCacheService.Stats stats, MediaCacheSettings.Values settings,
                                 MediaCacheSettings.Values defaults) {
    }

    private final MediaAssetRepository assets;
    private final MediaRepository media;
    private final MediaCacheService cache;
    private final MediaCacheSettings settings;
    private final AuditLogRepository audit;

    public MediaController(MediaAssetRepository assets, MediaRepository media, MediaCacheService cache,
                           MediaCacheSettings settings, AuditLogRepository audit) {
        this.assets = assets;
        this.media = media;
        this.cache = cache;
        this.settings = settings;
        this.audit = audit;
    }

    @GetMapping("/posts/{id}/media")
    public PostMedia postMedia(@PathVariable long id) {
        media.findPost(id).orElseThrow(() -> new NotFoundException("Post " + id));
        MediaAssetRepository.PostCache c = assets.postCache(id);
        List<AssetView> views = assets.forMedia(id).stream()
                .map(a -> new AssetView(a.id(), a.kind().name(), a.itemIndex(), a.frameIndex(), a.positionMs(),
                        a.width(), a.height()))
                .toList();
        return new PostMedia(c.status() == null ? "PENDING" : c.status(), c.error(), c.cachedAt(), views);
    }

    /** One cached file. The path comes from the database, never from the request. */
    @GetMapping("/media-assets/{assetId}")
    public ResponseEntity<byte[]> file(@PathVariable long assetId) throws IOException {
        Asset a = assets.find(assetId).orElseThrow(() -> new NotFoundException("Media file " + assetId));
        Path file = cache.file(a).orElseThrow(() -> new NotFoundException("Media file " + assetId));
        return ResponseEntity.ok()
                .contentType(MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePrivate())
                .eTag("\"" + a.sha256() + "\"")
                .body(Files.readAllBytes(file));
    }

    @GetMapping("/media-cache")
    public MediaCacheView mediaCache() {
        return new MediaCacheView(cache.stats(), settings.current(), settings.defaults());
    }

    /** Saves the owner settings; they apply from the next sync, in every PageLens process. */
    @PutMapping("/media-cache/settings")
    public MediaCacheSettings.Values updateSettings(@RequestBody MediaCacheSettings.Values values) {
        MediaCacheSettings.Values saved = settings.update(values);
        audit.record(Actor.UI, "media-cache.settings", "media cache", saved.toString(), false, "ok");
        return saved;
    }

    /** Makes failed posts eligible again; the next sync retries them. */
    @PostMapping("/media-cache/retry-failed")
    public Map<String, Integer> retryFailed() {
        int n = assets.resetFailed();
        audit.record(Actor.UI, "media-cache.retry-failed", "media cache", n + " posts", false, "ok");
        return Map.of("reset", n);
    }
}
