import type { Account } from "../contract/accounts.js";
import { api } from "../api/instance.js";
import { describeError, RequestError } from "../lib/requestError.js";
import { useResource } from "./useResource.js";

export type Session =
  | { state: "loading" }
  | { state: "signed-in"; account: Account }
  | { state: "signed-out" }
  | { state: "refused" }
  | { state: "error"; message: string };

/** Who is signed in, from GET /api/me. 401: signed out. 403: not an Archive account. */
export function useSession(): { session: Session; retry: () => void } {
  const [me, { reload }] = useResource((signal) => api.me(signal), "me");
  if (me.status === "loading") {
    return { session: { state: "loading" }, retry: reload };
  }
  if (me.status === "ready") {
    return { session: { state: "signed-in", account: me.data.account }, retry: reload };
  }
  const { error } = me;
  if (error instanceof RequestError && error.status === 401) {
    return { session: { state: "signed-out" }, retry: reload };
  }
  if (error instanceof RequestError && error.status === 403) {
    return { session: { state: "refused" }, retry: reload };
  }
  return { session: { state: "error", message: describeError(error) }, retry: reload };
}
