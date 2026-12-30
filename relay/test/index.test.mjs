import test from "node:test";
import assert from "node:assert/strict";
import worker, {
  RelayHub,
  sha256Hex,
  buildSecurityHeaders,
  extractBearerToken,
  isValidTokenFormat,
  isTokenHashAllowed,
} from "../src/index.js";

const VALID_TOKEN = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90";

class FakeWebSocket {
  constructor() {
    this.listeners = new Map();
    this.sent = [];
    this.closed = false;
    this.throwOnSend = false;
  }
  accept() {}
  addEventListener(type, fn) {
    if (!this.listeners.has(type)) this.listeners.set(type, []);
    this.listeners.get(type).push(fn);
  }
  emit(type, event = {}) {
    for (const fn of this.listeners.get(type) || []) {
      fn(event);
    }
  }
  send(data) {
    if (this.throwOnSend) {
      throw new Error("Socket write failed");
    }
    this.sent.push(data);
  }
  close() {
    this.closed = true;
    this.emit("close");
  }
}

function makeFakeEnv(overrides = {}) {
  const seenDoNames = [];
  const hubCalls = [];
  return {
    seenDoNames,
    hubCalls,
    env: {
      RELAY_HUB: {
        idFromName(name) {
          seenDoNames.push(name);
          return `id:${name}`;
        },
        get(id) {
          return {
            async fetch(req) {
              hubCalls.push({ id, url: req.url, method: req.method });
              return new Response(JSON.stringify({ ok: true }), { status: 200 });
            },
          };
        },
      },
      ...overrides,
    },
  };
}

function withMockWebSocketPair(fn) {
  const created = [];
  const original = globalThis.WebSocketPair;
  const originalResponse = globalThis.Response;
  globalThis.WebSocketPair = class {
    constructor() {
      const client = new FakeWebSocket();
      const server = new FakeWebSocket();
      created.push({ client, server });
      return { 0: client, 1: server };
    }
  };
  globalThis.Response = class extends originalResponse {
    constructor(body, init) {
      if (init && init.status === 101) {
        super(body, { ...init, status: 200 });
        Object.defineProperty(this, "status", { value: 101 });
        this.webSocket = init.webSocket;
      } else {
        super(body, init);
      }
    }
  };
  return Promise.resolve()
    .then(() => fn(created))
    .finally(() => {
      globalThis.WebSocketPair = original;
      globalThis.Response = originalResponse;
    });
}

test("auth rejects missing header, query token, extra path segments, short and non-hex tokens", async () => {
  const { env, seenDoNames } = makeFakeEnv();

  const missing = await worker.fetch(new Request("https://relay.example/mcp", { method: "POST" }), env);
  assert.equal(missing.status, 401);

  const queryTok = await worker.fetch(
    new Request(`https://relay.example/mcp?token=${VALID_TOKEN}`, { method: "POST" }),
    env
  );
  assert.equal(queryTok.status, 401);

  const extraPath = await worker.fetch(
    new Request(`https://relay.example/mcp/${VALID_TOKEN}/extra`, {
      method: "POST",
      headers: { Authorization: `Bearer ${VALID_TOKEN}` },
    }),
    env
  );
  assert.equal(extraPath.status, 404);

  const shortTok = await worker.fetch(
    new Request("https://relay.example/mcp", {
      method: "POST",
      headers: { Authorization: "Bearer deadbeef12345678" },
    }),
    env
  );
  assert.equal(shortTok.status, 401);

  const nonHexTok = await worker.fetch(
    new Request("https://relay.example/mcp", {
      method: "POST",
      headers: { Authorization: `Bearer ${"z".repeat(32)}` },
    }),
    env
  );
  assert.equal(nonHexTok.status, 401);

  assert.equal(seenDoNames.length, 0);

  // Direct /mcp/<TOKEN> works for online MCP clients without custom headers and hashes DO ID
  const directPathOk = await worker.fetch(
    new Request(`https://relay.example/mcp/${VALID_TOKEN}`, { method: "POST" }),
    env
  );
  assert.equal(directPathOk.status, 200);
  const expectedHash = await sha256Hex(VALID_TOKEN);
  assert.deepEqual(seenDoNames, [expectedHash]);
});

