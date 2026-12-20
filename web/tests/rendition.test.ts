import assert from "node:assert/strict";
import { test } from "node:test";
import { chooseRendition, copyName, noCopyMessage } from "../src/lib/rendition.js";
import { blobInfo } from "./fixtures.js";

test("a playable copy wins whenever the store has one", () => {
  const info = blobInfo({
    kind: "video",
    mime: "video/quicktime",
    derivative: "ready",
    renditions: { original: { mime: "video/quicktime", size: 10 }, display: { mime: "video/mp4", size: 8 } },
  });
  assert.deepEqual(chooseRendition(info), { kind: "show", rendition: "display", mime: "video/mp4" });
});

test("originals that play everywhere are shown as they are", () => {
  assert.deepEqual(chooseRendition(blobInfo({ mime: "image/png" })), {
    kind: "show",
    rendition: "original",
    mime: "image/png",
  });
  const pdf = blobInfo({ kind: "pdf", mime: "application/pdf", renditions: { original: { mime: "application/pdf", size: 9 } } });
  assert.deepEqual(chooseRendition(pdf), { kind: "show", rendition: "original", mime: "application/pdf" });
});

test("without a copy the viewer waits, or says why there is none", () => {
  const heic = (derivative: "pending" | "failed" | "no-transcoder" | "ready") =>
    blobInfo({ mime: "image/heic", derivative, renditions: { original: { mime: "image/heic", size: 9 } } });
  assert.deepEqual(chooseRendition(heic("pending")), { kind: "pending" });
  assert.deepEqual(chooseRendition(heic("failed")), { kind: "none", reason: "failed" });
  assert.deepEqual(chooseRendition(heic("no-transcoder")), { kind: "none", reason: "no-transcoder" });
  assert.deepEqual(chooseRendition(heic("ready")), { kind: "none", reason: "missing" });
});

test("photos get a viewable copy, recordings a playable one", () => {
  assert.equal(copyName("image"), "viewable copy");
  assert.equal(copyName("video"), "playable copy");
  assert.equal(noCopyMessage("failed", "image"), "Making a viewable copy failed. The original is kept.");
  assert.equal(noCopyMessage("no-transcoder", "video"), "No playable copy yet. Your PC can't convert this file until ffmpeg is installed.");
  assert.equal(noCopyMessage("missing", "audio"), "No playable copy yet.");
});
