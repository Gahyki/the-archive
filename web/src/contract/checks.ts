// Compile-time proof that the zod validators the web runs give exactly the types generated from the
// specs, and that every route in the tables is a real operation with that answer. tsc fails on drift.
import type { z } from "zod";
import type { components as ApiComponents, operations as ApiOperations, paths as ApiPaths } from "./api.gen.js";
import type * as accounts from "./accounts.js";
import type * as assets from "./assets.js";
import type * as blobs from "./blobs.js";
import type * as errors from "./errors.js";
import type * as folders from "./folders.js";
import type * as formats from "./formats.js";
import type * as partialDate from "./partialDate.js";
import type * as people from "./people.js";
import type * as routes from "./routes.js";
import type * as status from "./status.js";
import type * as uploads from "./uploads.js";
import type { apiRoutes } from "./apiRoutes.js";
import type { components as StoreComponents, paths as StorePaths } from "./store.gen.js";
import type { storeRoutes } from "./storeRoutes.js";

type Same<A, B> = (<T>() => T extends A ? 1 : 2) extends <T>() => T extends B ? 1 : 2 ? true : false;
type Assert<T extends true> = T;
type Api = ApiComponents["schemas"];
type Store = StoreComponents["schemas"];

/** Each zod schema parses to its generated type, exactly. */
export type SchemaChecks = [
  Assert<Same<z.output<typeof accounts.Role>, Api["Role"]>>,
  Assert<Same<z.output<typeof accounts.Account>, Api["Account"]>>,
  Assert<Same<z.output<typeof accounts.MeResponse>, Api["MeResponse"]>>,
  Assert<Same<z.output<typeof assets.CapturedOnSource>, Api["CapturedOnSource"]>>,
  Assert<Same<z.output<typeof assets.Asset>, Api["Asset"]>>,
  Assert<Same<z.output<typeof assets.AssetListResponse>, Api["AssetListResponse"]>>,
  Assert<Same<z.output<typeof assets.UpdateAssetRequest>, Api["UpdateAssetRequest"]>>,
  Assert<Same<z.output<typeof assets.SetTagsRequest>, Api["SetTagsRequest"]>>,
  Assert<Same<z.output<typeof assets.ViewGrantResponse>, Api["ViewGrantResponse"]>>,
  Assert<Same<z.output<typeof blobs.DerivativeState>, Store["DerivativeState"]>>,
  Assert<Same<z.output<typeof blobs.RenditionName>, Store["RenditionName"]>>,
  Assert<Same<z.output<typeof blobs.RenditionInfo>, Store["RenditionInfo"]>>,
  Assert<Same<z.output<typeof blobs.BlobInfo>, Store["BlobInfo"]>>,
  Assert<Same<z.output<typeof errors.ErrorCode>, Api["ErrorCode"]>>,
  Assert<Same<z.output<typeof errors.ApiError>, Api["ApiError"]>>,
  Assert<Same<z.output<typeof folders.Visibility>, Api["Visibility"]>>,
  Assert<Same<z.output<typeof folders.Folder>, Api["Folder"]>>,
  Assert<Same<z.output<typeof folders.FolderListResponse>, Api["FolderListResponse"]>>,
  Assert<Same<z.output<typeof folders.CreateFolderRequest>, Api["CreateFolderRequest"]>>,
  Assert<Same<z.output<typeof folders.UpdateFolderRequest>, Api["UpdateFolderRequest"]>>,
  Assert<Same<z.output<typeof formats.AssetKind>, Api["AssetKind"]>>,
  Assert<Same<z.output<typeof formats.AcceptedMime>, Api["AcceptedMime"]>>,
  Assert<Same<z.output<typeof partialDate.PartialDate>, Api["PartialDate"]>>,
  Assert<Same<z.output<typeof people.Person>, Api["Person"]>>,
  Assert<Same<z.output<typeof people.PeopleListResponse>, Api["PeopleListResponse"]>>,
  Assert<Same<z.output<typeof routes.HealthResponse>, Api["HealthResponse"]>>,
  Assert<Same<z.output<typeof status.StatusState>, Api["StatusState"]>>,
  Assert<Same<z.output<typeof status.StatusResponse>, Api["StatusResponse"]>>,
  Assert<Same<z.output<typeof uploads.UploadStatus>, Api["UploadStatus"]>>,
  Assert<Same<z.output<typeof uploads.UploadRecord>, Api["UploadRecord"]>>,
  Assert<Same<z.output<typeof uploads.CreateUploadRequest>, Api["CreateUploadRequest"]>>,
  Assert<Same<z.output<typeof uploads.UploadGrantResponse>, Api["UploadGrantResponse"]>>,
  Assert<Same<z.output<typeof blobs.BlobId>, Store["BlobId"]>>,
  Assert<Same<keyof z.input<typeof assets.AssetListQuery>, keyof NonNullable<ApiOperations["listAssets"]["parameters"]["query"]>>>,
  Assert<Same<keyof z.input<typeof people.PeopleQuery>, keyof NonNullable<ApiOperations["listPeople"]["parameters"]["query"]>>>,
  Assert<Same<keyof z.input<typeof folders.DeleteFolderQuery>, keyof NonNullable<ApiOperations["deleteFolder"]["parameters"]["query"]>>>,
];

type Method<R> = R extends { method: infer M extends string } ? Lowercase<M> : never;
type JsonAnswer<O, S> = O extends { responses: infer Answers }
  ? S extends keyof Answers
    ? Answers[S] extends { content: { "application/json": infer Body } }
      ? Body
      : undefined
    : never
  : never;
type Parsed<R> = R extends { response: infer Schema } ? (Schema extends z.ZodType ? z.output<Schema> : undefined) : never;
type Success<R> = R extends { successStatus: infer S } ? S : never;
type RouteFits<R, Paths> = R extends { path: infer P extends keyof Paths }
  ? Method<R> extends keyof Paths[P]
    ? Same<Parsed<R>, JsonAnswer<Paths[P][Method<R>], Success<R>>>
    : false
  : false;

/** Every route: its path and method are in the spec, and its answer schema is the documented success body. */
export type RouteChecks = {
  api: { [K in keyof typeof apiRoutes]: Assert<RouteFits<(typeof apiRoutes)[K], ApiPaths>> };
  store: { [K in keyof typeof storeRoutes]: Assert<RouteFits<(typeof storeRoutes)[K], StorePaths>> };
};
