import assert from "node:assert/strict";
import { test } from "node:test";
import { createArchiveApi } from "../src/api/client.js";
import { RequestError } from "../src/lib/requestError.js";
import { asset, publicRoot, uuid } from "./fixtures.js";

type Call = { url: string; init: RequestInit };

function fakeFetch(respond: (call: Call) => Response | Promise<Response>) {
  const calls: Call[] = [];
  const fetcher = (async (input: RequestInfo | URL, init?: RequestInit) => {
    const call = { url: String(input), init: init ?? {} };
    calls.push(call);
    return respond(call);
  }) as typeof fetch;
  return { fetcher, calls };
}

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });
}

test("answers are checked against the shared response schema; a further page sends its cursor", async () => {
  const listing = { folder: publicRoot, assets: [asset("a.jpg")], nextCursor: "page-2" };
  const { fetcher, calls } = fakeFetch(() => json(listing));
  const api = createArchiveApi({ fetch: fetcher });
  assert.deepEqual(await api.listAssets(publicRoot.id, {}), listing);
  assert.equal(calls[0]?.url, `/api/folders/${publicRoot.id}/assets`);
  assert.equal(calls[0]?.init.method, "GET");
  assert.equal(calls[0]?.init.credentials, "same-origin");
  await api.listAssets(publicRoot.id, { cursor: "page-2" });
  assert.equal(calls[1]?.url, `/api/folders/${publicRoot.id}/assets?cursor=page-2`);

  const broken = createArchiveApi({ fetch: fakeFetch(() => json({ folder: publicRoot })).fetcher });
  await assert.rejects(broken.listAssets(publicRoot.id, {}), (error: unknown) => {
    assert.ok(error instanceof RequestError);
    assert.equal(error.code, "bad_response");
    return true;
  });
});

test("bodies are checked and sent as JSON; ids in paths are encoded", async () => {
  const created = { ...publicRoot, id: uuid(), parentId: publicRoot.id, name: "Trips", ownerSub: "test:owner" };
  const { fetcher, calls } = fakeFetch(() => json(created, 201));
  const api = createArchiveApi({ fetch: fetcher });
  assert.deepEqual(await api.createFolder({ parentId: publicRoot.id, name: "  Trips ", visibility: "public" }), created);
  assert.equal(calls[0]?.init.method, "POST");
  assert.deepEqual(JSON.parse(String(calls[0]?.init.body)), { parentId: publicRoot.id, name: "Trips", visibility: "public" });
  const headers = calls[0]?.init.headers as Record<string, string> | undefined;
  assert.equal(headers?.["Content-Type"], "application/json");

  await assert.rejects(api.createFolder({ parentId: publicRoot.id, name: "a/b", visibility: "public" }), (error: unknown) => {
    assert.ok(error instanceof RequestError);
    assert.equal(error.code, "invalid_request");
    return true;
  });
  assert.equal(calls.length, 1);

  await assert.rejects(api.getAsset("../x"));
  assert.equal(calls[1]?.url, "/api/assets/..%2Fx");
});

test("queries skip missing values; 204 answers give nothing back", async () => {
  const { fetcher, calls } = fakeFetch((call) =>
    call.init.method === "DELETE" ? new Response(null, { status: 204 }) : json({ people: [] }),
  );
  const api = createArchiveApi({ fetch: fetcher });
  await api.listPeople({ q: "an a", limit: 8 });
  await api.listPeople({});
  assert.equal(calls[0]?.url, "/api/people?q=an+a&limit=8");
  assert.equal(calls[1]?.url, "/api/people");
  assert.equal(await api.deleteAsset(uuid()), undefined);
});

test("errors carry the api's code; no answer is a network error", async () => {
  const api = createArchiveApi({
    fetch: fakeFetch(() => json({ error: { code: "forbidden", message: "Not yours." } }, 403)).fetcher,
  });
  await assert.rejects(api.deleteAsset(uuid()), (error: unknown) => {
    assert.ok(error instanceof RequestError);
    assert.equal(error.status, 403);
    assert.equal(error.code, "forbidden");
    assert.equal(error.message, "Not yours.");
    return true;
  });
  const offline = createArchiveApi({
    fetch: (async () => {
      throw new TypeError("Failed to fetch");
    }) as typeof fetch,
  });
  await assert.rejects(offline.status(), (error: unknown) => error instanceof RequestError && error.code === "network");
});

test("sign-out is a POST with no body to the api's sign-out route; its 204 gives nothing back", async () => {
  const { fetcher, calls } = fakeFetch(() => new Response(null, { status: 204 }));
  const api = createArchiveApi({ fetch: fetcher });
  assert.equal(await api.signOut(), undefined);
  assert.equal(calls[0]?.url, "/api/auth/sign-out");
  assert.equal(calls[0]?.init.method, "POST");
  assert.equal(calls[0]?.init.body, undefined);
  assert.equal(calls[0]?.init.credentials, "same-origin");

  const refused = createArchiveApi({
    fetch: fakeFetch(() => json({ error: { code: "origin_refused", message: "Not from here." } }, 403)).fetcher,
  });
  await assert.rejects(refused.signOut(), (error: unknown) => error instanceof RequestError && error.code === "origin_refused");
});
