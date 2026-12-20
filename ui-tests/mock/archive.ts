import type { Page, Request, Route } from "@playwright/test";
import type { ZodType } from "zod";
import type { Account } from "../../web/src/contract/accounts.ts";
import { MeResponse } from "../../web/src/contract/accounts.ts";
import {
  Asset,
  AssetListQuery,
  AssetListResponse,
  SetTagsRequest,
  UpdateAssetRequest,
  ViewGrantResponse,
} from "../../web/src/contract/assets.ts";
import { BlobInfo, type DerivativeState, type RenditionName } from "../../web/src/contract/blobs.ts";
import { errorBody, type ErrorCode } from "../../web/src/contract/errors.ts";
import {
  CreateFolderRequest,
  Folder,
  FolderListResponse,
  PUBLIC_ROOT_FOLDER_ID,
  SYSTEM_SUB,
  UpdateFolderRequest,
} from "../../web/src/contract/folders.ts";
import { type AcceptedMime, kindOfMime } from "../../web/src/contract/formats.ts";
import type { PartialDate } from "../../web/src/contract/partialDate.ts";
import { PeopleListResponse, type Person, personKey } from "../../web/src/contract/people.ts";
import { compareAssets, type SortableAsset, sortAssets } from "../../web/src/contract/sort.ts";
import { StatusResponse } from "../../web/src/contract/status.ts";
import { CreateUploadRequest, UploadGrantResponse } from "../../web/src/contract/uploads.ts";
import { storeUrl, webUrl } from "../ports.ts";
import { PDF, PNG, silentMp3 } from "./media.ts";

export const owner: Account = { sub: "test:owner", email: "owner@example.com", role: "owner" };
export const premium: Account = { sub: "test:premium", email: "premium@example.com", role: "premium" };

export const publicRoot: Folder = {
  id: PUBLIC_ROOT_FOLDER_ID,
  parentId: null,
  name: "Public",
  visibility: "public",
  ownerSub: SYSTEM_SUB,
  createdAt: "2026-01-01T00:00:00.000Z",
};

type StoredAsset = Asset & { blobId: string };
type Rendition = { mime: string; body: Buffer | "hold" };
/**
 * rangeBytes: at most this many bytes per answer, so the player asks again for
 * the rest. failRangesFrom: a range starting at or past it gets HTTP 502, as a
 * tunnel failing on a slow read would; failTimes: only that many do.
 * failWholeTimes: that many answers without a range (a picture's) get 503.
 */
type Serving = { rangeBytes?: number; failRangesFrom?: number; failTimes?: number; failWholeTimes?: number };
type MockBlob = { info: BlobInfo; renditions: Partial<Record<RenditionName, Rendition>>; serving: Serving };
type BlobOverrides = {
  info?: Partial<BlobInfo>;
  renditions?: Partial<Record<RenditionName, Rendition>>;
  serving?: Serving;
};
type PendingUpload = { request: CreateUploadRequest; account: Account; bytes: Buffer[]; offset: number; grant: string };
/**
 * ok: take it. drop: no answer, nothing kept. lost: kept, but no answer. slow:
 * take it after 1.5 s. hold: never answer (a PC that stopped mid-chunk).
 * too-big: over the store's own per-file cap. not-accepted: bytes of a type the store refuses.
 */
export type ChunkFault =
  | "ok"
  | "drop"
  | "lost"
  | "conflict"
  | "refuse"
  | "full"
  | "too-big"
  | "not-accepted"
  | "slow"
  | "hold";
type Failure = { method: string; path: RegExp; status: number; code: ErrorCode; message: string; times: number };
type Delay = { method: string; path: RegExp; ms: number };
type Hold = { method: string; path: RegExp; times: number };
type ApiCall = { route: Route; request: Request; url: URL; id: string; account: Account };

let ids = 5000;
export function newId(): string {
  ids += 1;
  return `00000000-0000-4000-8000-${String(ids).padStart(12, "0")}`;
}
let blobs = 0;
function newBlobId(): string {
  blobs += 1;
  return blobs.toString(16).padStart(32, "0");
}

