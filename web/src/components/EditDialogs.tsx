import { type FormEvent, useId, useState } from "react";
import { DisplayName } from "../contract/common.js";
import type { Folder } from "../contract/folders.js";
import { folderPathLabel } from "../lib/folderTree.js";
import { describeError } from "../lib/requestError.js";
import { Dialog } from "./Dialog.js";
import { buttonClass, dangerButtonClass, focusRingClass, inputClass, labelClass, primaryButtonClass } from "./ui.js";

/** Runs a dialog's action: busy while it runs, its error shown in the dialog. */
function useSubmit() {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const run = async (action: () => Promise<void>) => {
    setBusy(true);
    setError(null);
    try {
      await action();
    } catch (failure) {
      setError(describeError(failure));
      setBusy(false);
    }
  };
  return { busy, error, setError, run };
}

type DialogActionsProps = { busy: boolean; submitLabel: string; onClose: () => void; danger?: boolean; nothingToSubmit?: boolean };

function DialogActions({ busy, submitLabel, onClose, danger, nothingToSubmit }: DialogActionsProps) {
  return (
    <div className="flex flex-wrap justify-end gap-2">
      <button type="button" onClick={onClose} disabled={busy} className={buttonClass}>
        Cancel
      </button>
      <button type="submit" disabled={busy || nothingToSubmit} className={danger ? dangerButtonClass : primaryButtonClass}>
        {busy ? "Working…" : submitLabel}
      </button>
    </div>
  );
}

function ErrorLine({ id, error }: { id?: string; error: string | null }) {
  return error ? (
    <p id={id} role="alert" className="text-sm text-rose-300">
      {error}
    </p>
  ) : null;
}

type NameDialogProps = {
  title: string;
  label: string;
  initial: string;
  submitLabel: string;
  onSubmit: (name: string) => Promise<void>;
  onClose: () => void;
};

/** New folder, rename folder, rename file. The name is checked here and again by the api. */
export function NameDialog({ title, label, initial, submitLabel, onSubmit, onClose }: NameDialogProps) {
  const [name, setName] = useState(initial);
  const { busy, error, setError, run } = useSubmit();
  const inputId = useId();
  const errorId = useId();

  const submit = (event: FormEvent) => {
    event.preventDefault();
    const parsed = DisplayName.safeParse(name);
    if (!parsed.success) {
      setError(parsed.error.issues[0]?.message ?? "Check the name.");
      return;
    }
    void run(() => onSubmit(parsed.data));
  };

  return (
    <Dialog title={title} onClose={onClose} locked={busy}>
      <form onSubmit={submit} noValidate className="space-y-4 p-5">
        <div className="space-y-2">
          <label htmlFor={inputId} className={labelClass}>
            {label}
          </label>
          <input
            id={inputId}
            data-autofocus
            autoComplete="off"
            value={name}
            onChange={(event) => {
              setName(event.target.value);
              setError(null);
            }}
            onFocus={(event) => {
              const dot = event.target.value.lastIndexOf(".");
              event.target.setSelectionRange(0, dot > 0 ? dot : event.target.value.length);
            }}
            aria-invalid={error ? true : undefined}
            aria-describedby={error ? errorId : undefined}
            className={inputClass}
          />
        </div>
        <ErrorLine id={errorId} error={error} />
        <DialogActions busy={busy} submitLabel={submitLabel} onClose={onClose} />
      </form>
    </Dialog>
  );
}

type MoveDialogProps = {
  title: string;
  /** Where it may go; already filtered by the access policy. */
  targets: readonly Folder[];
  folders: readonly Folder[];
  onSubmit: (folderId: string) => Promise<void>;
  onClose: () => void;
};

export function MoveDialog({ title, targets, folders, onSubmit, onClose }: MoveDialogProps) {
  const [choice, setChoice] = useState<string | null>(null);
  const { busy, error, setError, run } = useSubmit();
  const options = targets
    .map((folder) => ({ folder, label: folderPathLabel(folders, folder.id) }))
    .sort((a, b) => a.label.localeCompare(b.label, "en", { numeric: true }));

  const submit = (event: FormEvent) => {
    event.preventDefault();
    if (!choice) {
      setError("Choose a folder.");
      return;
    }
    void run(() => onSubmit(choice));
  };

  return (
    <Dialog title={title} onClose={onClose} locked={busy}>
      <form onSubmit={submit} noValidate className="space-y-4 p-5">
        {options.length === 0 ? (
          <p className="text-sm text-white/60">There's no other folder this can move to.</p>
        ) : (
          <fieldset className="space-y-2">
            <legend className={labelClass}>Move to</legend>
            <div className="max-h-72 space-y-1 overflow-y-auto">
              {options.map(({ folder, label }) => (
                <label
                  key={folder.id}
                  className={`flex min-h-10 cursor-pointer items-center gap-3 rounded px-2 text-sm text-white/80 hover:bg-white/5 has-checked:bg-white/10 ${focusRingClass}`}
                >
                  <input
                    type="radio"
                    name="move-target"
                    value={folder.id}
                    checked={choice === folder.id}
                    onChange={() => {
                      setChoice(folder.id);
                      setError(null);
                    }}
                    className="accent-white"
                  />
                  <span className="min-w-0 break-words">{label}</span>
                </label>
              ))}
            </div>
          </fieldset>
        )}
        <ErrorLine error={error} />
        <DialogActions busy={busy} nothingToSubmit={options.length === 0} submitLabel="Move" onClose={onClose} />
      </form>
    </Dialog>
  );
}

type ConfirmDialogProps = {
  title: string;
  message: string;
  confirmLabel: string;
  onConfirm: () => Promise<void>;
  onClose: () => void;
};

export function ConfirmDialog({ title, message, confirmLabel, onConfirm, onClose }: ConfirmDialogProps) {
  const { busy, error, run } = useSubmit();
  return (
    <Dialog title={title} onClose={onClose} locked={busy}>
      <form
        onSubmit={(event) => {
          event.preventDefault();
          void run(onConfirm);
        }}
        className="space-y-4 p-5"
      >
        <p className="text-sm text-white/75">{message}</p>
        <ErrorLine error={error} />
        <DialogActions busy={busy} submitLabel={confirmLabel} onClose={onClose} danger />
      </form>
    </Dialog>
  );
}
