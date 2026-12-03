package com.pagelens.core.auth;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.pagelens.core.instagram.IgModels.AccountRef;
import com.pagelens.core.instagram.IgModels.IgProfile;
import com.pagelens.core.instagram.IgModels.IssuedToken;
import com.pagelens.core.instagram.IgModels.LinkedIgAccount;
import com.pagelens.core.instagram.InstagramApi;
import com.pagelens.core.instagram.LoginType;
import com.pagelens.core.instagram.MetaOAuthClient;
import com.pagelens.core.repo.AccountRepository;
import com.pagelens.core.repo.AccountRepository.Account;
import com.pagelens.core.repo.AuditLogRepository;
import com.pagelens.core.repo.AuditLogRepository.Actor;

/**
 * Connects and disconnects Instagram accounts. Two ways in for each login setup: the OAuth redirect flow,
 * or pasting a token generated in the Meta App Dashboard (the fallback if a localhost redirect is refused).
 */
@Service
public class AccountConnectionService {

    private static final Logger log = LoggerFactory.getLogger(AccountConnectionService.class);

    private final MetaOAuthClient oauth;
    private final InstagramApi api;
    private final TokenService tokens;
    private final AccountRepository accounts;
    private final AuditLogRepository audit;
    private final com.pagelens.core.media.MediaCacheService mediaCache;

    public AccountConnectionService(MetaOAuthClient oauth, InstagramApi api, TokenService tokens,
                                    AccountRepository accounts, AuditLogRepository audit,
                                    com.pagelens.core.media.MediaCacheService mediaCache) {
        this.mediaCache = mediaCache;
        this.oauth = oauth;
        this.api = api;
        this.tokens = tokens;
        this.accounts = accounts;
        this.audit = audit;
    }

    public String authorizationUrl(LoginType type, String state) {
        requireDirect(type);
        return oauth.authorizationUrl(type, state);
    }

    /** Completes the OAuth redirect: exchanges the code and stores every account it grants access to. */
    public List<Account> completeAuthorization(LoginType type, String code) {
        requireDirect(type);
        if (type == LoginType.INSTAGRAM_LOGIN) {
            IssuedToken token = oauth.instagramExchangeCode(code);
            return List.of(connectInstagram(token, String.join(",", MetaOAuthClient.INSTAGRAM_SCOPES), "oauth"));
        }
        IssuedToken userToken = oauth.facebookExchangeCode(code);
        return connectFacebook(userToken, "oauth");
    }

    /**
     * Connects using a token pasted from the App Dashboard. Instagram Login tokens are used as-is: dashboard
     * tokens are already long-lived, and the expiry becomes known at the first refresh. Facebook user tokens
     * are exchanged for a long-lived one first.
     */
    public List<Account> connectWithToken(LoginType type, String accessToken) {
        return connectWithToken(type, accessToken, null);
    }

    /**
     * As {@link #connectWithToken(LoginType, String)}. With {@code igUserId} (Facebook Login only) the token is used
     * as-is to read that Instagram account directly, with no Page lookup and no long-lived exchange. This is for the
     * system user tokens from the App Dashboard's "Unified Login" page (API_NOTES "Verified 2026-12-03: system
     * user tokens"): they never expire and are not tied to a Page.
     */
    public List<Account> connectWithToken(LoginType type, String accessToken, String igUserId) {
        requireDirect(type);
        String token = accessToken == null ? "" : accessToken.trim();
        if (token.isEmpty()) {
            throw new IllegalArgumentException("Token is empty");
        }
        String igId = igUserId == null ? "" : igUserId.trim();
        if (type == LoginType.INSTAGRAM_LOGIN) {
            if (!igId.isEmpty()) {
                throw new IllegalArgumentException("An Instagram account ID is only used with Facebook Login tokens");
            }
            if (token.startsWith("EAA")) {
                throw new IllegalArgumentException("This is a Facebook token (it starts with EAA); Instagram Login "
                        + "tokens start with IG. Choose Facebook Login instead. For a token from the Unified Login "
                        + "page, also enter the Instagram account ID shown next to the account.");
            }
            return List.of(connectInstagram(new IssuedToken(token, "bearer", null, null, null), null, "pasted-token"));
        }
        if (!igId.isEmpty()) {
            if (!igId.matches("\\d{5,25}")) {
                throw new IllegalArgumentException("The Instagram account ID must be digits only, e.g. 17841400000000000");
            }
            return List.of(connectFacebookDirect(token, igId));
        }
        return connectFacebook(oauth.facebookLongLived(token), "pasted-token");
    }

