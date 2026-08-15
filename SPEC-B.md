# SPEC-B — `h`: personal helper dispatcher, revised

This is the B revision of `SPEC.md` (the A spec). Same product, simpler
mechanics. Where the two disagree, B is what is implemented. Read A's §2 for
the verified environment facts — they all still hold; the deltas below were
additionally verified on this machine (2026-08-15).

## 1. What stays from A (unchanged in substance)

- The product: one global `h` command → personal Clojure helpers in one
  repo, with a LAN LLM + pi as UX glue (routing, `h ask`, `h help`,
  `h new --agent`, on-fail diagnosis).
- REPL-first: all logic in `src/`, zero load-time side effects, evaluable
  in `bb repl` / any nREPL client.
- Zero external deps: `bb.edn` is `{:paths ["src"] :min-bb-version
  "1.13.219"}` — everything used is built into the native bb binary.
- The HTTP/1.1 pin on every outbound request (h2c-upgrade bug,
  wire-verified in A's review) — hard rule, lives only in `h.llm`.
- Config-driven identity (`:identity {:name … :version …}`), `$H_HOME`
  override, deep-merge over defaults, `h doctor` as the replication check.
- The behavior rules (A §11): deterministic paths never hit the network;
  the LLM only runs for routing misses / explicit asks / scaffolding /
  on-fail diagnosis; every LLM-mediated action prints one stderr line; LLM
  failure degrades gracefully; pi never runs without explicit opt-in.
- AGENTS.md + `.pi/extensions/clj-hooks.ts` (slimmed petra port) + the
  `clj-nrepl-eval` verify loop for `h new --agent`.
- `install.sh [name]` symlink; root `h` script + script-adjacent `bb.edn`
  (verified through the symlink).

## 2. What changes, and why

### 2.1 One file per helper (drops A §7's two-file rule)

A required `helpers/<name>.bb` (shim, line-1 `;;` doc) + fixed
`src/h/helpers/<name>.clj` (impl, mirrored docstring). Verified problem: bb's
script-adjacent `bb.edn` lookup is same-directory only, so A's
`bb -f helpers/foo.bb` dispatch fails from any cwd outside the repo — the
shim mechanism never actually worked globally. And the mirrored doc is a
sync bug waiting to happen.

B: a helper is exactly `src/h/helpers/<name>.clj`:

```clojure
(ns h.helpers.<dotted>
  "one-line docstring")       ; the single source of truth for h ls + router
(defn main [args] … 0)        ; int exit code; never System/exit
```

- Registry scans `src/h/helpers/**.clj` and reads docstrings by **parsing**
  (edamame, built-in) — helpers are never loaded to be listed.
- Name mapping: file underscores → command dashes; subdirs → `/`
  (`net/dns.clj` → `h net/dns`). Dispatch nsifies: `h.helpers.net.dns`.
- The `helpers/` top-level directory no longer exists.

### 2.2 Helpers run in-process (drops A's per-helper child bb)

`(requiring-resolve 'h.helpers.<ns>/main)` → call. One bb start per `h`
invocation, not two; Ctrl-C and terminal signals reach the helper directly
(long-running helpers in tmux panes behave); production execution and REPL
execution are the same operation. Concurrent use is unaffected — each `h`
invocation is still its own OS process.

Consequences handled:
- Helpers return exit codes; `System/exit` is banned (AGENTS.md).
- A crash is caught: one `ui/warn` line, exit 1, stack trace only under
  `H_DEBUG=1`.
- The on-fail doctor's output capture is a **tee writer** (PipedOutputStream
  → stateful-UTF-8 pump thread → real stdout + last-4KB ring) bound around
  the helper call — bb's `proxy` can't subclass `java.io.Writer`
  (verified), so the pipe pump is the mechanism. Subprocesses a helper
  spawns with `h.io/run`'s default `:inherit` bypass the tee (deliberate:
  pi and TUIs need the real terminal); their output is not in the doctor
  tail.

### 2.3 `h.ui` — rich reporting as a first-class API (new)

Requirement added in review: long tasks, parallel panes, output that is
pretty and intuitive. `h.ui` (no deps, pure output):

- `tty?`/`color?` gating — honors `NO_COLOR`, degrades to plain text when
  piped (so scripts and logs stay clean).
- palette (`bold` `dim` `red` `green` `yellow` `cyan`), glyph printers
  `ok`/`fail` (stdout) and `warn`/`note` (stderr; `note` is the quiet
  transparency channel A mandated).
