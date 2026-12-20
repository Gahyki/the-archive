import { readFile } from "node:fs/promises";
import type { Page } from "@playwright/test";
import { expect, test } from "./fixtures.ts";
import type { MockArchive } from "./mock/archive.ts";
import { pngOf, silentMp3 } from "./mock/media.ts";
import { storeUrl } from "./ports.ts";

async function openViewer(page: Page, name: string) {
  await page.goto("/");
  await page.getByRole("button", { name: new RegExp(name.replace(".", "\\.")) }).click();
  const view = page.getByRole("button", { name: "View", exact: true });
  await view.click();
  const dialog = page.getByRole("dialog", { name });
  await expect(dialog).toBeVisible();
  return { dialog, view };
}

function renditionPattern(rendition: string) {
  return new RegExp(`^${storeUrl}/blobs/[0-9a-f]{32}/${rendition}\\?grant=view\\.`);
}

test("View gets a grant, reads the store's live state and shows the image from the store", async ({ page, archive }) => {
  archive.asset("beach.jpg");
  const { dialog, view } = await openViewer(page, "beach.jpg");
  const image = dialog.getByRole("img", { name: "beach.jpg" });
  await expect(image).toHaveAttribute("src", renditionPattern("original"));
  await expect.poll(() => image.evaluate((element: HTMLImageElement) => element.naturalWidth)).toBe(2);
  expect(archive.count(/^api POST \/api\/assets\/[^/]+\/view$/)).toBe(1);
  expect(archive.count(/^store GET \/blobs\/[0-9a-f]{32}$/)).toBe(1);

  const download = dialog.getByRole("link", { name: "Download original" });
  await expect(download).toHaveAttribute("href", /\/original\?grant=view\.[^&]+&download=1$/);
  await expect(download).toHaveAttribute("target", "_blank");
  await expect(download).toHaveAttribute("rel", "noopener noreferrer");

  await page.keyboard.press("Escape");
  await expect(dialog).toHaveCount(0);
  await expect(view).toBeFocused();
});

/** How big a picture shows in the viewer, and how much room the viewer has for it. */
async function shownPicture(page: Page, archive: MockArchive, name: string, body: Buffer) {
  archive.asset(name, { mime: "image/png" }, { renditions: { original: { mime: "image/png", body } } });
  const { dialog } = await openViewer(page, name);
  const image = dialog.getByRole("img", { name });
  await expect.poll(() => image.evaluate((element: HTMLImageElement) => element.complete && element.naturalWidth)).toBeGreaterThan(0);
  return image.evaluate((element: HTMLImageElement) => {
    const box = element.getBoundingClientRect();
    const room = element.parentElement?.getBoundingClientRect();
    return {
      width: box.width,
      height: box.height,
      roomWidth: room?.width ?? 0,
      roomHeight: room?.height ?? 0,
      rendering: getComputedStyle(element).imageRendering,
    };
  });
}

for (const [width, height] of [[8, 8], [2, 2], [8, 4]] as const) {
  test(`a ${width}x${height} picture is scaled up so it can be seen, sharp and the same shape`, async ({ page, archive }) => {
    const shown = await shownPicture(page, archive, `tiny-${width}x${height}.png`, pngOf(width, height));
    expect(Math.round(Math.max(shown.width, shown.height))).toBe(256);
    expect(shown.width / shown.height).toBeCloseTo(width / height, 2);
    expect(shown.rendering).toBe("pixelated");
  });
}

test("a picture big enough to see shows at its own size, never scaled up", async ({ page, archive }) => {
  const shown = await shownPicture(page, archive, "medium.png", pngOf(320, 200));
  expect(shown.width).toBeLessThanOrEqual(320);
  expect(shown.height).toBeLessThanOrEqual(200);
  expect(shown.width / shown.height).toBeCloseTo(320 / 200, 2);
  expect(shown.rendering).not.toBe("pixelated");
});

test("a big photo fits in the viewer", async ({ page, archive }) => {
  const shown = await shownPicture(page, archive, "big.png", pngOf(3000, 2000));
  expect(shown.width).toBeLessThanOrEqual(shown.roomWidth);
  expect(shown.height).toBeLessThanOrEqual(shown.roomHeight);
  expect(shown.width).toBeGreaterThan(200);
});

