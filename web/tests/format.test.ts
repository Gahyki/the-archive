import assert from "node:assert/strict";
import { test } from "node:test";
import { capturedOnLabel, formatAgo, formatDate, formatPartialDateLong, secondsSince } from "../src/lib/format.js";

test("ages read as just now, then seconds, minutes, hours and days", () => {
  assert.equal(formatAgo(0), "just now");
  assert.equal(formatAgo(4.9), "just now");
  assert.equal(formatAgo(5), "5 s ago");
  assert.equal(formatAgo(59.9), "59 s ago");
  assert.equal(formatAgo(60), "1 min ago");
  assert.equal(formatAgo(3599), "59 min ago");
  assert.equal(formatAgo(3600), "1 h ago");
  assert.equal(formatAgo(47 * 3600), "47 h ago");
  assert.equal(formatAgo(72 * 3600), "3 days ago");
  assert.equal(formatAgo(-5), "just now");
});

test("seconds since never goes negative when the server clock is ahead", () => {
  const now = Date.parse("2026-12-17T10:00:30.000Z");
  assert.equal(secondsSince("2026-12-17T10:00:00.000Z", now), 30);
  assert.equal(secondsSince("2026-12-17T10:01:00.000Z", now), 0);
  assert.equal(secondsSince("not a date", now), 0);
});

test("partial dates show only the parts they have, on the day written", () => {
  assert.equal(formatPartialDateLong({ year: 2010 }, "en-GB"), "2010");
  assert.equal(formatPartialDateLong({ year: 2010, month: 6 }, "en-GB"), "June 2010");
  assert.equal(formatPartialDateLong({ year: 2010, month: 6, day: 15 }, "en-GB"), "15 June 2010");
  assert.equal(formatPartialDateLong({ year: 2010, month: 6, day: 15 }, "en-US"), "June 15, 2010");
  assert.equal(formatPartialDateLong({ year: 2010, month: 1, day: 1 }, "en-US"), "January 1, 2010");
  assert.equal(formatPartialDateLong({ year: 2010, month: 12, day: 31 }, "en-US"), "December 31, 2010");
});

test("an upload's day reads like a full date taken", () => {
  for (const locale of ["en-US", "en-GB"]) {
    assert.equal(
      formatDate("2026-12-18T09:30:00.000Z", locale, "UTC"),
      formatPartialDateLong({ year: 2026, month: 12, day: 18 }, locale),
    );
  }
  assert.equal(formatDate("2026-12-18T09:30:00.000Z", "en-US", "UTC"), "December 18, 2026");
});

test("photos and videos are taken; PDFs and audio are made", () => {
  assert.equal(capturedOnLabel("image"), "Date taken");
  assert.equal(capturedOnLabel("video"), "Date taken");
  assert.equal(capturedOnLabel("pdf"), "Date made");
  assert.equal(capturedOnLabel("audio"), "Date made");
});
