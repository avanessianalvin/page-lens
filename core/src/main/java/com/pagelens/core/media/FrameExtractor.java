package com.pagelens.core.media;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.pagelens.core.config.MediaCacheProperties;

/**
 * Takes still frames from a video with ffmpeg: the first frame, plus one per scene change (ffmpeg's
 * {@code scene} score above the threshold), at least {@code minGap} apart, at most {@code maxFrames}; a video
 * without cuts gets evenly spaced frames instead. ffmpeg runs as an external program with an argument list (no
 * shell) and a timeout.
 */
@Component
public class FrameExtractor {

    /** A kept frame, written as {@code frame-<index>.jpg}. */
    public record Frame(int index, Path path, long positionMs, double score) {
    }

    /** ffmpeg failed or isn't installed. */
    public static class FfmpegException extends RuntimeException {
        FfmpegException(String message) {
            super(message);
        }
    }

    private static final Pattern PTS = Pattern.compile("Parsed_metadata.*\\bpts_time:(-?[0-9.]+)");
    private static final Pattern SCORE = Pattern.compile("Parsed_metadata.*lavfi\\.scene_score=([0-9.]+)");
    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private final MediaCacheProperties props;

    public FrameExtractor(MediaCacheProperties props) {
        this.props = props;
    }

    /** The ffmpeg executable, if found ({@code ffmpeg-dir}, else PATH). */
    public Optional<Path> ffmpeg() {
        return locate("ffmpeg");
    }

    Optional<Path> ffprobe() {
        return locate("ffprobe");
    }

    public boolean available() {
        return ffmpeg().isPresent() && ffprobe().isPresent();
    }

    /** Frames of {@code video}, written into {@code outDir} (which must exist), in time order. */
    public List<Frame> extract(Path video, Path outDir, MediaCacheSettings.Values s) {
        Path ffmpeg = ffmpeg().orElseThrow(() -> new FfmpegException("ffmpeg not found"));
        String scale = "scale='min(" + props.maxPx() + "\\,iw)':'min(" + props.maxPx()
                + "\\,ih)':force_original_aspect_ratio=decrease";
        String select = String.format(Locale.ROOT, "select='eq(n\\,0)+gt(scene\\,%.4f)',metadata=mode=print,%s",
                s.sceneThreshold(), scale);
        String log = run(List.of(ffmpeg.toString(), "-hide_banner", "-nostdin", "-y", "-i", video.toString(), "-an",
                "-vf", select, "-fps_mode", "vfr", "-q:v", "3", outDir.resolve("tmp-%04d.jpg").toString()));

        List<Frame> candidates = parse(log, outDir);
        List<Frame> kept = choose(candidates, s);
        if (kept.size() <= 1 && s.fallbackFrames() > 0) {
            kept = new ArrayList<>(kept);
            kept.addAll(evenlySpaced(video, outDir, s, scale, kept.size()));
        }
        kept = brighten(video, outDir, kept, scale);
        // Rename the kept frames to their final names, drop the rest.
        List<Frame> out = new ArrayList<>();
        for (int i = 0; i < kept.size(); i++) {
            Frame f = kept.get(i);
            Path target = outDir.resolve("frame-" + i + ".jpg");
            move(f.path(), target);
            out.add(new Frame(i, target, f.positionMs(), f.score()));
        }
        deleteTemp(outDir);
        return out;
    }

    /** Pairs the n-th printed frame with the n-th output file. */
    static List<Frame> parse(String log, Path outDir) {
        List<Frame> out = new ArrayList<>();
        Double pts = null;
        for (String line : log.split("\\R")) {
            Matcher p = PTS.matcher(line);
            if (p.find()) {
                pts = Double.parseDouble(p.group(1));
                continue;
            }
            Matcher sc = SCORE.matcher(line);
            if (sc.find() && pts != null) {
                int n = out.size();
                Path file = outDir.resolve(String.format(Locale.ROOT, "tmp-%04d.jpg", n + 1));
                double score = n == 0 ? Double.MAX_VALUE : Double.parseDouble(sc.group(1)); // the first frame always wins
                out.add(new Frame(n, file, Math.round(pts * 1000), score));
                pts = null;
            }
        }
        return out.stream().filter(f -> Files.exists(f.path())).toList();
    }

