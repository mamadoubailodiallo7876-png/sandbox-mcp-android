const CORS_HEADERS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, DELETE, OPTIONS",
  "Access-Control-Allow-Headers": "Content-Type, Authorization, Mcp-Session-Id",
};

function jsonResponse(obj, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: {
      "Content-Type": "application/json",
      ...CORS_HEADERS,
      ...extraHeaders,
    },
  });
}

function extractToken(request, url) {
  const auth = request.headers.get("Authorization") || "";
  if (auth.startsWith("Bearer ")) {
    const t = auth.slice(7).trim();
    if (t) return t;
  }
  const qToken = url.searchParams.get("token");
  if (qToken && qToken.trim()) return qToken.trim();

  // Support /mcp/<TOKEN>
  const parts = url.pathname.split("/").filter(Boolean);
  if (parts.length === 2 && parts[0] === "mcp" && parts[1]) {
    return parts[1].trim();
  }
  return "";
}

export default {
  async fetch(request, env) {
    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: CORS_HEADERS });
    }

    const url = new URL(request.url);
    const token = extractToken(request, url);

    if (url.pathname === "/" && request.method === "GET") {
      return jsonResponse({
        name: "SandboxMCP Online Relay",
        usage: "POST /mcp/<TOKEN> or POST /mcp with Authorization: Bearer <TOKEN>",
      });
    }

    if (!token || token.length < 16) {
      return jsonResponse(
        { error: "Unauthorized: missing or invalid token" },
        401
      );
    }

    const id = env.RELAY_HUB.idFromName(token);
    const stub = env.RELAY_HUB.get(id);
    return stub.fetch(request);
  },
};

export class RelayHub {
  constructor(state) {
    this.state = state;
    this.phoneSocket = null;
    this.pending = new Map();
  }

  async fetch(request) {
    const url = new URL(request.url);

    // 1. Phone WebSocket connection
    if (url.pathname === "/ws") {
      if (request.headers.get("Upgrade") !== "websocket") {
        return jsonResponse({ error: "Expected WebSocket upgrade" }, 426);
      }
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);

      // Replace any previous phone connection
      if (this.phoneSocket) {
        try {
          this.phoneSocket.close(1000, "Replaced by newer phone connection");
        } catch (_) {}
      }

      server.accept();
      this.phoneSocket = server;

      server.addEventListener("message", (event) => {
        try {
          const msg = JSON.parse(typeof event.data === "string" ? event.data : "");
          if (msg.type === "ping") {
            server.send(JSON.stringify({ type: "pong" }));
            return;
          }
          if (msg.requestId && this.pending.has(msg.requestId)) {
            const entry = this.pending.get(msg.requestId);
            this.pending.delete(msg.requestId);
            clearTimeout(entry.timer);
            entry.resolve(msg);
          }
        } catch (_) {}
      });

      const cleanup = () => {
        if (this.phoneSocket === server) {
          this.phoneSocket = null;
        }
        for (const [reqId, entry] of this.pending.entries()) {
          clearTimeout(entry.timer);
          entry.reject(new Error("Phone disconnected"));
          this.pending.delete(reqId);
        }
      };

      server.addEventListener("close", cleanup);
      server.addEventListener("error", cleanup);

      return new Response(null, { status: 101, webSocket: client });
    }

    // 2. Health endpoint
    if (url.pathname === "/health") {
      return jsonResponse({
        status: "ok",
        online: this.phoneSocket !== null,
      });
    }

    // 3. MCP HTTP endpoint (/mcp or /mcp/<TOKEN>)
    if (url.pathname === "/mcp" || url.pathname.startsWith("/mcp/")) {
      if (request.method === "GET") {
        return new Response(null, {
          status: 405,
          headers: { ...CORS_HEADERS, Allow: "POST, DELETE, OPTIONS" },
        });
      }
      if (request.method === "DELETE") {
        return new Response(null, { status: 204, headers: CORS_HEADERS });
      }
      if (request.method !== "POST") {
        return jsonResponse({ error: "Method not allowed" }, 405);
      }

      if (!this.phoneSocket) {
        return jsonResponse(
          {
            jsonrpc: "2.0",
            id: null,
            error: {
              code: -32000,
              message: "SandboxMCP est hors ligne. Appuie sur Exécuter dans l'application Android.",
            },
          },
          503
        );
      }

      const rawBody = await request.text();
      const requestId = crypto.randomUUID();

      try {
        const reply = await new Promise((resolve, reject) => {
          const timer = setTimeout(() => {
            this.pending.delete(requestId);
            reject(new Error("Timeout: le téléphone n'a pas répondu dans les 30s"));
          }, 30000);

          this.pending.set(requestId, { resolve, reject, timer });
          this.phoneSocket.send(JSON.stringify({ requestId, body: rawBody }));
        });

        const status = typeof reply.status === "number" ? reply.status : 200;
        if (status === 202 || !reply.body) {
          return new Response(null, { status: 202, headers: CORS_HEADERS });
        }
        return new Response(reply.body, {
          status,
          headers: {
            "Content-Type": "application/json",
            ...CORS_HEADERS,
          },
        });
      } catch (err) {
        return jsonResponse(
          {
            jsonrpc: "2.0",
            id: null,
            error: { code: -32001, message: String(err.message || err) },
          },
          504
        );
      }
    }

    return jsonResponse({ error: "Not found" }, 404);
  }
}
