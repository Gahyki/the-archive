import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { describe, test } from "node:test";
import {
  type AccessDecision,
  type AccessRequest,
  type AssetAction,
  type AssetRef,
  accessPolicy,
  admits,
  can,
  type FolderAction,
  type FolderRef,
} from "../../src/contract/access.js";
import type { Account } from "../../src/contract/accounts.js";
import type { Visibility } from "../../src/contract/folders.js";

// The cases the api's AccessPolicy test runs too (openapi/cases/access.json), so the buttons
// the web shows follow the api's rules.
type AccessCase = {
  why: string;
  accounts: string[];
  actions: string[];
  folder?: string;
  parent?: string;
  visibility?: Visibility;
  asset?: string;
  expected: string;
};

type AccessCases = {
  accounts: Record<string, Account>;
  folders: Record<string, FolderRef>;
  assets: Record<string, AssetRef>;
  admits: { account: string; admits: boolean }[];
  cases: AccessCase[];
};

const shared = JSON.parse(
  readFileSync(new URL("../../../openapi/cases/access.json", import.meta.url), "utf8"),
) as AccessCases;

function named<T>(table: Record<string, T>, name: string | undefined): T {
  const value = name === undefined ? undefined : table[name];
  assert.ok(value, `no such entry: ${name}`);
  return value;
}

function request(entry: AccessCase, action: string): AccessRequest {
  if (action === "create-folder") {
    assert.ok(entry.visibility, entry.why);
    return { action, parent: named(shared.folders, entry.parent), visibility: entry.visibility };
  }
  if (entry.asset !== undefined) {
    return {
      action: action as AssetAction,
      asset: named(shared.assets, entry.asset),
      folder: named(shared.folders, entry.folder),
    };
  }
  return { action: action as FolderAction, folder: named(shared.folders, entry.folder) };
}

function decision(expected: string): AccessDecision {
  return expected === "allowed" ? { allowed: true } : ({ allowed: false, reason: expected } as AccessDecision);
}

describe("the shared access cases", () => {
  test("admits owner and premium accounts only", () => {
    for (const entry of shared.admits) {
      assert.equal(admits(named(shared.accounts, entry.account)), entry.admits, entry.account);
    }
  });

  test("every case gives its expected decision", () => {
    for (const entry of shared.cases) {
      for (const accountName of entry.accounts) {
        for (const action of entry.actions) {
          assert.deepEqual(
            can(named(shared.accounts, accountName), request(entry, action)),
            decision(entry.expected),
            `${entry.why}: ${accountName} ${action}`,
          );
        }
      }
    }
  });
});

describe("only the web's copy", () => {
  const owner = named(shared.accounts, "owner");
  const premium = named(shared.accounts, "premium");
  const trips = named(shared.folders, "trips");
  const photo = named(shared.assets, "photo");

  test("accessPolicy is the same pair of functions", () => {
    assert.equal(accessPolicy.admits, admits);
    assert.equal(accessPolicy.can, can);
  });

  test("requests of the wrong shape are refused: an asset action without its asset, a folder action with one, or an unknown action", () => {
    const misShaped = [
      { action: "delete", folder: trips },
      { action: "view", folder: trips },
      { action: "rename", folder: trips },
      { action: "list", asset: photo, folder: trips },
      { action: "upload", asset: photo, folder: trips },
      { action: "share", folder: trips },
      { action: "share", asset: photo, folder: trips },
    ];
    for (const account of [owner, premium]) {
      for (const entry of misShaped) {
        assert.deepEqual(
          can(account, entry as never),
          { allowed: false, reason: "not-permitted" },
          JSON.stringify(entry),
        );
      }
    }
  });
});
