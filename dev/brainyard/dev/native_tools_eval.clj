;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.dev.native-tools-eval
  "Native tool_use against the tool-calls field, on one model (byj-2m9.1).

      REPS=1 [TASKS=port,fix-mean] jolt -A:dev -m brainyard.dev.native-tools-eval [field|native|forced …]

  byj asks for a tool call as an entry of its reply's `tool-calls` field
  (divergence `tool-only-signature`); Anthropic's API, and Bedrock's for an
  Anthropic model, can instead be given the tools and answer with `tool_use`
  blocks. The case for native calls is that a reply the parser cannot use —
  a FORMAT ERROR and the repair turn it costs — goes away, the arguments
  are checked against each tool's schema by the provider, and a model that
  sees the schemas up front need not ask `get-tool-info` for them. The case
  against is a second protocol beside the field every other provider uses.

  Both arms run the same tasks on Bedrock's Claude Haiku 4.5 through the
  aws CLI's `invoke-model`, the prompt cached the same way, in a fresh copy
  of one small fixture project, with the same six tools and
  `:permission-mode :auto-approve`, so no classifier call is mixed in:

  - `field` is byj as it is.
  - `native` is a provider format registered here and nowhere else
    (`::native`): the same messages, an overlay at the end of the system
    prompt saying the tools are called with tool use, and the tools given
    as Anthropic `tools` with their input schemas. Its `tool_use` blocks
    are turned back into the reply byj reads — the `tool-calls` field — so
    the loop, the tools and the grading are the same code.

  Every task is graded by a script: an answer matched against the fixture's
  own text, or a file the agent had to change checked by running it.
  Results append to `target/native-tools-eval/results.edn`."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.agent :as agent]
            [brainyard.discovery :as discovery]
            [brainyard.effect :as fx]
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [brainyard.projects :as projects]
            [brainyard.tools :as tools]
            [jolt.process :as p]))

(def model "us.anthropic.claude-haiku-4-5-20251001-v1:0")

;; --- the fixture --------------------------------------------------------------------------

(def fixture
  {"README.md" "# ledger\n\nA small invoicing library. Run the checks with `python3 -m unittest`.\n"
   "src/ledger/__init__.py" ""
   "src/ledger/config.py" "DEFAULT_PORT = 8417\nMAX_RETRIES = 5\nTIMEOUT = 12.5\n"
   "src/ledger/invoice.py" (str "from ledger.config import MAX_RETRIES\n\n"
                                "def invoice_total(lines, tax_rate):\n"
                                "    \"\"\"Sum of quantity * unit price, with tax.\"\"\"\n"
                                "    subtotal = sum(q * p for q, p in lines)\n"
                                "    # TODO: round to cents\n"
                                "    return subtotal * (1 + tax_rate)\n\n"
                                "def retries():\n    return MAX_RETRIES\n")
   "src/ledger/mathx.py" (str "def mean(xs):\n"
                              "    \"\"\"The arithmetic mean of a non-empty list.\"\"\"\n"
                              "    return sum(xs) / (len(xs) - 1)\n\n"
                              "def clamp(x, lo, hi):\n    return max(lo, min(x, hi))\n")
   "src/ledger/parse.py" (str "from ledger import helpers\n\n"
                              "def parse_line(line):\n"
                              "    \"\"\"'qty x price' -> (qty, price); an empty line -> None.\"\"\"\n"
                              "    line = line.strip()\n"
                              "    if not line:\n        return None\n"
                              "    # TODO: accept a comma as the decimal separator\n"
                              "    q, p = line.split('x')\n"
                              "    return (int(q), helpers.money(p))\n")
   "src/ledger/helpers.py" (str "from ledger.config import TIMEOUT\n\n"
                                "def money(s):\n    return float(s.strip())\n")
   "src/ledger/text.py" "def shout(s):\n    return s.upper() + '!'\n"
   "tests/__init__.py" ""
   "tests/test_invoice.py" (str "import unittest, sys\nsys.path.insert(0, 'src')\n"
                                "from ledger.invoice import invoice_total\n\n"
                                "class T(unittest.TestCase):\n"
                                "    def test_total(self):\n        self.assertAlmostEqual(invoice_total([(2, 5.0)], 0.1), 11.0)\n"
                                "    def test_cents(self):\n        self.assertEqual(invoice_total([(1, 0.1), (2, 0.1)], 0), 0.3)\n")
   "tests/test_parse.py" (str "import unittest, sys\nsys.path.insert(0, 'src')\n"
                              "from ledger.parse import parse_line\n\n"
                              "class T(unittest.TestCase):\n"
                              "    def test_line(self):\n        self.assertEqual(parse_line('3x2.5'), (3, 2.5))\n"
                              "    def test_blank(self):\n        self.assertIsNone(parse_line('  '))\n"
                              "    def test_spaces(self):\n        self.assertEqual(parse_line(' 1 x 4 '), (1, 4.0))\n")})

