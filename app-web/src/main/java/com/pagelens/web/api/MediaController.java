package com.pagelens.web.api;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.pagelens.core.media.MediaCacheActions;
import com.pagelens.core.media.MediaCacheService;
import com.pagelens.core.media.MediaCacheSettings;
import com.pagelens.core.repo.AuditLogRepository;
import com.pagelens.core.repo.AuditLogRepository.Actor;
import com.pagelens.core.repo.MediaAssetRepository;
import com.pagelens.core.repo.MediaAssetRepository.Asset;
import com.pagelens.core.repo.MediaAssetRepository.CacheTarget;
import com.pagelens.core.repo.MediaRepository;

/**
 * The local media cache: a post's images, frames and kept video, where they are on disk, the files themselves,
 * the owner's manual actions (cache, keep video, delete, bulk queue) and the cache's settings.
 */
@RestController
@RequestMapping("/api")
public class MediaController {

    /** {@code file}: absolute path on this machine, for use outside PageLens. */
    public record AssetView(long id, String kind, Integer itemIndex, Integer frameIndex, Long positionMs,
                            Integer width, Integer height, long bytes, String file) {
    }

    /** The kept original video of a post. */
    public record VideoView(long id, long bytes, Long durationMs, String file, Instant fetchedAt) {
    }

    /**
     * {@code folder}: the post's cache folder (absolute; it may not exist yet). {@code canKeepVideo}: a video post
     * whose original can be downloaded (false when Meta withholds it or it is not a video).
     */
    public record PostMedia(String status, String note, Instant cachedAt, List<AssetView> assets, VideoView video,
                            String folder, boolean videoPost, boolean videoWithheld) {
    }

    public record MediaCacheView(MediaCacheService.Stats stats, MediaCacheSettings.Values settings,
                                 MediaCacheSettings.Values defaults) {
    }

    public record QueueRequest(List<Long> postIds) {
    }

    private static final String WITHHELD = "video withheld by Meta";

    private final MediaAssetRepository assets;
    private final MediaRepository media;
    private final MediaCacheService cache;
    private final MediaCacheSettings settings;
    private final MediaCacheActions actions;
    private final MediaCacheQueue queue;
    private final AuditLogRepository audit;

    public MediaController(MediaAssetRepository assets, MediaRepository media, MediaCacheService cache,
                           MediaCacheSettings settings, MediaCacheActions actions, MediaCacheQueue queue,
                           AuditLogRepository audit) {
        this.assets = assets;
        this.media = media;
        this.cache = cache;
        this.settings = settings;
        this.actions = actions;
        this.queue = queue;
        this.audit = audit;
    }

    @GetMapping("/posts/{id}/media")
    public PostMedia postMedia(@PathVariable long id) {
        media.findPost(id).orElseThrow(() -> new NotFoundException("Post " + id));
        CacheTarget t = actions.target(id);
        MediaAssetRepository.PostCache c = assets.postCache(id);
        List<AssetView> views = assets.forMedia(id).stream()
                .map(a -> new AssetView(a.id(), a.kind().name(), a.itemIndex(), a.frameIndex(), a.positionMs(),
                        a.width(), a.height(), a.bytes(), cache.location(a).toString()))
                .toList();
        VideoView video = assets.video(id)
                .map(v -> new VideoView(v.id(), v.bytes(), v.durationMs(), cache.location(v).toString(), v.fetchedAt()))
                .orElse(null);
        boolean withheld = c.error() != null && c.error().contains(WITHHELD);
        return new PostMedia(c.status() == null ? "PENDING" : c.status(), c.error(), c.cachedAt(), views, video,
                cache.folder(t).toString(), "VIDEO".equals(t.mediaType()), withheld);
    }

    /** Caches (or re-caches) one post now, whatever its age; a kept video stays. Calls Instagram once. */
    @PostMapping("/posts/{id}/media/cache")
    public PostMedia cachePost(@PathVariable long id) {
        media.findPost(id).orElseThrow(() -> new NotFoundException("Post " + id));
        actions.cache(id, Actor.UI);
        return postMedia(id);
    }

