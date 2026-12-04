package com.pagelens.core.sync;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.TaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.pagelens.core.auth.TokenService;
import com.pagelens.core.config.MetricCatalog;
import com.pagelens.core.config.SyncProperties;
import com.pagelens.core.instagram.GraphApiException;
import com.pagelens.core.instagram.GraphJson;
import com.pagelens.core.instagram.GraphApiException.Kind;
import com.pagelens.core.instagram.IgModels.AccountRef;
import com.pagelens.core.instagram.IgModels.IgComment;
import com.pagelens.core.instagram.IgModels.IgMedia;
import com.pagelens.core.instagram.IgModels.IgProfile;
import com.pagelens.core.instagram.IgModels.Insights;
import com.pagelens.core.instagram.InstagramApi;
import com.pagelens.core.instagram.LoginType;
import com.pagelens.core.logging.CorrelationId;
import com.pagelens.core.media.MediaCacheService;
import com.pagelens.core.repo.AccountRepository;
import com.pagelens.core.repo.AccountRepository.Account;
import com.pagelens.core.repo.AudienceRepository;
import com.pagelens.core.repo.CommentRepository;
import com.pagelens.core.repo.DailyMetricRepository;
import com.pagelens.core.repo.InsightRepository;
import com.pagelens.core.repo.InsightRepository.Snapshot;
import com.pagelens.core.repo.MediaRepository;
import com.pagelens.core.repo.MediaRepository.SyncCandidate;
import com.pagelens.core.repo.SyncRunRepository;
import com.pagelens.core.repo.SyncRunRepository.Status;
import com.pagelens.core.windsor.WindsorSync;

import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The sync engine (plan section 7). Every step is idempotent (upserts on Instagram ids), so reruns never
 * duplicate data. Steps fail independently: one bad post doesn't stop the run. An invalid token or a rate limit
 * aborts the run, because continuing would only burn budget.
 */
@Service
public class SyncService {

    /**
     * FULL: the regular sync. BACKFILL: everything, all pages. STORIES: live stories only. INSIGHTS: insights of
     * every post (up to 500, least recently refreshed first), nothing else; for when Meta adds a metric.
     * COMMENTS: comment threads of every post that has comments (up to 500, least recently fetched first); regular
     * syncs only fetch comments for posts from the last {@code comment-days}.
     */
    public enum JobType { FULL, BACKFILL, STORIES, INSIGHTS, COMMENTS }

    /** Result of refreshing one post: items stored (details, snapshot, comments) and step errors. */
    public record PostRefresh(long postId, int items, List<String> errors) {
    }

    public enum Trigger { UI, MCP, SCHEDULER }

