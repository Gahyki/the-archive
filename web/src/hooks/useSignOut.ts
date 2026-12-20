import { useCallback, useState } from "react";
import { api } from "../api/instance.js";
import { describeError } from "../lib/requestError.js";

export type SignOut = {
  /** The api cleared the session: the page shows the signed-out screen from then on. */
  signedOut: boolean;
  pending: boolean;
  error: string | null;
  signOut: () => void;
};

/** POST /api/auth/sign-out. Archive's session ends; the app.gahyki.com one stays. */
export function useSignOut(): SignOut {
  const [signedOut, setSignedOut] = useState(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const signOut = useCallback(() => {
    setPending(true);
    setError(null);
    api.signOut().then(
      () => {
        setSignedOut(true);
        setPending(false);
      },
      (failure: unknown) => {
        setError(describeError(failure));
        setPending(false);
      },
    );
  }, []);
  return { signedOut, pending, error, signOut };
}
