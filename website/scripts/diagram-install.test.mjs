import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

const WEBSITE = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const RENDER_SCRIPT = path.join(WEBSITE, "diagrams", "render.sh");
const EXPECTED_INSTALL =
  "go install github.com/NexusFox88/iso-topology/cmd/isotopo@latest";

test("diagram install hints use the declared isotopo module path", () => {
  const source = readFileSync(RENDER_SCRIPT, "utf8");
  const commands = [...source.matchAll(/go install ([^\s"']+)/g)].map(
    (match) => `go install ${match[1]}`,
  );

  assert.ok(commands.length >= 2);
  for (const command of commands) {
    assert.equal(command, EXPECTED_INSTALL);
  }
  assert.doesNotMatch(source, /github\.com\/MarkovWangRR\/iso-topology/);
});

test("render script parses as bash", () => {
  execFileSync("bash", ["-n", RENDER_SCRIPT]);
});