- `table` — ANSI-aware column alignment (used by `ls`, usage, scribe).
- `spinner-start`/`with-spinner` — stderr spinner with elapsed seconds
  after 3s (LLM cold starts are minutes; the user sees time passing).
  Off-terminal: one `label…` line.
- `duration` — human `340ms`/`2.4s`/`3m12s`; dispatch reports any helper
  run > 10s on stderr.
- `h ask` **streams tokens** (SSE) instead of spinner-then-dump; the
  spinner runs only until the first token.

Helpers are told (AGENTS.md) to use `h.ui` for status output so everything
looks like one tool.

### 2.4 Spec bugs fixed from A

- `:llm :url` now includes `/v1` (`http://fig:8080/v1`); A appended
  `"/chat/completions"` to a bare host — every call would have 404'd.
- The router receives the **full** typed command line; A passed only
  `rest-args`, dropping the word that carries the intent.
- Router replies get code-fence stripping and `<think>`-block stripping
  before EDN parsing (qwen-family models emit both).
- `ask` needs no special-casing in dispatch (A §5.9.2) — it is an ordinary
  helper now, found by the ordinary exact match.
- `:llm :timeout-ms` (default 120000) is config, not hardcoded 60s — cold
  loads of 27B models exceed 60s routinely.

## 3. Layering (one-way, no cycles)

```
h.dispatch → {h.registry, h.scaffold, h.llm, h.config, h.io, h.ui}
h.scaffold → {h.llm, h.config, h.ui}
h.llm      → {h.io, h.config, h.ui}
h.registry → h.io
helpers/*  → {h.io, h.llm, h.config, h.ui}   (never dispatch/registry/scaffold)
h.ui       → (nothing)
```

Only `h.io` spawns processes; only `h.llm` touches the network; only
`h.config` knows `$H_HOME`/`config.edn`/identity; only `h.dispatch` knows
argv. `h.dispatch/main` is REPL-safe at 1-arity (returns the exit code);
the 0-arity script entry exits the process.

## 4. Dispatch ladder (exact order)

1. no args / `-h` / `--help` → usage (identity header, builtin table,
   helper table)
2. builtins: `ls`, `help [query]`, `new NAME [desc…] [--agent]`, `doctor`,
   `--version`
3. exact helper name → run in-process
4. unique prefix or single levenshtein ≤ 2 → stderr
   `h: (did you mean X?)` → run
5. several candidates → list them, exit 1
6. no match + `:router :mode :llm` → `llm/route` on the full typed line;
   confidence ≥ `:min-confidence` and helper exists → stderr
   `h: → X (reason)` → run; otherwise reason + `h ls` hint, exit 1;
   LLM down → hint, exit 1. Never silent. `:suggest`/`:off` skip the LLM.

On non-zero helper exit with `:on-fail :suggest`: the teed last-4KB goes to
`llm/diagnose` → `h: doctor: <one line>` on stderr (nothing when the LLM is
down).

`doctor` checks, one `✓`/`✗` line each: bb ≥ `:min-bb-version`; config
validates (documented keys, legal enums); catalog non-empty + every helper
docstringed + every `main` resolvable; pi executable on PATH (skip note if
unset); endpoint reachable via `llm/models`; configured model ∈
`/v1/models` (drift tripwire — lists available ids on mismatch).

## 5. Shipped helpers

- `scribe` — as A §8.1: append `(<UTC yyyy-MM-dd HH:mm:ss>) <text>` (args
  or stdin), `--show [N]` tail, `--list` newest-first directory listing
  (pretty mtime table), usage → exit 2.
- `ask` — as A §8.2, plus: streams tokens; question may arrive on stdin;
  skips non-file context args with a warning.

## 6. Verification (all pass = done; LLM lines may cold-start)

```sh
./h --version                                  # h 0.1.0
./h ls                                         # scribe + ask, aligned, docs
./h scribe /tmp/h-test/j.txt "hello" && cat /tmp/h-test/j.txt
echo via-stdin | ./h scribe /tmp/h-test/j.txt
./h scribe /tmp/h-test/j.txt --show
./h scr /tmp/h-test/j.txt "x"                  # prefix → "(did you mean scribe?)" → runs
./h doctor                                     # six green checks
./h ask "in one line: what does this project do?"     # streamed
./h compress-files /tmp/x                      # router: suggest or decline, no crash
./h help "i want to log things"                # names scribe, shows command
bb -e "(require '[h.config :as c] '[h.registry :as r]) (prn (count (:helpers (r/catalog (c/home-path)))))"  # 2
bb nrepl-server localhost:1671 & echo 1671 > .nrepl-port
clj-nrepl-eval -p 1671 "(require '[h.helpers.scribe :as s] :reload) (s/main [\"/tmp/h-test/n.txt\" \"hi\"])"  # => 0
```

