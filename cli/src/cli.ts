/**
 * argv → command input → gateway request. Options are the command's input
 * fields in kebab-case, typed from its JSON schema. `--input` supplies a JSON
 * object for values that are awkward or unsafe on a command line.
 */

import { z } from "zod/v4";
import {
  ConfigError,
  createClient,
  describeError,
  type Fetch,
  type OpenSocket,
} from "./client";
import { commands, type Command, type Context } from "./commands";

/** Where the reference hosts (server/, simp-mcp/) listen by default. */
export const DEFAULT_URL = "http://127.0.0.1:3000";

export type Env = Record<string, string | undefined>;

export interface Io {
  out(text: string): void;
  err(text: string): void;
  /** stderr is a terminal, so a setup link is also drawn there as a QR code. */
  errIsTTY: boolean;
  readStdin(): Promise<string>;
  readFile(path: string): Promise<string>;
}

export interface RunOptions {
  env?: Env;
  io?: Partial<Io>;
  fetch?: Fetch;
  openSocket?: OpenSocket;
}

class UsageError extends Error {}

/** DEFAULT_SIM_NUMBER, shared with simp-mcp so both read it the same way. */
export function readDefaultSimNumber(env: Env): number | undefined {
  const raw = env.DEFAULT_SIM_NUMBER?.trim();
  if (!raw) return undefined;
  if (!/^[1-9]\d*$/.test(raw)) {
    throw new ConfigError(
      `DEFAULT_SIM_NUMBER must be a positive integer from 1 to 8, got "${raw}"`,
    );
  }
  const num = Number(raw);
  if (!Number.isSafeInteger(num) || num < 1 || num > 8) {
    throw new ConfigError(
      `DEFAULT_SIM_NUMBER must be a positive integer from 1 to 8, got "${raw}"`,
    );
  }
  return num;
}

const kebab = (name: string) =>
  name.replace(/[A-Z]/g, (c) => `-${c.toLowerCase()}`);

interface Field {
  name: string;
  /** JSON schema of the value; for a nullable field, its non-null branch. */
  schema: any;
  nullable: boolean;
  required: boolean;
}

function fields(command: Command): Field[] {
  const json = z.toJSONSchema(command.input, { io: "input" }) as any;
  return Object.entries(json.properties ?? {}).map(([name, raw]: [string, any]) => {
    // A nullable field is anyOf [type, null]; type its option by the non-null branch.
    const values = raw.anyOf?.filter((branch: any) => branch.type !== "null");
    const nullable = values?.length === 1 && raw.anyOf.length === 2;
    return {
      name,
      schema: nullable ? { ...values[0], description: raw.description } : raw,
      nullable,
      required: json.required?.includes(name) ?? false,
    };
  });
}

const takesJson = (schema: any) =>
  schema.type === "object" ||
  (schema.type === "array" && schema.items?.type === "object");

function parseJson(flag: string, raw: string): unknown {
  try {
    return JSON.parse(raw);
  } catch {
    throw new UsageError(`${flag} expects JSON`);
  }
}

function parseValue(field: Field, flag: string, raw: string): unknown {
  const { type } = field.schema;
  if (field.nullable && raw === "null") return null;
  if (takesJson(field.schema)) return parseJson(flag, raw);
  if (type === "integer" || type === "number") {
    // Plain decimals only (no 0x10, 1e3). Anything else stays text, so
    // validation reports the field's real type.
    return /^-?\d+(\.\d+)?$/.test(raw) ? Number(raw) : raw;
  }
  if (type === "boolean") {
    if (raw === "true" || raw === "false") return raw === "true";
    throw new UsageError(`${flag} expects true or false`);
  }
  return raw;
}

interface Parsed {
  values: Record<string, unknown>;
  inputSource?: string;
  url?: string;
  help: boolean;
}

