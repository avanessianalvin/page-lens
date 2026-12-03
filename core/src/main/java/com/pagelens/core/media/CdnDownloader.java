package com.pagelens.core.media;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import org.springframework.stereotype.Component;

import com.pagelens.core.config.HttpProperties;
import com.pagelens.core.config.MediaCacheProperties;

/**
 * Downloads media files from Meta's CDN. Not a Graph API call: no token is sent and it doesn't count against
 * the rate budget. Only hosts ending in {@code allowed-hosts} are accepted, redirects included, and files are
 * capped at {@code max-file-mb}. CDN links carry signatures in their query string, so log only {@link #describe}.
 */
@Component
public class CdnDownloader {

    /** A download problem. {@code expired} marks HTTP 403/404/410: the link is likely stale. */
    public static class DownloadException extends RuntimeException {
        private final boolean expired;

        DownloadException(String message, boolean expired) {
            super(message);
            this.expired = expired;
        }

        public boolean expired() {
            return expired;
        }
    }

    private static final int MAX_REDIRECTS = 3;

    private final HttpClient http;
    private final MediaCacheProperties props;

    public CdnDownloader(MediaCacheProperties props, HttpProperties httpProps) {
        this.props = props;
        this.http = HttpClient.newBuilder()
                .connectTimeout(httpProps.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER) // followed by hand, so each hop is host-checked
                .build();
    }

    /** Downloads {@code url} to {@code target}; returns the byte count. */
    public long download(String url, Path target) {
        URI uri = check(url);
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            HttpRequest req = HttpRequest.newBuilder(uri).timeout(props.downloadTimeout()).GET()
                    .header("User-Agent", "PageLens").build();
            HttpResponse<InputStream> resp;
            try {
                resp = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            } catch (IOException e) {
                throw new DownloadException("download failed for " + describe(uri) + ": " + e.getMessage(), false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new DownloadException("download interrupted", false);
            }
            int status = resp.statusCode();
            if (status >= 300 && status < 400) {
                closeQuietly(resp.body());
                String location = resp.headers().firstValue("Location").orElse(null);
                if (location == null) {
                    throw new DownloadException("redirect without Location from " + describe(uri), false);
                }
                uri = check(uri.resolve(location).toString());
                continue;
            }
            if (status != 200) {
                closeQuietly(resp.body());
                throw new DownloadException("HTTP " + status + " for " + describe(uri),
                        status == 403 || status == 404 || status == 410);
            }
            long max = props.maxFileMb() * 1024L * 1024L;
            long declared = resp.headers().firstValueAsLong("Content-Length").orElse(-1);
            if (declared > max) {
                closeQuietly(resp.body());
                throw new DownloadException("file too large (" + declared + " bytes > " + props.maxFileMb() + " MB)", false);
            }
            return copy(resp.body(), target, max, uri);
        }
        throw new DownloadException("too many redirects for " + describe(uri), false);
    }

    private static long copy(InputStream in, Path target, long max, URI uri) {
        long total = 0;
        try (in; OutputStream out = Files.newOutputStream(target)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > max) {
                    throw new DownloadException("file too large (over " + max + " bytes)", false);
                }
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            throw new DownloadException("download failed for " + describe(uri) + ": " + e.getMessage(), false);
        }
        if (total == 0) {
            throw new DownloadException("empty file from " + describe(uri), false);
        }
        return total;
    }

    /** Accepts http(s) URLs whose host ends with an allowed suffix (dot-boundary). */
    URI check(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new DownloadException("not a valid URL", false);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) {
            throw new DownloadException("unsupported URL scheme " + scheme, false);
        }
        if (!allowed(host, props.allowedHosts())) {
            throw new DownloadException("host " + host + " is not an allowed media host", false);
        }
        return uri;
    }

    static boolean allowed(String host, List<String> suffixes) {
        if (host.isEmpty() || suffixes == null) {
            return false;
        }
        for (String s : suffixes) {
            String suffix = s.trim().toLowerCase(Locale.ROOT);
            if (!suffix.isEmpty() && (host.equals(suffix) || host.endsWith("." + suffix))) {
                return true;
            }
        }
        return false;
    }

    /** Host and path only: the query string holds the CDN signature. */
    static String describe(URI uri) {
        return uri.getScheme() + "://" + uri.getHost() + (uri.getPath() == null ? "" : uri.getPath());
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }
}
