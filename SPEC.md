# SPEC — `h`: personal helper dispatcher (babashka/Clojure)

This document is the complete, executable specification for this project.
A new agent with no prior context should be able to read ONLY this file and
implement the system exactly as specified. Do not deviate from names, paths,
flags, or defaults without marking the deviation in the commit message.

## 1. What this is

`h` is a single global command that dispatches subcommands to personal
"helper" scripts. Every helper is plain text (Clojure + babashka), versioned
in this repo. A local LLM (on the LAN) and the `pi` coding agent are wired
in as first-class capabilities so the UX feels smart: fuzzy intent routing,
natural-language help, Q&A with file context, and AI-assisted scaffolding.

Hard requirements:

- **REPL-first / agent-friendly.** ALL logic lives in plain Clojure
  namespaces under `src/`, loadable with zero side effects, so `bb repl` at
  the repo root (or any nREPL client attached to `bb nrepl-server`) can
  require and eval anything. `helpers/*.bb` are thin executable shims, not
  where logic lives. The same `src/` tree is what `pi` writes and verifies
  (see §5.7, §5.8).
- **Portable.** Clone + `./install.sh` anywhere. `bb` (≥ 1.13) and the LAN
  endpoint are the only external requirements. No build step, no native
  deps, **no external bb deps** — everything `h` needs is built into
  babashka (§4).
- **Scalable.** Adding a helper = two small files (or one command:
  `h new`). Shared config in one file. Nested helpers via directory paths.
- **Duplicable.** The repo is a template. A home/work/other deployment
  differs only in `config.edn` and its helper files; `./install.sh <name>`
  gives it any command name, and `h doctor` verifies a fresh machine.

## 2. Environment facts (verified on the dev machine)

| Thing | Value |
|---|---|
| babashka | **v1.13.219**, `~/.local/bin/bb` (on PATH). Native Substrate-VM binary. (Previous v1.12.218 backed up at `~/.local/bin/bb-1.12.218.bak`.) |
| bbin | installed, `~/.local/bin/bbin` |
| clojure-mcp-light | `clj-nrepl-eval` + `clj-paren-repair` on PATH via `bbin install … --tag v0.2.2` (§5.7) |
| git insteadOf | `git@git.peachpalace.net:` → `ssh://git@git.peachpalace.net:2222/` |
| LLM endpoint | `http://fig:8080` — llama-swap router, OpenAI-compatible (`/v1/models`, `/v1/chat/completions`). Serves a **dynamic model list** (9+ models at last check; lineup drifts — `/v1/models` is the source of truth, config is the pin) |
| LLM model id | `qwen3.8-27b-fp8` (may report `unloaded`; llama-swap loads on demand — expect a one-time cold start) |
| pi agent | `pi` on PATH. Non-interactive: `pi -p "prompt"`. Useful flags: `--no-session`, `--no-tools`, `--mode text\|json`, `--system-prompt`, `--model`. **Auto-loads `AGENTS.md`** (or `CLAUDE.md`) from cwd, walking up parent dirs, plus `~/.pi/agent/AGENTS.md` |
| CIDER | not installed yet. Future Emacs path: `bb nrepl-server` + any nREPL client |
| git user | Ryan Haywood `<ryanhaywoodj@gmail.com>`, default branch `main` |

**Native bb facts (verified; differ from classic bb — do not assume classic behavior):**

- No `--deps` flag; **`deps.edn` is not auto-loaded**. The project file is
  **`bb.edn`** (`:paths`, `:deps`, `:min-bb-version`). A **script-adjacent
  `bb.edn` is respected from any cwd, through a PATH symlink** — this is
  what makes a global `h` possible without a bash shim.
- No `*bb-config*`; no predefined `user`-ns aliases (`json`, `io`, `shell`
  etc. do NOT exist — always explicit `require`).