function parseArgs(command: Command, args: string[]): Parsed {
  const byFlag = new Map(fields(command).map((f) => [kebab(f.name), f]));
  const parsed: Parsed = { values: {}, help: false };
  const positionals: string[] = [];
  for (let i = 0; i < args.length; i++) {
    const arg = args[i]!;
    if (arg === "--") {
      positionals.push(...args.slice(i + 1));
      break;
    }
    if (arg === "-h" || arg === "--help") {
      parsed.help = true;
      continue;
    }
    if (!arg.startsWith("--")) {
      positionals.push(arg);
      continue;
    }
    const eq = arg.indexOf("=");
    const name = arg.slice(2, eq === -1 ? undefined : eq);
    const inline = eq === -1 ? undefined : arg.slice(eq + 1);
    const flag = `--${name}`;
    const negated = name.startsWith("no-")
      ? byFlag.get(name.slice(3))
      : undefined;
    if (negated?.schema.type === "boolean" && inline === undefined) {
      if (negated.name in parsed.values)
        throw new UsageError(`--${name.slice(3)} given more than once`);
      parsed.values[negated.name] = false;
      continue;
    }
    const field = byFlag.get(name);
    if (!field && name !== "url" && name !== "input")
      throw new UsageError(
        `unknown option ${flag} for "${command.path.join(" ")}"`,
      );
    // Only list options repeat; a second scalar value is a mistake, not an override.
    if (field && field.schema.type !== "array" && field.name in parsed.values)
      throw new UsageError(`${flag} given more than once`);
    if (field?.schema.type === "boolean" && inline === undefined) {
      parsed.values[field.name] = true;
      continue;
    }
    const raw = inline ?? args[++i];
    if (raw === undefined) throw new UsageError(`${flag} needs a value`);
    if (!field) {
      if (name === "url") parsed.url = raw;
      else parsed.inputSource = raw;
    } else if (field.schema.type === "array" && !takesJson(field.schema)) {
      // Repeat the option for each item; a valid JSON string array (e.g. [] or ["sms"])
      // replaces the list, while literal values starting with `[` (e.g. "[2026]-img.png")
      // fall back to a literal string entry.
      let jsonList: string[] | undefined;
      if (raw.startsWith("[")) {
        try {
          const candidate = JSON.parse(raw);
          if (
            Array.isArray(candidate) &&
            candidate.every((item) => typeof item === "string")
          ) {
            jsonList = candidate;
          }
        } catch {
          // Not valid JSON; treat `raw` as a literal string item.
        }
      }
      if (jsonList !== undefined) {
        parsed.values[field.name] = jsonList;
      } else {
        const list = parsed.values[field.name];
        parsed.values[field.name] = [...(Array.isArray(list) ? list : []), raw];
      }
    } else {
      parsed.values[field.name] =
        field.schema.type === "array"
          ? parseJson(flag, raw)
          : parseValue(field, flag, raw);
    }
  }
  const names = command.positional ?? [];
  if (positionals.length > names.length)
    throw new UsageError(`unexpected argument "${positionals[names.length]}"`);
  positionals.forEach((value, i) => {
    const name = names[i]!;
    if (name in parsed.values)
      throw new UsageError(`<${name}> given both as an argument and as --${kebab(name)}`);
    parsed.values[name] = value;
  });
  return parsed;
}

function label(command: Command, field: Field): string {
  if ((command.positional ?? []).includes(field.name)) return `<${field.name}>`;
  return `--${kebab(field.name)}`;
}

function valueHint(schema: any): string {
  if (schema.type === "boolean") return "";
  if (takesJson(schema)) return " <json>";
  if (schema.type === "array") return `${valueHint(schema.items)}...`;
  if (schema.enum) return ` ${schema.enum.join("|")}`;
  return ` <${schema.format ?? schema.type ?? "value"}>`;
}

