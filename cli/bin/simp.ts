#!/usr/bin/env bun
/** simp entry point. Run `simp --help`, or `bun cli/bin/simp.ts --help` from the repo root. */
import { runCli } from "../src/cli";

// exitCode, not exit(), so piped stdout is flushed before the process ends.
process.exitCode = await runCli(process.argv.slice(2));
