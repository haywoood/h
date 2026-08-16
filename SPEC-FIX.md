# SPEC-FIX — repair m7/m8

Post-implementation review found defects in the last two commits (`ce5f1f9`
m7, `b6c8cfa` m8). This file prescribes the repair as two milestones, same
rules as SPEC-CORE: read SPEC-CORE §1 (invariants) and §4 (gotchas) first;
implement **in order**, one commit per milestone, exact instructions, run
each **Verify** block plus the SPEC-CORE §6 regression block before
committing. Where this file gives literal code, use it literally.

What is broken (verified against the live code):

- **m7** — `h.dispatch/route-or-hint` defines a correct `try-draft` closure
  but the endpoint-down branch (where `llm/route` returned nil) contains a
  hand-duplicated copy of it with the else-arm dropped: when `draft-helper`
  also returns nil (it will — the endpoint is down), the function returns
  **nil**, which reaches `(System/exit nil)` → NPE stack trace, violating
  invariant 2. The branch also spends a second doomed network wait calling
  `draft-helper` against a dead endpoint.
- **m8** — the TUI is dead. `handle-key`'s `(= :palette view)` cond clause
  captures every non-tab key but only handles ctrl-c/q, so typing, enter,
  esc, arrows and backspace all return **nil**; charm destructures
  `[new-state cmd]` from that nil, the state becomes nil, the next render
  crashes. The init `{:type :history …}` message has no handler in `update`
  — same nil-state crash seconds after startup even with no keypress.
  The history/chat panes named in the commit message were never rendered:
  `view` ignores `:view` entirely.

---

## F1 — dispatch: no draft on a dead endpoint, never return nil

**Files:** `src/h/dispatch.clj`, `src/h/helpers/forge.clj`, `AGENTS.md`.

1. In `route-or-hint`, delete the entire duplicated draft block in the
   `if-let` else-branch (the one that starts `(do (ui/warn (str (hname)
   ": no helper called " name)) …` after `(llm/route catalog query)`
   returns nil) and replace it with a plain `(no-match!)` call. Drafting
   happens **only** in the router-declined branch via the existing
   `try-draft` closure — when the endpoint is down there is nothing to
   draft with. The tail of the function must read exactly:
   ```clojure
   (if (not= :llm (get-in cfg [:router :mode]))
     (no-match!)
     (if-let [{:keys [helper confidence reason]}
              (llm/route catalog query)]
       (if (and helper
                (>= confidence (get-in cfg [:router :min-confidence]))
                (registry/find catalog helper))
         (do (ui/note (str (hname) ": → " helper " (" reason ")"))
             (run-helper (registry/find catalog helper) rest-args cfg))
         (try-draft reason))
       (no-match!)))
   ```
   Do not modify `try-draft` itself — it is correct.

2. In `run-helper`, the on-fail doctor must skip usage errors: change the
   trigger from `(when (and (pos? code) tee?) …)` to
   `(when (and (pos? code) (not= 2 code) tee?) …)`. Exit 2 is the repo's
   usage-error convention (scribe/forge/new/cli-parse all return 2); the
   derived help already printed — an LLM diagnosis of a typo'd flag is
   noise and a wasted round trip.

3. In `h.helpers.forge/main`, `(or (str/join " " args) …)` is a dead
   branch — `str/join` never returns nil. Replace the `description`
   binding with:
   ```clojure
   description (if (seq args)
                 (str/join " " args)
                 (str "TODO: describe " name))
   ```

4. **AGENTS.md**: in the helper-contract section add one line: helpers
   return `2` for usage errors; the on-fail doctor skips exit 2.

**Verify:**
```sh
bb -e "(require '[h.config :as c] '[h.dispatch :as d])
       (binding [c/*config* (assoc-in (c/load-config) [:llm :url] \"http://127.0.0.1:1\")]
         (prn (d/main [\"frobnicate\"])))"
# → warns (llm unavailable / no helper called), prints 1 — an integer, never nil
./h scribe /tmp/h-test/j.txt --bogus 2>&1 | grep -c diagnosing   # → 0 (exit 2 skips doctor)
./h scribe /tmp/h-test/nope.txt --show 2>&1 | grep -c "h: doctor"  # → 1 (exit 1 still diagnosed; needs endpoint up)
```

