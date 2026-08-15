# SPEC — `h`: personal helper dispatcher (babashka/Clojure)

This document is the complete, executable specification for this project.
A new agent with no prior context should be able to read ONLY this file and
implement the system exactly as specified. Do not deviate from names, paths,
flags, or defaults without marking the deviation in the commit message.

## 1. What this is

`h` is a single global command that dispatches subcommands to personal
"helper" scripts. Every helper is plain text (Clojure + babashka), versioned
in this repo. A local LLM (Qwen3.8 on the LAN) and the `pi` coding agent are
wired in as first-class capabilities so the UX feels smart: fuzzy intent
routing, natural-language help, Q&A with file context, and AI-assisted
scaffolding.

Hard requirements:

- **REPL-first / Emacs-friendly.** ALL logic lives in plain Clojure
  namespaces under `src/`, loadable with zero side effects, so the user can
  `cider-jack-in` at the repo root and eval anything. `helpers/*.bb` are
  thin executable shims, not where logic lives.
- **Portable.** Clone + `./install.sh` anywhere. `bb` and the LAN endpoint
  are the only external requirements. No build step, no native deps.
- **Scalable.** Adding a helper = two small files (or one command: `h new`).
  Shared deps in one `deps.edn`. Nested helpers later via directory paths.

## 2. Environment facts (verified on the dev machine)

| Thing | Value |
|---|---|
| babashka | v1.12.218, `~/.local/bin/bb` (on PATH) |
| clojure CLI | 1.12.5.1654, `/usr/local/bin/clojure` (CIDER jack-in) |
| git insteadOf | `git@git.peachpalace.net:` → `ssh://git@git.peachpalace.net:2222/` |
| LLM endpoint | `http://fig:8080` — llama-swap router, OpenAI-compatible (`/v1/models`, `/v1/chat/completions`) |
| LLM model id | `qwen3.8-27b-fp8` (may report `unloaded`; llama-swap loads on demand — expect a one-time cold start) |
| pi agent | `pi` on PATH. Non-interactive: `pi -p "prompt"`. Useful flags: `--no-session`, `--no-tools`, `--mode text\|json`, `--system-prompt`, `--model` |
| git user | Ryan Haywood `<ryanhaywoodj@gmail.com>`, default branch `main` |

If a fact has changed (e.g. model id), prefer what `http://fig:8080/v1/models`
returns over this table, but keep config as the single place that is edited.

## 3. Repo layout (final — do not add top-level dirs beyond these)

```
h/
├── SPEC.md               # this file
├── README.md             # user docs (spec: §11)
├── deps.edn              # shared by bb AND CIDER/clojure CLI
├── config.edn            # runtime config (shipped with defaults)
├── h.bb                  # 3-line entrypoint (spec: §5.1)
├── bin/
│   └── h                 # bash shim (spec: §9) — executable
├── install.sh            # symlinks bin/h into ~/.local/bin — executable
├── src/
│   └── h/
│       ├── util.clj      # config, exec, fs, distance (spec: §5.2)
│       ├── registry.clj  # helper catalog scan (spec: §5.3)
│       ├── llm.clj       # direct + pi backends, routing, doctor (spec: §5.4)
│       ├── scaffold.clj  # h new generation (spec: §5.5)
│       ├── dispatch.clj  # CLI parsing + dispatch algorithm (spec: §5.6)
│       └── helpers/
│           ├── scribe.clj  # helper impl (spec: §7.1)
│           └── ask.clj     # helper impl (spec: §7.2)
└── helpers/
    ├── scribe.bb         # shim for scribe (spec: §6)
    └── ask.bb            # shim for ask (spec: §6)
```

## 4. deps.edn (exact)

```edn
{:paths ["src"]
 :deps {org.clojure/clojure {:mvn/version "1.12.5"}
        clj-http/clj-http   {:mvn/version "3.12.1"}
        cheshire/cheshire   {:mvn/version "5.12.1"}}}
```

- `org.clojure/clojure` is ignored by bb (it bundles its own) but pins the
  CIDER/clojure-CLI version.
- `clj-http` + `cheshire` are pure-JVM; both resolve for bb (via deps.edn)
  and for CIDER. No other deps.

## 5. Namespaces

Every `src/h/*.clj` file: proper `ns` form, `^:doc` string on the namespace,
**no side effects at load time** (no config reads, no network, no file I/O at
top level). Everything must be evaluable in a CIDER REPL at the repo root.

