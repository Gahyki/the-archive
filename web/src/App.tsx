import { useState } from "react";
import type { SignInNotice } from "./auth.js";
import { AnnouncerProvider } from "./components/Announcer.js";
import { Library } from "./components/Library.js";
import { SessionGate, SignOutButton, SignOutError } from "./components/SessionGate.js";
import { StatusChip } from "./components/StatusChip.js";
import { StatusProvider } from "./components/StatusProvider.js";
import { quietButtonClass } from "./components/ui.js";
import { type Session, useSession } from "./hooks/useSession.js";
import { useSignOut } from "./hooks/useSignOut.js";

/**
 * The page shell: the library, or why it isn't shown. The PC status needs a
 * sign-in (the api refuses it otherwise), so it is asked for and shown only
 * once signed in. After Sign out the page is signed out, whatever /api/me said.
 */
export function App({ notice }: { notice: SignInNotice | null }) {
  const current = useSession();
  const signOut = useSignOut();
  const session: Session = signOut.signedOut ? { state: "signed-out" } : current.session;
  const signedIn = session.state === "signed-in";
  // Phones: the details cover the page, so everything behind them is inert.
  const [covered, setCovered] = useState(false);
  return (
    <StatusProvider enabled={signedIn}>
      <AnnouncerProvider>
        <div className="flex min-h-dvh flex-col">
          {signedIn ? (
            <a
              href="#files"
              inert={covered}
              className="sr-only focus:not-sr-only focus:absolute focus:top-2 focus:left-2 focus:z-50 focus:rounded focus:bg-white focus:px-3 focus:py-2 focus:text-black"
            >
              Skip to files
            </a>
          ) : null}
          <header
            inert={covered}
            className="flex flex-wrap items-center justify-between gap-x-4 gap-y-2 border-b border-white/10 px-4 py-3"
          >
            <h1 className="text-sm font-light uppercase tracking-[0.35em] text-neutral-100">Archive</h1>
            {signedIn ? (
              <>
                {/* Phones: Sign out on the title's line, the status on the next. */}
                <div className="order-last flex w-full min-w-0 items-center gap-3 sm:order-none sm:ml-auto sm:w-auto">
                  <StatusChip />
                  <span className="hidden truncate text-xs text-white/55 sm:inline">{session.account.email}</span>
                </div>
                <SignOutButton signOut={signOut} className={quietButtonClass} />
                <SignOutError signOut={signOut} className="order-last w-full sm:text-right" />
              </>
            ) : null}
          </header>
          {signedIn ? (
            <Library account={session.account} onCover={setCovered} />
          ) : (
            <SessionGate session={session} notice={notice} signOut={signOut} onRetry={current.retry} />
          )}
        </div>
      </AnnouncerProvider>
    </StatusProvider>
  );
}
