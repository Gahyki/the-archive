import { createPrivateKey, generateKeyPairSync, type KeyObject, randomBytes, sign } from "node:crypto";

// Grants the way the api signs them (grant/: a compact JWS, alg EdDSA, Ed25519), made here so the
// specs can show the store refuses ones the api would never give: signed with another key, or expired.

/** The view grant's lifetime (archive.grant.GrantAction.VIEW). */
export const VIEW_TTL_SECONDS = 30 * 60;

/** The run's api key (scripts/ui.sh exports it); null without one. */
export function apiKey(): KeyObject | null {
  const pem = process.env.ARCHIVE_GRANT_PRIVATE_KEY?.replaceAll("\\n", "\n").trim();
  return pem ? createPrivateKey(pem) : null;
}

/** A key the store has never seen. */
export function otherKey(): KeyObject {
  return generateKeyPairSync("ed25519").privateKey;
}

const base64url = (bytes: Buffer) => bytes.toString("base64url");

export type ViewClaims = { assetId: string; blobId: string; filename: string };

/** A view grant issued at `iat` (epoch seconds) that lives VIEW_TTL_SECONDS. */
export function viewGrant(key: KeyObject, claims: ViewClaims, iat = Math.floor(Date.now() / 1000)): string {
  const header = base64url(Buffer.from(JSON.stringify({ alg: "EdDSA" })));
  const payload = base64url(
    Buffer.from(
      JSON.stringify({
        iss: "archive-api",
        aud: "archive-store",
        sub: "e2e:owner",
        jti: randomBytes(16).toString("base64url"),
        iat,
        exp: iat + VIEW_TTL_SECONDS,
        act: "view",
        ...claims,
      }),
    ),
  );
  const signature = sign(null, Buffer.from(`${header}.${payload}`), key);
  return `${header}.${payload}.${base64url(signature)}`;
}
