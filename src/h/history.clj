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