- Built-ins relevant here (all verified require-able, zero deps):
  `babashka.http-client` (note the dash; the underscore name
  `babashka.http_client` is a *library*), `cheshire.core`, `babashka.process`,
  `babashka.fs`, `babashka.cli`, `babashka.wait`, `babashka.deps`,
  `babashka.classpath`, `clojure.core.match`, `clojure.test.check`,
  `clojure.data.csv`, `java.time`, `java.nio`.
  (Not present in this build: `bb.node`/any Node interop, `clj_yaml.core`.)
- Entry mechanics (verified): shebang'd extension-less script works
  (`#!/usr/bin/env bb`); `bb -m <ns>` runs an ns's `-main`; `bb repl` and
  `bb nrepl-server` work and respect `bb.edn :paths`.
- `*file*` is set to the **symlink** path when `h` runs via a PATH link —
  canonicalize explicitly (`java.io.File/getCanonicalFile`) when deriving
  the repo root.
- The 1.13 task runner exists in the CLI, but `:tasks` in `bb.edn` was not
  honored in v1.13.218/1.13.219 as tested — `h` does not use it (the
  bespoke dispatcher is the product; §5.9).

**HTTP rule (hard, verified on the wire):** requests from this bb to
plain-HTTP servers must pin **`:version :http1.1`**. The default
`java.net.http` negotiation sends an h2c upgrade
(`Connection: Upgrade, HTTP2-Settings` + `Upgrade: h2c`) on the first
request; uvicorn/h11 servers then treat the body as part of the upgrade
handshake and answer `400 … "body": "Field required"`. http-kit's sync
`get` is unusable in this image (returns an unresolved promise).
Cross-validated by the independent `lc-http1-shim` in
`petra-pi-clojure-mcp-kit` (same disease, JVM/langchain4j side).

**JSON convention:** built-in cheshire parses to **string keys by default**;
keyword keys via the classic varargs: `(json/parse-string body keyword)`.
`h.llm` always parses with `keyword` and states it at the call site.

## 3. Repo layout (final — do not add top-level dirs beyond these)

```
h/
├── SPEC.md               # this file
├── README.md             # user docs (spec: §12)
├── AGENTS.md             # pi project instructions (spec: §5.7)
├── bb.edn                # project file (spec: §4)
├── config.edn            # runtime config (shipped with defaults)
├── h                     # shebang entrypoint, 3 lines (spec: §5.1) — executable
├── install.sh            # symlinks ./h into ~/.local/bin — executable
├── .pi/
│   └── extensions/
│       └── clj-hooks.ts  # pi extension: post-edit paren repair (spec: §5.8)
├── .gitignore            # .nrepl-port, *.log, .#*, *~
├── src/
│   └── h/
│       ├── config.clj    # config load/merge/validate, home-path, identity (spec: §5.2)
│       ├── io.clj        # run (babashka.process + tee), fs, distance (spec: §5.3)
│       ├── registry.clj  # helper catalog scan (spec: §5.4)
│       ├── llm.clj       # direct + pi backends, routing, doctor (spec: §5.5)
│       ├── scaffold.clj  # h new generation (spec: §5.6)
│       ├── dispatch.clj  # CLI parsing + dispatch algorithm (spec: §5.9)
│       └── helpers/
│           ├── scribe.clj  # helper impl (spec: §8.1)
│           └── ask.clj     # helper impl (spec: §8.2)
└── helpers/
    ├── scribe.bb         # shim for scribe (spec: §7)
    └── ask.bb            # shim for ask (spec: §7)
```

## 4. bb.edn (exact)

```edn
{:paths ["src"]
 :min-bb-version "1.13.219"}
```

- `:paths ["src"]` puts `h.*` on the classpath for `h`, `bb repl`,
  `bb -m`, and nREPL alike.
- **No `:deps`.** `babashka.http-client`, `cheshire.core`,
  `babashka.process`, `babashka.fs`, `babashka.cli` are all built into the
  native bb (verified). Do not add deps without a documented need.
- `:min-bb-version` makes an out-of-date `bb` fail loudly with a clear
  message.

## 5. Namespaces & entry