    /** Minimum gap (greedy, in time order), then the strongest cuts up to maxFrames; result in time order. */
    static List<Frame> choose(List<Frame> candidates, MediaCacheSettings.Values s) {
        List<Frame> spaced = new ArrayList<>();
        for (Frame f : candidates) {
            if (spaced.isEmpty() || f.positionMs() - spaced.get(spaced.size() - 1).positionMs() >= s.minGapMs()) {
                spaced.add(f);
            }
        }
        if (spaced.size() <= s.maxFrames()) {
            return spaced;
        }
        return spaced.stream().sorted(Comparator.comparingDouble(Frame::score).reversed())
                .limit(s.maxFrames())
                .sorted(Comparator.comparingLong(Frame::positionMs))
                .toList();
    }

    /**
     * Average brightness (0–255, per pixel the brightest of R, G, B) below which a frame counts as dark: a fade or dip
     * to black between clips. The brightest channel, not luma, so a saturated blue or red scene isn't "dark".
     */
    static final double DARK_BRIGHTNESS = 40;
    /** How far after a dark frame to look for a usable one, in order (seconds). */
    static final double[] FORWARD_STEPS = {0.5, 1, 1.5, 2, 3};

    /**
     * Replaces dark frames: scene detection fires on fades to black, so the frame it keeps there is black. For each
     * dark frame, takes one a little later (not past the next kept frame or the end) and keeps the first that isn't
     * dark; drops the frame if all are. Measured live 2026-12-04: dips to black last 0.25–0.5 s (ffmpeg YAVG 16–22
     * against ~110), so +0.5 s is usually enough. If every frame is dark the first one stays, so a video keeps a frame.
     */
    private List<Frame> brighten(Path video, Path outDir, List<Frame> kept, String scale) {
        List<Frame> out = new ArrayList<>();
        Long endMs = null;
        for (int i = 0; i < kept.size(); i++) {
            Frame f = kept.get(i);
            if (!dark(f.path())) {
                out.add(f);
                continue;
            }
            long limit;
            if (i + 1 < kept.size()) {
                limit = kept.get(i + 1).positionMs() - 500;
            } else {
                if (endMs == null) {
                    endMs = Math.round(duration(video) * 1000);
                }
                limit = endMs > 0 ? endMs - 100 : Long.MAX_VALUE;
            }
            for (double step : FORWARD_STEPS) {
                long t = f.positionMs() + Math.round(step * 1000);
                if (t >= limit) {
                    break;
                }
                Path file = outDir.resolve(String.format(Locale.ROOT, "fwd-%02d-%02d.jpg", i, Math.round(step * 10)));
                grab(video, t, scale, file);
                if (Files.exists(file) && !dark(file)) {
                    out.add(new Frame(f.index(), file, t, f.score()));
                    break;
                }
            }
        }
        if (out.isEmpty() && !kept.isEmpty()) {
            out.add(kept.getFirst());
        }
        return out;
    }

    /** True if the image's average brightness is below {@link #DARK_BRIGHTNESS} (every 4th pixel); unreadable = not dark. */
    static boolean dark(Path jpg) {
        return meanBrightness(jpg) < DARK_BRIGHTNESS;
    }

    static double meanBrightness(Path jpg) {
        try {
            java.awt.image.BufferedImage img = javax.imageio.ImageIO.read(jpg.toFile());
            if (img == null) {
                return 255;
            }
            double sum = 0;
            long n = 0;
            for (int y = 0; y < img.getHeight(); y += 4) {
                for (int x = 0; x < img.getWidth(); x += 4) {
                    int rgb = img.getRGB(x, y);
                    sum += Math.max((rgb >> 16) & 0xff, Math.max((rgb >> 8) & 0xff, rgb & 0xff));
                    n++;
                }
            }
            return n == 0 ? 255 : sum / n;
        } catch (IOException e) {
            return 255;
        }
    }

