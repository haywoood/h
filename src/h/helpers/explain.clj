(ns h.helpers.explain
  "explain a file in plain terms — pi reads it off disk (the exemplar pi-wrapper helper)"
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [h.llm :as llm]
            [h.ui :as ui]))

;; The exemplar: a memorable name hiding a pi invocation.
;; The four moving parts every pi-wrapper helper has —
;;   1. the ns docstring above: what `h ls` and the LLM router recall it by
;;   2. a cli spec: argv → named opts, derived --help for free
;;   3. a prompt template: versioned here as code, not retyped in a terminal
;;   4. llm/ask-pi: the pi binary, flags, and stdin fussiness live in
;;      config + h.llm, never here
;; Point pi AT files (it reads them with its own tools) instead of inlining
;; their contents — that is what makes this an agent wrapper, not a prompt.

(def cli {:args->opts [:file]
          :spec {:file {:desc "file to explain"}
                 :audience {:desc "who the explanation is for"
                            :default "a busy developer new to this repo"
                            :alias :a}}})

(defn- prompt [file audience question]
  (str "Read the file " file " with your read tool.\n\n"
       "Explain it to " audience ": what it is, what it is for, and the one "
       "non-obvious thing a reader would miss. Be concrete and brief — "
       "under 200 words, no headings.\n"
       (when question (str "\nFocus on: " question "\n"))))

(defn main [{:keys [file audience args]}]
  (cond
    (nil? file)
    (do (ui/warn "usage: h explain FILE [question…] [-a AUDIENCE]") 2)

    (not (fs/exists? file))
    (do (ui/warn (str file ": no such file")) 2)

    :else
    (llm/ask-pi (prompt (str (fs/canonicalize file)) audience
                        (when (seq args) (str/join " " args)))
                :dir (str (fs/parent (fs/canonicalize file))))))