    /** A Facebook-type token that reads the Instagram account directly (no Page); used as-is, expiry unknown. */
    private Account connectFacebookDirect(String token, String igUserId) {
        IgProfile profile = api.profile(new AccountRef(null, igUserId, LoginType.FACEBOOK_LOGIN, token));
        String username = profile.username();
        if (username == null || username.isBlank()) {
            throw new IllegalStateException("Instagram returned no username for account " + igUserId
                    + "; check the ID and that the token has instagram_basic");
        }
        long id = accounts.upsertConnected(igUserId, LoginType.FACEBOOK_LOGIN, null, username);
        accounts.updateProfile(id, profile);
        tokens.store(id, new IssuedToken(token, "bearer", null, igUserId, null), DIRECT_SCOPES);
        audit.record(Actor.UI, "account.connect", "@" + username, "facebook_login via pasted-token (direct, no page)",
                false, "ok");
        return accounts.findById(id).orElseThrow();
    }

    /** Recorded for direct tokens; Meta's debugger lists the real grants. */
    static final String DIRECT_SCOPES = "direct-token";

    /** Meta connections only: WINDSOR and IMPORT accounts are added from Accounts → Add from Windsor.ai / Import CSV. */
    private static void requireDirect(LoginType type) {
        if (type == null || !type.direct()) {
            throw new IllegalArgumentException("loginType must be INSTAGRAM_LOGIN or FACEBOOK_LOGIN; "
                    + type + " accounts are added through Accounts → Add from Windsor.ai or Import CSV");
        }
    }

    /** Disconnect = delete the account and all its data (Meta platform terms; plan section 12). */
    public boolean disconnect(long accountId, Actor actor) {
        Account account = accounts.findById(accountId).orElse(null);
        if (account == null) {
            return false;
        }
        boolean deleted = accounts.delete(accountId);
        mediaCache.deleteAccount(accountId); // cached files on disk
        audit.record(actor, "account.disconnect", "@" + account.username(),
                "deleted account and all synced data", false, deleted ? "ok" : "not_found");
        log.info("Disconnected @{} and purged its data", account.username());
        return deleted;
    }

    private Account connectInstagram(IssuedToken token, String scopes, String via) {
        IgProfile profile = api.profile(new AccountRef(null, null, LoginType.INSTAGRAM_LOGIN, token.accessToken()));
        if (profile.igUserId() == null) {
            throw new IllegalStateException("Instagram did not return the account's user_id");
        }
        long id = accounts.upsertConnected(profile.igUserId(), LoginType.INSTAGRAM_LOGIN, null, profile.username());
        accounts.updateProfile(id, profile);
        tokens.store(id, token, scopes);
        audit.record(Actor.UI, "account.connect", "@" + profile.username(), "instagram_login via " + via, false, "ok");
        return accounts.findById(id).orElseThrow();
    }

    private List<Account> connectFacebook(IssuedToken userToken, String via) {
        List<LinkedIgAccount> linked = oauth.facebookLinkedAccounts(userToken.accessToken());
        if (linked.isEmpty()) {
            throw new IllegalStateException("No Instagram professional account is linked to a Facebook Page this "
                    + "token can see. Re-generate the token and tick the Page, connect with Instagram Login, or, for a "
                    + "token from the App Dashboard's Unified Login page, also enter the Instagram account ID.");
        }
        List<Account> out = new ArrayList<>();
        String scopes = String.join(",", MetaOAuthClient.FACEBOOK_SCOPES);
        for (LinkedIgAccount l : linked) {
            long id = accounts.upsertConnected(l.igUserId(), LoginType.FACEBOOK_LOGIN, l.pageId(), l.igUsername());
            tokens.store(id, userToken, scopes);
            try {
                accounts.updateProfile(id, api.profile(new AccountRef(id, l.igUserId(), LoginType.FACEBOOK_LOGIN,
                        userToken.accessToken())));
            } catch (RuntimeException e) {
                log.warn("Connected @{} but could not load its profile yet: {}", l.igUsername(), e.getMessage());
            }
            audit.record(Actor.UI, "account.connect", "@" + l.igUsername(),
                    "facebook_login via " + via + " (page " + l.pageId() + ")", false, "ok");
            out.add(accounts.findById(id).orElseThrow());
        }
        return out;
    }
}
