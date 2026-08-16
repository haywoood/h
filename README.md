# h — personal helper dispatcher

`h` is one global command that dispatches to personal helper scripts written
in Clojure and run by [babashka](https://babashka.org). Every helper is a
single plain-text file in this repo. A local LLM (LAN endpoint) and the `pi`
coding agent are wired in as UX glue: fuzzy + natural-language routing,
`h ask`, failure diagnosis, and `h forge` (pi writes and verifies new helpers).

Quickstart:

```sh
./install.sh      # symlinks ./h into ~/.local/bin
h ls
h doctor          # green = this machine is fully set up
```

## Commands

| command | what it does |
|---|---|
| `h` (bare) | on a tty: opens the TUI command center (palette + NL prompt); piped: usage |
| `h <helper> [args…]` | run a helper (exact, prefix, or close-typo match) |
| `h <anything else>` | LLM router picks the helper for your intent (transparent: `h: → scribe (…)` on stderr) |
| `h ls` | list helpers with their docs |
| `h help "query"` | LLM explains which helper fits and shows the command |
| `h ask Q [FILE…] [--agent]` | ask the local model (streams tokens); files are inlined as context; `--agent` hands it to pi with tools |
| `h new NAME ["desc"]` | scaffold a helper stub (deterministic, no LLM) |
| `h forge NAME ["desc"]` | have pi write the helper and verify it against a live nREPL |
| `h doctor` | environment self-check (bb version, config, catalog, pi, endpoint, model drift) |
| `h completions zsh|bash` | print a sourceable completion script (uses `h __complete`) |
| `h --version` | deployment name + version from config |

## TUI command center

Bare `h` on a terminal opens a full-screen palette over your helpers:

- **typing** filters by name/doc (case-insensitive substring);
- **Enter** runs the selected helper — the TUI exits first, so the helper
  streams normally; `q` (empty input) or `esc` quits;
- **free text** that matches nothing is translated to a command by the `:fast`
  model and shown on a confirm bar (`run: h … — enter to run, esc to cancel`)
  — nothing executes without the Enter;
- **Tab** cycles views: palette → history → chat → palette;
- **history** pane shows the last 50 runs (`✓/✗ argv duration ago`); Enter
  pre-fills the palette input;
- **chat** pane sends prompts to `:main` via `h.llm/ask-direct` and renders
  Q/A in a scrollback (Esc returns to palette);
- the **status strip** shows the endpoint and both model pins' warmth
  (`● up · fast:<id>(warm|cold) · main:<id>(warm|cold)`).

On a pipe (or when the dep isn't prepared) bare `h` prints the classic usage.
The TUI is the only part that needs a dependency — `bb prepare` fetches
[charm.clj](https://github.com/TimoKramer/charm.clj); install.sh runs it.

## Adding a helper (one file)

A helper is one file: `src/h/helpers/<name>.clj`. Dashes in the name become
underscores in the filename; subdirectories become `/` in the command
(`src/h/helpers/net/dns.clj` → `h net/dns`). The interface is declared,
not narrated: an optional `cli` map (babashka.cli, must be a literal) feeds
argv parsing, the derived `--help`, and the LLM router. From the shipped
`scribe` helper:

```clojure
(ns h.helpers.scribe
  "append timestamped entries to a journal or log file")

(def cli
  {:spec {:show {:desc "tail the last N lines (default 20)"}
          :list {:desc "list a directory, newest first" :coerce :boolean}}
   :args->opts [:file]
   :restrict [:show :list :file]})

(defn main [{:keys [file show list args]}] …)  ; :args = extra positionals
```

Without a `cli` map, `main` just receives the raw vector of CLI strings.
That's it — no registration, no shim. `h scribe` finds it immediately, and
`h scribe --help` prints the derived usage. Or generate one:
`h new greet "print a friendly greeting"` writes a stub (with a commented-out
`cli` skeleton); `h forge greet "print a friendly greeting"` has pi write
the implementation and verify it by REPL eval before handing it back.

Helpers run **in-process** inside the dispatcher: return exit codes, never
call `System/exit`, and keep namespaces free of load-time side effects.
Available APIs: `h.io` (subprocesses, file utils), `h.llm` (`ask-direct`,
`ask-pi`), `h.ui` (colors, tables, spinners — use it so output stays
consistent), `h.config`, plus everything built into babashka.

## REPL workflow (REPL-first, bb-native)

```sh
bb repl        # at the repo root; bb.edn puts src/ on the classpath
```

```clojure
(require '[h.registry :as r] '[h.config :as c])
(r/catalog (c/home-path))
(require '[h.llm :as l])
(l/ask-direct "say hi")
(require '[h.dispatch :as d])
(d/main ["ls"])                ; the full CLI, REPL-safe (returns the exit code)
```

Edit `src/h/helpers/foo.clj`, eval, run `h foo` in a terminal — same code
path, no restart anywhere. For Emacs/CIDER (or any nREPL client):
`bb nrepl-server`.

## Agent workflow

- Start a REPL agents can reach: `bb nrepl-server 1667 & echo 1667 > .nrepl-port`
- `AGENTS.md` teaches pi the helper contract, the API surface, and the
  mandatory verify-by-eval loop (`clj-nrepl-eval` against the live nREPL).
- `.pi/extensions/clj-hooks.ts` runs `clj-paren-repair` (+ cljfmt) after
  every pi edit of a `.clj` file and tells the model to re-read when the
  formatter changed it.
- `h forge NAME "desc"` = pi writes the helper, evals it until `main`
  returns 0, then runs it through `./h` itself. (`h new NAME "desc"`
  is the deterministic stub path — no LLM involved.)

## Configuration (`config.edn`)

```edn
{:identity {:name "h" :version "0.1.0"}   ; a work clone can say "hw"
 :llm {:url "http://fig:8080/v1"          ; OpenAI-compatible, /v1 included
       :models {:fast "qwen3.8-27b-fp8"   ; routing/translation — shares :main until fig
                :main "qwen3.8-27b-fp8"}  ; hosts a small resident model
       :context-chars 8000                ; per-file truncation for h ask
       :timeout-ms 120000}                ; generous: cold model loads are slow
 :pi {:cmd ["pi" "-p" "--no-session"]}
 :router {:mode :llm                      ; :llm | :suggest | :off
          :min-confidence 0.7}
 :on-fail :suggest}                       ; :suggest | :off — LLM diagnosis on failure
```

Values deep-merge over built-in defaults. `$H_HOME` points `h` at a
different checkout (it must contain `bb.edn` and `src/h/helpers/`).

### Model tiers

`:models` names two roles: `:fast` serves the latency-critical paths
(LLM routing, translation) and `:main` serves heavy work (`h ask`,
`help`, failure diagnosis). A legacy single `:model` string still works
and serves both tiers. Keep a small model resident for `:fast` —
`h doctor` warns when the `:fast` pin is cold.

## LLM + pi backends

- **Direct** (`h.llm/ask-direct`): the LAN llama-swap router, OpenAI
  compatible. Requests pin HTTP/1.1 — the default JDK h2c upgrade breaks
  uvicorn/h11-style servers (wire-verified; do not remove the pin).
- **pi** (`h.llm/ask-pi`): the coding agent, tools and all. Only ever runs
  on an explicit `--agent` — never as a silent fallback.
- The model lineup on the endpoint **drifts**; `/v1/models` is the source of
  truth and `config.edn` is just the pin. `h doctor` cross-checks and lists
  what's actually available. First call to an unloaded model cold-starts it
  (can take minutes — the spinner shows elapsed time).

## Duplicating this setup (new machine / work clone)

1. babashka ≥ 1.13.219:
   `bash < <(curl -s https://raw.githubusercontent.com/babashka/babashka/master/install)`
2. [`bbin`](https://github.com/babashka/bbin), then the agent tooling:
   ```sh
   bbin install https://github.com/bhauman/clojure-mcp-light.git --tag v0.2.2 \
     --as clj-nrepl-eval --main-opts '["-m" "clojure-mcp-light.nrepl-eval"]'
   bbin install https://github.com/bhauman/clojure-mcp-light.git --tag v0.2.2 \
     --as clj-paren-repair --main-opts '["-m" "clojure-mcp-light.paren-repair"]'
   ```
3. `pi` on PATH; LAN reachability to the LLM endpoint.
4. `git clone … && ./install.sh [name]` — the name is the command
   (`./install.sh hw` for the work deployment), edit `config.edn` to taste.
5. `h doctor` → all green = done.

No build step: everything `h` uses is built into the native babashka binary
except the TUI, which needs one git dep (charm.clj) that `bb prepare` —
run by install.sh — fetches once into `~/.gitlibs`. Offline installs still
work; only the TUI falls back to classic usage.

## Troubleshooting

- **`h: llm unavailable (…)`** — endpoint down or unreachable; deterministic
  paths (exact/prefix/typo matches, `ls`, `scribe`, …) keep working.
- **First LLM call hangs then times out** — the model is cold-loading;
  llama-swap keeps loading after the timeout, so just retry.
- **Model id rejected** — the lineup drifted; `h doctor` lists current ids
  and which pins are missing, update `:llm :models`.
- **`h` not found** — `~/.local/bin` not on PATH (install.sh warns).
- **Router acting weird** — set `:router {:mode :off}` (or `:suggest`);
  everything else is unaffected.
