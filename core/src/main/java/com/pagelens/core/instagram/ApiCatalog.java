package com.pagelens.core.instagram;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Component;

import com.pagelens.core.repo.ApiCallLogRepository;
import com.pagelens.core.repo.ApiCallLogRepository.PathStats;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Meta Graph API endpoints PageLens calls, and those Facebook Login offers that it doesn't, from
 * {@code meta-api-catalog.json}. Used endpoints are joined with their api_call_log counts by method and
 * normalized path ({@link ApiCallLogRepository#pathStats}).
 */
@Component
public class ApiCatalog {

    public static final Duration STATS_WINDOW = Duration.ofDays(30);

    public record MetaParam(String name, String in, boolean required, String description) {
    }

    public record MetaEndpoint(String group, String method, String path, String status, String login, String host,
                           String summary, List<MetaParam> params, List<String> permissions, String usedBy, String idea,
                           String notes, String docs, String logPath, boolean inferred) {
    }

    record File(String apiVersion, String docsBase, List<MetaEndpoint> endpoints) {
    }

    /** One endpoint with its calls in the stats window; {@code sharedWith} counts other rows with the same path. */
    public record MetaEndpointStats(MetaEndpoint endpoint, long calls, long errors, Instant lastCalledAt, int sharedWith) {
    }

    public record MetaApiCatalog(String apiVersion, String docsBase, int statsDays, List<MetaEndpointStats> entries) {
    }

    private final File file;
    private final ApiCallLogRepository calls;

    public ApiCatalog(ApiCallLogRepository calls) {
        this.calls = calls;
        this.file = load();
    }

    static File load() {
        // "inferred" is omitted from most entries: a missing primitive must read as false
        JsonMapper mapper = JsonMapper.builder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES).build();
        try (InputStream in = ApiCatalog.class.getResourceAsStream("/meta-api-catalog.json")) {
            if (in == null) {
                throw new IllegalStateException("meta-api-catalog.json is missing from the classpath");
            }
            return mapper.readValue(in, File.class);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public MetaApiCatalog catalog() {
        Map<String, PathStats> stats = calls.pathStats(Instant.now().minus(STATS_WINDOW));
        List<MetaEndpointStats> entries = file.endpoints().stream().map(e -> {
            if (e.logPath() == null) {
                return new MetaEndpointStats(e, 0, 0, null, 0);
            }
            String key = key(e.method(), e.logPath());
            long same = file.endpoints().stream().filter(o -> key.equals(key(o.method(), o.logPath()))).count();
            PathStats s = stats.get(key);
            return s == null ? new MetaEndpointStats(e, 0, 0, null, (int) same - 1)
                    : new MetaEndpointStats(e, s.calls(), s.errors(), s.lastAt(), (int) same - 1);
        }).toList();
        return new MetaApiCatalog(file.apiVersion(), file.docsBase(), (int) STATS_WINDOW.toDays(), entries);
    }

    static String key(String method, String path) {
        return path == null ? null : method + " " + path;
    }
}