/** Real bytes for a type. Videos are held (never answered): there's no tiny MP4 to hand. */
function bytesFor(mime: string): Rendition {
  if (mime.startsWith("image/")) {
    return { mime: "image/png", body: PNG };
  }
  if (mime.startsWith("audio/")) {
    return { mime: "audio/mpeg", body: silentMp3() };
  }
  if (mime.startsWith("video/")) {
    return { mime, body: "hold" };
  }
  return { mime: "application/pdf", body: PDF };
}

/**
 * The api and the store, as the browser sees them, from Playwright route
 * stubs. Answers are parsed with the shared schemas before they go out, so
 * the page is tested against the real contracts. Tests tweak the fields.
 */
export class MockArchive {
  account: Account | "signed-out" | "member" = owner;
  status: StatusResponse = { state: "on", checkedAt: new Date().toISOString(), maxAgeSeconds: 60 };
  folders: Folder[] = [publicRoot];
  assets = new Map<string, StoredAsset>();
  blobs = new Map<string, MockBlob>();
  people = new Map<string, Person>();
  uploads = new Map<string, PendingUpload>();
  storeOff = false;
  /** storeOff answers 502, as a tunnel does for a PC that is off, instead of refusing the connection. */
  storeOffBehindTunnel = false;
  chunkBytes = 1024;
  chunkFaults: ChunkFault[] = [];
  viewGrantTtlMs = 30 * 60 * 1000;
  /** The store refuses this many new rendition grants (each from then on), as if they ran out. */
  refuseRenditionGrants = 0;
  private refusedGrants = new Set<string>();
  /** capturedOn the store "reads" from the next completed upload. */
  nextCapturedOn: PartialDate | null = null;
  failures: Failure[] = [];
  delays: Delay[] = [];
  holds: Hold[] = [];
  /** Assets per page when the request names no limit (the api's default). */
  pageSize = 100;
  /** Every request: "api GET /api/folders", "store PATCH /uploads/<id>". */
  log: string[] = [];
  bodies: { route: string; body: unknown }[] = [];
  private grants = 0;

  folder(name: string, parentId: string | null = PUBLIC_ROOT_FOLDER_ID, extra: Partial<Folder> = {}): Folder {
    const folder = Folder.parse({
      id: newId(),
      parentId,
      name,
      visibility: "public",
      ownerSub: owner.sub,
      createdAt: "2026-01-02T00:00:00.000Z",
      ...extra,
    });
    this.folders.push(folder);
    return folder;
  }

  asset(name: string, extra: Partial<Asset> & { derivative?: DerivativeState } = {}, blob: BlobOverrides = {}): Asset {
    const mime: AcceptedMime = extra.mime ?? "image/jpeg";
    const kind = kindOfMime(mime);
    const blobId = newBlobId();
    const stored: StoredAsset = {
      ...Asset.parse({
        id: newId(),
        folderId: PUBLIC_ROOT_FOLDER_ID,
        name,
        kind,
        mime,
        size: 2_621_440,
        uploadedAt: "2026-03-01T09:30:00.000Z",
        uploaderSub: owner.sub,
        uploaderEmail: owner.email,
        capturedOn: null,
        capturedOnSource: null,
        people: [],
        derivative: "not-needed",
        ...extra,
      }),
      blobId,
    };
    this.assets.set(stored.id, stored);
    this.blobs.set(blobId, {
      serving: { ...blob.serving },
      info: {
        blobId,
        kind,
        mime,
        size: stored.size,
        capturedOn: stored.capturedOn,
        derivative: stored.derivative,
        renditions: { original: { mime, size: stored.size } },
        ...blob.info,
      },
      renditions: { ...blob.renditions },
    });
    return this.publicAsset(stored);
  }

  person(name: string): Person {
    const key = personKey(name);
    const existing = this.people.get(key);
    if (existing) {
      return existing;
    }
    const person = { id: newId(), name };
    this.people.set(key, person);
    return person;
  }

