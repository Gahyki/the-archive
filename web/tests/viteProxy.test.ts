import assert from "node:assert/strict";
import { createServer, type IncomingHttpHeaders, request as httpRequest, type OutgoingHttpHeaders } from "node:http";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import type { AddressInfo, Server, Socket } from "node:net";
import { tmpdir } from "node:os";
import path from "node:path";
import { after, before, describe, test } from "node:test";
import { fileURLToPath } from "node:url";
import { createServer as createViteServer, type InlineConfig, type PreviewServer, preview, type ViteDevServer } from "vite";

// Local sign-in (the api's DevAccountResolver) admits only requests straight from this machine,
// and Vite's /api proxy connects from loopback. So the proxy must keep the client's Host and mark
// requests from other machines with X-Forwarded-For; the api's own tests show it refuses both.
// Here a stand-in api records what reaches it through the dev server and the preview.

const CONFIG_FILE = fileURLToPath(new URL("../../vite.config.ts", import.meta.url));
const LAN_PEER = "192.0.2.50";
const WEB_ORIGIN = "http://127.0.0.1:4300";

/** The peer address the next connection to a Vite server claims; tests can't bind a LAN interface. */
let pretendPeer: string | undefined;

function withPretendPeer(server: Server | null): Server {
  assert.ok(server, "Vite has no HTTP server");
  server.on("connection", (socket: Socket) => {
    if (pretendPeer !== undefined) {
      Object.defineProperty(socket, "remoteAddress", { value: pretendPeer });
    }
  });
  return server;
}

function portOf(server: Server): number {
  return (server.address() as AddressInfo).port;
}

type Answer = { status: number; headers: IncomingHttpHeaders };

function send(port: number, method: string, pathname: string, headers: OutgoingHttpHeaders, peer?: string): Promise<Answer> {
  pretendPeer = peer;
  return new Promise<Answer>((resolve, reject) => {
    const outgoing = httpRequest({ host: "127.0.0.1", port, method, path: pathname, headers, agent: false }, (response) => {
      response.resume();
      response.on("end", () => resolve({ status: response.statusCode ?? 0, headers: response.headers }));
    });
    outgoing.on("error", reject);
    outgoing.end();
  }).finally(() => {
    pretendPeer = undefined;
  });
}

describe("Vite's /api proxy keeps the client's Host and marks other machines (dev server and preview)", () => {
  const reached: IncomingHttpHeaders[] = [];
  const api = createServer((request, response) => {
    reached.push(request.headers);
    response.writeHead(200, { "content-type": "application/json" });
    response.end("{}");
  });
  let scratch: string;
  let dev: ViteDevServer;
  let built: PreviewServer;
  const servers: { name: string; port: number }[] = [];

  /** The headers the stand-in api got for the last request. */
  function last(): IncomingHttpHeaders {
    const headers = reached.at(-1);
    assert.ok(headers, "nothing reached the api");
    return headers;
  }

  before(async () => {
    await new Promise<void>((resolve) => api.listen(0, "127.0.0.1", resolve));
    process.env.ARCHIVE_SKIP_DOTENV = "1";
    process.env.HOST = "127.0.0.1";
    process.env.ARCHIVE_API_PORT = String(portOf(api));

    scratch = await mkdtemp(path.join(tmpdir(), "archive-vite-proxy-"));
    const outDir = path.join(scratch, "dist");
    await mkdir(outDir);
    const common: InlineConfig = {
      configFile: CONFIG_FILE,
      logLevel: "silent",
      cacheDir: path.join(scratch, "cache"),
      optimizeDeps: { noDiscovery: true, include: [] },
    };
    dev = await createViteServer({ ...common, server: { port: 0, ws: false, watch: null } });
    await dev.listen();
    servers.push({ name: "dev", port: portOf(withPretendPeer(dev.httpServer as Server | null)) });
    built = await preview({ ...common, build: { outDir }, preview: { port: 0 } });
    servers.push({ name: "preview", port: portOf(withPretendPeer(built.httpServer as Server | null)) });
  });

  after(async () => {
    await Promise.all([dev?.close(), built?.close(), new Promise((resolve) => api.close(resolve))]);
    if (scratch) {
      await rm(scratch, { recursive: true, force: true });
    }
  });

  test("a browser on this machine reaches the api with its own Host and no proxy mark", async () => {
    for (const { name, port } of servers) {
      for (const host of [`127.0.0.1:${port}`, `localhost:${port}`]) {
        assert.equal((await send(port, "GET", "/api/me", { host })).status, 200, name);
        assert.equal(last().host, host, name);
        assert.equal(last()["x-forwarded-for"], undefined, name);
      }
    }
  });

  test("a client on another machine is marked, whatever Host, Origin or Expect it sends", async () => {
    for (const { name, port } of servers) {
      for (const headers of [
        { host: `${LAN_PEER}:${port}` },
        { host: `127.0.0.1:${port}` },
        { host: `127.0.0.1:${port}`, expect: "100-continue" },
        { host: `127.0.0.1:${port}`, "x-forwarded-for": "127.0.0.1" },
      ]) {
        await send(port, "GET", "/api/me", headers, LAN_PEER);
        assert.equal(last()["x-forwarded-for"], LAN_PEER, `${name} ${JSON.stringify(headers)}`);
      }
      await send(port, "POST", "/api/folders", { host: `127.0.0.1:${port}`, origin: WEB_ORIGIN }, LAN_PEER);
      assert.equal(last()["x-forwarded-for"], LAN_PEER, name);
    }
  });

  test("the Host the client sent is passed on, so the api's Host check still applies", async () => {
    for (const { name, port } of servers) {
      await send(port, "GET", "/api/me", { host: `${LAN_PEER}:${port}` });
      assert.equal(last().host, `${LAN_PEER}:${port}`, name);
    }
  });

  test("Vite adds no CORS headers, so a page on another local port can't read the api", async () => {
    for (const { name, port } of servers) {
      for (const origin of ["http://localhost:9999", "http://127.0.0.1:9999", "http://evil.example:9999"]) {
        const read = await send(port, "GET", "/api/me", { host: `127.0.0.1:${port}`, origin });
        assert.equal(read.headers["access-control-allow-origin"], undefined, `${name} ${origin}`);
        const preflight = await send(port, "OPTIONS", "/api/folders", {
          host: `127.0.0.1:${port}`,
          origin,
          "access-control-request-method": "POST",
        });
        assert.equal(preflight.headers["access-control-allow-origin"], undefined, `${name} preflight ${origin}`);
      }
    }
  });
});
