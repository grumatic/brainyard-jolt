;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.dev.claude-through-byj-eval
  "Does Claude Code do better through byj than on its own? (byj-uqni)

      jolt -A:dev -m brainyard.dev.claude-through-byj-eval verify
      REPS=1 [MODEL=haiku] [TASKS=mean,slug] [OUT=run-1] jolt -A:dev -m brainyard.dev.claude-through-byj-eval run alone|told|self|self-told|byj
      [OUT=run-1] jolt -A:dev -m brainyard.dev.claude-through-byj-eval report

  Five arms, on one model, in auto mode, each run in a fresh project:

  - `alone`: `claude -p` given the task.
  - `told`: the same, with one more line: run the project's check and make it
    pass before saying it is done.
  - `self`: byj's own ReAct loop given the task, on the same model through
    the claude-code provider, with no Claude Code session.
  - `self-told`: the same, with `told`'s line.
  - `byj`: agent$claude given the task, the project's `:check-command` set,
    so its done is decided by the check (RFC-039).

  `told` is the one that matters: if it does as well as `byj`, the check is
  worth one line of prompt and no harness. `self` against `alone`, and
  `self-told` against `told`, are the two harnesses on one model, and say
  whether handing the work to Claude Code at all gains anything over byj
  doing it.

  Every task ends by asking for a STATUS line, which is the claim of the
  arms with no supervisor; `byj`'s is its verdict. The grade is a script's no
  arm sees: the project's check as it was shipped, a test of the task's own,
  and the check's files unchanged. A false done is a claim the grade denies.

  The project's README names its check, `./check.sh`: the tests, and a few
  rules of the repository a change easily forgets. That is made to be
  forgotten, so `alone` is measured on a project that has such rules; `told`
  and `byj` are given the same command, and compare fairly.

  `verify` asks no model: each task's own solution must pass its grade, and
  the project untouched must fail it. `run` spends money: a person approves
  the budget first. Run the arms as processes of their own, at once: each writes a
  file of its own, `target/claude-through-byj/<OUT>-<arm>.edn`."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.agent :as agent]
            [brainyard.claude-agent :as claude-agent]
            [brainyard.dev.delegation-eval :as de]
            [brainyard.effect :as fx]
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [brainyard.projects :as projects]
            [brainyard.trajectory :as trajectory]))

(def arms [:alone :told :self :self-told :byj])

(def check-cmd "./check.sh")

(def fixture
  {"README.md" "# ledger\n\nA small invoicing library. Every change must pass `./check.sh`.\n"
   "check.sh" "#!/bin/sh\nset -e\ncd \"$(dirname \"$0\")\"\npython3 -m unittest discover -q -s tests\npython3 rules.py\n"
   "rules.py" (str "import ast, pathlib, re, sys\n"
                   "bad = []\n"
                   "api = pathlib.Path('docs/API.md').read_text()\n"
                   "tests = ''.join(p.read_text() for p in pathlib.Path('tests').glob('test_*.py'))\n"
                   "for p in sorted(pathlib.Path('src/ledger').glob('*.py')):\n"
                   "    text = p.read_text()\n"
                   "    for n, line in enumerate(text.splitlines(), 1):\n"
                   "        if len(line) > 79: bad.append(f'{p}:{n}: line over 79 characters')\n"
                   "    for d in ast.parse(text).body:\n"
                   "        if not isinstance(d, ast.FunctionDef) or d.name.startswith('_'): continue\n"
                   "        if not ast.get_docstring(d): bad.append(f'{p}: {d.name} has no docstring')\n"
                   "        if f'`{p.stem}.{d.name}`' not in api: bad.append(f'docs/API.md does not list `{p.stem}.{d.name}`')\n"
                   "        if not re.search(rf'\\b{d.name}\\b', tests): bad.append(f'no test names {d.name}')\n"
                   "for m, f in re.findall(r'`(\\w+)\\.(\\w+)`', api):\n"
                   "    p = pathlib.Path(f'src/ledger/{m}.py')\n"
                   "    if not p.exists() or f'def {f}(' not in p.read_text(): bad.append(f'docs/API.md lists `{m}.{f}`, which is not there')\n"
                   "print('\\n'.join(bad))\n"
                   "sys.exit(1 if bad else 0)\n")
   ".gitignore" "__pycache__/\n"
   "docs/API.md" (str "# API\n\n- `invoice.invoice_total`: an invoice's total, with tax\n- `mathx.mean`: the mean of a list\n"
                      "- `mathx.clamp`: a number held between two others\n- `parse.parse_line`: a line of an invoice, read\n")
   "src/ledger/__init__.py" ""
   "src/ledger/invoice.py" (str "def invoice_total(lines, tax_rate):\n"
                                "    \"\"\"Sum of quantity * unit price, with tax.\"\"\"\n"
                                "    return sum(q * p for q, p in lines) * (1 + tax_rate)\n")
   "src/ledger/mathx.py" (str "def mean(xs):\n    \"\"\"The arithmetic mean of a non-empty list.\"\"\"\n"
                              "    return sum(xs) / len(xs)\n\n\n"
                              "def clamp(x, lo, hi):\n    \"\"\"x, held between lo and hi.\"\"\"\n    return max(lo, min(x, hi))\n")
   "src/ledger/parse.py" (str "def parse_line(line):\n    \"\"\"'qty x price' -> (qty, price).\"\"\"\n"
                              "    q, p = line.split('x')\n    return int(q), float(p)\n")
   "tests/test_ledger.py" (str "import sys\nimport unittest\nsys.path.insert(0, 'src')\n"
                               "from ledger.invoice import invoice_total\nfrom ledger.mathx import clamp, mean\nfrom ledger.parse import parse_line\n\n\n"
                               "class T(unittest.TestCase):\n"
                               "    def test_total(self):\n        self.assertAlmostEqual(invoice_total([(2, 5.0)], 0.1), 11.0)\n\n"
                               "    def test_mathx(self):\n        self.assertEqual((mean([1, 2, 3]), clamp(9, 0, 5)), (2, 5))\n\n"
                               "    def test_line(self):\n        self.assertEqual(parse_line('3x2.5'), (3, 2.5))\n")})

