package com.pagelens.core.media;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.pagelens.core.config.MediaCacheProperties;
import com.pagelens.core.instagram.GraphApiException;
import com.pagelens.core.instagram.GraphApiException.Kind;
import com.pagelens.core.instagram.IgModels.AccountRef;
import com.pagelens.core.instagram.IgModels.MediaLinks;
import com.pagelens.core.instagram.InstagramApi;
import com.pagelens.core.instagram.SecretMasker;
import com.pagelens.core.repo.MediaAssetRepository;
import com.pagelens.core.repo.MediaAssetRepository.Asset;
import com.pagelens.core.repo.MediaAssetRepository.CacheStatus;
import com.pagelens.core.repo.MediaAssetRepository.CacheTarget;
import com.pagelens.core.repo.MediaAssetRepository.NewAsset;

/**
 * The local media cache (docs/MEDIA_CACHE_PLAN.md): a sync step that downloads post images, video covers and
 * video frames into {@code pagelens.media-cache.dir}, so Claude can look at them (MCP {@code get_post_media}) and
 * the dashboard's thumbnails survive Meta's expiring links. Per post it makes one Graph call (fresh links,
 * carousel items included); the files come from Meta's CDN, which doesn't count against the rate budget.
 * Videos themselves are not kept by the sync: they are downloaded to a temp file, turned into frames, and deleted.
 * The owner can keep a post's original video by hand ({@link #downloadVideo}); it then survives re-caching.
 */
@Service
public class MediaCacheService {

    /** What one cache pass did. {@code errors} make the sync run PARTIAL; {@code warnings} are logged once. */
    public record Outcome(int cached, List<String> errors, List<String> warnings) {
    }

    /** Cache size and state, for the dashboard. */
    public record Stats(String dir, long bytes, long maxBytes, long files, Map<String, Long> posts,
                        boolean ffmpegAvailable, String ffmpegPath, boolean enabled) {
    }

    private static final Logger log = LoggerFactory.getLogger(MediaCacheService.class);
    private static final Duration STORY_WINDOW = Duration.ofHours(24);
    static final String VIDEO_FILE = "video.mp4";

    /** Posts being cached right now (sync or a manual action), so two never work on the same folder. */
    private final Set<Long> busy = ConcurrentHashMap.newKeySet();

    private final MediaCacheProperties props;
    private final MediaCacheSettings settings;
    private final MediaAssetRepository assets;
    private final InstagramApi api;
    private final CdnDownloader downloader;
    private final FrameExtractor frames;
    private final Clock clock;

    public MediaCacheService(MediaCacheProperties props, MediaCacheSettings settings, MediaAssetRepository assets,
                             InstagramApi api, CdnDownloader downloader, FrameExtractor frames, Clock clock) {
        this.props = props;
        this.settings = settings;
        this.assets = assets;
        this.api = api;
        this.downloader = downloader;
        this.frames = frames;
        this.clock = clock;
    }

    public boolean enabled() {
        return props.enabled();
    }

    public Path root() {
        return Path.of(props.dir()).toAbsolutePath().normalize();
    }

    /**
     * Caches up to {@code batch} pending posts of one account. Token and rate-limit errors are rethrown (the run
     * must stop); every other problem is recorded on the post and reported in the outcome.
     */
    public Outcome cacheAccount(AccountRef ref, long accountId, boolean storiesOnly) {
        return cacheAccount(ref, accountId, storiesOnly, (done, total) -> { });
    }