    /** One frame at {@code ms} into {@code file}. */
    private void grab(Path video, long ms, String scale, Path file) {
        Path ffmpeg = ffmpeg().orElseThrow(() -> new FfmpegException("ffmpeg not found"));
        run(List.of(ffmpeg.toString(), "-hide_banner", "-nostdin", "-y", "-ss",
                String.format(Locale.ROOT, "%.3f", ms / 1000.0), "-i", video.toString(), "-an", "-frames:v", "1",
                "-vf", scale, "-q:v", "3", file.toString()));
    }

    private List<Frame> evenlySpaced(Path video, Path outDir, MediaCacheSettings.Values s, String scale, int have) {
        double seconds = duration(video);
        int count = Math.min(s.fallbackFrames(), s.maxFrames() - have);
        List<Frame> out = new ArrayList<>();
        if (seconds <= 0 || count <= 0) {
            return out;
        }
        for (int k = 1; k <= count; k++) {
            double t = seconds * k / (count + 1);
            Path file = outDir.resolve(String.format(Locale.ROOT, "even-%02d.jpg", k));
            grab(video, Math.round(t * 1000), scale, file);
            if (Files.exists(file)) {
                out.add(new Frame(-1, file, Math.round(t * 1000), 0));
            }
        }
        return out;
    }

    /** Video length in seconds (ffprobe), or 0 if unknown. */
    double duration(Path video) {
        Path ffprobe = ffprobe().orElseThrow(() -> new FfmpegException("ffprobe not found"));
        String out = run(List.of(ffprobe.toString(), "-v", "error", "-show_entries", "format=duration",
                "-of", "csv=p=0", video.toString())).trim();
        try {
            return Double.parseDouble(out.lines().findFirst().orElse("0").trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Runs a process; returns its combined output. Output goes to a temp file, so a chatty ffmpeg can't block. */
    private String run(List<String> command) {
        Path log = null;
        try {
            log = Files.createTempFile("pagelens-ffmpeg", ".log");
            Process p = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
            Duration timeout = props.ffmpegTimeout() == null ? Duration.ofMinutes(2) : props.ffmpegTimeout();
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                throw new FfmpegException(Path.of(command.get(0)).getFileName() + " timed out after " + timeout.toSeconds() + " s");
            }
            String output = Files.readString(log, StandardCharsets.UTF_8);
            if (p.exitValue() != 0) {
                throw new FfmpegException(Path.of(command.get(0)).getFileName() + " exited with " + p.exitValue() + ": "
                        + lastLine(output));
            }
            return output;
        } catch (IOException e) {
            throw new FfmpegException("could not run " + command.get(0) + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FfmpegException("interrupted");
        } finally {
            if (log != null) {
                try {
                    Files.deleteIfExists(log);
                } catch (IOException ignored) {
                    // temp file; the OS cleans up
                }
            }
        }
    }

    private Optional<Path> locate(String name) {
        String exe = WINDOWS ? name + ".exe" : name;
        String dir = props.ffmpegDir();
        if (dir != null && !dir.isBlank()) {
            Path p = Path.of(dir.trim()).resolve(exe);
            return Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
        }
        String path = System.getenv("PATH");
        if (path == null) {
            return Optional.empty();
        }
        for (String d : path.split(java.io.File.pathSeparator)) {
            if (d.isBlank()) {
                continue;
            }
            try {
                Path p = Path.of(d.trim()).resolve(exe);
                if (Files.isRegularFile(p)) {
                    return Optional.of(p);
                }
            } catch (java.nio.file.InvalidPathException ignored) {
                // odd PATH entry
            }
        }
        return Optional.empty();
    }

    private static void move(Path from, Path to) {
        try {
            Files.move(from, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new FfmpegException("could not store frame: " + e.getMessage());
        }
    }

    private static void deleteTemp(Path dir) {
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith("tmp-") || n.startsWith("even-") || n.startsWith("fwd-");
            }).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // left for the next re-cache
                }
            });
        } catch (IOException ignored) {
            // nothing to clean
        }
    }

    private static String lastLine(String s) {
        String[] lines = s.strip().split("\\R");
        return lines.length == 0 ? "" : lines[lines.length - 1];
    }
}
