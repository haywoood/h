# SPEC-CORE — `h`: the spec

This file is the product spec AND the implementation plan. The codebase in
`src/` is the current v0.1 implementation; §5 evolves it milestone by
milestone. Implement milestones **in order**, one commit per milestone,
following each milestone's instructions exactly — do not skip ahead, do not
merge milestones. Earlier spec attempts live in git history; if they
contradict this file, this file wins. The ecosystem survey backing these
choices is in ECOSYSTEM.md.

## 1. Invariants (never violate these, in any milestone)

1. **One command, many helpers.** A single global command dispatches to
   personal helpers. A helper is one plain-text Clojure file in one
   versioned repo. Adding a helper requires no registration step anywhere.
2. **Deterministic paths never wait on a model.** Input that matches a
   helper or builtin dispatches instantly with zero network I/O. The LLM
   engages on misses, natural language, explicit asks, and failures — and
   every LLM-mediated action announces itself (one stderr line, or its TUI
   equivalent) and degrades gracefully when the endpoint is down: clear
   message, sensible fallback, honest exit code, never a stack trace.
3. **The local LLM is a standing asset.** Always on the LAN, private, free
   per token. The foundation is model-aware: latency-critical paths use a
   small warm model (`:fast`), heavy paths use a large one (`:main`), and
   `/v1/models` is always the source of truth over config.
4. **REPL = production.** The code path a keystroke triggers is the code
   path a REPL evals — same functions, same process, no load-time side
   effects anywhere.
5. **The terminal is the home.** Bare `h` on a tty opens a TUI command
   center. On a pipe or `NO_COLOR`, everything is clean plain text.
   Detection is per-stream. Long tasks show progress and elapsed time; LLM
   output streams.
6. **A helper's interface is declared, not narrated.** Usage, `--help`,
   validation, and completions derive from the docstring + a declared
   option spec. The same declaration feeds the human, the shell, the TUI,
   and the router.
7. **Duplicable.** Deployment = clone, install, edit `config.edn` (which
   includes the command's own name/version). `h doctor` proves a machine.
8. **Agent-operable repo, agent-free foundation.** AGENTS.md + nREPL loop
   let a coding agent add and verify helpers. pi is a library capability
   (`h.llm/ask-pi`) used only by helpers on explicit flags — nothing in
   dispatch, scaffolding, or doctor requires it.
9. **Wire discipline.** All outbound HTTP pins `:version :http1.1`
   (h2c-upgrade failure against plain-HTTP LAN servers, wire-verified).
   Only `h.llm` touches the network; only `h.io` spawns processes; only
   `h.config` knows `$H_HOME`/`config.edn`/identity; only `h.dispatch`
   knows argv.

## 2. Non-requirements (do not re-derive designs from these)

- Zero external deps (policy: built-ins first; JVM deps with documented
  need are fine; non-JVM binaries need a doctor check).
- Process isolation per helper; shim files; dual-runtime loadability.
- Agent machinery in core (moved to helper-land in M4).

## 3. Codebase map (current, v0.1 — read before touching anything)

| ns | file | key public fns (signatures matter — callers exist) |
|---|---|---|
| `h.ui` | src/h/ui.clj | `tty?`, `color?`, `bold/dim/red/green/yellow/cyan`, `ok`, `fail`, `note` (dim stderr), `warn` (yellow stderr), `table [rows]` (ANSI-aware align), `duration [ms]`, `spinner-start [label]` → stop-fn, `with-spinner` |
| `h.io` | src/h/io.clj | `run [cmd args & {:keys [capture dir env]}]`, `read-truncated [file n]`, `levenshtein [a b]`, `tee [target sb limit]` → `{:writer :done!}` |
| `h.config` | src/h/config.clj | `defaults`, `home-path`, `load-config` (deep-merge defaults ← `<home>/config.edn`, cached), `identity`, `problems [cfg]` |
| `h.registry` | src/h/registry.clj | `catalog [root]` → `{:helpers [{:name :doc :ns :file}]}` (edamame-parsed, never loaded), `find [catalog name]`, `fuzzy-match [catalog s]` |
| `h.llm` | src/h/llm.clj | `ask-direct [prompt & {:keys [system files stream label]}]`, `ask-pi [prompt & {:keys [dir no-tools capture]}]`, `models`, `route [catalog typed]`, `diagnose [cmdline tail]` |
| `h.scaffold` | src/h/scaffold.clj | `new-helper [name description & {:keys [agent? root]}]` |
| `h.dispatch` | src/h/dispatch.clj | `main` (0-arity: script entry, exits; 1-arity: `[args]` → exit code, REPL-safe), internals: `run-helper`, `doctor-cmd`, `route-or-hint`, `dispatch-helper` |
| helpers | src/h/helpers/{scribe,ask}.clj | `main [args]` → int |

## 4. Environment facts & hard-won gotchas (all verified on this machine)

- bb **1.13.219** native. Project file is `bb.edn` (`:paths ["src"]`).
  Built-ins used: `babashka.http-client` (dash), `cheshire.core`,
  `babashka.process`, `babashka.fs`, `babashka.cli`, `edamame.core`,
  `babashka.terminal` (≥1.12.215), `java.time`.
- cheshire parses to **string keys by default**; keyword keys via varargs:
  `(json/parse-string body keyword)`. Always keyword in `h.llm`.
- **HTTP/1.1 pin is mandatory** on every request (invariant 9).
- bb's `proxy` **cannot subclass `java.io.Writer`** (fixed internal stub —
  verified failure) and `java.io.PipedWriter` doesn't exist in bb. The
  working tee is `PrintWriter → PipedOutputStream → PipedInputStream →
  InputStreamReader(UTF-8) → pump thread` — already implemented as
  `h.io/tee`. Do not rewrite it.