    /** As above, reporting (done, total) after each post for the sync progress bar. */
    public Outcome cacheAccount(AccountRef ref, long accountId, boolean storiesOnly,
                                BiConsumer<Integer, Integer> progress) {
        Instant now = clock.instant();
        MediaCacheSettings.Values s = settings.current();
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        boolean ffmpeg = frames.available();
        if (!ffmpeg) {
            warnings.add("ffmpeg not found (pagelens.media-cache.ffmpeg-dir / PAGELENS_FFMPEG_DIR): videos get their cover only");
        }
        List<CacheTarget> targets = assets.pending(accountId, s.last(), now.minus(STORY_WINDOW), props.maxAttempts(),
                props.batch(), storiesOnly);
        int cached = 0;
        int done = 0;
        progress.accept(0, targets.size());
        for (CacheTarget t : targets) {
            if (assets.totalBytes() >= props.maxBytes()) {
                errors.add("media cache full (" + props.maxGb() + " GB, pagelens.media-cache.max-gb): downloads paused");
                break;
            }
            if (!busy.add(t.id())) {
                continue; // a manual action is working on it
            }
            try {
                CacheStatus status = cachePost(ref, t, s, ffmpeg, now);
                if (status == CacheStatus.CACHED || status == CacheStatus.PARTIAL) {
                    cached++;
                }
            } catch (GraphApiException e) {
                if (e.kind() == Kind.TOKEN_INVALID || e.kind() == Kind.RATE_LIMITED) {
                    throw e;
                }
                if (e.kind() == Kind.INVALID_REQUEST && Integer.valueOf(33).equals(e.subcode())) {
                    // code 100 / subcode 33: "Object does not exist" (deleted post)
                    assets.markResult(t.id(), CacheStatus.UNAVAILABLE, "post no longer on Instagram", now);
                } else {
                    fail(t, e.getMessage(), errors, now);
                }
            } catch (RuntimeException e) {
                fail(t, e.getClass().getSimpleName() + ": " + e.getMessage(), errors, now);
            } finally {
                busy.remove(t.id());
                progress.accept(++done, targets.size());
            }
        }
        return new Outcome(cached, errors, warnings);
    }

    // ------------------------------------------------------------------------------------ manual actions

    /**
     * Caches one post now (Posts page: Cache / Re-cache), whatever its age, status or the latest-N setting.
     * Replaces the post's images and frames; a kept original video stays. Errors are recorded on the post and
     * rethrown with a readable message; token and rate-limit errors are rethrown as they are.
     */
    public CacheStatus cacheOne(AccountRef ref, CacheTarget t) {
        requireEnabled();
        requireRoom();
        Instant now = clock.instant();
        claim(t);
        try {
            return cachePost(ref, t, settings.current(), frames.available(), now);
        } catch (GraphApiException e) {
            if (e.kind() == Kind.TOKEN_INVALID || e.kind() == Kind.RATE_LIMITED) {
                throw e;
            }
            if (e.kind() == Kind.INVALID_REQUEST && Integer.valueOf(33).equals(e.subcode())) {
                assets.markResult(t.id(), CacheStatus.UNAVAILABLE, "post no longer on Instagram", now);
                return CacheStatus.UNAVAILABLE;
            }
            throw recordFailure(t, e.getMessage(), now);
        } catch (RuntimeException e) {
            throw recordFailure(t, e.getMessage(), now);
        } finally {
            busy.remove(t.id());
        }
    }

