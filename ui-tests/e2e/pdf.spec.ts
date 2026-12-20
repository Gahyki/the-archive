import type { Page } from "@playwright/test";
import { storeUrl } from "../ports.ts";
import { expect, fixture, newFolder, select, test, uniqueName, upload } from "./support.ts";

// A PDF from the store: served as a PDF under the store's sandbox CSP, never as a page, and shown by the
// browser's own viewer on the store's origin.

/** Chromium's built-in PDF viewer extension. */
const PDF_VIEWER = "chrome-extension://mhjfbmdgcfjbbpaeojofohoefgiehjai/";

async function openViewer(page: Page, name: string) {
  const details = await select(page, name);
  await details.getByRole("button", { name: "View", exact: true }).click();
  const dialog = page.getByRole("dialog", { name });
  await expect(dialog).toBeVisible();
  return dialog;
}

test("a PDF opens from the store's origin as a PDF, never as a page, in the browser's own viewer", async ({
  watched: page,
  request,
}) => {
  await newFolder(page, uniqueName("Papers"));
  await upload(page, [await fixture("one-page.pdf", "application/pdf", "Tax return.pdf")]);

  const pdf = await openViewer(page, "Tax return.pdf");
  const href = await pdf.getByRole("link", { name: "Open PDF" }).getAttribute("href");
  expect(href).toMatch(new RegExp(`^${storeUrl}/blobs/[0-9a-f]{32}/original\\?grant=`));
  const answer = await request.get(href ?? "");
  expect(answer.status()).toBe(200);
  expect(answer.headers()["content-type"]).toBe("application/pdf");
  expect(answer.headers()["content-disposition"]).toMatch(/^inline; filename="Tax return\.pdf"/);
  expect(answer.headers()["content-security-policy"]).toContain("sandbox");
  expect(answer.headers()["x-content-type-options"]).toBe("nosniff");
  expect(answer.headers()["cache-control"]).toBe("no-store");
  expect(Buffer.from(await answer.body())).toEqual((await fixture("one-page.pdf", "application/pdf")).buffer);
  await expect(pdf.getByRole("link", { name: "Download original" })).toHaveAttribute("href", /download=1/);

  // Chromium's own viewer shows it on the store's origin, under the sandbox CSP. The viewer's <embed> isn't in
  // the light DOM; its own frame showing up is what proves the PDF rendered. The headless shell has no viewer
  // and downloads it instead; on GitHub's runners this spec runs in full Chromium, so the viewer must be there.
  const viewer = await page.context().newPage();
  try {
    const hasViewer = await viewer.evaluate(() => navigator.pdfViewerEnabled);
    if (process.env.GITHUB_ACTIONS === "true") {
      expect(hasViewer, "CI runs this spec in full Chromium").toBe(true);
    }
    if (hasViewer) {
      const opened = await viewer.goto(href ?? "");
      const headers = await opened?.allHeaders();
      expect(headers?.["content-type"]).toBe("application/pdf");
      expect(headers?.["content-security-policy"]).toContain("sandbox");
      await expect.poll(() => viewer.frames().some((frame) => frame.url().startsWith(PDF_VIEWER))).toBe(true);
    } else {
      const download = viewer.waitForEvent("download");
      await viewer.goto(href ?? "").catch(() => undefined);
      expect((await download).suggestedFilename()).toBe("Tax return.pdf");
      test.info().annotations.push({ type: "note", description: "This Chromium has no PDF viewer (headless shell), so it downloaded the PDF." });
    }
  } finally {
    await viewer.close();
  }
});
