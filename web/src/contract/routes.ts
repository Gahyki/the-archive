import { z, type ZodType } from "zod";
import type { components } from "./api.gen.js";

type ApiSchemas = components["schemas"];

export type HttpMethod = "GET" | "HEAD" | "POST" | "PUT" | "PATCH" | "DELETE";

export const HealthResponse = z.object({ status: z.literal("ok") });
export type HealthResponse = ApiSchemas["HealthResponse"];

export type RouteDefinition = {
  method: HttpMethod;
  path: string;
  body?: ZodType;
  query?: ZodType;
  /** null: no JSON body (204, HEAD, or file bytes). */
  response: ZodType | null;
  successStatus: 200 | 201 | 204 | 206;
};

/** Fills "{name}" segments (the specs' path templates), URL-encoding each value. */
export function routePath(path: string, params: Readonly<Record<string, string>> = {}): string {
  return path.replace(/\{([A-Za-z]+)\}/g, (_segment, name: string) => {
    const value = params[name];
    if (value === undefined) {
      throw new Error(`Missing route parameter ${name}.`);
    }
    return encodeURIComponent(value);
  });
}

export function routeParams(path: string): string[] {
  return [...path.matchAll(/\{([A-Za-z]+)\}/g)].map((match) => match[1] ?? "");
}
