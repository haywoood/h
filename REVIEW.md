# REVIEW — `h` spec: infrastructure & organization (working doc)

> **STATUS (2026-08-15): DECIDED & APPLIED.** bb-native accepted; bb upgraded
> to **v1.13.219** (old 1.12.218 kept at `~/.local/bin/bb-1.12.218.bak`);
> `SPEC.md` rewritten per §6 of this doc. Key deltas from the first pass:
> - **Zero external deps.** `babashka.http-client` (dash) is *built into the
>   native bb* — verified on 1.13.219 with an end-to-end chat completion.
>   The `org.babashka/http-client`, `org.babashka/json`, `babashka/fs`,
>   `babashka/process` entries in `~/.m2` are library-era legacy for our
>   purposes; `bb.edn` ships **no `:deps` at all**.
> - **cheshire convention:** string keys by default; keyword keys via the
>   classic varargs `(json/parse-string body keyword)` (verified; the map
>   form `{:key-fn keyword}` is broken in the built-in wrapper).
> - **1.13 task runner:** `:tasks` in `bb.edn` was NOT honored in
>   1.13.218/1.13.219 as tested ("No tasks found") — out of scope for `h`
>   either way.
> - Hook port from `petra-pi-clojure-mcp-kit` adopted as
>   `.pi/extensions/clj-hooks.ts` (post-edit `clj-paren-repair` + re-read
>   note); spec'd in SPEC §5.8.

Scrutiny pass focused on the infrastructure abstraction and repo organization —
deliberately not on the dispatch command surface. Everything marked **verified**
was tested on this machine (bb v1.12.218, fig:8080, 2026-08-15).

## 0. TL;DR

1. **The spec was written against classic bb. This machine runs babashka
   v1.12.218 — a native Substrate-VM build with a different surface.**
   Three spec-level consequences, all verified:
   - `bb --deps` **does not exist** → §9 `bin/h` as written cannot work.
   - `deps.edn` is **not auto-loaded** → `bb.edn` is the project file
     (`:paths`, `:deps`, `:tasks`, `:min-bb-version`).
   - The "must load under both bb AND the clojure CLI" constraint is what
     forces the heaviest deps (clj-http, cheshire, clojure pin) — and it is
     no longer required, because bb ships its own REPL + nREPL server and
     CIDER isn't even installed on this machine.
2. **The ecosystem covers the whole infra stack.** cheshire is built in;
   `org.babashka/http-client` (community, already in `~/.m2`) is the right
   HTTP layer and was verified end-to-end against fig:8080 — with one
   non-obvious gotcha: **requests must pin `:version :http1.1`** (wire-verified
   h2c-upgrade bug, §3.3).
3. **Replication story:** the only per-environment surface should be
   `config.edn` (+ helper files). Add `h doctor` and make identity/version
   config-driven, and "duplicate for work" becomes: clone → `./install.sh hw`
   → `hw doctor` → green.

**Decision (resolved): bb-native.** `bb repl` + `bb nrepl-server` carry the
REPL-first requirement; the dual-runtime constraint is dropped.

## 1. What's actually on this machine (verified)

