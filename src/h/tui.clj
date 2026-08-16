(ns h.tui
  "The command center: bare `h` on a tty opens this full-screen palette
  (charm.clj). Typing filters helpers; Enter runs the selection; free text
  that matches nothing is translated by the :fast model and confirmed
  before running. start! → argv words to execute, or nil when the user quits."
  (:require
   [charm.program :as program]
   [charm.style.core :as st]
   [clojure.string :as str]
   [h.config :as config]
   [h.llm :as llm]
   [h.registry :as registry]))

;; -------------------------------------------------------------------- model

(defn- history-path [] (str (config/home-path) "/.h-history.edn"))

(defn- read-history [n]
  (try
    (let [f (history-path)]
      (when (.exists (java.io.File. f))
        (->> (line-seq (clojure.java.io/reader f))
             (keep #(try (clojure.edn/read-string %) (catch Exception _ nil)))
             (take-last n)
             reverse
             vec)))
    (catch Exception _ [])))

(defn- filtered [{:keys [catalog input]}]
  (let [q (str/lower-case input)]
    (if (str/blank? q)
      (:helpers catalog)
      (vec (filter #(str/includes? (str/lower-case (str (:name %) " " (:doc %))) q)
                   (:helpers catalog))))))

(defn- initial-state []
  (let [{:keys [name version]} (config/identity)]
    {:name name :version version
     :catalog (registry/catalog (config/home-path))
     :input "" :selected 0
     :status :checking
     :models []
     :pending nil
     :translating? false
     :flash nil
     :width 80 :height 24
     :result nil
     :view :palette
     :history []
     :chat []
     :chat-input ""}))

(defn- min-confidence []
  (get-in (config/load-config) [:router :min-confidence] 0.7))

;; ------------------------------------------------------------------- update

(defn- move [state delta n]
  (if (zero? n)
    state
    (assoc state :selected (mod (+ (:selected state) delta) n))))

(defn- handle-key [state m]
  (let [key (:key m)
        mod? (or (:ctrl m) (:alt m))
        view (:view state)
        rows (filtered state)]
    (cond
      (= :tab key)
      (let [next-view (case view
                        :palette :history
                        :history :chat
                        :chat :palette
                        :palette)]
        [(assoc state :view next-view :selected 0) nil])
      (= :palette view)
      (cond
        ;; ctrl+c — charm's SIGINT hook
        (and (= "c" key) (:ctrl m))
        [state program/quit-cmd]

        ;; q quits only with an empty input
        (and (string? key) (= "q" key) (not mod?) (empty? (:input state)))
        [state program/quit-cmd])

      ;; esc: cancel pending, clear input, or quit
      (= :escape key)
      (cond
        (:pending state) [(assoc state :pending nil) nil]
        (seq (:input state)) [(assoc state :input "" :selected 0) nil]
        :else [state program/quit-cmd])

      ;; enter: run pending, run the selection, or translate free text
      (= :enter key)
      (cond
        (:pending state)
        [(assoc state :result (vec (:argv (:pending state)))) program/quit-cmd]
        (seq rows)
        [(assoc state :result [(str (:name (get rows (min (:selected state) (dec (count rows))))))])
         program/quit-cmd]
        :else
        [(assoc state :translating? true)
         (program/cmd (fn []
                        {:type :translated
                         :data (llm/translate (:catalog state) (:input state))}))])

      ;; cursor over the filtered list
      (or (= :up key) (and (string? key) (= "p" key) (:ctrl m)))
      [(move state -1 (count rows)) nil]
      (or (= :down key) (and (string? key) (= "n" key) (:ctrl m)))
      [(move state 1 (count rows)) nil]

      ;; backspace
      (= :backspace key)
      [(assoc state
              :input (if (empty? (:input state))
                       ""
                       (subs (:input state) 0 (dec (count (:input state)))))
              :selected 0 :pending nil) nil]

      ;; printable rune (incl. space); ctrl/alt combos are ignored
      (or (string? key) (= :space key))
      (if mod?
        [state nil]
        [(assoc state
                :input (str (:input state) (if (string? key) key " "))
                :selected 0 :pending nil) nil])

      :else [state nil])))

(defn- update [state m]
  (cond
    (= :window-size (:type m))
    [(assoc state :width (:width m) :height (:height m)) nil]

    ;; async init cmd: endpoint warmth
    (= :models (:type m))
    [(assoc state :models (or (:data m) [])
            :status (if (:data m) :up :down)) nil]

    ;; async translate cmd: confirm bar or a flash on the status line
    (= :translated (:type m))
    (let [t (:data m)
          ok (and t (>= (:confidence t) (min-confidence)))]
      [(-> state
           (assoc :translating? false)
           (assoc :pending (when ok {:argv (:argv t) :reason (:reason t)}))
           (assoc :flash (when-not ok
                           (or (when (seq (:reason t)) (:reason t))
                               "no confident match"))))
       nil])

    :else (handle-key state m)))

;; --------------------------------------------------------------------- view

(defn- row [w entry selected?]
  (let [name (st/pad-right (str (:name entry)) w)]
    (if selected?
      (st/styled (str name "  " (or (:doc entry) "")) :reverse true)
      (str (st/styled name :fg st/cyan)
           "  "
           (st/styled (or (:doc entry) "(no doc)") :faint true)))))

(defn- warm? "True when the model id is currently loaded (resident in RAM)." [models id]
  (some #(and (= (:id %) id) (:loaded? %)) models))

(defn- status-line [{:keys [status models flash translating?]}]
  (let [cfg (config/load-config)
        pins (get-in cfg [:llm :models])
        legacy (get-in cfg [:llm :model])
        fast (or (get pins :fast) legacy)
        main (or (get pins :main) legacy)
        base (cond
               (= :down status) (st/styled "○ llm down" :fg st/red)
               (= :checking status) (st/styled "… checking" :faint true)
               :else (st/styled (str "● up · fast:" fast
                                     "(" (if (warm? models fast) "warm" "cold")
                                     ") · main:" main
                                     "(" (if (warm? models main) "warm" "cold") ")")
                                :fg st/green))]
    (cond
      (seq flash) (st/styled flash :fg st/yellow)
      translating? (str base "  " (st/styled "· translating…" :faint true))
      :else base)))

(defn- view [{:keys [name version height] :as s}]
  (let [rows (filtered s)
        w (apply max 10 (map #(count (:name %)) rows))
        table (mapv (fn [i]
                      (row w (get rows i) (= i (min (:selected s) (dec (count rows))))))
                    (range (count rows)))
        lines (vec (concat
                    [(st/styled (str name " " version) :bold true)
                     (str "❯ " (st/styled (:input s) :bold true))]
                    [""]
                    (if (seq table) table
                        [(st/styled "(no match)" :faint true)])
                    (when (:pending s)
                      [(st/styled (str "run: h " (str/join " " (:argv (:pending s)))
                                       "  (enter to run, esc to cancel)")
                                  :fg st/yellow :bold true)])))
        body (conj lines (status-line s))
        pad (max 0 (- height (count body)))]
    (str/join "\n" (concat (drop-last body) (repeat pad "") (take-last 1 body)))))

;; -------------------------------------------------------------------- entry

(defn start!
  "Run the command center on the terminal. → argv words to execute, or nil."
  []
  (let [final (program/run
               {:alt-screen true
                :init (fn []
                        [(initial-state)
                         (program/cmd (fn [] {:type :models :data (llm/models-full)}))
                         (program/cmd (fn [] {:type :history :data (read-history 50)}))])
                :update update
                :view view})]
    ;; (vec nil) is () — truthy — so map an empty result to nil (quit)
    (some-> (:result final) vec)))
