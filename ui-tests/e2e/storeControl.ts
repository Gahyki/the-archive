// The e2e run's store, started by Playwright. It runs the real Kotlin store (its jar) as a child, so
// the end-to-end specs can stop and start it for real, and it puts a counting relay in front of it for
// the api, so they can tell how often the api checked the PC. Everything binds 127.0.0.1.
import { type ChildProcess, spawn } from "node:child_process";
import http from "node:http";
import { storeControlPort, storePort, storeProxyPort } from "../ports.ts";

const HOST = "127.0.0.1";

// As on the PC: the store gets none of the api's secrets, nor the database's password (scripts/ui.sh keeps that to docker).
for (const name of [
  "DATABASE_URL",
  "ARCHIVE_GRANT_PRIVATE_KEY",
  "ARCHIVE_DEV_ACCOUNT",
  "ARCHIVE_OIDC_CLIENT_SECRET",
  "ARCHIVE_SESSION_SECRET",
  "POSTGRES_PASSWORD",
]) {
  if (process.env[name]) {
    throw new Error(`The e2e store's env holds ${name}.`);
  }
}
const STORE_JAR = "store/build/libs/archive-store.jar";
const healthChecks: string[] = [];
let store: ChildProcess | null = null;

async function storeAnswers(): Promise<boolean> {
  try {
    return (await fetch(`http://${HOST}:${storePort}/health`, { signal: AbortSignal.timeout(1000) })).ok;
  } catch {
    return false;
  }
}

async function startStore(): Promise<void> {
  if (store) {
    return;
  }
  const child = spawn("java", ["-jar", STORE_JAR], { stdio: "inherit", env: process.env });
  store = child;
  child.once("exit", () => {
    if (store === child) {
      store = null;
    }
  });
  const deadline = Date.now() + 60_000;
  while (!(await storeAnswers())) {
    if (Date.now() > deadline || store !== child) {
      throw new Error("The store didn't start.");
    }
    await new Promise((resolve) => setTimeout(resolve, 200));
  }
}

async function stopStore(): Promise<void> {
  const child = store;
  if (!child) {
    return;
  }
  const exited = new Promise((resolve) => child.once("exit", resolve));
  child.kill("SIGTERM");
  const force = setTimeout(() => child.kill("SIGKILL"), 10_000);
  await exited;
  clearTimeout(force);
}

// The api's way to the store. A store that is down gets a 502, as a tunnel answers for a PC that is off.
// (Not a dropped connection: the JDK's client sends a GET again once when a connection closes before any
// answer, so the relay would count that one check twice.)
const relay = http.createServer((request, response) => {
  if (request.method === "GET" && request.url === "/health") {
    healthChecks.push(new Date().toISOString());
  }
  const upstream = http.request(
    { host: HOST, port: storePort, method: request.method, path: request.url, headers: request.headers },
    (answer) => {
      response.writeHead(answer.statusCode ?? 502, answer.headers);
      answer.pipe(response);
    },
  );
  upstream.on("error", () => {
    if (response.headersSent) {
      response.destroy();
    } else {
      response.writeHead(502, { "content-type": "text/plain" });
      response.end("The origin is unreachable.");
    }
  });
  request.pipe(upstream);
});

const control = http.createServer((request, response) => {
  const done = (status: number, body?: unknown) => {
    response.writeHead(status, { "content-type": "application/json" });
    response.end(body === undefined ? undefined : JSON.stringify(body));
  };
  const route = `${request.method} ${request.url}`;
  const work =
    route === "GET /health-checks"
      ? Promise.resolve({ times: healthChecks })
      : route === "POST /stop"
        ? stopStore()
        : route === "POST /start"
          ? startStore()
          : null;
  if (!work) {
    done(404);
    return;
  }
  work.then(
    (body) => done(body === undefined ? 204 : 200, body ?? undefined),
    () => done(500, { error: "the store didn't change state" }),
  );
});

for (const signal of ["SIGINT", "SIGTERM"] as const) {
  process.once(signal, () => {
    relay.close();
    control.close();
    void stopStore().finally(() => process.exit(0));
  });
}

relay.listen(storeProxyPort, HOST);
control.listen(storeControlPort, HOST);
await startStore();
