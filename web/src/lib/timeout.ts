/**
 * A signal that follows signal and also aborts with a TimeoutError after ms.
 * setTimeout rather than AbortSignal.timeout, so test clocks drive it. Call
 * done() when the call settles.
 */
export function timeoutSignal(signal: AbortSignal | undefined, ms: number): { signal: AbortSignal; done: () => void } {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(new DOMException("No answer in time.", "TimeoutError")), ms);
  const follow = () => controller.abort(signal?.reason);
  if (signal?.aborted) {
    follow();
  } else {
    signal?.addEventListener("abort", follow, { once: true });
  }
  return {
    signal: controller.signal,
    done: () => {
      clearTimeout(timer);
      signal?.removeEventListener("abort", follow);
    },
  };
}