- LLM endpoint `http://fig:8080/v1` (llama-swap, OpenAI-compatible). Models
  drift; `/v1/models` items carry `:status {:value "loaded"|"unloaded"}`
  and `:meta` (context window, `supportsTools`, `reasoning`). Cold loads
  take **minutes** — never put a cold-able model on a hot path.
- qwen-family replies may contain `<think>…</think>` and code fences —
  `h.llm` already strips both on non-stream paths; keep that behavior.
- Verification loop for every milestone: a live nREPL
  (`bb nrepl-server 1667 & echo 1667 > .nrepl-port`) + `clj-nrepl-eval -p
  1667 "(require '[the.ns :as x] :reload) (x/fn …)"`. On unbalanced
  delimiters run `clj-paren-repair <file>` — never hand-fix. See AGENTS.md.

## 5. Milestones

Rules for every milestone: (a) run its **Verify** block plus the
**Regression** block (§6) before committing; (b) one commit, message given
in the milestone; (c) helpers never call `System/exit`; (d) no new deps
except where a milestone says so.

---

### M1 — per-stream terminal detection

**Goal:** replace the `System/console` heuristic with `babashka.terminal`
so a piped stdout doesn't silence a tty stderr (spinner stays live during
`h ask … > out.txt`).

**Files:** `src/h/ui.clj`, `src/h/helpers/ask.clj`.

1. In `h.ui`, require `[babashka.terminal :as term]` and change:
   ```clojure
   (defn tty?
     ([] (tty? :stdout))
     ([stream] (term/tty? stream)))

   (defn color?
     ([] (color? :stdout))
     ([stream] (and (tty? stream) (nil? (System/getenv "NO_COLOR")))))

   (def ^:dynamic *sgr-stream*
     "Stream styled strings are destined for; sgr checks its tty-ness."
     :stdout)

   (defn- sgr [code s]
     (if (color? *sgr-stream*) (str "\u001b[" code "m" s "\u001b[0m") (str s)))
   ```
