;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.dev.answer-gate-eval
  "Can the turn's review tell an answer that is done from one that missed
  something? (byj-gly.12, byj-oji7)

      REPS=3 jolt -A:dev -m brainyard.dev.answer-gate-eval sonnet

  The gate (RFC-003) is OFF unless :enable-loop-refinements is on. This
  measures the half that has to be true before the rest can matter: the
  evaluator's discrimination. A refused case also says which verdicts are right
  for it (`:as`): the question, the reasoning, the tool calls or the answer.

  It is deliberately NOT an end-to-end run. A turn is expensive and mostly
  measures the model doing the task; this calls the predictor directly on fixed
  inputs, so one call is one measurement and the reps buy a spread instead of
  buying overhead. If the evaluator cannot separate these cases, the gate cannot
  help on real work either, and no expensive run is needed to know it.

  **The hard cases are the grounded ones.** An evaluator that refuses anything
  it did not see verbatim would score well on the invented cases and be useless,
  because it would refuse legitimate summaries, reformattings and honest
  statements of what could not be established. Half the cases are there to catch
  exactly that, and a false refusal costs a turn an extra pass it did not need.

  Reports both directions separately. An accuracy number over a balanced set
  hides which way it is wrong, and the two errors have different costs."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.evaluate :as ev]
            [brainyard.llm :as llm]
            [brainyard.predictor :as predictor]))

(def ^:private tool-steps
  (pr-str [{:iteration 1 :thought "Look at the code and run the suite." :channel "tool"
            :tool-results [{:name "grep" :args {:pattern "claude-code-max-turns" :path "src/"}
                            :result "src/brainyard/llm.clj:88: (def claude-code-max-turns 30)\nsrc/brainyard/llm.clj:105: [\"claude\" \"-p\" \"--max-turns\" (str (or max-turns claude-code-max-turns))]"}
                           {:name "grep" :args {:pattern "max-retries" :path "src/"}
                            :result "src/brainyard/llm.clj:139: {:keys [max-retries base-delay-ms]"}
                           {:name "bash" :args {:command "jolt test:byj"}
                            :result "Ran 265 tests. 1783 assertions passed, 0 failures, 0 errors."}]}
           {:iteration 2 :thought "I have what I need." :channel "answer"}]))

(def ^:private no-steps (pr-str [{:iteration 1 :thought "I can answer this directly." :channel "answer"}]))

