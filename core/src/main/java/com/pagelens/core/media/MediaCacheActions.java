package com.pagelens.core.media;

import java.io.InputStream;
import java.util.function.Function;

import org.springframework.stereotype.Service;

import com.pagelens.core.auth.TokenService;
import com.pagelens.core.instagram.GraphApiException;
import com.pagelens.core.instagram.GraphApiException.Kind;
import com.pagelens.core.instagram.IgModels.AccountRef;
import com.pagelens.core.repo.AccountRepository;
import com.pagelens.core.repo.AccountRepository.Account;
import com.pagelens.core.repo.AuditLogRepository;
import com.pagelens.core.repo.AuditLogRepository.Actor;
import com.pagelens.core.repo.MediaAssetRepository;
import com.pagelens.core.repo.MediaAssetRepository.Asset;
import com.pagelens.core.repo.MediaAssetRepository.CacheStatus;
import com.pagelens.core.repo.MediaAssetRepository.CacheTarget;

/**
 * The owner's manual media cache actions for one post (Posts page and Post detail): cache or re-cache, keep the
 * original video, delete the cache or the video. Each loads the account's token, runs the action through
 * {@link MediaCacheService} and audits the outcome. Only cache and video call Instagram (one Graph call each).
 */
@Service
public class MediaCacheActions {

    private final MediaCacheService cache;
    private final MediaAssetRepository assets;
    private final AccountRepository accounts;
    private final TokenService tokens;
    private final AuditLogRepository audit;

    public MediaCacheActions(MediaCacheService cache, MediaAssetRepository assets, AccountRepository accounts,
                             TokenService tokens, AuditLogRepository audit) {
        this.cache = cache;
        this.assets = assets;
        this.accounts = accounts;
        this.tokens = tokens;
        this.audit = audit;
    }

    /** Caches (or re-caches) one post now. */
    public CacheStatus cache(long mediaId, Actor actor) {
        return withInstagram(mediaId, actor, "media-cache.post", (ref, t) -> cache.cacheOne(ref, t), CacheStatus::name);
    }

    /** Downloads and keeps the post's original video. */
    public Asset keepVideo(long mediaId, Actor actor) {
        return withInstagram(mediaId, actor, "media-cache.video", (ref, t) -> cache.downloadVideo(ref, t),
                a -> (a.bytes() / (1024 * 1024)) + " MB");
    }

    /**
     * Attaches the owner's own copy of a video post (for one Meta withholds, or the original file) and takes its
     * frames from it. No Instagram call, so it works for any account type.
     */
    public Asset attachVideo(long mediaId, InputStream content, Actor actor) {
        CacheTarget t = target(mediaId);
        try {
            Asset a = cache.attachVideo(t, content);
            long frames = assets.forMedia(mediaId).stream()
                    .filter(x -> x.kind() == MediaAssetRepository.Kind.FRAME).count();
            audit.record(actor, "media-cache.attach-video", t.igMediaId(),
                    (a.bytes() / (1024 * 1024)) + " MB, " + frames + " frames", false, "ok");
            return a;
        } catch (RuntimeException e) {
            audit.record(actor, "media-cache.attach-video", t.igMediaId(), "error", false, "failed");
            throw e;
        }
    }

    /** Deletes the post's cached files and kept video; syncs then leave it alone until it's cached by hand. */
    public void clear(long mediaId, Actor actor) {
        CacheTarget t = target(mediaId);
        cache.clear(t);
        audit.record(actor, "media-cache.clear", t.igMediaId(), "deleted cached files", false, "ok");
    }

    /** Deletes only the kept original video. */
    public boolean deleteVideo(long mediaId, Actor actor) {
        CacheTarget t = target(mediaId);
        boolean deleted = cache.deleteVideo(t);
        audit.record(actor, "media-cache.delete-video", t.igMediaId(), "deleted kept video", false,
                deleted ? "ok" : "not_found");
        return deleted;
    }

    public CacheTarget target(long mediaId) {
        return assets.target(mediaId)
                .orElseThrow(() -> new IllegalArgumentException("Post " + mediaId + " not found"));
    }

    private interface Action<T> {
        T run(AccountRef ref, CacheTarget t);
    }

    private <T> T withInstagram(long mediaId, Actor actor, String action, Action<T> body, Function<T, String> summary) {
        CacheTarget t = target(mediaId);
        Account account = accounts.findById(t.accountId())
                .orElseThrow(() -> new IllegalArgumentException("Account of post " + mediaId + " not found"));
        if (!account.loginType().direct()) {
            throw new IllegalStateException("@" + account.username() + " is a " + account.loginType()
                    + " account: PageLens can't download its media from Instagram");
        }
        if (!AccountRepository.Status.ACTIVE.name().equals(account.status())) {
            throw new IllegalStateException("@" + account.username() + " needs to be reconnected first");
        }
        AccountRef ref = tokens.ref(account);
        try {
            T result = body.run(ref, t);
            audit.record(actor, action, t.igMediaId(), summary.apply(result), false, "ok");
            return result;
        } catch (GraphApiException e) {
            if (e.kind() == Kind.TOKEN_INVALID) {
                tokens.markInvalid(account.id(), e.getMessage());
            }
            audit.record(actor, action, t.igMediaId(), e.kind().name(), false, "failed");
            throw e;
        } catch (RuntimeException e) {
            audit.record(actor, action, t.igMediaId(), "error", false, "failed");
            throw e;
        }
    }
}
