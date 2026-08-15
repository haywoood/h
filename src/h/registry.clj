(ns h.registry
  "Helper catalog: scan src/h/helpers/**.clj, docs from ns docstrings,
  declared cli specs from (def cli <literal-map>).
  Files are parsed (edamame), never loaded — the catalog stays side-effect
  free no matter what a helper does."
  (:refer-clojure :exclude [find])
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [edamame.core :as edamame]
            [h.io :as hio]))

(defn- parse-helper
  "→ {:ns sym :doc str :cli map-or-nil} from a helper file's top-level
  forms, nil when the file doesn't parse or doesn't start with (ns …).
  :cli is the value of (def cli <map>) and only when that value is a
  literal map — non-literal specs count as nil."
  [file]
  (try
    (let [forms (edamame.core/parse-string-all (slurp (str file)) {:fn true})
          [head ns-sym & more] (first forms)]
      (when (and (seq forms) (= 'ns head) (symbol? ns-sym))
        (let [cli (some (fn [f]
                          (when (and (sequential? f) (= 'def (first f))
                                     (= 'cli (second f)))
                            (let [v (nth f 2)]
                              (when (map? v) v))))
                        (rest forms))]
          {:ns ns-sym
           :doc (or (first (filter string? more)) "")
           :cli cli})))
    (catch Exception _ nil)))

(defn catalog
  "Helpers under root's src/h/helpers.
  → {:helpers [{:name \"net/dns\" :doc … :ns h.helpers.net.dns :file …
  :cli map-or-nil} …]}, sorted by name. Subdirectories become / segments;
  _ in filenames becomes -."
  [root]
  (let [dir (fs/path root "src" "h" "helpers")]
    {:helpers
     (vec (sort-by :name
                   (for [f (if (fs/directory? dir) (fs/glob dir "**.clj") [])
                         :let [rel (str (fs/relativize dir f))
                               name (-> rel
                                        (str/replace #"\.clj$" "")
                                        (str/replace "_" "-"))
                               decl (parse-helper f)]
                         :when decl]
                     (assoc decl
                            :name name
                            :file (str (fs/relativize root f))))))}))

(defn find
  "Exact catalog entry by name, or nil."
  [catalog name]
  (first (filter #(= name (:name %)) (:helpers catalog))))

(defn fuzzy-match
  "Candidate helper names for a near-miss: prefix matches first, then
  levenshtein ≤ 2, best first."
  [catalog s]
  (let [names (map :name (:helpers catalog))
        prefixes (filter #(str/starts-with? % s) names)
        close (->> names
                   (remove (set prefixes))
                   (keep (fn [n]
                           (let [d (hio/levenshtein s n)]
                             (when (<= d 2) [d n]))))
                   (sort-by first)
                   (map second))]
    (vec (distinct (concat prefixes close)))))

(defn menu-entry
  "Router/help view of a catalog entry: name + doc + option hints
  (option name + :desc) from the declared cli spec, when present."
  [{:keys [name doc cli]}]
  (cond-> {:name name :doc doc}
    cli (assoc :options (for [[k v] (seq (:spec cli))
                              :when (string? (:desc v))]
                          (str "--" (clojure.core/name k) " — " (:desc v))))))
