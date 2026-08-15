# SPEC-CORE — what `h` is

The spec. This file is the product; the codebase in `src/` is the current
(v0.1 "B") implementation, which §3 evolves. Earlier spec attempts (A, B)
and their rationale live in git history — if an implementation contradicts
them but satisfies this file, it is correct. The ecosystem survey backing
§3's choices is in ECOSYSTEM.md. Revised 2026-08-15 after the ambition
reset: TUI first-class, agent machinery demoted to helper-land, the
always-on local LLM promoted to a foundation asset.

## 1. Invariants

These are the requirements. Everything else is negotiable.

1. **One command, many helpers.** A single global command dispatches to
   personal helpers. A helper is one plain-text Clojure file in one
   versioned repo. Adding a helper requires no registration step anywhere.

2. **Deterministic paths never wait on a model.** Input that matches a
   helper or builtin dispatches instantly with zero network I/O. The LLM
   engages on misses, natural language, explicit asks, and failures — and
   every LLM-mediated action announces itself in one stderr line (or its
   TUI equivalent) and degrades gracefully when the endpoint is down:
   clear message, sensible fallback, honest exit code, never a stack trace.

3. **The local LLM is a standing asset, not a bolt-on.** It is always on
   the LAN, private, and free per token — so the foundation uses it
   wherever it removes friction: intent routing, natural-language →
   command translation, failure diagnosis, catalog-aware help. The
   foundation is **model-aware**: the endpoint serves many models with
   capability metadata, latency-critical paths use a small warm model,
   heavy paths use a large one, and the endpoint (`/v1/models`) is always
   the source of truth over config.

4. **REPL = production.** The code path a keystroke triggers is the code
   path a REPL evals — same functions, same process model, no load-time
   side effects anywhere.

5. **The terminal is the home, and it is worth building for.** Bare `h` on
   a tty opens a full TUI command center (§3.4); helpers can use rich
   components. On a pipe or `NO_COLOR`, everything is clean plain text and
   scriptable — detection is per-stream. Long tasks always show progress
   and elapsed time; LLM output streams.

6. **A helper's interface is declared, not narrated.** Usage, `--help`,
   argument validation, and shell completions derive from data the helper
   declares (docstring + option spec). The same declaration feeds the
   human, the shell, the TUI palette, and the router.

