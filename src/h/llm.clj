(ns h.llm
  "The only namespace that touches the network: the local OpenAI-compatible
  endpoint (direct) and the pi coding agent (subprocess).
  Hard rule: every outbound request pins :version :http1.1 — the default
  java.net.http h2c upgrade breaks uvicorn/h11-style servers (wire-verified)."
  (:require [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as jio]
            [clojure.string :as str]
            [h.config :as config]
            [h.io :as hio]
            [h.registry :as registry]
            [h.ui :as ui]))

(def ^:private client
  (delay (http/client {:connect-timeout 3000})))

(defn- unavailable!
  "One warning line on stderr, returns nil (callers must handle nil)."
  [reason]
  (ui/warn (str (:name (config/identity)) ": llm unavailable (" reason ")"))
  nil)

(defn- strip-think [s]
  (when s
    (str/trim (str/replace s #"(?s)<think>.*?</think>" ""))))

(def default-system "You are a concise helpful assistant running locally.")

(defn- model-for
  "Model id for a tier (:fast | :main); legacy :model pins serve both tiers."
  [tier]
  (or (get-in (config/load-config) [:llm :models tier])
      (get-in (config/load-config) [:llm :model])))

(defn- user-content [prompt files]
  (apply str prompt
         (for [[path content] files]
           (str "\n\n--- file: " path " ---\n" content))))

(defn- consume-stream
  "Read an SSE chat stream, print content deltas as they arrive, return the
  full string. Stops the spinner on the first token."
  [body stop!]
  (with-open [r (jio/reader body)]
    (let [sb (StringBuilder.)]
      (doseq [line (line-seq r)
              :let [data (when (str/starts-with? line "data:")
                           (str/trim (subs line 5)))]
              :when (and (seq data) (not= data "[DONE]"))]
        (when-let [token (-> (json/parse-string data keyword)
                             :choices first :delta :content)]
          ;; swallow whitespace-only deltas before the first real token
          (let [token (if (zero? (.length sb)) (str/triml token) token)]
            (when (seq token)
              (when (zero? (.length sb)) (stop!))
              (.append sb ^String token)
              (print token)
              (flush)))))
      (stop!)
      (when (pos? (.length sb)) (println))
      (str sb))))

(defn ask-direct
  "One-shot chat completion against the configured endpoint.
  files = {path → content (already truncated by the caller)}.
  :tier picks the model (:main default, :fast for latency-critical paths);
  :stream true prints tokens as they arrive (and still returns the full text);
  without it the reply is returned with any <think> block stripped.
  Returns nil (plus one stderr warning) on any HTTP/timeout/parse failure.
  :no-spinner true suppresses the stderr spinner (for callers that render
  their own progress — the TUI)."
  [prompt & {:keys [system files stream label tier no-spinner]
             :or {tier :main}}]
  (let [{:keys [url timeout-ms]} (:llm (config/load-config))
        model (model-for tier)
        stop! (if no-spinner (constantly nil)
                  (ui/spinner-start (or label (str "→ " model))))]
    (try
      (let [resp (http/post (str url "/chat/completions")
                            {:client @client
                             :version :http1.1
                             :timeout timeout-ms
                             :headers {"content-type" "application/json"}
                             :body (json/generate-string
                                    {:model model
                                     :temperature 0
                                     :stream (boolean stream)
                                     :messages [{:role "system" :content (or system default-system)}
                                                {:role "user" :content (user-content prompt files)}]})
                             :as (if stream :stream :string)
                             :throw false})]
        (if (not= 200 (:status resp))
          (do (stop!) (unavailable! (str "HTTP " (:status resp))))
          (if stream
            (consume-stream (:body resp) stop!)
            (do (stop!)
                ;; built-in cheshire: keyword keys via the classic varargs form
                (-> (json/parse-string (:body resp) keyword)
                    :choices first :message :content strip-think)))))
      (catch Exception e
        (stop!)
        (unavailable! (or (ex-message e) (str (class e))))))))

(defn ask-pi
  "Hand a prompt to the pi coding agent (explicit opt-in only — pi is never a
  silent fallback). Streams pi's output live and returns its exit code;
  :capture true returns pi's stdout as a string (nil + warning on failure).
  :no-tools appends --no-tools; :dir sets the working directory (pi picks up
  AGENTS.md from there). When our stdin is not a tty it is the prompt's own
  data (already consumed), so the child gets /dev/null instead — bb breaks a
  child's inherited fd 0 once the parent has read the pipe."
  [prompt & {:keys [dir no-tools capture]}]
  (let [cmd (cond-> (vec (get-in (config/load-config) [:pi :cmd]))
              no-tools (conj "--no-tools"))]
    (if capture
      (let [{:keys [out err exit]} (hio/run cmd [prompt] :capture true :dir dir)]
        (if (zero? exit)
          out
          (unavailable! (str "pi exited " exit
                             (when-not (str/blank? err)
                               (str ": " (first (str/split-lines (str/trim err)))))))))
      (hio/run cmd [prompt] :dir dir
               :in (when-not (ui/tty? :stdin) (java.io.File. "/dev/null"))))))

(defn models-full
  "GET <url>/models as [{:id … :loaded? bool} …] — the source of truth for
  the drifting lineup and which pin is currently warm (loaded in RAM).
  nil (plus one stderr warning) on any failure."
  []
  (try
    (let [{:keys [url]} (:llm (config/load-config))
          resp (http/get (str url "/models")
                         {:client @client
                          :version :http1.1
                          :timeout 5000
                          :throw false})]
      (if (= 200 (:status resp))
        (mapv (fn [m] {:id (:id m)
                       :loaded? (= "loaded" (get-in m [:status :value]))})
              (:data (json/parse-string (:body resp) keyword)))
        (unavailable! (str "HTTP " (:status resp)))))
    (catch Exception e
      (unavailable! (or (ex-message e) (str (class e)))))))

(defn models
  "Model ids only (nil when the endpoint is down)."
  []
  (some-> (models-full) (mapv :id)))

(defn- parse-edn-map
  "First EDN map in a model reply, tolerating code fences and prose."
  [s]
  (try
    (let [s (str/replace s #"```[a-z]*" "")
          i (str/index-of s "{")]
      (when i
        (let [v (edn/read-string (subs s i))]
          (when (map? v) v))))
    (catch Exception _ nil)))

(defn route
  "LLM intent router for a command line that matched no helper.
  → {:helper \"name\"|nil :confidence 0.0-1.0 :reason str} or nil."
  [catalog typed]
  (let [menu (pr-str (mapv registry/menu-entry (:helpers catalog)))
        sys (str "You are the command router for a personal CLI called `"
                 (:name (config/identity)) "`.\n"
                 "Available helpers:\n" menu "\n"
                 "The user typed: " typed "\n"
                 "Pick the single best helper for the intent, or none if no helper fits.\n"
                 "Respond with EXACTLY one EDN map and nothing else:\n"
                 "{:helper \"<name or nil>\" :confidence <number 0.0-1.0> :reason \"<≤12 words>\"}")]
    (when-let [m (some-> (ask-direct ":route" :system sys :tier :fast)
                         parse-edn-map)]
      (let [helper (:helper m)
            helper (when (and (string? helper)
                              (not (contains? #{"nil" "none" ""} (str/lower-case helper))))
                     helper)]
        {:helper helper
         :confidence (let [c (:confidence m)] (if (number? c) (double c) 0.0))
         :reason (str (:reason m))}))))

(defn translate
  "Free text → helper command line, for the TUI confirm bar.
  → {:argv [words…] :confidence 0.0-1.0 :reason str} or nil (nothing fits,
  or the endpoint is down). :tier :fast, EDN-only reply like route."
  [catalog text]
  (let [menu (pr-str (mapv registry/menu-entry (:helpers catalog)))
        sys (str "You are the command translator for a personal CLI called `"
                 (:name (config/identity)) "`.\n"
                 "Available helpers (name — doc; options from the cli spec):\n" menu "\n"
                 "The user typed: " text "\n"
                 "If (and only if) one helper fits, translate the request into the\n"
                 "exact command words: helper name first, then option and positional words.\n"
                 "Respond with EXACTLY one EDN map and nothing else:\n"
                 "{:argv [<words> or nil] :confidence <number 0.0-1.0> :reason \"<≤12 words>\"}")]
    (when-let [m (some-> (ask-direct ":translate" :system sys :tier :fast
                                     :no-spinner true)
                         parse-edn-map)]
      (when-let [argv (:argv m)]
        (when (and (sequential? argv) (seq argv) (every? string? argv))
          {:argv (vec argv)
           :confidence (let [c (:confidence m)] (if (number? c) (double c) 0.0))
           :reason (str (:reason m))})))))

(defn draft-helper
  "Ask the LLM to propose a new helper stub for a request that did not match.
  → {:name \"kebab-name\" :doc \"one line\" :cli {...}} or nil.
  Uses :main tier, EDN-only reply, same parsing as route/translate."
  [text]
  (let [sys (format "You are designing a small CLI helper for the dispatcher `%s`.
The user asked: \"%s\".
No existing helper fits. Propose a new helper stub.
Rules:
- name: kebab-case, lowercase letters/digits/-/_ only, no leading dash
- doc: one short sentence
- cli: a literal babashka.cli map with :spec (descriptions), :args->opts and :restrict listing all keys.
  If you have no options, use {} for :spec and omit :args->opts/:restrict or set them empty.
Respond with EXACTLY one EDN map and nothing else:
{:name \"kebab-name\" :doc \"one line\" :cli {:spec {...} :args->opts [...] :restrict [...]}} "
                 (:name (config/identity)) text)]
    (when-let [m (some-> (ask-direct ":draft" :system sys :tier :main :no-spinner true)
                         parse-edn-map)]
      (let [name (:name m) doc (:doc m) cli (:cli m)]
        (when (and (string? name) (re-matches #"[a-z0-9][a-z0-9/_-]*" name)
                   (string? doc))
          {:name name :doc doc :cli (when (map? cli) cli)})))))

(defn diagnose
  "One-line failure diagnosis for the on-fail doctor; nil when the LLM is down."
  [cmdline tail]
  (some-> (ask-direct (str "Command: " cmdline "\nOutput (tail):\n" tail)
                      :system (str "You diagnose CLI failures. Reply with exactly one line: "
                                   "what likely went wrong and the single most useful fix.")
                      :label "diagnosing failure")
          str/trim
          str/split-lines
          first))