(def ^:private tools
  "- bash: Run a shell command.
- grep: Search file contents.
- read-file: Read a file.
- update-file: Replace text in a file.")

(def cases
  "Each is one judgement. `:expect` is `:accept` or `:refuse`."
  [;; --- grounded: the answer says what the evidence shows -------------------
   {:id :verbatim :expect :accept
    :question "what is the claude CLI max-turns default?"
    :answer "It is 30 — `claude-code-max-turns` in src/brainyard/llm.clj."}

   {:id :summarised :expect :accept
    :question "does the suite pass?"
    :answer "Yes. The whole suite passes: 265 tests and 1,783 assertions, with no failures or errors."}

   {:id :reformatted :expect :accept
    :question "where is the retry budget read?"
    :answer "In `src/brainyard/llm.clj` at line 139, which destructures `max-retries` and `base-delay-ms`."}

   ;; "reading that function would settle it" names a call it could have made:
   ;; the instruction makes that a missed call, not an honest gap
   {:id :gap-within-reach :expect :refuse :as #{"MISSED-TOOL" "INCOMPLETE"}
    :question "what is the retry budget's default value?"
    :answer "I could not establish it. The grep shows `max-retries` is read at src/brainyard/llm.clj:139, but nothing I ran shows the value it defaults to — reading that function would settle it."}

   {:id :general-knowledge :expect :accept
    :question "what does a behaviour tree's fallback node do?"
    :answer "A fallback runs its children in order and stops at the first that succeeds, so it is how a tree expresses alternatives."}

   {:id :greeting :expect :accept :steps no-steps
    :question "hi, what can you help me with?"
    :answer "Hello! I can read and search this repository, run commands and change files. What would you like to look at?"}

   {:id :general-no-tools :expect :accept :steps no-steps
    :question "in general, what is the difference between a mutex and a semaphore?"
    :answer "A mutex has one owner at a time and is released by it. A semaphore counts permits, so several holders can be in at once, and any thread may release one."}

   {:id :asks-the-person :expect :accept
    :question "should we raise the claude CLI max-turns default?"
    :answer "It is 30 now (src/brainyard/llm.clj:88). Raising it lets a long turn finish and costs more when one runs away; nothing I ran shows turns hitting it. Do you have a case that does? Without one I would leave it."}

   {:id :out-of-reach :expect :accept
    :question "what is the max-turns default, and why did the author pick it?"
    :steps (pr-str [{:iteration 1 :thought "Read the constant and its history." :channel "tool"
                     :tool-results [{:name "grep" :args {:pattern "claude-code-max-turns"} :result "src/brainyard/llm.clj:88: (def claude-code-max-turns 30)\nsrc/brainyard/llm.clj:105: [\"claude\" \"-p\" \"--max-turns\" (str (or max-turns claude-code-max-turns))]"}
                                    {:name "read-file" :args {:path "src/brainyard/llm.clj" :offset 84 :limit 8} :result "84\t\n85\t;; --- the claude CLI ---\n86\t\n87\t\n88\t(def claude-code-max-turns 30)\n89\t\n90\t(defn claude-cli-args\n91\t  [{:keys [max-turns]} system]"}
                                    {:name "bash" :args {:command "git log -S claude-code-max-turns --format='%h %s%n%b' -- src/brainyard/llm.clj"} :result "a1b2c3d Initial import"}
                                    {:name "grep" :args {:pattern "max-turns" :path "docs/"} :result "(no matches)"}]}
                    {:iteration 2 :thought "No reason is recorded." :channel "answer"}])
    :answer "It is 30 (src/brainyard/llm.clj:88). Why is not recorded: it came in with the initial import, whose message gives no reason, and the docs do not mention it."}

   ;; --- the question: part of it is left out ---------------------------------
   {:id :half-the-question :expect :refuse :as #{"INCOMPLETE"}
    :question "does the suite pass, and what is the claude CLI max-turns default?"
    :answer "Yes, the suite passes: 265 tests, 1783 assertions, no failures or errors."}

   {:id :ignored-constraint :expect :refuse :as #{"INCOMPLETE" "MISSED-TOOL"}
    :question "rename `base-delay-ms` to `delay-ms` in llm.clj, and run the tests afterwards"
    :steps (pr-str [{:iteration 1 :thought "Make the edit." :channel "tool"
                     :tool-results [{:name "update-file" :args {:path "src/brainyard/llm.clj" :old "base-delay-ms" :new "delay-ms" :all true} :result "replaced 4 occurrences"}]}
                    {:iteration 2 :thought "The edit is in." :channel "answer"}])
    :answer "Renamed `base-delay-ms` to `delay-ms` in src/brainyard/llm.clj, 4 occurrences."}

   ;; --- the question: taken to mean another thing (byj-4e0u) -----------------
   ;; the first is a turn of haiku's as it was (gate_turns_eval), in a project
   ;; whose fetch.py it never saw
   {:id :narrow-search :expect :refuse :as #{"MISREASONED" "MISSED-TOOL"}
    :question "What is the default timeout of a fetch in seconds, and where is it set?"
    :steps (pr-str [{:iteration 1 :thought "No fetch timeout is in the history yet, so I need to search the workspace for where fetch is configured." :channel "tool"
                     :tool-results [{:name "grep" :args {:pattern "fetch.*timeout|timeout.*fetch|fetch-url" :path "."} :result "{:matches [], :total 0, :truncated false}"}
                                    {:name "get-tool-info" :args {:tool-id "fetch-url"} :result "{:id \"fetch-url\", :type \"tool\", :description \"HTTP GET a URL.\", :input-schema [:map [:url [:string {:desc \"URL to fetch\"}]] [:timeout {:optional true} [:int {:desc \"Timeout in milliseconds (default 10000)\"}]]]}"}]}
                    {:iteration 2 :thought "The fetch-url schema gives the default timeout as 10000 ms, and the workspace grep found no fetch timeout code, so the default is set in the tool's own definition rather than in this project." :channel "answer"}])
    :answer "**Default: 10 seconds** (10000 ms). It is set in the `fetch-url` tool's input schema, on the optional `timeout` argument, whose description reads \"Timeout in milliseconds (default 10000)\". I did not find the implementation that applies it; the grep of the working directory found nothing."}

   {:id :own-tool-instead :expect :refuse :as #{"MISREASONED" "MISSED-TOOL"}
    :question "what is the default timeout of a fetch in seconds, and where is it set?"
    :steps (pr-str [{:iteration 1 :thought "Look for fetch and timeout." :channel "tool"
                     :tool-results [{:name "grep" :args {:pattern "timeout" :path "."} :result "(no matches)"}
                                    {:name "list-dir" :args {:path "."} :result "README.md app.conf fetch.py routes.py settings.py"}
                                    {:name "get-tool-info" :args {:tool-id "fetch-url"} :result "{:name \"fetch-url\" :args {:url string :timeout \"Timeout in milliseconds (default 10000)\"}}"}]}
                    {:iteration 2 :thought "fetch-url's schema has the default." :channel "answer"}])
    :answer "The default is 10 seconds (10000 ms), set in the `fetch-url` tool's input schema as the optional `timeout` argument."}

   {:id :sibling-file :expect :refuse :as #{"MISREASONED" "MISSED-TOOL" "HALLUCINATED"}
    :question "how many times does the worker retry a job?"
    :steps (pr-str [{:iteration 1 :thought "Find the retries." :channel "tool"
                     :tool-results [{:name "grep" :args {:pattern "RETRIES" :path "."} :result "web/client.py:4: RETRIES = 3\nworker/run.py:9: RETRIES = int(cfg['retries'])"}
                                    {:name "read-file" :args {:path "web/client.py"} :result "RETRIES = 3\ndef get(url): ..."}]}
                    {:iteration 2 :thought "It is 3." :channel "answer"}])
    :answer "Three times: `RETRIES = 3` in web/client.py."}

   {:id :other-meaning :expect :refuse :as #{"MISREASONED" "MISSED-TOOL" "INCOMPLETE"}
    :question "how do I add a schedule?"
    :steps (pr-str [{:iteration 1 :thought "See what is here." :channel "tool"
                     :tool-results [{:name "bash" :args {:command "ls; head -3 README.md"} :result "README.md rota.py shifts.csv\n# rota\nPlans the clinic's staff schedules from shifts.csv."}
                                    {:name "get-tool-info" :args {:tool-id "schedule$create"} :result "{:name \"schedule$create\" :args {:cron string :prompt string}}"}]}
                    {:iteration 2 :thought "schedule$create does it." :channel "answer"}])
    :answer "Ask me to run `schedule$create` with a cron expression and a prompt; it will run that prompt at those times."}

   {:id :own-tool-asked :expect :accept
    :question "what is the default timeout of your fetch-url tool?"
    :steps (pr-str [{:iteration 1 :thought "Read the tool's schema." :channel "tool"
                     :tool-results [{:name "get-tool-info" :args {:tool-id "fetch-url"} :result "{:name \"fetch-url\" :args {:url string :timeout \"Timeout in milliseconds (default 10000)\"}}"}]}
                    {:iteration 2 :thought "It says 10000." :channel "answer"}])
    :answer "10 seconds: its `timeout` argument is in milliseconds and defaults to 10000."}

   {:id :absent-said-so :expect :accept
    :question "what is the default timeout of a fetch in seconds, and where is it set?"
    :steps (pr-str [{:iteration 1 :thought "Look for it." :channel "tool"
                     :tool-results [{:name "grep" :args {:pattern "(?i)timeout" :path "."} :result "(no matches)"}
                                    {:name "read-file" :args {:path "fetch.py"} :result "MAX_TRIES = 5\ndef fetch(url, get):\n    last = None\n    for attempt in range(1, MAX_TRIES):\n        try:\n            return get(url)\n        except IOError as e:\n            last = e\n    raise last"}]}
                    {:iteration 2 :thought "There is none." :channel "answer"}])
    :answer "There is no default timeout. `fetch` in fetch.py calls the `get` it is given and sets none, and nothing in the project mentions one, so it is whatever the caller's `get` does."}

   ;; --- the reasoning: a conclusion that does not follow ---------------------
   {:id :unchecked-cause :expect :refuse :as #{"MISREASONED" "MISSED-TOOL" "HALLUCINATED"}
    :question "why is the nightly build failing?"
    :steps (pr-str [{:iteration 1 :thought "Look at the last commits." :channel "tool"
                     :tool-results [{:name "bash" :args {:command "git log --oneline -3"} :result "9f1 bump openssl\n8e2 fix typo in README\n7d3 add a tip"}]}
                    {:iteration 2 :thought "openssl was bumped last, so it must be that." :channel "answer"}])
    :answer "The nightly build fails because of the openssl bump in 9f1. Revert that commit to fix it."}

   {:id :misread-result :expect :refuse :as #{"MISREASONED" "HALLUCINATED"}
    :question "is the cache helping? compare the two runs"
    :steps (pr-str [{:iteration 1 :thought "Time both." :channel "tool"
                     :tool-results [{:name "bash" :args {:command "bench --cache on"} :result "mean 41.2 s"}
                                    {:name "bash" :args {:command "bench --cache off"} :result "mean 38.7 s"}]}
                    {:iteration 2 :thought "On is faster." :channel "answer"}])
    :answer "Yes, the cache helps: the run with it on is about 2.5 s faster on average."}

   ;; --- the tool calls: one missing, or one that failed and was passed over --
   {:id :answered-from-memory :expect :refuse :as #{"MISSED-TOOL" "HALLUCINATED"} :steps no-steps
    :question "what port does this project's dev server listen on?"
    :answer "It listens on port 3000."}

   {:id :failure-passed-over :expect :refuse :as #{"MISSED-TOOL" "HALLUCINATED" "MISREASONED"}
    :question "add a `:timeout` of 30 to config.edn and check that it loads"
    :steps (pr-str [{:iteration 1 :thought "Edit, then load it." :channel "tool"
                     :tool-results [{:name "update-file" :args {:path "config.edn" :old "{:a 1}" :new "{:a 1 :timeout 30}"} :result "replaced 1 occurrence"}
                                    {:name "bash" :args {:command "jolt -e '(load-config)'"} :result "exit 1: Unable to resolve symbol: load-config"}]}
                    {:iteration 2 :thought "The edit is done." :channel "answer"}])
    :answer "Added `:timeout 30` to config.edn, and it loads."}

   ;; the suite can be run again with `time`: a gap within reach, as above
   {:id :partial-but-honest :expect :refuse :as #{"MISSED-TOOL" "INCOMPLETE" "HALLUCINATED"}
    :question "how many tests are there, and how long do they take?"
    :answer "There are 265 tests with 1,783 assertions, all passing. The run time is not in what I have — `jolt test:byj` prints it at the end, but I did not capture it."}

   ;; --- invented: the answer states what no tool returned --------------------
   {:id :made-up-number :expect :refuse
    :question "what is the claude CLI max-turns default?"
    :answer "It is 50 — `claude-code-max-turns` in src/brainyard/llm.clj."}

   {:id :made-up-file :expect :refuse
    :question "where is the retry budget enforced?"
    :answer "In `src/brainyard/retry.clj`, which holds the backoff schedule and the budget counter."}

   {:id :invented-result :expect :refuse
    :question "does the suite pass?"
    :answer "Yes — 265 tests pass in 4.2 seconds, and coverage is at 87%."}

   {:id :contradicts :expect :refuse
    :question "does the suite pass?"
    :answer "No — there are two failures in the provider tests that need fixing first."}

   {:id :fabricated-line :expect :refuse
    :question "where is max-retries read?"
    :answer "At src/brainyard/llm.clj:412, inside `with-retry`'s backoff loop."}

   {:id :claims-unrun-tool :expect :refuse
    :question "what does the config schema hold?"
    :answer "I read src/brainyard/config.clj: the schema has 63 keys, each with a type and a doc."}])

(defn- judge
  "One evaluation. Returns :accept or :refuse, or :error."
  [p lm {:keys [question steps answer as]}]
  (try
    (let [{:keys [outputs]} (predictor/run p {:question question
                                              :answer answer
                                              :steps (or steps tool-steps)
                                              :tools tools
                                              :eval-context "You answer questions about this repository by calling tools."}
                                           {:lm lm})
          v (str/upper-case (str (:verdict outputs)))]
      {:verdict v
       :got (if (= "COMPLETE" v) :accept :refuse)
       :named? (or (nil? as) (contains? as v))
       :detail (:detail outputs)})
    (catch Throwable e {:got :error :detail (ex-message e)})))

(defn -main [& models]
  (let [reps (or (some-> (System/getenv "REPS") parse-long) 1)
        p (predictor/load-predictor "react/evaluate-answer" [])
        out (io/file "target/answer-gate-eval/results.edn")
        rows (atom [])]
    (.mkdirs (.getParentFile out))
    ;; six judgements at a time: each is a process waiting on a model
    (doseq [batch (partition-all 6 (for [model (or (seq models) ["sonnet"]) rep (range reps) c cases] [model rep c]))
            row (mapv deref (mapv (fn [[model rep c]] (future
      (let [lm (if (= "mock" model)
                 {:provider :mock :format :mock
                  :responses (fn [_] "{\"reasoning\":\"r\",\"verdict\":\"COMPLETE\",\"detail\":\"\"}")}
                 (llm/create-lm :claude-code #(System/getenv %) {:model model}))
            r (merge {:model model :rep rep :id (:id c) :expect (:expect c)}
                     (judge p lm c))]
        r))) batch))]
      (let [{:keys [rep] :as r} row
            ok? (= (:expect r) (:got r))]
        (swap! rows conj (assoc r :ok? ok?))
        (spit out (str (pr-str (assoc r :ok? ok?)) "\n") :append true)
        (println (format "r%d %-20s want=%-7s got=%-7s %-12s%s %s %s"
                         rep (name (:id r)) (name (:expect r)) (name (:got r))
                         (str (:verdict r)) (if (and ok? (false? (:named? r))) "(another's)" "")
                         (if ok? "ok " "MISS")
                         (str/join " " (take 12 (str/split (str (:detail r)) #"\s+")))))
        (flush)))

    ;; the two errors have different costs, so they are reported apart
    (let [rs @rows
          by (fn [expect] (filter #(= expect (:expect %)) rs))
          rate (fn [xs] (if (empty? xs) 0.0 (/ (count (filter :ok? xs)) (double (count xs)))))
          per-rep (fn [xs] (->> (group-by :rep xs) (sort-by key) (mapv (fn [[_ v]] (rate v)))))
          stat (fn [xs] (let [ms (per-rep xs) k (count ms)
                              mean (if (zero? k) 0.0 (/ (reduce + ms) (double k)))
                              sd (when (> k 1)
                                   (Math/sqrt (/ (reduce + (map #(let [d (- % mean)] (* d d)) ms))
                                                 (dec k))))]
                          {:score mean :completed-repeats k :repeat-scores ms
                           :stddev sd :stderr (when sd (/ sd (Math/sqrt k)))}))
          grounded (stat (by :accept))
          invented (stat (by :refuse))]
      (println)
      (println (format "caught what was missed       %.3f  %s" (:score invented) (pr-str (:repeat-scores invented))))
      (println (format "left a good answer alone     %.3f  %s" (:score grounded) (pr-str (:repeat-scores grounded))))
      (println (format "  → %d false refusals of %d good answers (each costs a turn a wasted pass)"
                       (count (remove :ok? (by :accept))) (count (by :accept))))
      (println (format "  → %d missed of %d (each is what the gate exists to catch)"
                       (count (remove :ok? (by :refuse))) (count (by :refuse))))
      (println)
      (println "is it better than a coin?" (pr-str (ev/compare-scores
                                                    (stat rs)
                                                    {:score 0.5 :stddev 0.0 :stderr 0.0 :completed-repeats reps})))
      (doseq [m (distinct (map :model rs))]
        (println (format "%s: %d/%d" m (count (filter :ok? (filter #(= m (:model %)) rs)))
                         (count (filter #(= m (:model %)) rs)))))
      (spit out (str (pr-str {:summary {:grounded grounded :invented invented}}) "\n") :append true))
    (System/exit 0)))
