# DuoShield Storage Worker (`worker/`)

Cloudflare Worker providing authenticated tiered media storage (Cloudflare R2 hot cache backed by Backblaze B2 cold storage) and Durable Object rate limiters (`AdminLockoutDurableObject`, `MediaMutationBudget`).

- Validates per-object capability tokens minted by `server/`.
- Supports whole-blob uploads/downloads and HTTP `Range` requests for chunked v2 encrypted video streaming.
- Accepts `.jpg`, `.mp4`, `.m4a`, `.3gp`, and `.bin` (encrypted documents) under `media/` and `voice/`.
- Enforces `MAX_DAILY_MEDIA_UPLOADS_PER_HOLDER` (default `100` uploads/day).

## Commands

```bash
npm ci
npm test             # Run Worker + Durable Object tests
npx wrangler deploy  # Deploy to Cloudflare
```

See `worker/.dev.vars.template` and [Setup, Build & Deployment](../docs/SETUP_AND_DEPLOY.md) for required Wrangler secrets.
