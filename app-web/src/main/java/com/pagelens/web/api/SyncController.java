package com.pagelens.web.api;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import tools.jackson.databind.json.JsonMapper;

import com.pagelens.core.config.HttpProperties;
import com.pagelens.core.instagram.ApiUsage;
import com.pagelens.core.instagram.RateLimitGuard;
import com.pagelens.core.repo.AccountRepository;
import com.pagelens.core.repo.ApiCallLogRepository;
import com.pagelens.core.repo.SyncRunRepository;
import com.pagelens.core.repo.SyncRunRepository.SyncRun;

/** Sync runs and rate-limit state. Settings live in {@link OpsController}. */
@RestController
@RequestMapping("/api")
public class SyncController {

    public record RateLimit(Long accountId, Integer usagePercent, java.time.Instant blockedUntil) {
    }

    /**
     * Meta API usage of one account, from the newest usage header PageLens recorded (last 24 h). Percentages:
     * usagePercent is the highest of the three; PageLens slows down at slowDownAt and stops at stopAt. All null when
     * there was no Instagram call in the last 24 h (and for Windsor / CSV accounts, which don't call Meta).
     */
    public record AccountUsage(long accountId, String username, Integer usagePercent, Integer callCount,
                               Integer cpuTime, Integer totalTime, Instant observedAt, Instant blockedUntil,
                               int slowDownAt, int stopAt) {
    }

    private final SyncRunRepository runs;
    private final RateLimitGuard guard;
    private final AccountRepository accounts;
    private final ApiCallLogRepository calls;
    private final HttpProperties http;
    private final JsonMapper json;
    private final Clock clock;

    public SyncController(SyncRunRepository runs, RateLimitGuard guard, AccountRepository accounts,
                          ApiCallLogRepository calls, HttpProperties http, JsonMapper json, Clock clock) {
        this.runs = runs;
        this.guard = guard;
        this.accounts = accounts;
        this.calls = calls;
        this.http = http;
        this.json = json;
        this.clock = clock;
    }

    /** Usage bar data for every account (Overview and Accounts pages). */
    @GetMapping("/usage")
    public List<AccountUsage> usage() {
        Instant now = clock.instant();
        return accounts.findAll().stream().map(a -> calls.latestReading(a.id(), now.minus(Duration.ofHours(24)))
                .map(r -> {
                    ApiUsage.Breakdown b = ApiUsage.breakdown(json, r.header());
                    Instant blocked = r.regainAt() != null && r.regainAt().isAfter(now) ? r.regainAt() : null;
                    return new AccountUsage(a.id(), a.username(), r.percent(), b.callCount(), b.cpuTime(),
                            b.totalTime(), r.at(), blocked, http.slowDownAtPercent(), http.stopAtPercent());
                })
                .orElse(new AccountUsage(a.id(), a.username(), null, null, null, null, null, null,
                        http.slowDownAtPercent(), http.stopAtPercent())))
                .toList();
    }

    @GetMapping("/sync-runs")
    public List<SyncRun> recent(@RequestParam(required = false) Long accountId,
                                @RequestParam(defaultValue = "50") int limit) {
        return runs.recent(accountId, limit);
    }

    @GetMapping("/sync-runs/{id}")
    public SyncRun get(@PathVariable long id) {
        return runs.find(id).orElseThrow(() -> new NotFoundException("Sync run " + id));
    }

    /** Latest known Meta usage for an account (shared across PageLens processes). */
    @GetMapping("/rate-limit")
    public RateLimit rateLimit(@RequestParam(required = false) Long accountId) {
        Optional<ApiUsage> u = guard.current(accountId);
        return new RateLimit(accountId, u.map(ApiUsage::percent).orElse(null), u.map(ApiUsage::regainAt).orElse(null));
    }
}