**Commit:** `fix(m7): route-or-hint — no draft on a dead endpoint, usage errors skip the doctor`

---

## F2 — TUI: view-aware keys, history/chat panes that actually render

**Goal:** restore the working m5 palette behavior, handle every message,
and deliver the m8 panes for real. Amendment to SPEC-CORE M8: the chat
scrollback is a plain `take-last` of rendered lines, **not**
`charm.components.viewport` — simpler and sufficient; `h ask` remains the
streaming path.

**Hard invariant for this milestone:** `update` (and every helper it
delegates to) returns `[state cmd]` for **every** input — every cond in
this ns ends with `:else [state nil]`. The Verify block asserts this
mechanically.

**Files:** `src/h/history.clj` (new), `src/h/dispatch.clj`,
`src/h/tui.clj`.

1. **New ns `h.history`** — both dispatch and tui currently carry private
   copies of the history read/write code (dispatch also leaks a reader).
   Create exactly:
   ```clojure
   (ns h.history
     "Best-effort run history: one EDN line per dispatch in <home>/.h-history.edn.
     Reads and writes never throw — history must not break dispatch."
     (:require [clojure.edn :as edn]
               [clojure.java.io :as jio]
               [h.config :as config]))

   (defn- path [] (str (config/home-path) "/.h-history.edn"))

   (defn append! [argv exit ms]
     (try
       (spit (path)
             (str (pr-str {:ts (str (java.time.Instant/now))
                           :argv (vec argv) :exit exit :ms ms}) "\n")
             :append true)
       (catch Exception _)))

   (defn recent
     "Last n entries, oldest → newest; [] when missing or unreadable."
     [n]
     (try
       (if (.exists (java.io.File. (path)))
         (with-open [r (jio/reader (path))]
           (->> (line-seq r)
                (keep #(try (edn/read-string %) (catch Exception _ nil)))
                (take-last n)
                vec))
         [])
       (catch Exception _ [])))
   ```
   In `h.dispatch`: delete `history-path`, `append-history!`,
   `last-history`; require `[h.history :as history]`; call
   `(history/append! …)` and `(history/recent 3)` at the same call sites.
   In `h.tui`: delete `history-path` and `read-history`; require
   `[h.history :as history]`.

2. **`h.tui` state**: add `:chat-waiting? false` to `initial-state`
   (keep the existing `:view :palette`, `:history []`, `:chat []`,
   `:chat-input ""`). Also require `[h.ui :as ui]` (for `ui/duration`).

