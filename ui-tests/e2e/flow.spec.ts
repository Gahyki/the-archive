import type { Page } from "@playwright/test";
import { storeUrl } from "../ports.ts";
import { canRecordMp4, m4aBoxes, recordMp4, webp } from "./media.ts";
import { detail, expect, fileRows, fixture, newFolder, select, test, uniqueName, upload, uploadItem } from "./support.ts";

// The real web, api, store and Postgres: upload, the store's sniffing and complete, details, then View.

/** Requests the page sends for a blob's info or bytes. Selecting a file must send none. */
function blobRequests(page: Page): string[] {
  const seen: string[] = [];
  page.on("request", (request) => {
    if (request.url().startsWith(`${storeUrl}/blobs/`)) {
      seen.push(`${request.method()} ${new URL(request.url()).pathname}`);
    }
  });
  return seen;
}

async function openViewer(page: Page, name: string) {
  const details = await select(page, name);
  await details.getByRole("button", { name: "View", exact: true }).click();
  const dialog = page.getByRole("dialog", { name });
  await expect(dialog).toBeVisible();
  return dialog;
}

test("a photo: details first, from Postgres, with the date from its EXIF; View shows it from the store", async ({ watched: page }) => {
  await newFolder(page, uniqueName("Photos"));
  await upload(page, [await fixture("photo-2010-06-15.jpg", "image/jpeg", "beach.jpg")]);
  await expect(fileRows(page).first()).toContainText("June 15, 2010");

  const blobs = blobRequests(page);
  const details = await select(page, "beach.jpg");
  await expect(detail(details, "Type")).toHaveText("JPEG image");
  await expect(detail(details, "Size")).toHaveText("215 bytes");
  await expect(detail(details, "Uploaded by")).toHaveText("owner@example.com");
  await expect(detail(details, "Date taken")).toHaveText("June 15, 2010 (from the file)");
  await expect(detail(details, "Uploaded").locator("time")).toHaveAttribute("datetime", /^\d{4}-\d\d-\d\dT/);
  await expect(details.getByRole("button", { name: "View", exact: true })).toBeVisible();
  await expect(page.getByRole("dialog")).toHaveCount(0);
  expect(blobs, "nothing is fetched until View").toEqual([]);

  const dialog = await openViewer(page, "beach.jpg");
  const image = dialog.locator("img");
  await expect(image).toHaveAttribute("src", new RegExp(`^${storeUrl}/blobs/[0-9a-f]{32}/original\\?grant=`));
  await expect.poll(() => image.evaluate((element: HTMLImageElement) => element.complete && element.naturalWidth)).toBe(8);
});

test("a PNG and a WebP: the pictures show", async ({ watched: page }) => {
  await newFolder(page, uniqueName("Pictures"));
  await upload(page, [await fixture("pixels.png", "image/png"), await webp(page, "sticker.webp")]);

  const png = await openViewer(page, "pixels.png");
  await expect.poll(() => png.locator("img").evaluate((element: HTMLImageElement) => element.naturalWidth)).toBe(2);
  await png.getByRole("button", { name: "Close" }).click();

  const details = await select(page, "sticker.webp");
  await expect(detail(details, "Type")).toHaveText("WebP image");
  const sticker = await openViewer(page, "sticker.webp");
  await expect.poll(() => sticker.locator("img").evaluate((element: HTMLImageElement) => element.naturalWidth)).toBe(6);
});

test("an MP3 plays from the store with range requests", async ({ watched: page }) => {
  await newFolder(page, uniqueName("Sounds"));
  await upload(page, [await fixture("silence.mp3", "audio/mpeg", "voice memo.mp3")]);
  const ranges: number[] = [];
  page.on("response", (response) => {
    if (response.url().includes("/original?") && response.request().headers().range) {
      ranges.push(response.status());
    }
  });
  const dialog = await openViewer(page, "voice memo.mp3");
  const audio = dialog.locator("audio");
  await expect.poll(() => audio.evaluate((element: HTMLAudioElement) => element.readyState)).toBeGreaterThanOrEqual(1);
  expect(await audio.evaluate((element: HTMLAudioElement) => element.duration)).toBeGreaterThan(0.1);
  expect(ranges).toContain(206);
});

test("an M4A is taken from its tracks and dated from the file", async ({ watched: page }) => {
  await newFolder(page, uniqueName("Recordings"));
  await upload(page, [m4aBoxes("New Recording.m4a", new Date("2021-09-14T10:00:00Z"))]);
  const details = await select(page, "New Recording.m4a");
  await expect(detail(details, "Type")).toHaveText("M4A audio");
  await expect(detail(details, "Date made")).toHaveText("September 14, 2021 (from the file)");
  const originals: number[] = [];
  page.on("response", (response) => {
    if (response.url().includes("/original?grant=")) {
      originals.push(response.status());
    }
  });
  const dialog = await openViewer(page, "New Recording.m4a");
  // The boxes only, no real sound: the player gets the store's bytes, then may say it can't play them.
  await expect.poll(() => originals.length).toBeGreaterThan(0);
  expect(originals.every((status) => status === 200 || status === 206), originals.join()).toBe(true);
  const cantPlay = "This browser can't play this file. Download it to open it on this device.";
  await expect(dialog.locator("audio").or(dialog.getByText(cantPlay))).toBeVisible();
  await expect(dialog.getByRole("alert").filter({ hasNotText: cantPlay })).toHaveCount(0);
});

