package com.pagelens.core.media;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.pagelens.core.config.MediaCacheProperties;
import com.pagelens.core.media.FrameExtractor.Frame;
import com.pagelens.testsupport.TestMedia;

/**
 * Frame selection rules (pure), plus real ffmpeg runs. The ffmpeg tests are skipped when ffmpeg isn't installed
 * (set PAGELENS_FFMPEG_DIR, or put it on PATH), like the integration tests without Docker.
 */
class FrameExtractorTest {

    static final MediaCacheSettings.Values DEFAULTS = new MediaCacheSettings.Values(50, 0.3, 1000, 10, 3);

    @TempDir
    Path tmp;

    static MediaCacheProperties props(String ffmpegDir) {
        return new MediaCacheProperties(true, "target/test-media", 5, 50, 20, 3, 0.3, Duration.ofSeconds(1), 10, 3,
                1568, ffmpegDir, Duration.ofSeconds(60), Duration.ofSeconds(30), 200, List.of("127.0.0.1"));
    }

    static FrameExtractor extractor() {
        return new FrameExtractor(props(System.getenv("PAGELENS_FFMPEG_DIR")));
    }

    @Test
    void parsesFfmpegMetadataAndPairsFramesWithFiles() throws Exception {
        String log = """
                [Parsed_metadata_1 @ 0000017d] frame:0    pts:0       pts_time:0
                [Parsed_metadata_1 @ 0000017d] lavfi.scene_score=0.000000
                frame=    1 fps=0.0 q=3.0 size=N/A
                [Parsed_metadata_1 @ 0000017d] frame:1    pts:25600   pts_time:2.04
                [Parsed_metadata_1 @ 0000017d] lavfi.scene_score=0.691853
                """;
        Files.writeString(tmp.resolve("tmp-0001.jpg"), "x");
        Files.writeString(tmp.resolve("tmp-0002.jpg"), "x");

        List<Frame> frames = FrameExtractor.parse(log, tmp);

        assertThat(frames).extracting(Frame::positionMs).containsExactly(0L, 2040L);
        assertThat(frames.get(0).score()).isEqualTo(Double.MAX_VALUE); // the first frame always wins
        assertThat(frames.get(1).score()).isEqualTo(0.691853);
        assertThat(frames.get(1).path().getFileName()).hasToString("tmp-0002.jpg");
    }

    @Test
    void appliesMinimumGapThenKeepsTheStrongestCutsInTimeOrder() {
        List<Frame> candidates = List.of(f(0, Double.MAX_VALUE), f(400, 0.9), f(1500, 0.4), f(3000, 0.8),
                f(5000, 0.35), f(7000, 0.95));

        assertThat(FrameExtractor.choose(candidates, DEFAULTS)).extracting(Frame::positionMs)
                .containsExactly(0L, 1500L, 3000L, 5000L, 7000L); // 400 ms is too close to the first frame

        MediaCacheSettings.Values three = new MediaCacheSettings.Values(50, 0.3, 1000, 3, 3);
        assertThat(FrameExtractor.choose(candidates, three)).extracting(Frame::positionMs)
                .containsExactly(0L, 3000L, 7000L);
    }

    @Test
    void missingFfmpegIsReported() {
        FrameExtractor none = new FrameExtractor(props(tmp.toString())); // a folder without ffmpeg
        assertThat(none.available()).isFalse();
        assertThat(none.ffmpeg()).isEmpty();
    }

    @Test
    void takesFirstFrameAndOneFramePerCut() throws Exception {
        FrameExtractor fx = extractor();
        assumeTrue(fx.available(), "ffmpeg not installed");
        Path video = tmp.resolve("in.mp4");
        Files.write(video, TestMedia.videoWithCuts(fx.ffmpeg().orElseThrow(), tmp.resolve("gen")));
        Path out = Files.createDirectories(tmp.resolve("out"));

        List<Frame> frames = fx.extract(video, out, DEFAULTS);

        assertThat(frames).extracting(Frame::positionMs).containsExactly(0L, 2000L, 4000L);
        assertThat(frames).extracting(f -> f.path().getFileName().toString())
                .containsExactly("frame-0.jpg", "frame-1.jpg", "frame-2.jpg");
        try (var files = Files.list(out)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactlyInAnyOrder(
                    "frame-0.jpg", "frame-1.jpg", "frame-2.jpg"); // temp frames removed
        }
        assertThat(fx.duration(video)).isBetween(5.9, 6.1);
    }

    @Test
    void staticVideoFallsBackToEvenlySpacedFrames() throws Exception {
        FrameExtractor fx = extractor();
        assumeTrue(fx.available(), "ffmpeg not installed");
        Path video = tmp.resolve("static.mp4");
        Files.write(video, TestMedia.staticVideo(fx.ffmpeg().orElseThrow(), tmp.resolve("gen")));
        Path out = Files.createDirectories(tmp.resolve("out"));

        List<Frame> frames = fx.extract(video, out, DEFAULTS);

        assertThat(frames).extracting(Frame::positionMs).containsExactly(0L, 1000L, 2000L, 3000L);
        assertThat(frames).allMatch(f -> Files.exists(f.path()));
    }

    @Test
    void darkMeansNearBlackNotJustASaturatedColour() throws Exception {
        Path black = tmp.resolve("black.jpg");
        Path blue = tmp.resolve("blue.jpg");
        Path grey = tmp.resolve("grey.jpg");
        solid(black, java.awt.Color.BLACK);
        solid(blue, java.awt.Color.BLUE);
        solid(grey, new java.awt.Color(30, 30, 30));

        assertThat(FrameExtractor.dark(black)).isTrue();
        assertThat(FrameExtractor.dark(grey)).isTrue();
        assertThat(FrameExtractor.dark(blue)).isFalse(); // luma ~29, but nothing like a fade to black
        assertThat(FrameExtractor.dark(tmp.resolve("missing.jpg"))).isFalse();
    }

    @Test
    void framesOnADipToBlackMoveForwardToTheNextShot() throws Exception {
        FrameExtractor fx = extractor();
        assumeTrue(fx.available(), "ffmpeg not installed");
        Path video = tmp.resolve("dips.mp4");
        Files.write(video, TestMedia.videoWithDipsToBlack(fx.ffmpeg().orElseThrow(), tmp.resolve("gen")));
        Path out = Files.createDirectories(tmp.resolve("out"));

        List<Frame> frames = fx.extract(video, out, DEFAULTS);

        // Scene detection picks 2.0 s and 4.4 s (black); each moves 0.5 s forward into the next shot.
        assertThat(frames).extracting(Frame::positionMs).containsExactly(0L, 2500L, 4900L);
        assertThat(frames).noneMatch(f -> FrameExtractor.dark(f.path()));
        try (var files = Files.list(out)) {
            assertThat(files.map(p -> p.getFileName().toString())).containsExactlyInAnyOrder(
                    "frame-0.jpg", "frame-1.jpg", "frame-2.jpg");
        }
    }

    /** A plain one-colour JPEG (TestMedia.image adds a white square). */
    private static void solid(Path file, java.awt.Color c) throws Exception {
        var img = new java.awt.image.BufferedImage(64, 64, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var g = img.createGraphics();
        g.setColor(c);
        g.fillRect(0, 0, 64, 64);
        g.dispose();
        javax.imageio.ImageIO.write(img, "jpg", file.toFile());
    }

    private static Frame f(long ms, double score) {
        return new Frame(0, Path.of("x"), ms, score);
    }
}
