(System/setProperty "java.awt.headless" "true")
(ns elle_cli.cli
  "History verification in CLI"
  (:require [clojure.java.io :as io]
            [clojure.tools.cli :as cli]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.data.json :as json]
            [clojure.pprint :refer [pprint]]
            [clojure.tools.logging :refer [info warn]]
            [jepsen [checker :as jepsen-model]]
            [jepsen.tests.long-fork :as jepsen-long-fork]
            [jepsen.history :as h]
            [elle-cli.bank :as bank-model]
            [elle-cli.comments :as comments-model]
            [elle-cli.sequential :as sequential-model]
            [elle.list-append :as elle-list-append]
            [elle.rw-register :as elle-rw-register]
            [elle.consistency-model :as elle-consistency-model]
            [knossos [history :as history]
                     [competition :as competition]
                     [model :as knossos-model]])

  (:gen-class)
  (:import (java.io PushbackReader)))

(defn read-edn-history
  "Takes a path to file and loads a history from it, in EDN format. If an
  initial [ or ( is present, loads the entire file in one go as a collection,
  expecting it to be a collection of op maps. If the initial character is {,
  loads it piecewise as op maps."
  [filepath]
  (let [h (with-open [r (PushbackReader. (io/reader filepath))]
            (->> (repeatedly #(edn/read {:eof nil} r))
                 (take-while identity)
                 vec))
        ; Handle the presence or absence of an enclosing vector.
        h (if (and (= 1 (count h))
                   (sequential? (first h)))
            (vec (first h))
            h)]
    h
    ))

(defn version
  "Return the elle-cli version from the pom.properties embedded by
  Leiningen at build time."
  []
  (when-let [r (io/resource "META-INF/maven/elle-cli/elle-cli/pom.properties")]
    (second (re-find #"(?m)^version=(.*)$" (slurp r)))))

(defn vl
  [v]
  (if (string? v)
    (keyword v)
    v)
  (if (vector? v) (vl v)))

(defn value-reader [key value]
  (cond
    (or (= key :type) (= key :f)) (keyword value)
    ;; e.g. {:value [[:append :x 1] [:r :y nil]]}
    (and
      (= key :value)
      (vector? value)  (not (empty? value))
      (vector? (first value)) (not (empty? (first value)))
      (string? (ffirst value)))    (map #(assoc %1 0 (keyword (first %1))) value)
    :else value))

(defn read-json-history
  "Takes a path to file and loads a history from it, in JSON format."
  [filepath]
  (json/read-str (slurp filepath)
                  :key-fn keyword
                  :value-fn value-reader))

(defn str->keywords [s]
  (if (empty? s)
    []
    (mapv keyword (str/split s #","))))

(def models
  {"cas-register"            knossos-model/cas-register
   "mutex"                   knossos-model/mutex
   "bank"                    bank-model/checker
   "long-fork"               jepsen-long-fork/checker
   "counter"                 jepsen-model/counter
   "set"                     jepsen-model/set
   "set-full"                jepsen-model/set-full
   "comments"                comments-model/checker
   "sequential"              sequential-model/checker
   "rw-register"             elle-rw-register/check
   "list-append"             elle-list-append/check})

(def history-read-fn
  {"edn"        read-edn-history
   "json"       read-json-history})

(def model-specs
  "A description of the operation rows each model can check, used to detect a
  mis-selected model before running a checker. Every client operation in a
  history must conform to the spec of the requested model:

    :shape  The expected shape of an operation row.
            - :txn  - :f is :txn, :value is a list of micro-operations [f k v].
            - :mops - :f is an operation over lists, and :value is a list of
                      micro-operations [f k v].
            - :flat - :f is an operation with a scalar (non-transactional)
                      value.
    :f      (optional) A set of allowed operation keys.
    :mops   (optional) A set of allowed micro-operation keys.

  History rows produced by a nemesis (:process :nemesis, e.g. :pause, :resume,
  :start, :stop) are not client operations and are ignored, as checkers do."
  {"rw-register"  {:shape :txn
                   :mops #{:r :w}}
   "list-append"  {:shape :txn
                   :mops #{:r :append}}
   "long-fork"    {:shape :mops
                   :f #{:read :write}
                   :mops #{:r :w}}
   "cas-register" {:shape :flat
                   :f #{:read :write :cas}}
   "mutex"        {:shape :flat
                   :f #{:acquire :release}}
   "bank"         {:shape :flat
                   :f #{:read :transfer}}
   "comments"     {:shape :flat
                   :f #{:read :write}}
   "sequential"   {:shape :flat
                   :f #{:add :read}}
   "counter"      {:shape :flat
                   :f #{:add :read}}
   "set"          {:shape :flat
                   :f #{:add :read}}
   "set-full"     {:shape :flat
                   :f #{:add :read}}})

(defn mop-rows
  "Given an operation, returns its sequence of micro-operation rows [f k v] if
  the operation is transactional (:f :txn) or its value is otherwise a list of
  micro-operation rows; nil otherwise."
  [op]
  (let [v (:value op)]
    (cond
      (= :txn (:f op))
      (when (sequential? v) v)

      (and (sequential? v)
           (seq v)
           (sequential? (first v))
           (not (map? (first v))))
      v)))

(defn row-family
  "Classifies an operation row as :txn, :mops or :flat."
  [op]
  (let [f (:f op)]
    (cond
      (= :txn f) :txn
      ; Elle histories often omit the :f :txn key on transaction rows.
      (and (nil? f) (mop-rows op)) :txn
      (mop-rows op) :mops
      :else :flat)))

(defn shape-str
  "A short human description of an operation shape."
  [shape]
  (case shape
    :txn  "a transaction (:f :txn) over micro-operations"
    :mops "an operation whose :value is a list of micro-operations"
    :flat "a non-transactional operation with a scalar value"))

(def valid-op-types
  "Operation :type values defined by the Jepsen history format."
  #{:invoke :ok :info :fail})

(defn txn-row?
  "True if the operation is an Elle transaction row: either explicitly
  :f :txn, or a row with micro-operations and no :f (Elle histories often omit
  it)."
  [op]
  (or (= :txn (:f op))
      (and (nil? (:f op)) (seq (mop-rows op)))))

(defn row-err
  "Returns nil if the operation row conforms to the model spec, or a string
  describing why the row cannot be checked with that model."
  [{:keys [shape f mops]} op]
  (let [ix (if (contains? op :index) (:index op) "?")
        family (row-family op)
        rows (mop-rows op)]
    (cond
      ; An explicit transaction must contain micro-operations.
      (and (= :txn (:f op)) (nil? rows))
      (str "op at :index " ix " has :f :txn but its :value is not a list of "
           "micro-operations")

      ; The row doesn't have the shape this model checks.
      (not= shape family)
      (str "op at :index " ix " is "
           (shape-str family)
           ", but this model expects "
           (shape-str shape))

      ; Flat and micro-operation models restrict operation keys.
      (and f (not (contains? f (:f op))))
      (str "op at :index " ix " uses :f " (pr-str (:f op))
           ", which is not supported by this model")

      ; Transactional and micro-operation models restrict the shape and keys of
      ; micro-operations.
      (and mops rows)
      (first
        (keep-indexed
          (fn [j row]
            (cond
              (not (sequential? row))
              (str "op at :index " ix " contains micro-operation " j
                   ", which is not a sequence [f k v]")

              (not= 3 (count row))
              (str "op at :index " ix " contains micro-operation " j " with "
                   (count row) " elements, expected [f k v]")

              (not (contains? mops (first row)))
              (str "op at :index " ix " contains a micro-operation with key "
                   (pr-str (first row)) ", which is not supported by this model")))
          rows))

      :else nil)))

(defn fits-model?
  "True if every client operation conforms to the model spec."
  [model-name ops]
  (let [spec (get model-specs model-name)]
    (every? #(nil? (row-err spec %)) (filter h/client-op? ops))))

(defn model-mismatch
  "Returns an informative ex-info if client operations in a history do not have
  the rows the requested model can check, or nil if the history is compatible.
  The exception carries a hint about the right model, so a mis-selected model
  can be reported instead of failing with an obscure exception deep inside a
  checker."
  [model-name ops]
  (when-let [spec (get model-specs model-name)]
    (let [client-ops (filter h/client-op? ops)
          bad (first (keep #(row-err spec %) client-ops))]
      (when bad
        (let [candidates (->> (keys model-specs)
                              (remove #{model-name})
                              (filter #(fits-model? % client-ops))
                              sort)
              hint (when (seq candidates)
                     (str ". This history looks like a "
                          (str/join " or " (map #(str "\"" % "\"") candidates))
                          " workload"))
              msg (str "Model \"" model-name "\" does not match this history: "
                       bad
                       hint
                       " - wrong model selected?")]
          (ex-info msg
                   {:model-mismatch  true
                    :model           model-name
                    :candidate-models (vec candidates)}))))))

(defn op-location
  "A human-readable location of an operation in a history."
  [op i]
  (if (contains? op :index)
    (str ":index " (pr-str (:index op)))
    (str "position " i)))

(defn history-issues
  "Returns a vector of human-readable strings describing how operations in a
  history do not conform to the Jepsen history format."
  [ops]
  (let [ops (vec ops)
        n (count ops)
        issues (atom [])
        add! (fn [i msg]
               (swap! issues conj
                      (str "op at " (op-location (nth ops i) i) ": " msg)))
        indexed (keep-indexed (fn [i op]
                                (when (contains? op :index) [i (:index op)]))
                              ops)]
    ; Indices must be present on all or none of the operations, be integers,
    ; be unique and ascend in history order.
    (when (seq indexed)
      (when-let [[i v] (first (remove (comp integer? second) indexed))]
        (add! i (str "has non-integer :index " (pr-str v))))
      (when-let [i (first (keep-indexed
                            (fn [i op] (when-not (contains? op :index) i))
                            ops))]
        (add! i "is missing :index while other operations have one"))
      (let [nums (map second (filter (comp integer? second) indexed))]
        (when (= (count nums) n)
          (when (not= (vec nums) (vec (sort nums)))
            (add! 0 "operations are not ordered by ascending :index"))
          (when (not= (count nums) (count (distinct nums)))
            (add! 0 "there are duplicate :index values")))))

    ; Check individual operations and the per-process invoke/complete protocol.
    (loop [i 0
           states {}]
      (if (= i n)
        @issues
        (let [op (nth ops i)
              t (:type op)
              proc (:process op)
              client? (integer? proc)
              st (get states proc)]
          (when-not (contains? valid-op-types t)
            (add! i (str "has invalid or missing :type " (pr-str t))))
          (when-not (contains? op :process)
            (add! i "is missing :process"))
          (when (and (nil? (:f op)) (not (txn-row? op)))
            (add! i "is missing :f"))
          (when (and (contains? op :time) (not (integer? (:time op))))
            (add! i (str "has non-integer :time " (pr-str (:time op)))))
          (let [states'
                (cond
                  ; Without a process we cannot check the process protocol.
                  (nil? proc)
                  states

                  ; Skip protocol checks for operations with an unknown type:
                  ; they are already reported above.
                  (not (contains? valid-op-types t))
                  states

                  client?
                  (cond
                    (:crashed st)
                    (do
                      (add! i (str "is from a client process that already "
                                   "completed with :info"))
                      states)

                    (= t :invoke)
                    (if (:running st)
                      (do
                        (add! i (str "is an :invoke while the process already "
                                     "has a running operation"))
                        states)
                      (assoc states proc {:running op :crashed false}))

                    (:running st)
                    (assoc states proc {:running nil
                                        :crashed (or (:crashed st) (= t :info))})

                    :else
                    (do
                      (add! i "is a completion without a matching :invoke")
                      states))

                  :else
                  (do
                    (when (not= t :info)
                      (add! i (str "is a nemesis operation that does not have "
                                   ":type :info")))
                    (if (:running st)
                      (assoc states proc {:running nil :crashed false})
                      (assoc states proc {:running true :crashed false}))))]
            (recur (inc i) states')))))))

(defn validation-message
  "Formats a sequence of validation issues, limiting the number of lines."
  [issues]
  (let [limit 10
        shown (take limit issues)
        more  (- (count issues) (count shown))]
    (str "History validation failed:\n"
         (str/join "\n" (map #(str "  - " %) shown))
         (when (pos? more)
           (str "\n  ... and " more " more")))))

(defn validate-history
  "Checks that operations conform to the Jepsen history format and that client
  operations have the rows the requested model can check. In strict mode a
  violation throws an informative ex-info and aborts the check. Otherwise a
  warning is printed to stderr and checking proceeds."
  [model-name ops strict?]
  (let [hissues (history-issues ops)
        mismatch (model-mismatch model-name ops)
        issues (cond-> hissues
                 mismatch (conj (.getMessage mismatch)))]
    (when (seq issues)
      (let [msg (validation-message issues)]
        (if strict?
          (throw (ex-info msg
                          (cond-> {:history-invalid true}
                            mismatch (assoc :model-mismatch true
                                            :model model-name
                                            :candidate-models
                                            (:candidate-models
                                              (ex-data mismatch))))))
          (binding [*out* *err*]
            (println (str "Warning: " msg))))))))

(def opts
  "tools.cli options"

   ; General options.
  [   ["-m" "--model MODEL"
    "(General) A name of consistency model for checking."
    :validate [#(contains? models %)
               (str "Must be one of " (str/join ", " (sort (keys models))))]]
   ["-f" "--format FORMAT"
    "(General) Format of file with history. Either 'edn' or 'json'."
    :parse-fn history-read-fn
    :validate [identity
               (str "Must be one of " (str/join ", " (sort (keys history-read-fn))))]]
   ["-v" "--output OUTPUT"
    "(General) Output format. Either 'text' or 'json'. Defaults to 'text'."
    :default :text
    :parse-fn keyword
    :validate [#{:text :json} "Must be one of text, json"]]
   ["-h" "--help"
    "(General) Print usage."]
   [nil "--version"
    "(General) Print version and exit."]
   [nil "--strict"
    "(General) Exit with an error if a history does not match the selected model."
    :default false]

   ; Elle-specific options.
   ["-c" "--consistency-models CONSISTENCY-MODELS"
    "(Elle) A collection of consistency models we expect this history to obey."
    :default [:strict-serializable]
    :parse-fn str->keywords]
   ["-a" "--anomalies ANOMALIES"
    "(Elle) A collection of specific anomalies you'd like to look for."
    :default [:G0]
    :parse-fn str->keywords]
   ["-s" "--cycle-search-timeout CYCLE-SEARCH-TIMEOUT"
    "(Elle) Number of ms for searching a single SCC for a cycle."
    :default 1000
    :parse-fn #(Integer/parseInt %)]
   ["-d" "--directory DIRECTORY"
    "(Elle) Where to output files, if desired."
    :default nil]
   ["-p" "--plot-format PLOT-FORMAT"
    "(Elle) Either 'png' or 'svg'."
    :default :svg
    :parse-fn keyword]
   ["-t" "--plot-timeout PLOT-TIMEOUT"
    "(Elle) How many milliseconds will we wait to render a SCC plot?"
    :default 5000
    :parse-fn #(Integer/parseInt %)]
   ["-b" "--max-plot-bytes MAX-PLOT-BYTES"
    "(Elle) Maximum size of a cycle graph (in bytes of DOT)."
    :default 65536
    :parse-fn #(Integer/parseInt %)]

   ; Jepsen-specific options.
   ["-g" "--group-size GROUP-SIZE"
    "(Jepsen) A group size."
    :default 0
    :parse-fn #(Integer/parseInt %)]

   ; Bank-specific options.
   ["-n" "--allow-negative-balances"
    "(Bank) Allow negative balances in a bank model."
    :default false]
   ["" "--max-transfer MAX-TRANSFER"
    "(Bank) The largest transfer we'll try to execute."
    :parse-fn #(Integer/parseInt %)]
   ["-o" "--total-amount TOTAL-AMOUNT"
    "(Bank) Total amount to allocate."
    :parse-fn #(Integer/parseInt %)]

   ; Knossos-specific options.
   ; None.
   ])

(defn usage [options-summary]
  (->> ["elle-cli - command-line transactional safety checker."
        ""
        "Usage: elle-cli -m model [options] files"
        ""
        "Supported models:"
        "  rw-register - an checker for write-read registers."
        "  list-append - an checker for append and read histories."
        "  bank - a checker for bank histories."
        "  counter - a checker for counter histories."
        "  set - a checker for a set histories."
        "  set-full - a checker for a set histories."
        "  long-fork - a checker for an anomaly in parallel snapshot isolation."
        "  cas-register - a checker for CAS (Compare-And-Set) registers."
        "  mutex - a checker for a mutex histories."
        "  comments - a custom checker for a comments histories (experimental)."
        "  sequential - a custom checker for sequential histories (experimental)."
        ""
        "Options:"
        options-summary
        ""]
       (str/join \newline)))

(defn check-history
  "Check a specified history according to model specified by model name"
  [model-name ops options]

  (validate-history model-name ops (true? (:strict options)))

  (let [history (h/history ops)
        checker-fn (get models model-name)]
    (case model-name
       ; Operations in a histories passed to a Knossos additionally normalized,
       ; see src/knossos/cli.clj:read-history.
       "cas-register" (competition/analysis (checker-fn) (history/parse-ops history))
       "mutex" (competition/analysis (checker-fn) (history/parse-ops history))
       "comments" (jepsen-model/check (checker-fn) nil (history/parse-ops history) {})
       "sequential" (jepsen-model/check (checker-fn) {:key-count 4} (history/parse-ops history) {})
       "list-append" (checker-fn options history)
       "rw-register" (checker-fn options history)
       "bank" (jepsen-model/check-safe (checker-fn
         {:negative-balances? (get options :allow-negative-balances)
          :total-amount (get options :total-amount)
          :max-transfer (get options :max-transfer)
         })
         nil history)
       "counter" (jepsen-model/check-safe (checker-fn) nil history)
       "set" (jepsen-model/check-safe (checker-fn) nil history)
       "set-full" (jepsen-model/check-safe (checker-fn) nil history)
       "long-fork" (jepsen-model/check-safe (checker-fn (get options :group-size)) nil history))))

(defn read-fn-by-extension
  "Take a path to file and returns a function for reading that file."
  [filepath]
  (let [ext (second (re-find #"\.([a-zA-Z0-9]+)$" filepath))]
    (get history-read-fn ext)))

(defn lazy-contains? [coll key]
    (boolean (some #(= % key) coll)))

(defn -main
  [& args]
  (try
    (let [args (mapv #(if (= "--verbose" %) "--output json" %) args)
          {:keys [options arguments summary errors]} (cli/parse-opts args opts)
          model-name (:model options)
          read-history (:format options)
          results (atom (hash-map))
          help (:help options)]
      (when-not (empty? errors)
        (doseq [e errors]
          (println e))
        (System/exit 1))

      (when (:version options)
        (println (str "elle-cli " (version)))
        (System/exit 0))

      (if (or (nil? model-name) (true? help)) (
          (println (usage summary))
          (System/exit 0)))

      (doseq [filepath arguments]
        (if (not (.exists (io/as-file filepath)))
          (throw (Exception. (format "File not found: %s" filepath))))

        (let [read-history  (or read-history (read-fn-by-extension filepath))
              ops           (read-history filepath)
              analysis      (check-history model-name ops options)
              validness     (:valid? analysis)
              validness     (if (keyword? validness) (name validness) validness)]

        (swap! results assoc filepath validness)

        (if (= :json (:output options))
          (json/pprint analysis)
          (println filepath "\t" validness))))

      (System/exit ({true 1 false 0} (lazy-contains? (vals @results) false))))

    (catch clojure.lang.ExceptionInfo e
      (if (or (true? (:model-mismatch (ex-data e)))
              (true? (:history-invalid (ex-data e))))
        (do (binding [*out* *err*]
              (println (.getMessage e)))
            (System/exit 1))
        (do (println)
            (.printStackTrace e)
            (System/exit 255))))

    (catch Throwable t
      (println)
      (.printStackTrace t)
      (System/exit 255))))