Every `src/h/*.clj` file: proper `ns` form, `^:doc` string on the namespace,
**no side effects at load time** (no config reads, no network, no file I/O at
top level). Everything must be evaluable in `bb repl` at the repo root.

Layering (one-way, no cycles):

```
h.dispatch → {h.registry, h.scaffold, h.llm, h.config, h.io}
h.scaffold → {h.io, h.llm, h.config}
h.llm      → {h.io, h.config}
h.registry → h.io
helpers/*  → {h.io, h.llm, h.config}   (never dispatch/registry/scaffold)
```

Rules: only `h.io` touches processes/files; only `h.llm` touches the
network; only `h.config` knows `$H_HOME`, `config.edn`, and identity.

### 5.1 `h` (root) — exact content

```clojure
#!/usr/bin/env bb
(require '[h.dispatch :as d])
(d/main)
```

Executable (`chmod +x`). `install.sh` symlinks it globally; the
script-adjacent `bb.edn` resolves `:paths` from any cwd.

### 5.2 `h.config`

- `(home-path)` → repo root. Resolution order:
  1. `System/getenv "H_HOME"` (must contain `helpers/` and `bb.edn`, or
     throw with a clear message)
  2. if `*file*` is set (running via the `h` script): the **canonicalized**
     directory of `*file*` (`java.io.File/getCanonicalFile` — `*file*` is
     the symlink path), validated to contain `helpers/` + `bb.edn`
  3. otherwise (REPL / `bb -m`): walk up from `user.dir` looking for
     `bb.edn` + `helpers/`
- `(load-config)` → merged map: shipped `config.edn` (§9) ←
  `$H_HOME/config.edn` if present. Cached per-process with
  `(def ^:dynamic *config*)` + lazy init.
- `(identity)` → `{:name … :version …}` from config (default
  `{:name "h" :version "0.1.0"}`). `h --version` and all `h: …` prefix
  messages use `:name`; nothing in code hardcodes the string `"h"` for
  user-visible identity.

### 5.3 `h.io`

- `(run cmd args & opts)` → thin wrapper over built-in `babashka.process`:
  - default: `:inherit` (stream stdout/stderr straight through), returns
    exit code
  - `:capture true` → `{:out … :err … :code …}`
  - `:tee buf` (where `buf` is an atom) → stream through **and** keep the
    last 4 KB of output in `buf` (used by the on-fail doctor, §5.9). No
    temp files.
  - `:dir`, `:env` passthrough.
- `(levenshtein a b)` → int.
- `(first-line file pred)` → first line matching `pred` (for shim docstrings).
- `(read-truncated file n)` → first `n` chars of file (for LLM context).

### 5.4 `h.registry`

- `(catalog)` → `{:helpers [{:name "scribe" :doc "…" :shim "helpers/scribe.bb"
  :impl "src/h/helpers/scribe.clj"} …]}`.
- Scan `<home>/helpers/*.bb` (recursive: subdirs map to namespaced names —
  `helpers/net/dns.bb` → name `"net/dns"`).
- `:name` = filename minus `.bb` (dir path kept as above).
- `:doc` = first line of the file that starts with `;;` (trimmed of `;;`),
  else `""`.
- `(find catalog name)` → exact match.
- `(fuzzy-match catalog name)` → sorted candidates: unique prefix matches,
  then levenshtein ≤ 2, best first.

### 5.5 `h.llm`

Backends, both reading config (§9):

- `(ask-direct prompt & {:keys [system files]})` →
  POST to `(str (:url cfg) "/chat/completions")` using built-in
  `babashka.http-client`:
  - **`:version :http1.1` is mandatory** (§2 HTTP rule)
  - `:timeout 60000` (request), client built with `:connect-timeout 3000`
    (local LAN)
  - headers `{"Content-Type" "application/json"}`; body
    `(json/generate-string {:model (<cfg :model>) :temperature 0
    :messages […]})`
  - `system` default: `"You are a concise helpful assistant running locally."`
  - `files` = map of `{path -> content-already-read}`; each is appended to
    the user message as:
    ```
    --- file: <path> ---
    <content, already truncated by caller to (cfg :context-chars, default 8000)>
    ```
  - Parse the response with `(json/parse-string (:body r) keyword)`;
    return the string at `[:choices 0 :message :content]`. On any
    HTTP/timeout/parsing error: return `nil` and print one warning line to
    stderr: `h: llm unavailable (<short reason>)` — callers must handle nil
    gracefully.
