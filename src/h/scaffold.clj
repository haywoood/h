(ns h.scaffold
  "h new — scaffold a helper: a stub by default, or written and REPL-verified
  by pi with --agent."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [h.config :as config]
            [h.llm :as llm]
            [h.ui :as ui]))

(defn- ->ns-sym [name]
  (symbol (str "h.helpers." (str/replace name "/" "."))))

(defn- ->file [root name]
  (fs/path root "src" "h" "helpers" (str (str/replace name "-" "_") ".clj")))

(defn- stub [ns-sym name description]
  (str "(ns " ns-sym "\n"
       "  " (pr-str (or description (str "TODO: describe " name))) ")\n"
       "\n"
       "(defn main [args]\n"
       "  (binding [*out* *err*]\n"
       "    (println \"TODO: implement " name "\")\n"
       "    (println \"args:\" (pr-str args)))\n"
       "  1)\n"))

(defn- agent-prompt [name ns-sym rel description hname]
  (str "Implement the helper `" name "` for this repo.\n\n"
       "Write the file " rel " containing:\n"
       "- (ns " ns-sym " \"" description "\") — the ns docstring is what `"
       hname " ls` and the LLM router see, keep it one line\n"
       "- (defn main [args] …) returning an int exit code (0 = success)\n\n"
       "It should: " description "\n\n"
       "Follow AGENTS.md: use the h.io / h.llm / h.ui APIs where they fit, then "
       "VERIFY by eval against the live nREPL with clj-nrepl-eval (require the ns "
       "with :reload, call main with representative args, iterate on real errors "
       "until it returns 0), and finally run `./h " name " …` from the repo root "
       "to confirm the end-to-end behavior."))

(defn new-helper
  "Create src/h/helpers/<name>.clj (or hand the job to pi with :agent? true).
  Never overwrites. Returns an exit code."
  [name description & {:keys [agent? root]}]
  (let [root (or root (config/home-path))
        hname (:name (config/identity))]
    (if-not (re-matches #"[a-z0-9][a-z0-9/_-]*" (str name))
      (do (ui/warn (str "invalid helper name: " name
                        "  (want [a-z0-9/_-]+, no leading dash)"))
          2)
      (let [ns-sym (->ns-sym name)
            file (->file root name)
            rel (str (fs/relativize root file))]
        (if (fs/exists? file)
          (do (ui/warn (str rel " already exists — refusing to overwrite"))
              1)
          (if agent?
            (do (ui/note (str hname ": handing " rel " to pi (writes, then verifies via nREPL)"))
                (let [code (llm/ask-pi (agent-prompt name ns-sym rel description hname)
                                       :dir (str root))]
                  (if (and (zero? code) (fs/exists? file))
                    (do (ui/ok (str "created " rel " (pi-verified)")) 0)
                    (do (ui/warn (str "pi did not finish cleanly (exit " code ")"
                                      (when-not (fs/exists? file) " — file not created")))
                        (max code 1)))))
            (do (fs/create-dirs (fs/parent file))
                (spit (str file) (stub ns-sym name description))
                (ui/ok (str "created " rel))
                (ui/note (str "try: " hname " " name "   (then edit " rel ")"))
                0)))))))