    /** Thrown when a run for the account is already in progress (in this or another PageLens process). */
    public static class AlreadyRunningException extends RuntimeException {
        public AlreadyRunningException(String message) {
            super(message);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(SyncService.class);
    private static final Duration STALE_RUN = Duration.ofHours(2);
    private static final int BACKFILL_INSIGHTS_LIMIT = 500;
    private static final int COMMENT_THREADS_PER_POST = 1000;

    /** Metric name → snapshot column. Everything else lands in extra_metrics. */
    private static final Set<String> MAPPED_MEDIA_METRICS = Set.of("reach", "views", "likes", "comments", "shares",
            "saved", "follows", "total_interactions", "profile_visits", "ig_reels_avg_watch_time", "reposts");

    private final AccountRepository accounts;
    private final MediaRepository media;
    private final InsightRepository insights;
    private final CommentRepository comments;
    private final DailyMetricRepository daily;
    private final AudienceRepository audience;
    private final SyncRunRepository runs;
    private final TokenService tokens;
    private final InstagramApi api;
    private final MetricCatalog catalog;
    private final SyncProperties props;
    private final JsonMapper json;
    private final TransactionTemplate tx;
    private final TaskExecutor executor;
    private final Clock clock;
    private final WindsorSync windsor;
    private final MediaCacheService mediaCache;

    /** Accounts whose /stories edge was refused (e.g. Instagram Login); not retried until restart. */
    private final Set<Long> storiesUnsupported = ConcurrentHashMap.newKeySet();

    public SyncService(AccountRepository accounts, MediaRepository media, InsightRepository insights,
                       CommentRepository comments, DailyMetricRepository daily, AudienceRepository audience,
                       SyncRunRepository runs, TokenService tokens, InstagramApi api, MetricCatalog catalog,
                       SyncProperties props, GraphJson json, TransactionTemplate tx,
                       @Qualifier("applicationTaskExecutor") TaskExecutor executor, Clock clock,
                       WindsorSync windsor, MediaCacheService mediaCache) {
        this.accounts = accounts;
        this.media = media;
        this.insights = insights;
        this.comments = comments;
        this.daily = daily;
        this.audience = audience;
        this.runs = runs;
        this.tokens = tokens;
        this.api = api;
        this.catalog = catalog;
        this.props = props;
        this.json = json.mapper();
        this.tx = tx;
        this.executor = executor;
        this.clock = clock;
        this.windsor = windsor;
        this.mediaCache = mediaCache;
    }

    /** Starts a run in the background (UI "Sync now", MCP sync_now). Returns the sync_run id immediately. */
    public long startAsync(long accountId, JobType job, Trigger trigger) {
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account " + accountId));
        String cid = "sync-" + java.util.UUID.randomUUID();
        long runId = claim(account, job, trigger, cid);
        executor.execute(() -> {
            try (var ignored = CorrelationId.use(cid)) {
                execute(runId, account, job);
            }
        });
        return runId;
    }

    /** Runs synchronously (scheduler, tests). Returns the finished run's status. */
    public Status run(long accountId, JobType job, Trigger trigger) {
        Account account = accounts.findById(accountId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown account " + accountId));
        try (var ignored = CorrelationId.open("sync")) {
            long runId = claim(account, job, trigger, CorrelationId.current());
            return execute(runId, account, job);
        }
    }

    /**
     * Asks the account's running sync to stop after the step it is on (one post, one day, one media download).
     * Works whichever process runs it. Returns the run id, or empty if nothing is running. Windsor syncs can't be
     * stopped part-way (they are a few calls); they finish normally.
     */
    public Optional<Long> requestStop(long accountId, Trigger by) {
        Optional<Long> runId = runs.requestStop(accountId, clock.instant().minus(STALE_RUN),
                by.name().toLowerCase(java.util.Locale.ROOT));
        runId.ifPresent(id -> log.info("Stop requested for sync run {} ({})", id, by));
        return runId;
    }

    /** Cleans up runs left RUNNING by a process that died. */
    public int failStaleRuns() {
        return runs.failStale(clock.instant().minus(STALE_RUN));
    }

    private long claim(Account account, JobType job, Trigger trigger, String cid) {
        return tx.execute(status -> {
            accounts.lockForUpdate(account.id()); // serialises claims across processes
            if (runs.isRunning(account.id(), clock.instant().minus(STALE_RUN))) {
                throw new AlreadyRunningException("A sync for @" + account.username() + " is already running");
            }
            return runs.start(account.id(), job.name(), trigger.name().toLowerCase(), cid);
        });
    }

    // ------------------------------------------------------------------------------------------ execution

    private final class Run {
        final long runId;
        final Account account;
        final AccountRef ref;
        int items;
        final List<String> errors = new ArrayList<>();
        boolean aborted;
        /** Who asked this run to stop (ui, mcp); null while it runs on. */
        String stoppedBy;

        Run(long runId, Account account, AccountRef ref) {
            this.runId = runId;
            this.account = account;
            this.ref = ref;
        }

        /** Runs one step; classifies failures. Returns false if the run must stop. */
        boolean step(String name, Runnable body) {
            if (aborted || stopRequested()) {
                return false;
            }
            try {
                body.run();
                return true;
            } catch (StopRequested e) {
                return false;
            } catch (GraphApiException e) {
                if (e.kind() == Kind.TOKEN_INVALID) {
                    tokens.markInvalid(account.id(), e.getMessage());
                    abort(name, "token invalid: " + e.getMessage());
                } else if (e.kind() == Kind.RATE_LIMITED) {
                    abort(name, "rate limited: " + e.getMessage());
                } else {
                    errors.add(name + ": " + e.getMessage());
                    log.warn("Sync step {} failed for @{}: {}", name, account.username(), e.getMessage());
                }
            } catch (RuntimeException e) {
                errors.add(name + ": " + e.getClass().getSimpleName() + ": " + e.getMessage());
                log.error("Sync step {} failed for @{}", name, account.username(), e);
            }
            return !aborted && stoppedBy == null;
        }

        /**
         * True once someone asked this run to stop (checked in the database, so a stop from the other process
         * counts). Per-post refreshes (runId -1) can't be stopped. A failed check means "keep going".
         */
        boolean stopRequested() {
            if (stoppedBy != null) {
                return true;
            }
            if (runId < 0) {
                return false;
            }
            try {
                runs.stopRequestedBy(runId).ifPresent(by -> {
                    stoppedBy = by;
                    log.info("Sync for @{} stopping on request ({})", account.username(), by);
                });
            } catch (RuntimeException e) {
                log.debug("Could not check for a stop request: {}", e.getMessage());
            }
            return stoppedBy != null;
        }

        /** Live progress for the dashboard; never fails the sync. */
        void progress(String phase, Integer done, Integer total) {
            try {
                runs.progress(runId, phase, done, total);
            } catch (RuntimeException e) {
                log.debug("Could not record sync progress: {}", e.getMessage());
            }
        }

        void abort(String step, String reason) {
            aborted = true;
            errors.add(step + ": " + reason);
            log.warn("Sync for @{} aborted in {}: {}", account.username(), step, reason);
        }
    }

    private Status execute(long runId, Account account, JobType job) {
        Instant started = clock.instant();
        log.info("Sync {} started for @{} (run {})", job, account.username(), runId);
        if (account.loginType() == LoginType.IMPORT) {
            runs.finish(runId, Status.SKIPPED, 0,
                    "Imported account: it is updated by uploading a new Meta Business Suite export, not by syncing.");
            return Status.SKIPPED;
        }
        if (account.loginType() == LoginType.WINDSOR) {
            return executeWindsor(runId, account, job, started);
        }
        AccountRef ref;
        try {
            ref = tokens.ref(account);
        } catch (RuntimeException e) {
            runs.finish(runId, Status.FAILED, 0, e.getMessage());
            log.warn("Sync {} for @{} not started: {}", job, account.username(), e.getMessage());
            return Status.FAILED;
        }
        Run run = new Run(runId, account, ref);
        try {
            switch (job) {
                case FULL -> full(run, false);
                case BACKFILL -> full(run, true);
                case STORIES -> stories(run);
                case INSIGHTS -> allInsights(run);
                case COMMENTS -> allComments(run);
            }
        } catch (RuntimeException e) {
            run.errors.add("unexpected: " + e);
            run.aborted = true;
            log.error("Sync {} for @{} crashed", job, account.username(), e);
        }
        Status status = run.aborted ? Status.FAILED
                : run.stoppedBy != null ? Status.STOPPED
                : run.errors.isEmpty() ? Status.SUCCEEDED : Status.PARTIAL;
        if (status == Status.STOPPED) {
            run.errors.addFirst(stopMessage(runId, run.stoppedBy));
        }
        if (job == JobType.STORIES && storiesUnsupported.contains(account.id()) && run.errors.isEmpty()) {
            status = Status.SKIPPED;
        }
        String error = run.errors.isEmpty() ? null : truncate(String.join("\n", run.errors), 4000);
        runs.finish(runId, status, run.items, error);
        if (job != JobType.STORIES && status != Status.FAILED && status != Status.STOPPED) {
            accounts.touchSynced(account.id(), clock.instant());
        }
        log.info("Sync {} for @{} finished: {} ({} items, {} ms)", job, account.username(), status, run.items,
                Duration.between(started, clock.instant()).toMillis());
        return status;
    }

    /** "Stopped from the dashboard during comments at 120/272." */
    private String stopMessage(long runId, String by) {
        String who = "mcp".equals(by) ? "by Claude (MCP)" : "from the dashboard";
        String where = runs.find(runId).filter(r -> r.progressPhase() != null)
                .map(r -> " during " + r.progressPhase() + (r.progressTotal() == null ? ""
                        : " at " + r.progressDone() + "/" + r.progressTotal()))
                .orElse("");
        return "Stopped " + who + where + "; everything fetched until then is kept.";
    }

    /** Thrown from a progress callback inside a step when a stop was requested; ends that step quietly. */
    private static final class StopRequested extends RuntimeException {
        StopRequested() {
            super("stop requested", null, false, false);
        }
    }

    private Status executeWindsor(long runId, Account account, JobType job, Instant started) {
        WindsorSync.Outcome o;
        try {
            o = job == JobType.STORIES ? windsor.stories(account) : windsor.full(account);
        } catch (RuntimeException e) {
            log.error("Windsor sync {} for @{} crashed", job, account.username(), e);
            o = new WindsorSync.Outcome(0, List.of("unexpected: " + e), true);
        }
        boolean nothing = o.items() == 0 && !o.errors().isEmpty();
        Status status = o.aborted() || nothing ? Status.FAILED : o.errors().isEmpty() ? Status.SUCCEEDED : Status.PARTIAL;
        String error = o.errors().isEmpty() ? null : truncate(String.join("\n", o.errors()), 4000);
        runs.finish(runId, status, o.items(), error);
        if (job != JobType.STORIES && status != Status.FAILED) {
            accounts.touchSynced(account.id(), clock.instant());
        }
        log.info("Windsor sync {} for @{} finished: {} ({} items, {} ms)", job, account.username(), status, o.items(),
                Duration.between(started, clock.instant()).toMillis());
        return status;
    }

    private void full(Run run, boolean backfill) {
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);

        if (!run.step("profile", () -> syncProfile(run, today))) {
            return;
        }
        boolean firstSync = media.countForAccount(run.account.id()) == 0;
        run.progress("media", null, null);
        if (!run.step("media", () -> syncMedia(run, backfill || firstSync, now))) {
            return;
        }

        List<SyncCandidate> targets = new ArrayList<>(media.recentPosts(run.account.id(), now.minus(days(props.recentDays()))));
        int olderLimit = backfill || firstSync ? BACKFILL_INSIGHTS_LIMIT : props.olderRefreshBatch();
        targets.addAll(media.staleOlderPosts(run.account.id(), now.minus(days(props.recentDays())),
                now.minus(days(props.olderRefreshDays())), olderLimit));
        if (!refreshInsights(run, targets, now)) {
            return;
        }

        List<SyncCandidate> commentTargets = media.recentPosts(run.account.id(), now.minus(days(props.commentDays())));
        for (int i = 0; i < commentTargets.size(); i++) {
            run.progress("comments", i, commentTargets.size());
            SyncCandidate c = commentTargets.get(i);
            if (!run.step("comments " + c.igMediaId(), () -> syncComments(run, c, now))) {
                return;
            }
        }

        int dayCount = backfill || !daily.hasAny(run.account.id()) ? props.backfillDays() : props.dailyLookbackDays();
        for (int i = dayCount; i >= 0; i--) {
            LocalDate day = today.minusDays(i);
            run.progress("daily", dayCount - i, dayCount + 1);
            if (!run.step("daily " + day, () -> syncDay(run, day))) {
                return;
            }
        }

        run.progress("audience", null, null);
        if (!run.step("audience", () -> syncAudience(run, now, today))) {
            return;
        }
        cacheMedia(run, false);
    }

    /** Insights for each target, with progress. Returns false if the run must stop. */
    private boolean refreshInsights(Run run, List<SyncCandidate> targets, Instant now) {
        for (int i = 0; i < targets.size(); i++) {
            run.progress("insights", i, targets.size());
            SyncCandidate c = targets.get(i);
            if (!run.step("insights " + c.igMediaId(), () -> syncMediaInsights(run, c, now))) {
                return false;
            }
        }
        run.progress("insights", targets.size(), targets.size());
        return true;
    }

    /** JobType.INSIGHTS: every non-story post, least recently refreshed first (a second run continues past 500). */
    private void allInsights(Run run) {
        Instant now = clock.instant();
        List<SyncCandidate> targets = media.staleOlderPosts(run.account.id(), now.plus(days(1)), now,
                BACKFILL_INSIGHTS_LIMIT);
        refreshInsights(run, targets, now);
    }

    /** JobType.COMMENTS: every post with comments, least recently fetched first. */
    private void allComments(Run run) {
        Instant now = clock.instant();
        List<SyncCandidate> targets = media.commentTargets(run.account.id(), BACKFILL_INSIGHTS_LIMIT);
        for (int i = 0; i < targets.size(); i++) {
            run.progress("comments", i, targets.size());
            SyncCandidate c = targets.get(i);
            if (!run.step("comments " + c.igMediaId(), () -> syncComments(run, c, now))) {
                return;
            }
        }
        run.progress("comments", targets.size(), targets.size());
    }

    /** Re-reads one post's comment threads now (with replies). Synchronous; works during a sync. */
    public PostRefresh refreshComments(long mediaId) {
        MediaRepository.Post p = media.findPost(mediaId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown post " + mediaId));
        if (p.story()) {
            throw new IllegalStateException("Stories have no comments to read; replies to stories are messages");
        }
        Account account = accounts.findById(p.accountId())
                .orElseThrow(() -> new IllegalArgumentException("Unknown account " + p.accountId()));
        Run run = new Run(-1, account, tokens.ref(account));
        try (var ignored = CorrelationId.open("post")) {
            run.step("comments", () -> syncComments(run, new SyncCandidate(p.id(), p.igMediaId(), p.productType(),
                    false, p.postedAt(), p.lastInsightsAt()), clock.instant()));
            log.info("Comments of post {} of @{} refreshed: {} items, {} errors", mediaId, account.username(),
                    run.items, run.errors.size());
        }
        return new PostRefresh(mediaId, run.items, List.copyOf(run.errors));
    }

    /**
     * Re-reads one post now: its details (caption, counts, links), lifetime insights and comments. Synchronous, a
     * few Graph calls; no sync_run row, so it also works while a sync runs (writes are upserts). Media cache is
     * left to its own actions. An invalid token marks the account NEEDS_RECONNECT, as in a sync.
     */
    public PostRefresh refreshPost(long mediaId) {
        MediaRepository.Post p = media.findPost(mediaId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown post " + mediaId));
        Account account = accounts.findById(p.accountId())
                .orElseThrow(() -> new IllegalArgumentException("Unknown account " + p.accountId()));
        AccountRef ref = tokens.ref(account);
        Run run = new Run(-1, account, ref); // runId -1: progress updates match no row
        Instant now = clock.instant();
        try (var ignored = CorrelationId.open("post")) {
            run.step("details", () -> {
                IgMedia m = api.mediaById(ref, p.igMediaId());
                media.upsert(account.id(), m, p.story(), json.writeValueAsString(m.raw()));
                run.items++;
            });
            MediaRepository.Post fresh = media.findPost(mediaId).orElse(p);
            SyncCandidate c = new SyncCandidate(p.id(), p.igMediaId(), fresh.productType(), p.story(), p.postedAt(),
                    p.lastInsightsAt());
            run.step("insights", () -> syncMediaInsights(run, c, now));
            if (!p.story()) {
                run.step("comments", () -> syncComments(run, c, now));
            }
            log.info("Post {} of @{} refreshed: {} items, {} errors", mediaId, account.username(), run.items,
                    run.errors.size());
        }
        return new PostRefresh(mediaId, run.items, List.copyOf(run.errors));
    }

    /** Last step: metrics first, so a rate limit hits the optional media downloads, not the insights. */
    private void cacheMedia(Run run, boolean storiesOnly) {
        if (!mediaCache.enabled()) {
            return;
        }
        run.step("media-cache", () -> {
            MediaCacheService.Outcome o = mediaCache.cacheAccount(run.ref, run.account.id(), storiesOnly,
                    (done, total) -> {
                        run.progress("media-cache", done, total);
                        if (run.stopRequested()) {
                            throw new StopRequested(); // leaves the download loop after this post
                        }
                    });
            run.items += o.cached();
            o.warnings().forEach(w -> log.warn("Media cache for @{}: {}", run.account.username(), w));
            if (!o.errors().isEmpty()) {
                throw new IllegalStateException(o.errors().size() + " problem(s): " + String.join("; ", o.errors()));
            }
        });
    }

    private void syncProfile(Run run, LocalDate today) {
        IgProfile p = api.profile(run.ref);
        accounts.updateProfile(run.account.id(), p);
        if (p.followersCount() != null) {
            daily.recordFollowers(run.account.id(), today, p.followersCount());
        }
        run.items++;
    }

    private void syncMedia(Run run, boolean all, Instant now) {
        Instant recentCutoff = now.minus(days(props.recentDays()));
        int cap = all ? 0 : props.mediaPageLimit();
        // Regular runs stop at the first already-known post older than the recent window: everything past it is
        // known, and its insights are refreshed separately.
        List<IgMedia> fetched = api.media(run.ref, cap, m -> all
                || m.timestamp() == null || m.timestamp().isAfter(recentCutoff) || !media.exists(m.id()));
        for (IgMedia m : fetched) {
            media.upsert(run.account.id(), m, false, json.writeValueAsString(m.raw()));
            run.items++;
        }
    }

    private void syncMediaInsights(Run run, SyncCandidate c, Instant now) {
        List<String> metrics = catalog.mediaMetricsFor(c.productType(), run.account.loginType());
        try {
            Insights result = api.mediaInsights(run.ref, c.igMediaId(), metrics);
            if (!result.values().isEmpty()) {
                insights.insert(c.id(), snapshot(result, now));
                run.items++;
            }
        } catch (GraphApiException e) {
            if (e.kind() != Kind.NOT_ENOUGH_DATA) {
                throw e;
            }
            log.debug("Not enough data for insights on {}", c.igMediaId());
        }
        media.markInsightsFetched(c.id(), now);
    }

    private void syncComments(Run run, SyncCandidate c, Instant now) {
        List<IgComment> threads = api.comments(run.ref, c.igMediaId());
        int n = 0;
        for (IgComment thread : threads) {
            if (n >= COMMENT_THREADS_PER_POST) {
                break;
            }
            run.items += comments.upsertThread(c.id(), thread);
            n++;
        }
        media.markCommentsFetched(c.id(), now);
    }

    private void syncDay(Run run, LocalDate day) {
        Insights result = api.accountDay(run.ref, day, catalog.accountDailyMetrics());
        ObjectNode extra = json.createObjectNode();
        result.values().forEach((k, v) -> {
            if (!catalog.accountDailyMetrics().contains(k)) {
                extra.put(k, v);
            }
        });
        try {
            Map<String, Long> follows = api.accountDayBreakdown(run.ref, day, "follows_and_unfollows", "follow_type");
            if (!follows.isEmpty()) {
                ObjectNode f = extra.putObject("follows_and_unfollows");
                follows.forEach(f::put);
            }
        } catch (GraphApiException e) {
            if (e.kind() == Kind.TOKEN_INVALID || e.kind() == Kind.RATE_LIMITED) {
                throw e;
            }
            log.debug("follows_and_unfollows unavailable for {}: {}", day, e.getMessage());
        }
        if (!result.values().isEmpty() || !extra.isEmpty()) {
            daily.upsertMetrics(run.account.id(), day, result.values(), extra.isEmpty() ? null : extra.toString());
            run.items++;
        }
    }

    private void syncAudience(Run run, Instant now, LocalDate today) {
        MetricCatalog.Demographics d = catalog.demographics();
        Instant latest = audience.latestCapture(run.account.id(), d.metric()).orElse(Instant.EPOCH);
        if (!latest.isBefore(today.atStartOfDay(ZoneOffset.UTC).toInstant())) {
            return; // already captured today
        }
        List<String> failed = new ArrayList<>();
        for (String breakdown : d.breakdowns()) {
            try {
                Map<String, Long> values = api.demographics(run.ref, d.metric(), d.timeframe(), breakdown);
                audience.insert(run.account.id(), now, d.metric(), breakdown, values);
                run.items += values.size();
            } catch (GraphApiException e) {
                if (e.kind() == Kind.TOKEN_INVALID || e.kind() == Kind.RATE_LIMITED) {
                    throw e;
                }
                failed.add(breakdown + " (" + e.getMessage() + ")");
            }
        }
        if (!failed.isEmpty()) {
            throw new IllegalStateException("demographics unavailable for " + failed
                    + "; Meta returns none for accounts under 100 followers");
        }
    }

    private void stories(Run run) {
        if (storiesUnsupported.contains(run.account.id())) {
            return;
        }
        Instant now = clock.instant();
        List<IgMedia> live;
        try {
            live = api.stories(run.ref);
        } catch (GraphApiException e) {
            if (e.kind() == Kind.INVALID_REQUEST || e.kind() == Kind.PERMISSION) {
                storiesUnsupported.add(run.account.id());
                log.warn("Stories are not available for @{} via {} ({}); story polling disabled until restart",
                        run.account.username(), run.account.loginType(), e.getMessage());
                return;
            }
            throw e;
        }
        for (int i = 0; i < live.size(); i++) {
            run.progress("stories", i, live.size());
            IgMedia story = live.get(i);
            run.step("story " + story.id(), () -> {
                long mediaId = media.upsert(run.account.id(), story, true, json.writeValueAsString(story.raw()));
                run.items++;
                syncMediaInsights(run, new SyncCandidate(mediaId, story.id(), "STORY", true, story.timestamp(), null), now);
            });
        }
        if (!live.isEmpty()) {
            cacheMedia(run, true); // stories vanish after 24 h: cache them while they are live
        }
    }

    // ------------------------------------------------------------------------------------------ helpers

    private Snapshot snapshot(Insights r, Instant at) {
        Map<String, Long> v = r.values();
        Map<String, Long> extra = new LinkedHashMap<>();
        v.forEach((k, val) -> {
            if (!MAPPED_MEDIA_METRICS.contains(k)) {
                extra.put(k, val);
            }
        });
        Set<String> unsupported = new LinkedHashSet<>(r.unsupported());
        ObjectNode extraJson = json.createObjectNode();
        extra.forEach(extraJson::put);
        if (!unsupported.isEmpty()) {
            var arr = extraJson.putArray("_unsupported");
            unsupported.forEach(arr::add);
        }
        return new Snapshot(at, v.get("reach"), v.get("views"), v.get("likes"), v.get("comments"), v.get("shares"),
                v.get("saved"), v.get("follows"), v.get("total_interactions"), v.get("profile_visits"),
                v.get("ig_reels_avg_watch_time"), v.get("reposts"), extraJson.isEmpty() ? null : extraJson.toString());
    }

    private static Duration days(int n) {
        return Duration.ofDays(n);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 3) + "...";
    }
}