test("audio plays from the store with range requests", async ({ page, archive }) => {
  archive.asset("song.mp3", { mime: "audio/mpeg" });
  const { dialog } = await openViewer(page, "song.mp3");
  const audio = dialog.locator("audio");
  await expect(audio).toHaveAttribute("src", renditionPattern("original"));
  await expect(audio).toHaveAttribute("controls", "");
  await expect
    .poll(() => audio.evaluate((element: HTMLAudioElement) => element.readyState >= 1 && element.duration > 0))
    .toBe(true);
});

test("a video that plays everywhere uses the original, with the store's poster", async ({ page, archive }) => {
  archive.asset("clip.mp4", { mime: "video/mp4" }, {
    info: { renditions: { original: { mime: "video/mp4", size: 10 }, poster: { mime: "image/jpeg", size: 5 } } },
  });
  const { dialog } = await openViewer(page, "clip.mp4");
  const video = dialog.locator("video");
  await expect(video).toHaveAttribute("src", renditionPattern("original"));
  await expect(video).toHaveAttribute("poster", renditionPattern("poster"));
  await expect(video).toHaveAttribute("controls", "");
  await expect(video).toHaveAttribute("playsinline", "");
});

test("a MOV plays its playable copy once the store has one", async ({ page, archive }) => {
  archive.asset("IMG_0001.MOV", { mime: "video/quicktime", derivative: "ready" }, {
    info: {
      derivative: "ready",
      renditions: { original: { mime: "video/quicktime", size: 10 }, display: { mime: "video/mp4", size: 8 } },
    },
  });
  const { dialog } = await openViewer(page, "IMG_0001.MOV");
  await expect(dialog.locator("video")).toHaveAttribute("src", renditionPattern("display"));
});

test("PDFs open in a new tab on the store's origin", async ({ page, archive }) => {
  archive.asset("notes.pdf", { mime: "application/pdf" });
  const { dialog } = await openViewer(page, "notes.pdf");
  const open = dialog.getByRole("link", { name: "Open PDF" });
  await expect(open).toHaveAttribute("href", renditionPattern("original"));
  await expect(open).toHaveAttribute("target", "_blank");
  await expect(open).toHaveAttribute("rel", "noopener noreferrer");
});

test("a HEIC still converting waits, then shows the copy when it's ready", async ({ page, archive }) => {
  const heic = archive.asset("IMG_0002.HEIC", { mime: "image/heic", derivative: "not-needed" }, {
    info: { derivative: "pending", renditions: { original: { mime: "image/heic", size: 10 } } },
  });
  const { dialog } = await openViewer(page, "IMG_0002.HEIC");
  await expect(dialog.getByText("Your PC is still making a viewable copy.")).toBeVisible();

  const blob = archive.blobOf(heic.id);
  blob.info = { ...blob.info, derivative: "ready", renditions: { ...blob.info.renditions, display: { mime: "image/jpeg", size: 9 } } };
  await dialog.getByRole("button", { name: "Check again" }).click();
  await expect(dialog.getByRole("img", { name: "IMG_0002.HEIC" })).toHaveAttribute("src", renditionPattern("display"));
  expect(archive.count(/^api POST .*\/view$/)).toBe(1);
});

test("Check again after the first view grant ran out uses the fresh one the links got", async ({ page, archive }) => {
  await page.clock.install();
  const heic = archive.asset("IMG_0002.HEIC", { mime: "image/heic", derivative: "not-needed" }, {
    info: { derivative: "pending", renditions: { original: { mime: "image/heic", size: 10 } } },
  });
  const { dialog } = await openViewer(page, "IMG_0002.HEIC");
  await expect(dialog.getByText("Your PC is still making a viewable copy.")).toBeVisible();
  archive.expireViewGrants();
  await page.clock.runFor(30 * 60_000);
  await expect.poll(() => viewGrants(archive)).toBe(2);

  const blob = archive.blobOf(heic.id);
  blob.info = { ...blob.info, derivative: "ready", renditions: { ...blob.info.renditions, display: { mime: "image/jpeg", size: 9 } } };
  await dialog.getByRole("button", { name: "Check again" }).click();
  await expect(dialog.getByRole("img", { name: "IMG_0002.HEIC" })).toHaveAttribute("src", /\/display\?grant=view\.[^.]+\.2$/);
});