  blobOf(assetId: string): MockBlob {
    const stored = this.assets.get(assetId);
    const blob = stored ? this.blobs.get(stored.blobId) : undefined;
    if (!blob) {
      throw new Error(`no blob for ${assetId}`);
    }
    return blob;
  }

  fail(method: string, path: RegExp, status: number, code: ErrorCode, message: string, times = 1): void {
    this.failures.push({ method, path, status, code, message, times });
  }

  /** Matching api or store requests wait ms before they're answered. */
  delay(method: string, path: RegExp, ms: number): void {
    this.delays.push({ method, path, ms });
  }

  /** The next matching api or store requests are never answered, like a PC that stopped mid-answer. */
  hold(method: string, path: RegExp, times = 1): void {
    this.holds.push({ method, path, times });
  }

  /** Every view grant handed out so far stops working, as if they all ran out now. */
  expireViewGrants(): void {
    for (let grant = 1; grant <= this.grants; grant += 1) {
      for (const stored of this.assets.values()) {
        this.refusedGrants.add(`view.${stored.id}.${grant}`);
      }
    }
  }

  count(entry: string | RegExp): number {
    return this.log.filter((line) => (typeof entry === "string" ? line === entry : entry.test(line))).length;
  }

  async install(page: Page): Promise<void> {
    await page.route(`${webUrl}/api/**`, (route, request) => this.handle(route, request, "api"));
    await page.route(`${storeUrl}/**`, (route, request) => this.handle(route, request, "store"));
  }

  private publicAsset(stored: StoredAsset): Asset {
    const { blobId: _blobId, ...asset } = stored;
    return Asset.parse(asset);
  }

  private async handle(route: Route, request: Request, side: "api" | "store"): Promise<void> {
    const url = new URL(request.url());
    const method = request.method();
    this.log.push(`${side} ${method} ${url.pathname}`);
    const hold = this.holds.find((entry) => entry.method === method && entry.path.test(url.pathname));
    if (hold) {
      hold.times -= 1;
      if (hold.times <= 0) {
        this.holds.splice(this.holds.indexOf(hold), 1);
      }
      return;
    }
    const delay = this.delays.find((entry) => entry.method === method && entry.path.test(url.pathname));
    if (delay) {
      await new Promise((resolve) => setTimeout(resolve, delay.ms));
    }
    if (side === "store") {
      if (this.storeOff && this.storeOffBehindTunnel) {
        await route.fulfill({ status: 502, contentType: "text/plain", headers: this.cors(), body: "Bad gateway" });
        return;
      }
      if (this.storeOff) {
        await route.abort("connectionrefused");
        return;
      }
      await this.handleStore(route, request, url, method);
      return;
    }
    const failure = this.failures.find((entry) => entry.method === method && entry.path.test(url.pathname));
    if (failure) {
      failure.times -= 1;
      if (failure.times <= 0) {
        this.failures.splice(this.failures.indexOf(failure), 1);
      }
      await this.error(route, failure.status, failure.code, failure.message);
      return;
    }
    await this.handleApi(route, request, url, method);
  }

  private async json(route: Route, schema: ZodType | null, value: unknown, status = 200): Promise<void> {
    const body = schema ? schema.parse(value) : value;
    await route.fulfill({ status, contentType: "application/json", body: JSON.stringify(body) });
  }

  private async error(route: Route, status: number, code: ErrorCode, message: string, headers = {}): Promise<void> {
    await route.fulfill({
      status,
      contentType: "application/json",
      headers: { ...headers, ...this.cors() },
      body: JSON.stringify(errorBody(code, message)),
    });
  }

  private cors(): Record<string, string> {
    return {
      "Access-Control-Allow-Origin": webUrl,
      "Access-Control-Expose-Headers": "Upload-Offset, Upload-Length",
    };
  }

  private body(request: Request, route: string): unknown {
    const text = request.postData();
    const body = text ? JSON.parse(text) : undefined;
    this.bodies.push({ route, body });
    return body;
  }

