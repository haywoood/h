# ECOSYSTEM — babashka shelf (surveyed 2026-08-15)

Reference list of current babashka-ecosystem artifacts relevant to `h`,
kept for manual follow-up. Items marked ⚑ corrected assumptions an earlier
spec had baked in.

## Built into our bb already (no dep, just use it)

- **`babashka.terminal`** (bb ≥ 1.12.215) — per-stream tty detection:
  `(tty? :stdout)` / `:stderr` / `:stdin`. ⚑ Better than the
  `System/console` trick (spinner can stay live on a tty stderr while
  stdout is piped). Adopted as SPEC-CORE §3.5.
- **JLine3 integration** (bb ≥ 1.12.215) — the TUI substrate; also gave
  the bb REPL multi-line editing, completion, ghost text, history.
  https://github.com/babashka/babashka/blob/master/CHANGELOG.md
- **bb.edn tasks as a CLI** (bb 1.13.219, 2026-07-27) — `:exec-fn`/`:cmd`
  task keys: automatic `--help` from docstrings + option specs, nested
  subcommands, enum-validated args, shell completions (bash/zsh/fish/
  PowerShell/Nushell). ⚑ The A-spec claim that `:tasks` "was not honored
  in 1.13.219" is false — verified working on this machine 2026-08-15.
  https://blog.michielborkent.nl/babashka-tasks-cli.html
- **babashka.cli 0.12.85** — the machinery behind the above, usable
  directly: spec-driven parsing → derived help + completions. Also ships
  as `@babashka/cli` on npm (squint/Node).
  https://blog.michielborkent.nl/babashka-cli-help-and-completions.html

## External libraries worth knowing

- **charm.clj** — Bubble Tea-style TUI (Elm init/update/view),
  bb-compatible since 1.12.215; spinner, table, progress, text-input,
  list, paginator, viewport components. Beta, active. The sanctioned TUI
  path (SPEC-CORE §3.3) — one `:deps` line.
  https://github.com/TimoKramer/charm.clj
- **bblgum** — tiny data-driven wrapper around charmbracelet/gum: instant
  pretty pickers/inputs/confirm/spin. Costs a non-JVM **binary**
  dependency (`gum`) — the expensive kind of portability.
  https://github.com/lispyclouds/bblgum
- **fulcro-tui** — JLine-based TUI wrapper (CLJ + bb).
  https://github.com/fulcrologic/fulcro-tui
- **progrock** — simple terminal progress bars.
- **aero** — environment-aware config loading (if config.edn ever needs
  profiles/tags).

## Tools & prior art

- **neil** — borkdude's deps.edn CLI; the design exemplar for a polished
  bb command-line tool. https://github.com/babashka/neil
- **bbin + Scripts wiki** — the distribution channel `h` is shaped for;
  catalog includes portal-cli, `watch` (run-on-change), http-server,
  quickblog. https://github.com/babashka/bbin/wiki/Scripts-and-Projects
- **quickblog** — static blog engine, bb-first.
- **babashka toolbox** — curated index. https://babashka.org/toolbox/

## Currents to watch

- **Cream** — experimental GraalVM-Crema native binary running *full* JVM
  Clojure (gen-class, runtime bytecode) with fast startup; a possible bb
  sibling for heavier tools.
- **Multi-runtime spread** — squint maturing fast (async/await, defrecord,
  browser nREPL); `@babashka/fs` + `@babashka/cli` on npm.
- **Babashka Conf 2026** (May 8, Amsterdam; Nolen keynote) — recordings
  on YouTube.
- **clj-kondo** — steady stream of new linters; macros-from-source hooks.
- ⚑ **No LLM/AI integration exists anywhere in the ecosystem** (checked
  borkdude's OSS updates through June 2026) — `h`'s routing/diagnosis/
  drafting layer is novel, not a reinvention. clojure-mcp-light (bhauman)
  is the only adjacent tool, and `h` already uses it.
