// Sizes for people. The api's and the store's Kotlin formatters run the same cases (openapi/cases/bytes.json).
const BYTE_UNITS = ["KB", "MB", "GB", "TB"] as const;

/** 1024-based, labelled like Windows and Google Drive: "512 bytes", "1.5 MB", "12 GB". */
export function formatBytes(bytes: number): string {
  if (bytes < 1024) {
    return bytes === 1 ? "1 byte" : `${bytes} bytes`;
  }
  let value = bytes / 1024;
  let unit = 0;
  const rounded = (amount: number) => Number(amount.toFixed(amount < 10 ? 1 : 0));
  while (rounded(value) >= 1024 && unit < BYTE_UNITS.length - 1) {
    value /= 1024;
    unit += 1;
  }
  const digits = value < 10 ? 1 : 0;
  const text = new Intl.NumberFormat("en", { maximumFractionDigits: digits }).format(rounded(value));
  return `${text} ${BYTE_UNITS[unit]}`;
}

export function formatByteCount(bytes: number): string {
  return `${new Intl.NumberFormat("en").format(bytes)} ${bytes === 1 ? "byte" : "bytes"}`;
}