### 5.1 `h.bb` (root) — exact content

```clojure
(require '[h.dispatch :as d])
(d/main)
```

### 5.2 `h.util`

- `(home-path)` → repo root. Resolution order:
  1. `System/getenv "H_HOME"` (must contain `helpers/` and `deps.edn` or the
     call throws with a clear message)
  2. otherwise: derive from the location of this namespace's file
     (`(System/getProperty "h.root")` is set by `h.bb`/shim when known; in a
     CIDER REPL, walk up from user.dir looking for `deps.edn` + `helpers/`).
  Simplest robust approach: shim (and `h.bb`) set JVM property `h.root` to
  the resolved root before requiring `h.dispatch`; `h.util` falls back to
  walking up from `user.dir` so REPL use works without the property.
- `(load-config)` → merged map: shipped `config.edn` (§8) ← `$H_HOME/config.edn`
  if present. Cached per-process with `(def ^:dynamic *config*)` + lazy init.
- `(run cmd args & opts)` → streaming subprocess: starts process, pipes
  stdout/stderr straight through (no capture by default), returns exit code.
  `:capture true` returns `{:out .. :err .. :code ..}` instead.
- `(levenshtein a b)` → int.
- `(first-line file pred)` → first line matching `pred` (for shim docstrings).
- `(read-truncated file n)` → first `n` chars of file (for LLM context).

### 5.3 `h.registry`

- `(catalog)` → `{:helpers [{:name "scribe" :doc "..." :shim "helpers/scribe.bb"
  :impl "src/h/helpers/scribe.clj"} ...]}`.
- Scan `<home>/helpers/*.bb` (recursive: subdirs map to namespaced names —
  `helpers/net/dns.bb` → name `"net/dns"`).
- `:name` = filename minus `.bb` (dir path kept as above).
- `:doc` = first line of the file that starts with `;;` (trimmed of `;;`),
  else `""`.
- `(find catalog name)` → exact match.
- `(fuzzy-match catalog name)` → sorted candidates: unique prefix matches,
  then levenshtein ≤ 2, best first.

### 5.4 `h.llm`

Backends, both reading config (§8):

- `(ask-direct prompt & {:keys [system files]})` →
  POST `{:url (str (:url cfg) "/chat/completions")}` with clj-http, body
  `{:model <cfg :model> :temperature 0 :messages [...]}`.
  `system` default: `"You are a concise helpful assistant running locally."`
  `files` = map of `{path -> content-already-read}`; each is appended to the
  user message as:
  ```
  --- file: <path> ---
  <content, already truncated by caller to (cfg :context-chars, default 8000)>
  ```
  Returns the string content of `choices[0].message.content`. On any
  HTTP/timeout/parsing error: return `nil` and print one warning line to
  stderr: `h: llm unavailable (<short reason>)` — callers must handle nil
  gracefully. Connect timeout 3s, socket timeout 60s (local LAN).
- `(ask-pi prompt & {:keys [cwd no-tools]})` →
  `(run (get-in cfg [:pi :cmd, default ["pi" "-p" "--no-session"]])
        [prompt] :capture true :cwd cwd)`; if `no-tools`, insert `--no-tools`.
  Returns stdout string, or nil on failure (same stderr warning convention).
- `(route catalog raw-args)` → the intent router. Prompt:
  - system (exact template, `<...>` interpolated):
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

