import assert from "node:assert/strict";
import { test } from "node:test";
import { STATUS_MAX_AGE_SECONDS, type StatusResponse } from "../src/contract/status.js";
import {
  describeStatus,
  MIN_STATUS_POLL_SECONDS,
  STATUS_POLL_SLACK_MS,
  statusPollDelayMs,
} from "../src/lib/statusPoll.js";

const now = Date.parse("2026-12-17T10:00:00.000Z");

function status(state: StatusResponse["state"], checkedAgoSeconds: number | null, maxAgeSeconds = 60): StatusResponse {
  return {
    state,
    checkedAt: checkedAgoSeconds === null ? null : new Date(now - checkedAgoSeconds * 1000).toISOString(),
    maxAgeSeconds,
  };
}

test("the next ask comes just after the answer goes stale, never sooner than the floor", () => {
  assert.equal(statusPollDelayMs(status("on", 0), null, now), 60_000 + STATUS_POLL_SLACK_MS);
  assert.equal(statusPollDelayMs(status("on", 12), null, now), 48_000 + STATUS_POLL_SLACK_MS);
  assert.equal(statusPollDelayMs(status("on", 55), null, now), MIN_STATUS_POLL_SECONDS * 1000);
  assert.equal(statusPollDelayMs(status("on", 600), null, now), MIN_STATUS_POLL_SECONDS * 1000);
  assert.equal(statusPollDelayMs(status("off", 0, 120), null, now), 120_000 + STATUS_POLL_SLACK_MS);
  assert.equal(statusPollDelayMs(status("off", 0, 1), null, now), MIN_STATUS_POLL_SECONDS * 1000);
});

test("a clock that's ahead can't make the page ask every 15 s", () => {
  const early = status("on", 90);
  assert.equal(statusPollDelayMs(early, null, now), MIN_STATUS_POLL_SECONDS * 1000);
  assert.equal(statusPollDelayMs(early, early.checkedAt, now), STATUS_MAX_AGE_SECONDS * 1000);
});

test("without a check time (not checked yet, or no answer) the page waits the full max age", () => {
  assert.equal(statusPollDelayMs(null, null, now), STATUS_MAX_AGE_SECONDS * 1000);
  assert.equal(statusPollDelayMs(status("unknown", null), null, now), STATUS_MAX_AGE_SECONDS * 1000);
});

test("a server clock ahead of the page's counts as a fresh answer", () => {
  assert.equal(statusPollDelayMs(status("on", -30), null, now), 60_000 + STATUS_POLL_SLACK_MS);
});

test("the chip says whether the PC is on and when it was checked", () => {
  assert.deepEqual(describeStatus(status("on", 12), null, now), {
    state: "on",
    label: "Your PC is on",
    ago: "checked 12 s ago",
  });
  assert.deepEqual(describeStatus(status("off", 75), null, now), {
    state: "off",
    label: "Your PC is off",
    ago: "checked 1 min ago",
  });
  assert.deepEqual(describeStatus(status("unknown", null), null, now), {
    state: "unknown",
    label: "PC status not checked yet",
    ago: null,
  });
  assert.equal(describeStatus(null, null, now).state, "loading");
  assert.equal(describeStatus(null, "failed", now).label, "PC status unavailable");
});

test("an answer that can't be refreshed says so; a refused one asks for a sign-in", () => {
  assert.deepEqual(describeStatus(status("on", 130), "failed", now), {
    state: "on",
    label: "Your PC is on",
    ago: "checked 2 min ago · couldn't refresh",
  });
  assert.equal(describeStatus(status("unknown", null), "failed", now).ago, "couldn't refresh");
  assert.deepEqual(describeStatus(status("on", 5), "signed-out", now), {
    state: "signed-out",
    label: "Sign in to see your PC's status",
    ago: null,
  });
});