test("ALLOWED_TOKEN_HASHES returns 403 for unauthorized tokens and hashes DO name", async () => {
  const allowedHash = await sha256Hex(VALID_TOKEN);
  const { env, seenDoNames } = makeFakeEnv({ ALLOWED_TOKEN_HASHES: allowedHash });

  const otherToken = "0".repeat(64);
  const forbidden = await worker.fetch(
    new Request("https://relay.example/mcp", {
      method: "POST",
      headers: { Authorization: `Bearer ${otherToken}` },
    }),
    env
  );
  assert.equal(forbidden.status, 403);
  assert.equal(seenDoNames.length, 0);

  const ok = await worker.fetch(
    new Request("https://relay.example/mcp", {
      method: "POST",
      headers: { Authorization: `Bearer ${VALID_TOKEN}` },
    }),
    env
  );
  assert.equal(ok.status, 200);
  assert.deepEqual(seenDoNames, [allowedHash]);
  assert.ok(!seenDoNames.includes(VALID_TOKEN));
});

test("security headers omit wildcard CORS by default and allow exact ALLOWED_ORIGIN", async () => {
  const { env } = makeFakeEnv();
  const rootRes = await worker.fetch(new Request("https://relay.example/"), env);
  assert.equal(rootRes.headers.get("Access-Control-Allow-Origin"), null);
  assert.equal(rootRes.headers.get("Cache-Control"), "no-store");
  assert.equal(rootRes.headers.get("X-Content-Type-Options"), "nosniff");

  const allowedEnv = { ALLOWED_ORIGIN: "https://app.example.com" };
  const matchedHeaders = buildSecurityHeaders(
    new Request("https://relay.example/mcp", { headers: { Origin: "https://app.example.com" } }),
    allowedEnv
  );
  assert.equal(matchedHeaders["Access-Control-Allow-Origin"], "https://app.example.com");
  assert.equal(matchedHeaders["Vary"], "Origin");

  const unmatchedHeaders = buildSecurityHeaders(
    new Request("https://relay.example/mcp", { headers: { Origin: "https://evil.example" } }),
    allowedEnv
  );
  assert.equal(unmatchedHeaders["Access-Control-Allow-Origin"], undefined);

  assert.equal(extractBearerToken(new Request("https://relay.example/mcp")), "");
  assert.equal(isValidTokenFormat(VALID_TOKEN), true);
  assert.equal(isTokenHashAllowed("abc", ""), true);
});

test("RelayHub rejects oversized payloads (> 8 MB) with HTTP 413", async () => {
  const hub = new RelayHub({}, {});
  const declaredTooLarge = await hub.fetch(
    new Request("https://relay.example/mcp", {
      method: "POST",
      headers: { "Content-Length": String(9 * 1024 * 1024) },
      body: "{}",
    })
  );
  assert.equal(declaredTooLarge.status, 413);

  const actualTooLarge = await hub.fetch(
    new Request("https://relay.example/mcp", {
      method: "POST",
      body: "a".repeat(8 * 1024 * 1024 + 1),
    })
  );
  assert.equal(actualTooLarge.status, 413);
});