2. `note` and `warn` bind `*sgr-stream*` to `:stderr` around their
   formatting (so dim/yellow apply iff stderr is a tty). `spinner-start`
   gates on `(color? :stderr)` instead of `(color?)`, and binds
   `*sgr-stream*` `:stderr` inside its render loop and stop-fn.
3. In `h.helpers.ask`, the stdin-question fallback becomes explicit:
   `(when-not (ui/tty? :stdin) (str/trim (slurp *in*)))`.

**Verify:**
```sh
bb -e "(require '[h.ui :as ui]) (prn (ui/tty? :stdout) (ui/tty? :stderr) (ui/tty? :stdin))"
./h ls | cat -v | grep -c $'\x1b' ; # → 0 (no escapes when stdout piped)
echo q | ./h ask 2>&1 >/dev/null | head -1   # stdin-question path still works (LLM may answer or warn)
```
Manual (real terminal): `./h ask "hi" > /tmp/o.txt` — spinner visible on
stderr while stdout is redirected.

**Commit:** `feat(m1): per-stream tty via babashka.terminal`

---

### M2 — helper contract v2: declared cli specs

**Goal:** a helper may declare `(def cli {...})` (babashka.cli spec, MUST
be a literal map). If present: dispatcher parses argv, `main` receives the
parsed opts map; `h <helper> --help` is derived; the router sees options.
If absent: `main` receives the raw vector exactly as today.

**Files:** `src/h/registry.clj`, `src/h/dispatch.clj`,
`src/h/helpers/scribe.clj`, `src/h/helpers/ask.clj`, `AGENTS.md`,
`README.md`.

