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

(defn main [args]   ; args = vector of CLI strings
  …
  0)                ; int exit code; 0 = success, 2 = usage error
```

Rules:
- The ns docstring is mandatory and must be one line (`h doctor` checks it).
- `main` returns an int exit code. Return codes — never call `System/exit`
  (helpers run in-process inside the dispatcher).
- No side effects at load time (no I/O, no network, no config reads at the
  top level). Everything must be evaluable in `bb repl`.
- May require `h.io`, `h.llm`, `h.config`, `h.ui`, and anything built into
  babashka. Never `h.dispatch`, `h.registry`, or `h.scaffold`.
- Print usage to stderr and return 2 on bad arguments.

## 2. The API surface

- `h.io/run` — subprocesses: `(hio/run ["git" "status"] [] :capture true)`
  → `{:out … :err … :exit …}`; without `:capture` the child inherits the
  terminal and the exit code is returned.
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
