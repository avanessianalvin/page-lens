# Architecture overview

A high-level map of PageLens: what the parts are, how they relate, and two common questions (why Docker, why JDBC). Code-level detail is in [CLAUDE.md](../CLAUDE.md) "Architecture"; the original spec is the [project plan](Instagram%20Insights%20MCP%20Service%20Project%20Plan.md).

## The parts

```
                 ┌───────────────── Meta (internet) ──────────────────┐
                 │  graph.facebook.com     (Facebook Login)           │
                 │  graph.instagram.com    (Instagram Login)          │
                 └───────────────▲────────────────────────────────────┘
                                 │ HTTPS: reads every sync, writes only if enabled
 ┌───────────────────────────────┼─────────────────────────────────────────┐
 │ core  (shared library: all the logic, no web or MCP code)               │
 │                                                                         │
 │  instagram/  GraphApiClient → InstagramApi       (talks to Meta)        │
 │  auth/       tokens (AES-encrypted), connect accounts                   │
 │  sync/       SyncService: profile → media → insights → comments →       │
 │              daily → audience                                           │
 │  analysis/   best times, top posts …   write/  reply, hide, publish     │
 │  repo/       SQL repositories (JdbcClient)                              │
 └──────────▲──────────────────────────────▲───────────────────────────────┘
            │ used by                      │ used by
 ┌──────────┴──────────────┐    ┌──────────┴──────────────┐
 │ app-web  (pagelens-web) │    │ app-mcp (pagelens-mcp)  │
 │ REST API /api/*         │    │ MCP server over stdio   │
 │ login, OAuth callback   │    │ tools Claude calls:     │
 │ scheduled syncs         │    │ list_posts, analysis…   │
 │ serves the Vue UI       │    │ reads the DB only       │
 │ http://127.0.0.1:8015   │    │ (except sync_now/writes)│
 └──────────▲──────────────┘    └──────────▲──────────────┘
            │ browser                      │ started by Claude Desktop
         You (Vue dashboard)            Claude
            │                              │
            └──────────────┬───────────────┘
                           ▼
          PostgreSQL 17 (local Windows service)
          database "postgres", schema "pagelens"
          accounts, media, snapshots, daily metrics, sync runs, logs
```

## How they relate

- **One database, two apps.** `app-web` and `app-mcp` are separate programs (two jars). Both are built on `core` and use the same `pagelens` schema.
- **Data flow:**
  1. app-web pulls from Meta on a schedule, or when you click "Sync now".
  2. It stores the data in Postgres.
  3. The dashboard and Claude read from Postgres. Claude's MCP read tools never call Instagram; only `sync_now` and the write tools do.
- **The apps coordinate through the database.** A row lock on `ig_account` stops two syncs running for the same account. Meta's rate-limit headers are stored in `api_call_log`, so both apps respect the same limit.
- **Only app-web runs scheduled syncs.** app-mcp runs only while Claude Desktop has it open.
- **`frontend/`** is the Vue source. `npm run build` compiles it into app-web's resources, so the web jar serves the UI itself.
- **Secrets** live in `.env`, which git ignores. Access tokens are stored AES-256-GCM encrypted with `PAGELENS_ENCRYPTION_KEY`.

## Why Docker

Docker is **only for the tests**. The integration tests use Testcontainers to start a throwaway Postgres 17 container, so each run gets a clean database and never touches real data. When Docker is down those tests are **skipped, not failed**. Coverage then drops and can trip the 70 % floor, so check the skip count.

The running app uses the local PostgreSQL service and doesn't need Docker.

## Why JDBC, not Hibernate / Spring Data JPA

Persistence uses Spring's `JdbcClient` with explicit SQL. Repositories return immutable Java records. The plan said Spring Data JPA; this was changed in Phase 1, and the owner confirmed keeping JDBC on 2026-12-03.

1. **Syncs mostly insert or update.** Every sync writes many rows with `INSERT … ON CONFLICT DO UPDATE` and `COALESCE`, so a missing value never overwrites a known one. JPA has no native upsert; it would need native SQL anyway.
2. **Reads are analytics** (aggregations, time buckets, top-N): SQL-shaped queries, not loading and saving objects.
3. **Plain SQL keeps a SQLite option possible.**
4. **Fewer surprises:** no lazy loading, dirty checking or hidden queries.

The cost is hand-written SQL and mapping, and no derived `findBy…` methods.
