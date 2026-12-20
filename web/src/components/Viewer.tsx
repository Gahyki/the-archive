import { type ReactNode, type RefObject, type SyntheticEvent, useCallback, useEffect, useRef, useState } from "react";
import type { Asset, ViewGrantResponse } from "../contract/assets.js";
import type { BlobInfo, RenditionName } from "../contract/blobs.js";
import type { AssetKind } from "../contract/formats.js";
import { renditionUrl } from "../contract/storeRoutes.js";
import { api } from "../api/instance.js";
import { chooseRendition, copyName, noCopyMessage } from "../lib/rendition.js";
import { describeError, isAbortError, RequestError } from "../lib/requestError.js";
import { fetchBlobInfo, readRenditionAt } from "../store/client.js";
import { Dialog } from "./Dialog.js";
import { buttonClass, primaryButtonClass } from "./ui.js";

type Loaded = { view: ViewGrantResponse; info: BlobInfo };
type ViewerState = { status: "loading" } | { status: "error"; message: string } | ({ status: "ready" } & Loaded);
/** Why a player stopped. retry: Try again can help (the PC or the grant); otherwise download it. */
type MediaFailure = { message: string; retry: boolean };

/** Links get a fresh grant this long before theirs runs out. */
const GRANT_REFRESH_MARGIN_MS = 60_000;
/** At most one fresh grant this often, so a store that refuses every grant can't make a loop. */
export const MIN_GRANT_REFRESH_INTERVAL_MS = 60_000;

const CONNECTION_DROPPED = "The connection to your PC dropped.";
const NO_PICTURE = "This browser can't show this video's picture. Download it to open it on this device.";

function unplayableMessage(kind: AssetKind): string {
  return `${kind === "image" ? "This image couldn't be shown here." : "This browser can't play this file."} Download it to open it on this device.`;
}

/** Where a player stopped, as a byte of a file of this size: the end of what it had, or where it was asked to go. */
function stoppedAt(media: HTMLMediaElement | null, size: number): number {
  if (!media || !Number.isFinite(media.duration) || media.duration <= 0) {
    return 0;
  }
  let time = media.currentTime;
  for (let index = 0; index < media.buffered.length; index += 1) {
    if (media.buffered.start(index) <= time && time <= media.buffered.end(index)) {
      time = media.buffered.end(index);
    }
  }
  return Math.max(0, Math.min(size - 1, Math.floor((size * time) / media.duration)));
}

function newer(a: ViewGrantResponse, b: ViewGrantResponse | null): ViewGrantResponse {
  return b && Date.parse(b.expiresAt) > Date.parse(a.expiresAt) ? b : a;
}

/**
 * Opens only when View is pressed: gets a view grant from the api, reads the
 * blob's live state from the store, then plays, shows or links the right copy.
 * Bytes come straight from the store; PDFs and downloads open in a new tab on
 * its origin, so a failure there never replaces Archive's own tab.
 */