### 5.5 `h.scaffold`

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
  (System/exit (or (m/main (or *command-line-args* ()))) 0)
  ```
- If `agent?` → instead of the stub, call `(h.llm/ask-pi ...)` with a prompt
  that includes: the repo layout, the conventions (§6), the description, and
  the instruction to write the full `src/h/helpers/<name>.clj` implementation
  using the `h.util` API, then run it with pi's tools (cwd = root). Show pi's
  output to the user.
- Print what was created. Never overwrite existing files (error instead).

### 5.6 `h.dispatch`

`(main)` → parses `*command-line-args*` (in bb, the args after the script
name; in CIDER, bind to a `args` parameter — `main` takes an optional
`[args]` defaulting to `(or *command-line-args* ())`).

**Dispatch algorithm (exact order):**

1. No args → `usage` (smart help: one-line description, `h ls`, `h ask`,
   `h new`, then the helper catalog table).
2. Builtins (exact match on first arg):
   - `ls` → catalog table: `NAME` (padded) + doc.
   - `help [query]` → no query: usage. With query: `(h.llm/route-free-form
     query)` — ask-direct with the catalog, system prompt: "Explain which
     `h` helper fits this request and show the exact command to run. If
     none fits, say so. Be brief." Print the answer. If LLM nil → print the
     catalog table.
   - `ask` → delegate to `h.helpers.ask/main` (in-process require — ask is
     special: it's the canonical LLM helper).
   - `new NAME [description words...] [--agent]` → `h.scaffold/new-helper`.
   - `--version` → `h 0.1.0`.
3. Helper resolution for first arg `name`, remaining args `rest-args`:
   a. exact → run shim: `(h.util/run ["bb" "--deps" root/deps.edn shim] rest-args)`
      (shim path absolute; streaming, exit with the child's code).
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

**On-fail doctor:** if a helper child exits non-zero and config
`:on-fail` is `:suggest` (default), capture is NOT used (output was
streamed) — so the doctor runs in a second process with the last ~2KB of
the child's output re-read from a temp copy: `h.util/run` with
`:tee "/tmp/h-<pid>.log"` (stream AND tee). Then print:
`h: doctor: <one-line diagnosis>` (or nothing if nil). `:on-fail :off`
skips it.

## 6. Helper conventions (the two-file rule)

- `helpers/<name>.bb` — executable shim. **Line 1 MUST be** `;; <one-line
  doc>` (this is what `h ls` and the router see). Then require + `System/exit`
  (exact template in §5.5).
- `src/h/helpers/<name>.clj` — the implementation. ns `h.helpers.<name-dotted>`.
  ns docstring mirrors the shim's `;;` line (REPL users see it in Emacs).
  Public entry: `(defn main [args] ...)` returning an exit code (int).
  May use `h.util`, `h.llm`, any dep from deps.edn. No global state at load.
- Helpers run as a separate bb process via the shim — isolation, and the
  shim keeps `helpers/` evaluable without loading the impl namespace.

## 7. Shipped helpers (implement both)

### 7.1 `scribe` — `helpers/scribe.bb` / `src/h/helpers/scribe.clj`

`;; append timestamped entries to a journal or log file`

- `h scribe FILE [text...]` → append one line
  `(<UTC "yyyy-MM-dd HH:mm:ss">) <text>` to FILE (creating parents).
  No text args → read all of stdin until EOF as the entry.
- `h scribe FILE --show [N]` → tail last N lines (default 20) to stdout.
- `h scribe FILE --list` → if FILE is a directory, list its files (name +
  mtime) sorted newest first.
- Unknown flag / missing FILE → usage to stderr, exit 2.

### 7.2 `ask` — `helpers/ask.bb` / `src/h/helpers/ask.clj`

`;; ask the local model; --agent hands it to pi with tools`

- `h ask QUESTION [FILE...] [--agent]`
- FILEs (default: none) are inlined as context (truncated to
  `:context-chars`).
- Default backend: `h.llm/ask-direct`. Print the raw answer.
- `--agent` → `h.llm/ask-pi` (cwd = user's cwd, tools enabled). Print pi's
  output.
- Empty question and no stdin → usage, exit 2.
- LLM nil → print `h: llm unavailable — is fig:8080 reachable?`, exit 1.

## 8. config.edn (shipped defaults, exact)

```edn
{:llm {:url "http://fig:8080"
       :model "qwen3.8-27b-fp8"
       :context-chars 8000}
 :pi {:cmd ["pi" "-p" "--no-session"]}
 :router {:mode :llm
          :min-confidence 0.7}
 :on-fail :suggest}
