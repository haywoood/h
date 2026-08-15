(ns h.config
  "Config loading, repo-root resolution, deployment identity.
  The only namespace that knows about $H_HOME and config.edn."
  (:refer-clojure :exclude [identity])
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]))

(def defaults
  {:identity {:name "h" :version "0.1.0"}
   :llm {:url "http://fig:8080/v1"
         :models {:fast "qwen3.8-27b-fp8"
                  :main "qwen3.8-27b-fp8"}
         :context-chars 8000
         :timeout-ms 120000}
   :pi {:cmd ["pi" "-p" "--no-session"]}
   :router {:mode :llm :min-confidence 0.7}
   :on-fail :suggest})

(defn- root? [dir]
  (and (fs/exists? (fs/path dir "bb.edn"))
       (fs/directory? (fs/path dir "src" "h" "helpers"))))

(defn- resolve-home []
  (or (when-let [env (System/getenv "H_HOME")]
        (if (root? env)
          (fs/path env)
          (throw (ex-info (str "H_HOME=" env " does not look like an h repo "
                               "(expected bb.edn and src/h/helpers/)")
                          {:h-home env}))))
      (when *file*
        (let [dir (some-> (fs/path *file*) fs/canonicalize fs/parent)]
          (when (and dir (root? dir)) dir)))
      (loop [dir (fs/canonicalize (fs/path (System/getProperty "user.dir")))]
        (cond
          (nil? dir) (throw (ex-info "cannot locate the h repo — set $H_HOME" {}))
          (root? dir) dir
          :else (recur (fs/parent dir))))))

(def ^:private home* (atom nil))

(defn home-path
  "Repo root: $H_HOME → directory of the running script (*file*, canonicalized
  through the install symlink) → walk up from the working directory."
  []
  (or @home* (reset! home* (resolve-home))))

(defn- deep-merge [a b]
  (if (and (map? a) (map? b)) (merge-with deep-merge a b) b))

(def ^:dynamic *config*
  "Bind to override the loaded config (REPL / tests)."
  nil)

(def ^:private config* (atom nil))

(defn load-config
  "defaults ← <home>/config.edn, deep-merged; cached per process."
  []
  (or *config*
      @config*
      (reset! config*
              (deep-merge defaults
                          (let [f (fs/path (home-path) "config.edn")]
                            (if (fs/exists? f)
                              (edn/read-string (slurp (str f)))
                              {}))))))

(defn identity
  "{:name … :version …} of this deployment — a renamed clone reports itself."
  []
  (:identity (load-config)))

(defn problems
  "Human-readable config problems; empty when the config is valid."
  [cfg]
  (->> [(when-not (string? (get-in cfg [:identity :name]))
          ":identity :name must be a string")
        (when-not (string? (get-in cfg [:identity :version]))
          ":identity :version must be a string")
        (when-not (string? (get-in cfg [:llm :url]))
          ":llm :url must be a string")
        (when-not (or (and (map? (get-in cfg [:llm :models]))
                           (string? (get-in cfg [:llm :models :main]))
                           (string? (get-in cfg [:llm :models :fast])))
                      (string? (get-in cfg [:llm :model])))
          ":llm needs :models {:main str :fast str} or a legacy :model string")
        (when-not (pos-int? (get-in cfg [:llm :context-chars]))
          ":llm :context-chars must be a positive int")
        (when-not (pos-int? (get-in cfg [:llm :timeout-ms]))
          ":llm :timeout-ms must be a positive int")
        (when-not (contains? #{:llm :suggest :off} (get-in cfg [:router :mode]))
          ":router :mode must be :llm, :suggest or :off")
        (when-not (number? (get-in cfg [:router :min-confidence]))
          ":router :min-confidence must be a number")
        (when-not (contains? #{:suggest :off} (:on-fail cfg))
          ":on-fail must be :suggest or :off")
        (let [cmd (get-in cfg [:pi :cmd])]
          (when-not (and (vector? cmd) (seq cmd) (every? string? cmd))
            ":pi :cmd must be a non-empty vector of strings"))]
       (remove nil?)))
