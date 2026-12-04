import { DurableObject } from "cloudflare:workers";

const TOPIC_PATTERN = /^sculklink-v1-[0-9a-f]{24}$/;
const MAX_PAYLOAD_BYTES = 8192;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const segments = url.pathname.split("/").filter(Boolean);

    if (segments.length === 0) {
      return new Response("SculkLink signaling relay\n", { status: 200 });
    }

    const topic = segments[0];
    if (!TOPIC_PATTERN.test(topic)) {
      return new Response("Invalid topic\n", { status: 400 });
    }

    const id = env.TOPICS.idFromName(topic);
    const stub = env.TOPICS.get(id);

    if (request.method === "GET" && segments.length === 2 && segments[1] === "ws") {
      if ((request.headers.get("Upgrade") || "").toLowerCase() !== "websocket") {
        return new Response("Expected WebSocket upgrade\n", { status: 426 });
      }
      return stub.fetch(request);
    }

    if (request.method === "POST" && segments.length === 1) {
      const contentLength = Number(request.headers.get("Content-Length") || "0");
      if (contentLength > MAX_PAYLOAD_BYTES) {
        return new Response("Payload too large\n", { status: 413 });
      }
      return stub.fetch(request);
    }

    return new Response("Not found\n", { status: 404 });
  }
};

export class TopicRoom extends DurableObject {
  async fetch(request) {
    const url = new URL(request.url);
    const topic = url.pathname.split("/").filter(Boolean)[0] || "";

    if (request.method === "GET") {
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      this.ctx.acceptWebSocket(server);
      server.send(JSON.stringify({ event: "open", topic }));
      return new Response(null, { status: 101, webSocket: client });
    }

    if (request.method === "POST") {
      const body = await request.text();
      if (body.length === 0 || body.length > MAX_PAYLOAD_BYTES) {
        return new Response("Invalid payload size\n", { status: 400 });
      }

      const frame = JSON.stringify({
        event: "message",
        topic,
        message: body
      });

      for (const ws of this.ctx.getWebSockets()) {
        try {
          ws.send(frame);
        } catch {
          try {
            ws.close(1011, "send failed");
          } catch {
            // Socket already closed.
          }
        }
      }

      return new Response("ok\n", { status: 200 });
    }

    return new Response("Method not allowed\n", { status: 405 });
  }

  webSocketMessage() {
    // Clients only receive signaling frames over WebSocket; publishes use HTTP POST.
  }

  webSocketClose(ws) {
    try {
      ws.close();
    } catch {
      // Socket already closed.
    }
  }
}