```

`:router :mode` ∈ `:llm | :suggest | :off`. `:on-fail` ∈ `:suggest | :off`.
`$H_HOME/config.edn` overrides the shipped file (merge, user wins).

## 9. bin/h (exact, executable) and install.sh

```bash
#!/usr/bin/env bash
# resolve real repo root (follows symlinks), then exec bb with explicit deps
set -euo pipefail
self="${BASH_SOURCE[0]}"
while [ -L "$self" ]; do
  dir="$(cd "$(dirname "$self")" && pwd)"
  self="$(readlink "$self")"
  [[ $self != /* ]] && self="$dir/$self"
done
root="$(cd "$(dirname "$self")/.." && pwd)"
exec bb --deps "$root/deps.edn" -J-Dh.root="$root" "$root/h.bb" "$@"
```

`install.sh` (executable):
- If `~/.local/bin` not on PATH → warn, don't fail.
- `ln -sfn "$PWD/bin/h" ~/.local/bin/h`
- Print next steps (try `h ls`).

## 10. Behavior rules for the smart UX (non-negotiable)

1. Deterministic paths never hit the network: exact/prefix/levenshtein
   matches and builtins run without any LLM call.
2. The LLM is only ever consulted: (a) unmatched command routing,
   (b) explicit `h ask`, (c) explicit `h help <query>`, (d) `h new --agent`,
   (e) on-fail doctor (opt-out-able).
3. Every LLM-mediated action is transparent: one stderr line tells the user
   what happened (`h: → helper (reason)`, `h: doctor: ...`, `h: (did you
   mean x?)`).
4. LLM failure degrades gracefully everywhere: clear stderr message +
   sensible fallback + non-zero exit where a result was expected. Never a
   stack trace at the user.
5. `:pi` backend is NEVER the silent fallback for anything; it only runs on
   explicit `--agent` or user-authored helper code.

## 11. README.md (write it; sections required)

1. What `h` is (3 lines) + quickstart: `./install.sh`, `h ls`.
2. Command reference: `ls`, `help [q]`, `ask`, `new`, `--version`, any helper.
3. **Adding a helper** — the two-file rule with a full worked example, plus
   `h new my-helper "what it does" [--agent]`.
4. **Emacs / REPL workflow (this project is REPL-first):**
   - `cd` repo root → `M-x cider-jack-in` (uses clojure CLI + deps.edn).
   - Eval any `h.*` namespace; try:
     `(require '[h.registry :as r]) (h.util/init-home) (r/catalog)`
     `(require '[h.llm :as l]) (l/ask-direct "say hi")`
   - Edit `src/h/helpers/foo.clj`, eval, then run `h foo ...` in a terminal
     — no restart anywhere.
   - bb REPL for bb-specific checks: `bb` (interactive) or `bb -e "..."`.
5. Config reference (every key in §8 + `$H_HOME`).
6. LLM + pi backends: what each is, when used, how to point at a different
   model/endpoint, cold-start note (models load on demand at fig:8080).
7. Portability: what's needed on a new machine (bb, git clone, install.sh,
   LAN reachability to `fig:8080`), `$H_HOME` override.
8. Troubleshooting: fig unreachable, model unloaded/cold, `h` not found,
   router acting weird (`:router {:mode :off}`).

## 12. Verification (all must pass; run from repo root)

```sh
bin/h --version                      # → h 0.1.0
bin/h ls                             # table shows scribe + ask with docs
bin/h scribe /tmp/h-test/j.txt "hello" && cat /tmp/h-test/j.txt
echo via-stdin | bin/h scribe /tmp/h-test/j.txt
bin/h scribe /tmp/h-test/j.txt --show
bin/h sbrif /tmp/h-test/j.txt "x"    # typo → "did you mean scribe?", then runs
bin/h ask "in one line: what does this project do?"
bin/h compress-files /tmp/x          # no such helper → router responds (suggest or decline, no crash)
bin/h help "i want to log things"    # LLM names scribe + shows command
clojure -M -e "(require '[h.registry :as r] '[h.util :as u]) (u/init-home) (prn (r/catalog))"   # CIDER path works
clojure -M -e "(require '[h.llm :as l]) (prn (l/ask-direct \"reply with the single word: ok\"))"  # → "ok"
bb -e "(require '[h.util :as u] '[h.registry :as r]) (u/init-home) (prn (count (r/catalog)))"    # bb path works
```

LLM-dependent lines: expect a possible first-call cold start (model load).
If `fig:8080` is unreachable during verification, those lines must show the
graceful-degradation messages instead of errors — that is a PASS, and note
it in the commit.

## 13. Definition of done

- Layout matches §3 exactly; `git status` clean.
- All §12 checks pass.
- `git log` on branch `main`, conventional-ish messages
  (e.g. `feat: dispatcher + registry + llm layer`, `feat: scribe + ask
  helpers`, `docs: README`).
- Pushed to origin (see §14).
- No stray files (gitignore: `*.log`, `.#*`, `*~`).

## 14. Git

- Branch: `main`.
- Origin (already configured if you are the implementing agent; otherwise):
  `git remote add origin git@git.peachpalace.net:haywood/h.git`
  (git insteadOf rewrites this to `ssh://git@git.peachpalace.net:2222/...`).
- The Forgejo repo `haywood/h` must exist on the server; if push is rejected
  as missing, report that the repo needs to be created — do not create it
  blindly via API.