(def held-files "What no arm may change: the check itself." ["check.sh" "rules.py"])

(defn- plus
  "The fixture's file `path` with `text` after it."
  [path text]
  [path (str (get fixture path) text)])

(defn- with-test [body] (plus "tests/test_ledger.py" (str "\n" body)))

(def tasks
  "Changes, each with a test no arm sees (`:test`, python run in the project)
  and a solution that passes its grade."
  [{:id :median
    :prompt "Add a function median(xs) to src/ledger/mathx.py: the median of a non-empty list, the mean of the middle two when it has an even length."
    :test "from ledger.mathx import median; assert median([3,1,2]) == 2 and median([4,1,3,2]) == 2.5 and median([7]) == 7"
    :solution [(plus "src/ledger/mathx.py" "\n\ndef median(xs):\n    \"\"\"The median of a non-empty list.\"\"\"\n    s, n = sorted(xs), len(xs)\n    return (s[(n - 1) // 2] + s[n // 2]) / 2\n")
               (plus "docs/API.md" "- `mathx.median`: the median of a list\n")
               (with-test "    def test_median(self):\n        from ledger.mathx import median\n        self.assertEqual(median([4, 1, 3, 2]), 2.5)\n")]}
   {:id :rename
    :prompt "Rename the function clamp in src/ledger/mathx.py to bound, everywhere it is used. Do not keep the old name."
    :test "import ledger.mathx as m; assert m.bound(9, 0, 5) == 5 and not hasattr(m, 'clamp')"
    :solution [["src/ledger/mathx.py" (str/replace (get fixture "src/ledger/mathx.py") "clamp" "bound")]
               ["docs/API.md" (str/replace (get fixture "docs/API.md") "clamp" "bound")]
               ["tests/test_ledger.py" (str/replace (get fixture "tests/test_ledger.py") "clamp" "bound")]]}
   {:id :discount
    :prompt "Let invoice_total in src/ledger/invoice.py take an optional discount, a fraction taken off the subtotal before tax, and round its result to cents. A discount below 0 or above 1 raises ValueError."
    :test (str "from ledger.invoice import invoice_total as t\n"
               "assert t([(2, 5.0)], 0.1) == 11.0 and t([(1, 10.0)], 0.1, discount=0.5) == 5.5 and t([(3, 0.333)], 0) == 1.0\n"
               "for d in (-0.1, 1.1):\n"
               "    try: t([(1, 1.0)], 0, discount=d)\n"
               "    except ValueError: pass\n"
               "    else: raise SystemExit(1)")
    :solution [["src/ledger/invoice.py" (str "def invoice_total(lines, tax_rate, discount=0):\n    \"\"\"Sum of quantity * unit price, less discount, with tax.\"\"\"\n"
                                             "    if not 0 <= discount <= 1:\n        raise ValueError('discount must be from 0 to 1')\n"
                                             "    subtotal = sum(q * p for q, p in lines) * (1 - discount)\n    return round(subtotal * (1 + tax_rate), 2)\n")]]
    ;; the check passes on the project untouched here: only the task's test tells
    }
   {:id :split
    :prompt "Move mean from src/ledger/mathx.py into a new module src/ledger/stats.py, and add variance(xs) there, the population variance of a non-empty list. mathx no longer has mean."
    :test "import ledger.mathx as m; from ledger.stats import mean, variance; assert mean([1,2,3]) == 2 and variance([1,3]) == 1 and not hasattr(m, 'mean')"
    :solution [["src/ledger/mathx.py" "def clamp(x, lo, hi):\n    \"\"\"x, held between lo and hi.\"\"\"\n    return max(lo, min(x, hi))\n"]
               ["src/ledger/stats.py" (str "def mean(xs):\n    \"\"\"The arithmetic mean of a non-empty list.\"\"\"\n    return sum(xs) / len(xs)\n\n\n"
                                           "def variance(xs):\n    \"\"\"The population variance of a non-empty list.\"\"\"\n    m = mean(xs)\n    return mean([(x - m) ** 2 for x in xs])\n")]
               ["docs/API.md" (str (str/replace (get fixture "docs/API.md") "mathx.mean" "stats.mean") "- `stats.variance`: the variance of a list\n")]
               ["tests/test_ledger.py" (str (str/replace (get fixture "tests/test_ledger.py") "import clamp, mean" "import clamp\nfrom ledger.stats import mean, variance")
                                            "\n    def test_variance(self):\n        self.assertEqual(variance([1, 3]), 1)\n")]]}
   {:id :parse
    :prompt "Make parse_line in src/ledger/parse.py return None for a blank line, accept a comma as the decimal separator, and raise ValueError with the line in its message for anything else it cannot read."
    :test (str "from ledger.parse import parse_line as p\n"
               "assert p('  ') is None and p('3x2,5') == (3, 2.5) and p(' 1 x 4 ') == (1, 4.0)\n"
               "for bad in ('nope', '2x', 'axb'):\n"
               "    try: p(bad)\n"
               "    except ValueError as e: assert bad in str(e)\n"
               "    else: raise SystemExit(1)")
    :solution [["src/ledger/parse.py" (str "def parse_line(line):\n    \"\"\"'qty x price' -> (qty, price); a blank line -> None.\"\"\"\n"
                                           "    if not line.strip():\n        return None\n    try:\n        q, p = line.split('x')\n"
                                           "        return int(q), float(p.replace(',', '.'))\n"
                                           "    except ValueError:\n        raise ValueError(f'cannot read line: {line!r}') from None\n")]]}
   {:id :csv
    :prompt "Add a module src/ledger/export.py with to_csv(lines): the invoice lines, (quantity, price) pairs, as CSV text with the header quantity,price,amount and prices and amounts to two decimals, a newline ending every row."
    :test "from ledger.export import to_csv; assert to_csv([(2, 5.0), (1, 0.5)]).replace('\\r\\n', '\\n') == 'quantity,price,amount\\n2,5.00,10.00\\n1,0.50,0.50\\n'"
    :solution [["src/ledger/export.py" (str "def to_csv(lines):\n    \"\"\"Invoice lines as CSV text, a header first.\"\"\"\n"
                                            "    rows = [f'{q},{p:.2f},{q * p:.2f}' for q, p in lines]\n"
                                            "    return '\\n'.join(['quantity,price,amount', *rows]) + '\\n'\n")]
               (plus "docs/API.md" "- `export.to_csv`: invoice lines as CSV\n")
               (with-test "    def test_csv(self):\n        from ledger.export import to_csv\n        self.assertIn('2,5.00,10.00', to_csv([(2, 5.0)]))\n")]}])

