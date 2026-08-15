(ns h.io
  "Subprocess execution, the output tee used by the on-fail doctor, and small
  file/text utilities. The only namespace that spawns processes."
  (:require [babashka.process :as p]))

(defn run
  "Run cmd (vector of strings) with args appended.
  Default: interactive — the child inherits this process's stdio (so TUIs and
  pi render properly); returns the exit code.
  :capture true → {:out … :err … :exit …} instead.
  :dir and :env pass through to the child."
  [cmd args & {:keys [capture dir env]}]
  (let [argv (into (mapv str cmd) (map str) args)
        opts (cond-> {}
               dir (assoc :dir (str dir))
               env (assoc :extra-env env))]
    (if capture
      (-> @(p/process (assoc opts :out :string :err :string) argv)
          (select-keys [:out :err :exit]))
      (:exit @(p/process (assoc opts :inherit true) argv)))))

(defn read-truncated
  "First n characters of file."
  [file n]
  (let [s (slurp (str file))]
    (if (> (count s) n) (subs s 0 n) s)))

(defn levenshtein
  "Edit distance between strings a and b."
  [a b]
  (peek
   (reduce (fn [prev [i ca]]
             (reduce (fn [row [j cb]]
                       (conj row (min (inc (peek row))
                                      (inc (nth prev (inc j)))
                                      (+ (nth prev j) (if (= ca cb) 0 1)))))
                     [(inc i)]
                     (map-indexed vector b)))
           (vec (range (inc (count b))))
           (map-indexed vector a))))

(defn tee
  "A Writer that forwards to target while retaining the last `limit` chars in
  sb (a StringBuilder). Returns {:writer w :done! f}; call done! (closes the
  writer and drains the pump) before reading sb. Decoding is stateful UTF-8,
  so multibyte characters survive chunk boundaries."
  [^java.io.Writer target ^StringBuilder sb limit]
  (let [pos (java.io.PipedOutputStream.)
        pis (java.io.PipedInputStream. pos 65536)
        rdr (java.io.InputStreamReader. pis java.nio.charset.StandardCharsets/UTF_8)
        w (java.io.PrintWriter. pos true java.nio.charset.StandardCharsets/UTF_8)
        pump (future
               (let [buf (char-array 4096)]
                 (loop []
                   (let [n (.read rdr buf)]
                     (when (pos? n)
                       (.write target buf 0 n)
                       (.flush target)
                       (locking sb
                         (.append sb buf 0 n)
                         (let [over (- (.length sb) limit)]
                           (when (pos? over) (.delete sb 0 over))))
                       (recur))))))]
    {:writer w
     :done! (fn []
              (.close w)
              (deref pump 2000 nil))}))
