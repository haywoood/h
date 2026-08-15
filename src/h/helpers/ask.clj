(ns h.helpers.ask
  "ask the local model; --agent hands it to pi with tools"
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [h.config :as config]
            [h.io :as hio]
            [h.llm :as llm]
            [h.ui :as ui]))

(defn- usage []
  (binding [*out* *err*]
    (println "usage: h ask QUESTION [FILE…] [--agent]")
    (println "  FILEs are inlined as context; --agent hands the task to pi (tools on)")
    (println "  the question can also arrive on stdin"))
  2)

(defn main [args]
  (let [agent? (some #{"--agent"} args)
        [question & files] (remove #{"--agent"} args)
        question (or question
                     (when-not (ui/tty? :stdin) (str/trim (slurp *in*))))]
    (cond
      (str/blank? question) (usage)

      agent? (llm/ask-pi question)

      :else
      (let [limit (get-in (config/load-config) [:llm :context-chars])
            context (into {}
                          (keep (fn [f]
                                  (if (fs/regular-file? f)
                                    [f (hio/read-truncated f limit)]
                                    (do (ui/warn (str "skipping " f " (not a file)"))
                                        nil))))
                          files)]
        (if (llm/ask-direct question :files context :stream true)
          0
          (do (ui/warn (str (:name (config/identity)) ": llm unavailable — is "
                            (get-in (config/load-config) [:llm :url]) " reachable?"))
              1))))))