1. **Registry.** Parse the whole file with `edamame.core/parse-string-all`
   (keep the try/catch). From the top-level forms take: the `(ns …)` form
   (as today) and, if present, `(def cli <map>)` where the third element
   is a literal map — attach it to the entry as `:cli`. Non-literal `cli`
   → `:cli nil` (and M2's AGENTS.md text forbids non-literal specs).
2. **Dispatch, `run-helper`.** After resolving `main` (ns is now loaded),
   resolve the spec: `(some-> (resolve (symbol (str (:ns entry)) "cli"))
   deref)`. Then:
   - if spec present and `rest-args` contains `"--help"` or `"-h"`: print
     derived help — `<name> — <doc>`, blank line, `(babashka.cli/format-opts
     cli-spec)` — and return 0 without calling `main`.
   - if spec present: parse with
     ```clojure
     (let [{:keys [opts args]} (babashka.cli/parse-args rest-args cli-spec)]
       (main-fn (assoc opts :args (vec args))))
     ```
     wrapped so a babashka.cli validation throw (ex-info with
     `:org.babashka/cli` in `ex-data`) becomes: `ui/warn` of the message +
     derived help to stderr + return 2.
   - if spec absent: `(main-fn args)` as today.
3. **Migrate scribe** to (exact spec; behavior unchanged — all forms below
   verified against the built-in babashka.cli):
   ```clojure
   (def cli
     {:spec {:show {:desc "tail the last N lines (default 20)"}
             :list {:desc "list a directory, newest first" :coerce :boolean}}
      :args->opts [:file]
      :restrict [:show :list :file]})

   (defn main [{:keys [file show list args]}] …)
   ```
   Facts to rely on: bare `--show` parses as `true` (main treats `true` →
   20); `--show 5` auto-coerces to the number 5 — do NOT add `:coerce
   :long` (it makes the bare form throw "Missing value"). `:restrict` MUST
   list the `:args->opts` keys too (`:file`), or positionals are rejected
   as unknown options. Remaining positionals arrive under `:args` (the
   entry words). No file → usage, 2.
4. **Migrate ask**:
   ```clojure
   (def cli
     {:spec {:agent {:desc "hand the task to pi (tools on)" :coerce :boolean}}
      :args->opts [:question]
      :restrict [:agent :question]})

   (defn main [{:keys [question agent args]}] …)   ; args = context FILEs
   ```
5. **Router context.** In `h.llm/route` (and dispatch's `help-cmd`), the
   menu entries become `{:name … :doc … :options ["--show N — tail…" …]}`
   built from `:cli` when present (option name + `:desc`).
6. **AGENTS.md**: replace the contract section — helper = docstring +
   optional literal `cli` map + `main` receiving parsed map (or raw vector
   when no `cli`). **README**: update "Adding a helper" with the scribe
   example above.

**Verify:**
```sh
./h scribe --help                       # derived help, exit 0
./h scribe /tmp/h-test/j.txt "cli era" && tail -1 /tmp/h-test/j.txt
./h scribe /tmp/h-test/j.txt --show 2   # last 2 lines
./h scribe /tmp/h-test/j.txt --bogus ; test $? -eq 2    # :restrict error → usage, exit 2
echo hi | ./h ask --agent 2>&1 | head -2 ; # pi path still reached (or clean warn)
bb -e "(require '[h.config :as c] '[h.registry :as r]) (prn (:cli (r/find (r/catalog (c/home-path)) \"scribe\")))"  # literal map
```

**Commit:** `feat(m2): helper contract v2 — declared cli specs, derived help`

---

### M3 — model tiering

**Goal:** two named model roles; routing/translation on a warm `:fast`
model, heavy work on `:main`. Doctor becomes drift- and warmth-aware.

**Files:** `config.edn`, `src/h/config.clj`, `src/h/llm.clj`,
`src/h/dispatch.clj` (doctor), `README.md`.

1. **config.edn** `:llm` becomes:
   ```edn
   :llm {:url "http://fig:8080/v1"
         :models {:fast "qwen3.6-27b-fp8"    ; currently the warm one
                  :main "qwen3.8-27b-fp8"}
         :context-chars 8000
         :timeout-ms 120000}
   ```
2. **Back-compat + validation.** In `h.llm` add
   `(defn- model-for [tier] (or (get-in cfg [:llm :models tier])
   (get-in cfg [:llm :model])))`. `h.config/problems`: valid iff `:models`
   is a map with string `:main` and `:fast`, OR legacy string `:model`
   present.
3. **`ask-direct`** gains `:tier` opt (default `:main`); the request model
   and the default spinner label use `(model-for tier)`. `route` passes
   `:tier :fast`. `diagnose` and `help` stay `:main`.
4. **`models` → richer.** Rename to `(models-full)` returning
   `[{:id "…" :loaded? bool} …]` (`:loaded?` = `(= "loaded" (get-in m
   [:status :value]))`); keep `(models)` as `(mapv :id (models-full))`.
5. **Doctor** check 5/6 becomes: endpoint reachable; **both** pins ∈ ids
   (on mismatch list available ids); additionally `ui/note` when the
   `:fast` pin is not currently loaded: `note: :fast model <id> is cold —
   routing will be slow until llama-swap keeps a small model resident`.
   (Infra prerequisite, not code: the fig lineup is all 27B+ today; the
   implementation must work when `:fast` = `:main`.)

**Verify:**
```sh
./h doctor                              # green; may print the cold-fast note
./h nonexistent-thing 2>&1 | head -3    # router line shows the :fast model label
bb -e "(require '[h.llm :as l]) (prn (take 3 (l/models-full)))"
```

**Commit:** `feat(m3): model tiering — :fast/:main roles, warmth-aware doctor`

---

### M4 — demote the agent: `forge` helper

**Goal:** the pi write-and-verify workflow leaves core scaffold and becomes
a shipped helper. Core keeps deterministic stubs only.

**Files:** `src/h/scaffold.clj`, `src/h/dispatch.clj`,
`src/h/helpers/forge.clj` (new), `README.md`, `AGENTS.md`.

1. **Scaffold**: delete `agent-prompt` and the `:agent?` branch;
   `new-helper` signature becomes `[name description & {:keys [root]}]`.
   The stub it writes now includes a commented-out `cli` skeleton (three
   lines, `;;`-prefixed) so new helpers see the M2 contract.
2. **Dispatch `new-cmd`**: `--agent` present → `ui/warn "h new --agent has
   moved: use `h forge NAME \"description\"`"`, return 2.
3. **New helper `src/h/helpers/forge.clj`** —
   docstring: `"have pi write and REPL-verify a new helper"`.
   ```clojure
   (def cli {:args->opts [:name]})
   (defn main [{:keys [name args]}] …)   ; args = description words
   ```
   Behavior: validate name via the same regex scaffold uses; refuse if the
   target file exists; build the prompt (moved verbatim from the old
   `scaffold/agent-prompt` — repo conventions incl. the M2 `cli` contract,
   target path, description, the clj-nrepl-eval verify loop, "then run
   `./h <name>`"); run `(llm/ask-pi prompt :dir (str (config/home-path)))`
   streaming; report `ui/ok`/`ui/warn` + exit code exactly as the old
   agent branch did.
4. **Doctor** pi check is now always green-or-informational: pi on PATH →
   `✓ pi on PATH (…)`; missing → `✓ pi not on PATH (only forge needs it)`.
   It can no longer fail the doctor.
5. **README/AGENTS.md**: `h new` = stub; `h forge` = agent-written.

**Verify:**
```sh
./h new --agent x 2>&1 | grep -q forge && echo redirect-ok
./h new m4-stub "stub check" && grep -q ";; (def cli" src/h/helpers/m4_stub.clj && rm src/h/helpers/m4_stub.clj
./h ls | grep -q forge
./h forge 2>&1 ; test $? -eq 2          # usage without name
./h doctor                              # pi line green either way
```
(Do not run a full `./h forge` round trip in CI-style verification — it
invokes pi for minutes. One manual run is required before calling M4 done.)

**Commit:** `feat(m4): forge helper — agent workflow out of core`

---

### M5 — TUI MVP: the command center

**Goal:** bare `h` on a tty opens a full-screen palette; typing filters
helpers; Enter runs; free text that matches nothing is translated to a
command by the `:fast` model and **confirmed before running**. Status strip
shows endpoint + model warmth.

**Dep (sanctioned):** add to `bb.edn`:
```edn
:deps {io.github.timokramer/charm.clj
       {:git/url "https://github.com/TimoKramer/charm.clj"
        :git/sha "359394a3c2ce6399b695d242179bb576e736728b"}}
```
(Verified: this sha loads on bb 1.13.219; entry ns `charm.program`
(`run`, `cmd`, `quit-cmd`), messages `charm.message` (`key-match?`),
styling `charm.style.core`, components under `charm.components.*`.)

**Files:** `bb.edn`, `src/h/tui.clj` (new), `src/h/dispatch.clj`,
`src/h/llm.clj`, `README.md`, `install.sh` (add `bb prepare` line).

1. **Protocol.** `(h.tui/start!)` runs the charm program and returns
   either `nil` (user quit) or a vector of argv words to execute.
   `h.dispatch/main` nil-cmd case becomes:
   ```clojure
   nil (if (and (ui/tty? :stdout) (ui/tty? :stdin))
         (if-let [argv ((requiring-resolve 'h.tui/start!))]
           (main argv)          ; run OUTSIDE the TUI (normal streaming)
           0)
         (usage @catalog))
   ```
   `h -h`/`--help` always prints classic usage. Load `h.tui` only in this
   branch (requiring-resolve) so piped invocations never pay the dep.
2. **`h.llm/translate`** (new): `(translate catalog text)` →
   `{:argv ["scribe" "notes.txt"] :confidence 0.9 :reason "…"}` or nil.
   Same shape as `route` (`:tier :fast`, EDN-only reply, fence/think
   stripping, `parse-edn-map`), system prompt additionally includes each
   helper's options (from `:cli`) and demands
   `{:argv [<words>] :confidence <0..1> :reason "<≤12 words>"}`.
3. **`h.tui` model** (single ns, target ≤ ~200 lines):
   ```clojure
   {:catalog cat, :input "", :selected 0,
    :status :checking            ; :checking | :up | :down
    :models []                   ; from llm/models-full
    :pending nil                 ; {:argv [...] :reason "..."} awaiting confirm
    :translating? false
    :result nil}                 ; set → quit; start! returns it
   ```
   - **init cmd**: async `program/cmd` fetching `(llm/models-full)` →
     `{:type :models :data …}` (`:status` `:up`/`:down`).
   - **update**: printable char → append to `:input`, reset `:selected`;
     `backspace` trims; `up`/`down`/`ctrl+p`/`ctrl+n` move `:selected`
     over the filtered list; `esc` clears input/pending, or quits when
     both empty; `q` quits only when `:input` is empty; `enter`:
     - `:pending` set → `:result` = pending argv, quit.
     - filtered list non-empty → result = `[(:name selected-entry)]`, quit.
     - else (free text, no match) → `:translating? true` + async cmd
       calling `translate`; its msg either sets `:pending` (confidence ≥
       `:router :min-confidence`) or flashes the reason in the status
       line.
   - **filter**: case-insensitive substring over `name` + `doc`.
   - **view** (plain string; style via `charm.style.core`):
     line 1 header `‹name› ‹version›`; line 2 prompt `❯ <input>`; then the
     filtered helper table (selected row inverted, doc dimmed); if
     `:pending` — confirmation bar `run: h <argv…>  (enter to run, esc to
     cancel)`; last line status strip: `● up · fast:<id>(warm|cold) ·
     main:<id>(warm|cold)` or `○ llm down` or `… checking`, plus
     `:translating?` indicator.
4. **install.sh**: after the symlink, run `(cd "$root" && bb prepare)` to
   warm the git dep (ignore failure with a warning — offline install still
   works for non-TUI paths).

**Verify:**
```sh
bb prepare && bb -e "(require '[h.tui]) (println :tui-loads)"
./h | cat                                # piped → classic usage, no TUI
bb -e "(require '[h.llm :as l] '[h.registry :as r] '[h.config :as c])
       (prn (l/translate (r/catalog (c/home-path)) \"write down that i fixed the router\"))"
```
Manual checklist (real terminal, required): bare `h` opens; typing filters;
Enter on `scribe` exits TUI and runs it; free text → translation → confirm
bar → enter runs / esc cancels; `q` quits; status strip populates.

**Commit:** `feat(m5): TUI command center — palette, NL prompt, status strip`

---

### M6 — shell completions

**Goal:** `h completions zsh|bash` prints a sourceable script; a hidden
builtin serves candidates dynamically from the catalog + cli specs.

**Files:** `src/h/dispatch.clj`, `README.md`.

1. **Hidden builtin** `__complete`: `h __complete <word-index> <words…>`
   prints one candidate per line, no styling ever.
   - completing word 1 → all helper names + `ls help new doctor forge
     completions --version` (forge is a helper; it comes from the catalog
     — do not hardcode helper names).
   - completing word ≥ 2 and word 1 is a helper with a `:cli` spec →
     the spec's option flags (`--show` `--list` …).
   - anything else → nothing, exit 0. Never touches the network.
2. **`completions` builtin**: `h completions zsh` prints (with the
   identity `:name` substituted for `h` throughout — a renamed clone must
   emit its own name):
   ```zsh
   _h() {
     local -a reply
     reply=(${(f)"$(h __complete $CURRENT ${words[@]:1} 2>/dev/null)"})
     compadd -a reply
   }
   compdef _h h
   ```
   `h completions bash`:
   ```bash
   _h() {
     COMPREPLY=($(h __complete $COMP_CWORD "${COMP_WORDS[@]:1}" 2>/dev/null))
   }
   complete -F _h h
   ```
   Unknown shell → `ui/warn` + exit 2.

**Verify:**
```sh
./h __complete 1 "" | sort | grep -qx scribe && echo names-ok
./h __complete 2 scribe "" | grep -qx -- --show && echo opts-ok
./h completions zsh | grep -q compdef && ./h completions bash | grep -q complete
./h completions fish ; test $? -eq 2
```

**Commit:** `feat(m6): shell completions from catalog + cli specs`

---

### M7 — miss → draft

**Goal:** when the router declines but the intent is clear, offer to draft
a stub (LLM-direct, `:main` tier — no pi, no tools).

**Files:** `src/h/dispatch.clj`, `src/h/llm.clj`, `src/h/scaffold.clj`.

1. **`h.llm/draft-helper`** (new): `(draft-helper text)` → `{:name
   "kebab-name" :doc "one line" :cli {…literal…}}` or nil (same EDN-reply
   pattern as `route`/`translate`; `:tier :main`).
2. In `route-or-hint`'s decline branch, when `(ui/tty? :stdin)` and
   `(ui/tty? :stderr)`: after the reason line, prompt on stderr
   `draft src/h/helpers/<name>.clj for this? [y/N] ` (read one stdin
   line). `y` → `scaffold/new-helper` extended with an optional `:cli`
   opt that, when given, writes the literal `(def cli …)` into the stub
   instead of the commented skeleton. Print created path; exit 1 still
   (the original command did not run). Non-tty or `n` → current behavior
   exactly.

**Verify:**
```sh
echo n | ./h summarize-my-week 2>&1 | grep -qi "draft" && echo prompt-ok
./h summarize-my-week </dev/null 2>&1; test $? -eq 1     # non-tty: no prompt, no file
ls src/h/helpers/ | grep -v summarize                     # nothing was created
```

**Commit:** `feat(m7): draft-on-miss — LLM-proposed stubs, confirmed on tty`

---

### M8 — run history + TUI chat

**Goal:** every dispatch is remembered; the TUI gains a history pane and an
inline chat view.

**Files:** `src/h/dispatch.clj`, `src/h/tui.clj`, `.gitignore`,
`README.md`.

1. **History.** `run-helper` appends one EDN line to
   `<home>/.h-history.edn` (gitignore it): `{:ts "<java.time Instant
   ISO>" :argv [<name> & args] :exit code :ms elapsed}`. Failure to write
   is silently ignored (history is best-effort). The on-fail doctor's
   prompt gains the last 3 history lines as extra context.
2. **TUI history pane**: `tab` cycles views `:palette → :history → :chat`.
   History = last 50 entries, newest first, `✓/✗ argv duration ago`;
   `enter` on an entry pre-fills the palette input with its argv.
3. **TUI chat**: prompt line sends to `(llm/ask-direct text :tier :main)`
   via an async `program/cmd` (full answer, no token streaming inside the
   TUI — the CLI `h ask` remains the streaming path); Q/A pairs render in
   a `charm.components.viewport` scrollback; `esc` returns to palette.

**Verify:**
```sh
./h scribe /tmp/h-test/j.txt "m8" && tail -1 .h-history.edn | grep -q ':exit 0'
grep -q h-history .gitignore
bb -e "(require '[h.tui] :reload) (println :still-loads)"
```
Manual: tab cycles panes; history enter pre-fills; chat answers.

**Commit:** `feat(m8): run history + TUI history/chat panes`

---

## 6. Regression block (run after EVERY milestone)

```sh
./h --version && ./h ls
./h scribe /tmp/h-test/j.txt "regress" && ./h scribe /tmp/h-test/j.txt --show 3
./h scr /tmp/h-test/j.txt "prefix" 2>&1 | grep -q "did you mean"
./h doctor
./h ls | cat -v | grep -c $'\x1b'   # → 0
bb -e "(require '[h.dispatch :as d]) (prn (d/main [\"ls\"]))"   # REPL-safe, → 0
```
Plus: every `src/h/**.clj` must `(require … :reload)` cleanly in the nREPL
with zero output (no load-time side effects). If the LLM endpoint is down,
LLM lines must show graceful-degradation messages — that is a PASS; note it
in the commit.