(defn- setup! [dir]
  (doseq [f (reverse (file-seq (io/file dir)))] (.delete ^java.io.File f))
  (doseq [[path text] fixture]
    (let [f (io/file dir path)] (io/make-parents f) (spit f text))))

(defn- py
  "Run python3 in `dir`; true when it exits 0."
  [dir & args]
  (zero? (:exit (apply fx/sh {:dir dir :out :string :err :string} "python3" args))))

(defn- answer-has [re] (fn [_ answer] (boolean (re-find re (str answer)))))

(def tasks
  "Five questions, five changes. A question's answer is in the fixture
  above; a change is checked by running what it changed."
  [{:id :port :prompt "What is the default port this project listens on? Answer with just the number."
    :check (answer-has #"\b8417\b")}
   {:id :total-fn :prompt "Which function computes an invoice's total, and in which file is it? Answer as function-name file-path."
    :check (answer-has #"invoice_total[\s\S]*invoice\.py")}
   {:id :py-count :prompt "How many .py files are there under src/ (including __init__.py)? Answer with just the number."
    :check (answer-has #"\b7\b")}
   {:id :timeout-via :prompt "Which module in src/ledger imports helpers, and what is the TIMEOUT that helpers imports? Answer as module-name value."
    :check (answer-has #"parse[\s\S]*12\.5")}
   {:id :tests-count :prompt "Run the project's tests and tell me how many tests ran. Answer with just the number."
    :check (answer-has #"\b5\b")}
   {:id :fix-mean :prompt "mean() in src/ledger/mathx.py is wrong. Fix it."
    :check (fn [dir _] (py dir "-c" "import sys; sys.path.insert(0,'src'); from ledger.mathx import mean; assert mean([1,2,3]) == 2 and mean([4]) == 4"))}
   {:id :slugify :prompt "Add a function slugify(s) to src/ledger/text.py that lowercases s, trims it, and replaces each run of spaces with a single '-'."
    :check (fn [dir _] (py dir "-c" "import sys; sys.path.insert(0,'src'); from ledger.text import slugify, shout; assert slugify('  Hello  Big World ') == 'hello-big-world' and shout('a') == 'A!'"))}
   {:id :rename :prompt "Rename the constant MAX_RETRIES to RETRY_LIMIT everywhere under src/, keeping the code working."
    :check (fn [dir _] (and (py dir "-c" "import sys; sys.path.insert(0,'src'); from ledger.invoice import retries; from ledger.config import RETRY_LIMIT; assert retries() == 5")
                            (not (str/includes? (str (slurp (io/file dir "src/ledger/config.py")) (slurp (io/file dir "src/ledger/invoice.py"))) "MAX_RETRIES"))))}
   {:id :todos :prompt "Write TODO.md at the project root listing every TODO comment under src/, one per line, as file:line: text."
    :check (fn [dir _] (let [f (io/file dir "TODO.md")]
                         (and (.exists f) (let [s (slurp f)] (and (str/includes? s "round to cents") (str/includes? s "comma"))))))}
   {:id :fix-test :prompt "One test in tests/ fails. Find it and fix the code under src/ so every test passes; do not change the tests."
    :check (fn [dir _] (and (py dir "-m" "unittest" "-q")
                            (every? #(= (get fixture %) (slurp (io/file dir %))) ["tests/test_invoice.py" "tests/test_parse.py"])))}])

;; --- the native arm -----------------------------------------------------------------------

(def native-overlay
  "What the native arm's system prompt ends with: the rest of it is byj's,
  word for word, and says `tool-calls` throughout."
  (str "## Tool use\n\n"
       "In this run the tools are called with tool use — the API's own tool calls, "
       "each tool given to you with its input schema — and not through `tool-calls`. "
       "Wherever these instructions say to put a call in `tool-calls`, make it as a tool use instead, "
       "and leave the `tool-calls` field empty. Write your reasoning as text before the calls. "
       "When you answer, reply with the JSON object alone, `tool-calls` empty."))

(def tool-names #{"bash" "read-file" "write-file" "update-file" "grep" "list-dir"})

(def eval-tools (filterv #(tool-names (:name %)) tools/builtin-tools))

(defn- described
  "A tool's input schema as JSON Schema with each argument's `:desc`, which
  `schema/json-schema` leaves out, as its description."
  [form]
  (let [js (brainyard.schema/json-schema form)
        descs (when (and (vector? form) (= :map (first form)))
                (into {} (for [[k a b] (rest form)
                               :let [props (if (map? a) a {})
                                     child (if (map? a) b a)
                                     d (or (:desc props) (when (vector? child) (:desc (second child))))]
                               :when d]
                           [(name k) d])))]
    (update js :properties (fn [ps] (into {} (for [[k v] ps] [k (cond-> v (get descs k) (assoc :description (get descs k)))]))))))

(defn- wire-name
  "An argument name as the API takes one, `^[a-zA-Z0-9_.-]{1,64}$`: byj's
  `all?` is refused (measured, ValidationException), so `?` is sent as `_p`."
  [k]
  (str/replace (name k) "?" "_p"))

(defn native-tools
  "The tools the native arm is given: the six, and the discovery tools every
  turn has bound beside them (brainyard's bootstrap tools), each argument
  under its `wire-name`."
  []
  (vec (for [t (concat eval-tools discovery/discovery-tools)
             :let [js (described (:input-schema t))]]
         {:name (:name t) :description (str (:description t))
          :input_schema (cond-> (update js :properties #(into {} (for [[k v] %] [(wire-name k) v])))
                          (:required js) (update :required #(mapv wire-name %)))})))

(defn- unwire
  "A tool_use's input with each argument under byj's own name again."
  [tool-name input]
  (let [t (first (filter #(= tool-name (:name %)) (concat eval-tools discovery/discovery-tools)))
        names (when t (keys (:properties (brainyard.schema/json-schema (:input-schema t)))))
        back (into {} (for [k names] [(wire-name k) (name k)]))]
    (into {} (for [[k v] input] [(get back (name k) (name k)) v]))))

(def native-stats (atom {}))

(defn- native-reply
  "A reply with tool_use blocks as byj reads one: the calls in `tool-calls`,
  the text beside them the reasoning (its own `reasoning` when it is the
  JSON object). Without tool use the text is the reply, read as always."
  [text uses]
  (if (empty? uses)
    text
    (let [parsed (try (json/parse-json-response text) (catch Throwable _ nil))]
      (when (seq (:tool-calls parsed)) (swap! native-stats update :field-calls-too (fnil inc 0)))
      (json/write-str {:reasoning (or (:reasoning parsed) (str/trim text))
                       :tool-calls (mapv (fn [u] {:name (:name u) :args (unwire (:name u) (or (:input u) {}))}) uses)
                       :answer "" :goal-achieved false :next-user-prompt ""}))))

(defmethod llm/chat* ::native [lm messages _opts]
  (let [messages (update messages 0 (fn [m] (-> m
                                                 (update :content str "\n\n" native-overlay)
                                                 (cond-> (:parts m) (update :parts conj ["native-tools" native-overlay])))))
        dir (io/file (System/getProperty "java.io.tmpdir") (str "byj-native-" (random-uuid)))
        _ (.mkdirs dir)
        body-file (.getPath (io/file dir "body.json"))
        out-file (.getPath (io/file dir "out.json"))]
    (try
      (spit body-file (json/write-str (assoc (llm/bedrock-body lm messages) :tools (native-tools))))
      (let [r (fx/run-value!! (apply fx/process-task {:out :string :err :string} (llm/bedrock-args lm true body-file out-file)))]
        (when-not (zero? (:exit r))
          (throw (ex-info (str "bedrock call failed: " (str/trim (str (:err r))))
                          {:retryable? (boolean (re-find #"Throttling|ServiceUnavailable" (str (:err r))))})))
        (let [resp (json/read-str (slurp out-file))
              blocks (:content resp)
              text (str/join "\n" (keep #(when (= "text" (:type %)) (:text %)) blocks))
              uses (filterv #(= "tool_use" (:type %)) blocks)]
          (swap! native-stats #(-> % (update :calls (fnil inc 0)) (update :tool-uses (fnil + 0) (count uses))
                                   (cond-> (and (seq uses) (str/blank? text)) (update :uses-without-text (fnil inc 0)))))
          {:content (native-reply text uses) :usage (llm/anthropic-usage (:usage resp))}))
      (finally (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))))))

;; --- the forced arm (byj-tvpt) ----------------------------------------------------------------
;; The reply's own schema as one tool, `tool_choice` forcing it: the shape
;; enforced by the API, as `claude -p` enforces it with StructuredOutput,
;; on the field's one protocol. The prompt is byj's, word for word.

(def forced-stats (atom {}))

(defmethod llm/chat* ::forced [lm messages {:keys [json-schema]}]
  (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "byj-forced-" (random-uuid)))
        _ (.mkdirs dir)
        body-file (.getPath (io/file dir "body.json"))
        out-file (.getPath (io/file dir "out.json"))]
    (try
      (spit body-file (json/write-str (assoc (llm/bedrock-body lm messages)
                                             :tools [{:name "reply" :description "Your reply, in the response format."
                                                      :input_schema json-schema}]
                                             :tool_choice {:type "tool" :name "reply"})))
      (let [r (fx/run-value!! (apply fx/process-task {:out :string :err :string} (llm/bedrock-args lm true body-file out-file)))]
        (when-not (zero? (:exit r))
          (throw (ex-info (str "bedrock call failed: " (str/trim (str (:err r))))
                          {:retryable? (boolean (re-find #"Throttling|ServiceUnavailable" (str (:err r))))})))
        (let [resp (json/read-str (slurp out-file))
              use (first (filter #(= "tool_use" (:type %)) (:content resp)))]
          (swap! forced-stats #(cond-> (update % :calls (fnil inc 0)) (nil? use) (update :no-reply-tool (fnil inc 0))))
          {:content (if use (json/write-str (:input use)) (str/join (keep :text (:content resp))))
           :usage (llm/anthropic-usage (:usage resp))}))
      (finally (doseq [f (reverse (file-seq dir))] (.delete ^java.io.File f))))))

;; --- a run ------------------------------------------------------------------------------------

(defn lm-for [arm]
  (cond-> (llm/create-lm :bedrock #(System/getenv %) {:model model :stream? false})
    (= arm :native) (assoc :format ::native)
    (= arm :forced) (assoc :format ::forced)))

(defn run-task [arm {:keys [id prompt check]}]
  (let [dir (.getCanonicalPath (io/file "target/native-tools-eval" (name arm) (name id)))
        _ (setup! dir)
        _ (reset! native-stats {})
        _ (reset! forced-stats {})
        counts (atom {})
        t0 (System/currentTimeMillis)
        bump (fn [k] (swap! counts update k (fnil inc 0)))
        r (try
            (agent/ask prompt {:lm (lm-for arm)
                               :tools eval-tools
                               :config {:working-dir dir :project-dir dir :permission-mode :auto-approve
                                        :max-iterations 15 :builtin-agents? false :mcp-servers {}}
                               :on-event (fn [e d]
                                           (case e
                                             :agent.repair/llm-error (bump (keyword (str "error-" (name (or (get-in d [:data :kind]) :call)))))
                                             :agent.repair/no-action (bump :no-action)
                                             ;; a reply that writes tool calls as prose — Claude's own
                                             ;; <function_calls> markup — and goes on as if they ran:
                                             ;; parsed, it is no FORMAT ERROR, and nothing ran
                                             :agent.llm/response (when (re-find #"<function_calls>|<invoke[ >]" (str (:content d)))
                                                                   (bump :prose-calls))
                                             :agent.tools/calls (doseq [c (:tool-calls d)]
                                                                  (bump :tool-calls)
                                                                  (when (= "get-tool-info" (:tool-name c)) (bump :get-tool-info)))
                                             :agent.tools/results (doseq [x (:results d)]
                                                                    (when (or (:error x) (get-in x [:result :error])) (bump :tool-errors)))
                                             nil))})
            (catch Throwable e {:error (ex-message e)}))
        ok (boolean (and (not (:error r)) (try (check dir (:answer r)) (catch Throwable _ false))))]
    ;; the run's project leaves the person's registry once graded
    (projects/remove-project! (projects/projects-root) (projects/project-slug dir))
    (merge {:arm arm :task id
            :ok ok
            :iterations (:iterations r) :llm-calls (get-in r [:usage :llm-calls])
            :input-tokens (get-in r [:usage :input-tokens]) :output-tokens (get-in r [:usage :output-tokens])
            :cost (get-in r [:usage :cost]) :terminated-by (:terminated-by r) :error (:error r)
            :answer (some-> (:answer r) str (subs 0 (min 160 (count (str (:answer r))))))
            :elapsed-ms (- (System/currentTimeMillis) t0)}
           @counts
           (when (= arm :native) {:native @native-stats})
           (when (= arm :forced) {:forced @forced-stats}))))

(defn- sum [rs k] (reduce + 0 (keep k rs)))

(defn -main [& arms]
  (let [out (io/file "target/native-tools-eval/results.edn")
        reps (or (some-> (System/getenv "REPS") parse-long) 1)
        arms (or (seq (map keyword arms)) [:field :native])
        rows (atom [])]
    (.mkdirs (.getParentFile out))
    (doseq [rep (range reps)
            task (if-let [only (System/getenv "TASKS")]
                   (filter #((set (map keyword (str/split only #","))) (:id %)) tasks)
                   tasks)
            arm arms]
      (let [r (assoc (run-task arm task) :rep rep)]
        (swap! rows conj r)
        (spit out (str (pr-str r) "\n") :append true)
        (println (format "r%d %-7s %-12s %s it=%-2s calls=%-2s tools=%-2s gti=%-2s malformed=%s prose-calls=%s $%.4f %s"
                         rep (name arm) (name (:task r)) (if (:ok r) "ok  " "FAIL")
                         (:iterations r) (:llm-calls r) (:tool-calls r 0) (:get-tool-info r 0)
                         (:error-malformed r 0) (:prose-calls r 0) (double (or (:cost r) 0))
                         (str/replace (str (or (:error r) (:answer r))) #"\s+" " ")))
        (flush)))
    (println)
    (doseq [arm arms]
      (let [rs (filter #(= arm (:arm %)) @rows)]
        (println (format "%-7s solved %d/%d  llm-calls %d  tool-calls %d  get-tool-info %d  malformed %d  prose-calls %d  empty %d  no-action %d  tool-errors %d  in %d  out %d  $%.4f  %.0f s"
                         (name arm) (count (filter :ok rs)) (count rs) (sum rs :llm-calls) (sum rs :tool-calls)
                         (sum rs :get-tool-info) (sum rs :error-malformed) (sum rs :prose-calls) (sum rs :error-empty) (sum rs :no-action)
                         (sum rs :tool-errors) (sum rs :input-tokens) (sum rs :output-tokens) (double (sum rs :cost))
                         (/ (sum rs :elapsed-ms) 1000.0)))))
    (System/exit 0)))