export function Viewer({ asset, onClose }: { asset: Asset; onClose: () => void }) {
  const [state, setState] = useState<ViewerState>({ status: "loading" });
  const [attempt, setAttempt] = useState(0);
  const [tryOriginal, setTryOriginal] = useState(false);
  const [mediaFailed, setMediaFailed] = useState<MediaFailure | null>(null);
  const [checking, setChecking] = useState(false);
  const [linkView, setLinkView] = useState<ViewGrantResponse | null>(null);
  /** Bumped to load the picture once more, as media.load() does for a player. */
  const [pictureLoads, setPictureLoads] = useState(0);
  const mediaRef = useRef<HTMLMediaElement | null>(null);
  const resumeAt = useRef<{ time: number; play: boolean } | null>(null);
  const lastRefreshMs = useRef<number | null>(null);
  const handlingError = useRef(false);
  /** The source the player loaded once more after a failure on bytes the store sends, and the time it resumed at. */
  const reloaded = useRef<{ src: string; time: number } | null>(null);

  // biome-ignore lint/correctness/useExhaustiveDependencies: attempt re-runs the load on "Try again".
  useEffect(() => {
    const controller = new AbortController();
    setState({ status: "loading" });
    setMediaFailed(null);
    setLinkView(null);
    lastRefreshMs.current = null;
    (async () => {
      const view = await api.viewAsset(asset.id, controller.signal);
      const info = await fetchBlobInfo(view, controller.signal);
      return { view, info };
    })().then(
      (loaded) => {
        if (!controller.signal.aborted) {
          setState({ status: "ready", ...loaded });
        }
      },
      (error: unknown) => {
        if (!controller.signal.aborted && !isAbortError(error)) {
          setState({ status: "error", message: describeError(error) });
        }
      },
    );
    return () => controller.abort();
  }, [asset.id, attempt]);

  // Download and Open PDF keep working while the viewer stays open: their grant is renewed before it runs out.
  const links = state.status === "ready" ? newer(state.view, linkView) : null;
  const linksExpireAt = links ? links.expiresAt : null;
  useEffect(() => {
    if (!linksExpireAt) {
      return;
    }
    const controller = new AbortController();
    let timer: ReturnType<typeof setTimeout>;
    // A renewal that fails (the api or the connection) is tried again a minute later, for as long as the viewer is open.
    const renew = () => {
      api.viewAsset(asset.id, controller.signal).then(
        (view) => setLinkView(view),
        () => {
          if (!controller.signal.aborted) {
            timer = setTimeout(renew, MIN_GRANT_REFRESH_INTERVAL_MS);
          }
        },
      );
    };
    const wait = Math.max(MIN_GRANT_REFRESH_INTERVAL_MS, Date.parse(linksExpireAt) - GRANT_REFRESH_MARGIN_MS - Date.now());
    timer = setTimeout(renew, wait);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [asset.id, linksExpireAt]);

  const checkAgain = useCallback(async () => {
    if (state.status !== "ready") {
      return;
    }
    setChecking(true);
    const view = newer(state.view, linkView);
    try {
      const info = await fetchBlobInfo(view);
      setState({ status: "ready", view, info });
    } catch (error) {
      setState({ status: "error", message: describeError(error) });
    } finally {
      setChecking(false);
    }
  }, [state, linkView]);

  /**
   * A player failed; the store, asked at once, says why. No answer: the
   * connection dropped. For a failure the browser calls a network one, and for
   * any picture (an img can't tell), the bytes where it stopped decide: if the
   * store can't send them, that is said; if it can, it loads once more,
   * quietly, in case the trouble is over, and a failure again before it plays
   * on is the file. Only a refused grant gets a fresh one (at most one a
   * minute), resuming where it was.
   */
  const onMediaError = useCallback(
    async (fromNetwork: boolean, rendition: RenditionName) => {
      if (state.status !== "ready" || handlingError.current) {
        return;
      }
      handlingError.current = true;
      const media = mediaRef.current;
      const resume = media ? { time: media.currentTime, play: !media.paused } : null;
      const failed = (error: unknown) => {
        const unreachable = error instanceof RequestError && (error.code === "network" || error.code === "store_unavailable");
        setMediaFailed({ message: unreachable ? CONNECTION_DROPPED : describeError(error), retry: true });
      };
      try {
        await fetchBlobInfo(state.view);
        if (fromNetwork) {
          const size = state.info.renditions[rendition]?.size ?? state.info.size;
          try {
            await readRenditionAt(state.view, rendition, stoppedAt(media, size));
          } catch (error) {
            failed(error);
            return;
          }
          const source = media?.currentSrc ?? renditionUrl(state.view.storeUrl, state.view.blobId, rendition, state.view.grant);
          if (reloaded.current?.src !== source) {
            reloaded.current = { src: source, time: resume?.time ?? 0 };
            if (media) {
              resumeAt.current = resume;
              media.load();
            } else {
              setPictureLoads((count) => count + 1);
            }
            return;
          }
        }
        setMediaFailed({ message: unplayableMessage(state.info.kind), retry: false });
      } catch (error) {
        const refused = error instanceof RequestError && error.code === "grant_refused";
        const due = lastRefreshMs.current === null || Date.now() - lastRefreshMs.current >= MIN_GRANT_REFRESH_INTERVAL_MS;
        if (refused && due) {
          lastRefreshMs.current = Date.now();
          try {
            const view = await api.viewAsset(asset.id);
            resumeAt.current = resume;
            setState({ status: "ready", view, info: state.info });
            return;
          } catch (renewError) {
            setMediaFailed({ message: describeError(renewError), retry: true });
            return;
          }
        }
        failed(error);
      } finally {
        handlingError.current = false;
      }
    },
    [asset.id, state],
  );

  // Once the reloaded player plays on past where it resumed, a later failure gets its own quiet reload.
  const onTimeUpdate = () => {
    const media = mediaRef.current;
    const last = reloaded.current;
    if (media && last && !media.seeking && media.currentTime >= last.time + 1) {
      reloaded.current = null;
    }
  };

  const onLoaded = () => {
    const media = mediaRef.current;
    const resume = resumeAt.current;
    if (media && resume) {
      resumeAt.current = null;
      media.currentTime = resume.time;
      if (resume.play) {
        void media.play().catch(() => {});
      }
    }
  };

  return (
    <Dialog title={asset.name} onClose={onClose} size="wide">
      <div className="flex min-h-48 flex-1 flex-col items-center justify-center gap-4 overflow-auto p-4 sm:p-6">
        {state.status === "loading" ? (
          <p className="text-sm text-white/55">Getting the file from your PC…</p>
        ) : state.status === "error" ? (
          <div className="space-y-3 text-center">
            <Failure className="text-rose-200">{state.message}</Failure>
            <button type="button" onClick={() => setAttempt((value) => value + 1)} className={buttonClass}>
              Try again
            </button>
          </div>
        ) : (
          <Rendition
            asset={asset}
            loaded={state}
            links={links ?? state.view}
            tryOriginal={tryOriginal}
            mediaFailed={mediaFailed}
            checking={checking}
            pictureLoads={pictureLoads}
            mediaRef={mediaRef}
            onTryOriginal={() => {
              setMediaFailed(null);
              setTryOriginal(true);
            }}
            onCheckAgain={() => void checkAgain()}
            onTryAgain={() => setAttempt((value) => value + 1)}
            onMediaError={(fromNetwork, rendition) => void onMediaError(fromNetwork, rendition)}
            onLoaded={onLoaded}
            onTimeUpdate={onTimeUpdate}
            onNoPicture={() => setMediaFailed({ message: NO_PICTURE, retry: false })}
          />
        )}
      </div>
      {state.status === "ready" ? (
        <div className="flex flex-wrap items-center justify-end gap-2 border-t border-white/10 px-4 py-3">
          <a
            href={renditionUrl((links ?? state.view).storeUrl, state.view.blobId, "original", (links ?? state.view).grant, {
              download: true,
            })}
            target="_blank"
            rel="noopener noreferrer"
            className={buttonClass}
          >
            Download original
          </a>
        </div>
      ) : null}
    </Dialog>
  );
}

/** A failure in place of what was pressed or playing: it takes the focus that went away with that. */
function Failure({ className, children }: { className: string; children: ReactNode }) {
  const ref = useRef<HTMLParagraphElement>(null);
  useEffect(() => {
    if (!document.activeElement || document.activeElement === document.body) {
      ref.current?.focus();
    }
  }, []);
  return (
    <p ref={ref} role="alert" tabIndex={-1} className={`text-sm focus:outline-hidden ${className}`}>
      {children}
    </p>
  );
}

type RenditionProps = {
  asset: Asset;
  loaded: Loaded;
  /** The grant for links (PDF), kept fresh; players keep the one they started with. */
  links: ViewGrantResponse;
  tryOriginal: boolean;
  mediaFailed: MediaFailure | null;
  checking: boolean;
  pictureLoads: number;
  mediaRef: RefObject<HTMLMediaElement | null>;
  onTryOriginal: () => void;
  onCheckAgain: () => void;
  onTryAgain: () => void;
  onMediaError: (fromNetwork: boolean, rendition: RenditionName) => void;
  onLoaded: () => void;
  onTimeUpdate: () => void;
  /** A video whose picture this browser can't show (it loads, 0 by 0, maybe with sound). */
  onNoPicture: () => void;
};

function fromNetwork(event: SyntheticEvent<HTMLMediaElement>): boolean {
  return event.currentTarget.error?.code === MediaError.MEDIA_ERR_NETWORK;
}

function Rendition(props: RenditionProps) {
  const { asset, loaded, links, tryOriginal, mediaFailed } = props;
  const { view, info } = loaded;
  const url = (rendition: RenditionName) => renditionUrl(view.storeUrl, view.blobId, rendition, view.grant);
  const choice = chooseRendition(info);
  const canTry = info.kind !== "pdf";

  if (mediaFailed) {
    return (
      <div className="max-w-md space-y-3 text-center">
        <Failure className="text-white/70">{mediaFailed.message}</Failure>
        {mediaFailed.retry ? (
          <button type="button" onClick={props.onTryAgain} className={buttonClass}>
            Try again
          </button>
        ) : null}
      </div>
    );
  }
  if (!tryOriginal && choice.kind !== "show") {
    return (
      <div className="max-w-md space-y-4 text-center">
        <p className="text-sm text-white/70">
          {choice.kind === "pending"
            ? `Your PC is still making a ${copyName(info.kind)}.`
            : noCopyMessage(choice.reason, info.kind)}
        </p>
        <div className="flex flex-wrap justify-center gap-2">
          {choice.kind === "pending" ? (
            <button type="button" onClick={props.onCheckAgain} disabled={props.checking} className={buttonClass}>
              {props.checking ? "Checking…" : "Check again"}
            </button>
          ) : null}
          {canTry ? (
            <button type="button" onClick={props.onTryOriginal} className={buttonClass}>
              Try the original
            </button>
          ) : null}
        </div>
      </div>
    );
  }

  const rendition = tryOriginal || choice.kind !== "show" ? "original" : choice.rendition;
  const src = url(rendition);
  switch (info.kind) {
    case "image":
      return (
        <Picture
          key={`${src}#${props.pictureLoads}`}
          src={src}
          alt={asset.name}
          onLoad={props.onLoaded}
          onError={() => props.onMediaError(true, rendition)}
        />
      );
    case "video":
      return (
        // biome-ignore lint/a11y/useMediaCaption: people's own recordings come without caption files.
        <video
          ref={(element) => {
            props.mediaRef.current = element;
          }}
          src={src}
          poster={info.renditions.poster ? url("poster") : undefined}
          controls
          playsInline
          preload="metadata"
          onError={(event) => props.onMediaError(fromNetwork(event), rendition)}
          onTimeUpdate={props.onTimeUpdate}
          onLoadedMetadata={(event) => {
            const video = event.currentTarget;
            if (video.videoWidth === 0 && video.videoHeight === 0) {
              props.onNoPicture();
            } else {
              props.onLoaded();
            }
          }}
          className="max-h-[calc(100dvh-10rem)] w-full bg-black"
        />
      );
    case "audio":
      return (
        // biome-ignore lint/a11y/useMediaCaption: people's own recordings come without caption files.
        <audio
          ref={(element) => {
            props.mediaRef.current = element;
          }}
          src={src}
          controls
          preload="metadata"
          onError={(event) => props.onMediaError(fromNetwork(event), rendition)}
          onTimeUpdate={props.onTimeUpdate}
          onLoadedMetadata={props.onLoaded}
          className="w-full max-w-xl"
        />
      );
    default:
      return (
        <div className="space-y-4 text-center">
          <p className="text-sm text-white/60">PDFs open in your browser's own viewer, in a new tab.</p>
          <a
            href={renditionUrl(links.storeUrl, view.blobId, rendition, links.grant)}
            target="_blank"
            rel="noopener noreferrer"
            className={primaryButtonClass}
          >
            Open PDF
          </a>
        </div>
      );
  }
}

/** A picture whose longer side is under this (CSS pixels) is shown this big, so a tiny one doesn't look like nothing loaded. */
const MIN_PICTURE_PX = 256;
/** Pictures this small keep sharp pixels when scaled up (icons, pixel art). */
const SHARP_PICTURE_PX = 64;

type PictureProps = { src: string; alt: string; onLoad: () => void; onError: () => void };

/** The image rendition: at its own size, small ones scaled up, never past the viewer. */
function Picture({ src, alt, onLoad, onError }: PictureProps) {
  const [scaled, setScaled] = useState<{ width: number; height: number; sharp: boolean } | null>(null);
  return (
    <img
      src={src}
      alt={alt}
      onLoad={(event) => {
        const { naturalWidth: width, naturalHeight: height } = event.currentTarget;
        const longer = Math.max(width, height);
        if (longer > 0 && longer < MIN_PICTURE_PX) {
          const scale = MIN_PICTURE_PX / longer;
          setScaled({ width: width * scale, height: height * scale, sharp: longer <= SHARP_PICTURE_PX });
        }
        onLoad();
      }}
      onError={onError}
      style={
        scaled
          ? { width: scaled.width, height: scaled.height, imageRendering: scaled.sharp ? "pixelated" : undefined }
          : undefined
      }
      className="max-h-[calc(100dvh-10rem)] max-w-full object-contain"
    />
  );
}
