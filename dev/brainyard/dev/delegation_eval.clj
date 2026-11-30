;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.dev.delegation-eval
  "Which worker does which work best for its cost? (byj-kjs)

      REPS=1 [TASKS=port,fix-mean] [CLAUDE_ALLOW='Bash(python3 *)'] jolt -A:dev -m brainyard.dev.delegation-eval explore general-purpose [claude codex]

  byj delegates to a subagent, a Claude Code session or a Codex session by
  the model's guess; byj-kjs.1 records each delegation's worker beside its
  outcome and cost (`trajectory/delegations`), and this produces the first
  such rows on work whose outcome a script can grade — the ten tasks and the
  fixture project of `native_tools_eval` — so a routing choice has evidence
  to start from.

  Each run is a real delegation: a parent turn on the mock model calls
  `agent$<worker>` once with the task, through the dispatch every session
  uses, so the child's trajectory record carries its `:delegation`. The
  children run on one model, Bedrock's Claude Haiku 4.5 — every tier of
  `:agent-lm-tiers` names it, and the Claude Code session's `:claude-model`
  — so the workers differ in what they are, not in the model behind them,
  except Codex, whose session runs on the ChatGPT plan's own model. The Claude Code and Codex workers drive their
  CLIs in tmux (RFC-039, RFC-049) on the person's own plan, in a git
  worktree of their own: a change is graded where it was made, the newest
  worktree's tip, else the project. The projects are made in the temporary
  directory, outside this repository.

  Results append to `target/delegation-eval/results.edn`, each with the
  trajectory row its run recorded."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.agent :as agent]
            [brainyard.dev.native-tools-eval :as nt]
            [brainyard.effect :as fx]
            [brainyard.json :as json]
            [brainyard.projects :as projects]
            [brainyard.trajectory :as trajectory]))

(def haiku (str "bedrock/" nt/model))

(defn- git [dir & args]
  (apply fx/sh {:dir dir :out :string :err :string}
         "git" "-c" "user.name=delegation-eval" "-c" "user.email=eval@example.invalid" args))

