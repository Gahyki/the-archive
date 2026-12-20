import { useCallback, useEffect, useEffectEvent, useState } from "react";
import { isAbortError } from "../lib/requestError.js";

export type Resource<T> =
  | { status: "loading" }
  | { status: "ready"; data: T }
  | { status: "error"; error: unknown };

export type ResourceControls<T> = {
  reload: () => void;
  /** Changes the loaded data in place (after a change the api confirmed). */
  update: (change: (data: T) => T) => void;
};

/** Loads once per key, cancelling the previous load. */
export function useResource<T>(load: (signal: AbortSignal) => Promise<T>, key: string): [Resource<T>, ResourceControls<T>] {
  const [state, setState] = useState<{ key: string; resource: Resource<T> }>({ key, resource: { status: "loading" } });
  const [generation, setGeneration] = useState(0);
  const runLoad = useEffectEvent(load);

  // biome-ignore lint/correctness/useExhaustiveDependencies: generation re-runs the load on reload().
  useEffect(() => {
    const controller = new AbortController();
    setState({ key, resource: { status: "loading" } });
    runLoad(controller.signal).then(
      (data) => {
        if (!controller.signal.aborted) {
          setState({ key, resource: { status: "ready", data } });
        }
      },
      (error: unknown) => {
        if (!controller.signal.aborted && !isAbortError(error)) {
          setState({ key, resource: { status: "error", error } });
        }
      },
    );
    return () => controller.abort();
  }, [key, generation]);

  const reload = useCallback(() => setGeneration((value) => value + 1), []);
  const update = useCallback((change: (data: T) => T) => {
    setState((current) =>
      current.resource.status === "ready"
        ? { key: current.key, resource: { status: "ready", data: change(current.resource.data) } }
        : current,
    );
  }, []);

  const resource: Resource<T> = state.key === key ? state.resource : { status: "loading" };
  return [resource, { reload, update }];
}
