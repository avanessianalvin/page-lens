package com.pagelens.web.api;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.pagelens.core.instagram.GraphApiException;
import com.pagelens.core.instagram.SecretMasker;
import com.pagelens.core.logging.CorrelationId;
import com.pagelens.core.media.MediaCacheActions;
import com.pagelens.core.repo.AuditLogRepository.Actor;

import jakarta.annotation.PreDestroy;

/**
 * Bulk "cache selected posts" from the Posts page: caches the queued posts one at a time on a background thread,
 * so the Graph calls and CDN downloads stay sequential. In memory only: a restart forgets the queue (nothing is
 * half-done, each post is cached atomically). A token or rate-limit error stops the whole queue.
 */
@Component
public class MediaCacheQueue {

    /** Progress of the current (or last) batch. */
    public record QueueStatus(boolean running, int queued, int done, int failed, Long currentPostId, List<String> errors) {
    }

    private static final Logger log = LoggerFactory.getLogger(MediaCacheQueue.class);
    private static final int MAX_ERRORS = 10;

    private final MediaCacheActions actions;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "media-cache-queue");
        t.setDaemon(true);
        return t;
    });
    private final LinkedHashSet<Long> queue = new LinkedHashSet<>();
    private final List<String> errors = new ArrayList<>();
    private boolean running;
    private Long current;
    private int done;
    private int failed;

    public MediaCacheQueue(MediaCacheActions actions) {
        this.actions = actions;
    }

    /** Adds posts to the queue (duplicates ignored) and starts the worker if it is idle. */
    public synchronized QueueStatus enqueue(List<Long> postIds) {
        if (postIds == null || postIds.isEmpty()) {
            throw new IllegalArgumentException("postIds is empty");
        }
        if (postIds.size() > 500) {
            throw new IllegalArgumentException("at most 500 posts per request");
        }
        postIds.forEach(actions::target); // unknown ids fail fast
        if (!running) {
            done = 0;
            failed = 0;
            errors.clear();
        }
        postIds.stream().filter(id -> !id.equals(current)).forEach(queue::add);
        if (!running && !queue.isEmpty()) {
            running = true;
            worker.submit(this::drain);
        }
        return status();
    }

    /** Drops the posts still waiting; the one in progress finishes. */
    public synchronized QueueStatus stop() {
        queue.clear();
        return status();
    }

    public synchronized QueueStatus status() {
        return new QueueStatus(running, queue.size(), done, failed, current, List.copyOf(errors));
    }

    private void drain() {
        try (var ignored = CorrelationId.open("media-queue")) {
            while (true) {
                Long id;
                synchronized (this) {
                    if (queue.isEmpty()) {
                        running = false;
                        current = null;
                        return;
                    }
                    id = queue.removeFirst();
                    current = id;
                }
                try {
                    actions.cache(id, Actor.UI);
                    synchronized (this) {
                        done++;
                    }
                } catch (GraphApiException e) {
                    boolean stop = e.kind() == GraphApiException.Kind.TOKEN_INVALID
                            || e.kind() == GraphApiException.Kind.RATE_LIMITED;
                    record(id, e.getMessage() + (stop ? " (queue stopped)" : ""));
                    if (stop) {
                        synchronized (this) {
                            queue.clear();
                        }
                    }
                } catch (RuntimeException e) {
                    record(id, e.getMessage());
                }
            }
        } catch (RuntimeException e) {
            log.error("Media cache queue stopped: {}", SecretMasker.mask(String.valueOf(e.getMessage())));
            synchronized (this) {
                running = false;
                current = null;
                queue.clear();
            }
        }
    }

    private synchronized void record(long postId, String message) {
        failed++;
        String msg = "post " + postId + ": " + SecretMasker.mask(String.valueOf(message));
        errors.add(msg);
        if (errors.size() > MAX_ERRORS) {
            errors.removeFirst();
        }
        log.warn("Queued media cache failed for {}", msg);
    }

    @PreDestroy
    void shutdown() {
        worker.shutdownNow();
    }
}
