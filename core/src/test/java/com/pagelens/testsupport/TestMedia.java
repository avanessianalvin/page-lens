package com.pagelens.testsupport;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;

/** Generated media for media-cache tests: images via ImageIO, videos via a real ffmpeg (when installed). */
public final class TestMedia {

    private TestMedia() {
    }

    /** A solid-colour image with a white square, so resizing has something to keep. */
    public static byte[] image(int width, int height, Color color, String format) {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        g.setColor(color);
        g.fillRect(0, 0, width, height);
        g.setColor(Color.WHITE);
        g.fillRect(width / 4, height / 4, width / 2, height / 2);
        g.dispose();
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            ImageIO.write(img, format, out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A 6 s MP4 with hard cuts at 2 s and 4 s (red, test pattern, blue). */
    public static byte[] videoWithCuts(Path ffmpeg, Path dir) {
        return video(ffmpeg, dir, "cuts.mp4", List.of(
                "-f", "lavfi", "-i", "color=c=red:s=360x640:d=2,format=yuv420p",
                "-f", "lavfi", "-i", "testsrc=s=360x640:d=2",
                "-f", "lavfi", "-i", "color=c=blue:s=360x640:d=2",
                "-filter_complex", "[0][1][2]concat=n=3:v=1:a=0,format=yuv420p"));
    }

    /**
     * A 6.7 s MP4 whose clips dip to black between them, like a crossfade edit: red 2 s, black 0.4 s, test pattern
     * 2 s, black 0.3 s, blue 2 s. Scene detection fires at 2.0 s and 4.4 s, where the screen is black.
     */
    public static byte[] videoWithDipsToBlack(Path ffmpeg, Path dir) {
        return video(ffmpeg, dir, "dips.mp4", List.of(
                "-f", "lavfi", "-i", "color=c=red:s=360x640:d=2,format=yuv420p",
                "-f", "lavfi", "-i", "color=c=black:s=360x640:d=0.4,format=yuv420p",
                "-f", "lavfi", "-i", "testsrc=s=360x640:d=2",
                "-f", "lavfi", "-i", "color=c=black:s=360x640:d=0.3,format=yuv420p",
                "-f", "lavfi", "-i", "color=c=blue:s=360x640:d=2,format=yuv420p",
                "-filter_complex", "[0][1][2][3][4]concat=n=5:v=1:a=0,format=yuv420p"));
    }

    /** A 4 s MP4 of one static shot (no cuts). */
    public static byte[] staticVideo(Path ffmpeg, Path dir) {
        return video(ffmpeg, dir, "static.mp4", List.of("-f", "lavfi", "-i", "color=c=green:s=360x640:d=4,format=yuv420p"));
    }

    private static byte[] video(Path ffmpeg, Path dir, String name, List<String> inputs) {
        try {
            Files.createDirectories(dir);
            Path out = dir.resolve(name);
            List<String> cmd = new java.util.ArrayList<>(List.of(ffmpeg.toString(), "-hide_banner", "-loglevel", "error",
                    "-nostdin", "-y"));
            cmd.addAll(inputs);
            cmd.addAll(List.of("-r", "25", "-c:v", "libx264", out.toString()));
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(dir.resolve(name + ".log").toFile()).start();
            if (!p.waitFor(60, TimeUnit.SECONDS) || p.exitValue() != 0) {
                throw new IllegalStateException("ffmpeg could not make the test video: " + Files.readString(dir.resolve(name + ".log")));
            }
            return Files.readAllBytes(out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