test("without ffmpeg there's no playable copy yet; the original can still be tried", async ({ page, archive }) => {
  archive.asset("IMG_0003.MOV", { mime: "video/quicktime", derivative: "no-transcoder" }, {
    info: { derivative: "no-transcoder" },
  });
  const { dialog } = await openViewer(page, "IMG_0003.MOV");
  await expect(dialog.getByText(/No playable copy yet/)).toBeVisible();
  await expect(dialog.getByRole("link", { name: "Download original" })).toBeVisible();
  await dialog.getByRole("button", { name: "Try the original" }).click();
  await expect(dialog.locator("video")).toHaveAttribute("src", renditionPattern("original"));
});

test("with the PC off, View says it can't be reached and tries again on request", async ({ page, archive }) => {
  archive.storeOff = true;
  archive.asset("beach.jpg");
  const { dialog } = await openViewer(page, "beach.jpg");
  await expect(dialog.getByRole("alert")).toHaveText("Your PC can't be reached right now. It may be off.");
  archive.storeOff = false;
  await dialog.getByRole("button", { name: "Try again" }).click();
  await expect(dialog.getByRole("img", { name: "beach.jpg" })).toBeVisible();
});

test("a PC that takes the connection but never answers gets a time limit, then Try again", async ({ page, archive }) => {
  await page.clock.install();
  archive.asset("beach.jpg");
  archive.holds.push({ method: "GET", path: /^\/blobs\/[0-9a-f]{32}$/, times: 1 });
  const { dialog } = await openViewer(page, "beach.jpg");
  await expect.poll(() => archive.count(/^store GET \/blobs\/[0-9a-f]{32}$/)).toBe(1);
  await expect(dialog.getByText("Getting the file from your PC…")).toBeVisible();
  await page.clock.runFor(15_000);
  await expect(dialog.getByRole("alert")).toHaveText("Your PC can't be reached right now. It may be off.");
  await dialog.getByRole("button", { name: "Try again" }).click();
  await expect(dialog.getByRole("img", { name: "beach.jpg" })).toBeVisible();
});

const viewGrants = (archive: MockArchive) => archive.count(/^api POST .*\/view$/);

test("a picture whose bytes fail once loads again quietly, with no new grant", async ({ page, archive }) => {
  archive.asset("beach.jpg", {}, { serving: { failWholeTimes: 1 } });
  const { dialog } = await openViewer(page, "beach.jpg");
  const image = dialog.getByRole("img", { name: "beach.jpg" });
  await expect.poll(() => image.evaluate((element: HTMLImageElement) => element.naturalWidth)).toBe(2);
  await expect(dialog.getByRole("alert")).toHaveCount(0);
  expect(viewGrants(archive)).toBe(1);
});

test("a picture whose bytes the PC still can't send offers Try again", async ({ page, archive }) => {
  archive.asset("beach.jpg", {}, { serving: { failWholeTimes: 1, failRangesFrom: 0, failTimes: 1 } });
  const { dialog } = await openViewer(page, "beach.jpg");
  await expect(dialog.getByRole("alert")).toHaveText("The connection to your PC dropped.");
  await dialog.getByRole("button", { name: "Try again" }).click();
  const image = dialog.getByRole("img", { name: "beach.jpg" });
  await expect.poll(() => image.evaluate((element: HTMLImageElement) => element.naturalWidth)).toBe(2);
});

