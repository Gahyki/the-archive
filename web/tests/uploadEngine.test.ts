import assert from "node:assert/strict";
import { test } from "node:test";
import type { Asset } from "../src/contract/assets.js";
import type { CreateUploadRequest } from "../src/contract/uploads.js";
import { RequestError } from "../src/lib/requestError.js";
import {
  backoffMs,
  prepareUpload,
  runUpload,
  UploadFailedError,
  type UploadTransport,
} from "../src/upload/engine.js";
import { asset, grantResponse, publicRoot, uuid } from "./fixtures.js";

/** stuck: a 2xx answer whose offset didn't move. cutoff: the store kept what came and answered 408. */
type Fault = "ok" | "network" | "lost" | "conflict" | "refused" | "full" | "stuck" | "cutoff";

const NOW = Date.parse("2026-02-01T10:00:00.000Z");

/** A store that keeps the bytes it accepts; each chunk call takes the next fault. */
type StoreOptions = {
  chunkFaults?: Fault[];
  /** Every chunk gets this fault once chunkFaults runs out. */
  thenFault?: Fault;
  completeFaults?: number;
  grantExpiresAt?: string;
  renewError?: RequestError;
};

/** More calls than any bounded upload makes: a loop fails the test instead of hanging it. */
const CALL_LIMIT = 200;

function fakeStore(options: StoreOptions = {}) {
  const chunkFaults = [...(options.chunkFaults ?? [])];
  let completeFaults = options.completeFaults ?? 0;
  const uploadId = uuid();
  const received: number[] = [];
  const calls: string[] = [];
  let renewals = 0;
  let created: CreateUploadRequest | null = null;
  const done: Asset = asset("photo.jpg");
  const grant = (name: string, expiresAt = "2026-02-01T11:00:00.000Z") =>
    grantResponse(uploadId, created?.size ?? 1, { grant: name, grantExpiresAt: expiresAt, chunkBytes: 4 });

  const transport: UploadTransport = {
    create: async (request) => {
      created = request;
      calls.push(`create ${request.name} ${request.size} ${request.mime}`);
      return grant("grant-1", options.grantExpiresAt);
    },
    renew: async (id) => {
      assert.equal(id, uploadId);
      assert.ok(calls.length < CALL_LIMIT, "the upload keeps asking");
      calls.push("renew");
      if (options.renewError) {
        throw options.renewError;
      }
      renewals += 1;
      return grant(`grant-${renewals + 1}`);
    },
    complete: async () => {
      assert.ok(calls.length < CALL_LIMIT, "the upload keeps asking");
      calls.push("complete");
      if (completeFaults > 0) {
        completeFaults -= 1;
        throw new RequestError("api", 503, "store_unavailable", "Off.");
      }
      return done;
    },
    cancel: async () => {
      calls.push("cancel");
    },
    offset: async () => {
      calls.push(`head ${received.length}`);
      return received.length;
    },
    sendChunk: async (target, start, chunk, onProgress) => {
      assert.ok(calls.length < CALL_LIMIT, "the upload keeps asking");
      calls.push(`chunk ${start}+${chunk.size} ${target.grant}`);
      const fault = chunkFaults.shift() ?? options.thenFault ?? "ok";
      if (fault === "network") {
        throw new RequestError("store", 0, "network", "No answer.");
      }
      if (fault === "conflict" || start !== received.length) {
        throw new RequestError("store", 409, "conflict", "Wrong offset.", received.length);
      }
      if (fault === "refused") {
        throw new RequestError("store", 401, "grant_refused", "Expired.");
      }
      if (fault === "full") {
        throw new RequestError("store", 507, "quota_exceeded", "The archive is full.");
      }
      if (fault === "stuck") {
        return start;
      }
      received.push(...new Uint8Array(await chunk.arrayBuffer()));
      if (fault === "lost") {
        throw new RequestError("store", 0, "network", "No answer.");
      }
      if (fault === "cutoff") {
        throw new RequestError("store", 408, "invalid_request", "The chunk stopped arriving.");
      }
      onProgress(chunk.size);
      return received.length;
    },
    abort: async () => {
      calls.push("abort");
    },
  };
  return { transport, calls, received, done };
}

const bytes = Array.from({ length: 10 }, (_, index) => index + 1);
const photo = () => new File([new Uint8Array(bytes)], "photo.jpg", { type: "image/jpeg" });

