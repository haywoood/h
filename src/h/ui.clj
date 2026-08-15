(ns h.ui
  "Terminal reporting: colors, glyphs, aligned tables, spinners, durations.
  Pure output — no processes, no network. Degrades to plain text when the
  process is not attached to a terminal or NO_COLOR is set."
  (:require [babashka.terminal :as term]
            [clojure.string :as str]))

(defn tty?
  ([] (tty? :stdout))
  ([stream] (term/tty? stream)))

(defn color?
  ([] (color? :stdout))
  ([stream] (and (tty? stream) (nil? (System/getenv "NO_COLOR")))))

(def ^:dynamic *sgr-stream*
  "Stream styled strings are destined for; sgr checks its tty-ness."
  :stdout)

(defn- sgr [code s]
  (if (color? *sgr-stream*) (str "\u001b[" code "m" s "\u001b[0m") (str s)))

(defn bold [s] (sgr 1 s))
(defn dim [s] (sgr 2 s))
(defn red [s] (sgr 31 s))
(defn green [s] (sgr 32 s))
(defn yellow [s] (sgr 33 s))
(defn cyan [s] (sgr 36 s))

(defn ok [& parts]
  (println (str (green "✓") " " (str/join " " parts))))

(defn fail [& parts]
  (println (str (red "✗") " " (str/join " " parts))))

(defn note
  "Quiet transparency line on stderr (routing decisions, timings, hints)."
  [& parts]
  (binding [*out* *err* *sgr-stream* :stderr]
    (println (dim (str/join " " parts)))))

(defn warn
  "Attention line on stderr."
  [& parts]
  (binding [*out* *err* *sgr-stream* :stderr]
    (println (yellow (str/join " " parts)))))

(defn- visible-length [s]
  (count (str/replace s #"\u001b\[[0-9;]*m" "")))

(defn- pad [s width]
  (str s (apply str (repeat (max 0 (- width (visible-length s))) " "))))

(defn table
  "Align rows (seqs of strings, ANSI-safe) into columns. Returns a string."
  [rows]
  (let [rows (mapv #(mapv str %) rows)
        widths (when (seq rows)
                 (apply mapv (fn [& col] (apply max (map visible-length col))) rows))]
    (->> rows
         (map (fn [row] (str/trimr (str/join "  " (map pad row widths)))))
         (str/join "\n"))))

(defn duration
  "Human duration from milliseconds: 340ms, 2.4s, 3m12s."
  [ms]
  (cond
    (< ms 1000) (str ms "ms")
    (< ms 60000) (format "%.1fs" (/ ms 1000.0))
    :else (let [s (quot ms 1000)]
            (str (quot s 60) "m" (format "%02d" (rem s 60)) "s"))))

(def ^:private spinner-frames "⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏")

(defn spinner-start
  "Start a spinner labelled `label` on stderr; returns an idempotent stop fn.
  Off-terminal it prints `label…` once instead (so logs stay readable)."
  [label]
  (if-not (color? :stderr)
    (do (binding [*out* *err*] (println (str label "…")))
        (fn []))
    (let [stop (volatile! false)
          t0 (System/currentTimeMillis)
          t (doto (Thread.
                   (fn []
                     (loop [i 0]
                       (when-not @stop
                         (let [secs (quot (- (System/currentTimeMillis) t0) 1000)]
                           (binding [*out* *err* *sgr-stream* :stderr]
                             (print (str "\r\u001b[2K"
                                         (cyan (str (nth spinner-frames (mod i (count spinner-frames)))))
                                         " " label
                                         (when (>= secs 3) (dim (str " " secs "s")))))
                             (flush)))
                         (Thread/sleep 80)
                         (recur (inc i))))))
              (.setDaemon true)
              (.start))]
      (fn []
        (when-not @stop
          (vreset! stop true)
          (.join t 250)
          (binding [*out* *err* *sgr-stream* :stderr]
            (print "\r\u001b[2K")
            (flush)))))))

(defmacro with-spinner
  "Run body under a spinner; always stops it on the way out."
  [label & body]
  `(let [stop!# (spinner-start ~label)]
     (try ~@body (finally (stop!#)))))
