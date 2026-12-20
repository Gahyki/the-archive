import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, rmdir, writeFile } from "node:fs/promises";
import type { AddressInfo, Server } from "node:net";
import { tmpdir } from "node:os";
import path from "node:path";
import { after, before, test } from "node:test";
import { fileURLToPath } from "node:url";
import { createServer as createViteServer, type ViteDevServer } from "vite";

// The dev server answers /@fs/<path> for files it may serve. With the store's data dir at its
// default (data/store in the repo), it must never hand out the store's files, which need a grant.

const CONFIG_FILE = fileURLToPath(new URL("../../vite.config.ts", import.meta.url));
const REPO = path.dirname(CONFIG_FILE);
const MARK = "store-file-not-for-the-dev-server";

let dev: ViteDevServer;
let port: number;
let scratch: string;
let dataDir: string;
let madeData = false;

async function get(pathname: string): Promise<{ status: number; body: string }> {
  const response = await fetch(`http://127.0.0.1:${port}${pathname}`);
  return { status: response.status, body: await response.text() };
}

before(async () => {
  process.env.ARCHIVE_SKIP_DOTENV = "1";
  process.env.HOST = "127.0.0.1";
  const data = path.join(REPO, "data");
  madeData = await mkdir(data).then(
    () => true,
    () => false,
  );
  dataDir = await mkdtemp(path.join(data, "vite-files-test-"));
  const blob = path.join(dataDir, "blobs", "ab", "ab".repeat(16));
  await mkdir(blob, { recursive: true });
  await writeFile(path.join(dataDir, "transcoder.json"), `{"mark":"${MARK}"}`);
  await writeFile(path.join(blob, "info.json"), `{"mark":"${MARK}"}`);
  await writeFile(path.join(blob, "original"), MARK);

  scratch = await mkdtemp(path.join(tmpdir(), "archive-vite-files-"));
  dev = await createViteServer({
    configFile: CONFIG_FILE,
    logLevel: "silent",
    cacheDir: path.join(scratch, "cache"),
    optimizeDeps: { noDiscovery: true, include: [] },
    server: { port: 0, ws: false, watch: null },
  });
  await dev.listen();
  port = ((dev.httpServer as Server).address() as AddressInfo).port;
});

after(async () => {
  await dev?.close();
  await rm(dataDir, { recursive: true, force: true });
  // Only an empty data/ goes: a store started meanwhile keeps its data dir there.
  if (madeData) {
    await rmdir(path.join(REPO, "data")).catch(() => {});
  }
  await rm(scratch, { recursive: true, force: true });
});

test("the dev server never serves the store's data dir", async () => {
  const blob = `${dataDir}/blobs/ab/${"ab".repeat(16)}`;
  for (const file of [`${dataDir}/transcoder.json`, `${blob}/info.json`, `${blob}/original`, `${blob}/original?raw`]) {
    const answer = await get(`/@fs${file}`);
    assert.equal(answer.status, 403, file);
    assert.ok(!answer.body.includes(MARK), file);
  }
});

test("nor anything else outside the web app and its packages", async () => {
  for (const file of ["package.json", "grant/build.gradle.kts", "api/build.gradle.kts", "scripts/dev.sh", "docs/architecture.md"]) {
    assert.equal((await get(`/@fs${REPO}/${file}`)).status, 403, file);
  }
});

test("the app itself and its packages are still served", async () => {
  assert.equal((await get("/")).status, 200);
  assert.equal((await get("/src/main.tsx")).status, 200);
  assert.equal((await get("/@vite/client")).status, 200);
  assert.equal((await get(`/@fs${REPO}/node_modules/react/package.json`)).status, 200);
});