  private async handleApi(route: Route, request: Request, url: URL, method: string): Promise<void> {
    const path = url.pathname;
    // The sign-in routes take anyone: start sends the page on, as the api does without OIDC; sign-out needs the Origin.
    if (method === "GET" && path === "/api/auth/sign-in") {
      await route.fulfill({ status: 303, headers: { Location: "/#sign-in=unavailable" } });
      return;
    }
    if (method === "POST" && path === "/api/auth/sign-out") {
      if ((await request.allHeaders()).origin !== webUrl) {
        await this.error(route, 403, "origin_refused", "This request must come from the Archive app.");
        return;
      }
      this.account = "signed-out";
      await route.fulfill({ status: 204 });
      return;
    }
    // Like the api: status, too, needs an admitted account.
    if (this.account === "signed-out") {
      await this.error(route, 401, "unauthenticated", "Sign in to use Archive.");
      return;
    }
    if (this.account === "member") {
      await this.error(route, 403, "forbidden", "Archive is for owner and premium accounts.");
      return;
    }
    if (method === "GET" && path === "/api/status") {
      await this.json(route, StatusResponse, this.status);
      return;
    }
    if (method !== "GET" && (await request.allHeaders()).origin !== webUrl) {
      await this.error(route, 403, "origin_refused", "This request must come from the Archive app.");
      return;
    }
    for (const [routeMethod, pattern, handler] of this.apiRoutes) {
      const match = method === routeMethod ? path.match(pattern) : null;
      if (match) {
        await handler({ route, request, url, id: match[1] ?? "", account: this.account });
        return;
      }
    }
    await this.error(route, 404, "not_found", "Not found.");
  }

  private notFound(route: Route): Promise<void> {
    return this.error(route, 404, "not_found", "Not found.");
  }

