# Connecting an Instagram account through Meta (Facebook Login)

These steps connected the first live account, @kafka.kaffee, on 2026-12-02/03. The trial-and-error is left out. Background and API facts are in [API_NOTES.md](API_NOTES.md) under "Verified 2026-12-03". Install and `.env` basics are in [SETUP.md](SETUP.md).

**The route that works:** PageLens connects through **Facebook Login**. The Instagram account is linked to a Facebook Page, and you paste a user token from the Graph API Explorer. The app dashboard's "Instagram API (Unified Login)" page shows no Instagram app secret, so PageLens's Instagram Login can't be used with this app.

## Part 1: Instagram account and Meta developer app

1. **Make the Instagram account Professional** (Creator or Business). In the Instagram app: Settings → Account type and tools → Switch to professional account. A "Professional dashboard" link appears on the profile when it has worked.
2. **Register as a Meta developer** at developers.facebook.com with your Facebook account.
   - If you land on `/account_status/error/`, that account is barred from developer access. This is an account-level restriction, not a block on Armenia. Register with another Facebook account.
3. **Create the app** (here "Testing01"):
   - Use case: **"Manage messaging & content on Instagram"**. Remove any other use case, such as "Create & manage ads with Marketing API".
   - Business portfolio: choose **"I don't want to connect a business portfolio yet"**. Business Verification isn't needed for Standard Access to your own accounts.
4. **Create a Business Portfolio** when the app's Unified Login setup asks for one. This is not Business Verification and needs no documents.
> **Steps 5 and 6 are not needed for the Facebook Login route.** They were done during setup but play no part in the working connection. Skip them, unless you later want to try the Instagram Login route.

5. *(Not needed.)* **Add the Instagram account as a tester:**
   1. App → Roles → Instagram Testers → invite the account.
   2. Accept the invite from the Instagram side. Log in on instagram.com in a browser and open Settings → Apps and websites → Tester invites; the mobile app doesn't show it.
6. *(Not needed.)* **Login configuration** ("Instagram API (Unified Login)"):
   - Permissions: `instagram_basic`, `instagram_content_publish`, `instagram_manage_comments`. `instagram_manage_messages` can't be removed, so leave it.
   - Leave out `ads_management`, `ads_read` and the optional Ad account asset.
   - Its "Generate access token" step issues a Facebook (`EAA…`) token. **Don't paste that token into PageLens as Instagram Login:** it fails with "Cannot parse access token". Use the token from Part 3 instead.

## Part 2: Permissions, Page and linking

7. **Add the missing permissions to the app's use cases.** The Graph API Explorer only offers permissions that the app's use cases include. In the App Dashboard → Use cases → (the Instagram use case) → Customize, add:
   - `instagram_manage_insights`
   - `pages_show_list`
   - `pages_read_engagement`
   - `business_management`
8. **Add your Facebook Page to the business portfolio** (here Page "Scubert.sian"): business.facebook.com → Settings → Accounts → Pages → Add → Add a Page. Do this first, or the next step says "No Pages available to connect".
9. **Connect the Instagram account to the Page:** Business Suite → Settings → Accounts → Instagram accounts → select the account → **Connected assets** → **Facebook Page** (not "Other business assets") → tick the Page → Save.

## Part 3: Token

10. **Get a user token in the Graph API Explorer** (developers.facebook.com/tools/explorer):
    1. Meta App: select your app.
    2. User or Page: **Get User Access Token**. Not the system-user, app or Page token: those don't work with PageLens.
    3. Permissions: `instagram_basic`, `instagram_manage_insights`, `pages_show_list`, `pages_read_engagement`, `business_management`.
    4. Click **Generate Access Token**. In the Facebook popup, tick both the Page and the Instagram account.
11. **Check the link.** In the Explorer, run:

    ```
    GET me/accounts?fields=id,name,instagram_business_account{id,username}
    ```

    The Page must show an `instagram_business_account` with your username. If that field is missing, repeat step 9, then step 10.

## Part 4: PageLens

12. **Fill `.env`:**
    - `META_APP_ID` and `META_APP_SECRET`: App Dashboard → App settings → Basic (App ID, and App secret behind "Show"). PageLens needs them to swap the short-lived token for a ~60-day one.
    - `PAGELENS_ENCRYPTION_KEY`: base64 of 32 random bytes, 44 characters, e.g. `openssl rand -base64 32`. Back it up: without it the stored tokens can't be decrypted.
    - `META_INSTAGRAM_APP_ID` / `META_INSTAGRAM_APP_SECRET` stay empty for this route.
13. **Restart the dashboard.** `.env` is only read at startup.

    ```
    java -jar app-web/target/pagelens-web.jar
    ```

14. **Connect:** open http://127.0.0.1:8015 → Accounts → **Paste a token** → choose **Facebook Login** → paste the Explorer token. The account appears as ACTIVE and the first sync starts by itself. Check it under Logs → Sync runs; the first one took about 1.5 minutes.

## Alternative: an account whose Page you can't use (system user token)

For an Instagram account linked to a Page you can't add to your business portfolio (here @biaynainfantmassage). The account stays linked to its own Page; nothing on the Instagram or Page side changes.

1. **Give the account the Instagram Tester role:** App → App roles → Roles → Instagram Testers → add the account, then accept on instagram.com in a browser (Settings → Apps and websites → Tester invites).
2. **Generate the token:** App Dashboard → Use cases → Instagram API (Unified Login) → Customize → **2. Generate access tokens**. The account is listed with its **Instagram account ID** (a long number such as `17841406546903556`). Click **Generate token**, choose **Continue with Instagram** and sign in as that account (make sure the popup shows the right account).
3. The token starts with `EAA`. That is expected: it is a **system user token** that never expires. Optional check in Meta's Access Token Debugger: Type "System User", Expires "Never".
4. **Connect:** PageLens → Accounts → **Paste a token** → **Facebook Login** → paste the token **and** enter the Instagram account ID → Connect. PageLens shows the username and starts the first sync.

This token can publish and read messages, and it never expires: treat it like a password. If it leaks, click Generate token again (or remove the system user in Business Settings) and paste the new one.

## Keeping it connected

- Facebook Login tokens last about 60 days and **can't be renewed silently**. The current one expires **2027-02-01**. (System user tokens from the Unified Login page don't expire.)
- Before then, repeat step 10 and paste the new token again (step 14).
- Never paste tokens or app secrets into chat, tickets or commits.
