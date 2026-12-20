import { type ChildProcess, spawn } from "node:child_process";
import { API_COMMAND, storeUrl } from "../ports.ts";

/** An extra api and web pair on loopback, for one account setting (a member, or no local sign-in). */
export type ExtraSite = { webUrl: string; apiUrl: string; stop: () => Promise<void> };

async function answers(url: string): Promise<boolean> {
  try {
    await fetch(url, { signal: AbortSignal.timeout(1000) });
    return true;
  } catch {
    return false;
  }
}

async function waitFor(url: string, child: ChildProcess, output: string[]): Promise<void> {
  const deadline = Date.now() + 90_000;
  // Its own server, not one left on the port: a child that exited (port in use) fails the wait.
  while (!(await answers(url)) || child.exitCode !== null) {
    if (child.exitCode !== null || Date.now() > deadline) {
      throw new Error(`${url} didn't start:\n${output.join("").slice(-4000)}`);
    }
    await new Promise((resolve) => setTimeout(resolve, 200));
  }
}

function start(command: string, args: string[], env: NodeJS.ProcessEnv, output: string[]): ChildProcess {
  const child = spawn(command, args, { env, stdio: ["ignore", "pipe", "pipe"] });
  child.stdout?.on("data", (chunk: Buffer) => output.push(chunk.toString()));
  child.stderr?.on("data", (chunk: Buffer) => output.push(chunk.toString()));
  return child;
}

async function stop(child: ChildProcess): Promise<void> {
  if (child.exitCode !== null || child.signalCode !== null) {
    return;
  }
  const exited = new Promise((resolve) => child.once("exit", resolve));
  child.kill("SIGKILL");
  await exited;
}

/**
 * Starts the api (its jar, or its native image) with ARCHIVE_DEV_ACCOUNT set to `devAccount` (empty: no
 * local sign-in) and a `vite preview` of the built app whose /api goes to it.
 * Uses the run's Postgres, store and grant key; needs `dist/` (the main web
 * server builds it).
 */
export async function startExtraSite(devAccount: string, apiPort: number, webPort: number): Promise<ExtraSite> {
  const webUrl = `http://127.0.0.1:${webPort}`;
  const apiUrl = `http://127.0.0.1:${apiPort}`;
  const env: NodeJS.ProcessEnv = {
    ...process.env,
    HOST: "127.0.0.1",
    ARCHIVE_SKIP_DOTENV: "1",
    ARCHIVE_DEV_ACCOUNT: devAccount,
    ARCHIVE_API_PORT: String(apiPort),
    ARCHIVE_WEB_PORT: String(webPort),
    ARCHIVE_STORE_URL: storeUrl,
    ARCHIVE_STORE_INTERNAL_URL: storeUrl,
    ARCHIVE_WEB_ORIGINS: webUrl,
    ARCHIVE_STORE_DATA_DIR: "",
  };
  const webEnv: NodeJS.ProcessEnv = {
    ...env,
    DATABASE_URL: "",
    ARCHIVE_GRANT_PRIVATE_KEY: "",
    ARCHIVE_DEV_ACCOUNT: "",
    ARCHIVE_OIDC_CLIENT_SECRET: "",
    ARCHIVE_SESSION_SECRET: "",
  };
  const output: string[] = [];
  const [command = "java", ...args] = API_COMMAND;
  const api = start(command, args, env, output);
  const web = start(
    process.execPath,
    // --bypass-lock: the run's own preview of this project is already up, on another port.
    ["node_modules/vite/bin/vite.js", "preview", "--host", "127.0.0.1", "--port", String(webPort), "--strictPort", "--bypass-lock"],
    webEnv,
    output,
  );
  const stopBoth = async () => {
    await Promise.all([stop(api), stop(web)]);
  };
  try {
    await waitFor(`${apiUrl}/api/health`, api, output);
    await waitFor(webUrl, web, output);
  } catch (error) {
    await stopBoth();
    throw error;
  }
  return { webUrl, apiUrl, stop: stopBoth };
}