function commandHelp(command: Command): string {
  const list = fields(command);
  const positional = (command.positional ?? [])
    .map((name) => ` <${name}>`)
    .join("");
  const rows = list.map((f) => {
    const name =
      f.schema.type === "boolean"
        ? `--[no-]${kebab(f.name)}`
        : `--${kebab(f.name)}`;
    const notes = [
      f.schema.description,
      f.nullable ? "(null clears it)" : undefined,
      f.required ? "(required)" : undefined,
    ];
    if (f.schema.default !== undefined)
      notes.push(`(default ${JSON.stringify(f.schema.default)})`);
    return [`${name}${valueHint(f.schema)}`, notes.filter(Boolean).join(" ")];
  });
  rows.push([
    "--input <file|->",
    "Read options from a JSON object file, or - for stdin.",
  ]);
  const width = Math.max(...rows.map(([left]) => left!.length)) + 2;
  return [
    `Usage: simp ${command.path.join(" ")}${positional} [options]`,
    "",
    command.description,
    "",
    "Options:",
    ...rows.map(([left, right]) => `  ${left!.padEnd(width)}${right}`),
    "",
    `MCP tool: ${command.tool}`,
  ].join("\n");
}

function listHelp(list: Command[], heading: string): string {
  const width = Math.max(...list.map((c) => c.path.join(" ").length)) + 2;
  const summary = (c: Command) => c.description.split(/(?<=\.) /)[0];
  return [
    heading,
    "",
    "Commands:",
    ...list.map((c) => `  ${c.path.join(" ").padEnd(width)}${summary(c)}`),
  ].join("\n");
}

const mainHelp = () =>
  [
    listHelp(
      commands,
      "simp: admin CLI for a SIMP gateway. simp-mcp exposes the same commands as MCP tools.\n\nUsage: simp <command> [arguments] [options]",
    ),
    "",
    "Global options:",
    `  --url <url>   Gateway API base URL (default $SIMP_URL, else ${DEFAULT_URL})`,
    "  -h, --help    Show help; after a command, show its options",
    "",
    "Environment:",
    "  SIMP_URL            Gateway API base URL",
    "  SERVER_SECRET       Server secret, sent as x-server-secret",
    "  DEFAULT_SIM_NUMBER  SIM slot for sms send when --sim-number is omitted",
    "",
    "Prints the API's JSON data. Exit 0 on success, 1 on a gateway or network error, 2 on a usage error.",
  ].join("\n");

/** A setup link (spec/core/transport.md) as a QR code with a light quiet zone, for any terminal theme. */
async function setupQr(link: string): Promise<string> {
  // Loaded only to draw one; simp-mcp returns the link as JSON and never needs it.
  const QRCode = await import("qrcode");
  const code = await QRCode.toString(link, { type: "terminal", small: true });
  return `${code}Scan with SIMP on the phone. The code is a credential: show it only to the person setting up the phone.`;
}

async function readInput(
  source: string,
  io: Io,
): Promise<Record<string, unknown>> {
  let text: string;
  try {
    text = source === "-" ? await io.readStdin() : await io.readFile(source);
  } catch (error) {
    const reason = error instanceof Error ? error.message : String(error);
    throw new UsageError(`cannot read --input ${source}: ${reason}`);
  }
  const value = parseJson(`--input ${source}`, text);
  if (!value || typeof value !== "object" || Array.isArray(value))
    throw new UsageError(`--input ${source} must hold a JSON object`);
  return value as Record<string, unknown>;
}

