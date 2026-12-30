const MAX_BODY_BYTES = 8 * 1024 * 1024;
const REQUEST_TIMEOUT_MS = 60_000;
const TOKEN_REGEX = /^[a-f0-9]{32,64}$/i;

export function buildSecurityHeaders(request, env = {}) {
  const headers = {
    "Cache-Control": "no-store",
    "X-Content-Type-Options": "nosniff",
  };
  const allowedOrigin = (env.ALLOWED_ORIGIN || "").trim();
  const origin = request ? request.headers.get("Origin") || "" : "";
  if (allowedOrigin && origin && origin === allowedOrigin) {
    headers["Access-Control-Allow-Origin"] = allowedOrigin;
    headers["Access-Control-Allow-Methods"] = "GET, POST, DELETE, OPTIONS";
    headers["Access-Control-Allow-Headers"] = "Content-Type, Authorization, Mcp-Session-Id";
    headers["Vary"] = "Origin";
  }
  return headers;
}

function jsonResponse(obj, status = 200, request = null, env = {}, extraHeaders = {}) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: {
      "Content-Type": "application/json",
      ...buildSecurityHeaders(request, env),
      ...extraHeaders,
    },
  });
}

export function extractBearerToken(request) {
  const auth = request.headers.get("Authorization") || "";
  if (!auth.startsWith("Bearer ")) {
    return "";
  }
  return auth.slice(7).trim();
}

export function isValidTokenFormat(token) {
  return typeof token === "string" && TOKEN_REGEX.test(token);
}

