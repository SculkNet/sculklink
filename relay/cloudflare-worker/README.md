# SculkLink Cloudflare Worker Relay

A lightweight signaling relay for SculkLink using Cloudflare Workers and Durable Objects (WebSocket Hibernation API). It implements the exact `GET /<topic>/ws` and `POST /<topic>` endpoints expected by `ServerlessSignalRelay`, stores no messages, and restricts topics to `sculklink-v1-*` with an 8 KB payload cap.

## Deploy

Requirements: Node.js 18+ and a free Cloudflare account.

```bash
cd relay/cloudflare-worker
npx wrangler login
npx wrangler deploy
```

Wrangler prints your deployed URL, for example:

```text
https://sculklink-relay.<your-subdomain>.workers.dev
```

## Configure SculkLink

Set `signalRelayUrl` in `config/sculklink.json` on both host and joining clients:

```json
{
  "signalRelayUrl": "https://sculklink-relay.<your-subdomain>.workers.dev"
}
```
