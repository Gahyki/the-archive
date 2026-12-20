import { useCallback, useEffect, useEffectEvent, useMemo, useRef, useState } from "react";
import type { Asset } from "../contract/assets.js";
import type { UploadGrantResponse } from "../contract/uploads.js";
import { api } from "../api/instance.js";
import { isAbortError, RequestError } from "../lib/requestError.js";
import { prepareUpload, releaseUpload, runUpload, UploadFailedError, type UploadPhase } from "./engine.js";
import { createUploadTransport } from "./transport.js";

export type UploadState = "queued" | UploadPhase | "done" | "failed" | "cancelled";

export type UploadItem = {
  key: string;
  name: string;
  size: number;
  folderId: string;
  state: UploadState;
  sent: number;
  message: string | null;
  /** Set when Retry can carry on from where the store has it. */
  resume: UploadGrantResponse | null;
  /** False when the same file can only be refused again: empty, too big or a type Archive doesn't take. */
  retryable: boolean;
};

const PROGRESS_EVERY_MS = 200;
let nextKey = 0;

/** A queue of uploads, one at a time; finished assets go to onUploaded. */
export function useUploads(onUploaded: (asset: Asset) => void) {
  const [items, setItems] = useState<UploadItem[]>([]);
  const files = useRef(new Map<string, File>());
  const controllers = useRef(new Map<string, AbortController>());
  const running = useRef<string | null>(null);
  const itemsNow = useRef(items);
  const uploaded = useEffectEvent(onUploaded);
  const transport = useMemo(() => createUploadTransport(api), []);

  const patch = useCallback((key: string, change: Partial<UploadItem>) => {
    setItems((list) => list.map((item) => (item.key === key ? { ...item, ...change } : item)));
  }, []);

  const release = useCallback(
    (resume: UploadGrantResponse | null) => {
      if (resume) {
        releaseUpload(transport, resume);
      }
    },
    [transport],
  );

  useEffect(() => {
    itemsNow.current = items;
    if (running.current !== null) {
      return;
    }
    const next = items.find((item) => item.state === "queued");
    const file = next ? files.current.get(next.key) : undefined;
    if (!next || !file) {
      return;
    }
    const { key } = next;
    running.current = key;
    const controller = new AbortController();
    controllers.current.set(key, controller);
    patch(key, { state: "starting", message: null });
    let lastReport = 0;
    runUpload(file, next.folderId, transport, {
      signal: controller.signal,
      resume: next.resume,
      onPhase: (phase) => patch(key, { state: phase }),
      onProgress: (sent, total) => {
        const now = Date.now();
        if (sent === total || now - lastReport >= PROGRESS_EVERY_MS) {
          lastReport = now;
          patch(key, { sent });
        }
      },
    })
      .then((asset) => {
        files.current.delete(key);
        patch(key, { state: "done", sent: next.size, resume: null });
        uploaded(asset);
      })
      .catch((error: unknown) => {
        if (isAbortError(error)) {
          files.current.delete(key);
          patch(key, { state: "cancelled", resume: null, message: null });
          return;
        }
        const resume = error instanceof UploadFailedError ? error.resume : null;
        const message = error instanceof Error ? error.message : "The upload failed.";
        const cause = error instanceof UploadFailedError ? error.cause : null;
        const refusesFile =
          cause instanceof RequestError && (cause.code === "payload_too_large" || cause.code === "unsupported_type");
        patch(key, { state: "failed", message, resume, retryable: !refusesFile });
      })
      .finally(() => {
        controllers.current.delete(key);
        running.current = null;
        setItems((list) => [...list]);
      });
  }, [items, patch, transport]);

  const hasActive = items.some((item) => item.state !== "done" && item.state !== "failed" && item.state !== "cancelled");
  useEffect(() => {
    if (!hasActive) {
      return;
    }
    const warn = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, [hasActive]);

  const add = useCallback((picked: Iterable<File>, folderId: string) => {
    const added: UploadItem[] = [];
    for (const file of picked) {
      nextKey += 1;
      const key = `upload-${nextKey}`;
      const prepared = prepareUpload(file, folderId);
      const base = { key, name: file.name, size: file.size, folderId, sent: 0, resume: null };
      if (prepared.ok) {
        files.current.set(key, file);
        added.push({ ...base, state: "queued", message: null, retryable: true });
      } else {
        added.push({ ...base, state: "failed", message: prepared.message, retryable: false });
      }
    }
    setItems((list) => [...list, ...added]);
  }, []);

  const cancel = useCallback(
    (key: string) => {
      const controller = controllers.current.get(key);
      if (controller) {
        controller.abort();
        return;
      }
      const item = itemsNow.current.find((entry) => entry.key === key);
      if (item?.state !== "queued" && item?.state !== "failed") {
        return;
      }
      release(item.resume);
      files.current.delete(key);
      patch(key, { state: "cancelled", resume: null, message: null });
    },
    [patch, release],
  );

  const retry = useCallback(
    (key: string) => {
      if (files.current.has(key)) {
        patch(key, { state: "queued", message: null });
      }
    },
    [patch],
  );

  const dismiss = useCallback(
    (key: string) => {
      const item = itemsNow.current.find((entry) => entry.key === key);
      if (item?.state === "failed") {
        release(item.resume);
      }
      files.current.delete(key);
      setItems((list) => list.filter((entry) => entry.key !== key));
    },
    [release],
  );

  const clearFinished = useCallback(() => {
    setItems((list) => list.filter((item) => item.state !== "done" && item.state !== "cancelled"));
  }, []);

  return { items, add, cancel, retry, dismiss, clearFinished };
}
