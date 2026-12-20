import { type ReactNode, useEffect, useId, useRef } from "react";
import { iconButtonClass } from "./ui.js";

type DialogProps = {
  title: string;
  onClose: () => void;
  children: ReactNode;
  size?: "narrow" | "wide";
  /** While its action runs: Esc and × do nothing, so nobody thinks they stopped it. */
  locked?: boolean;
};

/**
 * A modal <dialog>: traps focus, closes on Esc, and gives focus back to what
 * opened it. Focus starts on the element marked data-autofocus, if any.
 */
export function Dialog({ title, onClose, children, size = "narrow", locked = false }: DialogProps) {
  const ref = useRef<HTMLDialogElement>(null);
  const titleId = useId();

  useEffect(() => {
    const dialog = ref.current;
    const opener = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    if (dialog && !dialog.open) {
      dialog.showModal();
      dialog.querySelector<HTMLElement>("[data-autofocus]")?.focus();
    }
    return () => {
      dialog?.close();
      if (opener?.isConnected) {
        opener.focus();
      }
    };
  }, []);

  const width =
    size === "wide"
      ? "w-full max-w-none h-dvh max-h-none sm:h-auto sm:max-h-[calc(100dvh-2rem)] sm:w-[min(64rem,calc(100vw-2rem))] sm:rounded-lg"
      : "w-[min(30rem,calc(100vw-1.5rem))] rounded-lg";
  return (
    <dialog
      ref={ref}
      aria-labelledby={titleId}
      onCancel={(event) => {
        event.preventDefault();
        if (!locked) {
          onClose();
        }
      }}
      className={`m-auto flex-col border border-white/15 bg-neutral-950 p-0 text-neutral-100 backdrop:bg-black/75 open:flex ${width}`}
    >
      <div className="flex items-center justify-between gap-3 border-b border-white/10 py-1 pr-1 pl-5">
        <h2 id={titleId} className="min-w-0 truncate text-sm text-white/90">
          {title}
        </h2>
        <button type="button" onClick={onClose} disabled={locked} aria-label="Close" className={iconButtonClass}>
          <span aria-hidden="true" className="text-lg leading-none">
            ×
          </span>
        </button>
      </div>
      {children}
    </dialog>
  );
}
