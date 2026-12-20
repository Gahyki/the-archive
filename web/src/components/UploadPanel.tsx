import { useEffect, useRef } from "react";
import { formatBytes } from "../contract/bytes.js";
import type { UploadItem } from "../upload/useUploads.js";
import { buttonClass, focusRingClass } from "./ui.js";

type UploadPanelProps = {
  items: readonly UploadItem[];
  onCancel: (key: string) => void;
  onRetry: (key: string) => void;
  onDismiss: (key: string) => void;
  onClearFinished: () => void;
  /** The panel floats over the page; the page keeps this much room at its end so nothing stays under it. */
  onHeightChange: (height: number) => void;
  /** Phones: the details cover it. */
  inert: boolean;
};

function statusText(item: UploadItem): string {
  const percent = item.size > 0 ? Math.floor((item.sent / item.size) * 100) : 0;
  switch (item.state) {
    case "queued":
      return "Waiting";
    case "starting":
      return "Starting…";
    case "sending":
      return `${percent}% · ${formatBytes(item.sent)} of ${formatBytes(item.size)}`;
    case "finishing":
      return "Finishing…";
    case "done":
      return "Uploaded";
    case "cancelled":
      return "Cancelled";
    default:
      return item.message ?? "Failed";
  }
}

const smallButton = `rounded-full border border-white/15 px-3 py-1 text-[10px] uppercase tracking-[0.2em] text-white/70 hover:border-white/40 hover:text-white ${focusRingClass}`;

export function UploadPanel(props: UploadPanelProps) {
  const { items, onCancel, onRetry, onDismiss, onClearFinished, onHeightChange } = props;
  const panel = useRef<HTMLElement>(null);
  const shown = items.length > 0;

  useEffect(() => {
    const element = panel.current;
    if (!shown || !element) {
      return;
    }
    const observer = new ResizeObserver(() => onHeightChange(element.getBoundingClientRect().height));
    observer.observe(element);
    return () => {
      observer.disconnect();
      onHeightChange(0);
    };
  }, [shown, onHeightChange]);

  if (!shown) {
    return null;
  }
  const finished = items.some((item) => item.state === "done" || item.state === "cancelled");
  return (
    <section
      ref={panel}
      inert={props.inert}
      aria-label="Uploads"
      className="fixed inset-x-0 bottom-0 z-10 max-h-[45dvh] overflow-y-auto border-t border-white/15 bg-neutral-950/95 backdrop-blur-sm sm:inset-x-auto sm:right-4 sm:bottom-4 sm:w-96 sm:rounded-lg sm:border"
    >
      <div className="flex items-center justify-between gap-2 border-b border-white/10 px-4 py-2">
        <h2 className="text-[11px] uppercase tracking-[0.3em] text-white/50">Uploads</h2>
        {finished ? (
          <button type="button" onClick={onClearFinished} className={buttonClass}>
            Clear finished
          </button>
        ) : null}
      </div>
      <ul className="divide-y divide-white/5">
        {items.map((item) => {
          const active = item.state === "starting" || item.state === "sending" || item.state === "finishing";
          return (
            <li key={item.key} className="space-y-2 px-4 py-3" data-upload-state={item.state}>
              <div className="flex items-start justify-between gap-2">
                <p className="min-w-0 truncate text-sm text-white/85">{item.name}</p>
                <div className="flex shrink-0 gap-1.5">
                  {active || item.state === "queued" ? (
                    <button
                      type="button"
                      onClick={() => onCancel(item.key)}
                      aria-label={`Cancel upload of ${item.name}`}
                      className={smallButton}
                    >
                      Cancel
                    </button>
                  ) : null}
                  {item.state === "failed" && item.retryable ? (
                    <button
                      type="button"
                      onClick={() => onRetry(item.key)}
                      aria-label={`Retry upload of ${item.name}`}
                      className={smallButton}
                    >
                      Retry
                    </button>
                  ) : null}
                  {item.state === "failed" ? (
                    <button
                      type="button"
                      onClick={() => onDismiss(item.key)}
                      aria-label={`Dismiss ${item.name}`}
                      className={smallButton}
                    >
                      Dismiss
                    </button>
                  ) : null}
                </div>
              </div>
              {active || item.state === "queued" ? (
                <progress
                  value={item.sent}
                  max={item.size}
                  aria-label={`Upload of ${item.name}`}
                  className="block h-1 w-full appearance-none overflow-hidden rounded bg-white/10 [&::-moz-progress-bar]:bg-white [&::-webkit-progress-bar]:bg-white/10 [&::-webkit-progress-value]:bg-white"
                />
              ) : null}
              <p
                className={`text-xs ${item.state === "failed" ? "text-rose-300" : "text-white/55"}`}
                role={item.state === "failed" ? "alert" : undefined}
              >
                {statusText(item)}
              </p>
            </li>
          );
        })}
      </ul>
    </section>
  );
}