- `(ask-pi prompt & {:keys [cwd no-tools]})` →
  `(h.io/run (:cmd cfg) [prompt] :capture true :cwd cwd)` where `:cmd`
  defaults to `["pi" "-p" "--no-session"]`; if `no-tools`, insert
  `--no-tools`. Returns stdout string, or nil on failure (same stderr
  warning convention).
- `(models)` → `GET <url>/models` (http1.1-pinned), returns the vector of
  model ids from `(:data (json/parse-string (:body r) keyword))`, or nil on
  any error (same stderr warning convention). Used by `h doctor` — this is
  the one other outbound call, kept here so only `h.llm` touches the
  network.
- `(route catalog raw-args)` → the intent router. Prompt:
  - system (exact template, `<…>` interpolated):
    ```
    You are the command router for a personal CLI called `h`.
    Available helpers:
    <catalog as one EDN sequence of {:name :doc} maps>
    The user typed: <raw-args>
    Pick the single best helper for the intent, or none if no helper fits.
    Respond with EXACTLY one EDN map and nothing else:
    {:helper "<name or nil>" :confidence <number 0.0-1.0> :reason "<≤12 words>"}
    ```
  - user: `:route` (single token, keeps it cheap).
  - Parse: strip any ``` fences, `read-string` the first EDN map. On parse
    failure → treat as nil result.
  - Returns `{:helper name|nil :confidence float :reason str}` or nil.
- `(doctor raw-args stderr-or-stdout-tail)` → one-shot ask-direct:
  system `"You diagnose CLI failures. Reply with exactly one line: what
  likely went wrong and the single most useful fix."` user: the command +
  last ~2KB of its output. Returns string or nil.

### 5.6 `h.scaffold`

`(new-helper name description & {:keys [agent? root]})` →
- Validate `name`: `[a-z0-9/_-]+`, no leading `-`.
- `ns-name`: replace `/` with `.` → e.g. `net/dns` → `h.helpers.net.dns`.
- Write `<root>/src/h/helpers/<name>.clj`:
  ```clojure
  (ns h.helpers.<ns>
    "<description or NAME placeholder>")
  (defn main [args]
    (binding [*out* *err*]
      (println (str "TODO: implement <name>"))
      (println (str "args: " args))
      1))
  ```
  (exit 1 so unimplemented helpers fail loudly; `:doc` on ns = description)
- Write `<root>/helpers/<name>.bb`:
  ```clojure
  ;; <description or NAME placeholder>
  (require '[h.helpers.<ns> :as m])
  (System/exit (or (m/main (or *command-line-args* ())) 0))
  ```
- If `agent?` → instead of the stub, call `(h.llm/ask-pi …)` with a prompt
  that includes: the repo layout, the conventions (§7), the description, and
  the instruction to (a) write the full `src/h/helpers/<name>.clj`
  implementation using the `h.io`/`h.llm` API, then (b) **verify it by
  eval** against the live nREPL via `clj-nrepl-eval` (see §5.7 for the
  port convention) — require the ns with `:reload`, run `main` with
  representative args, iterate on real errors until it exits 0 — and
  (c) run it via the `h` command itself. pi runs with cwd = root, so it
  picks up `AGENTS.md` (§5.7) automatically. Show pi's output to the user.
- Print what was created. Never overwrite existing files (error instead).

### 5.7 `AGENTS.md` (repo root, shipped) and the nREPL port convention