3. **Rewrite the update side** of `h.tui` exactly as follows. `update`
   dispatches messages; `handle-key` dispatches ctrl-c/tab then per-view
   handlers. The m5 palette handler comes back verbatim as `palette-key`.
   ```clojure
   (defn- update [state m]
     (cond
       (= :window-size (:type m))
       [(assoc state :width (:width m) :height (:height m)) nil]

       (= :models (:type m))
       [(assoc state :models (or (:data m) [])
               :status (if (:data m) :up :down)) nil]

       (= :history (:type m))
       [(assoc state :history (or (:data m) [])) nil]

       (= :translated (:type m))
       (let [t (:data m)
             ok (and t (>= (:confidence t) (min-confidence)))]
         [(-> state
              (assoc :translating? false)
              (assoc :pending (when ok {:argv (:argv t) :reason (:reason t)}))
              (assoc :flash (when-not ok
                              (or (when (seq (:reason t)) (:reason t))
                                  "no confident match"))))
          nil])

       (= :chat-answer (:type m))
       [(-> state
            (assoc :chat (conj (:chat state)
                               {:q (:q m) :a (or (:data m) "(llm unavailable)")}))
            (assoc :chat-waiting? false))
        nil]

       :else (handle-key state m)))

   (defn- handle-key [state m]
     (let [key (:key m)]
       (cond
         (and (= "c" key) (:ctrl m)) [state program/quit-cmd]
         (= :tab key) [(assoc state
                              :view (case (:view state)
                                      :palette :history
                                      :history :chat
                                      :chat :palette
                                      :palette)
                              :selected 0) nil]
         :else (case (:view state)
                 :history (history-key state m)
                 :chat (chat-key state m)
                 (palette-key state m)))))
   ```
   (`handle-key` is used before definition order-wise — order the defns
   `palette-key`, `history-key`, `chat-key`, `handle-key`, `update`.)

   `palette-key` is the m5 `handle-key` body unchanged (q-on-empty-input
   quits; esc cancels pending → clears input → quits; enter runs
   pending → selection → translate cmd; up/down/ctrl-p/ctrl-n move;
   backspace trims; printable/space appends), minus the ctrl-c clause
   (handled above), ending with `:else [state nil]`. Recover it from
   `git show 251e773:src/h/tui.clj` if needed.

   ```clojure
   (defn- history-key [state m]
     (let [key (:key m)
           n (count (:history state))]
       (cond
         (= :escape key) [(assoc state :view :palette) nil]
         (and (string? key) (= "q" key) (not (:ctrl m)) (not (:alt m)))
         [state program/quit-cmd]
         (or (= :up key) (and (string? key) (= "p" key) (:ctrl m)))
         [(move state -1 n) nil]
         (or (= :down key) (and (string? key) (= "n" key) (:ctrl m)))
         [(move state 1 n) nil]
         (and (= :enter key) (pos? n))
         (let [entry (nth (:history state) (min (:selected state) (dec n)))]
           [(assoc state :view :palette
                   :input (str/join " " (map str (:argv entry)))
                   :selected 0) nil])
         :else [state nil])))

   (defn- chat-key [state m]
     (let [key (:key m)]
       (cond
         (= :escape key) [(assoc state :view :palette) nil]
         (= :backspace key)
         [(assoc state :chat-input
                 (let [s (:chat-input state)]
                   (if (empty? s) "" (subs s 0 (dec (count s)))))) nil]
         (and (= :enter key)
              (not (str/blank? (:chat-input state)))
              (not (:chat-waiting? state)))
         (let [q (:chat-input state)]
           [(assoc state :chat-input "" :chat-waiting? true)
            (program/cmd (fn [] {:type :chat-answer :q q
                                 :data (llm/ask-direct q :tier :main
                                                       :no-spinner true)}))])
         (or (string? key) (= :space key))
         (if (or (:ctrl m) (:alt m))
           [state nil]
           [(assoc state :chat-input
                   (str (:chat-input state) (if (string? key) key " "))) nil])
         :else [state nil])))
   ```
   Note: in the chat view a bare `q` must type a "q" — only history and
   the empty-input palette treat `q` as quit.

4. **Rewrite the view side.** Rename the existing `view` body to
   `palette-view` (unchanged) and add:
   ```clojure
   (defn- ago [ts]
     (try
       (let [d (max 0 (- (.getEpochSecond (java.time.Instant/now))
                         (.getEpochSecond (java.time.Instant/parse ts))))]
         (cond (< d 60) (str d "s ago")
               (< d 3600) (str (quot d 60) "m ago")
               (< d 86400) (str (quot d 3600) "h ago")
               :else (str (quot d 86400) "d ago")))
       (catch Exception _ "")))

   (defn- history-view [{:keys [name version history height] :as s}]
     (let [n (count history)
           ordered (vec (reverse history))          ; newest first
           rows (if (zero? n)
                  [(st/styled "(no runs yet)" :faint true)]
                  (mapv (fn [i]
                          (let [{:keys [argv exit ms ts]} (nth ordered i)
                                line (str (if (zero? exit) "✓" "✗") " "
                                          (str/join " " (map str argv))
                                          "  " (ui/duration ms)
                                          "  " (ago ts))]
                            (if (= i (min (:selected s) (dec n)))
                              (st/styled line :reverse true)
                              line)))
                        (range n)))
           head [(st/styled (str name " " version " · history"
                                 "  (enter: prefill · esc: palette · tab: cycle)")
                            :bold true)
                 ""]
           body (concat head rows)
           pad (max 0 (- height (count body) 1))]
       (str/join "\n" (concat body (repeat pad "") [(status-line s)]))))

   (defn- chat-view [{:keys [name version height chat chat-input chat-waiting?] :as s}]
     (let [qa (mapcat (fn [{:keys [q a]}]
                        (concat [(st/styled (str "❯ " q) :bold true)]
                                (str/split-lines (str a))
                                [""]))
                      chat)
           head [(st/styled (str name " " version " · chat"
                                 "  (esc: palette · tab: cycle)")
                            :bold true)
                 ""]
           input-line (str "❯ " (st/styled chat-input :bold true)
                           (when chat-waiting?
                             (st/styled "  · thinking…" :faint true)))
           avail (max 1 (- height (count head) 3))
           body (concat head (take-last avail qa) [input-line])
           pad (max 0 (- height (count body) 1))]
       (str/join "\n" (concat body (repeat pad "") [(status-line s)]))))

   (defn- view [s]
     (case (:view s)
       :history (history-view s)
       :chat (chat-view s)
       (palette-view s)))
   ```
   `history-view` uses the same `:selected`/`move` machinery as the
   palette; because `history-key` moves over `(count (:history state))`
   and the pane shows newest-first, the enter handler must index the
   **same ordering the view shows** — so in `history-key`, replace
   `(nth (:history state) …)` with `(nth (vec (reverse (:history state))) …)`.

