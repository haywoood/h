# SPEC-CORE — what `h` is

The implementation-agnostic spec. SPEC.md (A) and SPEC-B.md (B) are
*attempts*; this file is the product. If a future implementation contradicts
A or B but satisfies this file, it is correct. Written 2026-08-15, after the
B implementation shipped and the babashka ecosystem survey (SPEC-B §7)
landed.

## 1. Invariants

These are the requirements. Everything else is negotiable.

1. **One command, many helpers.** A single global command dispatches to
   personal helpers. A helper is one plain-text Clojure file in one
   versioned repo. Adding a helper requires no registration step anywhere.

2. **Deterministic first, intelligent at the edges.** Input that matches a
   helper or builtin dispatches instantly with zero network I/O.
   Intelligence (intent routing, natural-language help, failure diagnosis,
   scaffolding) engages only on a miss or an explicit ask. Every
   intelligent action announces itself in one stderr line. Every path that
   touches the LLM degrades gracefully when it is down — clear message,
   sensible fallback, honest exit code, never a stack trace.

3. **REPL = production.** The code path a keystroke triggers is the code
   path a REPL evals — same functions, same process model, no load-time
   side effects anywhere. An agent or human iterating in the REPL is
   exercising the real thing.

4. **Reporting is part of the product.** On a terminal: color, alignment,
   spinners with elapsed time, streamed LLM tokens, timing lines for long
   runs. Piped or `NO_COLOR`: clean plain text. Detection is per-stream
   (a piped stdout must not silence a tty stderr).

5. **A helper's interface is declared, not narrated.** Usage, `--help`,
   argument validation, and shell completions derive from data the helper
   declares (docstring + option spec) — never hand-written per helper. The
   same declaration feeds the human, the shell, and the router.

6. **Duplicable.** A deployment is: clone, install, edit one config file
   (which includes the command's own name and version). A doctor command
   proves a machine end-to-end, including drift the environment causes
   (model lineups change; the endpoint is the source of truth).

7. **Agent-operable.** A coding agent can add a helper and mechanically
   verify it against a live REPL before handing it back. The repo carries
   the agent's instructions and guardrails (paren repair, reformat notes).

8. **pi is opt-in, always.** The coding agent runs only on an explicit
   flag or in user-authored helper code — never as a silent fallback.

9. **Wire discipline.** All outbound HTTP pins HTTP/1.1 (the h2c-upgrade
   failure against plain-HTTP LAN servers is wire-verified). One namespace
   owns the network; one owns processes; one owns config and identity.

## 2. Explicit non-requirements

Assumptions inherited from the A spec, now discarded. Do not re-derive
designs from them.

- **Zero external deps.** Demoted to a default. Real policy: built-ins
  first; a JVM/Maven dep is allowed with a documented need (one fetch,
  cached forever — `bb prepare` can warm it at install); a **non-JVM
  binary** dependency is the expensive kind and requires its own doctor
  check. The invariant is "clone → install → doctor green," not purity.
- **Process isolation per helper.** Helpers are trusted personal code.
- **Shim files / two-file helpers.** The registry derives everything from
  the implementation file itself.
- **Dual-runtime (classic bb / clojure CLI) loadability.** bb-native only.
- **"The task runner is broken."** False (verified 1.13.219). The bespoke
  dispatcher is justified by the dynamic catalog, fuzzy + LLM routing, and
  identity story — not by any deficiency in `:tasks`.

## 3. The fresh angle (v0.2 direction)

What falls out of joining §1 with the 2026 ecosystem (SPEC-B §7). This is
an **evolution of B**, not a third implementation: B's dispatch ladder,
in-process execution, llm layer, and doctor already satisfy §1.1–1.4 and
1.6–1.9. The gap is invariant **1.5**, which B inherited from A in
pre-babashka.cli shape (`main [args]` + hand-rolled flags).

### 3.1 Helper contract v2 (the one contract-level change)

A helper ns declares an optional babashka.cli option spec:

```clojure
(ns h.helpers.scribe
  "append timestamped entries to a journal or log file")

(def cli
  {:spec {:show {:desc "tail the last N lines" :coerce :long}
          :list {:desc "list a directory, newest first"}}
   :args->opts [:file]})

(defn main [{:keys [file show list args] :as opts}] … 0)
```

- `cli` present → the dispatcher parses argv with `babashka.cli`, `main`
  receives the parsed map; bad args produce uniform usage errors; `h
  scribe --help` is derived; the spec (not just the docstring) is handed
  to the LLM router, which materially improves routing ("scribe has
  --show and --list" is intent signal).
- `cli` absent → `main` receives the raw vector, exactly as v0.1
  (backward compatible; scrappy helpers stay scrappy).

### 3.2 Shell completions

`h completions zsh|bash|fish` emits a completion script: helper names +
builtins from the catalog, per-helper options from `cli` specs. This is
`h` meeting the bar bb tasks just set — and it is nearly free once 3.1
exists.

### 3.3 Terminal detection via `babashka.terminal`

Replace the `System/console` heuristic with per-stream `tty?` (built-in
since 1.12.215): spinner and notes live on a tty stderr even when stdout
is piped into a file or another program.

### 3.4 Sanctioned TUI path

First helper that needs interactivity (pickers, live views) gets
**charm.clj** via one `:deps` entry — not bblgum (binary dep). Until then,
`h.ui` stays the floor: it is deliberately small, and §2's dep policy is
what prevents it from becoming a homegrown TUI framework.

### 3.5 Rejected angle, recorded

"Rebuild `h` on bb.edn `:tasks` + `:exec-fn`" was evaluated and rejected:
tasks are static EDN in one file (no one-file-per-helper, no dynamic
catalog), there is no hook for fuzzy/LLM routing or the on-fail doctor,
and the config-driven identity/rename story disappears. Adopt the
*conventions* (declared specs, derived help, completions); keep the
runtime bespoke.

## 4. Order of work

1. 3.3 (small, pure win) → 2. 3.1 (contract v2, migrate scribe + ask as
the reference examples, update AGENTS.md) → 3. 3.2 (completions) →
4. 3.4 (when a helper actually wants it).