`AGENTS.md` is the pi project instruction file (pi auto-loads it from cwd
+ parents — verified). It states, in this order:

1. The two-file rule (§7) and the ns contract:
   `ns h.helpers.<dotted>`, ns docstring mirrors the shim's `;;` line,
   `(defn main [args] …)` returning an int exit code, may use `h.io` /
   `h.llm` / built-ins, no load-time side effects.
2. The API surface of `h.io` (`run`, `read-truncated`, …) and `h.llm`
   (`ask-direct`, `ask-pi`) with one example each.
3. **Verification loop:** "A live bb nREPL is available. Discover it with
   `clj-nrepl-eval --discover-ports` (or read the port from `.nrepl-port`).
   Evaluate every ns you write: `clj-nrepl-eval -p <port> \"(require
   '[h.helpers.<ns> :as f] :reload) (f/main [<representative args>])\"`.
   The session is stateful; always `:reload` requires. Never ship
   unverified code."
4. **Delimiter escape hatch:** "On unbalanced delimiters, run
   `clj-paren-repair <file>` — never hand-fix parentheses."
5. Style: terse, small functions, no gratuitous deps.

**nREPL port convention:** start with
`bb nrepl-server <port> & echo <port> > .nrepl-port` (`.nrepl-port` is
gitignored); `clj-nrepl-eval` discovers `bb nrepl-server` via lsof anyway
(it greps for `babashka|bb`), the port file is the deterministic path.

### 5.8 `.pi/extensions/clj-hooks.ts` (repo-shipped pi extension)

Ported from `petra-pi-clojure-mcp-kit/global/extensions/clj-hooks.ts`
(pi auto-discovers project extensions from `.pi/extensions/*.ts`, loaded
via jiti, no compile step). For `h`, the extension does ONE thing:

- On a **successful** `edit`/`write` tool result whose path ends in
  `.clj`/`.cljs`/`.cljc`: run `clj-paren-repair <abs-path>` (zero tokens,
  outside LLM invocation; it repairs delimiters and cljfmt-formats). Read
  the file before/after; if it changed, append to the tool result a note:
  "`[h] cljfmt reformatted <file> after your write — re-read it before
  your next edit; do not reuse oldText from memory."
- Failed edits and non-Clojure paths: no-op.

Dropped from the petra original (project-specific): the shadow-compile
blocks (no shadow-cljs here) and the `clojure_edit` steering (requires the
full `clojure -Tmcp` server, which `h` v0.1 does not run).

### 5.9 `h.dispatch`

`(main)` → parses `*command-line-args*` (in bb, the args after the script
name; in the REPL, bind to an `args` parameter — `main` takes an optional
`[args]` defaulting to `(or *command-line-args* ())`).

**Dispatch algorithm (exact order):**

1. No args → `usage` (smart help: one-line description, `h ls`, `h ask`,
   `h new`, `h doctor`, then the helper catalog table).