function run(transport: UploadTransport, extra: Partial<Parameters<typeof runUpload>[3]> = {}, file = photo()) {
  const sleeps: number[] = [];
  const progress: number[] = [];
  const result = runUpload(file, publicRoot.id, transport, {
    signal: new AbortController().signal,
    sleep: async (ms) => {
      sleeps.push(ms);
    },
    now: () => NOW,
    onProgress: (sent) => progress.push(sent),
    ...extra,
  });
  return { result, sleeps, progress };
}

test("a file goes up in chunks of the grant's size, then the api completes it", async () => {
  const store = fakeStore();
  const { result, progress } = run(store.transport);
  assert.equal(await result, store.done);
  assert.deepEqual(store.received, bytes);
  assert.deepEqual(store.calls, [
    "create photo.jpg 10 image/jpeg",
    "chunk 0+4 grant-1",
    "chunk 4+4 grant-1",
    "chunk 8+2 grant-1",
    "complete",
  ]);
  assert.equal(progress.at(-1), 10);
  assert.ok(progress.every((sent, index) => index === 0 || sent >= (progress[index - 1] ?? 0)));
});

test("a lost answer asks the store how much it has and carries on without resending", async () => {
  const store = fakeStore({ chunkFaults: ["ok", "lost"] });
  const { result, sleeps } = run(store.transport);
  await result;
  assert.deepEqual(store.received, bytes);
  assert.deepEqual(store.calls.slice(1, -1), ["chunk 0+4 grant-1", "chunk 4+4 grant-1", "head 8", "chunk 8+2 grant-1"]);
  assert.deepEqual(sleeps, [1000]);
});

test("a chunk the store cut off (408) asks how much it has and carries on", async () => {
  const store = fakeStore({ chunkFaults: ["ok", "cutoff"] });
  const { result, sleeps } = run(store.transport);
  assert.equal(await result, store.done);
  assert.deepEqual(store.received, bytes);
  assert.deepEqual(store.calls.slice(1), ["chunk 0+4 grant-1", "chunk 4+4 grant-1", "head 8", "chunk 8+2 grant-1", "complete"]);
  assert.deepEqual(sleeps, [1000]);
});

test("a wrong offset carries on from the store's offset", async () => {
  const store = fakeStore({ chunkFaults: ["ok", "conflict"] });
  await run(store.transport).result;
  assert.deepEqual(store.received, bytes);
  assert.deepEqual(store.calls.slice(1, -1), [
    "chunk 0+4 grant-1",
    "chunk 4+4 grant-1",
    "chunk 4+4 grant-1",
    "chunk 8+2 grant-1",
  ]);
});

test("a refused grant is renewed and the chunk sent again", async () => {
  const store = fakeStore({ chunkFaults: ["refused"] });
  await run(store.transport).result;
  assert.deepEqual(store.received, bytes);
  assert.deepEqual(store.calls.slice(1, 4), ["chunk 0+4 grant-1", "renew", "chunk 0+4 grant-2"]);
});

test("a grant about to run out is renewed before the next chunk", async () => {
  const store = fakeStore({ grantExpiresAt: "2026-02-01T10:01:00.000Z" });
  await run(store.transport).result;
  assert.deepEqual(store.calls.slice(1, 3), ["renew", "chunk 0+4 grant-2"]);
});

test("a full archive stops the upload, can't be retried, and releases it", async () => {
  const store = fakeStore({ chunkFaults: ["ok", "full"] });
  await assert.rejects(run(store.transport).result, (error: unknown) => {
    assert.ok(error instanceof UploadFailedError);
    assert.equal(error.message, "The archive is full.");
    assert.equal(error.resume, null);
    return true;
  });
  await new Promise((resolve) => setImmediate(resolve));
  assert.deepEqual(store.calls.slice(-2), ["abort", "cancel"]);
});

