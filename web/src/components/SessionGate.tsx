import { useEffect, useRef } from "react";
import { SIGN_IN_NOTICE_TEXT, SIGN_IN_PATH, type SignInNotice } from "../auth.js";
import type { SignOut } from "../hooks/useSignOut.js";
import type { Session } from "../hooks/useSession.js";
import { useAnnounce } from "./Announcer.js";
import { buttonClass, primaryButtonClass } from "./ui.js";

const SIGNED_OUT_NOTE = "You signed out of Archive. You may still be signed in at app.gahyki.com.";

/**
 * What the page shows instead of the library when nobody admitted is signed in. notice: the callback's
 * #sign-in=… fragment, read once at load, and shown until an Archive sign-out, which makes it old news. After that
 * sign-out the app.gahyki.com sign-in may still be live.
 */
export function SessionGate({
  session,
  notice,
  signOut,
  onRetry,
}: {
  session: Exclude<Session, { state: "signed-in" }>;
  notice: SignInNotice | null;
  signOut: SignOut;
  onRetry: () => void;
}) {
  const heading = useRef<HTMLHeadingElement>(null);
  const announce = useAnnounce();
  // Sign out removes the button that had the focus: it moves to the heading, and the note is announced.
  useEffect(() => {
    if (signOut.signedOut) {
      heading.current?.focus();
      announce(SIGNED_OUT_NOTE);
    }
  }, [signOut.signedOut, announce]);
  return (
    <main className="flex flex-1 items-center justify-center p-6">
      <div className="max-w-md space-y-4 text-center">
        {session.state === "loading" ? (
          <p className="text-sm text-white/50">Loading…</p>
        ) : session.state === "signed-out" ? (
          <>
            <h2 ref={heading} tabIndex={-1} className="text-lg font-light text-white focus:outline-hidden">
              You're not signed in
            </h2>
            <p className="text-sm text-white/60">Archive uses your app.gahyki.com account.</p>
            {signOut.signedOut ? <p className="text-sm text-white/60">{SIGNED_OUT_NOTE}</p> : null}
            {notice && !signOut.signedOut ? (
              <p role="alert" className="text-sm text-amber-200">
                {SIGN_IN_NOTICE_TEXT[notice]}
              </p>
            ) : null}
            <a href={SIGN_IN_PATH} className={primaryButtonClass}>
              Sign in
            </a>
          </>
        ) : session.state === "refused" ? (
          <>
            <h2 className="text-lg font-light text-white">Archive is for premium accounts</h2>
            <p className="text-sm text-white/60">Your account doesn't include Archive.</p>
            <SignOutButton signOut={signOut} className={buttonClass} />
            <SignOutError signOut={signOut} />
          </>
        ) : (
          <>
            <h2 className="text-lg font-light text-white">Archive didn't load</h2>
            <p className="text-sm text-white/60">{session.message}</p>
            <button type="button" onClick={onRetry} className={buttonClass}>
              Try again
            </button>
          </>
        )}
      </div>
    </main>
  );
}

export function SignOutButton({ signOut, className }: { signOut: SignOut; className: string }) {
  return (
    <button type="button" onClick={signOut.signOut} disabled={signOut.pending} className={className}>
      Sign out
    </button>
  );
}

/** Why the last Sign out didn't work, if it didn't. */
export function SignOutError({ signOut, className = "" }: { signOut: SignOut; className?: string }) {
  return signOut.error ? (
    <p role="alert" className={`text-xs text-rose-200 ${className}`}>
      {signOut.error}
    </p>
  ) : null;
}
