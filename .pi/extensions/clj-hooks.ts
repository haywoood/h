/**
 * Clojure hooks for pi, slimmed for `h` from petra-pi-clojure-mcp-kit.
 *
 * One job: after every successful edit/write of a .clj[sc] file, run
 * clj-paren-repair (delimiter repair + cljfmt, zero tokens) and — when the
 * formatter changed the file — tell the model to re-read before its next
 * edit. This kills both the paren-edit death loop and the oldText-desync
 * loop it causes.
 *
 * Dropped from the petra original (project-specific there): the shadow-cljs
 * compile blocks and the clojure_edit steering.
 */

import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";
import { execFile } from "node:child_process";
import { readFile } from "node:fs/promises";
import { promisify } from "node:util";

const execFileAsync = promisify(execFile);

function isClojureFile(path: string): boolean {
  return /\.(clj|cljs|cljc)$/.test(path);
}

async function readOrNull(path: string): Promise<string | null> {
  try {
    return await readFile(path, "utf-8");
  } catch {
    return null;
  }
}

async function runParenRepair(filePath: string): Promise<string | null> {
  const before = await readOrNull(filePath);
  try {
    await execFileAsync("clj-paren-repair", [filePath]);
  } catch (err: any) {
    const detail =
      err?.stderr?.toString()?.trim() || err?.message || "unknown error";
    return `[h] paren repair/cljfmt failed for ${filePath}: ${detail}`;
  }

  const after = await readOrNull(filePath);
  if (before === null || after === null || before === after) {
    return null;
  }
  return (
    `[h] cljfmt reformatted ${filePath} after your write, so its contents ` +
    `no longer match exactly what you submitted (indentation may differ). ` +
    `Re-read the file before your next edit to it — do not reuse oldText ` +
    `from memory.`
  );
}

export default function (pi: ExtensionAPI) {
  pi.on("tool_result", async (event, ctx) => {
    if (event.toolName !== "edit" && event.toolName !== "write") {
      return undefined;
    }
    // A failed edit wrote nothing; formatting it would be noise at best.
    if (event.isError) {
      return undefined;
    }

    const input = event.input as Record<string, unknown> | undefined;
    const path = typeof input?.path === "string" ? input.path : undefined;
    if (!path || !isClojureFile(path)) {
      return undefined;
    }

    const resolvedPath = path.startsWith("/") ? path : `${ctx.cwd}/${path}`;
    const note = await runParenRepair(resolvedPath);
    if (!note) {
      return undefined;
    }
    return { content: [...event.content, { type: "text", text: note }] };
  });
}