  private readonly apiRoutes: [string, RegExp, (call: ApiCall) => Promise<void>][] = [
    ["GET", /^\/api\/me$/, ({ route, account }) => this.json(route, MeResponse, { account })],
    ["GET", /^\/api\/folders$/, ({ route }) => this.json(route, FolderListResponse, { folders: this.folders })],
    [
      "POST",
      /^\/api\/folders$/,
      async ({ route, request, account }) => {
        const body = CreateFolderRequest.parse(this.body(request, "createFolder"));
        const taken = this.folders.some(
          (f) => f.parentId === body.parentId && f.name.toLowerCase() === body.name.toLowerCase(),
        );
        if (taken) {
          await this.error(route, 409, "conflict", "A folder with that name is already here.");
          return;
        }
        const folder = this.folder(body.name, body.parentId, { ownerSub: account.sub, visibility: body.visibility });
        await this.json(route, Folder, folder, 201);
      },
    ],
    [
      "PATCH",
      /^\/api\/folders\/([^/]+)$/,
      async ({ route, request, id }) => {
        const body = UpdateFolderRequest.parse(this.body(request, "updateFolder"));
        const folder = this.folders.find((f) => f.id === id);
        if (!folder) {
          await this.notFound(route);
          return;
        }
        Object.assign(folder, body.name ? { name: body.name } : {}, body.parentId ? { parentId: body.parentId } : {});
        await this.json(route, Folder, folder);
      },
    ],
    [
      "DELETE",
      /^\/api\/folders\/([^/]+)$/,
      async ({ route, id }) => {
        if (this.folders.some((f) => f.parentId === id) || [...this.assets.values()].some((a) => a.folderId === id)) {
          await this.error(route, 409, "conflict", "Only empty folders can be deleted.");
          return;
        }
        this.folders = this.folders.filter((f) => f.id !== id);
        await route.fulfill({ status: 204 });
      },
    ],
    [
      "GET",
      /^\/api\/folders\/([^/]+)\/assets$/,
      async ({ route, url, id }) => {
        const folder = this.folders.find((f) => f.id === id);
        if (!folder) {
          await this.notFound(route);
          return;
        }
        const query = AssetListQuery.parse({ limit: this.pageSize, ...Object.fromEntries(url.searchParams) });
        const after: SortableAsset | null = query.cursor ? JSON.parse(Buffer.from(query.cursor, "base64url").toString()) : null;
        const sorted = sortAssets([...this.assets.values()].filter((a) => a.folderId === folder.id));
        const rest = after ? sorted.filter((a) => compareAssets(a, after) > 0) : sorted;
        const page = rest.slice(0, query.limit);
        const last = page.at(-1);
        const nextCursor =
          rest.length > page.length && last
            ? Buffer.from(
                JSON.stringify({ id: last.id, name: last.name, uploadedAt: last.uploadedAt, capturedOn: last.capturedOn }),
              ).toString("base64url")
            : null;
        await this.json(route, AssetListResponse, { folder, assets: page.map((a) => this.publicAsset(a)), nextCursor });
      },
    ],
    ["GET", /^\/api\/assets\/([^/]+)$/, ({ route, request, id }) => this.assetRoute(route, request, "GET", id)],
    ["PATCH", /^\/api\/assets\/([^/]+)$/, ({ route, request, id }) => this.assetRoute(route, request, "PATCH", id)],
    ["DELETE", /^\/api\/assets\/([^/]+)$/, ({ route, request, id }) => this.assetRoute(route, request, "DELETE", id)],
    [
      "POST",
      /^\/api\/assets\/([^/]+)\/view$/,
      async ({ route, id }) => {
        const stored = this.assets.get(id);
        if (!stored) {
          await this.notFound(route);
          return;
        }
        this.grants += 1;
        await this.json(route, ViewGrantResponse, {
          assetId: stored.id,
          blobId: stored.blobId,
          storeUrl,
          grant: `view.${stored.id}.${this.grants}`,
          expiresAt: new Date(Date.now() + this.viewGrantTtlMs).toISOString(),
        });
      },
    ],
    [
      "PUT",
      /^\/api\/assets\/([^/]+)\/tags$/,
      async ({ route, request, id }) => {
        const stored = this.assets.get(id);
        if (!stored) {
          await this.notFound(route);
          return;
        }
        const body = SetTagsRequest.parse(this.body(request, "setTags"));
        stored.capturedOn = body.capturedOn;
        stored.capturedOnSource = body.capturedOn ? "user" : null;
        stored.people = body.people.map((name) => this.person(name));
        await this.json(route, Asset, this.publicAsset(stored));
      },
    ],
    [
      "GET",
      /^\/api\/people$/,
      ({ route, url }) => {
        const q = personKey(url.searchParams.get("q") ?? "");
        const limit = Number(url.searchParams.get("limit") ?? 20);
        const tagged = new Set([...this.assets.values()].flatMap((a) => a.people.map((p) => p.id)));
        const people = [...this.people.entries()]
          .filter(([key, person]) => key.startsWith(q) && tagged.has(person.id))
          .map(([, person]) => person)
          .slice(0, limit);
        return this.json(route, PeopleListResponse, { people });
      },
    ],
    [
      "POST",
      /^\/api\/uploads$/,
      ({ route, request, account }) => {
        const body = CreateUploadRequest.parse(this.body(request, "createUpload"));
        const id = newId();
        this.uploads.set(id, { request: body, account, bytes: [], offset: 0, grant: "" });
        return this.json(route, UploadGrantResponse, this.uploadGrant(id), 201);
      },
    ],
    [
      "POST",
      /^\/api\/uploads\/([^/]+)\/grant$/,
      ({ route, id }) =>
        this.uploads.has(id) ? this.json(route, UploadGrantResponse, this.uploadGrant(id)) : this.notFound(route),
    ],
    ["POST", /^\/api\/uploads\/([^/]+)\/complete$/, ({ route, id }) => this.complete(route, id)],
    [
      "DELETE",
      /^\/api\/uploads\/([^/]+)$/,
      async ({ route, id }) => {
        this.uploads.delete(id);
        await route.fulfill({ status: 204 });
      },
    ],
  ];