7. **Duplicable.** A deployment is: clone, install, edit one config file
   (which includes the command's own name and version). A doctor command
   proves a machine end-to-end, including environment drift.

8. **Agent-operable repo, agent-free foundation.** The repo carries what a
   coding agent needs to add and mechanically verify helpers (AGENTS.md,
   nREPL loop, paren-repair extension). But agent tooling (pi) is a
   *library capability* helpers may opt into — nothing in dispatch,
   scaffolding, or doctor requires it, and it never runs without an
   explicit flag.

9. **Wire discipline.** All outbound HTTP pins HTTP/1.1 (h2c-upgrade
   failure against plain-HTTP LAN servers, wire-verified). One namespace
   owns the network; one owns processes; one owns config and identity.

## 2. Explicit non-requirements

Assumptions inherited from earlier specs, now discarded. Do not re-derive
designs from them.

- **Zero external deps.** Demoted to a default. Policy: built-ins first; a
  JVM/Maven dep is allowed with a documented need (one fetch, cached
  forever — `bb prepare` warms it at install); a **non-JVM binary**
  dependency is the expensive kind and requires its own doctor check.
- **Agent machinery as foundation infra.** `h new --agent` in core
  scaffold was A-residue. The pi-driven write-and-verify workflow belongs
  in a helper (§3.7); the foundation keeps only the direct-LLM backend.
- **Process isolation per helper.** Helpers are trusted personal code.
- **Shim files / two-file helpers.**
- **Dual-runtime (classic bb / clojure CLI) loadability.** bb-native only.
- **"The task runner is broken."** False (verified on 1.13.219). The
  bespoke dispatcher is justified by the dynamic catalog, fuzzy + LLM
  routing, the TUI, and the identity story — not by any deficiency in
  `:tasks`.

## 3. The ambition (v0.2+)

An evolution of B — its dispatch ladder, in-process execution, and doctor
already satisfy §1.1–1.2, 1.4, 1.7, 1.9. What follows closes the gaps.

### 3.1 Helper contract v2

A helper ns declares an optional babashka.cli option spec:

```clojure
(ns h.helpers.scribe
  "append timestamped entries to a journal or log file")

(def cli
  {:spec {:show {:desc "tail the last N lines" :coerce :long}
          :list {:desc "list a directory, newest first"}}
   :args->opts [:file]})

(defn main [{:keys [file show list args]}] … 0)
```

`cli` present → dispatcher parses argv, `main` gets the map, `h scribe
--help` is derived, bad args get uniform usage errors, and the spec is
handed to the router (options are intent signal — materially better
routing). `cli` absent → `main` gets the raw vector, as v0.1.

### 3.2 Model tiering (the asset, actually used)

Config names roles, not just one model:

```edn
:llm {:url "http://fig:8080/v1"
      :models {:fast "qwen3.6-27b-fp8"     ; warm; routing, NL translation
               :main "qwen3.8-27b-fp8"}    ; ask, diagnose, drafting
      …}
```

- Routing and NL translation go to `:fast` — the 2-minute cold-load route
  observed in verification becomes structurally impossible to hit on the
  hot path.
- `/v1/models` metadata (context window, `supportsTools`, `reasoning`,
  load state) is read, not ignored: doctor validates both pins; the TUI
  shows which models are warm; a helper can request a capability
  (`:needs :tools`) instead of a name.
- **Prerequisite (infra, not code):** the fig lineup is currently all
  27B+ — the `:fast` tier only pays off once llama-swap keeps a genuinely
  small model (4–8B) resident. Until then `:fast` may equal `:main`; the
  implementation must not assume they differ, and doctor should note when
  the `:fast` pin is not a warm model.

### 3.3 The command center (TUI)

Bare `h` on a tty opens a charm.clj (Elm-architecture; first sanctioned
`:deps` entry) full-screen app:

- **Palette** — fuzzy-searchable helper list (docstrings + derived option
  summaries), Enter runs, `?` shows derived help.
- **One prompt line, two languages** — type a command and it dispatches;
  type natural language and the `:fast` model translates it to a concrete
  command shown for confirmation before running. Nothing NL-triggered ever
  executes unconfirmed.
- **Chat** — `h ask` inline: streaming tokens, file-context attach,
  scrollback viewport.
- **Status strip** — endpoint reachability, warm/cold per model, doctor
  summary; model picker to re-pin `:main`/`:fast` interactively (drift
  becomes a browsable feature, not a warning).
- **Run history** — recent invocations with exit codes and durations
  (feeds the on-fail doctor's context too).

Piped `h` never opens the TUI; `h -h` prints classic usage. Helpers get
the component layer (pickers, tables, progress) through the same dep.

### 3.4 Shell completions

`h completions zsh|bash|fish` emits a completion script: helper names +
builtins from the catalog, per-helper options from `cli` specs. Nearly
free once 3.1 exists; the bar bb tasks set in 1.13.

### 3.5 Per-stream terminal detection

`babashka.terminal/tty?` (built-in ≥ 1.12.215) replaces the
`System/console` heuristic: spinner and notes live on a tty stderr even
when stdout is piped.

### 3.6 Miss → draft (LLM-direct, not agent)

When routing declines and the intent is clear, offer a drafted helper stub
(name, docstring, cli spec, TODO main) generated by `:main` — written only
on confirmation. This is scaffolding-by-LLM at the foundation *without*
pi: fast, no tools, no side effects beyond one new file.

### 3.7 `forge` — the agent workflow as a helper

The pi write-and-verify loop (draft → nREPL eval → iterate → run) moves
from core scaffold into a shipped helper: `h forge NAME "desc"`. It uses
`h.llm/ask-pi` (which stays as library API) and AGENTS.md. Core `h new`
keeps only the deterministic stub + the 3.6 draft path. Doctor's pi check
runs only if some installed helper declares it needs pi.

### 3.8 Rejected angle, recorded

"Rebuild `h` on bb.edn `:tasks` + `:exec-fn`" — evaluated and rejected:
static EDN catalog, no hook for fuzzy/LLM routing, no TUI, no identity
story. Adopt the conventions (declared specs, derived help, completions);
keep the runtime bespoke.

## 4. Order of work

1. **3.5** per-stream tty (small, pure win)
2. **3.1** contract v2 — migrate scribe + ask as reference examples;
   update AGENTS.md
3. **3.2** model tiering — config split, router/translation on `:fast`
4. **3.7** demotion — `forge` helper, core scaffold slimmed
5. **3.3** TUI MVP — palette + prompt line + status strip first; chat and
   history next
6. **3.4** completions
7. **3.6** miss → draft
