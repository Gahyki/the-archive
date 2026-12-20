import assert from "node:assert/strict";
import { test } from "node:test";
import {
  buildFolderTree,
  childFolders,
  type FolderNode,
  folderPath,
  folderPathLabel,
  subtreeIds,
} from "../src/lib/folderTree.js";
import { folder, publicRoot } from "./fixtures.js";

function names(nodes: FolderNode[]): unknown[] {
  return nodes.map((node) => (node.children.length ? [node.folder.name, names(node.children)] : node.folder.name));
}

test("the tree puts the public root first, then private and shared roots, and sorts children by name, numbers as numbers", () => {
  const trips = folder("Trips", publicRoot.id);
  const y10 = folder("2010", trips.id);
  const y9 = folder("2009", trips.id);
  const day2 = folder("Day 2", y10.id);
  const day10 = folder("Day 10", y10.id);
  const art = folder("art", publicRoot.id);
  const privateRoot = folder("Mine", null, { visibility: "private" });
  const sharedRoot = folder("Family", null, { visibility: "shared" });
  const tree = buildFolderTree([day10, sharedRoot, privateRoot, trips, y10, art, day2, y9, publicRoot]);
  assert.deepEqual(names(tree), [
    ["Public", ["art", ["Trips", ["2009", ["2010", ["Day 2", "Day 10"]]]]]],
    "Mine",
    "Family",
  ]);
});

test("a folder whose parent isn't visible becomes a root, and a loop drops nothing", () => {
  const orphan = folder("Shared with me", "00000000-0000-4000-8000-999999999999");
  const a = folder("A", null);
  const b = folder("B", a.id);
  const loopA = { ...a, parentId: b.id };
  const tree = buildFolderTree([publicRoot, orphan, loopA, b]);
  const all = (nodes: FolderNode[]): string[] => nodes.flatMap((node) => [node.folder.name, ...all(node.children)]);
  assert.deepEqual(all(tree).sort(), ["A", "B", "Public", "Shared with me"]);
  assert.equal(tree[0]?.folder.id, publicRoot.id);
});

test("paths run from the top down and stop at what isn't visible", () => {
  const trips = folder("Trips", publicRoot.id);
  const y10 = folder("2010", trips.id);
  const folders = [publicRoot, trips, y10];
  assert.deepEqual(
    folderPath(folders, y10.id).map((entry) => entry.name),
    ["Public", "Trips", "2010"],
  );
  assert.equal(folderPathLabel(folders, y10.id), "Public / Trips / 2010");
  assert.deepEqual(folderPath(folders, "00000000-0000-4000-8000-999999999999"), []);
  const orphan = folder("Alone", "00000000-0000-4000-8000-999999999998");
  assert.deepEqual(
    folderPath([...folders, orphan], orphan.id).map((entry) => entry.name),
    ["Alone"],
  );
});

test("a subtree holds the folder and everything below it", () => {
  const trips = folder("Trips", publicRoot.id);
  const y10 = folder("2010", trips.id);
  const day = folder("Day", y10.id);
  const other = folder("Other", publicRoot.id);
  const folders = [publicRoot, trips, y10, day, other];
  assert.deepEqual([...subtreeIds(folders, trips.id)].sort(), [trips.id, y10.id, day.id].sort());
  assert.deepEqual(
    childFolders(folders, publicRoot.id).map((entry) => entry.name),
    ["Other", "Trips"],
  );
});
