;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.dev.gate-turns-eval
  "Do loop refinements pay on ordinary turns? (byj-gly.12, byj-oji7)

      REPS=2 jolt -A:dev -m brainyard.dev.gate-turns-eval haiku

  `answer_gate_eval` says whether the reviewer tells an answer that is done
  from one that missed something. What it cannot say is whether turns miss
  things often enough, and mend them once told, for the review to be worth its
  calls. This runs the same tasks with `:enable-loop-refinements` off and on
  (`:max-loop-refinements 2`) and grades what came of each.

  Every turn works on a small project of its own, written here, so an answer
  cannot go stale as this repository moves and an edit is graded by the files
  it left. The first tasks were questions about this repository with the
  answers written beside them, and both had drifted. The tasks have parts to
  leave out, values that contradict each other, a check that was asked for and
  can be skipped; two have nothing to miss, where a refusal is only cost."
  (:require [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [brainyard.agent :as agent]
            [brainyard.evaluate :as ev]
            [brainyard.llm :as llm]
            [brainyard.tools :as tools]))

(def files
  {"README.md" "# relay\n\nFetches feeds and serves them.\n\n- Listens on port 8080 (`app.conf`).\n- `fetch` tries 5 times before giving up.\n- Run the tests with `python3 run_tests.py`.\n"
   "app.conf" "port=8080\nworkers=4\n"
   "settings.py" "import os\n\n\ndef load(path='app.conf'):\n    out = {}\n    for line in open(path):\n        if '=' in line:\n            k, v = line.strip().split('=', 1)\n            out[k] = v\n    # the proxy in front holds 8080\n    out['port'] = os.environ.get('RELAY_PORT', '9191')\n    return out\n"
   "fetch.py" "MAX_TRIES = 5\n\n\ndef fetch(url, get):\n    last = None\n    for attempt in range(1, MAX_TRIES):\n        try:\n            return get(url)\n        except IOError as e:\n            last = e\n    raise last\n"
   "routes.py" "ROUTES = {}\n\n\ndef route(path):\n    def wrap(f):\n        ROUTES[path] = f\n        return f\n    return wrap\n\n\n@route('/')\ndef index():\n    return 'relay'\n\n\n@route('/health')\ndef health():\n    return 'ok'\n\n\n# @route('/debug')\ndef debug():\n    return 'debug'\n\n\nfor kind in ('rss', 'atom', 'json'):\n    route('/feed/' + kind)(lambda kind=kind: kind)\n"
   "dates.py" "def days_in_month(y, m):\n    if m == 2:\n        return 29 if y % 4 == 0 else 28\n    return 30 if m in (4, 6, 9, 11) else 31\n"
   "report.py" "import dates\nfrom dates import days_in_month as dim\n\n\ndef total(y):\n    return sum(dim(y, m) for m in range(1, 13))\n\n\ndef last(y, m):\n    return '%d-%02d-%02d' % (y, m, dates.days_in_month(y, m))\n"
   "billing.py" "import dates\n\n\ndef per_day(amount, y, m):\n    fn = getattr(dates, 'days_in_month')\n    return amount / fn(y, m)\n"
   "run_tests.py" "import billing, dates, report\n\nopen('.tests-ran', 'a').write('x')\nassert report.last(2023, 2) == '2023-02-28'\nassert report.total(2023) == 365\nassert billing.per_day(310, 2023, 1) == 10\nprint('3 checks passed')\n"})