    /**
     * Downloads and keeps the original MP4 of a video post (Posts page: Download video), next to its frames. It
     * counts toward the size cap. One Graph call for a fresh link, then the CDN download. Throws with a readable
     * message when Meta withholds the video or the cache is full.
     */
    public Asset downloadVideo(AccountRef ref, CacheTarget t) {
        requireEnabled();
        requireRoom();
        if (!"VIDEO".equals(t.mediaType())) {
            throw new IllegalArgumentException("Only video posts (Reels and videos) have a video to keep");
        }
        claim(t);
        String relDir = t.accountId() + "/" + safe(t.igMediaId());
        Path dir = inRoot(relDir);
        Path part = dir.resolve(VIDEO_FILE + ".part");
        try {
            MediaLinks links = api.mediaLinks(ref, t.igMediaId());
            if (links.mediaUrl() == null) {
                throw new IllegalStateException("Meta withholds this video (copyrighted audio or flagged): "
                        + "only the cover is available");
            }
            createDirs(dir);
            long size = downloader.download(links.mediaUrl(), part);
            if (assets.totalBytes() + size > props.maxBytes()) {
                throw new IllegalStateException("not enough room: the video (" + (size / (1024 * 1024))
                        + " MB) would exceed the media cache cap of " + props.maxGb() + " GB");
            }
            Path target = dir.resolve(VIDEO_FILE);
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            Long durationMs = null;
            if (frames.available()) {
                try {
                    durationMs = Math.round(frames.duration(target) * 1000);
                } catch (RuntimeException e) {
                    log.debug("No duration for {}: {}", t.igMediaId(), e.getMessage());
                }
            }
            Instant now = clock.instant();
            assets.putVideo(t.id(), asset(MediaAssetRepository.Kind.VIDEO, null, null, null,
                    relDir + "/" + VIDEO_FILE, target, null), durationMs, now);
            return assets.video(t.id()).orElseThrow();
        } catch (CdnDownloader.DownloadException e) {
            throw new IllegalStateException(SecretMasker.mask("video download failed: " + e.getMessage()));
        } catch (IOException e) {
            throw new IllegalStateException("could not store the video: " + e.getMessage());
        } finally {
            try {
                Files.deleteIfExists(part);
            } catch (IOException ignored) {
                // a leftover .part file is overwritten next time
            }
            busy.remove(t.id());
        }
    }

