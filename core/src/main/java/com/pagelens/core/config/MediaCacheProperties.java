package com.pagelens.core.config;

import java.time.Duration;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Local media cache ({@code pagelens.media-cache.*}); see docs/MEDIA_CACHE_PLAN.md. The values marked "owner
 * setting" are defaults: the dashboard can override them ({@link com.pagelens.core.media.MediaCacheSettings}).
 *
 * @param enabled         master switch for the sync step
 * @param dir             cache folder (relative to the working directory, or absolute)
 * @param maxGb           stop downloading once the cache holds this much
 * @param last            owner setting: cache the latest N posts per account (stories are always cached)
 * @param batch           posts cached per sync run
 * @param maxAttempts     a post that failed this often is not retried automatically
 * @param sceneThreshold  owner setting: ffmpeg scene score (0-1) above which a frame counts as a cut
 * @param minGap          owner setting: minimum time between two kept frames
 * @param maxFrames       owner setting: frames kept per video at most (including the first frame)
 * @param fallbackFrames  owner setting: evenly spaced frames for a video without detected cuts
 * @param maxPx           longest side of stored images and frames
 * @param ffmpegDir       folder holding ffmpeg and ffprobe; blank = PATH
 * @param ffmpegTimeout   per ffmpeg/ffprobe process
 * @param downloadTimeout per file download
 * @param maxFileMb       files above this size are refused (videos included)
 * @param allowedHosts    host suffixes downloads may come from (Meta's CDNs)
 */
@ConfigurationProperties(prefix = "pagelens.media-cache")
public record MediaCacheProperties(boolean enabled, String dir, double maxGb, int last, int batch, int maxAttempts,
                                   double sceneThreshold, Duration minGap, int maxFrames, int fallbackFrames,
                                   int maxPx, String ffmpegDir, Duration ffmpegTimeout, Duration downloadTimeout,
                                   int maxFileMb, List<String> allowedHosts) {

    public long maxBytes() {
        return (long) (maxGb * 1024 * 1024 * 1024);
    }
}
