(ns h.registry
  "Helper catalog: scan src/h/helpers/**.clj, docs from ns docstrings.
  Files are parsed (edamame), never loaded — the catalog stays side-effect
  free no matter what a helper does."
  (:refer-clojure :exclude [find])
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [edamame.core :as edamame]
            [h.io :as hio]))

(defn- ns-decl
  "→ {:ns sym :doc str} from a helper file's leading (ns …) form, nil when the
  file doesn't parse or doesn't start with one."
  [file]
  (try
    (let [[head ns-sym & more] (edamame.core/parse-string (slurp (str file)))]
      (when (and (= 'ns head) (symbol? ns-sym))
        {:ns ns-sym
         :doc (or (first (filter string? more)) "")}))
    (catch Exception _ nil)))

(defn catalog
  "Helpers under root's src/h/helpers.
  → {:helpers [{:name \"net/dns\" :doc … :ns h.helpers.net.dns :file …} …]},
  sorted by name. Subdirectories become / segments; _ in filenames becomes -."
  [root]
  (let [dir (fs/path root "src" "h" "helpers")]
    {:helpers
     (vec (sort-by :name
                   (for [f (if (fs/directory? dir) (fs/glob dir "**.clj") [])
                         :let [rel (str (fs/relativize dir f))
                               name (-> rel
                                        (str/replace #"\.clj$" "")
                                        (str/replace "_" "-"))
                               decl (ns-decl f)]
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