export async function runCli(
  argv: string[],
  options: RunOptions = {},
): Promise<number> {
  const env = options.env ?? process.env;
  const io: Io = {
    out: (text) => process.stdout.write(`${text}\n`),
    err: (text) => process.stderr.write(`${text}\n`),
    errIsTTY: process.stderr.isTTY === true,
    readStdin: () => Bun.stdin.text(),
    readFile: (path) => Bun.file(path).text(),
    ...options.io,
  };
  // `simp help sms send` is `simp sms send --help`.
  if (argv[0] === "help") argv = [...argv.slice(1), "--help"];
  // Global options may precede the command words.
  let url = env.SIMP_URL?.trim() || DEFAULT_URL;
  let help = false;
  let i = 0;
  for (; i < argv.length && argv[i]!.startsWith("-"); i++) {
    const arg = argv[i]!;
    if (arg === "--") {
      i++;
      break;
    }
    if (arg === "-h" || arg === "--help") help = true;
    else if (arg.startsWith("--url=")) url = arg.slice(6);
    else if (arg === "--url") {
      if (argv[i + 1] === undefined) {
        io.err("simp: --url needs a value");
        return 2;
      }
      url = argv[++i]!;
    } else {
      io.err(`simp: unknown option ${arg}\n\n${mainHelp()}`);
      return 2;
    }
  }
  const rest = argv.slice(i);
  const words: string[] = [];
  for (const arg of rest) {
    if (arg.startsWith("-")) break;
    words.push(arg);
  }
  const command = commands
    .filter((c) => c.path.every((word, n) => words[n] === word))
    .sort((a, b) => b.path.length - a.path.length)[0];
  if (!command) {
    const group = commands.filter(
      (c) => c.path.length > 1 && c.path[0] === words[0],
    );
    const text = group.length
      ? listHelp(
          group,
          `Usage: simp ${words[0]} <command> [arguments] [options]`,
        )
      : mainHelp();
    if (help || rest.includes("--help") || rest.includes("-h")) {
      io.out(text);
      return 0;
    }
    // A bare group name (`simp sms`) is a request for that group's commands.
    io.err(
      words.length <= (group.length ? 1 : 0)
        ? text
        : `simp: unknown command "${words.join(" ")}"\n\n${text}`,
    );
    return 2;
  }

  let input: Record<string, unknown>;
  try {
    const parsed = parseArgs(command, rest.slice(command.path.length));
    if (help || parsed.help) {
      io.out(commandHelp(command));
      return 0;
    }
    if (parsed.url !== undefined) url = parsed.url;
    input = {
      ...(parsed.inputSource ? await readInput(parsed.inputSource, io) : {}),
      ...parsed.values,
    };
    const missing = fields(command).filter(
      (f) => f.required && input[f.name] === undefined,
    );
    if (missing.length)
      throw new UsageError(
        `missing ${missing.map((f) => label(command, f)).join(", ")}`,
      );
    const result = command.input.safeParse(input);
    if (!result.success) {
      const problems = result.error.issues.map((issue) => {
        const [head, ...path] = issue.path;
        const field = fields(command).find((f) => f.name === head);
        const where = field
          ? label(command, field) +
            path
              .map((p) => (typeof p === "number" ? `[${p}]` : `.${String(p)}`))
              .join("")
          : "--input";
        return `${where}: ${issue.message}`;
      });
      throw new UsageError(problems.join("\n"));
    }
    input = result.data;
  } catch (error) {
    if (!(error instanceof UsageError)) throw error;
    io.err(
      `simp ${command.path.join(" ")}: ${error.message}\nRun "simp ${command.path.join(" ")} --help" for options.`,
    );
    return 2;
  }

  // Local configuration is checked before any request, like usage.
  let context: Context;
  try {
    context = {
      client: createClient({
        url,
        secret: env.SERVER_SECRET?.trim() || undefined,
        fetch: options.fetch,
        openSocket: options.openSocket,
      }),
      defaultSimNumber: readDefaultSimNumber(env),
    };
  } catch (error) {
    if (!(error instanceof ConfigError)) throw error;
    io.err(`simp: ${error.message}`);
    return 2;
  }

  try {
    const result = (await command.run(context, input)) ?? null;
    io.out(JSON.stringify(result, null, 2));
    // stdout stays JSON; the person at the terminal also gets a code to scan.
    const link = (result as { setupLink?: unknown } | null)?.setupLink;
    if (io.errIsTTY && typeof link === "string") io.err(await setupQr(link));
    return 0;
  } catch (error) {
    io.err(`simp: ${describeError(error)}`);
    return 1;
  }
}
