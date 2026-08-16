(ns h.scaffold
  "h new — scaffold a deterministic helper stub. (The pi-written path lives
  in the forge helper, not here.)"
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [h.config :as config]
            [h.ui :as ui]))

(defn- ->ns-sym [name]
  (symbol (str "h.helpers." (str/replace name "/" "."))))

(defn- ->file [root name]
  (fs/path root "src" "h" "helpers" (str (str/replace name "-" "_") ".clj")))

(defn- stub [ns-sym name description cli]
  (let [ns-line (str "(ns " ns-sym "\n  " (pr-str (or description (str "TODO: describe " name))) ")\n")
        cli-block (if cli
                    (str "\n(def cli\n  " (prn-str cli) ")\n")
                    "\n;; (def cli\n;;   {:spec {:opt {:desc \"what the option does\"}}\n;;    :args->opts [:first] :restrict [:opt :first]})\n")]
    (str ns-line cli-block "\n"
         "(defn main [args]\n"
         "  (binding [*out* *err*]\n"
         "    (println \"TODO: implement " name "\")\n"
         "    (println \"args:\" (pr-str args)))\n"
         "  1)\n")))

(defn new-helper
  "Create src/h/helpers/<name>.clj with a stub (commented-out cli
  skeleton included). Never overwrites. Returns an exit code."
  [name description & {:keys [root cli]}]
  (let [root (or root (config/home-path))
        hname (:name (config/identity))]
    (if-not (re-matches #"[a-z0-9][a-z0-9/_-]*" (str name))
      (do (ui/warn (str "invalid helper name: " name
                        "  (want [a-z0-9/_-]+, no leading dash)"))
          2)
      (let [ns-sym (->ns-sym name)
            file (->file root name)
            rel (str (fs/relativize root file))]
        (if (fs/exists? file)
          (do (ui/warn (str rel " already exists — refusing to overwrite"))
              1)
          (do (fs/create-dirs (fs/parent file))
              (spit (str file) (stub ns-sym name description cli))
              (ui/ok (str "created " rel))
              (ui/note (str "try: " hname " " name "   (then edit " rel ")"))
              0))))))
