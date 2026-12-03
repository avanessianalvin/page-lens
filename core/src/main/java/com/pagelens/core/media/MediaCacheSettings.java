package com.pagelens.core.media;

import java.time.Duration;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.pagelens.core.config.MediaCacheProperties;
import com.pagelens.core.repo.AppSettingRepository;

/**
 * The owner-adjustable media cache settings: yml defaults ({@link MediaCacheProperties}) overridden by values
 * saved from the dashboard ({@code app_setting}, keys {@code media-cache.*}). Read fresh on every use, so a
 * change applies to the next sync in every process without a restart.
 */
@Component
public class MediaCacheSettings {

    /** Effective values. {@code minGapMs} in milliseconds. */
    public record Values(int last, double sceneThreshold, long minGapMs, int maxFrames, int fallbackFrames) {
    }

    static final String PREFIX = "media-cache.";
    private static final String LAST = PREFIX + "last";
    private static final String THRESHOLD = PREFIX + "scene-threshold";
    private static final String MIN_GAP = PREFIX + "min-gap-ms";
    private static final String MAX_FRAMES = PREFIX + "max-frames";
    private static final String FALLBACK = PREFIX + "fallback-frames";

    private final MediaCacheProperties props;
    private final AppSettingRepository settings;

    public MediaCacheSettings(MediaCacheProperties props, AppSettingRepository settings) {
        this.props = props;
        this.settings = settings;
    }

    public Values defaults() {
        Duration gap = props.minGap() == null ? Duration.ofSeconds(1) : props.minGap();
        return new Values(props.last(), props.sceneThreshold(), gap.toMillis(), props.maxFrames(),
                props.fallbackFrames());
    }

    public Values current() {
        Values d = defaults();
        Map<String, String> s = settings.withPrefix(PREFIX);
        return new Values(
                intOr(s.get(LAST), d.last()),
                doubleOr(s.get(THRESHOLD), d.sceneThreshold()),
                longOr(s.get(MIN_GAP), d.minGapMs()),
                intOr(s.get(MAX_FRAMES), d.maxFrames()),
                intOr(s.get(FALLBACK), d.fallbackFrames()));
    }

    /** Validates and saves new values. A value equal to the default removes the override. */
    public Values update(Values v) {
        validate(v);
        Values d = defaults();
        save(LAST, v.last(), d.last());
        save(THRESHOLD, v.sceneThreshold(), d.sceneThreshold());
        save(MIN_GAP, v.minGapMs(), d.minGapMs());
        save(MAX_FRAMES, v.maxFrames(), d.maxFrames());
        save(FALLBACK, v.fallbackFrames(), d.fallbackFrames());
        return current();
    }

    static void validate(Values v) {
        if (v.last() < 0 || v.last() > 10_000) {
            throw new IllegalArgumentException("last must be between 0 and 10000 posts");
        }
        if (v.sceneThreshold() <= 0 || v.sceneThreshold() >= 1) {
            throw new IllegalArgumentException("sceneThreshold must be between 0 and 1 (exclusive)");
        }
        if (v.minGapMs() < 0 || v.minGapMs() > 60_000) {
            throw new IllegalArgumentException("minGapMs must be between 0 and 60000");
        }
        if (v.maxFrames() < 1 || v.maxFrames() > 50) {
            throw new IllegalArgumentException("maxFrames must be between 1 and 50");
        }
        if (v.fallbackFrames() < 0 || v.fallbackFrames() > 20) {
            throw new IllegalArgumentException("fallbackFrames must be between 0 and 20");
        }
    }

    private void save(String key, Object value, Object dflt) {
        if (value.equals(dflt)) {
            settings.delete(key);
        } else {
            settings.put(key, String.valueOf(value));
        }
    }

    private static int intOr(String s, int d) {
        try {
            return s == null ? d : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return d;
        }
    }

    private static long longOr(String s, long d) {
        try {
            return s == null ? d : Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return d;
        }
    }

    private static double doubleOr(String s, double d) {
        try {
            return s == null ? d : Double.parseDouble(s.trim());
        } catch (NumberFormatException e) {
            return d;
        }
    }
}