  private async assetRoute(route: Route, request: Request, method: string, id: string): Promise<void> {
    const stored = this.assets.get(id);
    if (!stored) {
      await this.notFound(route);
      return;
    }
    if (method === "GET") {
      await this.json(route, Asset, this.publicAsset(stored));
    } else if (method === "PATCH") {
      const body = UpdateAssetRequest.parse(this.body(request, "updateAsset"));
      Object.assign(stored, body.name ? { name: body.name } : {}, body.folderId ? { folderId: body.folderId } : {});
      await this.json(route, Asset, this.publicAsset(stored));
    } else {
      this.assets.delete(id);
      await route.fulfill({ status: 204 });
    }
  }

  private uploadGrant(uploadId: string): UploadGrantResponse {
    const upload = this.uploads.get(uploadId);
    if (!upload) {
      throw new Error("no upload");
    }
    this.grants += 1;
    upload.grant = `upload.${uploadId}.${this.grants}`;
    return {
      upload: {
        id: uploadId,
        folderId: upload.request.folderId,
        name: upload.request.name,
        size: upload.request.size,
        mime: upload.request.mime,
        status: "pending",
        createdAt: new Date().toISOString(),
        expiresAt: new Date(Date.now() + 86_400_000).toISOString(),
        assetId: null,
      },
      storeUrl,
      grant: upload.grant,
      grantExpiresAt: new Date(Date.now() + 3_600_000).toISOString(),
      chunkBytes: this.chunkBytes,
    };
  }

  private async complete(route: Route, uploadId: string): Promise<void> {
    const upload = this.uploads.get(uploadId);
    if (!upload) {
      await this.error(route, 404, "not_found", "Not found.");
      return;
    }
    if (upload.offset !== upload.request.size) {
      await this.error(route, 409, "conflict", "The upload isn't finished.");
      return;
    }
    this.uploads.delete(uploadId);
    const created = this.asset(upload.request.name, {
      folderId: upload.request.folderId,
      mime: upload.request.mime,
      size: upload.request.size,
      uploadedAt: new Date().toISOString(),
      uploaderSub: upload.account.sub,
      uploaderEmail: upload.account.email,
      capturedOn: this.nextCapturedOn,
      capturedOnSource: this.nextCapturedOn ? "file" : null,
    });
    this.nextCapturedOn = null;
    await this.json(route, Asset, created, 201);
  }

  private async handleStore(route: Route, request: Request, url: URL, method: string): Promise<void> {
    const headers = await request.allHeaders();
    const bearer = headers.authorization?.replace(/^Bearer /, "") ?? null;
    let m = url.pathname.match(/^\/uploads\/([^/]+)$/);
    if (m) {
      await this.storeUpload(route, request, method, m[1] ?? "", bearer, headers);
      return;
    }
    m = url.pathname.match(/^\/blobs\/([0-9a-f]{32})(?:\/(original|display|poster))?$/);
    const blob = m ? this.blobs.get(m[1] ?? "") : undefined;
    const stored = m ? [...this.assets.values()].find((a) => a.blobId === m?.[1]) : undefined;
    if (!m || !blob || !stored || method !== "GET") {
      await this.error(route, 404, "not_found", "Not found.");
      return;
    }
    const grant = m[2] ? (bearer ?? url.searchParams.get("grant")) : bearer;
    if (m[2] && grant && this.refuseRenditionGrants > 0 && !this.refusedGrants.has(grant)) {
      this.refuseRenditionGrants -= 1;
      this.refusedGrants.add(grant);
    }
    if (!grant?.startsWith(`view.${stored.id}.`) || this.refusedGrants.has(grant)) {
      await this.error(route, 401, "grant_refused", "That grant isn't valid.");
      return;
    }
    if (!m[2]) {
      await route.fulfill({
        status: 200,
        contentType: "application/json",
        headers: this.cors(),
        body: JSON.stringify(BlobInfo.parse(blob.info)),
      });
      return;
    }
    const name = m[2] as RenditionName;
    const listed = blob.info.renditions[name];
    const rendition = blob.renditions[name] ?? (listed ? bytesFor(listed.mime) : undefined);
    if (!rendition) {
      await this.error(route, 404, "not_found", "Not found.");
      return;
    }
    if (rendition.body === "hold") {
      return;
    }
    await this.fulfillBytes(route, rendition.mime, rendition.body, headers.range, blob.serving);
  }

