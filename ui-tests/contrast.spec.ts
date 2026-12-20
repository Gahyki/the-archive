import type { Page } from "@playwright/test";
import { expect, test } from "./fixtures.ts";

/**
 * Every visible piece of text against what is painted under it, by the WCAG
 * formula: 4.5:1 for small text, 3:1 for large. Colours are composited on a
 * canvas, so Tailwind's oklab-with-alpha shades count as what they look like.
 * aria-hidden marks and disabled controls are left out, as WCAG allows.
 */
async function lowContrast(page: Page): Promise<string[]> {
  return page.evaluate(() => {
    const canvas = document.createElement("canvas");
    canvas.width = 1;
    canvas.height = 1;
    const context = canvas.getContext("2d", { willReadFrequently: true });
    if (!context) {
      throw new Error("no canvas");
    }
    const transparent = (color: string) => color === "transparent" || /\/ 0\)$|, 0\)$/.test(color);
    const luminance = ([r, g, b]: number[]) => {
      const linear = (value: number) => {
        const c = value / 255;
        return c <= 0.03928 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
      };
      return 0.2126 * linear(r ?? 0) + 0.7152 * linear(g ?? 0) + 0.0722 * linear(b ?? 0);
    };
    const pixel = () => Array.from(context.getImageData(0, 0, 1, 1).data.slice(0, 3));
    const found: string[] = [];
    for (const element of Array.from(document.querySelectorAll<HTMLElement>("body *"))) {
      const text = Array.from(element.childNodes)
        .filter((node) => node.nodeType === Node.TEXT_NODE)
        .map((node) => node.textContent ?? "")
        .join("")
        .trim();
      const box = element.getBoundingClientRect();
      if (!text || box.width <= 1 || box.height <= 1 || element.closest("[aria-hidden='true'], :disabled")) {
        continue;
      }
      const style = getComputedStyle(element);
      if (style.visibility === "hidden" || style.display === "none") {
        continue;
      }
      const chain: HTMLElement[] = [];
      for (let node: HTMLElement | null = element; node; node = node.parentElement) {
        chain.unshift(node);
      }
      context.globalCompositeOperation = "source-over";
      context.fillStyle = "#000";
      context.fillRect(0, 0, 1, 1);
      for (const node of chain) {
        const background = getComputedStyle(node).backgroundColor;
        if (!transparent(background)) {
          context.fillStyle = background;
          context.fillRect(0, 0, 1, 1);
        }
      }
      const under = pixel();
      context.fillStyle = style.color;
      context.fillRect(0, 0, 1, 1);
      const over = pixel();
      const [light, dark] = [luminance(over), luminance(under)].sort((a, b) => b - a);
      const ratio = ((light ?? 0) + 0.05) / ((dark ?? 0) + 0.05);
      const size = Number.parseFloat(style.fontSize);
      const large = size >= 24 || (size >= 18.66 && Number(style.fontWeight) >= 700);
      if (ratio < (large ? 3 : 4.5)) {
        found.push(`${ratio.toFixed(2)} ${size}px "${text.slice(0, 50)}"`);
      }
    }
    return found;
  });
}

test("small text everywhere is readable: list, hints, details, tag editor, uploads", async ({ page, archive }) => {
  archive.status = { state: "off", checkedAt: new Date().toISOString(), maxAgeSeconds: 60 };
  archive.folder("Trips");
  archive.asset("IMG_0420.HEIC", {
    mime: "image/heic",
    capturedOn: { year: 2010, month: 6, day: 15 },
    capturedOnSource: "file",
  });
  archive.asset("notes.pdf", { mime: "application/pdf", size: 900 });
  await page.goto("/");
  await expect(page.getByRole("button", { name: /notes\.pdf/ })).toBeVisible();
  await page.locator('input[type="file"]').setInputFiles({ name: "page.html", mimeType: "text/html", buffer: Buffer.from("<p>") });
  await expect(page.getByRole("region", { name: "Uploads" }).getByRole("alert")).toBeVisible();
  expect(await lowContrast(page)).toEqual([]);

  await page.getByRole("button", { name: /notes\.pdf/ }).click();
  await page.getByRole("complementary", { name: "notes.pdf" }).getByRole("button", { name: "Edit tags" }).click();
  await expect(page.getByRole("form", { name: "Edit tags" })).toBeVisible();
  expect(await lowContrast(page)).toEqual([]);
});
