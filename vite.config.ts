import { existsSync, readFileSync, realpathSync } from "node:fs";
import path from "node:path";
import tailwindcss from "@tailwindcss/vite";
import react from "@vitejs/plugin-react";
import { defineConfig, type ProxyOptions } from "vite";
import { webSecurityHeaders } from "./web/csp.ts";

/** The settings the web takes from .env, as scripts/dev.sh gives them to it: never the api's secrets. */
const WEB_SETTINGS = ["HOST", "ARCHIVE_WEB_PORT", "ARCHIVE_API_PORT", "ARCHIVE_STORE_PORT", "ARCHIVE_STORE_URL"];

/**
 * The .env the api and store get through scripts/dev.sh, read by the same rule
 * (scripts/dev-lib.sh: KEY=VALUE lines, one pair of quotes dropped, nothing
 * run), so `npm run dev` alone matches their ports. The shell's env wins.
 * Not loaded into process.env: Vite hands process.env's VITE_ names to the app.
 */
function fileEnv(): Record<string, string> {
  if (process.env.ARCHIVE_SKIP_DOTENV) {
    return {};
  }
  let text: string;
  try {
    text = readFileSync(path.resolve(process.cwd(), ".env"), "utf8");
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === "ENOENT") {
      return {};
    }
    throw error;
  }
  const found: Record<string, string> = {};
  for (const line of text.split("\n")) {
    const match = line.replace(/\r$/, "").match(/^([A-Za-z_][A-Za-z0-9_]*)=(.*)$/);
    if (match?.[1] && WEB_SETTINGS.includes(match[1])) {
      const value = match[2] ?? "";
      found[match[1]] = /^(["']).*\1$/.test(value) && value.length >= 2 ? value.slice(1, -1) : value;
    }
  }
  return found;
}

const env: Record<string, string | undefined> = { ...fileEnv(), ...process.env };

function port(name: string, fallback: number): number {
  const value = env[name];
  const parsed = value ? Number(value) : fallback;
  if (!Number.isInteger(parsed) || parsed < 1 || parsed > 65535) {
    throw new Error(`${name} must be a TCP port.`);
  }
  return parsed;
}

function isLoopbackHost(address: string | undefined): boolean {
  const bare = address?.trim().toLowerCase().replace(/^\[(.*)\]$/, "$1") ?? "";
  return bare === "localhost" || bare === "::1" || /^127\.\d{1,3}\.\d{1,3}\.\d{1,3}$/.test(bare.replace(/^::ffff:/, ""));
}

const host = env.HOST?.trim() || "127.0.0.1";
const webPort = port("ARCHIVE_WEB_PORT", 4300);
const apiPort = port("ARCHIVE_API_PORT", 4301);
const storeUrl = env.ARCHIVE_STORE_URL?.trim() || `http://127.0.0.1:${port("ARCHIVE_STORE_PORT", 4302)}`;
const apiHost = host === "0.0.0.0" || host === "::" ? "127.0.0.1" : host;
const apiTarget = `http://${apiHost.includes(":") ? `[${apiHost}]` : apiHost}:${apiPort}`;

// Local sign-in trusts only requests straight from this machine, and the proxy connects from loopback.
// So keep the client's Host and mark requests from other machines, and the api refuses them.
// "start" rather than "proxyReq": the proxy skips proxyReq when the request carries Expect.
const apiProxy: ProxyOptions = {
  target: apiTarget,
  changeOrigin: false,
  configure: (proxy) => {
    proxy.on("start", (request) => {
      const peer = request.socket.remoteAddress;
      if (!isLoopbackHost(peer)) {
        request.headers["x-forwarded-for"] = peer ?? "unknown";
      }
    });
  },
};

// The dev server reads only the app and its packages: never the store's data dir (data/store by
// default), the rest of the repo or anything else on this machine.
const nodeModules = path.resolve("node_modules");
const servedDirs = [path.resolve("web"), nodeModules, existsSync(nodeModules) ? realpathSync(nodeModules) : nodeModules];

export default defineConfig({
  root: "web",
  plugins: [react(), tailwindcss()],
  build: {
    outDir: "../dist",
    emptyOutDir: true,
  },
  server: {
    host,
    port: webPort,
    strictPort: true,
    fs: { allow: servedDirs },
    proxy: { "/api": apiProxy },
    // Same-origin app: no page on another local port may read the api through Vite. Preview inherits both.
    cors: false,
  },
  // The built app under the deployed headers, so UI tests see the real CSP.
  preview: {
    host,
    port: webPort,
    strictPort: true,
    headers: webSecurityHeaders(storeUrl),
  },
});
