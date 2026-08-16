(ns h.dispatch
  "CLI parsing and the dispatch ladder. The only namespace that knows argv.
  Deterministic paths (builtins, exact/prefix/levenshtein matches) never touch
  the network; the LLM router only runs when nothing local matched."
  (:require [babashka.cli :as bcli]
            [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [h.config :as config]
            [h.io :as hio]
            [h.llm :as llm]
            [h.registry :as registry]
            [h.scaffold :as scaffold]
            [h.ui :as ui]))

(defn- hname [] (:name (config/identity)))

(defn- cli-error? [e]
  (= :org.babashka/cli (get (ex-data e) :type)))

(defn- derived-help
  "Derived usage for a helper with a declared cli spec: name — doc, blank
  line, formatted option table."
  [entry cli-spec]
  (str (:name entry) " — " (or (:doc entry) "")
       "\n\n" (bcli/format-opts cli-spec)))

;; ---------------------------------------------------------------- rendering

(defn- helpers-table [catalog]
  (if-let [helpers (seq (:helpers catalog))]
    (ui/table (for [{:keys [name doc]} helpers]
                [(str "  " (ui/cyan name))
                 (if (str/blank? doc) (ui/dim "(no doc)") doc)]))
    (str "  " (ui/dim (str "(none yet — try: " (hname) " new my-helper \"what it does\")")))))

(defn- usage [catalog]
  (let [{:keys [name version]} (config/identity)]
    (println (str (ui/bold name) " " version
                  (ui/dim " — personal helper dispatcher")))
    (println)
    (println (str "usage: " name " <helper|builtin> [args…]"))
    (println)
    (println (ui/bold "builtins"))
    (println (ui/table
              [["  ls" "list helpers"]
               ["  help [query]" "explain which helper fits a request (LLM)"]
               ["  new NAME [desc…]" "scaffold a helper stub (deterministic)"]
               ["  doctor" "environment self-check"]
               ["  --version" "print name and version"]]))
    (println)
    (println (ui/bold "helpers"))
    (println (helpers-table catalog))
    0))

;; ------------------------------------------------------------ history

(defn- history-path [] (str (config/home-path) "/.h-history.edn"))

(defn- append-history! [argv exit ms]
  (try
    (let [f (history-path)
          line (pr-str {:ts (str (java.time.Instant/now))
                        :argv (vec argv)
                        :exit exit
                        :ms ms})]
      (spit f (str line "\n") :append true))
    (catch Exception _)))

(defn- last-history [n]
  (try
    (let [f (history-path)]
      (when (.exists (java.io.File. f))
        (->> (line-seq (clojure.java.io/reader f))
             (keep #(try (clojure.edn/read-string %) (catch Exception _ nil)))
             (take-last n)
             vec)))
    (catch Exception _ [])))

;; ------------------------------------------------------------ running one

(defn- run-helper
  "Load the helper ns, call its main in-process; tee output for the on-fail
  doctor when :on-fail is :suggest. When the helper declares (def cli
  <literal-map>), argv is parsed with babashka.cli, `--help`/`-h` prints
  derived help, and main receives the parsed opts map (leftover positionals
  under :args); without a cli spec main gets the raw vector.
  Returns the helper's exit code."
  [entry args cfg]
  (if-let [main-fn (try (requiring-resolve (symbol (str (:ns entry)) "main"))
                        (catch Exception e
                          (ui/warn (str "failed to load " (:file entry) ": " (ex-message e)))
                          nil))]
    (let [cli-spec (some-> (resolve (symbol (str (:ns entry)) "cli")) deref)
          invoke
          (if cli-spec
            (fn []
              (if (some #{"--help" "-h"} args)
                (do (println (derived-help entry cli-spec)) 0)
                (try
                  (let [{:keys [opts args]} (bcli/parse-args args cli-spec)]
                    (let [r (main-fn (assoc opts :args (vec args)))]
                      (if (integer? r) r 0)))
                  (catch Exception e
                    (if (cli-error? e)
                      (do (ui/warn (ex-message e))
                          (binding [*out* *err*]
                            (println (derived-help entry cli-spec)))
                          2)
                      (throw e))))))
            (fn []
              (let [r (main-fn args)]
                (if (integer? r) r 0))))
          tee? (= :suggest (:on-fail cfg))
          sb (StringBuilder.)
          {out-w :writer out-done! :done!} (when tee? (hio/tee *out* sb 4096))
          {err-w :writer err-done! :done!} (when tee? (hio/tee *err* sb 4096))
          t0 (System/currentTimeMillis)
          code (try
                 (if tee?
                   (binding [*out* out-w *err* err-w] (invoke))
                   (invoke))
                 (catch Throwable e
                   (ui/warn (str (:name entry) " crashed: " (ex-message e)))
                   (when (System/getenv "H_DEBUG")
                     (binding [*out* *err*] (.printStackTrace e)))
                   1)
                 (finally
                   (when tee? (out-done!) (err-done!))))
          elapsed (- (System/currentTimeMillis) t0)]
      (append-history! (cons (:name entry) args) code elapsed)
      (when (> elapsed 10000)
        (ui/note (str (:name entry) " finished in " (ui/duration elapsed)
                      " (exit " code ")")))
      (when (and (pos? code) tee?)
        (let [hist (last-history 3)
              hist-txt (when (seq hist)
                         (str "\n\nHistory (last 3):\n" (str/join "\n" (map pr-str hist))))]
          (when-let [d (llm/diagnose (str/join " " (cons (:name entry) args))
                                     (str sb (or hist-txt "")))]
            (ui/note (str (hname) ": doctor: " d)))))
      code)
    1))

;; ---------------------------------------------------------------- builtins

(defn- help-cmd [catalog query-args]
  (if (empty? query-args)
    (usage catalog)
    (let [menu (pr-str (mapv registry/menu-entry (:helpers catalog)))
          answer (llm/ask-direct
                  (str/join " " query-args)
                  :system (str "You explain which helper of the `" (hname)
                               "` CLI fits the user's request and show the exact "
                               "command to run. Available helpers:\n" menu
                               "\nIf none fits, say so. Be brief.")
                  :label "consulting the catalog")]
      (if answer
        (do (println answer) 0)
        (do (println (helpers-table catalog)) 1)))))

(defn- new-cmd [rest-args]
  (if (some #{"--agent"} rest-args)
    (do (ui/warn (str (hname) " new --agent has moved: use `" (hname)
                      " forge NAME \"description\"`"))
        2)
    (let [[name & desc] rest-args]
      (if (nil? name)
        (do (ui/warn (str "usage: " (hname) " new NAME [description…]"))
            2)
        (scaffold/new-helper name (when (seq desc) (str/join " " desc)))))))

(defn- complete-cmd
  "Hidden completion backend: `__complete <word-index> <words…>` prints one
  candidate per line — no styling, no network, always exits 0."
  [catalog [word-index & words]]
  (let [idx (try (Integer/parseInt (str word-index)) (catch Exception _ -1))]
    (cond
      (= idx 1)
      (doseq [w (concat (map :name (:helpers catalog))
                        ["ls" "help" "new" "doctor" "completions" "--version"])]
        (println w))
      (>= idx 2)
      (if-let [spec (:spec (some-> (registry/find catalog (first words)) :cli))]
        (doseq [k (keys spec)] (println (str "--" (name k))))))
    0))

(defn- completions-cmd
  "Print a sourceable shell completion script. The identity :name is
  substituted for `h` throughout, so a renamed clone emits its own name."
  [shell]
  (case shell
    "zsh" (do
            (println (str "_" (hname) "() {\n"
                          "  local -a reply\n"
                          "  reply=(${(f)\"$(" (hname) " __complete $CURRENT ${words[@]:1} 2>/dev/null)\"})\n"
                          "  compadd -a reply\n"
                          "}\n"
                          "compdef _" (hname) " " (hname)))
            0)
    "bash" (do
             (println (str "_" (hname) "() {\n"
                           "  COMPREPLY=($(" (hname) " __complete $COMP_CWORD \"${COMP_WORDS[@]:1}\" 2>/dev/null))\n"
                           "}\n"
                           "complete -F _" (hname) " " (hname)))
             0)
    (do (ui/warn (str (hname) " completions: unknown shell " (pr-str shell)
                      " (expected zsh or bash)"))
        2)))

(defn- version->vec [v]
  (mapv #(or (parse-long %) 0) (str/split (str v) #"\.")))

(defn- doctor-cmd [cfg catalog]
  (let [root (config/home-path)
        results
        [;; 1. bb version
         (let [want (:min-bb-version (edn/read-string (slurp (str (fs/path root "bb.edn")))))
               have (System/getProperty "babashka.version")
               pass (<= (compare (version->vec want) (version->vec have)) 0)]
           (if pass
             (ui/ok (str "bb " have " ≥ " want))
             (ui/fail (str "bb " have " < required " want)))
           pass)
         ;; 2. config
         (let [problems (config/problems cfg)]
           (if (empty? problems)
             (ui/ok "config.edn loads and validates")
             (ui/fail (str "config.edn: " (str/join "; " problems))))
           (empty? problems))
         ;; 3. catalog
         (let [helpers (:helpers catalog)
               undocumented (map :name (filter #(str/blank? (:doc %)) helpers))
               unloadable (remove (fn [{:keys [ns]}]
                                    (try (requiring-resolve (symbol (str ns) "main"))
                                         (catch Exception _ nil)))
                                  helpers)
               pass (and (seq helpers) (empty? undocumented) (empty? unloadable))]
           (cond
             (empty? helpers) (ui/fail "no helpers found under src/h/helpers/")
             (seq undocumented) (ui/fail (str "helpers missing ns docstrings: "
                                              (str/join ", " undocumented)))
             (seq unloadable) (ui/fail (str "helpers without a loadable main: "
                                            (str/join ", " (map :name unloadable))))
             :else (ui/ok (str (count helpers) " helpers, all documented, all load")))
           pass)
         ;; 4. pi on PATH (informational only — forge is the sole consumer)
         (let [exe (first (get-in cfg [:pi :cmd]))]
           (cond
             (nil? exe) (do (ui/ok "pi: ok (skipped — :pi :cmd unset)") true)
             (fs/which exe) (do (ui/ok (str exe " on PATH (" (fs/which exe) ")")) true)
             :else (do (ui/ok (str exe " not on PATH (only forge needs it)")) true)))
         ;; 5 + 6. endpoint reachable, both model pins present, :fast warmth
         (let [full (ui/with-spinner "checking llm endpoint" (llm/models-full))
               legacy (get-in cfg [:llm :model])
               fast (or (get-in cfg [:llm :models :fast]) legacy)
               main (or (get-in cfg [:llm :models :main]) legacy)
               ids (mapv :id full)]
           (cond
             (nil? full)
             (do (ui/fail (str "llm endpoint unreachable: " (get-in cfg [:llm :url]))) false)
             :else
             (let [missing (remove (set ids) [fast main])]
               (if (seq missing)
                 (do (ui/fail (str (str/join ", " missing) " not in /v1/models — available: "
                                   (str/join ", " ids)))
                     false)
                 (do (ui/ok (str "llm endpoint up — fast: " fast " · main: " main
                                 " (both in /v1/models)"))
                     (when-not (some #(and (= (:id %) fast) (:loaded? %)) full)
                       (ui/note (str "note: :fast model " fast " is cold — routing will be "
                                     "slow until llama-swap keeps a small model resident")))
                     true)))))]]
    (if (every? true? results) 0 1)))

;; ------------------------------------------------------------- resolution

(defn- route-or-hint [cfg catalog name rest-args]
  (let [query (str/join " " (cons name rest-args))
        no-match! (fn []
                    (ui/warn (str (hname) ": no helper called " name))
                    (ui/note (str "see `" (hname) " ls`, or `" (hname)
                                  " help \"what you want\"`"))
                    1)
        try-draft (fn [reason]
                    (ui/warn (str (hname) ": " (if (str/blank? reason) "no helper matched" reason)))
                    (ui/note (str "see `" (hname) " ls`"))
                    (if (and (ui/tty? :stdin) (ui/tty? :stderr))
                      (if-let [{:keys [name doc cli]} (llm/draft-helper query)]
                        (let [path (str "src/h/helpers/" (str/replace name "-" "_") ".clj")]
                          (binding [*out* *err*]
                            (print (str "draft " path " for this? [y/N] "))
                            (flush)
                            (let [ans (str/trim (slurp *in*))]
                              (if (= "y" (str/lower-case ans))
                                (do (scaffold/new-helper name doc :cli cli)
                                    1)
                                1))))
                        1)
                      1))]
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
        (do (ui/warn (str (hname) ": no helper called " name))
            (ui/note (str "see `" (hname) " ls`, or `" (hname)
                          " help \"what you want\"`"))
            (if (and (ui/tty? :stdin) (ui/tty? :stderr))
              (if-let [{:keys [name doc cli]} (llm/draft-helper query)]
                (let [path (str "src/h/helpers/" (str/replace name "-" "_") ".clj")]
                  (binding [*out* *err*]
                    (print (str "draft " path " for this? [y/N] "))
                    (flush)
                    (let [ans (str/trim (slurp *in*))]
                      (if (= "y" (str/lower-case ans))
                        (do (scaffold/new-helper name doc :cli cli) 1)
                        1)))))
              1))))))

(defn- dispatch-helper [cfg catalog name rest-args]
  (if-let [entry (registry/find catalog name)]
    (run-helper entry rest-args cfg)
    (let [candidates (registry/fuzzy-match catalog name)]
      (cond
        (= 1 (count candidates))
        (do (ui/note (str (hname) ": (did you mean " (first candidates) "?)"))
            (run-helper (registry/find catalog (first candidates)) rest-args cfg))

        (seq candidates)
        (do (ui/warn (str (hname) ": ambiguous — did you mean: "
                          (str/join ", " candidates) "?"))
            1)

        :else
        (route-or-hint cfg catalog name rest-args)))))

;; ------------------------------------------------------------------ entry

(defn main
  "Zero-arity (script entry) exits the process with the dispatch result.
  One-arity returns the exit code and is REPL-safe: (main [\"ls\"])."
  ([] (System/exit (main (vec (or *command-line-args* [])))))
  ([args]
   (let [cfg (config/load-config)
         catalog (delay (registry/catalog (config/home-path)))
         [cmd & rest-args] args]
     (case cmd
       nil (if (and (ui/tty? :stdout) (ui/tty? :stdin))
             (if-let [argv ((requiring-resolve 'h.tui/start!))]
               (main argv)          ; run OUTSIDE the TUI (normal streaming)
               0)
             (usage @catalog))
       ("-h" "--help") (usage @catalog)
       "--version" (do (println (str (hname) " " (:version (config/identity)))) 0)
       "ls" (do (println (helpers-table @catalog)) 0)
       "help" (help-cmd @catalog rest-args)
       "new" (new-cmd rest-args)
       "doctor" (doctor-cmd cfg @catalog)
       "__complete" (complete-cmd @catalog rest-args)
       "completions" (completions-cmd (first rest-args))
       (dispatch-helper cfg @catalog cmd (vec rest-args))))))
