import { z } from "zod";
import type { components } from "./api.gen.js";

type ApiSchemas = components["schemas"];

/** TheWeb's roles, highest first. */
export const ROLES = ["owner", "premium", "member"] as const;
export const Role = z.enum(ROLES);
export type Role = ApiSchemas["Role"];

/** Roles Archive admits. Members are refused. */
export const ARCHIVE_ROLES: readonly Role[] = ["owner", "premium"];

export const Account = z.object({
  sub: z.string().min(1).max(255),
  email: z.email(),
  role: Role,
});
export type Account = ApiSchemas["Account"];

export const MeResponse = z.object({ account: Account });
export type MeResponse = ApiSchemas["MeResponse"];
