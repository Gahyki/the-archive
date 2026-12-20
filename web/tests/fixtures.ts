import type { Asset } from "../src/contract/assets.js";
import type { BlobInfo } from "../src/contract/blobs.js";
import { type Folder, PUBLIC_ROOT_FOLDER_ID, SYSTEM_SUB } from "../src/contract/folders.js";
import type { UploadGrantResponse } from "../src/contract/uploads.js";

let counter = 1000;
export function uuid(): string {
  counter += 1;
  return `00000000-0000-4000-8000-${String(counter).padStart(12, "0")}`;
}

export const publicRoot: Folder = {
  id: PUBLIC_ROOT_FOLDER_ID,
  parentId: null,
  name: "Public",
  visibility: "public",
  ownerSub: SYSTEM_SUB,
  createdAt: "2026-01-01T00:00:00.000Z",
};

export function folder(name: string, parentId: string | null, extra: Partial<Folder> = {}): Folder {
  return {
    id: uuid(),
    parentId,
    name,
    visibility: "public",
    ownerSub: "test:owner",
    createdAt: "2026-01-02T00:00:00.000Z",
    ...extra,
  };
}

export function asset(name: string, extra: Partial<Asset> = {}): Asset {
  return {
    id: uuid(),
    folderId: PUBLIC_ROOT_FOLDER_ID,
    name,
    kind: "image",
    mime: "image/jpeg",
    size: 1234,
    uploadedAt: "2026-02-01T10:00:00.000Z",
    uploaderSub: "test:owner",
    uploaderEmail: "owner@example.com",
    capturedOn: null,
    capturedOnSource: null,
    people: [],
    derivative: "not-needed",
    ...extra,
  };
}

export const BLOB_ID = "0123456789abcdef0123456789abcdef";

export function blobInfo(extra: Partial<BlobInfo> = {}): BlobInfo {
  return {
    blobId: BLOB_ID,
    kind: "image",
    mime: "image/jpeg",
    size: 1234,
    capturedOn: null,
    derivative: "not-needed",
    renditions: { original: { mime: "image/jpeg", size: 1234 } },
    ...extra,
  };
}

export function grantResponse(uploadId: string, size: number, extra: Partial<UploadGrantResponse> = {}): UploadGrantResponse {
  return {
    upload: {
      id: uploadId,
      folderId: PUBLIC_ROOT_FOLDER_ID,
      name: "photo.jpg",
      size,
      mime: "image/jpeg",
      status: "pending",
      createdAt: "2026-02-01T10:00:00.000Z",
      expiresAt: "2026-02-02T10:00:00.000Z",
      assetId: null,
    },
    storeUrl: "http://127.0.0.1:4312",
    grant: "grant-1",
    grantExpiresAt: "2026-02-01T11:00:00.000Z",
    chunkBytes: 4,
    ...extra,
  };
}