Endpoint down during verification: the LLM lines must show the
graceful-degradation messages — that is a PASS.

## 7. Ecosystem shelf (surveyed 2026-08-15 — reference for later)

State of babashka land, mid-2026. Items marked ⚑ contradict or revise
assumptions this spec inherited.

### Built into our bb already (no dep, just use it)

- **`babashka.terminal`** (bb ≥ 1.12.215) — per-stream tty detection:
  `(tty? :stdout)` / `:stderr` / `:stdin`. ⚑ `h.ui` uses the
  `System/console` trick; this is strictly better (spinner can stay live on
  a tty stderr while stdout is piped).
- **JLine3 integration** (bb ≥ 1.12.215) — the TUI substrate; also gave
  the bb REPL multi-line editing, completion, ghost text, history.
  https://github.com/babashka/babashka/blob/master/CHANGELOG.md
- **bb.edn tasks as a CLI** (bb 1.13.219, 2026-07-27) — `:exec-fn`/`:cmd`
  task keys: automatic `--help` from docstrings + option specs, nested
  subcommands, enum-validated args, shell completions (bash/zsh/fish/
  PowerShell/Nushell). ⚑ A's claim that `:tasks` "was not honored in
  1.13.219" is false — verified working on this machine 2026-08-15.
  https://blog.michielborkent.nl/babashka-tasks-cli.html
- **babashka.cli 0.12.85** — the machinery behind the above, usable
  directly: spec-driven parsing → derived help + completions. Also ships as
  `@babashka/cli` on npm (squint/Node). 
  https://blog.michielborkent.nl/babashka-cli-help-and-completions.html

### External libraries worth knowing

- **charm.clj** — Bubble Tea-style TUI (Elm init/update/view), bb-compatible
  since 1.12.215; spinner, table, progress, text-input, list, paginator,
  viewport components. Beta, active. The sanctioned path if a helper wants a
  real interactive TUI (one `:deps` line).
  https://github.com/TimoKramer/charm.clj
- **bblgum** — tiny data-driven wrapper around charmbracelet/gum: instant
  pretty pickers/inputs/confirm/spin. Costs a non-JVM **binary** dependency
  (`gum`) — the expensive kind of portability. 
  https://github.com/lispyclouds/bblgum
- **fulcro-tui** — JLine-based TUI wrapper (CLJ + bb).
  https://github.com/fulcrologic/fulcro-tui
- **progrock** — simple terminal progress bars.
- **aero** — environment-aware config loading (if config.edn ever needs
  profiles/tags).

### Tools & prior art

- **neil** — borkdude's deps.edn CLI; the design exemplar for a polished bb
  command-line tool. https://github.com/babashka/neil
- **bbin + Scripts wiki** — the distribution channel `h` is shaped for;
  catalog includes portal-cli, `watch` (run-on-change), http-server,
  quickblog. https://github.com/babashka/bbin/wiki/Scripts-and-Projects
- **quickblog** — static blog engine, bb-first.
- **babashka toolbox** — curated index. https://babashka.org/toolbox/

### Currents to watch

- **Cream** — experimental GraalVM-Crema native binary running *full* JVM
  Clojure (gen-class, runtime bytecode) with fast startup; a possible bb
  sibling for heavier tools.
- **Multi-runtime spread** — squint maturing fast (async/await, defrecord,
  browser nREPL); `@babashka/fs` + `@babashka/cli` on npm.
- **Babashka Conf 2026** (May 8, Amsterdam; Nolen keynote) — recordings on
  YouTube.
- **clj-kondo** — steady stream of new linters; macros-from-source hooks.
- ⚑ **No LLM/AI integration exists anywhere in the ecosystem** (checked the
  OSS updates through June 2026) — `h`'s routing/diagnosis/agent-scaffold
  layer is novel, not a reinvention. clojure-mcp-light (bhauman) is the
  only adjacent tool, and `h` already uses it.

Consequence drawn from this shelf: the zero-deps rule (§1) is demoted from
invariant to default — see SPEC-CORE.md for the revised dependency policy
and the v0.2 direction.
