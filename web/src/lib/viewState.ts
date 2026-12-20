import { Uuid } from "../contract/common.js";
import { PUBLIC_ROOT_FOLDER_ID } from "../contract/folders.js";

/** What the address bar holds: the open folder and the selected asset. */
export type ViewState = { folderId: string; assetId: string | null };

function uuidOrNull(value: string | null): string | null {
  return value !== null && Uuid.safeParse(value).success ? value : null;
}

export function readViewState(search: string): ViewState {
  const params = new URLSearchParams(search);
  return {
    folderId: uuidOrNull(params.get("folder")) ?? PUBLIC_ROOT_FOLDER_ID,
    assetId: uuidOrNull(params.get("asset")),
  };
}

export function viewStateSearch(state: ViewState): string {
  const params = new URLSearchParams();
  if (state.folderId !== PUBLIC_ROOT_FOLDER_ID) {
    params.set("folder", state.folderId);
  }
  if (state.assetId) {
    params.set("asset", state.assetId);
  }
  const text = params.toString();
  return text ? `?${text}` : "";
}

export function folderHref(folderId: string): string {
  return `/${viewStateSearch({ folderId, assetId: null })}`;
}