  private async fulfillBytes(
    route: Route,
    mime: string,
    body: Buffer,
    range: string | undefined,
    serving: Serving,
  ): Promise<void> {
    const headers = { ...this.cors(), "Accept-Ranges": "bytes", "Cache-Control": "no-store" };
    const match = range?.match(/^bytes=(\d+)-(\d*)$/);
    if (!match && serving.failWholeTimes) {
      serving.failWholeTimes -= 1;
      await this.error(route, 503, "store_unavailable", "The store couldn't read this file; try again later.");
      return;
    }
    if (!match) {
      await route.fulfill({ status: 200, contentType: mime, headers, body });
      return;
    }
    const start = Number(match[1]);
    if (serving.failRangesFrom !== undefined && start >= serving.failRangesFrom && serving.failTimes !== 0) {
      if (serving.failTimes !== undefined) {
        serving.failTimes -= 1;
      }
      await route.fulfill({ status: 502, contentType: "text/plain", headers: this.cors(), body: "Bad gateway" });
      return;
    }
    const asked = match[2] ? Math.min(Number(match[2]), body.length - 1) : body.length - 1;
    const end = serving.rangeBytes ? Math.min(asked, start + serving.rangeBytes - 1) : asked;
    await route.fulfill({
      status: 206,
      contentType: mime,
      headers: { ...headers, "Content-Range": `bytes ${start}-${end}/${body.length}` },
      body: body.subarray(start, end + 1),
    });
  }

  private async storeUpload(
    route: Route,
    request: Request,
    method: string,
    uploadId: string,
    bearer: string | null,
    headers: Record<string, string>,
  ): Promise<void> {
    const upload = this.uploads.get(uploadId);
    if (!upload || bearer !== upload.grant) {
      await this.error(route, 401, "grant_refused", "That grant isn't valid.");
      return;
    }
    const offsetHeaders = () => ({ ...this.cors(), "Upload-Offset": String(upload.offset) });
    if (method === "HEAD") {
      await route.fulfill({
        status: 200,
        headers: { ...offsetHeaders(), "Upload-Length": String(upload.request.size) },
      });
      return;
    }
    if (method === "DELETE") {
      this.uploads.delete(uploadId);
      await route.fulfill({ status: 204, headers: this.cors() });
      return;
    }
    if (method !== "PATCH") {
      await this.error(route, 404, "not_found", "Not found.");
      return;
    }
    const fault = this.chunkFaults.shift() ?? "ok";
    if (fault === "hold") {
      return;
    }
    const chunk = request.postDataBuffer() ?? Buffer.alloc(0);
    if (fault === "slow") {
      await new Promise((resolve) => setTimeout(resolve, 1500));
      if (!this.uploads.has(uploadId)) {
        await route.abort().catch(() => {});
        return;
      }
    }
    if (fault === "drop") {
      await route.abort("connectionreset");
      return;
    }
    if (fault === "refuse") {
      upload.grant = "refused";
      await this.error(route, 401, "grant_refused", "That grant ran out.");
      return;
    }
    if (fault === "full") {
      await this.error(route, 507, "quota_exceeded", "The archive is full.");
      return;
    }
    if (fault === "too-big") {
      await this.error(route, 413, "payload_too_large", "This file is 25 MB; the limit is 20 MB per file.");
      return;
    }
    if (fault === "not-accepted") {
      await this.error(route, 415, "unsupported_type", "This type of file isn't accepted.");
      return;
    }
    if (fault === "conflict" || Number(headers["upload-offset"]) !== upload.offset) {
      await this.error(route, 409, "conflict", "Wrong offset.", { "Upload-Offset": String(upload.offset) });
      return;
    }
    if (headers["content-type"] !== "application/offset+octet-stream") {
      await this.error(route, 400, "invalid_request", "Wrong content type.");
      return;
    }
    upload.bytes.push(chunk);
    upload.offset += chunk.length;
    if (fault === "lost") {
      await route.abort("connectionreset");
      return;
    }
    await route.fulfill({ status: 204, headers: offsetHeaders() });
  }
}
