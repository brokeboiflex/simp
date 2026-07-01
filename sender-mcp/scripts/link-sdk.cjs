#!/usr/bin/env node
/**
 * Postinstall hook: ensure `anytech-sender` resolves to the sibling
 * `sdk/bun/` package so `import "anytech-sender"` works in this package.
 *
 * Why: Bun's workspace symlinking is unreliable on Windows — packages
 * with a `files` whitelist in their package.json sometimes get skipped
 * silently. Doing the link explicitly is portable and obvious.
 *
 * Behavior:
 *   - If `node_modules/anytech-sender` already exists (or symlinks to
 *     `sdk/bun/`), do nothing.
 *   - Otherwise, create a junction (Windows) or symlink (POSIX) at
 *     `node_modules/anytech-sender` pointing at `../sdk/bun`.
 *
 * Errors are non-fatal: the script logs and exits 0 so the install
 * completes even if the link can't be created.
 */

const fs = require("node:fs");
const path = require("node:path");

const here = __dirname;
const pkgRoot = path.resolve(here, "..");
const target = path.resolve(pkgRoot, "..", "sdk", "bun");
const linkPath = path.join(pkgRoot, "node_modules", "anytech-sender");

if (!fs.existsSync(target)) {
  console.warn(
    `[link-sdk] SDK not found at ${target}; skipping. Did you clone the whole repo?`,
  );
  process.exit(0);
}

try {
  // Resolve existing link, if any.
  let existing = null;
  try {
    existing = fs.realpathSync(linkPath);
  } catch {
    // No existing entry.
  }
  if (existing) {
    const want = fs.realpathSync(target);
    if (path.relative(existing, want) === "") {
      // Already linked correctly.
      process.exit(0);
    }
    // Wrong target — replace.
    fs.rmSync(linkPath, { recursive: true, force: true });
  }

  fs.mkdirSync(path.dirname(linkPath), { recursive: true });

  // Use a junction on Windows so we don't need elevated privileges.
  // On POSIX, fs.symlink works as expected.
  const type = process.platform === "win32" ? "junction" : "dir";
  fs.symlinkSync(target, linkPath, type);
  console.log(`[link-sdk] linked ${linkPath} -> ${target}`);
} catch (err) {
  console.warn(`[link-sdk] could not create link: ${err.message}`);
  // Don't fail the install over this.
  process.exit(0);
}
