import assert from "node:assert/strict";
import { test } from "node:test";
import { normalizePersonName, PersonName, personKey } from "../../src/contract/people.js";

test("names are trimmed and their spaces collapsed", () => {
  assert.equal(normalizePersonName("  Jason   Kim "), "Jason Kim");
  assert.equal(normalizePersonName("Ana\tMaría"), "Ana María");
  assert.equal(PersonName.parse("  Jason  Kim "), "Jason Kim");
});

test("the key ignores case and Unicode form, so variants are one person", () => {
  assert.equal(personKey("Jason Kim"), personKey("  jason   KIM"));
  assert.equal(personKey("Jose\u0301"), personKey("Jos\u00e9"));
  assert.equal(personKey("\uff2a\uff41\uff53\uff4f\uff4e"), personKey("jason"));
  assert.notEqual(personKey("Jason Kim"), personKey("Jason Kimm"));
});

test("empty, too long or control-character names are refused", () => {
  assert.equal(PersonName.safeParse("   ").success, false);
  assert.equal(PersonName.safeParse("x".repeat(81)).success, false);
  assert.equal(PersonName.safeParse("a\u0000b").success, false);
  assert.equal(PersonName.safeParse("x".repeat(80)).success, true);
});
