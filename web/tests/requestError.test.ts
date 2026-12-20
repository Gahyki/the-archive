import assert from "node:assert/strict";
import { test } from "node:test";
import { describeError, errorFromBody, isAbortError, isRetryable, RequestError } from "../src/lib/requestError.js";

test("an ApiError body gives the code and message", () => {
  const error = errorFromBody("api", 409, JSON.stringify({ error: { code: "conflict", message: "Taken." } }));
  assert.equal(error.code, "conflict");
  assert.equal(error.message, "Taken.");
  assert.equal(describeError(error), "Taken.");
});

test("answers without a body get a code from their status", () => {
  assert.equal(errorFromBody("store", 401, "").code, "grant_refused");
  assert.equal(errorFromBody("api", 401, "").code, "unauthenticated");
  assert.equal(errorFromBody("store", 502, "<html>").code, "store_unavailable");
  assert.equal(errorFromBody("store", 507, "").code, "quota_exceeded");
  assert.equal(errorFromBody("api", 418, "nope").code, "invalid_request");
  assert.equal(errorFromBody("store", 409, "", 12).offset, 12);
  assert.equal(errorFromBody("store", 413, "<html>").code, "invalid_request", "a proxy's 413 says nothing about the file");
});

test("answers without a body get a sentence for people, never the status alone", () => {
  for (const status of [400, 403, 404, 409, 413, 415, 418, 500, 502, 507]) {
    for (const source of ["api", "store"] as const) {
      const message = describeError(errorFromBody(source, status, ""));
      assert.doesNotMatch(message, /HTTP|\d{3}/, `${source} ${status}`);
    }
  }
  assert.equal(describeError(errorFromBody("store", 409, "")), "Your PC refused this upload. Upload it again.");
});

test("only no answer and server-side failures are worth retrying", () => {
  assert.equal(isRetryable(new RequestError("store", 0, "network", "x")), true);
  assert.equal(isRetryable(new RequestError("api", 503, "store_unavailable", "x")), true);
  assert.equal(isRetryable(new RequestError("api", 500, "internal", "x")), true);
  assert.equal(isRetryable(new RequestError("store", 507, "quota_exceeded", "x")), false);
  assert.equal(isRetryable(new RequestError("api", 501, "not_implemented", "x")), false);
  assert.equal(isRetryable(new RequestError("store", 413, "payload_too_large", "x")), false);
  assert.equal(isRetryable(new RequestError("store", 415, "unsupported_type", "x")), false);
  assert.equal(isRetryable(new Error("x")), false);
});

test("messages are for people", () => {
  assert.match(describeError(new RequestError("store", 0, "network", "x")), /PC can't be reached/);
  assert.match(describeError(new RequestError("api", 0, "network", "x")), /Can't reach Archive/);
  assert.match(describeError(new RequestError("api", 503, "store_unavailable", "x")), /PC can't be reached/);
  assert.equal(describeError(new DOMException("x", "AbortError")), "Stopped.");
  assert.equal(isAbortError(new DOMException("x", "AbortError")), true);
  assert.equal(describeError("odd"), "Something went wrong.");
});