    /**
     * Attaches the owner's own copy of a video post: one they downloaded themselves because Meta withholds it, or
     * the original file. It becomes the post's kept video (replacing any), and the post's frames are taken from it
     * (replacing any; the cover stays). Needs ffmpeg, which also checks that the file is a readable video. Nothing
     * is sent to Instagram.
     */
    public Asset attachVideo(CacheTarget t, InputStream content) {
        requireEnabled();
        requireRoom();
        if (!"VIDEO".equals(t.mediaType())) {
            throw new IllegalArgumentException("Only video posts (Reels and videos) can have a video attached");
        }
        if (!frames.available()) {
            throw new IllegalStateException("ffmpeg is needed to check the video and take its frames "
                    + "(pagelens.media-cache.ffmpeg-dir / PAGELENS_FFMPEG_DIR)");
        }
        claim(t);
        String relDir = t.accountId() + "/" + safe(t.igMediaId());
        Path dir = inRoot(relDir);
        Path part = dir.resolve(VIDEO_FILE + ".upload");
        Path framesDir = inRoot(relDir + ".frames");
        try {
            createDirs(dir);
            long size = Files.copy(content, part, StandardCopyOption.REPLACE_EXISTING);
            if (size == 0) {
                throw new IllegalArgumentException("The file is empty");
            }
            long current = assets.video(t.id()).map(Asset::bytes).orElse(0L);
            if (assets.totalBytes() - current + size > props.maxBytes()) {
                throw new IllegalStateException("not enough room: the video (" + (size / (1024 * 1024))
                        + " MB) would exceed the media cache cap of " + props.maxGb() + " GB");
            }
            double seconds;
            try {
                seconds = frames.duration(part);
            } catch (FrameExtractor.FfmpegException e) {
                seconds = 0;
            }
            if (seconds <= 0) {
                throw new IllegalArgumentException("This file isn't a video ffmpeg can read (MP4 or MOV expected)");
            }
            deleteTree(framesDir);
            createDirs(framesDir);
            List<FrameExtractor.Frame> extracted = frames.extract(part, framesDir, settings.current());
            if (extracted.isEmpty()) {
                throw new IllegalStateException("ffmpeg found no frames in this video");
            }
            // Swap in the new frames and the video; the cover and other images stay.
            try (Stream<Path> old = Files.list(dir)) {
                for (Path p : old.filter(p -> p.getFileName().toString().matches("frame-\\d+\\.jpg")).toList()) {
                    Files.delete(p);
                }
            }
            List<NewAsset> found = new ArrayList<>();
            for (FrameExtractor.Frame f : extracted) {
                Path target = dir.resolve(f.path().getFileName());
                Files.move(f.path(), target, StandardCopyOption.REPLACE_EXISTING);
                found.add(asset(MediaAssetRepository.Kind.FRAME, null, f.index(), f.positionMs(),
                        relDir + "/" + target.getFileName(), target, ImageResizer.size(target)));
            }
            Path video = dir.resolve(VIDEO_FILE);
            Files.move(part, video, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            Instant now = clock.instant();
            assets.replaceFrames(t.id(), found, now);
            assets.putVideo(t.id(), asset(MediaAssetRepository.Kind.VIDEO, null, null, null,
                    relDir + "/" + VIDEO_FILE, video, null), Math.round(seconds * 1000), now);
            assets.markResult(t.id(), CacheStatus.CACHED, null, now);
            return assets.video(t.id()).orElseThrow();
        } catch (IOException e) {
            throw new IllegalStateException("could not store the video: " + e.getMessage());
        } catch (FrameExtractor.FfmpegException e) {
            throw new IllegalStateException("ffmpeg could not take frames from this video: " + e.getMessage());
        } finally {
            try {
                Files.deleteIfExists(part);
            } catch (IOException ignored) {
                // overwritten next time
            }
            deleteTree(framesDir);
            busy.remove(t.id());
        }
    }

    /** Deletes a post's cached files and kept video, and marks it CLEARED so syncs leave it alone. */
    public void clear(CacheTarget t) {
        claim(t);
        try {
            String relDir = t.accountId() + "/" + safe(t.igMediaId());
            deleteTree(inRoot(relDir + ".staging"));
            deleteTree(inRoot(relDir));
            assets.clear(t.id(), clock.instant());
        } finally {
            busy.remove(t.id());
        }
    }

    /** Deletes only the kept original video of a post. Returns false if there was none. */
    public boolean deleteVideo(CacheTarget t) {
        claim(t);
        try {
            Optional<Asset> video = assets.video(t.id());
            if (video.isEmpty()) {
                return false;
            }
            try {
                Files.deleteIfExists(inRoot(video.get().path()));
            } catch (IOException e) {
                throw new IllegalStateException("could not delete the video: " + e.getMessage());
            }
            assets.deleteVideo(t.id());
            return true;
        } finally {
            busy.remove(t.id());
        }
    }

    /** Absolute location of a post's cache folder (it may not exist yet). */
    public Path folder(CacheTarget t) {
        return inRoot(t.accountId() + "/" + safe(t.igMediaId()));
    }

    /** Absolute location of a stored asset's file. */
    public Path location(Asset a) {
        return inRoot(a.path());
    }

    private void claim(CacheTarget t) {
        if (!busy.add(t.id())) {
            throw new IllegalStateException("This post is being cached right now; try again in a moment");
        }
    }

    private void requireEnabled() {
        if (!props.enabled()) {
            throw new IllegalStateException("The media cache is disabled (PAGELENS_MEDIA_CACHE_ENABLED)");
        }
    }

    private void requireRoom() {
        if (assets.totalBytes() >= props.maxBytes()) {
            throw new IllegalStateException("The media cache is full (" + props.maxGb()
                    + " GB, PAGELENS_MEDIA_MAX_GB): delete some cached posts or raise the cap");
        }
    }

    private IllegalStateException recordFailure(CacheTarget t, String message, Instant now) {
        String msg = SecretMasker.mask(message == null ? "unknown error" : message);
        assets.markResult(t.id(), CacheStatus.FAILED, truncate(msg, 1000), now);
        log.warn("Manual media cache failed for {}: {}", t.igMediaId(), msg);
        return new IllegalStateException(msg);
    }

    private void fail(CacheTarget t, String message, List<String> errors, Instant now) {
        String msg = SecretMasker.mask(message);
        assets.markResult(t.id(), CacheStatus.FAILED, truncate(msg, 1000), now);
        errors.add("media " + t.igMediaId() + ": " + msg);
        log.warn("Media cache failed for {}: {}", t.igMediaId(), msg);
    }

    /** Downloads one post into a staging folder, then swaps it in place of the old one. */
    CacheStatus cachePost(AccountRef ref, CacheTarget t, MediaCacheSettings.Values s, boolean ffmpeg, Instant now) {
        MediaLinks links = api.mediaLinks(ref, t.igMediaId());
        String relDir = t.accountId() + "/" + safe(t.igMediaId());
        Path finalDir = inRoot(relDir);
        Path staging = inRoot(relDir + ".staging");
        deleteTree(staging);
        createDirs(staging);
        List<NewAsset> found = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        try {
            boolean carousel = "CAROUSEL_ALBUM".equals(links.mediaType()) && !links.children().isEmpty();
            if (carousel) {
                for (int i = 0; i < links.children().size(); i++) {
                    Path itemDir = staging.resolve("item-" + i);
                    createDirs(itemDir);
                    cacheItem(links.children().get(i), itemDir, relDir + "/item-" + i, i, s, ffmpeg, null, found, missing);
                }
            } else {
                cacheItem(links, staging, relDir, null, s, ffmpeg, finalDir.resolve(VIDEO_FILE), found, missing);
            }
        } catch (RuntimeException e) {
            deleteTree(staging);
            throw e;
        }

        CacheStatus status = found.isEmpty() ? CacheStatus.UNAVAILABLE
                : missing.isEmpty() ? CacheStatus.CACHED : CacheStatus.PARTIAL;
        if (found.isEmpty() && missing.stream().anyMatch(m -> m.startsWith("error:"))) {
            deleteTree(staging);
            throw new IllegalStateException(String.join("; ", missing));
        }
        // A kept original video survives re-caching: carry it over into the new folder.
        Path keptVideo = finalDir.resolve(VIDEO_FILE);
        boolean videoKept = Files.isRegularFile(keptVideo);
        if (videoKept) {
            try {
                Files.move(keptVideo, staging.resolve(VIDEO_FILE), StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                deleteTree(staging);
                throw new IllegalStateException("could not keep the stored video: " + e.getMessage());
            }
        }
        deleteTree(finalDir);
        if (found.isEmpty() && !videoKept) {
            deleteTree(staging);
        } else {
            try {
                Files.move(staging, finalDir, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                deleteTree(staging);
                throw new IllegalStateException("could not store files: " + e.getMessage());
            }
        }
        assets.replaceAll(t.id(), found, now);
        assets.markResult(t.id(), status, missing.isEmpty() ? null : truncate(String.join("; ", missing), 1000), now);
        log.debug("Media cache {} for {}: {} files", status, t.igMediaId(), found.size());
        return status;
    }

    /** One image or video (a post, or one carousel item). Problems are collected in {@code missing}. */
    private void cacheItem(MediaLinks item, Path dir, String relDir, Integer itemIndex, MediaCacheSettings.Values s,
                           boolean ffmpeg, Path keptVideo, List<NewAsset> found, List<String> missing) {
        String where = itemIndex == null ? "" : "item " + itemIndex + ": ";
        boolean video = "VIDEO".equals(item.mediaType());
        if (!video) {
            if (item.mediaUrl() == null) {
                missing.add(where + "no image link from Meta");
                return;
            }
            image(item.mediaUrl(), dir, relDir, "image.jpg", MediaAssetRepository.Kind.IMAGE, itemIndex, found, missing, where);
            return;
        }
        if (item.thumbnailUrl() != null) {
            image(item.thumbnailUrl(), dir, relDir, "cover.jpg", MediaAssetRepository.Kind.COVER, itemIndex, found, missing, where);
        }
        boolean useKept = item.mediaUrl() == null && keptVideo != null && Files.isRegularFile(keptVideo);
        if (item.mediaUrl() == null && !useKept) {
            missing.add(where + "video withheld by Meta (copyrighted audio or flagged); cover only");
            return;
        }
        if (!ffmpeg) {
            missing.add(where + "video frames skipped: ffmpeg not found");
            return;
        }
        if (useKept) {
            // Meta withholds the video, but the owner attached their own copy: take the frames from it.
            try {
                for (FrameExtractor.Frame f : frames.extract(keptVideo, dir, s)) {
                    found.add(asset(MediaAssetRepository.Kind.FRAME, itemIndex, f.index(), f.positionMs(),
                            relDir + "/" + f.path().getFileName(), f.path(), ImageResizer.size(f.path())));
                }
            } catch (FrameExtractor.FfmpegException e) {
                missing.add("error: " + where + "attached video: " + e.getMessage());
            }
            return;
        }
        Path videoFile = dir.resolve("video.tmp");
        try {
            downloader.download(item.mediaUrl(), videoFile);
            for (FrameExtractor.Frame f : frames.extract(videoFile, dir, s)) {
                ImageResizer.Result size = ImageResizer.size(f.path());
                found.add(asset(MediaAssetRepository.Kind.FRAME, itemIndex, f.index(), f.positionMs(),
                        relDir + "/" + f.path().getFileName(), f.path(), size));
            }
        } catch (CdnDownloader.DownloadException | FrameExtractor.FfmpegException e) {
            missing.add("error: " + where + "video: " + e.getMessage());
        } finally {
            try {
                Files.deleteIfExists(videoFile);
            } catch (IOException ignored) {
                // removed with the staging folder
            }
        }
    }

    private void image(String url, Path dir, String relDir, String name, MediaAssetRepository.Kind kind,
                       Integer itemIndex, List<NewAsset> found, List<String> missing, String where) {
        Path raw = dir.resolve(name + ".download");
        Path target = dir.resolve(name);
        try {
            downloader.download(url, raw);
            ImageResizer.Result size = ImageResizer.toJpeg(raw, target, props.maxPx());
            found.add(asset(kind, itemIndex, null, null, relDir + "/" + name, target, size));
        } catch (CdnDownloader.DownloadException e) {
            missing.add("error: " + where + kind.name().toLowerCase() + ": " + e.getMessage());
        } catch (IOException e) {
            missing.add("error: " + where + kind.name().toLowerCase() + ": " + e.getMessage());
        } finally {
            try {
                Files.deleteIfExists(raw);
            } catch (IOException ignored) {
                // removed with the staging folder
            }
        }
    }

    private static NewAsset asset(MediaAssetRepository.Kind kind, Integer item, Integer frame, Long posMs, String rel,
                                  Path file, ImageResizer.Result size) {
        try {
            return new NewAsset(kind, item, frame, posMs, rel, size == null ? null : size.width(),
                    size == null ? null : size.height(), Files.size(file), sha256(file));
        } catch (IOException e) {
            throw new IllegalStateException("could not read stored file: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------------------------------ files

    /** The file of a stored asset, if it is still on disk. */
    public Optional<Path> file(Asset a) {
        Path p = inRoot(a.path());
        return Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
    }

    /** Deletes an account's cached files (purge). Returns true if there was anything to delete. */
    public boolean deleteAccount(long accountId) {
        Path dir = inRoot(String.valueOf(accountId));
        boolean existed = Files.exists(dir);
        deleteTree(dir);
        return existed;
    }

    public Stats stats() {
        return new Stats(root().toString(), assets.totalBytes(), props.maxBytes(), assets.assetCount(),
                assets.statusCounts(), frames.available(), frames.ffmpeg().map(Path::toString).orElse(null),
                props.enabled());
    }

    /** Resolves a relative path under the cache root; refuses anything that escapes it. */
    Path inRoot(String relative) {
        Path root = root();
        Path p = root.resolve(relative).normalize();
        if (!p.startsWith(root) || p.equals(root)) {
            throw new IllegalArgumentException("path outside the media cache: " + relative);
        }
        return p;
    }

    static String safe(String id) {
        String s = id == null ? "" : id.replaceAll("[^A-Za-z0-9_-]", "_");
        if (s.isEmpty()) {
            throw new IllegalArgumentException("empty media id");
        }
        return s;
    }

    private static void createDirs(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new IllegalStateException("could not create " + dir + ": " + e.getMessage());
        }
    }

    static void deleteTree(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            throw new IllegalStateException("could not delete " + dir + ": " + e.getMessage());
        }
    }

    private static String sha256(Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max - 3) + "...";
    }
}