test("RelayHub old socket close does not cancel newer socket pending requests", async () => {
  await withMockWebSocketPair(async (created) => {
    const hub = new RelayHub({}, {});

    const ws1Res = await hub.fetch(
      new Request("https://relay.example/ws", { headers: { Upgrade: "websocket" } })
    );
    assert.equal(ws1Res.status, 101);
    const oldServer = created[0].server;

    const ws2Res = await hub.fetch(
      new Request("https://relay.example/ws", { headers: { Upgrade: "websocket" } })
    );
    assert.equal(ws2Res.status, 101);
    const newServer = created[1].server;

    assert.equal(oldServer.closed, true);

    const mcpPromise = hub.fetch(
      new Request("https://relay.example/mcp", {
        method: "POST",
        body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "ping" }),
      })
    );

    // Wait briefly so the request is sent on newServer.
    await new Promise((r) => setTimeout(r, 10));
    assert.equal(newServer.sent.length, 1);

    // Late close event from old socket must NOT cancel newServer's pending request.
    oldServer.emit("close");
    assert.equal(hub.pending.size, 1);

    const outgoing = JSON.parse(newServer.sent[0]);
    newServer.emit("message", {
      data: JSON.stringify({
        requestId: outgoing.requestId,
        status: 200,
        body: JSON.stringify({ jsonrpc: "2.0", id: 1, result: {} }),
      }),
    });

    const mcpRes = await mcpPromise;
    assert.equal(mcpRes.status, 200);
    assert.equal(hub.pending.size, 0);
  });
});

test("RelayHub cleans up pending map and timer when send() throws", async () => {
  await withMockWebSocketPair(async (created) => {
    const hub = new RelayHub({}, {});
    await hub.fetch(
      new Request("https://relay.example/ws", { headers: { Upgrade: "websocket" } })
    );
    created[0].server.throwOnSend = true;

    const res = await hub.fetch(
      new Request("https://relay.example/mcp", {
        method: "POST",
        body: JSON.stringify({ jsonrpc: "2.0", id: 2, method: "ping" }),
      })
    );
    assert.equal(res.status, 504);
    assert.equal(hub.pending.size, 0);
  });
});

test("RelayHub attaches temporary IMAGE_URL on screenshot replies and serves JPEG via /shot/", async () => {
  await withMockWebSocketPair(async (created) => {
    const hub = new RelayHub({}, {});
    await hub.fetch(
      new Request("https://relay.example/ws", { headers: { Upgrade: "websocket" } })
    );
    const server = created[0].server;
    const tokenHash = await sha256Hex(VALID_TOKEN);
    const fakeJpegBytes = new Uint8Array([0xff, 0xd8, 0xff, 0xe0, 0x00, 0x10]);
    const fakeB64 = Buffer.from(fakeJpegBytes).toString("base64");

    const mcpPromise = hub.fetch(
      new Request("https://relay.example/mcp", {
        method: "POST",
        headers: { "X-Sandbox-Token-Hash": tokenHash },
        body: JSON.stringify({ jsonrpc: "2.0", id: 9, method: "tools/call", params: { name: "get_screenshot" } }),
      })
    );

    await new Promise((r) => setTimeout(r, 10));
    const outgoing = JSON.parse(server.sent[0]);
    server.emit("message", {
      data: JSON.stringify({
        requestId: outgoing.requestId,
        status: 200,
        body: JSON.stringify({
          jsonrpc: "2.0",
          id: 9,
          result: {
            content: [
              { type: "image", data: fakeB64, mimeType: "image/jpeg" },
              { type: "text", text: "Capture OK" },
            ],
          },
        }),
      }),
    });

    const mcpRes = await mcpPromise;
    assert.equal(mcpRes.status, 200);
    const parsed = await mcpRes.json();
    const text = parsed.result.content.find((c) => c.type === "text").text;
    const match = /IMAGE_URL=(https:\/\/relay\.example\/shot\/[0-9a-f]{64}\/[0-9a-f]{48}\.jpg)/.exec(text);
    assert.ok(match, `Expected IMAGE_URL in text: ${text}`);

    const shotRes = await hub.fetch(new Request(match[1], { method: "GET" }));
    assert.equal(shotRes.status, 200);
    assert.equal(shotRes.headers.get("Content-Type"), "image/jpeg");
    const received = new Uint8Array(await shotRes.arrayBuffer());
    assert.deepEqual(received, fakeJpegBytes);

    const missingRes = await hub.fetch(
      new Request(`https://relay.example/shot/${tokenHash}/${"0".repeat(48)}.jpg`, { method: "GET" })
    );
    assert.equal(missingRes.status, 404);
  });
});