2. Builtins (exact match on first arg):
   - `ls` → catalog table: `NAME` (padded) + doc.
   - `help [query]` → no query: usage. With query: ask-direct with the
     catalog, system prompt: "Explain which `h` helper fits this request
     and show the exact command to run. If none fits, say so. Be brief."
     Print the answer. If LLM nil → print the catalog table.
   - `ask` → delegate to `h.helpers.ask/main` (in-process require — ask is
     special: it's the canonical LLM helper).
   - `new NAME [description words...] [--agent]` → `h.scaffold/new-helper`.
   - `doctor` → environment self-check (spec below); exit 0 if all green,
     1 if any check fails.
   - `--version` → `<name> <version>` from `(h.config/identity)`
     (default `h 0.1.0`).
3. Helper resolution for first arg `name`, remaining args `rest-args`:
   a. exact → run shim: `(h.io/run ["bb" "-f" shim] rest-args)` (shim path
      absolute; streaming, exit with the child's code)
   b. unique prefix OR single levenshtein≤2 → print
      `h: (did you mean <name>?)` to stderr, then run it.
   c. several fuzzy candidates → list them, exit 1.
   d. no local match → **router** (if config `:router :mode` is `:llm`):
      `(h.llm/route catalog (str/join " " rest-args))`.
      - result with `:confidence` ≥ `:router :min-confidence` (default 0.7)
        and existing `:helper` → print to stderr
        `h: → <helper> (<reason>)` and run it (transparency is mandatory:
        the user must see the LLM picked it).
      - otherwise → print the `:reason` (or "no helper matched") + top
        fuzzy/`h ls` hint, exit 1.
      - router nil (LLM down) → print "did you mean" list + `h ls` hint,
        exit 1. NEVER fail silently.
      - `:router :mode :off`/`:suggest` → skip LLM, go straight to the
        "no match" listing.

**`doctor` builtin (checks, in order — one line each, `ok`/`FAIL` prefixed):**

1. bb version ≥ `:min-bb-version` (from `bb.edn`)
2. `config.edn` loads and validates (all documented keys, legal enum values)
3. `helpers/` present, catalog non-empty, every shim has a `;;` doc line
4. `:pi :cmd` executable is on PATH (skip as `ok (skipped)` if unset)
5. LLM endpoint reachable: `(h.llm/models)` returns non-nil (network
   calls only via `h.llm`, per the layering rule)
6. configured `:model` ∈ `/v1/models` ids — on mismatch, list available
   ids (the drift tripwire; the lineup changes)

**On-fail doctor:** if a helper child exits non-zero and config `:on-fail`
is `:suggest` (default), the child was run with `:tee` (stream AND
in-memory ring buffer, §5.3) — no temp file. Then print:
`h: doctor: <one-line diagnosis>` (or nothing if nil). `:on-fail :off`
skips it.

## 6. Machine setup (verify before implementing)

The following must already be on the machine (install once, not per repo —
they are part of §12's portability list):

```sh
# babashka ≥ 1.13.219, on PATH as `bb`
# bbin, on PATH
bbin install https://github.com/bhauman/clojure-mcp-light.git --tag v0.2.2 \
  --as clj-nrepl-eval --main-opts '["-m" "clojure-mcp-light.nrepl-eval"]'
bbin install https://github.com/bhauman/clojure-mcp-light.git --tag v0.2.2 \
  --as clj-paren-repair --main-opts '["-m" "clojure-mcp-light.paren-repair"]'
```

Quick check: `bb --version` (≥ 1.13.219), `clj-nrepl-eval --help`,
`clj-paren-repair --help`. If a tool is missing, say so in the commit
message and skip the §13 agent-tooling line.

## 7. Helper conventions (the two-file rule)

- `helpers/<name>.bb` — executable shim. **Line 1 MUST be** `;; <one-line
  doc>` (this is what `h ls` and the router see). Then require +
  `System/exit` (exact template in §5.6).
- `src/h/helpers/<name>.clj` — the implementation. ns
  `h.helpers.<name-dotted>`. ns docstring mirrors the shim's `;;` line
  (REPL users see it in Emacs/REPL). Public entry:
  `(defn main [args] …)` returning an exit code (int). May use `h.io`,
  `h.llm`, `h.config`, any built-in. No global state at load.
- Helpers run as a separate bb process via the shim — isolation, and the
  shim keeps `helpers/` evaluable without loading the impl namespace.
  (Direct execution of shims — shebang + PATH — is a possible later
  extension; the registry's line-1 `;;` rule would then gain a shebang
  skip. Not in v0.1.)

## 8. Shipped helpers (implement both)

### 8.1 `scribe` — `helpers/scribe.bb` / `src/h/helpers/scribe.clj`

`;; append timestamped entries to a journal or log file`

- `h scribe FILE [text...]` → append one line
  `(<UTC "yyyy-MM-dd HH:mm:ss">) <text>` to FILE (creating parents).
  Use `java.time` (built-in). No text args → read all of stdin until EOF
  as the entry.
- `h scribe FILE --show [N]` → tail last N lines (default 20) to stdout.
- `h scribe FILE --list` → if FILE is a directory, list its files (name +
  mtime) sorted newest first.
- Unknown flag / missing FILE → usage to stderr, exit 2.

### 8.2 `ask` — `helpers/ask.bb` / `src/h/helpers/ask.clj`

`;; ask the local model; --agent hands it to pi with tools`

- `h ask QUESTION [FILE...] [--agent]`
- FILEs (default: none) are inlined as context (truncated to
  `:context-chars`).
- Default backend: `h.llm/ask-direct`. Print the raw answer.
- `--agent` → `h.llm/ask-pi` (cwd = user's cwd, tools enabled). Print pi's
  output.
- Empty question and no stdin → usage, exit 2.
- LLM nil → print `h: llm unavailable — is the LLM endpoint reachable?`
  (use the configured URL), exit 1.

## 9. config.edn (shipped defaults, exact)

```edn
{:identity {:name "h" :version "0.1.0"}
 :llm {:url "http://fig:8080"
       :model "qwen3.8-27b-fp8"
       :context-chars 8000}
 :pi {:cmd ["pi" "-p" "--no-session"]}
 :router {:mode :llm
          :min-confidence 0.7}
 :on-fail :suggest}
```

`:router :mode` ∈ `:llm | :suggest | :off`. `:on-fail` ∈ `:suggest | :off`.
`:identity` is what makes a renamed deployment (`hw`) report itself
correctly. `$H_HOME/config.edn` overrides the shipped file (merge, user
wins).

## 10. install.sh (exact behavior, executable)

```bash
#!/usr/bin/env bash
# install [name] — symlink the repo's h script into ~/.local/bin
set -euo pipefail
name="${1:-h}"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
case ":$PATH:" in
  *":$HOME/.local/bin:"*) ;;
  *) echo "warning: $HOME/.local/bin is not on PATH" >&2 ;;
esac
ln -sfn "$root/h" "$HOME/.local/bin/$name"
echo "installed '$name' -> $root/h"
echo "try: $name ls   (and: $name doctor)"
```

No bash shim exists — `./h` is itself the entry (script-adjacent `bb.edn`
does the wiring, verified through symlinks).

## 11. Behavior rules for the smart UX (non-negotiable)

1. Deterministic paths never hit the network: exact/prefix/levenshtein
   matches and builtins run without any LLM call.
2. The LLM is only ever consulted: (a) unmatched command routing,
   (b) explicit `h ask`, (c) explicit `h help <query>`, (d) `h new
   --agent`, (e) on-fail doctor (opt-out-able).
3. Every LLM-mediated action is transparent: one stderr line tells the user
   what happened (`h: → helper (reason)`, `h: doctor: …`,
   `h: (did you mean x?)`).
4. LLM failure degrades gracefully everywhere: clear stderr message +
   sensible fallback + non-zero exit where a result was expected. Never a
   stack trace at the user.
5. `:pi` backend is NEVER the silent fallback for anything; it only runs on
   explicit `--agent` or user-authored helper code.
6. All outbound HTTP pins `:http1.1` (§2) — no exceptions, no "it worked
   once".

## 12. README.md (write it; sections required)

1. What `h` is (3 lines) + quickstart: `./install.sh`, `h ls`, `h doctor`.
2. Command reference: `ls`, `help [q]`, `ask`, `new`, `doctor`,
   `--version`, any helper.
3. **Adding a helper** — the two-file rule with a full worked example,
   plus `h new my-helper "what it does" [--agent]`.
4. **REPL workflow (this project is REPL-first, bb-native):**
   - `bb repl` at the repo root (respects `bb.edn :paths`); try:
     `(require '[h.registry :as r]) (r/catalog)`
     `(require '[h.llm :as l]) (l/ask-direct "say hi")`
   - Edit `src/h/helpers/foo.clj`, eval, then run `h foo …` in a terminal
     — no restart anywhere.
   - Emacs: `bb nrepl-server` + any nREPL client (CIDER once installed);
     the agent uses the same server via `clj-nrepl-eval`.
5. **Agent workflow:** the nREPL port convention (§5.7); what `AGENTS.md`
   and `.pi/extensions/clj-hooks.ts` do; what `h new --agent` verifies.
6. Config reference (every key in §9 + `$H_HOME`).
7. LLM + pi backends: what each is, when used, how to point at a different
   model/endpoint, cold-start note, and the `/v1/models`-is-truth rule
   (the model lineup drifts — `h doctor` checks it).
8. Portability — a new machine needs:
   - babashka ≥ 1.13.219 (one-liner: `bash < <(curl -s
     https://raw.githubusercontent.com/babashka/babashka/master/install)`)
   - `bbin` (babashka package manager)
   - `bbin install https://github.com/bhauman/clojure-mcp-light.git
     --tag v0.2.2 --as clj-nrepl-eval --main-opts '["-m"
     "clojure-mcp-light.nrepl-eval"]'`
   - `bbin install https://github.com/bhauman/clojure-mcp-light.git
     --tag v0.2.2 --as clj-paren-repair --main-opts '["-m"
     "clojure-mcp-light.paren-repair"]'`
   - `pi` on PATH, git clone, `./install.sh [name]`, LAN reachability to
     the LLM endpoint, `$H_HOME` override.
   - Then: `h doctor` → green = done.
9. Troubleshooting: endpoint unreachable, model unloaded/cold (and: model
   id no longer in `/v1/models` — `h doctor` lists what's available), `h`
   not found, router acting weird (`:router {:mode :off}`).

## 13. Verification (all must pass; run from repo root)

```sh
./h --version                              # → h 0.1.0
./h ls                                     # table shows scribe + ask with docs
./h scribe /tmp/h-test/j.txt "hello" && cat /tmp/h-test/j.txt
echo via-stdin | ./h scribe /tmp/h-test/j.txt
./h scribe /tmp/h-test/j.txt --show
./h sbrif /tmp/h-test/j.txt "x"            # typo → "did you mean scribe?", then runs
./h doctor                                 # all checks green (or documented FAILs)
./h ask "in one line: what does this project do?"
./h compress-files /tmp/x                  # no such helper → router responds (suggest or decline, no crash)
./h help "i want to log things"            # LLM names scribe + shows command
bb -e "(require '[h.config :as c] '[h.registry :as r]) (prn (count (r/catalog)))"   # → 2
bb -e "(require '[h.llm :as l]) (prn (l/ask-direct \"reply with the single word: ok\"))"  # → "ok"
# agent-tooling round trip (skip with a note if clj-nrepl-eval is absent):
bb nrepl-server localhost:1671 & echo 1671 > .nrepl-port
clj-nrepl-eval -p 1671 "(require '[h.helpers.scribe :as s] :reload) (s/main [\"/tmp/h-test/n.txt\" \"hi-from-repl\"])"
```

LLM-dependent lines: expect a possible first-call cold start (model load).
If the endpoint is unreachable during verification, those lines must show
the graceful-degradation messages instead of errors — that is a PASS, and
note it in the commit.

## 14. Definition of done

- Layout matches §3 exactly; `git status` clean.
- All §13 checks pass.
- `git log` on branch `main`, conventional-ish messages
  (e.g. `feat: dispatcher + registry + llm layer`, `feat: scribe + ask
  helpers`, `docs: README`).
- Pushed to origin (see §15).
- No stray files (gitignore: `.nrepl-port`, `*.log`, `.#*`, `*~`).

## 15. Git

- Branch: `main`.
- Origin (already configured if you are the implementing agent; otherwise):
  `git remote add origin git@git.peachpalace.net:haywood/h.git`
  (git insteadOf rewrites this to `ssh://git@git.peachpalace.net:2222/...`).
- The Forgejo repo `haywood/h` must exist on the server; if push is
  rejected as missing, report that the repo needs to be created — do not
  create it blindly via API.
