import { copyFileSync, mkdirSync, readdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import ts from "typescript";

const rootDir = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const vendorSrcDir = join(rootDir, "adapters/drizzle/vendor/postgres");
const esmOutDir = join(rootDir, "dist/adapters/drizzle/vendor/postgres");
const cjsOutDir = join(rootDir, "dist/cjs/adapters/drizzle/vendor/postgres");

mkdirSync(esmOutDir, { recursive: true });
mkdirSync(cjsOutDir, { recursive: true });
mkdirSync(join(rootDir, "dist/cjs"), { recursive: true });

writeFileSync(
  join(rootDir, "dist/cjs/package.json"),
  '{"type":"commonjs"}\n',
  "utf8",
);

for (const entry of readdirSync(vendorSrcDir)) {
  const srcPath = join(vendorSrcDir, entry);
  if (entry.endsWith(".js")) {
    const sourceText = readFileSync(srcPath, "utf8");
    writeFileSync(join(esmOutDir, entry), sourceText, "utf8");

    const transpiled = ts.transpileModule(sourceText, {
      fileName: entry,
      compilerOptions: {
        target: ts.ScriptTarget.ES2022,
        module: ts.ModuleKind.CommonJS,
        esModuleInterop: true,
        removeComments: false,
      },
    });
    writeFileSync(join(cjsOutDir, entry), transpiled.outputText, "utf8");
  } else if (entry.endsWith(".d.ts") || entry === "LICENSE") {
    copyFileSync(srcPath, join(esmOutDir, entry));
    copyFileSync(srcPath, join(cjsOutDir, entry));
  }
}
