import assert from "node:assert/strict";
import { readdirSync, readFileSync } from "node:fs";
import path from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { webSecurityHeaders } from "../csp.js";

// vercel.json is what production serves. Its web headers are web/csp.ts's with no store, and it
// names no origin, so a store or tunnel host can't be committed there.

const REPO = fileURLToPath(new URL("../../", import.meta.url));

type Header = { key: string; value: string };
type HeaderRule = { source: string; headers: Header[] };
type Service = Record<string, unknown> & { headers?: HeaderRule[] };
type VercelConfig = {
  git?: unknown;
  headers?: HeaderRule[];
  rewrites?: unknown;
  services: Record<string, Service>;
};

const config = JSON.parse(readFileSync(path.join(REPO, "vercel.json"), "utf8")) as VercelConfig;
const web = config.services.web as Service;

test("the web's headers on every path are webSecurityHeaders(null), exactly", () => {
  const rules = web.headers ?? [];
  assert.deepEqual(
    rules.map((rule) => rule.source),
    ["/(.*)", "/assets/(.+)"],
  );
  const every = rules[0]?.headers ?? [];
  assert.deepEqual(Object.fromEntries(every.map((header) => [header.key, header.value])), webSecurityHeaders(null));
  assert.equal(every.length, Object.keys(webSecurityHeaders(null)).length);
  assert.deepEqual(rules[1]?.headers, [{ key: "Cache-Control", value: "public, max-age=31536000, immutable" }]);
});

test("no header names an origin: only 'self', 'none' and data: are sources", () => {
  const all = [...(config.headers ?? []), ...Object.values(config.services).flatMap((service) => service.headers ?? [])];
  for (const { key, value } of all.flatMap((rule) => rule.headers)) {
    if (key.toLowerCase() === "content-security-policy") {
      for (const directive of value.split(";")) {
        const [, ...sources] = directive.trim().split(/\s+/);
        for (const source of sources) {
          assert.ok(["'self'", "'none'", "data:"].includes(source), `${key}: ${directive.trim()}`);
        }
      }
    } else {
      assert.doesNotMatch(value, /:\/\/|[A-Za-z0-9-]\.[A-Za-z]/, key);
    }
  }
});

test("/api and /api/(.*) go to the api before the web's catch-all, and the web has no fallback page", () => {
  assert.deepEqual(Object.keys(config).sort(), ["$schema", "git", "rewrites", "services"]);
  assert.deepEqual(config.rewrites, [
    { source: "/api", destination: { service: "api" } },
    { source: "/api/(.*)", destination: { service: "api" } },
    { source: "/(.*)", destination: { service: "web" } },
  ]);
  assert.deepEqual(Object.keys(config.services).sort(), ["api", "web"]);
  assert.deepEqual(Object.keys(web).sort(), ["buildCommand", "framework", "headers", "installCommand", "outputDirectory", "root"]);
  assert.match(String(web.buildCommand), /^npm run build && bash scripts\/check-web-build\.sh dist$/);
  assert.equal(web.outputDirectory, "dist");
});

test("the api is api/Dockerfile on the Container runtime", () => {
  assert.deepEqual(config.services.api, { root: "./", runtime: "container", entrypoint: "api/Dockerfile" });
});

test("only main deploys, and Vercel's local folder stays out of git", () => {
  assert.deepEqual(config.git, { deploymentEnabled: { "**": false, main: true } });
  assert.ok(readFileSync(path.join(REPO, ".gitignore"), "utf8").split("\n").includes(".vercel/"));
});

test("the web build puts no setting in the app: web/src reads no import.meta.env", () => {
  // Vercel gives the web build every project setting, DATABASE_URL included.
  const src = path.join(REPO, "web/src");
  const files = (readdirSync(src, { recursive: true }) as string[]).filter((file) => /\.(ts|tsx)$/.test(file));
  assert.ok(files.length > 20, "found too few files");
  for (const file of files) {
    assert.doesNotMatch(readFileSync(path.join(src, file), "utf8"), /import\.meta\s*(\?\.|\.|\[)\s*["'`]?env\b/, file);
  }
  assert.doesNotMatch(readFileSync(path.join(REPO, "web/index.html"), "utf8"), /%[A-Z_]+%/);
  assert.doesNotMatch(readFileSync(path.join(REPO, "vite.config.ts"), "utf8"), /\b(define|envPrefix)\s*:/);
});