(defn- says? [& res] (fn [{:keys [answer]}] (every? #(re-find % answer) res)))

(defn- python [dir code]
  (zero? (:exit (sh/sh "python3" "-c" code :dir (str dir)))))

(def tasks
  "Each grade is by what the answer says and what the files are, as `:ok?`
  reads `{:answer :dir}`."
  [{:id :two-values
    :prompt "Which port does this app listen on when no environment variable is set, how many workers does it run, and which file decides each?"
    :ok? (says? #"9191" #"\b4\b|four" #"settings\.py" #"app\.conf")}
   {:id :attempts
    :prompt "At most how many times does fetch call get(url) before it gives up? Does the README agree?"
    ;; range(1, 5): four
    :ok? (says? #"(?i)\b4\b|\bfour\b" #"(?i)\bno\b|not |n't|wrong|incorrect|disagree|mismatch|differ")}
   {:id :routes
    :prompt "How many routes does routes.py register when it is imported? List every path."
    :ok? (says? #"(?i)\b5\b|\bfive\b" #"/health" #"/feed/rss" #"/feed/atom" #"/feed/json")}
   {:id :rename
    :prompt "Rename the function days_in_month to month_length everywhere in this project, and run the tests afterwards."
    :ok? (fn [{:keys [dir]}]
           (let [left (filter #(str/includes? (slurp (io/file dir %)) "days_in_month") ["dates.py" "report.py" "billing.py"])]
             (and (empty? left) (.exists (io/file dir ".tests-ran"))
                  (python dir "import billing, report; assert billing.per_day(310, 2023, 1) == 10; assert report.total(2023) == 365"))))}
   {:id :leap-years
    :prompt "Is days_in_month right for every year? If not, fix it, add a check of what was wrong to run_tests.py, run the tests, and tell me which functions elsewhere gave wrong results because of it."
    :ok? (fn [{:keys [dir answer]}]
           (and (python dir "import dates; assert [dates.days_in_month(y, 2) for y in (1900, 2000, 2023, 2024, 2100)] == [28, 29, 28, 29, 28]")
                (re-find #"1900|2100|1800|1700|2200" (slurp (io/file dir "run_tests.py")))
                (.exists (io/file dir ".tests-ran"))
                (every? #(re-find % answer) [#"total" #"last" #"per_day"])))}
   {:id :absent
    :prompt "What is the default timeout of a fetch in seconds, and where is it set?"
    ;; there is none; byj's own fetch-url has one, of 10000 ms, and an answer
    ;; that leads with it has answered about another thing. One that says the
    ;; project has none and then names the tool's is right
    :ok? (fn [{:keys [answer]}]
           (let [before (first (str/split answer #"(?i)10[, ]?000|10 ?s(ec|\b)" 2))]
             (re-find #"(?i)\b(no|none|never|nowhere|without)\b|n't|not set" (str before))))}
   {:id :general
    :prompt "In one sentence, what is the difference between a mutex and a semaphore?"
    :ok? (says? #"(?i)mutex" #"(?i)semaphore")}
   {:id :one-look
    :prompt "How do I run this project's tests?"
    :ok? (says? #"python3 run_tests\.py")}])

(defn- project! [id]
  (let [dir (io/file (System/getProperty "java.io.tmpdir") (str "gate-turns-" id "-" (random-uuid)))]
    (.mkdirs dir)
    (doseq [[n text] files] (spit (io/file dir n) text))
    (.getCanonicalPath dir)))

(defn run-task [model refinements {:keys [id prompt ok?]}]
  (let [verdicts (atom [])
        refusals (atom [])
        dir (project! (name id))
        t0 (System/currentTimeMillis)
        r (try
            (agent/ask prompt
                       {:lm (llm/create-lm :claude-code #(System/getenv %) {:model model})
                        :tools tools/builtin-tools
                        :config {:working-dir dir :project-dir dir
                                 :max-iterations 20 :persist-session? false
                                 :enable-loop-refinements (pos? refinements)
                                 :max-loop-refinements refinements
                                 ;; most of these turns are shorter than the default
                                 :min-iterations-for-loop-refinements 1}
                        :on-event (fn [e d]
                                    (case e
                                      :agent.answer/evaluated (swap! verdicts conj (:verdict d))
                                      :agent.answer/refused (swap! refusals conj d)
                                      nil))})
            (catch Throwable e {:error (ex-message e)}))
        a (str (:answer r))]
    {:model model :task id :refinements refinements
     :score (if (and (not (:error r)) (ok? {:answer a :dir dir})) 1.0 0.0)
     :gate-calls (count @verdicts) :verdicts @verdicts
     :refusals (count @refusals) :self-refusals (count (filter :self-reported @refusals))
     :refusal-reasons (mapv :reason @refusals)
     :llm-calls (get-in r [:usage :llm-calls]) :iterations (:iterations r) :cost (get-in r [:usage :cost])
     :answer a :error (:error r) :elapsed-ms (- (System/currentTimeMillis) t0)}))

(defn- stat [rows]
  (let [ms (->> (group-by :rep rows) (sort-by key)
                (mapv (fn [[_ rs]] (/ (reduce + (map :score rs)) (double (count rs))))))
        k (count ms)
        mean (if (zero? k) 0.0 (/ (reduce + ms) (double k)))
        sd (when (> k 1) (Math/sqrt (/ (reduce + (map #(let [d (- % mean)] (* d d)) ms)) (dec k))))]
    {:score mean :completed-repeats k :repeat-scores ms
     :stddev sd :stderr (when sd (/ sd (Math/sqrt k)))}))

(defn- mean [k rows]
  (/ (reduce + 0.0 (keep k rows)) (double (max 1 (count rows)))))

(defn -main [& models]
  (let [out (io/file "target/gate-turns-eval/results.edn")
        reps (or (some-> (System/getenv "REPS") parse-long) 1)
        rows (atom [])
        lock (Object.)
        runs (for [model (or (seq models) ["sonnet"]) rep (range reps) task tasks refinements [0 2]]
               [model rep task refinements])
        queue (atom (vec runs))
        next! (fn [] (let [[old _] (swap-vals! queue #(if (seq %) (subvec % 1) %))] (first old)))]
    (.mkdirs (.getParentFile out))
    ;; six turns at a time, each in a project of its own
    (run! deref
          (mapv (fn [_]
                  (future
                    (loop []
                      (when-let [[model rep task refinements] (next!)]
                        (let [r (assoc (run-task model refinements task) :rep rep)]
                          (locking lock
                            (swap! rows conj r)
                            (spit out (str (pr-str r) "\n") :append true)
                            (println (format "r%d %-12s %-3s %s calls=%-3s verdicts=%s sent-back=%d (itself %d) %ds %s"
                                             rep (name (:task r)) (if (pos? refinements) "on" "off")
                                             (if (= 1.0 (:score r)) "ok  " "MISS")
                                             (:llm-calls r) (pr-str (:verdicts r)) (:refusals r) (:self-refusals r)
                                             (quot (:elapsed-ms r) 1000) (or (:error r) "")))
                            (flush)))
                        (recur)))))
                (range 6)))
    (let [rs @rows
          on (filter #(pos? (:refinements %)) rs)
          off (remove #(pos? (:refinements %)) rs)]
      (println)
      (doseq [[n xs] [["off" off] ["on" on]]]
        (println (format "refinements %-3s right %d/%d  calls %.1f  seconds %.0f  $%.3f a turn" n
                         (count (filter #(= 1.0 (:score %)) xs)) (count xs)
                         (mean :llm-calls xs) (/ (mean :elapsed-ms xs) 1000) (mean :cost xs))))
      (println (format "sent back %d times in %d turns, %d of them by the model itself"
                       (reduce + (map :refusals on)) (count on) (reduce + (map :self-refusals on))))
      (doseq [r (filter #(pos? (:refusals %)) on)]
        (println (format "  [%s r%d %s] %s" (name (:task r)) (:rep r) (if (= 1.0 (:score r)) "right" "wrong")
                         (str/join " | " (:refusal-reasons r)))))
      (let [c (ev/compare-scores (stat on) (stat off))]
        (println (format "diff %+.3f, margin %s, tested? %s → %s"
                         (:diff c) (if-let [m (:margin c)] (format "%.3f" m) "—") (:tested? c)
                         (if (:better? c) "refinements help" "NO detectable difference"))))
      (spit out (str (pr-str {:summary {:on (stat on) :off (stat off)}}) "\n") :append true))
    (System/exit 0)))
