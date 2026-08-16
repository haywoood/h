# AGENTS.md — instructions for coding agents working in this repo

`h` is a babashka helper dispatcher. All logic lives in `src/`, loadable with
zero side effects. Read these rules before writing any code.

## 1. The helper contract (one file per helper)

A helper is a single file `src/h/helpers/<name>.clj` (dashes in the helper
name become underscores in the filename; subdirectories become `/` in the
helper name — `src/h/helpers/net/dns.clj` is invoked as `h net/dns`):

```clojure
(ns h.helpers.<dotted-name>
  "one-line docstring — this is what `h ls` and the LLM router see")

;; optional: declare the CLI as a LITERAL map (babashka.cli spec). When
;; present, argv is parsed, `h <name> --help` is derived from it, and
;; `main` receives the parsed opts map:
(def cli
  {:spec {:opt {:desc "what the option does"}}
   :args->opts [:first-positional]
   :restrict [:opt :first-positional]})

(defn main [args]   ; opts map when cli is declared,
                    ; raw vector of CLI strings when not
  …
  0)                ; int exit code; 0 = success, 2 = usage error
```

New helpers: `h new NAME "what it does"` writes a deterministic stub (with a
commented-out `cli` skeleton); `h forge NAME "what it does"` hands the job to
pi, which writes the helper and verifies it against the live nREPL (§3).

Rules:
- The ns docstring is mandatory and must be one line (`h doctor` checks it).
- `cli`, when present, MUST be a literal map — a non-literal `(def cli …)`
  is ignored and `main` gets the raw vector. `:restrict` must list the
  `:args->opts` keys too, or positionals are rejected as unknown options.
  An option without `:coerce` takes an optional value: bare `--opt` →
  `true`, `--opt 5` → `5`; never add `:coerce :long` to such options
  (the bare form then throws "Missing value").
- With a `cli` map, `main` receives the parsed opts map; positionals beyond
  `:args->opts` arrive under `:args` (a vector).
- `main` returns an int exit code. Return codes — never call `System/exit`
  (helpers run in-process inside the dispatcher).
- Helpers return `2` for usage errors; the on-fail doctor skips exit 2.
- No side effects at load time (no I/O, no network, no config reads at the
  top level). Everything must be evaluable in `bb repl`.
- May require `h.io`, `h.llm`, `h.config`, `h.ui`, and anything built into
  babashka. Never `h.dispatch`, `h.registry`, or `h.scaffold`.
- Print usage to stderr and return 2 on bad arguments.

## 2. The API surface

- `h.io/run` — subprocesses: `(hio/run ["git" "status"] [] :capture true)`
  → `{:out … :err … :exit …}`; without `:capture` the child inherits the
  terminal and the exit code is returned. `:in (java.io.File. "/dev/null")`
  gives the child dead stdin (use it when our stdin was consumed as data —
  bb breaks a child's inherited fd 0 after the parent reads the pipe).
- `h.io/read-truncated` — `(hio/read-truncated "notes.md" 8000)` for LLM
  context windows.
- `h.llm/ask-direct` — the local model:
  `(llm/ask-direct "summarize" :files {"a.md" content} :stream true)`;
  returns the reply string or nil when the endpoint is down — always handle
  nil.
- `h.llm/ask-pi` — the pi agent, only on explicit user opt-in (a `--agent`
  flag), never as a silent fallback.
- `h.ui` — output: `(ui/ok "done")`, `(ui/fail "broke")`, `(ui/warn "…")`
  (stderr, yellow), `(ui/note "…")` (stderr, dim), `(ui/table rows)`,
  `(ui/with-spinner "label" …)`. Use these instead of bare println for
  status so helpers look consistent.

## 3. Verification loop (mandatory)

A live bb nREPL is available (or start one:
`bb nrepl-server 1667 & echo 1667 > .nrepl-port`). Discover it with
`clj-nrepl-eval --discover-ports` or read `.nrepl-port`.

Evaluate every namespace you write:

```
clj-nrepl-eval -p <port> "(require '[h.helpers.<ns> :as f] :reload) (f/main [\"representative\" \"args\"])"
```

The session is stateful; always `:reload` requires. Iterate on real errors
until `main` returns the expected code. Then run `./h <name> …` from the
repo root. Never ship unverified code.

## 4. Delimiter escape hatch

On unbalanced delimiters, run `clj-paren-repair <file>` — never hand-fix
parentheses. (Edits made through pi's edit/write tools get this
automatically via `.pi/extensions/clj-hooks.ts`; bash-side edits do not.)

## 5. Style

Terse. Small functions. Threading macros where they read well. No new
dependencies — everything `h` needs is built into babashka, and `bb.edn`
ships no `:deps` on purpose. All outbound HTTP goes through `h.llm`, which
pins `:version :http1.1` (hard rule; plain-HTTP servers on the LAN break on
the default h2c upgrade).