export async function sha256Hex(input) {
  const data = new TextEncoder().encode(input);
  const digest = await crypto.subtle.digest("SHA-256", data);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function constantTimeEquals(a, b) {
  const enc = new TextEncoder();
  const ab = enc.encode(a);
  const bb = enc.encode(b);
  if (ab.length !== bb.length) return false;
  let diff = 0;
  for (let i = 0; i < ab.length; i++) {
    diff |= ab[i] ^ bb[i];
  }
  return diff === 0;
}

export function isTokenHashAllowed(tokenHash, allowedHashesEnv) {
  if (!allowedHashesEnv || typeof allowedHashesEnv !== "string" || !allowedHashesEnv.trim()) {
    return true;
  }
  const normalizedHash = tokenHash.trim().toLowerCase();
  const entries = allowedHashesEnv
    .split(",")
    .map((s) => s.trim().toLowerCase())
    .filter(Boolean);
  if (entries.length === 0) return true;

  let matched = false;
  for (const entry of entries) {
    if (constantTimeEquals(normalizedHash, entry)) {
      matched = true;
    }
  }
  return matched;
}

export default {
  async fetch(request, env = {}) {
    const secHeaders = buildSecurityHeaders(request, env);

    if (request.method === "OPTIONS") {
      return new Response(null, { status: 204, headers: secHeaders });
    }

    const url = new URL(request.url);
    if (url.pathname === "/" && request.method === "GET") {
      return jsonResponse(
        {
          name: "SandboxMCP Online Relay",
          usage: "POST /mcp/<TOKEN> or POST /mcp with Authorization: Bearer <TOKEN>",
        },
        200,
        request,
        env
      );
    }

    const parts = url.pathname.split("/").filter(Boolean);
    // Temporary signed screenshot endpoint: GET /shot/<64-hex-tokenHash>/<32..64-hex-shotId>.(jpg|png)
    if (request.method === "GET" && parts.length === 3 && parts[0] === "shot") {
      const tokenHashParam = parts[1];
      const filePart = parts[2];
      const shotMatch = /^([0-9a-f]{32,64})\.(jpg|png)$/.exec(filePart);
      if (!/^[0-9a-f]{64}$/.test(tokenHashParam) || !shotMatch) {
        return jsonResponse({ error: "Not found" }, 404, request, env);
      }
      if (!isTokenHashAllowed(tokenHashParam, env.ALLOWED_TOKEN_HASHES)) {
        return jsonResponse({ error: "Forbidden" }, 403, request, env);
      }
      const id = env.RELAY_HUB.idFromName(tokenHashParam);
      const stub = env.RELAY_HUB.get(id);
      return stub.fetch(request);
    }

    const isMcpPathToken = parts.length === 2 && parts[0] === "mcp";
    const isAllowedRoute =
      url.pathname === "/ws" ||
      url.pathname === "/health" ||
      url.pathname === "/mcp" ||
      isMcpPathToken;

    if (!isAllowedRoute) {
      return jsonResponse({ error: "Not found" }, 404, request, env);
    }

    const token = extractBearerToken(request) || (isMcpPathToken ? parts[1].trim() : "");
    if (!isValidTokenFormat(token)) {
      return jsonResponse(
        { error: "Unauthorized: missing or invalid Bearer token" },
        401,
        request,
        env
      );
    }

    const tokenHash = await sha256Hex(token);
    if (!isTokenHashAllowed(tokenHash, env.ALLOWED_TOKEN_HASHES)) {
      return jsonResponse(
        { error: "Forbidden: token not authorized for this relay" },
        403,
        request,
        env
      );
    }

    const id = env.RELAY_HUB.idFromName(tokenHash);
    const stub = env.RELAY_HUB.get(id);
    if (url.pathname === "/ws") {
      return stub.fetch(request);
    }
    const forwardedHeaders = new Headers(request.headers);
    forwardedHeaders.set("X-Sandbox-Token-Hash", tokenHash);
    const forwardedRequest = new Request(request, { headers: forwardedHeaders });
    return stub.fetch(forwardedRequest);
  },
};

export class RelayHub {
  constructor(state, env = {}) {
    this.state = state;
    this.env = env;
    this.phoneSocket = null;
    this.pending = new Map();
    this.screenshots = new Map();
  }

  pruneScreenshots() {
    const now = Date.now();
    for (const [id, entry] of this.screenshots.entries()) {
      if (entry.expiresAt <= now) {
        this.screenshots.delete(id);
      }
    }
    while (this.screenshots.size > 5) {
      const oldestKey = this.screenshots.keys().next().value;
      if (oldestKey === undefined) break;
      this.screenshots.delete(oldestKey);
    }
  }

  attachScreenshotUrlIfPresent(replyBody, origin, tokenHash) {
    if (!tokenHash || typeof replyBody !== "string" || !replyBody.includes('"type":"image"')) {
      return replyBody;
    }
    try {
      const parsed = JSON.parse(replyBody);
      const content = parsed?.result?.content;
      if (!Array.isArray(content)) return replyBody;
      const imageBlock = content.find((c) => c && c.type === "image" && typeof c.data === "string" && c.data.length > 0);
      if (!imageBlock) return replyBody;

      const mimeType = imageBlock.mimeType === "image/png" ? "image/png" : "image/jpeg";
      const ext = mimeType === "image/png" ? "png" : "jpg";
      const binary = atob(imageBlock.data);
      const bytes = new Uint8Array(binary.length);
      for (let i = 0; i < binary.length; i++) {
        bytes[i] = binary.charCodeAt(i);
      }

      const rand = new Uint8Array(24);
      crypto.getRandomValues(rand);
      const shotId = Array.from(rand, (b) => b.toString(16).padStart(2, "0")).join("");

      this.pruneScreenshots();
      this.screenshots.set(shotId, {
        bytes,
        mimeType,
        expiresAt: Date.now() + 120_000,
      });

      const shotUrl = `${origin}/shot/${tokenHash}/${shotId}.${ext}`;
      const textBlock = content.find((c) => c && c.type === "text" && typeof c.text === "string");
      if (textBlock) {
        textBlock.text = `${textBlock.text}\nIMAGE_URL=${shotUrl} (valide 2 min)`;
      } else {
        content.push({ type: "text", text: `IMAGE_URL=${shotUrl} (valide 2 min)` });
      }
      return JSON.stringify(parsed);
    } catch {
      return replyBody;
    }
  }

  async fetch(request) {
    const url = new URL(request.url);
    const secHeaders = buildSecurityHeaders(request, this.env);

    // 0. Temporary screenshot fetch
    const shotParts = url.pathname.split("/").filter(Boolean);
    if (request.method === "GET" && shotParts.length === 3 && shotParts[0] === "shot") {
      this.pruneScreenshots();
      const match = /^([0-9a-f]{32,64})\.(jpg|png)$/.exec(shotParts[2]);
      const entry = match ? this.screenshots.get(match[1]) : null;
      if (!entry) {
        return jsonResponse({ error: "Screenshot expired or not found" }, 404, request, this.env);
      }
      return new Response(entry.bytes, {
        status: 200,
        headers: {
          "Content-Type": entry.mimeType,
          "Cache-Control": "no-store",
          ...secHeaders,
        },
      });
    }

    // 1. Phone WebSocket connection
    if (url.pathname === "/ws") {
      if (request.headers.get("Upgrade") !== "websocket") {
        return jsonResponse({ error: "Expected WebSocket upgrade" }, 426, request, this.env);
      }
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);

      // Replace any previous phone connection
      const previous = this.phoneSocket;
      server.accept();
      this.phoneSocket = server;

      if (previous && previous !== server) {
        try {
          previous.close(1000, "Replaced by newer phone connection");
        } catch (_) {}
      }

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
          if (entry.socket === server) {
            clearTimeout(entry.timer);
            this.pending.delete(reqId);
            entry.reject(new Error("Phone disconnected"));
          }
        }
      };

      server.addEventListener("close", cleanup);
      server.addEventListener("error", cleanup);

      return new Response(null, { status: 101, webSocket: client });
    }

    // 2. Health endpoint
    if (url.pathname === "/health") {
      return jsonResponse(
        {
          status: "ok",
          online: this.phoneSocket !== null,
        },
        200,
        request,
        this.env
      );
    }

    // 3. MCP HTTP endpoint (/mcp or /mcp/<TOKEN>)
    const mcpParts = url.pathname.split("/").filter(Boolean);
    if (url.pathname === "/mcp" || (mcpParts.length === 2 && mcpParts[0] === "mcp")) {
      if (request.method === "GET") {
        return new Response(null, {
          status: 405,
          headers: { ...secHeaders, Allow: "POST, DELETE, OPTIONS" },
        });
      }
      if (request.method === "DELETE") {
        return new Response(null, { status: 204, headers: secHeaders });
      }
      if (request.method !== "POST") {
        return jsonResponse({ error: "Method not allowed" }, 405, request, this.env);
      }

      const contentLengthHeader = request.headers.get("Content-Length");
      if (contentLengthHeader) {
        const declared = Number.parseInt(contentLengthHeader, 10);
        if (Number.isFinite(declared) && declared > MAX_BODY_BYTES) {
          return jsonResponse({ error: "Payload too large (max 8 MB)" }, 413, request, this.env);
        }
      }

      const rawBody = await request.text();
      if (new TextEncoder().encode(rawBody).byteLength > MAX_BODY_BYTES) {
        return jsonResponse({ error: "Payload too large (max 8 MB)" }, 413, request, this.env);
      }

      const activeSocket = this.phoneSocket;
      if (!activeSocket) {
        return jsonResponse(
          {
            jsonrpc: "2.0",
            id: null,
            error: {
              code: -32000,
              message: "SandboxMCP est hors ligne. Appuie sur Exécuter dans l'application Android.",
            },
          },
          503,
          request,
          this.env
        );
      }

      const requestId = crypto.randomUUID();

      try {
        const reply = await new Promise((resolve, reject) => {
          const timer = setTimeout(() => {
            this.pending.delete(requestId);
            reject(new Error("Timeout: le téléphone n'a pas répondu dans les 60s"));
          }, REQUEST_TIMEOUT_MS);

          this.pending.set(requestId, { resolve, reject, timer, socket: activeSocket });
          try {
            activeSocket.send(JSON.stringify({ requestId, body: rawBody }));
          } catch (sendErr) {
            clearTimeout(timer);
            this.pending.delete(requestId);
            reject(sendErr);
          }
        });

        const status = typeof reply.status === "number" ? reply.status : 200;
        if (status === 202 || !reply.body) {
          return new Response(null, { status: 202, headers: secHeaders });
        }
        const tokenHash = request.headers.get("X-Sandbox-Token-Hash") || "";
        const finalBody = this.attachScreenshotUrlIfPresent(reply.body, url.origin, tokenHash);
        return new Response(finalBody, {
          status,
          headers: {
            "Content-Type": "application/json",
            ...secHeaders,
          },
        });
      } catch (err) {
        return jsonResponse(
          {
            jsonrpc: "2.0",
            id: null,
            error: { code: -32001, message: String(err.message || err) },
          },
          504,
          request,
          this.env
        );
      }
    }

    return jsonResponse({ error: "Not found" }, 404, request, this.env);
  }
}
