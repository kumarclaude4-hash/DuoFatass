# DuoShield Server (`server/`)

Node.js Express backend responsible for identity proof-of-possession authentication, Firebase custom token minting, invite redemption, FCM push delivery, TURN credential issuance, duress account locking, and short-lived scoped media capability tokens for the Cloudflare Storage Worker.

## Commands

```bash
npm ci
npm test    # Run syntax check + full unit test suite
npm start   # Start server locally
```

See [Setup, Build & Deployment](../docs/SETUP_AND_DEPLOY.md) for required environment variables and Render deployment notes.