test("an H.264 MP4 plays straight from the store, and can be sought", async ({ watched: page }) => {
  test.skip(!(await canRecordMp4(page)), "this Chromium can't record H.264 MP4, so there is no real clip to upload");
  const clip = await recordMp4(page, "VID_20261217_clip.mp4");
  await newFolder(page, uniqueName("Videos"));
  await upload(page, [clip]);
  const details = await select(page, clip.name);
  await expect(detail(details, "Type")).toHaveText("MP4 video");

  const dialog = await openViewer(page, clip.name);
  const video = dialog.locator("video");
  await expect(video).toHaveAttribute("src", /\/original\?grant=/);
  await expect.poll(() => video.evaluate((element: HTMLVideoElement) => element.readyState)).toBeGreaterThanOrEqual(1);
  await video.evaluate(async (element: HTMLVideoElement) => {
    element.muted = true;
    await element.play();
  });
  await expect.poll(() => video.evaluate((element: HTMLVideoElement) => element.currentTime)).toBeGreaterThan(0.3);
  await video.evaluate((element: HTMLVideoElement) => {
    element.pause();
    element.currentTime = 0.2;
  });
  await expect.poll(() => video.evaluate((element: HTMLVideoElement) => element.seeking)).toBe(false);
  expect(await video.evaluate((element: HTMLVideoElement) => element.error)).toBeNull();
  expect(await video.evaluate((element: HTMLVideoElement) => element.videoWidth)).toBe(160);
});

test("an iPhone HEVC MOV and a HEIC are taken, dated from the file, and View says where their copies stand", async ({ watched: page }) => {
  await newFolder(page, uniqueName("iPhone"));
  await upload(page, [
    await fixture("boxes-hevc-2019-07-04.mov", "video/quicktime", "IMG_0001.MOV"),
    await fixture("boxes-2015-12-31.heic", "", "IMG_0002.HEIC"),
  ]);
  const mov = await select(page, "IMG_0001.MOV");
  await expect(detail(mov, "Type")).toHaveText("QuickTime video");
  await expect(detail(mov, "Date taken")).toHaveText("July 4, 2019 (from the file)");
  const movie = await openViewer(page, "IMG_0001.MOV");
  // These fixtures hold the boxes only, no real pictures: without ffmpeg there's no copy; with it, making one fails.
  await expect(movie.getByText(/^(No playable copy yet\. .*ffmpeg|Making a playable copy failed\.)/)).toBeVisible();
  await movie.getByRole("button", { name: "Try the original" }).click();
  // No real frames either: a browser without HEVC loads it with no picture; one with HEVC can't play it.
  await expect(movie.getByRole("alert")).toHaveText(/^This browser can't (show this video's picture|play this file)\./);
  await movie.getByRole("button", { name: "Close" }).click();

  const heic = await select(page, "IMG_0002.HEIC");
  await expect(detail(heic, "Type")).toHaveText("HEIC image");
  await expect(detail(heic, "Date taken")).toHaveText("December 31, 2015 (from the file)");
  const photo = await openViewer(page, "IMG_0002.HEIC");
  const checkAgain = photo.getByRole("button", { name: "Check again" });
  const waiting = photo.getByText(/^(No viewable copy yet\.|Making a viewable copy failed\.)/);
  await expect(async () => {
    if (await checkAgain.isVisible()) {
      await checkAgain.click();
    }
    await expect(waiting).toBeVisible({ timeout: 1000 });
  }).toPass({ timeout: 20_000 });
});

test("files the store doesn't take are refused from their bytes, whatever their name says", async ({ watched: page }) => {
  await newFolder(page, uniqueName("Refused"));
  const refused = [
    { name: "holiday.jpg", mimeType: "image/jpeg", buffer: Buffer.from("<!doctype html><script>alert(1)</script>") },
    {
      name: "drawing.png",
      mimeType: "image/png",
      buffer: Buffer.from('<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>'),
    },
  ];
  for (const file of refused) {
    await page.locator('input[type="file"]').setInputFiles(file);
    const item = uploadItem(page, file.name);
    await expect(item).toHaveAttribute("data-upload-state", "failed", { timeout: 20_000 });
    await expect(item.getByRole("alert")).toHaveText("This type of file isn't accepted.");
  }
  await expect(fileRows(page)).toHaveCount(0);
});