(defn- setup! [dir]
  (#'nt/setup! dir)
  (git dir "init" "-q" "-b" "main")
  (git dir "add" "-A")
  (git dir "commit" "-q" "-m" "fixture"))

(defn- where-the-work-is
  "The newest worktree a Claude Code or Codex session made for the task,
  else the project itself."
  [dir]
  (let [paths (keep #(second (re-find #"^worktree (.+)$" %))
                    (str/split-lines (:out (git dir "worktree" "list" "--porcelain"))))
        others (remove #(= (.getCanonicalPath (io/file %)) (.getCanonicalPath (io/file dir))) paths)]
    (or (last (sort-by #(.lastModified (io/file %)) others)) dir)))

(defn- close-sessions!
  "Close the Claude Code and Codex sessions this run started — those on
  byj's tmux server whose pane is in the run's project or one of its
  worktrees, which a Codex session keeps under the project's runtime
  directory — and no other: the person's own delegations run there too."
  [dir]
  (let [tmux ["tmux" "-L" "byj"]
        lines (str/split-lines (str (:out (apply fx/sh {:out :string :err :string}
                                                 (into tmux ["list-panes" "-a" "-F" "#{session_name}\t#{pane_current_path}"])))))
        canon #(try (.getCanonicalPath (io/file %)) (catch Throwable _ %))]
    (doseq [[name path] (map #(str/split % #"\t" 2) lines)
            :when (and name path (re-find #"^byj-c[cx]-" name)
                       (or (str/starts-with? (canon path) (canon dir))
                           (str/starts-with? (canon path) (canon (projects/runtime-path dir "worktrees")))))]
      (apply fx/sh {:out :string :err :string} (into tmux ["kill-session" "-t" name])))))

(defn- reply [m] (json/write-str (merge {:reasoning "r" :tool-calls [] :answer ""} m)))

(defn- parent-lm
  "The parent turn: delegate the task to `worker`, then answer with what
  came back — no model, so the parent costs nothing and decides nothing."
  [worker prompt]
  {:provider :mock :format :mock :model "mock"
   :responses (atom [(reply {:tool-calls [{:name (str "agent$" worker) :args {:question prompt}}]})
                     (fn [_] (reply {:answer "delegated" :goal-achieved true}))])})

(defn run-task [worker {:keys [id prompt check]}]
  ;; outside this repository: inside it, Claude Code walks up to this
  ;; repository's CLAUDE.md, whose @AGENTS.md import it stops to ask about;
  ;; and a project of its own each run, as a Claude Code worker's records
  ;; are the project's and would continue the last run's session
  (let [dir (.getCanonicalPath (io/file (System/getProperty "java.io.tmpdir") "byj-delegation-eval" worker (str (name id) "-" (subs (str (random-uuid)) 0 8))))
        _ (setup! dir)
        session (str "deleval-" (random-uuid))
        child (atom nil)
        t0 (System/currentTimeMillis)
        r (try
            (agent/ask "Delegate the task." {:lm (parent-lm worker prompt)
                                             :config {:working-dir dir :project-dir dir :session-id session
                                                      :permission-mode :auto-approve :mcp-servers {}
                                                      :max-iterations 3 :subagent-max-iterations 15
                                                      :agent-lm-tiers {:light haiku :standard haiku :deep haiku}
                                                      ;; the Claude Code session on Haiku 4.5 too: unsaid,
                                                      ;; it ran on the plan's default, Opus 5.5, and "haiku" is Haiku 5.5
                                                      :claude-model "claude-haiku-4-5-20251001"
                                                      ;; CLAUDE_ALLOW="Bash(python3 *);…": the
                                                      ;; commands a project has allowed (byj-8g6y)
                                                      :claude-allow (some-> (System/getenv "CLAUDE_ALLOW") (str/split #";") vec)}
                                             :on-event (fn [e d] (when (= e :agent.subagent/result) (reset! child d)))})
            (catch Throwable e {:error (ex-message e)}))
        row (first (filter #(= worker (:worker %)) (trajectory/delegations {:project-dir dir})))
        work (where-the-work-is dir)
        answer (:answer @child)
        ok (boolean (try (check work answer) (catch Throwable _ false)))
        _ (close-sessions! dir)
        ;; the run's project leaves the person's registry, its runtime
        ;; directory (records, a Codex worktree) with it
        _ (projects/remove-project! (projects/projects-root) (projects/project-slug dir))]
    {:worker worker :task id
     :ok ok
     :success (:success row) :terminated-by (:terminated-by row) :iterations (:iterations row)
     :cost (:cost row) :cost-partial? (:cost-partial? row) :duration-ms (:duration-ms row)
     :model (:model row) :session-model (:session-model row) :session-mode (:session-mode row)
     ;; whether the turn took its work for done, beside whether it was (byj-kjs.5)
     :done (:done row) :verdict (:verdict row) :goal-achieved (:goal-achieved row)
     :graded-in (if (= work dir) "project" "worktree")
     :error (:error r)
     :answer (some-> answer str (subs 0 (min 160 (count (str answer)))))
     :elapsed-ms (- (System/currentTimeMillis) t0)}))

(defn- sum [rs k] (reduce + 0 (keep k rs)))

(defn -main [& workers]
  (let [out (io/file "target/delegation-eval/results.edn")
        reps (or (some-> (System/getenv "REPS") parse-long) 1)
        workers (or (seq workers) ["explore" "general-purpose"])
        tasks (if-let [only (System/getenv "TASKS")]
                (filter #((set (map keyword (str/split only #","))) (:id %)) nt/tasks)
                nt/tasks)
        rows (atom [])]
    (.mkdirs (.getParentFile out))
    (doseq [rep (range reps) task tasks worker workers]
      (let [r (assoc (run-task worker task) :rep rep)]
        (swap! rows conj r)
        (spit out (str (pr-str r) "\n") :append true)
        (println (format "r%d %-16s %-12s %s it=%-2s $%-7s %5.0fs %s"
                         rep worker (name (:task r)) (if (:ok r) "ok  " "FAIL") (:iterations r)
                         (some->> (:cost r) double (format "%.4f")) (/ (:elapsed-ms r) 1000.0)
                         (str/replace (str (or (:error r) (:answer r))) #"\s+" " ")))
        (flush)))
    (println)
    (doseq [worker workers]
      (let [rs (filter #(= worker (:worker %)) @rows)
            questions (filter #(#{:port :total-fn :py-count :timeout-via :tests-count} (:task %)) rs)]
        ;; the turn's own claim against the script's grade (byj-kjs.5)
        (let [n (fn [ok done] (count (filter #(and (= ok (:ok %)) (= done (:done %))) rs)))]
          (println (format "%-16s claimed done: right %d (done %d, not done %d), claimed done but not %d, claimed not but was %d, no claim %d"
                           worker (+ (n true true) (n false false)) (n true true) (n false false)
                           (n false true) (n true false) (count (filter #(nil? (:done %)) rs)))))
        (println (format "%-16s solved %d/%d (questions %d/%d, changes %d/%d)  $%.4f  %.0f s"
                         worker (count (filter :ok rs)) (count rs)
                         (count (filter :ok questions)) (count questions)
                         (- (count (filter :ok rs)) (count (filter :ok questions))) (- (count rs) (count questions))
                         (double (sum rs :cost)) (/ (sum rs :elapsed-ms) 1000.0)))))
    (System/exit 0)))
