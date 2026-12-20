import assert from "node:assert/strict";
import { test } from "node:test";
import type { ViewGrantResponse } from "../src/contract/assets.js";
import { RequestError } from "../src/lib/requestError.js";
import { fetchBlobInfo, fetchUploadOffset, readRenditionAt } from "../src/store/client.js";
import { BLOB_ID, blobInfo, uuid } from "./fixtures.js";

const view: ViewGrantResponse = {
  assetId: uuid(),
  blobId: BLOB_ID,
  storeUrl: "https://store.example.com/base",
  grant: "view-grant",
  expiresAt: "2026-12-17T10:30:00.000Z",
};

test("blob info goes to the store with the grant as a bearer token and no cookies", async () => {
  const calls: { url: string; init: RequestInit }[] = [];
  const fetcher = (async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ url: String(input), init: init ?? {} });
    return new Response(JSON.stringify(blobInfo()), { status: 200 });
  }) as typeof fetch;
  assert.deepEqual(await fetchBlobInfo(view, undefined, fetcher), blobInfo());
  assert.equal(calls[0]?.url, `https://store.example.com/base/blobs/${BLOB_ID}`);
  const headers = calls[0]?.init.headers as Record<string, string> | undefined;
  assert.equal(headers?.Authorization, "Bearer view-grant");
  assert.equal(calls[0]?.init.credentials, "omit");
  assert.equal(calls[0]?.init.cache, "no-store");
});

test("blob info for another blob, or a refused grant, is an error", async () => {
  const other = (async () =>
    new Response(JSON.stringify(blobInfo({ blobId: "f".repeat(32) })), { status: 200 })) as typeof fetch;
  await assert.rejects(fetchBlobInfo(view, undefined, other), (error: unknown) => {
    return error instanceof RequestError && error.code === "bad_response";
  });
  const refused = (async () =>
    new Response(JSON.stringify({ error: { code: "grant_refused", message: "Expired." } }), { status: 401 })) as typeof fetch;
  await assert.rejects(fetchBlobInfo(view, undefined, refused), (error: unknown) => {
    return error instanceof RequestError && error.source === "store" && error.code === "grant_refused";
  });
  const off = (async () => {
    throw new TypeError("Failed to fetch");
  }) as typeof fetch;
  await assert.rejects(fetchBlobInfo(view, undefined, off), (error: unknown) => {
    return error instanceof RequestError && error.source === "store" && error.code === "network";
  });
});

test("reading a rendition asks for a few bytes from the offset, with the grant as a bearer token", async () => {
  const calls: { url: string; init: RequestInit }[] = [];
  const fetcher = (async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ url: String(input), init: init ?? {} });
    return new Response(new Uint8Array(1024), { status: 206 });
  }) as typeof fetch;
  await readRenditionAt(view, "display", 4096, undefined, fetcher);
  assert.equal(calls[0]?.url, `https://store.example.com/base/blobs/${BLOB_ID}/display`);
  const headers = calls[0]?.init.headers as Record<string, string> | undefined;
  assert.equal(headers?.Authorization, "Bearer view-grant");
  assert.equal(headers?.Range, "bytes=4096-5119");
  assert.equal(calls[0]?.init.credentials, "omit");
});

test("bytes the store can't send are an error that says why", async () => {
  const tunnel = (async () => new Response("Bad gateway", { status: 502 })) as typeof fetch;
  await assert.rejects(readRenditionAt(view, "original", 0, undefined, tunnel), (error: unknown) => {
    return error instanceof RequestError && error.code === "store_unavailable";
  });
  const missing = (async () =>
    new Response(JSON.stringify({ error: { code: "not_found", message: "Not found." } }), { status: 404 })) as typeof fetch;
  await assert.rejects(readRenditionAt(view, "original", 0, undefined, missing), (error: unknown) => {
    return error instanceof RequestError && error.code === "not_found";
  });
  const broken = (async () =>
    new Response(new ReadableStream({ pull: (controller) => controller.error(new TypeError("network error")) }), {
      status: 206,
    })) as typeof fetch;
  await assert.rejects(readRenditionAt(view, "original", 0, undefined, broken), (error: unknown) => {
    return error instanceof RequestError && error.code === "network";
  });
});

test("the upload offset comes from the Upload-Offset header of a HEAD", async () => {
  const target = { storeUrl: "http://127.0.0.1:4312", uploadId: uuid(), grant: "upload-grant" };
  let method = "";
  const fetcher = (async (_input: RequestInfo | URL, init?: RequestInit) => {
    method = String(init?.method);
    return new Response(null, { status: 200, headers: { "Upload-Offset": "4096", "Upload-Length": "9000" } });
  }) as typeof fetch;
  assert.equal(await fetchUploadOffset(target, new AbortController().signal, fetcher), 4096);
  assert.equal(method, "HEAD");
  const missing = (async () => new Response(null, { status: 200 })) as typeof fetch;
  await assert.rejects(fetchUploadOffset(target, new AbortController().signal, missing));
});
