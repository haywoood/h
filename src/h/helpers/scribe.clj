(ns h.helpers.scribe
  "append timestamped entries to a journal or log file"
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [h.ui :as ui])
  (:import (java.time ZoneId ZoneOffset ZonedDateTime)
           (java.time.format DateTimeFormatter)))

(def cli
  {:spec {:show {:desc "tail the last N lines (default 20)"}
          :list {:desc "list a directory, newest first" :coerce :boolean}}
   :args->opts [:file]
   :restrict [:show :list :file]})

(def ^:private stamp-fmt (DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss"))

(defn- now-utc []
  (.format stamp-fmt (ZonedDateTime/now ZoneOffset/UTC)))

(defn- usage []
  (binding [*out* *err*]
    (println "usage: h scribe FILE [text…]      append an entry (stdin when no text)")
    (println "       h scribe FILE --show [N]   tail the last N lines (default 20)")
    (println "       h scribe DIR  --list       list files, newest first"))
  2)

(defn- tail-file [file n]
  (if (fs/regular-file? file)
    (do (doseq [line (take-last n (fs/read-all-lines file))]
          (println line))
        0)
    (do (ui/warn (str file ": no such file")) 1)))

(defn- list-dir [dir]
  (if (fs/directory? dir)
    (let [fmt (DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm")
          mtime (fn [f] (.toInstant (fs/last-modified-time f)))]
      (println
       (ui/table (for [f (sort-by mtime #(compare %2 %1) (fs/list-dir dir))]
                   [(ui/dim (.format fmt (.atZone (mtime f) (ZoneId/systemDefault))))
                    (fs/file-name f)])))
      0)
    (do (ui/warn (str dir ": not a directory")) 1)))

(defn- append [file words]
  (let [text (if (seq words)
               (str/join " " words)
               (str/trim-newline (slurp *in*)))]
    (if (str/blank? text)
      (usage)
      (do (when-let [parent (fs/parent file)]
            (fs/create-dirs parent))
          (spit (str file) (str "(" (now-utc) ") " text "\n") :append true)
          (ui/note (str "→ " file))
          0))))

(defn main [{:keys [file show list args]}]
  (cond
    (nil? file) (usage)
    show (tail-file file (if (true? show) 20 show))
    list (list-dir file)
    :else (append file args)))
