/**
 * Generate `src/domain.generated.ts` from the JSON Schemas in /spec/schemas/.
 *
 * Run with:  bun run gen:types
 *
 * The output is committed to the repo. CI runs this script and `git diff`s
 * the result; if the file changed, the build fails. This forces every spec
 * change to be accompanied by the regenerated SDK types in the same patch.
 *
 * Strategy: each schema lives in its own file in /spec/schemas/ so the
 * OpenAPI spec can `$ref` it cleanly. For TypeScript generation, we merge
 * all schemas into a single virtual schema with a `$defs` block and call
 * the compiler once. This avoids duplicate-identifier errors and produces
 * a single coherent type module.
 *
 * ── Date mapping ────────────────────────────────────────────────────────
 * The JSON Schemas use `type: "string", format: "date-time"` for timestamps.
 * On the wire that's a string. In the SDK, timestamps are `Date` objects —
 * the Drizzle adapter returns them as `Date`, and the rest of the SDK
 * code (`devices.ts`, `sms.ts`, …) uses them as such. We post-process the
 * generator output to swap `string` -> `Date` for any property with
 * `format: "date-time"`. The mapping rule is mechanical and documented
 * here; if it ever needs to diverge from the spec, do it in this file.
 */

import { compile } from "json-schema-to-typescript";
import { mkdir } from "node:fs/promises";
import { dirname, resolve } from "node:path";

const SCHEMAS_DIR = resolve(import.meta.dir, "../../../spec/schemas");
const OUT_FILE = resolve(import.meta.dir, "../src/domain.generated.ts");

// Order matters for readability of the output. Foundation types first.
const SCHEMA_ORDER = [
  "api-error.json",
  "device.json",
  "registered-device.json",
  "register-device-input.json",
  "mms-attachment.json",
  "mms-attachment-input.json",
  "media.json",
  "sms.json",
  "sms-batch.json",
  "send-sms-input.json",
  "send-bulk-sms-input.json",
  "send-sms-result.json",
  "receive-sms-input.json",
  "update-sms-status-input.json",
  "paginated-meta.json",
  "paginated-sms.json",
  "sms-batch-with-messages.json",
  "stats.json",
  "webhook-subscription.json",
  "webhook-notification.json",
  "paginated-notifications.json",
];

const BANNER = `/**
 * ─────────────────────────────────────────────────────────────────────────
 *  AUTO-GENERATED — DO NOT EDIT.
 *  Source: ../../spec/schemas/*.json
 *  Regenerate: \`bun run gen:types\` from sdk/bun/
 *  CI verifies this file is up to date.
 *
 *  Mapping rule: any property declared as
 *    { "type": "string", "format": "date-time" }
 *  in the source schema is emitted here as \`Date\`, not \`string\`. This
 *  matches the SDK's internal representation; the wire format is ISO-8601
 *  string per the OpenAPI spec. See scripts/generate-types.ts.
 * ─────────────────────────────────────────────────────────────────────────
 */
`;

async function main() {
  // Read all schemas, keyed by their declared `title` (used as $defs key).
  const defs: Record<string, Record<string, unknown>> = {};
  // Track which properties are date-time so we can post-process.
  const dateTimeFields: Record<string, Set<string>> = {};

  for (const file of SCHEMA_ORDER) {
    const path = `${SCHEMAS_DIR}/${file}`;
    const schema = (await Bun.file(path).json()) as Record<string, unknown>;
    const title = schema.title as string;
    if (!title) {
      throw new Error(`${file} is missing a "title" — required for $defs key`);
    }
    if (defs[title]) {
      throw new Error(`Duplicate schema title "${title}" in ${file}`);
    }
    defs[title] = schema;

    // Collect date-time property names from this schema (top-level only —
    // we don't recurse, because date-time fields live at the top of every
    // type we have).
    const props = schema.properties as
      Record<string, Record<string, unknown>> | undefined;
    if (props) {
      for (const [name, prop] of Object.entries(props)) {
        if (prop.format === "date-time") {
          if (!dateTimeFields[title]) dateTimeFields[title] = new Set();
          dateTimeFields[title].add(name);
        }
      }
    }
  }

  // Build a file→title map so we can rewrite "./foo.json" refs to
  // "#/$defs/<Title>" within the synthetic root.
  const fileToTitle: Record<string, string> = {};
  for (const [title, schema] of Object.entries(defs)) {
    const id = (schema.$id as string | undefined) ?? "";
    if (id) {
      const filename = id.split("/").pop();
      if (filename) fileToTitle[`./${filename}`] = title;
    }
  }

  // Build a synthetic single-file schema. The root references every $def
  // as an optional `properties` member so the compiler walks into each
  // one. The root is not a meaningful shape on its own.
  const rootProps: Record<string, unknown> = {};
  for (const title of Object.keys(defs)) {
    rootProps[title] = { $ref: `#/$defs/${title}` };
  }
  const virtualRoot = {
    $schema: "https://json-schema.org/draft/2020-12/schema",
    $id: "https://anytech.dev/schemas/_all.json",
    title: "AnytechSender",
    type: "object",
    $defs: defs,
    properties: rootProps,
  };

  // Rewrite any $ref of the form "./foo.json" to "#/$defs/<Title>".
  function rewriteRefs(node: unknown): unknown {
    if (Array.isArray(node)) return node.map(rewriteRefs);
    if (node && typeof node === "object") {
      const out: Record<string, unknown> = {};
      for (const [k, v] of Object.entries(node as Record<string, unknown>)) {
        if (k === "$ref" && typeof v === "string" && v in fileToTitle) {
          out[k] = `#/$defs/${fileToTitle[v]}`;
        } else {
          out[k] = rewriteRefs(v);
        }
      }
      return out;
    }
    return node;
  }

  const rewritten = rewriteRefs(virtualRoot) as typeof virtualRoot;

  let ts = await compile(rewritten, "AnytechSender", {
    bannerComment: "",
    style: { semi: true, singleQuote: false },
    unreachableDefinitions: false,
    additionalProperties: false,
    // A bound above this emits a plain array instead of one tuple per length
    // (attachments allow 20); minItems: 1 still emits [T, ...T[]].
    maxItems: 1,
  });

  // Post-process: map `format: "date-time"` to `Date`. The generator
  // emits a single `interface` or `type` per $def. We scan the output
  // for the type's opening line and replace string-type fields inside.
  for (const [typeName, fields] of Object.entries(dateTimeFields)) {
    for (const field of fields) {
      // Match:   field: string;       | field?: string;
      //          field: string | null;| field?: string | null;
      const re = new RegExp(
        `(\\b${escapeRegex(field)}\\??:\\s*)string(\\s*\\|\\s*null)?`,
        "g",
      );
      ts = ts.replace(re, (_m, head, tail) => `${head}Date${tail ?? ""}`);
    }
  }

  await mkdir(dirname(OUT_FILE), { recursive: true });
  await Bun.write(OUT_FILE, BANNER + "\n" + ts + "\n");

  console.log(
    `Generated ${OUT_FILE} from ${SCHEMA_ORDER.length} schema files.`,
  );
}

function escapeRegex(s: string): string {
  return s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

main().catch((err) => {
  console.error("Type generation failed:", err);
  process.exit(1);
});