test("a grant the store refuses is renewed once; bytes that fail with a good grant say so", async ({ page, archive }) => {
  archive.refuseRenditionGrants = 1;
  archive.asset("beach.jpg");
  archive.asset("broken.png", { mime: "image/png", uploadedAt: "2026-01-01T00:00:00.000Z" }, {
    renditions: { original: { mime: "image/png", body: Buffer.from("not a png") } },
  });
  const { dialog } = await openViewer(page, "beach.jpg");
  const image = dialog.getByRole("img", { name: "beach.jpg" });
  await expect.poll(() => image.evaluate((element: HTMLImageElement) => element.naturalWidth)).toBe(2);
  expect(viewGrants(archive)).toBe(2);
  await page.keyboard.press("Escape");
  await expect(dialog).toHaveCount(0);

  if (await page.getByRole("button", { name: "Close details" }).isVisible()) {
    await page.getByRole("button", { name: "Close details" }).click();
  }
  await page.getByRole("button", { name: /broken\.png/ }).click();
  await page.getByRole("button", { name: "View", exact: true }).click();
  await expect(page.getByRole("dialog").getByRole("alert")).toHaveText(
    "This image couldn't be shown here. Download it to open it on this device.",
  );
  expect(viewGrants(archive)).toBe(3);
});

test("a grant refused again after renewing shows the failure instead of asking forever", async ({ page, archive }) => {
  archive.refuseRenditionGrants = 5;
  archive.asset("song.mp3", { mime: "audio/mpeg" });
  const { dialog } = await openViewer(page, "song.mp3");
  await expect(dialog.getByRole("alert")).toHaveText("Access to this file ran out. Try again.");
  await page.waitForTimeout(500);
  expect(viewGrants(archive)).toBe(2);
});

/** About 26 s of audio, served 32 KB at a time, so seeking asks the store for more. */
function longSong(archive: MockArchive, failRangesFrom?: number) {
  return archive.asset("long.mp3", { mime: "audio/mpeg" }, {
    renditions: { original: { mime: "audio/mpeg", body: silentMp3(1000) } },
    serving: { rangeBytes: 32 * 1024, failRangesFrom },
  });
}

async function seekAndPlay(page: Page, seconds: number) {
  await page.locator("audio").evaluate((element: HTMLAudioElement, to) => {
    element.muted = true;
    element.currentTime = to;
    void element.play().catch(() => {});
  }, seconds);
}

test("a store that fails later ranges after a good start shows the failure once, with no new grants", async ({ page, archive }) => {
  longSong(archive, 32 * 1024);
  const { dialog } = await openViewer(page, "long.mp3");
  const audio = dialog.locator("audio");
  await expect.poll(() => audio.evaluate((element: HTMLAudioElement) => element.readyState)).toBeGreaterThanOrEqual(1);
  await seekAndPlay(page, 15);
  await expect(dialog.getByRole("alert")).toHaveText("The connection to your PC dropped.");
  await page.waitForTimeout(2000);
  expect(viewGrants(archive)).toBe(1);
  expect(archive.count(/^store GET \/blobs\/[0-9a-f]{32}$/)).toBe(2);
});

test("a hiccup that is over when the PC is asked: the player loads again quietly and carries on", async ({ page, archive }) => {
  const song = longSong(archive, 32 * 1024);
  archive.blobOf(song.id).serving.failTimes = 1;
  const { dialog } = await openViewer(page, "long.mp3");
  const audio = dialog.locator("audio");
  await expect.poll(() => audio.evaluate((element: HTMLAudioElement) => element.readyState)).toBeGreaterThanOrEqual(1);
  await seekAndPlay(page, 15);
  await expect.poll(() => archive.count(/^store GET \/blobs\/[0-9a-f]{32}$/)).toBe(2);
  await expect.poll(() => audio.evaluate((element: HTMLAudioElement) => element.currentTime)).toBeGreaterThanOrEqual(15);
  await expect.poll(() => audio.evaluate((element: HTMLAudioElement) => element.readyState)).toBeGreaterThanOrEqual(1);
  await expect(dialog.getByRole("alert")).toHaveCount(0);
  expect(viewGrants(archive)).toBe(1);
});