| Thing | Fact |
|---|---|
| bb | **v1.13.219** (upgraded from v1.12.218, whose binary was a clean upstream tag build; backup at `~/.local/bin/bb-1.12.218.bak`). Native Substrate-VM binary (no bb.jar). `bb --help` shows `-cp/--classpath`, `-Sdeps`, `--config`, `--deps-root`, `-m/--main`, `-x/--exec`, `tasks`/`run`, `repl`, `socket-repl`, `nrepl-server`, `clojure`, `uberscript`, `uberjar`, `prepare`, `describe`, `doc`. **No `--deps` flag.** |
| `bb describe` features | csv, java-nio, java-time, xml, httpkit-client, core-match, hiccup, test-check, selmer, logging, priority-map all `true`; jdbc/sqlite/spec-alpha `false` (pods can add JVM features later via bb.edn `:pods`) |
| bb.edn | `:deps` verified working; script-adjacent bb.edn respected from any cwd **through a symlink**; `*bb-config*` does not exist; no `user`-ns aliases (no `json`/`io`/`shell` shortcuts — explicit requires only) |
| `bb repl` | works, respects `bb.edn :paths` (required `src/h/*.clj` ns from it) |
| `bb nrepl-server` | starts, binds 127.0.0.1:1667 (verified) — CIDER (or any nREPL client) can connect |
| `bb -m` | works; the entry var must be named `-main` (verified) |
| fig:8080 | reachable; serves **9 models** (gemma-4-31b*, gpt-oss-120b, muse-glimmer-30b, qwen3.6-27b*, **qwen3.8-27b-fp8** (loaded), …). Spec's model id still valid, but the lineup has clearly drifted since the spec was written — good argument for `/v1/models` as truth + config as pin |
| pi / node | `pi` on PATH (nvm node v22.23.1) |
| CIDER | **not installed.** Emacs is a Doom source checkout with no CIDER module configured. The spec's `cider-jack-in` requirement is currently aspirational |
| `~/.m2` cache | contains `org.babashka/http-client 0.1.8`, `org.babashka/json 0.1.1`, `org.babashka/cli 0.6.43`, `babashka/fs 0.3.17`, `babashka/process 0.4.14`, `org.clojure/data.json 2.4.0`, `expound 0.9.0`, `fipp`, `selmer`, `timbre` — prior exploration in exactly this direction. **Legacy for our purposes:** these libraries' namespaces are what the native bb now bundles (verified the built-in `babashka.http-client` etc.), so none of them are needed in `bb.edn` |

## 2. Where the spec diverges from the verified environment

| Spec section | Problem | Fix |
|---|---|---|
| §9 `bin/h` | `exec bb --deps "$root/deps.edn" …` — flag doesn't exist in v1.12.218 | Delete the bash shim entirely. Repo-root file `h` with `#!/usr/bin/env bb` shebang (3 lines, same body as `h.bb`). Verified: runs from any cwd, through a PATH symlink, with script-adjacent `bb.edn` resolving `:paths` |
| §3/§4 `deps.edn` | not auto-loaded by this build | Replace with `bb.edn`: `{:paths ["src"] :min-bb-version "1.12.218" :deps {org.babashka/http-client {:mvn/version "0.1.8"}}}` |
| §1 hard req "cider-jack-in at repo root" | CIDER not installed; clojure-CLI jack-in would need the full JVM Clojure toolchain just for a REPL | Re-state REPL-first as bb-native: `bb repl` (verified) / `bb nrepl-server` + CIDER later (server verified). "All logic in `src/`, require-able with zero side effects" stays — that's the actual requirement |
| §4 clj-http + cheshire deps | cheshire is **built in** (`cheshire.core`, verified); clj-http drags http-kit, whose sync `get` is broken in this image (§3.3) | `bb.edn :deps` gets only `org.babashka/http-client` |
| §5.2 `(run …)` | hand-rolled ProcessBuilder | thin wrapper over built-in `babashka.process` (`:inherit` / `:capture` / env / dir); keep a tee-ring-buffer option for the on-fail doctor (last ~4KB **in memory** instead of `/tmp/h-<pid>.log`) |
| §5.2 `(home-path)` via `-J-Dh.root` property | the property injection dies with the bash shim | `*file*` (set when `h` runs as a script) → `java.io.File/getCanonicalFile` (verified; `*file*` is the symlink path, so canonicalize explicitly) → verify `helpers/` marker → fallback `$H_HOME` → walk up from `user.dir` (REPL/`bb -m` case) |
| §5.6 `h --version` → `h 0.1.0` | hardcoded identity in dispatch = duplication-hostile | identity `{:name "h" :version "0.1.0"}` in `config.edn`; a work clone says `hw 0.1.0` |
| §12 verification | `clojure -M -e …` lines require the clojure CLI runtime | `bb -m` / `bb -e` equivalents (verified mechanics); add `h doctor` |

## 3. Ecosystem inventory — what the community has

### 3.1 Built into this bb (zero deps) — verified by require

- **process/fs/cli/infra:** `babashka.process`, `babashka.fs`, `babashka.cli`
  (arg parsing + usage generation), `babashka.wait`, `babashka.deps`
  (`add-deps` at runtime), `babashka.classpath`
