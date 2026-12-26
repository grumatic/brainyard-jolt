;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.dev.memory-candidates-spike
  "byj-4t3l: what a finished session would propose to remember, measured
  before anything proposes it.

  A judge reads the last `window` turns of a past session — each question and
  answer, secrets redacted, with the store's keys — and names at most three
  memories, each with the words of the session it rests on. What is counted
  here is mechanical: how many it proposes, whether the quote is in the
  session, and what it cost. Whether one is worth keeping is read by a person.

  It spends: a `claude -p` call per session and model.

      jolt -A:dev -m brainyard.dev.memory-candidates-spike MODEL SHARD SHARDS SLUG…

  prints nothing of a session but its counts; the candidates go to
  target/memory-candidates/<model>-<shard>.edn, which git ignores."
  (:require [clojure.edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.llm :as llm]
            [brainyard.memory :as memory]
            [brainyard.memory-proposals :as mp]
            [brainyard.persist :as persist]
            [brainyard.predictor :as predictor]
            [brainyard.projects :as projects]
            [brainyard.session-history :as session-history]))

(def window
  "The session tree's :window. The first runs, whose numbers RFC-020 also
  gives, read 25."
  15)

(def spec
  "The judge as it ships: predictors/session/suggest-memory.edn."
  (delay (predictor/load-predictor "session/suggest-memory" [])))

(defn sessions
  "Sessions of 8 or more turns of the projects `slugs` and their worktrees,
  the longest three of each repository."
  [slugs]
  (for [[_ ss] (group-by :repo
                         (for [{:keys [path slug worktree-of]} (projects/list-projects (projects/projects-root) {:unlisted? true})
                               :let [repo (or worktree-of slug)]
                               :when (some #{repo} slugs)
                               :let [c {:project-dir path :working-dir path}]
                               d (persist/session-dirs c)
                               :let [id (.getName ^java.io.File d) ts (session-history/texts c id)]
                               :when (>= (count ts) 8)]
                           {:repo repo :config c :id id :turns ts}))
        s (take 3 (sort-by (comp - count :turns) ss))]
    s))

(defn judge [lm {:keys [repo config id turns]}]
  (let [text (mp/session-text turns {:window window})
        keys (str/join ", " (map :key (:memories (memory/list-memories config))))
        agents (mp/instructions-text config)
        t0 (System/currentTimeMillis)
        r (try (predictor/run @spec {:session text :instructions-file agents :stored-keys (if (str/blank? keys) "(none)" keys)} {:lm lm})
               (catch Throwable e {:error (ex-message e)}))
        cs (get-in r [:outputs :candidates])]
    {:repo repo :id id :turns (count turns) :chars (count text) :ms (- (System/currentTimeMillis) t0)
     :error (:error r) :usage (:usage r)
     :candidates (vec (for [c cs] (assoc c :grounded? (mp/grounded? text (:quote c)))))}))

(defn replay
  "How often what was proposed would have been hinted later: each repository's
  candidates as its store, under the session tree's own gates (RFC-042), over
  the questions its sessions were asked after the one a candidate came from."
  [dir]
  (let [rows (mapcat #(clojure.edn/read-string (slurp %)) (filter #(str/ends-with? (.getName ^java.io.File %) ".edn") (.listFiles (io/file dir))))
        by-repo (group-by :repo rows)
        turns (group-by :repo (for [{:keys [path slug worktree-of]} (projects/list-projects (projects/projects-root) {:unlisted? true})
                                    :let [repo (or worktree-of slug)] :when (by-repo repo)
                                    :let [c {:project-dir path :working-dir path}]
                                    d (persist/session-dirs c) t (session-history/texts c (.getName ^java.io.File d))
                                    :when (not (re-find #"^(\[[a-z-]+\]|Agent stopped|/|Run #|Stage |The person, handing|run (feature|new-app))|\[/loop" (:question t)))]
                                (assoc t :repo repo :session (.getName ^java.io.File d))))]
    (vec (for [[repo rs] by-repo
               :let [store (vec (for [r rs c (:candidates r)] {:key (:key c) :content (:memory c) :from (:id r)
                                                              :at (apply max 0 (map :at (filter #(= (:id r) (:session %)) (turns repo))))}))]
               t (turns repo)
               :let [ms (filterv #(< (:at %) (:at t)) store)
                     hits (when (seq ms) (memory/rank ms (subs (:question t) 0 (min 2000 (count (:question t)))) {:min-terms 1 :min-score 4.25 :min-cover 0.25 :min-share 0.5 :length 0.25 :max 3}))]
               :when (seq ms)]
           {:repo repo :question (:question t) :hits (mapv :key hits)}))))

(defn -main [model shard shards & slugs]
  (let [i (parse-long shard) n (parse-long shards)
        lm (llm/create-lm :claude-code #(System/getenv %) {:model model})
        rows (vec (for [[k s] (map-indexed vector (sessions slugs)) :when (= i (mod k n))]
                    (let [r (judge lm s)]
                      (println model (:repo r) (:turns r) "turns" (:chars r) "chars" (:ms r) "ms" (count (:candidates r)) "candidates"
                               (count (filter :grounded? (:candidates r))) "grounded" (or (:error r) "") (pr-str (:usage r)))
                      (flush)
                      r)))
        f (io/file "target/memory-candidates" (str model "-" shard ".edn"))]
    (io/make-parents f)
    (spit f (pr-str rows))))