test("a second hiccup after the player played on gets its own quiet reload, not a can't-play message", async ({ page, archive }) => {
  const song = longSong(archive, 32 * 1024);
  const serving = archive.blobOf(song.id).serving;
  serving.failTimes = 1;
  const { dialog } = await openViewer(page, "long.mp3");
  const audio = dialog.locator("audio");
  const time = () => audio.evaluate((element: HTMLAudioElement) => element.currentTime);
  await expect.poll(() => audio.evaluate((element: HTMLAudioElement) => element.readyState)).toBeGreaterThanOrEqual(1);
  await seekAndPlay(page, 15);
  await expect.poll(() => archive.count(/^store GET \/blobs\/[0-9a-f]{32}$/)).toBe(2);
  await expect.poll(time, { timeout: 15_000 }).toBeGreaterThanOrEqual(17);
  // Everything after 15 s is in, so the next request the player makes is for the seek below.
  const bufferedToEnd = () =>
    audio.evaluate((element: HTMLAudioElement) => {
      const { buffered, duration } = element;
      return buffered.length > 0 && buffered.end(buffered.length - 1) >= duration - 0.1;
    });
  await expect.poll(bufferedToEnd).toBe(true);

  serving.failTimes = 1;
  await seekAndPlay(page, 5);
  await expect.poll(() => archive.count(/^store GET \/blobs\/[0-9a-f]{32}$/)).toBe(3);
  await expect.poll(() => serving.failTimes).toBe(0);
  const alert = dialog.getByRole("alert");
  const outcome = async () => ((await alert.count()) > 0 ? alert.innerText() : (await time()) >= 6 ? "playing on" : "waiting");
  await expect.poll(outcome, { timeout: 15_000 }).toBe("playing on");
  expect(viewGrants(archive)).toBe(1);
});

test("a PC that goes away mid-play is a dropped connection, and Try again picks up once it's back", async ({ page, archive }) => {
  longSong(archive);
  const { dialog } = await openViewer(page, "long.mp3");
  const audio = dialog.locator("audio");
  await expect.poll(() => audio.evaluate((element: HTMLAudioElement) => element.readyState)).toBeGreaterThanOrEqual(1);
  archive.storeOffBehindTunnel = true;
  archive.storeOff = true;
  await seekAndPlay(page, 15);
  await expect(dialog.getByRole("alert")).toHaveText("The connection to your PC dropped.");
  archive.storeOff = false;
  await dialog.getByRole("button", { name: "Try again" }).click();
  await expect.poll(() => dialog.locator("audio").evaluate((element: HTMLAudioElement) => element.readyState)).toBeGreaterThanOrEqual(1);
  await expect(dialog.getByRole("alert")).toHaveCount(0);
});

test("an MP4 the browser can't read while the PC answers says so at once, with no Try again", async ({ page, archive }) => {
  // The boxes only, no real frames: Chromium reports it as a network failure (PIPELINE_ERROR_READ).
  const body = await readFile(new URL("./mock/boxes-h264-2021-03-04.mp4", import.meta.url));
  archive.asset("boxes.mp4", { mime: "video/mp4" }, { renditions: { original: { mime: "video/mp4", body } } });
  const { dialog } = await openViewer(page, "boxes.mp4");
  await expect(dialog.getByRole("alert")).toHaveText(
    "This browser can't play this file. Download it to open it on this device.",
  );
  await expect(dialog.getByRole("button", { name: "Try again" })).toHaveCount(0);
  await expect(dialog.getByRole("link", { name: "Download original" })).toBeVisible();
  expect(archive.count(/^store GET \/blobs\/[0-9a-f]{32}$/)).toBeGreaterThanOrEqual(2);
});

test("a video that loads with no picture says the picture can't be shown here", async ({ page, archive }) => {
  // Sound only, as an HEVC MOV is in a browser without HEVC.
  archive.asset("IMG_0004.MOV", { mime: "video/quicktime", derivative: "no-transcoder" }, {
    info: { derivative: "no-transcoder" },
    renditions: { original: { mime: "video/quicktime", body: silentMp3(200) } },
  });
  const { dialog } = await openViewer(page, "IMG_0004.MOV");
  await dialog.getByRole("button", { name: "Try the original" }).press("Enter");
  const alert = dialog.getByRole("alert");
  await expect(alert).toHaveText("This browser can't show this video's picture. Download it to open it on this device.");
  await expect(dialog.locator("video")).toHaveCount(0);
  await expect(alert, "the keyboard's place stays in the viewer").toBeFocused();
  await page.keyboard.press("Tab");
  await expect(dialog.getByRole("link", { name: "Download original" })).toBeFocused();
});

