import assert from "node:assert/strict";
import { test } from "node:test";
import { SIGN_IN_NOTICE_TEXT, SIGN_IN_PATH, takeSignInNotice } from "../src/auth.js";

function address(hash: string) {
  const replaced: { state: unknown; url: string | URL | null | undefined }[] = [];
  const history = {
    state: { kept: true },
    replaceState: (state: unknown, _unused: string, url?: string | URL | null) => {
      replaced.push({ state, url });
    },
  };
  return { location: { hash, pathname: "/", search: "?folder=a" }, history, replaced };
}

test("sign-in starts at the api's start route", () => {
  assert.equal(SIGN_IN_PATH, "/api/auth/sign-in");
});

test("#sign-in=failed and #sign-in=unavailable are read once: the fragment leaves the address, the rest stays", () => {
  for (const notice of ["failed", "unavailable"] as const) {
    const { location, history, replaced } = address(`#sign-in=${notice}`);
    assert.equal(takeSignInNotice(location, history), notice);
    assert.deepEqual(replaced, [{ state: { kept: true }, url: "/?folder=a" }]);
  }
  assert.equal(SIGN_IN_NOTICE_TEXT.failed, "Sign-in didn't work. Try again.");
  assert.equal(SIGN_IN_NOTICE_TEXT.unavailable, "Sign-in isn't set up yet.");
});

test("any other fragment is left alone", () => {
  for (const hash of ["", "#", "#sign-in=", "#sign-in=ok", "#sign-in=failed&x=1", "#sign-in=Failed", "#files", "#continue=a"]) {
    const { location, history, replaced } = address(hash);
    assert.equal(takeSignInNotice(location, history), null, hash);
    assert.deepEqual(replaced, [], hash);
  }
});
