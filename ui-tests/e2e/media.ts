import type { Page } from "@playwright/test";
import type { PickedFile } from "./support.ts";

// Files the fixtures don't have, made at run time: real ones by this browser (an H.264 MP4, a WebP),
// and an M4A that holds the boxes only (no real sound), like the store's own MOV and HEIC fixtures.

/** About 1.5 s of an H.264 MP4, made by this browser's own recorder (the kind Android phones save). */
export async function recordMp4(page: Page, name: string): Promise<PickedFile> {
  const recorder = await page.context().newPage();
  const base64 = await recorder.evaluate(async () => {
    const canvas = document.createElement("canvas");
    canvas.width = 160;
    canvas.height = 120;
    const context = canvas.getContext("2d");
    const media = new MediaRecorder(canvas.captureStream(30), { mimeType: "video/mp4;codecs=avc1.42E01E" });
    const chunks: Blob[] = [];
    media.ondataavailable = (event) => chunks.push(event.data);
    let frame = 0;
    const draw = () => {
      if (context) {
        context.fillStyle = `hsl(${frame * 12} 80% 50%)`;
        context.fillRect(0, 0, 160, 120);
      }
      frame += 1;
    };
    draw();
    const timer = setInterval(draw, 33);
    const stopped = new Promise((resolve) => {
      media.onstop = resolve;
    });
    media.start();
    await new Promise((resolve) => setTimeout(resolve, 1500));
    media.stop();
    await stopped;
    clearInterval(timer);
    const bytes = new Uint8Array(await new Blob(chunks).arrayBuffer());
    let text = "";
    for (const byte of bytes) {
      text += String.fromCharCode(byte);
    }
    return btoa(text);
  });
  await recorder.close();
  return { name, mimeType: "video/mp4", buffer: Buffer.from(base64, "base64") };
}

export function canRecordMp4(page: Page): Promise<boolean> {
  return page.evaluate(() => MediaRecorder.isTypeSupported("video/mp4;codecs=avc1.42E01E"));
}

/** A 6x4 WebP drawn by this browser. */
export async function webp(page: Page, name: string): Promise<PickedFile> {
  const url = await page.evaluate(() => {
    const canvas = document.createElement("canvas");
    canvas.width = 6;
    canvas.height = 4;
    const context = canvas.getContext("2d");
    if (context) {
      context.fillStyle = "#2a7";
      context.fillRect(0, 0, 6, 4);
    }
    return canvas.toDataURL("image/webp");
  });
  if (!url.startsWith("data:image/webp;base64,")) {
    throw new Error("this browser can't encode WebP");
  }
  return { name, mimeType: "image/webp", buffer: Buffer.from(url.slice("data:image/webp;base64,".length), "base64") };
}

const u16 = (value: number) => Buffer.from([(value >> 8) & 0xff, value & 0xff]);
const u32 = (value: number) => {
  const bytes = Buffer.alloc(4);
  bytes.writeUInt32BE(value);
  return bytes;
};
const text = (value: string) => Buffer.from(value, "latin1");

function box(type: string, ...parts: Buffer[]): Buffer {
  const body = Buffer.concat(parts);
  return Buffer.concat([u32(8 + body.length), text(type), body]);
}

function fullBox(type: string, version: number, flags: number, ...parts: Buffer[]): Buffer {
  return box(type, Buffer.from([version, (flags >> 16) & 0xff, (flags >> 8) & 0xff, flags & 0xff]), ...parts);
}

/** 1904-01-01 to 1970-01-01, the MP4 epoch's offset. */
const SECONDS_1904_TO_1970 = 2_082_844_800;

/** An M4A (AAC in MP4) holding the boxes only, made on `created` (UTC). */
export function m4aBoxes(name: string, created: Date): PickedFile {
  const seconds = Math.floor(created.getTime() / 1000) + SECONDS_1904_TO_1970;
  const ftyp = box("ftyp", text("M4A "), u32(0x200), text("M4A "), text("mp42"), text("isom"));
  const mvhd = fullBox(
    "mvhd",
    0,
    0,
    u32(seconds),
    u32(seconds),
    u32(1000),
    u32(2000),
    u32(0x00010000),
    u16(0x0100),
    Buffer.alloc(10 + 36 + 24),
    u32(2),
  );
  const sound = box("mp4a", Buffer.alloc(6), u16(1), Buffer.alloc(8), u16(2), u16(16), u16(0), u16(0), u32(44100 * 65536));
  const stbl = box(
    "stbl",
    fullBox("stsd", 0, 0, u32(1), sound),
    fullBox("stts", 0, 0, u32(0)),
    fullBox("stsc", 0, 0, u32(0)),
    fullBox("stsz", 0, 0, u32(0), u32(0)),
    fullBox("stco", 0, 0, u32(0)),
  );
  const hdlr = fullBox("hdlr", 0, 0, u32(0), text("soun"), Buffer.alloc(12), Buffer.from([0]));
  const trak = box(
    "trak",
    fullBox("tkhd", 0, 3, u32(0), u32(0), u32(1), u32(0), u32(2000), Buffer.alloc(60)),
    box("mdia", fullBox("mdhd", 0, 0, u32(0), u32(0), u32(1000), u32(2000), u32(0)), hdlr, box("minf", stbl)),
  );
  const buffer = Buffer.concat([ftyp, box("moov", mvhd, trak), box("mdat", Buffer.alloc(64, 0x5a))]);
  return { name, mimeType: "audio/mp4", buffer };
}
