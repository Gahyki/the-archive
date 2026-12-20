import type { paths } from "./contract/api.gen.js";

/** Where Sign in sends the page: the api's start route (archive.api.auth.SignInRoutes), a full navigation. */
export const SIGN_IN_PATH = "/api/auth/sign-in" satisfies keyof paths;

/** Why a sign-in came back without a session: the callback's /#sign-in=failed or /#sign-in=unavailable. */
export type SignInNotice = "failed" | "unavailable";

export const SIGN_IN_NOTICE_TEXT: Record<SignInNotice, string> = {
  failed: "Sign-in didn't work. Try again.",
  unavailable: "Sign-in isn't set up yet.",
};

type Address = Pick<Location, "hash" | "pathname" | "search">;
type Entries = Pick<History, "replaceState" | "state">;

/** The notice in the address, read once: it leaves the address, so a reload doesn't show it again. Other fragments stay. */
export function takeSignInNotice(location: Address, history: Entries): SignInNotice | null {
  const notice = location.hash.match(/^#sign-in=(failed|unavailable)$/)?.[1] as SignInNotice | undefined;
  if (!notice) {
    return null;
  }
  history.replaceState(history.state, "", `${location.pathname}${location.search}`);
  return notice;
}
