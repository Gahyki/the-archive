import { z } from "zod";
import { DisplayName, IsoDateTime, Uuid } from "./common.js";
import type { components } from "./api.gen.js";

type ApiSchemas = components["schemas"];

export const VISIBILITIES = ["public", "private", "shared"] as const;
export const Visibility = z.enum(VISIBILITIES);
export type Visibility = ApiSchemas["Visibility"];

/** The seeded root of the public tree (api/src/main/resources/db/migration/V1__initial.sql). */
export const PUBLIC_ROOT_FOLDER_ID = "00000000-0000-4000-8000-000000000001";

/** ownerSub of folders no account created, such as the public root. */
export const SYSTEM_SUB = "archive:system";

export const Folder = z.object({
  id: Uuid,
  parentId: Uuid.nullable(),
  name: z.string(),
  visibility: Visibility,
  ownerSub: z.string().min(1),
  createdAt: IsoDateTime,
});
export type Folder = ApiSchemas["Folder"];

/** Every folder the account can see, flat; the client builds the tree from parentId. */
export const FolderListResponse = z.object({ folders: z.array(Folder) });
export type FolderListResponse = ApiSchemas["FolderListResponse"];

export const CreateFolderRequest = z.strictObject({
  parentId: Uuid,
  name: DisplayName,
  visibility: Visibility.default("public"),
});
export type CreateFolderRequest = ApiSchemas["CreateFolderRequest"];

/** recursive=true also deletes every folder and file inside, if the account may delete each of them. */
export const DeleteFolderQuery = z.object({
  recursive: z
    .enum(["true", "false"])
    .optional()
    .transform((value) => value === "true"),
});
export type DeleteFolderQuery = z.infer<typeof DeleteFolderQuery>;

export const UpdateFolderRequest = z
  .strictObject({
    name: DisplayName.optional(),
    parentId: Uuid.optional(),
  })
  .refine((body) => body.name !== undefined || body.parentId !== undefined, "Send a new name or a new parent.");
export type UpdateFolderRequest = ApiSchemas["UpdateFolderRequest"];