test("a PC that stays off fails after a few tries, keeps the upload, and Retry carries on", async () => {
  const store = fakeStore({ chunkFaults: ["ok", "network", "network", "network"] });
  const first = run(store.transport, { attempts: 3 });
  let resume: UploadFailedError["resume"] = null;
  await assert.rejects(first.result, (error: unknown) => {
    assert.ok(error instanceof UploadFailedError);
    assert.match(error.message, /PC can't be reached/);
    resume = error.resume;
    return true;
  });
  assert.deepEqual(first.sleeps, [1000, 2000]);
  assert.ok(resume);
  assert.ok(!store.calls.includes("cancel"));

  const second = run(store.transport, { resume });
  assert.equal(await second.result, store.done);
  assert.deepEqual(store.received, bytes);
  assert.deepEqual(store.calls.slice(-5), ["renew", "head 4", "chunk 4+4 grant-2", "chunk 8+2 grant-2", "complete"]);
});

test("completing is tried again while the PC doesn't answer", async () => {
  const store = fakeStore({ completeFaults: 2 });
  const { result, sleeps } = run(store.transport);
  assert.equal(await result, store.done);
  assert.deepEqual(store.calls.slice(-3), ["complete", "complete", "complete"]);
  assert.deepEqual(sleeps, [1000, 2000]);
});

test("cancelling stops at once and releases the upload on both sides", async () => {
  const store = fakeStore();
  const controller = new AbortController();
  const original = store.transport.sendChunk;
  store.transport.sendChunk = async (...args) => {
    const next = await original(...args);
    controller.abort();
    return next;
  };
  await assert.rejects(run(store.transport, { signal: controller.signal }).result, { name: "AbortError" });
  await new Promise((resolve) => setImmediate(resolve));
  assert.deepEqual(store.calls, ["create photo.jpg 10 image/jpeg", "chunk 0+4 grant-1", "abort", "cancel"]);
});

test("cancelling while a Retry starts releases the upload it was carrying on", async () => {
  const options: StoreOptions = { chunkFaults: ["ok", "network"] };
  const store = fakeStore(options);
  let resume: UploadFailedError["resume"] = null;
  await assert.rejects(run(store.transport, { attempts: 1 }).result, (error: unknown) => {
    resume = error instanceof UploadFailedError ? error.resume : null;
    return true;
  });
  assert.ok(resume);
  const controller = new AbortController();
  store.transport.renew = (_id, signal) =>
    new Promise((_resolve, reject) => {
      store.calls.push("renew");
      signal.addEventListener("abort", () => reject(new DOMException("Cancelled.", "AbortError")));
      controller.abort();
    });
  const aborted: string[] = [];
  const abort = store.transport.abort;
  store.transport.abort = async (target) => {
    aborted.push(target.grant);
    await abort(target);
  };
  await assert.rejects(run(store.transport, { resume, signal: controller.signal }).result, { name: "AbortError" });
  await new Promise((resolve) => setImmediate(resolve));
  assert.deepEqual(store.calls.slice(-3), ["renew", "abort", "cancel"]);
  assert.deepEqual(aborted, ["grant-1"]);
});

test("cancelling while finishing gives the file when the api has filed it, and cancels it when not", async () => {
  for (const filed of [true, false]) {
    const store = fakeStore();
    const controller = new AbortController();
    const complete = store.transport.complete;
    let completes = 0;
    store.transport.complete = async (id, signal) => {
      completes += 1;
      if (completes > 1) {
        return complete(id, signal);
      }
      store.calls.push("complete");
      controller.abort();
      throw new DOMException("Cancelled.", "AbortError");
    };
    store.transport.cancel = async () => {
      store.calls.push("cancel");
      if (filed) {
        throw new RequestError("api", 409, "conflict", "This upload is finished. Delete the file instead.");
      }
    };
    const { result } = run(store.transport, { signal: controller.signal });
    if (filed) {
      assert.equal(await result, store.done);
      assert.deepEqual(store.calls.slice(-3), ["complete", "cancel", "complete"]);
    } else {
      await assert.rejects(result, { name: "AbortError" });
      await new Promise((resolve) => setImmediate(resolve));
      assert.deepEqual(store.calls.slice(-3), ["complete", "cancel", "abort"]);
    }
  }
});

test("files Archive doesn't take are refused before the api is asked", async () => {
  for (const file of [
    new File(["<svg/>"], "logo.svg", { type: "image/svg+xml" }),
    new File(["<p>"], "page.html", { type: "text/html" }),
    new File(["x"], "setup.exe", { type: "application/octet-stream" }),
    new File([], "empty.jpg", { type: "image/jpeg" }),
  ]) {
    const store = fakeStore();
    await assert.rejects(run(store.transport, {}, file).result, UploadFailedError);
    assert.deepEqual(store.calls, [], file.name);
  }
});

test("a type Archive doesn't take is refused in one plain sentence, without the list the page shows", () => {
  for (const file of [
    { name: "page.html", size: 10, type: "text/html" },
    { name: "logo.svg", size: 10, type: "image/svg+xml" },
  ]) {
    assert.deepEqual(prepareUpload(file, publicRoot.id), { ok: false, message: "This type of file isn't accepted." });
  }
});

test("the declared type falls back to the extension when the browser gives none", () => {
  const heic = prepareUpload({ name: "IMG_0001.HEIC", size: 10, type: "" }, publicRoot.id);
  assert.deepEqual(heic, {
    ok: true,
    request: { folderId: publicRoot.id, name: "IMG_0001.HEIC", size: 10, mime: "image/heic" },
  });
  const named = prepareUpload({ name: "a/b.jpg", size: 10, type: "image/jpeg" }, publicRoot.id);
  assert.equal(named.ok, false);
  assert.deepEqual([1, 2, 3, 4, 5, 6].map(backoffMs), [1000, 2000, 4000, 8000, 15000, 15000]);
});

test("a grant refused again and again stops after two renewals, releases the upload, and says so", async () => {
  const store = fakeStore({ thenFault: "refused" });
  await assert.rejects(run(store.transport).result, (error: unknown) => {
    assert.ok(error instanceof UploadFailedError);
    assert.equal(error.message, "Your PC kept refusing this upload. Try again.");
    assert.equal(error.resume, null);
    return true;
  });
  await new Promise((resolve) => setImmediate(resolve));
  assert.deepEqual(store.calls.slice(1), [
    "chunk 0+4 grant-1",
    "renew",
    "chunk 0+4 grant-2",
    "renew",
    "chunk 0+4 grant-3",
    "abort",
    "cancel",
  ]);
});

test("a wrong offset every time gives up after the attempts and releases the upload", async () => {
  const store = fakeStore({ thenFault: "conflict" });
  await assert.rejects(run(store.transport, { attempts: 4 }).result, (error: unknown) => {
    assert.ok(error instanceof UploadFailedError);
    assert.equal(error.resume, null);
    return true;
  });
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(store.calls.filter((call) => call.startsWith("chunk")).length, 4);
  assert.deepEqual(store.calls.slice(-2), ["abort", "cancel"]);
});

test("a store that answers 2xx without taking the chunk fails at once instead of sending it forever", async () => {
  const store = fakeStore({ chunkFaults: ["ok", "stuck"] });
  await assert.rejects(run(store.transport).result, (error: unknown) => {
    assert.ok(error instanceof UploadFailedError);
    assert.equal(error.resume, null);
    return true;
  });
  await new Promise((resolve) => setImmediate(resolve));
  assert.deepEqual(store.calls.slice(1), ["chunk 0+4 grant-1", "chunk 4+4 grant-1", "abort", "cancel"]);
});

test("completing gives up after the attempts and keeps the upload for Retry", async () => {
  const store = fakeStore({ completeFaults: 99 });
  const { result, sleeps } = run(store.transport, { attempts: 3 });
  await assert.rejects(result, (error: unknown) => {
    assert.ok(error instanceof UploadFailedError);
    assert.ok(error.resume);
    return true;
  });
  assert.equal(store.calls.filter((call) => call === "complete").length, 3);
  assert.deepEqual(sleeps, [1000, 2000]);
  assert.ok(!store.calls.includes("cancel"));
});

test("a Retry whose renew gets no answer keeps the upload; one the api has dropped starts over", async () => {
  const options: StoreOptions = { chunkFaults: ["ok", "network", "network"] };
  const store = fakeStore(options);
  let resume: UploadFailedError["resume"] = null;
  await assert.rejects(run(store.transport, { attempts: 2 }).result, (error: unknown) => {
    resume = error instanceof UploadFailedError ? error.resume : null;
    return true;
  });
  assert.ok(resume);

  options.renewError = new RequestError("api", 503, "database_unavailable", "Down.");
  await assert.rejects(run(store.transport, { resume }).result, (error: unknown) => {
    assert.ok(error instanceof UploadFailedError);
    assert.equal(error.resume, resume);
    return true;
  });

  options.renewError = new RequestError("api", 404, "not_found", "No such upload.");
  await assert.rejects(run(store.transport, { resume }).result, (error: unknown) => {
    assert.ok(error instanceof UploadFailedError);
    assert.equal(error.resume, null);
    return true;
  });
});