- **data:** `cheshire.core` (JSON — **string keys by default**),
  `clojure.data.csv`, `clojure.data.xml`, `cognitect.transit`,
  `core.rrb-vector` (transit's)
- **text/templates:** `hiccup.core`, `hiccup2.core`, `selmer.parser`,
  `nextjournal.markdown`, `rewrite-clj.*`, `edamame.core`
- **logic/testing:** `clojure.core.match`, `clojure.test.check`, `clojure.test`
- **concurrency/logging:** `clojure.core.async` (go→thread), `taoensso.timbre`,
  `clojure.tools.logging`
- **web:** `org.httpkit.client`/`server` (present, but see gotcha below),
  `java.net.http` (JDK client, present), Jsoup, JLine
- **java.time, java.nio** (feature flags verified)

### 3.2 Community libs (bb-compatible; already cached in `~/.m2`)

| lib | namespace | role for `h` |
|---|---|---|
| `org.babashka/http-client` 0.1.8 | `babashka.http-client` | **the LLM HTTP layer.** `java.net.http`-based, synchronous, `:timeout`, client-level `:connect-timeout`, `:version :http1.1`, gzip/form interceptors. Verified end-to-end against fig |
| `org.babashka/json` 0.1.1 | `babashka.json` | JSON backend abstraction (auto-selects data.json/cheshire/charred/jsonista). Optional — built-in cheshire suffices |
| `org.babashka/cli` 0.6.43 | `babashka.cli` | also built in; for per-helper flag parsing + auto usage (`scribe --show/-list`, `ask --agent`) — the global dispatcher stays bespoke (it's the product), helper-level flags can be standardized |
| `expound` 0.9.0 | `expound` | cached; candidate for config validation in `h doctor` |
| not cached, bb-compatible, worth knowing | `medley` (pure-Clojure utils), `thheller/shellwords` (command-line splitting — useful for `:pi :cmd` + args) | |

### 3.3 Gotcha, wire-verified: HTTP in this image

- http-kit's sync `http/get` returns an unresolved "deadlock guard" promise —
  effectively unusable for synchronous calls in this build.
- Raw `java.net.http` (and therefore `babashka.http-client`) negotiates an
  **h2c upgrade** (`Connection: Upgrade, HTTP2-Settings` + `Upgrade: h2c`) on
  the first request. uvicorn/h11 servers treat the body as part of the upgrade
  handshake → llama-swap answers `400 "body: Field required, input: None"`
  even though `Content-Length` and the body are on the wire (captured).
  curl works because it never upgrades.
- **Fix:** pin HTTP/1.1. With `babashka.http-client`:
  `(:version :http1.1)` on the request (or `:client` built with the
  `HTTP_1_1` version). Verified: `/v1/models` 200 + chat completion 200
  (`qwen3.8-27b-fp8` answered "ok").
- This belongs in the spec as a hard rule for `h.llm` — it will bite anyone
  duplicating the setup against another uvicorn-based router.

### 3.4 Agent tooling: `clojure-mcp-light` (bhauman) — verified

"This is not an MCP" — it's three CLI tools for LLM coding assistants that
work with Clojure, installed via `bbin` (which is already on this machine):

- `clj-nrepl-eval` — stateful nREPL eval from the shell: `clj-nrepl-eval -p
  <port> "<code>"`, `--discover-ports`, `--timeout`. **Auto-repairs delimiter
  errors before eval** (edamame + parinferish/parinfer-rust). Persistent
  sessions per target (ns state survives between calls).
- `clj-paren-repair-claude-hook` — Pre/PostToolUse hooks for Claude Code /
  Codex (zero-token paren fix on Write/Edit). **pi has no Claude-style hook
  system, but the port exists:** `petra-pi-clojure-mcp-kit` (cloned to
  `~/petra-pi-clojure-mcp-kit`) ships `global/extensions/clj-hooks.ts`, a
  **pi extension** that ports the hook behavior.
- `clj-paren-repair` — on-demand fixer: `clj-paren-repair <files…>`; **
  repairs delimiters AND auto-formats with cljfmt** (verified: fixed a
  dropped `)` on a `defn`, file then loads in bb).

Install (machine-level, once per machine — **both tools**; the hook needs
the on-demand repairer):
```sh
bbin install https://github.com/bhauman/clojure-mcp-light.git --tag v0.2.2 \
  --as clj-nrepl-eval --main-opts '["-m" "clojure-mcp-light.nrepl-eval"]'
bbin install https://github.com/bhauman/clojure-mcp-light.git --tag v0.2.2 \
  --as clj-paren-repair --main-opts '["-m" "clojure-mcp-light.paren-repair"]'
```
Requires bb ≥ 1.12.212 (we have 1.12.218 ✓). parinferish auto-downloaded on
first use; parinfer-rust optional.

**Verified on this machine, full loop:**
1. `bb nrepl-server localhost:1669` (built-in) started from a dir with
   `bb.edn {:paths ["src"]}` + `src/h/hello.clj`
2. `clj-nrepl-eval --discover-ports` from that cwd → `localhost:1669 (bb)` —
   discovered via lsof scan (its grep explicitly matches `babashka|bb`),
   env-type detected as `bb`, project-dir matched to cwd. Also reads
   `./.nrepl-port` if present (more deterministic — prefer it).
3. `clj-nrepl-eval -p 1669 "(+ 1 2 3"` → `=> 6` (broken paren repaired)
4. `clj-nrepl-eval -p 1669 "(require '[h.hello :as h]) (h/main [\"from-agent\"]))"`
   → printed + `=> 0` — a live eval against our `:paths` classpath.

**The pi hook (port from the petra kit) — adopted, required.**
`petra-pi-clojure-mcp-kit/global/extensions/clj-hooks.ts` is a pi extension
(pi docs verified: project extensions auto-discover from `.pi/extensions/*.ts`,
loaded via jiti, no compile step, hot-reloadable with `/reload`). It does
three things; for `h` we take the third, keep the others optional:

1. **Shadow-compile blocks** (bash + `clojure_eval`): petra-specific
   (shadow watch always running there). Not applicable to `h` — drop, or keep
   as a config-gated block list (h-specific candidates: none for v0.1).
2. **Steer `.clj[sc]` edits to `clojure_edit`** (form-anchored MCP edit tool
   from the full `clojure -Tmcp` server, immune to reformat drift): only
   active if that MCP server is registered. `h` v0.1 runs the light stack —
   skip; revisit if `--agent` scaffolding starts fighting exact-text edits.
3. **Post-edit repair loop (the essential part):** on successful
   `edit`/`write` of a `.clj[sc]` file, run `clj-paren-repair <file>`
   (zero tokens, outside LLM invocation), diff before/after, and if the
   formatter changed the file, **append a note to the tool result**: "cljfmt
   reformatted after your write — re-read before your next edit, do not
   reuse oldText from memory." This kills both the Paren Edit Death Loop
   *and* the oldText-desync loop it causes. Port to `h/.pi/extensions/
   clj-hooks.ts` (slimmed: item 3 only).

README's pro tip, adopted: hooks cover Edit/Write, but the agent may edit via
bash (sed/awk) — so `AGENTS.md` also carries the escape-hatch instruction:
"On unbalanced delimiters, run `clj-paren-repair <file>`; never hand-fix."

**Cross-validation of the HTTP/1.1 finding (§3.3):** the petra kit's
`lc-http1-shim` AOT-compiles an `lcshim.Http1ClientBuilderFactory` and injects
it via `JAVA_TOOL_OPTIONS` so langchain4j's MCP HTTP client speaks HTTP/1.1 —
the *same disease* (HTTP/2/h2 negotiation breaking plain-HTTP servers),
different runtime. `:version :http1.1` as a hard spec rule is confirmed the
right call.

Note: the petra kit's full stack is `clojure -Tmcp start :port 7888` (the
complete clojure-mcp server: `clojure_eval`, `clojure_edit`,
`clojure_edit_replace_sexp`, `read_file`) — heavier than `h` needs for v0.1
(JVM boot per session; petra solved that with a shared gateway in
`mcp.shared.json`). Keep the light stack: `bb nrepl-server` +
`clj-nrepl-eval` + `clj-paren-repair` + the pi extension.

**Why it matters for `h`:** it closes the `h new --agent` loop. pi already
auto-loads `AGENTS.md` from cwd + parent dirs (verified in pi docs), and
`--agent` runs pi with cwd = repo root — so the repo ships an `AGENTS.md`
that (a) states the two-file rule + `h.io`/`h.llm` API + `main [args] → int`
contract, and (b) tells pi to *verify* every generated helper by eval against
the live nREPL: `clj-nrepl-eval -p <port> "(require '[h.helpers.foo :as f]
:reload) (f/main [...])"`, iterating on real errors until clean. The current
spec's `--agent` ("write the implementation, then run it") becomes a
deterministic write→eval→fix loop instead of faith.

Port convention: start with `bb nrepl-server <port> & echo <port> >
.nrepl-port` (port file ∈ `.gitignore`); lsof discovery is the fallback.

### 3.5 Node

- `bb.node` (classic bb's Node interop) is **absent** from this native build
  (verified MISS). Node stays a **subprocess** boundary — which is exactly
  how the spec already treats `pi` (`h.util/run`). That seam is right; keep it.
- `nbb` (Node-flavored bb sibling) exists in the ecosystem; not relevant here.
- `nextjournal.markdown` (JS-origin) *is* built in if any helper ever wants
  markdown processing without shelling out.

## 4. Proposed infrastructure shape

```
h.dispatch   CLI parsing + dispatch algorithm; the only ns that knows argv
  ├─ h.registry   catalog from helpers/*.bb (recursive), find, fuzzy-match
  ├─ h.scaffold   h new (writes the two files; --agent → h.llm/ask-pi)
  ├─ h.llm        backends (http-direct, pi-subprocess), route, doctor, help
  ├─ h.config     load/merge/validate config.edn; $H_HOME; identity/version; home-path
  └─ h.io         run (over babashka.process, :tee ring buffer), fs, levenshtein, read-truncated
helpers/*.bb            thin executable shims (line 1 = ;; doc) — also directly runnable
src/h/helpers/*.clj     impls, ns h.helpers.<dotted>, (defn main [args] …) → int
```

Rules (write these into the spec):

- One-way deps: `dispatch → {registry, scaffold, llm, config, io}`;
  `scaffold → {io, llm}`; `llm → {config, io}`; `registry → io`;
  helpers may use `config/io/llm`, never `dispatch/registry/scaffold`.
- Only `h.io` touches processes/files. Only `h.llm` touches the network.
  Only `h.config` knows `$H_HOME` / `config.edn` / identity.
- No load-time side effects anywhere (unchanged from spec §5).
- Entry: repo-root `h` (`#!/usr/bin/env bb`, 3 lines) + `bb.edn`.
  `install.sh [name]` = one `ln -sfn "$PWD/h" ~/.local/bin/<name>`
  (+ optional `bb prepare` to warm the dep cache) + PATH warning.
  `name` defaults to `h`; `./install.sh hw` is the work-machine story.

### Why not the tempting alternatives

- **bb.edn `:tasks`** (the built-in task runner, with task deps + parallel):
  tasks run *inside* bb with fixed syntax. `h` needs per-helper process
  isolation, a dynamic catalog, fuzzy+LLM routing, and per-helper arg
  surfaces. The bespoke dispatcher is the product; don't fight the runtime.
- **clj-http**: heavier than the problem; http-kit broken here anyway.
- **`bb.node`/nbb**: absent/irrelevant; `pi` is correctly a subprocess.
- **Dropping to zero deps** (hand-rolled `java.net.http` calls, ~15 lines):
  possible, but the cached community lib is battle-tested (timeouts, gzip,
  redirects) and the `:http1.1` pin is one keyword. Keep the one dep.

## 5. Duplication story (home / work / elsewhere)

- The repo *is* the template. Per-environment delta: **`config.edn` only**
  (+ whatever helper files). Everything else byte-identical.
- `./install.sh hw` → second command coexists (`h` home, `hw` work).
- `h doctor` (new builtin — small, high value):
  1. bb version ≥ `:min-bb-version`
  2. config loads + validates (expound optional)
  3. `helpers/` present, catalog non-empty, shims well-formed (line-1 `;;`)
  4. `:pi :cmd` executable on PATH (if pi backend configured)
  5. LLM endpoint reachable; **configured model ∈ `/v1/models`** — if not,
     list what is available (this is the drift tripwire; verified today that
     the lineup already changed once)
  → green = "new machine / work clone done". README's portability section
  becomes: clone → install.sh → doctor.
- Model id: keep the spec's "prefer `/v1/models`" rule, and make it
  operational via doctor + `h ask` fallback message showing available ids.

## 6. Suggested SPEC.md edits (if bb-native is accepted)

1. §1: restate REPL-first bb-native (require-able in `bb repl`/any nREPL
   client); drop clojure-CLI/cider-jack-in hard requirement (move to README
   as the Emacs recipe once CIDER is installed). Agent side: `bb nrepl-server`
   + `clj-nrepl-eval` (machine-level, §3.4).
2. §2: update environment facts (native bb; `bb describe` features; fig model
   list is dynamic — table shows a snapshot, `/v1/models` is truth).
3. §3: layout — `deps.edn`→`bb.edn`; `h.bb`→`h` (shebang, root); drop `bin/`;
   add `AGENTS.md` (pi project instructions: two-file rule, ns contract,
   `h.io`/`h.llm` API, verify-via-`clj-nrepl-eval` loop, `clj-paren-repair`
   escape hatch) and `.pi/extensions/clj-hooks.ts` (ported pi hook: post-edit
   `clj-paren-repair` + cljfmt + re-read note on `.clj[sc]`; petra's shadow
   blocks / clojure_edit steering dropped for v0.1).
4. §4: exact `bb.edn`; note http-client is the sole external dep and why.
5. §5.2: split `h.util` → `h.config` + `h.io`; `run` over `babashka.process`
   with in-memory tee; `home-path` via canonicalized `*file*` → `$H_HOME` →
   user.dir walk.
6. §5.4: `ask-direct` via `babashka.http-client` **with `:version :http1.1`
   (required — cite the h2c gotcha)**, cheshire (string keys, state the
   convention), timeouts as before.
7. §5.6: `--version` from config identity; add `doctor` builtin (spec the
   checks + output shape); keep dispatch algorithm as-is.
   §5.5 `--agent` scaffold: pi prompt now mandates the eval-verify loop
   (`clj-nrepl-eval` against the live nREPL, `:reload`, iterate until
   `main` exits 0; no unverified code).
8. §8: `config.edn` gains `:identity {:name "h" :version "0.1.0"}`.
9. §9: `install.sh [name]` — symlink + `bb prepare`; no bash shim.
10. §11: README REPL section → `bb repl` / `bb nrepl-server` (CIDER via
    nREPL, once installed); portability = clone → install → doctor; "new
    machine needs" list gains bb ≥ 1.12.212, `bbin`, and the two
    `bbin install` lines (`clj-nrepl-eval`, `clj-paren-repair`).
11. §12: replace `clojure -M -e` lines with `bb -m`/`bb -e`; add `h doctor`;
    keep LLM cold-start note.

## 7. Open decisions

1. ~~bb-native vs dual runtime~~ **resolved: bb-native** (§0).
2. Directly-executable shims (`#!/usr/bin/env bb` in `helpers/*.bb`)?
   Cheap, nice; registry/dispatcher unaffected.
3. `h doctor` in v0.1 scope? Recommendation: yes (it's the replication UX).
4. `config.edn` stays a separate file (user-editable runtime config) vs
   folding runtime config into `bb.edn` (project wiring). Recommendation:
   keep separate — `bb.edn` is machine-adjacent, `config.edn` is the
   per-environment surface that gets overridden via `$H_HOME`.
5. Pin `org.babashka/http-client` 0.1.8 (cached, verified) vs zero-deps
   hand-rolled `java.net.http`. Recommendation: the lib.
6. Agent verification loop for `h new --agent`: nREPL + `clj-nrepl-eval`
   (verified, §3.4) — recommendation: yes, with repo-shipped `AGENTS.md`
   teaching pi the convention. `clj-nrepl-eval` is a machine-level install
   (goes in README "what a new machine needs", alongside bb + pi), so the
   "only `config.edn` differs" duplication rule stays intact.