5. **`start!` wiring** — keep both init cmds
   (`{:type :models …}`, `{:type :history :data (history/recent 50)}`)
   and add a belt-and-braces guard so a future nil can never kill the
   program:
   ```clojure
   :update (fn [state m] (or (update state m) [state nil]))
   ```

**Verify:**
```sh
bb -e '
(require (quote [h.tui]))
(in-ns (quote h.tui))
(let [s0 (initial-state)
      msgs [{:type :key :key "s"} {:type :key :key :escape} {:type :key :key :enter}
            {:type :key :key :up} {:type :key :key :down} {:type :key :key :backspace}
            {:type :key :key :tab} {:type :key :key "q"} {:type :key :key :space}
            {:type :models :data nil} {:type :history :data []}
            {:type :window-size :width 80 :height 24}
            {:type :translated :data nil} {:type :chat-answer :q "x" :data "y"}]]
  (doseq [v [:palette :history :chat] m msgs]
    (let [r (update (assoc s0 :view v) m)]
      (assert (and (vector? r) (map? (first r)))
              (str "update returned non-vector for " m " in " v))))
  (assert (= "s" (:input (first (update s0 {:type :key :key "s"})))))
  (assert (= :history (:view (first (update s0 {:type :key :key :tab})))))
  (assert (= 1 (count (:history (first (update s0 {:type :history :data [{}]}))))))
  (let [h [{:argv ["scribe" "x"] :exit 0 :ms 5 :ts "2026-08-15T00:00:00Z"}]
        [s] (update (assoc s0 :view :history :history h) {:type :key :key :enter})]
    (assert (= :palette (:view s)))
    (assert (= "scribe x" (:input s))))
  (let [[s] (update (assoc s0 :view :chat) {:type :key :key "q"})]
    (assert (= "q" (:chat-input s))))          ; q types in chat, does not quit
  (doseq [v [:palette :history :chat]]         ; every view renders as a string
    (assert (string? (view (assoc s0 :view v)))))
  (println :tui-unit-ok))'
./h scribe /tmp/h-test/j.txt "f2" && tail -1 .h-history.edn | grep -q ':exit 0'
bb -e "(require '[h.history :as hh]) (prn (count (hh/recent 3)))"
./h | cat   # piped → classic usage, no TUI
```
Manual checklist (real terminal, **required — do not commit without it**):
bare `h` opens and survives its first seconds (the history message);
typing filters; enter on `scribe` runs it; tab cycles
palette → history → chat → palette; history shows runs newest-first,
enter pre-fills the palette input; chat: type a question, enter, answer
renders, `q` types a letter, esc returns to palette; `q` from the empty
palette quits.

**Commit:** `fix(m8): TUI — view-aware keys, history/chat panes render, h.history ns`
