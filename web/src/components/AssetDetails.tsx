import { type ReactNode, useEffect, useId, useRef, useState } from "react";
import type { Asset } from "../contract/assets.js";
import { formatByteCount, formatBytes } from "../contract/bytes.js";
import { FORMATS } from "../contract/formats.js";
import { capturedOnLabel, formatDateTime, formatPartialDateLong } from "../lib/format.js";
import type { AssetRights } from "../lib/rights.js";
import { usePcStatus } from "./StatusProvider.js";
import { TagEditor } from "./TagEditor.js";
import { buttonClass, dangerButtonClass, iconButtonClass, labelClass, primaryButtonClass } from "./ui.js";

type AssetDetailsProps = {
  asset: Asset;
  rights: AssetRights;
  /** Phones: the panel covers the page (the rest is inert), so it takes focus, and Esc closes it. */
  overlay: boolean;
  onClose: () => void;
  onView: () => void;
  onRename: () => void;
  onMove: () => void;
  onDelete: () => void;
  onUpdated: (asset: Asset) => void;
  /** Room kept at its end for the upload panel floating over it. */
  room?: number;
};

function Row({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="grid grid-cols-[7.5rem_minmax(0,1fr)] gap-3 py-2">
      <dt className={labelClass}>{label}</dt>
      <dd className="text-sm break-words text-white/85">{children}</dd>
    </div>
  );
}

/** Everything known about an asset, from Postgres; nothing is fetched from the PC until View. */
export function AssetDetails(props: AssetDetailsProps) {
  const { asset, rights, overlay } = props;
  const headingId = useId();
  const headingRef = useRef<HTMLHeadingElement>(null);
  const editButton = useRef<HTMLButtonElement>(null);
  const [editing, setEditing] = useState(false);
  // The tag editor's buttons go away when it closes, so focus goes back to Edit tags.
  const [refocusEdit, setRefocusEdit] = useState(false);
  const { status } = usePcStatus();

  useEffect(() => {
    if (overlay) {
      headingRef.current?.focus();
    }
  }, [overlay]);

  useEffect(() => {
    if (refocusEdit && !editing) {
      editButton.current?.focus();
      setRefocusEdit(false);
    }
  }, [refocusEdit, editing]);

  const stopEditing = () => {
    setEditing(false);
    setRefocusEdit(true);
  };

  const position = overlay ? "fixed inset-0 z-20 bg-black" : "";
  return (
    <aside
      aria-labelledby={headingId}
      className={`${position} overflow-y-auto p-5`}
      style={props.room ? { paddingBottom: props.room } : undefined}
      onKeyDown={(event) => {
        if (overlay && event.key === "Escape" && !event.defaultPrevented) {
          event.preventDefault();
          props.onClose();
        }
      }}
    >
      <div className="mb-4 flex items-start justify-between gap-2">
        <h2 id={headingId} ref={headingRef} tabIndex={-1} className="min-w-0 pt-2 text-base break-words text-white focus:outline-hidden">
          {asset.name}
        </h2>
        <button type="button" onClick={props.onClose} aria-label="Close details" className={iconButtonClass}>
          <span aria-hidden="true" className="text-lg leading-none">
            ×
          </span>
        </button>
      </div>
      <dl className="divide-y divide-white/5 border-y border-white/10">
        <Row label="Type">{FORMATS[asset.mime].label}</Row>
        <Row label="Size">
          {formatBytes(asset.size)}
          {asset.size >= 1024 ? <span className="text-white/55"> ({formatByteCount(asset.size)})</span> : null}
        </Row>
        <Row label="Uploaded">
          <time dateTime={asset.uploadedAt}>{formatDateTime(asset.uploadedAt)}</time>
        </Row>
        <Row label="Uploaded by">{asset.uploaderEmail}</Row>
        <Row label={capturedOnLabel(asset.kind)}>
          {asset.capturedOn ? (
            <>
              {formatPartialDateLong(asset.capturedOn)}
              {asset.capturedOnSource === "file" ? <span className="text-white/55"> (from the file)</span> : null}
            </>
          ) : (
            <span className="text-white/55">Not set</span>
          )}
        </Row>
        <Row label="People">
          {asset.people.length > 0 ? (
            <ul className="flex flex-wrap gap-1.5">
              {asset.people.map((person) => (
                <li key={person.id} className="rounded-full border border-white/15 px-2.5 py-0.5 text-xs">
                  {person.name}
                </li>
              ))}
            </ul>
          ) : (
            <span className="text-white/55">No one tagged</span>
          )}
        </Row>
      </dl>
      <div className="mt-5 flex flex-wrap gap-2">
        {rights.view ? (
          <button type="button" onClick={props.onView} className={primaryButtonClass}>
            View
          </button>
        ) : null}
        {rights.tag && !editing ? (
          <button ref={editButton} type="button" onClick={() => setEditing(true)} className={buttonClass}>
            Edit tags
          </button>
        ) : null}
        {rights.rename ? (
          <button type="button" onClick={props.onRename} className={buttonClass}>
            Rename
          </button>
        ) : null}
        {rights.move ? (
          <button type="button" onClick={props.onMove} className={buttonClass}>
            Move
          </button>
        ) : null}
        {rights.delete ? (
          <button type="button" onClick={props.onDelete} className={dangerButtonClass}>
            Delete
          </button>
        ) : null}
      </div>
      {status?.state === "off" ? (
        <p className="mt-3 text-xs text-white/55">Your PC is off. Viewing needs it on.</p>
      ) : null}
      {editing ? (
        <div className="mt-5">
          <TagEditor
            asset={asset}
            onCancel={stopEditing}
            onSaved={(updated) => {
              stopEditing();
              props.onUpdated(updated);
            }}
          />
        </div>
      ) : null}
    </aside>
  );
}
