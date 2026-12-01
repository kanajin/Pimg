import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { lstat, mkdir, readFile, writeFile } from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const repository = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const exact = new Set([
  "Cargo.toml",
  "Cargo.lock",
  "flake.nix",
  "flake.lock",
  "package.json",
  "package-lock.json",
  "apps/web/index.html",
  "apps/web/package.json",
  "apps/web/tsconfig.json",
  "apps/web/vite.config.ts",
  "crates/server/Cargo.toml",
  "crates/server/tests/fixtures/sample.png",
  "deploy/build-in-container.sh",
  "deploy/nas-smoke.sh",
  "deploy/nas-certificates.sh",
  "deploy/nas-service.sh",
  "deploy/compose.yaml",
  "deploy/Caddyfile",
]);
function included(path) {
  return (
    exact.has(path) ||
    /^apps\/web\/src\/[\w/.-]+\.(tsx?|css)$/.test(path) ||
    /^crates\/server\/(src|tests)\/[\w/.-]+\.rs$/.test(path) ||
    /^crates\/server\/migrations\/\d{4}_[\w-]+\.sql$/.test(path) ||
    /^nix\/[\w.-]+\.(nix|patch)$/.test(path)
  );
}
function gitFiles(...options) {
  return execFileSync("git", ["ls-files", "-z", ...options], {
    cwd: repository,
    encoding: "utf8",
  })
    .split("\0")
    .filter(included);
}

async function main() {
  if (process.argv.length !== 3) {
    throw new Error(
      "Usage: node deploy/prepare-nas-source.mjs NEW_OUTPUT_DIRECTORY",
    );
  }
  const untracked = gitFiles("--others", "--exclude-standard");
  if (untracked.length) {
    throw new Error(
      `Review and git add new source files first: ${untracked.join(", ")}`,
    );
  }
  const paths = gitFiles("--cached").sort();
  for (const path of exact) {
    if (!paths.includes(path))
      throw new Error(`Required source missing from Git index: ${path}`);
  }
  // Capture bytes before creating output. Never follow source file or directory symlinks.
  const files = [];
  for (const path of paths) {
    let part = repository;
    for (const component of path.split("/")) {
      part = join(part, component);
      const kind = await lstat(part);
      if (kind.isSymbolicLink())
        throw new Error(`Source symlink refused: ${path}`);
    }
    if (!(await lstat(part)).isFile())
      throw new Error(`Not a regular source file: ${path}`);
    const bytes = await readFile(part);
    files.push({
      path,
      bytes,
      sha256: createHash("sha256").update(bytes).digest("hex"),
    });
  }
  const output = resolve(process.argv[2]);
  await mkdir(output, { mode: 0o700 }); // Existing output is never reused, even if empty.
  await mkdir(join(output, "source"), { mode: 0o755 });
  for (const { path, bytes } of files) {
    const destination = join(output, "source", path);
    await mkdir(dirname(destination), { recursive: true, mode: 0o755 });
    await writeFile(destination, bytes, { flag: "wx", mode: 0o644 });
  }
  await writeFile(
    join(output, "SOURCE-INPUTS.sha256"),
    files.map(({ path, sha256 }) => `${sha256}  source/${path}\n`).join(""),
    { flag: "wx", mode: 0o600 },
  );
  await writeFile(
    join(output, "source.json"),
    JSON.stringify(
      {
        format: 1,
        files: files.length,
        migrations: paths.filter((path) =>
          path.startsWith("crates/server/migrations/"),
        ),
        bytes: files.reduce((total, { bytes }) => total + bytes.length, 0),
      },
      null,
      2,
    ) + "\n",
    { flag: "wx", mode: 0o600 },
  );
  console.log(
    `Prepared ${files.length} source files in ${output}; no upload or build performed.`,
  );
}

main().catch((error) => {
  console.error(error.message);
  process.exitCode = 1;
});