test("a grant that runs out mid-play is renewed and playback carries on from where it was", async ({ page, archive }) => {
  longSong(archive);
  const { dialog } = await openViewer(page, "long.mp3");
  const audio = dialog.locator("audio");
  await expect.poll(() => audio.evaluate((element: HTMLAudioElement) => element.readyState)).toBeGreaterThanOrEqual(1);
  archive.expireViewGrants();
  await seekAndPlay(page, 15);
  await expect.poll(() => viewGrants(archive)).toBe(2);
  await expect(audio).toHaveAttribute("src", /grant=view\.[^.]+\.2$/);
  await expect.poll(() => audio.evaluate((element: HTMLAudioElement) => element.currentTime)).toBeGreaterThanOrEqual(15);
  await expect(dialog.getByRole("alert")).toHaveCount(0);
});

test("Download original and Open PDF get a fresh grant before theirs runs out", async ({ page, archive }) => {
  await page.clock.install();
  archive.asset("notes.pdf", { mime: "application/pdf" });
  const { dialog } = await openViewer(page, "notes.pdf");
  const download = dialog.getByRole("link", { name: "Download original" });
  const open = dialog.getByRole("link", { name: "Open PDF" });
  await expect(download).toHaveAttribute("href", /grant=view\.[^.]+\.1&/);
  await page.clock.runFor(28 * 60_000);
  expect(viewGrants(archive)).toBe(1);
  await page.clock.runFor(2 * 60_000);
  await expect.poll(() => viewGrants(archive)).toBe(2);
  await expect(download).toHaveAttribute("href", /grant=view\.[^.]+\.2&/);
  await expect(open).toHaveAttribute("href", /grant=view\.[^.]+\.2$/);
});

test("a link grant renewal that fails is tried again a minute later", async ({ page, archive }) => {
  await page.clock.install();
  archive.asset("notes.pdf", { mime: "application/pdf" });
  const { dialog } = await openViewer(page, "notes.pdf");
  const download = dialog.getByRole("link", { name: "Download original" });
  await expect(download).toHaveAttribute("href", /grant=view\.[^.]+\.1&/);
  archive.fail("POST", /^\/api\/assets\/[^/]+\/view$/, 503, "database_unavailable", "Down.");
  await page.clock.runFor(29 * 60_000);
  await expect.poll(() => archive.count(/^api POST \/api\/assets\/[^/]+\/view$/)).toBe(2);
  await expect(download).toHaveAttribute("href", /grant=view\.[^.]+\.1&/);
  await page.clock.runFor(60_000);
  await expect.poll(() => archive.count(/^api POST \/api\/assets\/[^/]+\/view$/)).toBe(3);
  await expect(download).toHaveAttribute("href", /grant=view\.[^.]+\.2&/);
});

test("Back closes the viewer and leaves the details as they were", async ({ page, archive }) => {
  const trips = archive.folder("Trips");
  archive.asset("in-trips.jpg", { folderId: trips.id });
  await page.goto("/");
  await page.getByRole("list", { name: "Folders and files" }).getByRole("link", { name: /Trips/ }).click();
  await page.getByRole("button", { name: /in-trips\.jpg/ }).click();
  const view = page.getByRole("button", { name: "View", exact: true });
  await view.click();
  await expect(page.getByRole("dialog", { name: "in-trips.jpg" })).toBeVisible();
  await page.goBack();
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(page.getByRole("heading", { level: 2, name: "Trips", exact: true })).toBeVisible();
  await expect(page.getByRole("complementary", { name: "in-trips.jpg" })).toBeVisible();
  await expect(view).toBeFocused();

  await view.click();
  await page.keyboard.press("Escape");
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await page.goForward();
  await expect(page.getByRole("dialog")).toHaveCount(0);
});
