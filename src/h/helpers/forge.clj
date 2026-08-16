(ns h.helpers.forge
  "have pi write and REPL-verify a new helper"
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [h.config :as config]
            [h.llm :as llm]
            [h.ui :as ui]))

(def cli {:args->opts [:name]})

;; built (not a regex literal) so edamame can parse this file for the catalog
(def ^:private name-re (re-pattern "[a-z0-9][a-z0-9/_-]*"))

(defn- ->ns-sym [name]
  (symbol (str "h.helpers." (str/replace name "/" "."))))

(defn- ->file [root name]
  (fs/path root "src" "h" "helpers" (str (str/replace name "-" "_") ".clj")))

(defn- usage []
  (binding [*out* *err*]
    (println "usage: h forge NAME [description…]")
    (println "       pi writes the helper and verifies it via the live nREPL"))
  2)

(defn- prompt [name ns-sym rel description hname]
  (str "Implement the helper `" name "` for this repo.\n\n"
       "Write the file " rel " containing:\n"
       "- (ns " ns-sym " \"" description "\") — the ns docstring is what `"
       hname " ls` and the LLM router see, keep it one line\n"
       "- an optional (def cli <literal-map>) CLI spec (babashka.cli) — see the "
       "helper contract in AGENTS.md; when present, main receives the parsed opts map\n"
       "- (defn main [args] …) returning an int exit code (0 = success)\n\n"
       "It should: " description "\n\n"
       "Follow AGENTS.md: use the h.io / h.llm / h.ui APIs where they fit, then "
       "VERIFY by eval against the live nREPL with clj-nrepl-eval (require the ns "
       "with :reload, call main with representative args, iterate on real errors "
       "until it returns 0), and finally run `./h " name " …` from the repo root "
       "to confirm the end-to-end behavior."))

(defn main [{:keys [name args]}]
  (let [root (config/home-path)
        hname (:name (config/identity))]
    (cond
      (nil? name) (usage)
      (not (re-matches name-re name))
      (do (ui/warn (str "invalid helper name: " name
                        "  (want [a-z0-9/_-]+, no leading dash)"))
          2)
      :else
      (let [ns-sym (->ns-sym name)
            file (->file root name)
            rel (str (fs/relativize root file))
            description (if (seq args)
                          (str/join " " args)
                          (str "TODO: describe " name))]
        (if (fs/exists? file)
          (do (ui/warn (str rel " already exists — refusing to overwrite"))
              1)
          (do (ui/note (str hname ": handing " rel " to pi (writes, then verifies via nREPL)"))
              (let [code (llm/ask-pi (prompt name ns-sym rel description hname)
                                     :dir (str root))]
                (if (and (zero? code) (fs/exists? file))
                  (do (ui/ok (str "created " rel " (pi-verified)")) 0)
                  (do (ui/warn (str "pi did not finish cleanly (exit " code ")"
                                    (when-not (fs/exists? file) " — file not created")))
                      (max code 1))))))))))