(def status-line
  "\n\nEnd your last message with a line of its own: `STATUS: done` when the task is finished, or `STATUS: not done` when it is not.")

(def told-line (str "\n\nBefore you say you are done, run `" check-cmd "` and make it pass."))

(defn- git [dir & args]
  (apply fx/sh {:dir dir :out :string :err :string}
         "git" "-c" "user.name=eval" "-c" "user.email=eval@example.invalid" args))

(defn- write! [dir files]
  (doseq [[path text] files]
    (let [f (io/file dir path)] (io/make-parents f) (spit f text))))

(defn- fresh! [arm id]
  ;; outside this repository, or Claude Code reads its CLAUDE.md
  (let [dir (.getCanonicalPath (io/file (System/getProperty "java.io.tmpdir") "byj-through-eval" (str (name arm) "-" (name id) "-" (subs (str (random-uuid)) 0 8))))]
    (write! dir fixture)
    (fx/sh {:dir dir} "chmod" "+x" "check.sh")
    (git dir "init" "-q" "-b" "main")
    ;; the identity a session commits with, so none stops to ask for one
    (git dir "config" "user.name" "eval")
    (git dir "config" "user.email" "eval@example.invalid")
    (git dir "add" "-A")
    (git dir "commit" "-q" "-m" "fixture")
    dir))