    /** Downloads and keeps the post's original video (video posts only). Calls Instagram once. */
    @PostMapping("/posts/{id}/media/video")
    public PostMedia keepVideo(@PathVariable long id) {
        media.findPost(id).orElseThrow(() -> new NotFoundException("Post " + id));
        actions.keepVideo(id, Actor.UI);
        return postMedia(id);
    }

    /**
     * Attaches the owner's own copy of a video post (MP4/MOV, up to 2 GB): for videos Meta withholds, or the original
     * file. It becomes the kept video and the post's frames are taken from it. No Instagram call.
     */
    @PostMapping(value = "/posts/{id}/media/video/attach", consumes = "multipart/form-data")
    public PostMedia attachVideo(@PathVariable long id, @RequestParam("file") MultipartFile file) throws IOException {
        media.findPost(id).orElseThrow(() -> new NotFoundException("Post " + id));
        try (InputStream in = file.getInputStream()) {
            actions.attachVideo(id, in, Actor.UI);
        }
        return postMedia(id);
    }

    /** Deletes the post's cached files and kept video; automatic syncs then skip it until it is cached by hand. */
    @DeleteMapping("/posts/{id}/media")
    public PostMedia clearPost(@PathVariable long id) {
        media.findPost(id).orElseThrow(() -> new NotFoundException("Post " + id));
        actions.clear(id, Actor.UI);
        return postMedia(id);
    }

    /** Deletes only the kept original video. */
    @DeleteMapping("/posts/{id}/media/video")
    public PostMedia deleteVideo(@PathVariable long id) {
        media.findPost(id).orElseThrow(() -> new NotFoundException("Post " + id));
        actions.deleteVideo(id, Actor.UI);
        return postMedia(id);
    }

    /** Queues posts for caching in the background, one at a time (Posts page: Cache selected). */
    @PostMapping("/media-cache/queue")
    public MediaCacheQueue.QueueStatus enqueue(@RequestBody QueueRequest req) {
        MediaCacheQueue.QueueStatus s = queue.enqueue(req.postIds());
        audit.record(Actor.UI, "media-cache.queue", "media cache", req.postIds().size() + " posts", false, "ok");
        return s;
    }

    @GetMapping("/media-cache/queue")
    public MediaCacheQueue.QueueStatus queueStatus() {
        return queue.status();
    }

    /** Drops the posts still waiting; the one in progress finishes. */
    @DeleteMapping("/media-cache/queue")
    public MediaCacheQueue.QueueStatus stopQueue() {
        return queue.stop();
    }

    /**
     * One cached file: a JPEG, or a kept MP4 (with byte ranges, so the browser can seek). {@code download=true}
     * sends it as an attachment. The path comes from the database, never from the request.
     */
    @GetMapping("/media-assets/{assetId}")
    public ResponseEntity<Resource> file(@PathVariable long assetId,
                                         @RequestParam(defaultValue = "false") boolean download) {
        Asset a = assets.find(assetId).orElseThrow(() -> new NotFoundException("Media file " + assetId));
        Path file = cache.file(a).orElseThrow(() -> new NotFoundException("Media file " + assetId));
        boolean video = a.kind() == MediaAssetRepository.Kind.VIDEO;
        var response = ResponseEntity.ok()
                .contentType(video ? MediaType.parseMediaType("video/mp4") : MediaType.IMAGE_JPEG)
                .cacheControl(CacheControl.maxAge(Duration.ofDays(1)).cachePrivate())
                .eTag("\"" + a.sha256() + "\"");
        if (download) {
            String name = actions.target(a.mediaId()).igMediaId() + "-" + file.getFileName();
            response.header(HttpHeaders.CONTENT_DISPOSITION,
                    ContentDisposition.attachment().filename(name).build().toString());
        }
        return response.body(new FileSystemResource(file));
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
