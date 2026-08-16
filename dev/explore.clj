(ns explore
  "A guided REPL tour of the h codebase. Not on the classpath — nothing loads
  this; it is a scratchpad you evaluate form by form from Emacs.

  Setup:
    1. nREPL is already running (port in .nrepl-port; else: bb nrepl-server 1667)
    2. Doom: M-x cider-connect-clj → localhost → CIDER reads .nrepl-port itself
    3. Eval the ns form below (C-c C-c / SPC m e d on it), then walk the
       comment blocks with C-c C-e (eval form before point) — top to bottom.

  Two tricks used throughout:
    - (#'some.ns/private-fn …) — a var call bypasses defn- privacy, so you can
      poke at internals without editing the source.
    - (require '[h.foo :as foo] :reload) — after you edit a source file, this
      picks up the change without restarting anything."
  (:require [clojure.string :as str]
            [h.config :as config]
            [h.dispatch :as dispatch]
            [h.history :as history]
            [h.io :as io]
            [h.llm :as llm]
            [h.registry :as registry]
            [h.ui :as ui]))

;; ---------------------------------------------------------------- 1. config
;; The only ns that knows about $H_HOME and config.edn.

(comment
  (config/home-path)                       ; where am I? (cached in an atom)
  (config/load-config)                     ; defaults ← config.edn, deep-merged
  config/defaults                          ; what you get with no config.edn

  ;; *config* is the test seam: bind it and every downstream ns sees your
  ;; fake config. This is how SPEC-FIX verified the dead-endpoint path.
  (binding [config/*config* (assoc-in (config/load-config)
                                      [:llm :url] "http://127.0.0.1:1")]
    (get-in (config/load-config) [:llm :url]))

  (config/problems (config/load-config))   ; → [] means valid
  (config/problems {})                     ; → every rule, fired at once
  )

;; -------------------------------------------------------------- 2. registry
;; Scans src/h/helpers/*.clj with edamame (reads code as data — the files are
;; NOT loaded, so a broken helper can't take down `h ls`).

(comment
  (def cat (registry/catalog (config/home-path)))
  (map :name (:helpers cat))
  (registry/find cat "scribe")             ; note :cli — parsed from source
  (registry/menu-entry (first (:helpers cat)))  ; what the LLM router sees

  ;; fuzzy-match backs "did you mean …" — prefix first, then levenshtein
  (registry/fuzzy-match cat "scr")
  (registry/fuzzy-match cat "sribe")
  (registry/fuzzy-match cat "zzz")
  )

;; -------------------------------------------------------------------- 3. ui
;; All styling honors tty-ness per stream — in the REPL you may get bare text.

(comment
  (ui/tty? :stdout)                        ; false under nREPL — that's why
  (println (ui/cyan "cyan?"))              ; this prints unstyled
  ;; force styling regardless (only ANSI codes appear in a plain buffer;
  ;; in vterm they render):
  (with-redefs [ui/color? (constantly true)]
    (println (ui/cyan "now with SGR codes")))

  (println (ui/table [["a" "left column sizes itself"] ["bb" "see?"]]))
  (ui/duration 61234)
  (ui/with-spinner "thinking very hard" (Thread/sleep 1500) :done)
  )

;; -------------------------------------------------------------------- 4. io
;; The only ns that spawns processes. Also home of two workhorses:

(comment
  (io/levenshtein "scribe" "sribe")        ; powers fuzzy-match

  ;; tee: how dispatch captures a failing helper's output for the doctor
  ;; WITHOUT breaking live streaming. A PrintWriter feeds a pipe; a pump
  ;; thread copies to the real target AND a ring-buffer StringBuilder.
  (let [sb (StringBuilder.)
        {:keys [writer done!]} (io/tee *out* sb 20)]
    (.write writer "hello from the tee\n")
    (done!)
    (str sb))                              ; ≤ 20 chars retained — tail wins

  (io/run ["echo"] ["hi"] :capture true)
  )

;; --------------------------------------------------------------- 5. history
;; One EDN line per dispatch; never throws, by contract.

(comment
  (history/recent 5)
  (history/append! ["explore" "repl"] 0 42)   ; you are now in your own history
  (last (history/recent 5))
  )

;; -------------------------------------------------------------------- 6. llm
;; The only ns that networks. Everything degrades to nil + a warning.  [LIVE]

(comment
  (llm/models-full)                        ; GET /v1/models — cheap, try first
  ;; each of these is one real completion against fig:
  (llm/ask-direct "one haiku about parentheses" :tier :fast)
  (llm/route (registry/catalog (config/home-path)) "jot down that I fixed it")
  (llm/translate (registry/catalog (config/home-path)) "show my journal")

  ;; the graceful-degradation path, no network needed:
  (binding [config/*config* (assoc-in (config/load-config)
                                      [:llm :url] "http://127.0.0.1:1")]
    (llm/ask-direct "anyone home?"))       ; → nil + warning, never throws
  )

;; --------------------------------------------------------------- 7. dispatch
;; main's 1-arity is REPL-safe: returns the exit code, never System/exit.

(comment
  (dispatch/main ["ls"])
  (dispatch/main ["--version"])
  (dispatch/main ["scribe" "/tmp/h-test/j.txt" "written from the repl"])
  (dispatch/main ["scr" "/tmp/h-test/j.txt" "--show" "3"])  ; watch the did-you-mean

  ;; private internals via the var trick:
  (#'dispatch/version->vec "1.13.219")
  (#'dispatch/helpers-table (registry/catalog (config/home-path)))
  )

;; -------------------------------------------------------------------- 8. tui
;; Elm architecture: update is (state, msg) → [state cmd]; view is state → str.
;; Both are PURE — you can drive the whole TUI here with no terminal at all.

(comment
  (require '[h.tui])
  (def s0 (#'h.tui/initial-state))
  (keys s0)

  ;; type "sc" one key at a time, exactly as charm would deliver it:
  (def s1 (first (#'h.tui/update s0 {:type :key :key "s"})))
  (def s2 (first (#'h.tui/update s1 {:type :key :key "c"})))
  (:input s2)
  (map :name (#'h.tui/filtered s2))        ; the palette list, already filtered

  ;; render any state as the string charm would paint (in a vterm buffer the
  ;; ANSI even displays):
  (println (#'h.tui/view s2))
  (println (#'h.tui/view (assoc s2 :view :history
                                 :history (history/recent 10))))

  ;; the m8 bug class, made visible: update must NEVER return nil.
  ;; Every message × every view → [state cmd]:
  (for [v [:palette :history :chat]
        m [{:type :key :key :enter} {:type :key :key :tab} {:type :models :data nil}]]
    (vector? (#'h.tui/update (assoc s0 :view v) m)))
  )

;; ------------------------------------------------------- 9. hands dirty now
;; The edit-reload loop you'll actually live in:

(comment
  ;; 1. edit src/h/helpers/explain.clj — change the template's word budget
  ;; 2. reload just that ns:
  (require '[h.helpers.explain :as explain] :reload)
  ;; 3. call main directly with the parsed-opts shape dispatch would hand it:
  (explain/main {:file "src/h/history.clj" :audience "a poet" :args []})
  ;; …or go through the full ladder (cli parsing, tee, history, doctor):
  (dispatch/main ["explain" "src/h/history.clj"])

  ;; Ideas to try from here:
  ;; - break a helper on purpose, run it via dispatch/main, watch the
  ;;   on-fail doctor diagnose it (needs the endpoint up)
  ;; - add a :spec entry to scribe's cli map, :reload, and see it appear in
  ;;   (dispatch/main ["scribe" "--help"]) — derived help is free
  ;; - bind config/*config* to :router :mode :off and feel route-or-hint
  ;;   go deterministic
  )
