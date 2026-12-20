// The Archive's side of the run: its cookies, opened with the run's session secret as the api opens them
// (archive.api.auth.SealedCookie), and what neither server may ever log.
import { createDecipheriv, createHmac } from "node:crypto";
import { readFileSync } from "node:fs";
import path from "node:path";
import { STATE_DIR } from "./sites.ts";

export const STATE_COOKIE = "archive-signin";
export const SESSION_COOKIE = "archive-session";

const secret = (name: string) => readFileSync(path.join(STATE_DIR, name), "utf8").trim();

/** The Archive's client secret at TheWeb, which scripts/e2e-theweb.sh made for the run. */
export const clientSecret = () => secret("client-secret");

/** A sealed cookie's JSON: version 1, a 12-byte nonce, then AES-256-GCM under HMAC-SHA256(secret, purpose), the name as associated data. */
export function openCookie(value: string, purpose: "state" | "session", name: string): Record<string, unknown> {
  const bytes = Buffer.from(value, "base64url");
  if (bytes[0] !== 1) {
    throw new Error(`${name} isn't a version 1 sealed cookie.`);
  }
  const key = createHmac("sha256", Buffer.from(secret("session-secret"), "base64url"))
    .update(`archive-cookie-v1:${purpose}`)
    .digest();
  const decipher = createDecipheriv("aes-256-gcm", key, bytes.subarray(1, 13));
  decipher.setAAD(Buffer.concat([Buffer.from([1]), Buffer.from(name, "utf8")]));
  decipher.setAuthTag(bytes.subarray(-16));
  const plain = Buffer.concat([decipher.update(bytes.subarray(13, -16)), decipher.final()]);
  return JSON.parse(plain.toString("utf8")) as Record<string, unknown>;
}

/** What the run made that no log may hold, by kind: the script's secrets, and what the specs saw go by. */
export class NeverLogged {
  readonly values: { kind: string; value: string }[] = [];

  constructor() {
    // secrets: one per line, each tagged "<kind> <value>" by scripts/e2e-theweb.sh.
    for (const line of secret("secrets").split("\n")) {
      const [kind, value] = line.split(" ");
      if (kind && value) {
        this.add(kind, value);
      }
    }
  }

  /** Short values (a flag cookie's "true") would turn up in any log by chance; everything this run makes is longer. */
  add(kind: string, value: string | null | undefined): void {
    if (value && value.length >= 16) {
      this.values.push({ kind, value });
    }
  }

  /** Each kind found, and where; never the value. */
  foundIn(files: string[]): string[] {
    const found = new Set<string>();
    for (const file of files) {
      const text = readFileSync(file, "utf8");
      for (const { kind, value } of this.values) {
        if (text.includes(value)) {
          found.add(`${kind} in ${path.basename(file)}`);
        }
      }
    }
    return [...found].sort();
  }
}
