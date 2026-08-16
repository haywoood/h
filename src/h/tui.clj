(ns h.tui
  "The command center: bare `h` on a tty opens this full-screen TUI
  (charm.clj). Typing filters helpers; Enter runs the selection; free text
  that matches nothing is translated by the :fast model and confirmed before
  running. Tab cycles the palette → history → chat panes.
  start! → argv words to execute, or nil when the user quits."
  (:require
   [charm.program :as program]
   [charm.style.core :as st]
   [clojure.string :as str]
   [h.config :as config]
   [h.history :as history]
   [h.llm :as llm]
   [h.registry :as registry]
   [h.ui :as ui]))

;; -------------------------------------------------------------------- model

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
     :chat-input ""
     :chat-waiting? false}))

(defn- min-confidence []
  (get-in (config/load-config) [:router :min-confidence] 0.7))

;; ------------------------------------------------------------------- update

(defn- move [state delta n]
  (if (zero? n)
    state
    (assoc state :selected (mod (+ (:selected state) delta) n))))

(defn- palette-key [state m]
  (let [key (:key m)
        mod? (or (:ctrl m) (:alt m))
        rows (filtered state)]
    (cond
      ;; q quits only with an empty input
      (and (string? key) (= "q" key) (not mod?) (empty? (:input state)))
      [state program/quit-cmd]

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

(defn- history-key [state m]
  (let [key (:key m)
        n (count (:history state))]
    (cond
      (= :escape key) [(assoc state :view :palette) nil]
      (and (string? key) (= "q" key) (not (:ctrl m)) (not (:alt m)))
      [state program/quit-cmd]
      (or (= :up key) (and (string? key) (= "p" key) (:ctrl m)))
      [(move state -1 n) nil]
      (or (= :down key) (and (string? key) (= "n" key) (:ctrl m)))
      [(move state 1 n) nil]
      (and (= :enter key) (pos? n))
      (let [entry (nth (vec (reverse (:history state)))
                       (min (:selected state) (dec n)))]
        [(assoc state :view :palette
                :input (str/join " " (map str (:argv entry)))
                :selected 0) nil])
      :else [state nil])))

(defn- chat-key [state m]
  (let [key (:key m)]
    (cond
      (= :escape key) [(assoc state :view :palette) nil]
      (= :backspace key)
      [(assoc state :chat-input
              (let [s (:chat-input state)]
                (if (empty? s) "" (subs s 0 (dec (count s)))))) nil]
      (and (= :enter key)
           (not (str/blank? (:chat-input state)))
           (not (:chat-waiting? state)))
      (let [q (:chat-input state)]
        [(assoc state :chat-input "" :chat-waiting? true)
         (program/cmd (fn [] {:type :chat-answer :q q
                              :data (llm/ask-direct q :tier :main
                                                    :no-spinner true)}))])
      (or (string? key) (= :space key))
      (if (or (:ctrl m) (:alt m))
        [state nil]
        [(assoc state :chat-input
                (str (:chat-input state) (if (string? key) key " "))) nil])
      :else [state nil])))

(defn- handle-key [state m]
  (let [key (:key m)]
    (cond
      (and (= "c" key) (:ctrl m)) [state program/quit-cmd]
      (= :tab key) [(assoc state
                           :view (case (:view state)
                                   :palette :history
                                   :history :chat
                                   :chat :palette
                                   :palette)
                           :selected 0) nil]
      :else (case (:view state)
              :history (history-key state m)
              :chat (chat-key state m)
              (palette-key state m)))))

(defn- update [state m]
  (cond
    (= :window-size (:type m))
    [(assoc state :width (:width m) :height (:height m)) nil]

    (= :models (:type m))
    [(assoc state :models (or (:data m) [])
            :status (if (:data m) :up :down)) nil]

    (= :history (:type m))
    [(assoc state :history (or (:data m) [])) nil]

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

    (= :chat-answer (:type m))
    [(-> state
         (assoc :chat (conj (:chat state)
                            {:q (:q m) :a (or (:data m) "(llm unavailable)")}))
         (assoc :chat-waiting? false))
     nil]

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

(defn- ago [ts]
  (try
    (let [d (max 0 (- (.getEpochSecond (java.time.Instant/now))
                      (.getEpochSecond (java.time.Instant/parse ts))))]
      (cond (< d 60) (str d "s ago")
            (< d 3600) (str (quot d 60) "m ago")
            (< d 86400) (str (quot d 3600) "h ago")
            :else (str (quot d 86400) "d ago")))
    (catch Exception _ "")))

(defn- history-view [{:keys [name version history height] :as s}]
  (let [n (count history)
        ordered (vec (reverse history))          ; newest first
        rows (if (zero? n)
               [(st/styled "(no runs yet)" :faint true)]
               (mapv (fn [i]
                       (let [{:keys [argv exit ms ts]} (nth ordered i)
                             line (str (if (zero? exit) "✓" "✗") " "
                                       (str/join " " (map str argv))
                                       "  " (ui/duration ms)
                                       "  " (ago ts))]
                         (if (= i (min (:selected s) (dec n)))
                           (st/styled line :reverse true)
                           line)))
                     (range n)))
        head [(st/styled (str name " " version " · history"
                              "  (enter: prefill · esc: palette · tab: cycle)")
                         :bold true)
              ""]
        body (concat head rows)
        pad (max 0 (- height (count body) 1))]
    (str/join "\n" (concat body (repeat pad "") [(status-line s)]))))

(defn- chat-view [{:keys [name version height chat chat-input chat-waiting?] :as s}]
  (let [qa (mapcat (fn [{:keys [q a]}]
                     (concat [(st/styled (str "❯ " q) :bold true)]
                             (str/split-lines (str a))
                             [""]))
                   chat)
        head [(st/styled (str name " " version " · chat"
                              "  (esc: palette · tab: cycle)")
                         :bold true)
              ""]
        input-line (str "❯ " (st/styled chat-input :bold true)
                        (when chat-waiting?
                          (st/styled "  · thinking…" :faint true)))
        avail (max 1 (- height (count head) 3))
        body (concat head (take-last avail qa) [input-line])
        pad (max 0 (- height (count body) 1))]
    (str/join "\n" (concat body (repeat pad "") [(status-line s)]))))

(defn- palette-view [{:keys [name version height] :as s}]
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

(defn- view [s]
  (case (:view s)
    :history (history-view s)
    :chat (chat-view s)
    (palette-view s)))

;; -------------------------------------------------------------------- entry

(defn start!
  "Run the command center on the terminal. → argv words to execute, or nil."
  []
  (let [final (program/run
               {:alt-screen true
                :init (fn []
                        [(initial-state)
                         (program/batch
                          (program/cmd (fn [] {:type :models :data (llm/models-full)}))
                          (program/cmd (fn [] {:type :history :data (history/recent 50)})))])
                :update (fn [state m] (or (update state m) [state nil]))
                :view view})]
    ;; (vec nil) is () — truthy — so map an empty result to nil (quit)
    (some-> (:result final) vec)))
