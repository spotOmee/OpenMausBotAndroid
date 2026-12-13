import assert from "node:assert/strict";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import path from "node:path";
import test from "node:test";

import { publishExclusiveRecord } from "./data-dir-lease.mjs";

const roots = [];
test.afterEach(() => {
  for (const root of roots.splice(0)) rmSync(root, { recursive: true, force: true });
});

for (const code of ["EACCES", "EPERM"]) {
  test(`falls back to exclusive write when Android SELinux denies link(2) with ${code}`, () => {
    const dir = mkdtempSync(path.join(tmpdir(), "omb-android-lease-"));
    roots.push(dir);
    const candidate = path.join(dir, "candidate");
    const target = path.join(dir, "openmausbot-server.lease");
    const payload = JSON.stringify({ version: 1, pid: 123 }) + "\n";
    writeFileSync(candidate, payload, { flag: "wx", mode: 0o600 });

    const deniedLink = () => {
      throw Object.assign(new Error(`${code}: link denied`), { code });
    };

    assert.equal(publishExclusiveRecord(candidate, target, payload, { platform: "android", link: deniedLink }), true);
    assert.equal(readFileSync(target, "utf8"), payload);
    // A second contender hitting the exclusive fallback still observes EEXIST and returns false.
    assert.equal(publishExclusiveRecord(candidate, target, payload, { platform: "android", link: deniedLink }), false);
  });
}

test("still rejects link(2) EACCES on non-Android platforms", () => {
  const dir = mkdtempSync(path.join(tmpdir(), "omb-linux-lease-"));
  roots.push(dir);
  assert.throws(
    () => publishExclusiveRecord(path.join(dir, "a"), path.join(dir, "b"), "x", {
      platform: "linux",
      link: () => { throw Object.assign(new Error("EACCES"), { code: "EACCES" }); },
    }),
    /EACCES/,
  );
});
