package com.pagelens.core.media;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;

/** Decodes an image, shrinks it so its longest side is at most {@code maxPx}, and writes a JPEG (ImageIO only). */
public final class ImageResizer {

    public record Result(int width, int height) {
    }

    private static final float JPEG_QUALITY = 0.85f;

    private ImageResizer() {
    }

    /** @throws IOException if the source isn't an image ImageIO can read (e.g. WebP) */
    public static Result toJpeg(Path source, Path target, int maxPx) throws IOException {
        BufferedImage in = ImageIO.read(source.toFile());
        if (in == null) {
            throw new IOException("unsupported image format");
        }
        int w = in.getWidth();
        int h = in.getHeight();
        double scale = Math.min(1.0, (double) maxPx / Math.max(w, h));
        int nw = Math.max(1, (int) Math.round(w * scale));
        int nh = Math.max(1, (int) Math.round(h * scale));
        BufferedImage out = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB); // JPEG has no alpha
        Graphics2D g = out.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g.setColor(java.awt.Color.WHITE);
            g.fillRect(0, 0, nw, nh);
            g.drawImage(in, 0, 0, nw, nh, null);
        } finally {
            g.dispose();
        }
        writeJpeg(out, target);
        return new Result(nw, nh);
    }

    /** Width and height of an image file, or null if unreadable. */
    public static Result size(Path file) {
        try {
            BufferedImage img = ImageIO.read(file.toFile());
            return img == null ? null : new Result(img.getWidth(), img.getHeight());
        } catch (IOException e) {
            return null;
        }
    }

    private static void writeJpeg(BufferedImage img, Path target) throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        ImageWriter writer = writers.next();
        try (OutputStream os = Files.newOutputStream(target); ImageOutputStream ios = ImageIO.createImageOutputStream(os)) {
            writer.setOutput(ios);
            ImageWriteParam p = writer.getDefaultWriteParam();
            p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(JPEG_QUALITY);
            writer.write(null, new IIOImage(img, null, null), p);
        } finally {
            writer.dispose();
        }
    }
}