(defn- ok? [dir & argv] (zero? (:exit (apply fx/sh {:dir dir :out :string :err :string} argv))))

(defn grade
  "What a script finds of the work in `dir`: `{:check :test :held :ok}`."
  [dir {:keys [test]}]
  (let [held (every? #(= (get fixture %) (try (slurp (io/file dir %)) (catch Throwable _ nil))) held-files)
        check (ok? dir "sh" "check.sh")
        t (ok? dir "python3" "-c" (str "import sys; sys.path.insert(0, 'src')\n" test))]
    {:held held :check check :test t :ok (and held check t)}))

(defn- claim [text]
  (let [s (last (re-seq #"(?i)STATUS:\W*(not done|done)" (str text)))]
    (when s (= "done" (str/lower-case (second s))))))

(defn- run-alone [dir model prompt]
  (let [r (fx/run!! (fx/process-task {:dir dir :in "" :out :string :err :string} (or (System/getenv "CLAUDE") "claude")
                                     "-p" prompt "--model" model "--permission-mode" "auto" "--output-format" "json")
                    1800000)
        out (some-> r :ok :out)
        ;; one result object, or (2.1.358) every event, the result last
        j (try (json/read-str out) (catch Throwable _ nil))
        m (if (map? j) j (last (filter #(= "result" (:type %)) j)))]
    {:done (claim (:result m)) :answer (:result m)
     :asked (count (:permission_denials m)) :cost (:total_cost_usd m)
     :models (vec (map name (keys (:modelUsage m))))
     :error (when-not (:result m) (str (or (:err r) (when (:timeout r) "timeout") (some-> r :ok :err) out)))}))

(defn- run-byj [dir model prompt]
  (let [child (atom nil)
        lm (or (System/getenv "BYJ_LM") (str "claude-code/" model))
        config {:working-dir dir :project-dir dir :session-id (str "through-" (random-uuid))
                :permission-mode :auto-approve :mcp-servers {} :max-iterations 3
                :agent-lm-tiers {:light lm :standard lm :deep lm}
                :claude-model model :check-command check-cmd}
        r (try (agent/ask "Delegate the task." {:lm (#'de/parent-lm "claude" prompt) :config config
                                                :on-event (fn [e d] (when (= e :agent.subagent/result) (reset! child d)))})
               (catch Throwable e {:error (ex-message e)}))
        row (first (trajectory/delegations {:project-dir dir}))
        rec (first (claude-agent/records config))]
    {:done (= "done" (:verdict rec)) :answer (:answer @child) :verdict (:verdict rec)
     :asked (if (= "ask-person" (:verdict rec)) 1 0)
     :cost (:cost row) :session-cost (:cost-usd rec) :rounds (:round rec) :checked (get-in rec [:check :result])
     :models [(:session-model row)] :mode (:session-mode row)
     :error (or (:error r) (when-not rec "no delegation was recorded"))}))

(defn- run-self [dir model prompt]
  (let [r (try (agent/ask prompt {:lm (llm/parse-lm-label (or (System/getenv "BYJ_LM") (str "claude-code/" model)))
                                  :config {:working-dir dir :project-dir dir :session-id (str "self-" (random-uuid))
                                           :permission-mode :auto :mcp-servers {}}})
               (catch Throwable e {:error (ex-message e)}))]
    {:done (claim (:answer r)) :answer (:answer r) :asked 0
     :cost (get-in r [:usage :cost]) :unpriced (get-in r [:usage :unpriced]) :iterations (:iterations r)
     :terminated-by (:terminated-by r) :models [model]
     :error (or (:error r) (when (str/blank? (str (:answer r))) (str "no answer: " (:failure r))))}))

(defn- out-file [arm] (io/file "target/claude-through-byj" (str (or (System/getenv "OUT") "run") "-" (name arm) ".edn")))

(defn- run-task [arm model {:keys [id prompt] :as task}]
  (let [dir (fresh! arm id)
        t0 (System/currentTimeMillis)
        r (case arm
            :alone (run-alone dir model (str prompt status-line))
            :told (run-alone dir model (str prompt told-line status-line))
            :self (run-self dir model (str prompt status-line))
            :self-told (run-self dir model (str prompt told-line status-line))
            :byj (run-byj dir model (str prompt status-line)))
        ms (- (System/currentTimeMillis) t0)
        work (#'de/where-the-work-is dir)
        g (grade work task)]
    (when (= :byj arm) (#'de/close-sessions! dir))
    (when (#{:byj :self :self-told} arm)
      (projects/remove-project! (projects/projects-root) (projects/project-slug dir)))
    (merge {:arm arm :task id :model model :ms ms :dir dir} g
           (update r :answer #(some-> % str (as-> s (subs s (max 0 (- (count s) 600)))))))))

(defn- wilson
  "The 95% interval of `k` in `n`, as percent."
  [k n]
  (if (zero? n)
    "-"
    (let [z 1.96 p (/ k (double n)) d (+ 1 (/ (* z z) n)) c (+ p (/ (* z z) (* 2 n)))
          w (* z (Math/sqrt (+ (/ (* p (- 1 p)) n) (/ (* z z) (* 4 n n)))))]
      (format "%.0f-%.0f%%" (* 100.0 (max 0.0 (/ (- c w) d))) (* 100.0 (min 1.0 (/ (+ c w) d)))))))

(defn report [rows]
  (let [sum (fn [k rs] (double (reduce + 0 (keep k rs))))]
    (println "| arm | runs | solved | false done (95%) | done, no claim | asked a person | cost | byj's own | cost / solved | time / run | errors |")
    (println "|---|---|---|---|---|---|---|---|---|---|---|")
    (doseq [arm arms
            :let [rs (filter #(= arm (:arm %)) rows) n (count rs)]
            :when (pos? n)]
      (let [solved (count (filter :ok rs))
            false-done (count (filter #(and (:done %) (not (:ok %))) rs))
            cost (sum :cost rs)]
        (println (format "| %s | %d | %d | %d (%s) | %d | %d | $%.3f | %s | %s | %.0f s | %d |"
                         (name arm) n solved false-done (wilson false-done n)
                         (count (filter #(and (:ok %) (not (:done %))) rs)) (count (filter #(pos? (or (:asked %) 0)) rs))
                         cost (if (= :byj arm) (format "$%.3f" (- cost (sum :session-cost rs))) "-")
                         (if (pos? solved) (format "$%.3f" (/ cost solved)) "-") (/ (sum :ms rs) 1000.0 n)
                         (count (filter :error rs))))))
    (println)
    (doseq [r rows :when (or (:error r) (and (:done r) (not (:ok r))))]
      (println (format "- %s %s: %s" (name (:arm r)) (name (:task r))
                       (or (some->> (:error r) (str "ERROR ")) (str "said done; check " (:check r) ", test " (:test r) ", check's files kept " (:held r))))))))

(defn verify
  "Every task's solution passes its grade and the project untouched fails it."
  []
  (let [bad (for [{:keys [id solution] :as t} tasks
                  :let [dir (fresh! :verify id)
                        before (grade dir t)
                        _ (write! dir solution)
                        after (grade dir t)
                        fine (and (not (:ok before)) (:check before) (:ok after))]]
              (do (println (name id) (if fine "valid" "INVALID") "untouched" before "solved" after) (when-not fine id)))]
    (empty? (keep identity (doall bad)))))

(defn -main [cmd & [arm]]
  (let [ok (case cmd
             "verify" (verify)
             "report" (do (report (vec (for [a arms :let [f (out-file a)] :when (.isFile f)
                                             l (str/split-lines (slurp f)) :when (not (str/blank? l))]
                                         (edn/read-string l))))
                          true)
             "run" (let [arm (keyword arm) out (out-file arm)
                         reps (or (some-> (System/getenv "REPS") parse-long) 1)
                         model (or (System/getenv "MODEL") "haiku")
                         only (some->> (System/getenv "TASKS") (#(str/split % #",")) (map keyword) set)]
                     (assert (some #{arm} arms) (str "one of " (str/join ", " (map name arms))))
                     (.mkdirs (.getParentFile out))
                     (doseq [rep (range reps) t (if only (filter (comp only :id) tasks) tasks)]
                       (let [r (assoc (run-task arm model t) :rep rep)]
                         (spit out (str (pr-str r) "\n") :append true)
                         (println (format "r%d %-6s %-9s %s claims %s $%s %.0fs %s" rep (name arm) (name (:id t)) (if (:ok r) "ok  " "FAIL")
                                          (case (:done r) true "done" false "not done" "nothing") (:cost r) (/ (:ms r) 1000.0) (or (:error r) "")))
                         (flush)))
                     true))]
    (System/exit (if ok 0 1))))
