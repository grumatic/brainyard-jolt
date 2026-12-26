;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.memory-test
  "Memory (RFC-020): a store is a command, it is never injected, and a project
  without one simply has no memory tools."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.persist]
            [brainyard.projects :as projects]
            [brainyard.agent :as agent]
            [brainyard.memory :as memory]
            [brainyard.history]
            [brainyard.tools :as tools]
            [jolt.process :as p]))

(defn- fresh-dir [name]
  (let [d (io/file "target/memory-test" name)]
    (doseq [f (reverse (file-seq d))] (.delete f))
    (.mkdirs d)
    (.getPath d)))

(defn- script!
  "A fake store: a script that prints its arguments back, so a test can see
  exactly what the tool ran without depending on any store being installed."
  [dir name body]
  (let [f (io/file dir name)]
    (spit f (str "#!/bin/bash\n" body "\n"))
    (p/sh "chmod" "+x" (.getPath f))
    (.getAbsolutePath f)))

(defn- store-config
  "Config whose three memory commands are the given scripts."
  [dir & {:keys [recall read store]}]
  {:working-dir dir :project-dir dir
   :memory-recall-cmd (when recall [recall])
   :memory-read-cmd (when read [read])
   :memory-store-cmd (when store [store])})

(defn- call [ctx n args] (tools/call-tool (get @(:tools ctx) n) args ctx))

;; --- the store is a command -----------------------------------------------------------

(deftest a-store-is-a-command
  (let [dir (fresh-dir "cmd")
        recall (script! dir "recall.sh" "echo \"searched for: $1\"")
        read (script! dir "read.sh" "echo \"entry $1: the content\"")
        store (script! dir "store.sh" "echo \"stored [$*]\"")
        config (store-config dir :recall recall :read read :store store)
        ctx (agent/make-ctx {:config config})]
    (testing "the three verbs reach the command, with what the model gave them"
      (is (= {:memories "searched for: retry budget\n"}
             (call ctx "memory$recall" {:query "retry budget"})))
      (is (= {:key "auth-jwt" :memory "entry auth-jwt: the content\n"}
             (call ctx "memory$read" {:key "auth-jwt"})))
      (is (= {:stored "stored [it uses JWT --key auth-jwt]\n"}
             (call ctx "memory$remember" {:content "it uses JWT" :key "auth-jwt"})))
      (is (= {:stored "stored [no key given]\n"}
             (call ctx "memory$remember" {:content "no key given"}))))

    (testing "blank input is refused before the command runs"
      (is (= {:error "query is required"} (call ctx "memory$recall" {:query "  "})))
      (is (= {:error "key is required"} (call ctx "memory$read" {:key ""})))
      (is (= {:error "content is required"} (call ctx "memory$remember" {:content " "}))))

    (testing "a store that fails is reported, not thrown"
      (let [failing (script! dir "fail.sh" "echo 'the store is unhappy' >&2; exit 3")
            ctx (agent/make-ctx {:config (store-config dir :recall failing)})]
        (is (str/includes? (:error (call ctx "memory$recall" {:query "x"})) "the store is unhappy"))))

    (testing "and what it prints is capped"
      (let [big (script! dir "big.sh" "head -c 20000 /dev/zero | tr '\\0' 'x'")
            ctx (agent/make-ctx {:config (assoc (store-config dir :recall big) :memory-max-chars 200)})
            r (call ctx "memory$recall" {:query "x"})]
        (is (< (count (:memories r)) 300))
        (is (str/includes? (:memories r) "truncated"))))))

(defn- memory-tools [ctx]
  (set (filter #(str/starts-with? % "memory$") (keys @(:tools ctx)))))

(deftest bd-with-no-database-is-said-in-a-line
  ;; byj-1v78.32: the model got bd's usage-metrics notice and its own commands
  (let [dir (fresh-dir "no-beads")
        bd (script! dir "bd" "echo 'Thanks for using bd!'; echo 'Error: no beads database found' >&2; exit 1")
        ctx (agent/make-ctx {:config (store-config dir :recall bd :read bd :store bd)})]
    (doseq [[tool args] [["memory$recall" {:query "x"}]
                         ["memory$read" {:key "k"}]
                         ["memory$remember" {:content "c"}]]]
      (let [e (str (:error (call ctx tool args)))]
        (is (str/includes? e "no beads database") tool)
        (is (not (str/includes? e "Thanks for using bd")) tool)))))

(deftest a-project-without-a-store-has-no-memory-tools
  (let [dir (fresh-dir "absent")]
    (testing "a command that is not on PATH leaves the STORE tools unregistered"
      (let [ctx (agent/make-ctx {:config (assoc (store-config dir)
                                                :memory-recall-cmd ["byj-no-such-store"])})]
        (is (false? (memory/available? (:config ctx))))
        (is (= #{"memory$history"} (memory-tools ctx))
            "history reads this project's own snapshots, so it needs no store at all")))

    (testing ":memory? false removes the layer, history included"
      (let [recall (script! dir "r.sh" "echo hi")
            ctx (agent/make-ctx {:config (assoc (store-config dir :recall recall) :memory? false)})]
        (is (empty? (memory-tools ctx)))))

    (testing "and one verb can be switched off on its own"
      (let [recall (script! dir "r2.sh" "echo hi")
            ctx (agent/make-ctx {:config (assoc (store-config dir :recall recall)
                                                :memory-store-cmd [])})]
        (is (some? (get @(:tools ctx) "memory$recall")))
        (is (nil? (get @(:tools ctx) "memory$remember")))))))

;; --- what it costs the prompt ---------------------------------------------------------

(deftest memory-is-never-injected
  (let [dir (fresh-dir "prompt")
        recall (script! dir "recall.sh" "echo 'SECRET-MEMORY-CONTENT'")
        with (agent/make-ctx {:config (store-config dir :recall recall)})
        without (agent/make-ctx {:config (assoc (store-config dir :recall recall) :memory? false)})
        zone #(:session-context (:zones %))]
    (testing "no memory reaches the prompt — brainyard renders a ## Recalled Memory block every turn"
      (is (not (str/includes? (zone with) "SECRET-MEMORY-CONTENT")))
      (is (not (str/includes? (zone with) "Recalled Memory"))))
    (testing "the whole layer costs a line per verb, and only while a store exists"
      (is (str/includes? (zone with) "`memory$recall`"))
      (is (< (- (count (zone with)) (count (zone without))) 900)
          "three tools at one line each, not a memory dump"))))

;; --- what search does NOT do --------------------------------------------------------

(deftest search-has-no-memory-section
  (let [dir (fresh-dir "search")
        _ (spit (io/file dir "retry-notes.txt") "x")
        recall (script! dir "recall.sh" "echo \"memory hit for: $1\"")
        ctx (agent/make-ctx {:config (store-config dir :recall recall)})
        r (call ctx "search" {:query "retry"})]
    (testing "an external store returns TEXT, and text cannot be told apart from a polite miss"
      (is (nil? (:memories r))
          "folding it in pasted `No memories matching x` into every search")
      (is (= ["retry-notes.txt"] (:project-files r)) "the sections that can count their hits are unchanged"))
    (testing "memory$recall is the way in, and says what it found either way"
      (is (= {:memories "memory hit for: retry\n"} (call ctx "memory$recall" {:query "retry"}))))))

;; byj-9lir: history cut turn 30's answer and nothing said where the rest was:
;; memory$history in another session excluded this one, and clipped too
(deftest a-turn-history-cut-short-is-read-whole-by-its-number
  (let [dir (fresh-dir "history-turn")
        long-answer (str (apply str (repeat 3000 "x")) " 1. remove five 2. the old eight")
        f (io/file (brainyard.persist/state-dir {:project-dir dir} "sessions") "s1" "session.edn")
        _ (.mkdirs (.getParentFile f))
        ;; on disk: turns 29 and 30 of a session whose window let go of 1–28
        _ (spit f (pr-str {:schema-version 1 :id "s1" :created-at 1 :updated-at 1 :turn-count 30
                           :previous-turns [{:turn 29 :question "q29" :answer "a29"}
                                            {:turn 30 :question "which?" :answer long-answer}]}))
        config {:working-dir dir :project-dir dir :session-id "s1"}
        ctx (agent/make-ctx {:config config})]
    (testing "the history block says where the rest of a cut answer is"
      (let [h (brainyard.history/format-previous-turns
               [{:turn 29 :question "q29" :answer long-answer} {:turn 30 :question "which?" :answer "short"}]
               {:full-depth 1 :max-answer-chars 1000})]
        (is (str/includes? h "memory$history with turn 29 reads it whole"))
        (is (str/includes? h (str "cut at 1000 of " (count long-answer))))
        (is (not (str/includes? h "turn 30 reads")) "an answer not cut says nothing")))
    (testing "a turn without a session number (an agent instance's) is cut as before"
      (let [h (brainyard.history/format-previous-turns [{:question "q" :answer long-answer} {:question "q2" :answer "a"}]
                                                       {:full-depth 1 :max-answer-chars 1000})]
        (is (not (str/includes? h "memory$history")))))
    (testing "memory$history with turn reads it whole, from what the session left on disk"
      (let [r (call ctx "memory$history" {:turn 30})]
        (is (= 30 (:turn r)))
        (is (= long-answer (:answer r)))
        (is (= "which?" (:question r)))))
    (testing "and from the history the running session holds, first"
      (let [ctx (assoc ctx :st-memory (atom {:previous-turns [{:turn 31 :question "now" :answer "held whole"}]}))]
        (is (= "held whole" (:answer (call ctx "memory$history" {:turn 31}))))))
    (testing "a turn it kept none of says so"
      (is (str/includes? (:error (call ctx "memory$history" {:turn 5})) "no turn 5")))))

;; --- what this project has already been asked -----------------------------------------

(deftest earlier-sessions-are-the-record-that-was-already-being-kept
  (let [dir (fresh-dir "history")
        write! (fn [id turns at]
                 (let [f (io/file (brainyard.persist/state-dir {:project-dir dir} "sessions") id "session.edn")]
                   (.mkdirs (.getParentFile f))
                   (spit f (pr-str {:schema-version 1 :id id :created-at at :updated-at at
                                    :turn-count (count turns) :previous-turns turns}))))
        _ (write! "older" [{:question "how does the retry budget work?"
                            :answer "three attempts are made, then the turn aborts"}] 1000)
        _ (write! "newer" [{:question "where is the retry budget enforced?"
                            :answer "repair-action counts consecutive failures"}
                           {:question "unrelated" :answer "nothing to do with it"}] 2000)
        _ (write! "current" [{:question "retry budget again" :answer "this session"}] 3000)
        config {:working-dir dir :project-dir dir :session-id "current"}
        ctx (agent/make-ctx {:config config})]

    (testing "a turn from an earlier session is found by every token of the query"
      (let [r (call ctx "memory$history" {:query "retry budget"})]
        (is (= 2 (:count r)))
        (is (= ["where is the retry budget enforced?" "how does the retry budget work?"]
               (map :question (:turns r)))
            "of two that match alike, the newest first")
        (is (= "repair-action counts consecutive failures" (:answer (first (:turns r)))))
        (is (= "newer" (:session (first (:turns r)))))))

    (testing "the session you are in is excluded — its turns are already in front of you"
      (is (not-any? #(= "current" (:session %))
                    (:turns (call ctx "memory$history" {:query "retry budget"})))))

    (testing "a word no turn holds does not hide the rest, and is said; a query of only short words finds nothing"
      (let [r (call ctx "memory$history" {:query "retry elephant"})]
        (is (= 2 (:count r)))
        (is (every? #(= ["elephant"] (:missing %)) (:turns r))))
      (is (= 0 (:count (call ctx "memory$history" {:query "retry elephant giraffe"}))) "under half of the words is no match")
      (is (= 0 (:count (call ctx "memory$history" {:query "a b"})))))

    (testing "and it is bounded"
      (is (= 1 (:count (call ctx "memory$history" {:query "retry budget" :limit 1}))))
      (is (str/includes? (:error (call ctx "memory$history" {:query "  "})) "give query")))

    (testing "nothing was captured to make this work: the snapshots are RFC-016's"
      (is (= #{"older" "newer" "current"}
             (set (map #(.getName %) (filter #(.isDirectory %) (.listFiles (io/file (brainyard.persist/state-dir {:project-dir dir} "sessions")))))))
          "no extra store, no second copy of a turn"))))

(deftest history-is-the-whole-record-ranked-and-read-whole
  ;; the snapshot is a window: half of what was recorded was only in the
  ;; trajectory, and a found answer could not be read past its clip (byj-a5v6)
  (let [dir (fresh-dir "record")
        home (io/file (brainyard.persist/state-dir {:project-dir dir} "sessions"))
        put! (fn [id file & forms]
               (let [f (io/file home id file)]
                 (.mkdirs (.getParentFile f))
                 (spit f (apply str (map #(str (pr-str %) "\n") forms)))))
        rec (fn [turn q a & [more]]
              (merge {:v 3 :ts (* 1000 turn) :session "s" :agent "react-agent" :turn turn :question q
                      :iterations [{:n 1 :channel "answer" :answer a}]} more))
        snap (fn [id turns n] {:schema-version 1 :id id :created-at 1 :updated-at 9000 :turn-count n :previous-turns turns})
        long-answer (str "the lock is a file " (apply str (repeat 2000 "x")) " and it ends here")
        _ (put! "long" "trajectory.edn"
                (rec 1 "how is the session lock kept?" long-answer)
                (rec 1 "lock details" "a subagent's own turn" {:owner "root"})
                (rec 2 "what colour is the lock icon?" "red")
                (rec 3 "what about the budget?" "three"))
        ;; compacted: turns 1 and 2 are a summary, and 3 is all it kept
        _ (put! "long" "session.edn"
                (snap "long" [{:turn 2 :compacted 2 :question "summary" :answer "the lock was discussed" :terminated-by :compacted}
                              {:turn 3 :question "what about the budget?" :answer "three"}] 3))
        _ (put! "asked" "trajectory.edn" (rec 4 "is the lock released?" "yes, at close"))
        _ (put! "forked" "trajectory.edn" (rec 3 "what about the budget?" "three"))
        _ (put! "gone" "trajectory.edn" (rec 5 "lock lock lock" "deleted"))
        _ (put! "gone" "meta.edn" {:deleted true :deleted-at 1})
        config {:working-dir dir :project-dir dir :session-id "now"}
        ctx (agent/make-ctx {:config config})
        search (fn [q] (:turns (call ctx "memory$history" {:query q})))]
    (testing "turns the snapshot let go of are found, and a one-shot ask's; a summary, a subagent's and a deleted session's are not"
      (is (= #{["asked" 4] ["long" 2] ["long" 1]} (set (map (juxt :session :turn) (search "lock"))))))
    (testing "the turn that holds the rarer words first, not the newest"
      (is (= ["long" 1] ((juxt :session :turn) (first (search "session lock file"))))))
    (testing "a turn a fork copied is given once"
      (is (= 1 (count (search "budget")))))
    (testing "a found turn is read whole, by its session and turn"
      (let [{:keys [session turn answer]} (first (search "session lock file"))
            r (call ctx "memory$history" {:session session :turn turn})]
        (is (str/ends-with? answer "…"))
        (is (= {:session "long" :turn 1 :question "how is the session lock kept?" :answer long-answer} r))))
    (testing "no such turn, a deleted session and an id that is a path are refused in a line"
      (doseq [[s t] [["long" 9] ["gone" 5] ["../sessions/long" 1] ["nope" 1]]]
        (is (str/includes? (:error (call ctx "memory$history" {:session s :turn t})) "of this project with a turn"))))
    (testing "a session that went on is read again"
      (put! "asked" "trajectory.edn" (rec 4 "is the lock released?" "yes, at close") (rec 5 "and the walrus?" "no walrus"))
      (is (= [["asked" 5]] (map (juxt :session :turn) (search "walrus")))))))

(deftest history-is-searched-in-korean-and-in-every-checkout
  ;; two-syllable words were dropped as too short, and a worktree's sessions are
  ;; kept apart from its main checkout's (byj-hot8)
  (let [base (.getCanonicalPath (io/file (fresh-dir "checkouts")))
        before (System/getProperty "brainyard.projects-home")
        main (str base "/main") wt (str base "/wt") other (str base "/other")
        write! (fn [dir id q a at]
                 (let [f (io/file (brainyard.persist/state-dir {:project-dir dir} "sessions") id "session.edn")]
                   (.mkdirs (.getParentFile f))
                   (spit f (pr-str {:schema-version 1 :id id :created-at at :updated-at at
                                    :turn-count 1 :previous-turns [{:question q :answer a}]}))))
        found (fn [dir query]
                (map (juxt :session :checkout)
                     (memory/search-history {:project-dir dir :working-dir dir :session-id "now"} query {})))]
    (try
      (System/setProperty "brainyard.projects-home" (str base "/home"))
      (let [gd (io/file main ".git" "worktrees" "wt")]
        (.mkdirs gd) (.mkdirs (io/file wt)) (.mkdirs (io/file other))
        (spit (io/file gd "commondir") "../..\n")
        (spit (io/file wt ".git") (str "gitdir: " (.getPath gd) "\n")))
      (doseq [d [main other]] (projects/register-project! (projects/projects-root) d))
      ;; a worktree's record is often one the list leaves out
      (projects/ensure-record! (projects/projects-root) wt)
      (write! main "in-main" "세션이 권한 창에서 멈춘다" "고쳤다" 1000)
      (write! wt "in-wt" "권한은 세션마다 다르다" "그렇다" 2000)
      (write! other "in-other" "세션 권한" "다른 프로젝트" 3000)
      (testing "two-syllable words, whatever particle the query or the turn puts on them"
        (is (= ["in-wt" "in-main"] (map first (found main "세션 권한"))))
        (is (= ["in-wt" "in-main"] (map first (found main "세션에서는 권한을"))))
        (is (= ["in-main"] (map first (found main "세션 멈춘다"))) "one that holds only the common word is left out")
        (is (empty? (found main "창")) "one syllable is too short to search"))
      (testing "the main checkout and its worktree find each other's, said by :checkout; another project's never"
        (is (= [["in-wt" wt] ["in-main" nil]] (found main "권한")))
        (is (= [["in-wt" nil] ["in-main" main]] (found wt "권한")))
        (is (= [["in-other" nil]] (found other "권한"))))
      (finally
        (if before (System/setProperty "brainyard.projects-home" before) (System/clearProperty "brainyard.projects-home"))))))

(deftest a-store-runs-in-the-sessions-project
  (let [dir (fresh-dir "where")
        pwd (script! dir "pwd.sh" "echo \"ran in $(pwd -P)\"")
        ctx (agent/make-ctx {:config (store-config dir :recall pwd :store pwd)})]
    (testing "the store's command runs in the session's project, wherever the process started (byj-gly.255)"
      (is (= {:memories (str "ran in " (.getCanonicalPath (io/file dir)) "\n")}
             (call ctx "memory$recall" {:query "x"}))))))


;; --- what a person curates: /memory (byj-gly.327) ------------------------------------

(deftest a-person-lists-rewrites-and-deletes-through-the-store
  (testing "the listing is JSON: an object of key to content, or an array of {key, value}"
    (is (= [{:key "a/b" :content "two"} {:key "z" :content "one"}]
           (memory/parse-listing "{\"z\": \"one\", \"a/b\": \"two\"}"))
        "by key; a key with a / is kept whole")
    (is (= [{:key "k" :content "v"} {:key "m" :content "c"}]
           (memory/parse-listing "[{\"key\": \"k\", \"value\": \"v\"}, {\"key\": \"m\", \"content\": \"c\"}]")))
    (is (= [] (memory/parse-listing "{}")))
    (is (= [{:key "k" :content "v"}] (memory/parse-listing "{\"k\": \"v\", \"schema_version\": 1}"))
        "bd's schema_version is not a memory")
    (is (nil? (memory/parse-listing "Memories (3):"))))
  (testing "a search is every word, in the key or the content, any case"
    (let [ms [{:key "test-cadence" :content "Run the RELEVANT namespaces"} {:key "jolt-keyword-at" :content "reader splits"}]]
      (is (= ["test-cadence"] (map :key (memory/matching ms "relevant test"))))
      (is (= 2 (count (memory/matching ms ""))))))
  (let [dir (fresh-dir "curate")
        log (.getAbsolutePath (io/file dir "log"))
        lister (script! dir "list.sh" "echo '{\"retry\": \"budget is 3\"}'")
        forget (script! dir "forget.sh" (str "echo \"forget [$*]\" >> " log "; echo forgot"))
        store (script! dir "store.sh" (str "echo \"store [$*]\" >> " log "; echo stored"))
        config (assoc (store-config dir :store store) :memory-list-cmd [lister] :memory-forget-cmd [forget])]
    (is (= {:memories [{:key "retry" :content "budget is 3"}]} (memory/list-memories config)))
    (is (= "forgot\n" (:out (memory/forget! config "retry"))))
    (is (= "stored\n" (:out (memory/rewrite! config "retry" "  budget is 4\n"))))
    (is (= ["forget [retry]" "store [budget is 4 --key retry]"] (str/split-lines (slurp log)))
        "the key to forget; the content trimmed, under the same key")
    (testing "a store that cannot list or delete says so"
      (is (str/includes? (:error (memory/list-memories (assoc config :memory-list-cmd []))) "cannot be listed"))
      (is (str/includes? (:error (memory/forget! (assoc config :memory-forget-cmd []) "x")) "cannot delete"))
      (is (str/includes? (:error (memory/list-memories (assoc config :memory-list-cmd [(script! dir "text.sh" "echo plain")])))
                         "not JSON")))))

;; --- which memories a question is about (byj-gly.335) ---------------------------------

(deftest a-question-finds-the-memories-it-shares-rare-words-with
  (let [ms [{:key "live-tui-checks-use-tmux" :content "Drive the built TUI with tmux, not pyte."}
            {:key "test-cadence" :content "Run the relevant test namespaces, not the whole test suite."}
            {:key "clj-edit-balanced" :content "Keep every edit to a clj file balanced; the TUI's file was emptied once."}]]
    (testing "words: lower-case, three letters or more, no stopwords, stemmed"
      (is (= ["retry" "budget" "test"] (memory/keywords "What is the retries budget for the tests?")))
      (is (= [] (memory/keywords "can you do it?"))))
    (testing "a rarer shared word counts for more, and the best comes first"
      (is (= ["live-tui-checks-use-tmux" "clj-edit-balanced"]
             (map :key (memory/rank ms "check the TUI with tmux" {}))))
      (is (= ["tui" "tmux"] (:matched (first (memory/rank ms "check the TUI with tmux" {}))))))
    (testing "the thresholds: words in common, a score, a share of the best"
      (is (= ["live-tui-checks-use-tmux"] (map :key (memory/rank ms "check the TUI with tmux" {:min-terms 2}))))
      (is (= ["live-tui-checks-use-tmux"] (map :key (memory/rank ms "check the TUI with tmux" {:min-share 0.6}))))
      (is (empty? (memory/rank ms "tmux" {:min-score 3})) "one word in common is not enough when it scores low")
      (is (= 1 (count (memory/rank ms "check the TUI with tmux" {:max 1})))))
    (testing "nothing to match on matches nothing; excluded keys are left out"
      (is (empty? (memory/rank ms "commit this" {})))
      (is (empty? (memory/rank ms "" {})))
      (is (= ["clj-edit-balanced"] (map :key (memory/rank ms "check the TUI with tmux" {:exclude ["live-tui-checks-use-tmux"]})))))))

;; what the session tree's :session/memory-hint gives, read from the tree
(def ^:private tree-gates
  (delay (some #(when (and (map? %) (= :session/memory-hint (:id %))) (select-keys % [:min-terms :min-score :min-cover :min-share :length :max]))
               (tree-seq coll? seq (edn/read-string (slurp "resources/brainyard/loops/session.edn"))))))

(deftest a-hint-is-about-the-question-not-about-the-project
  ;; byj-slyo: of the hints given over people's own questions, nine in ten were wrong
  (let [ms [{:key "browser-check-session"
             :content (str "Never open the agent's own session in the browser: use the check script. It starts the workbench app of this "
                           "project on another port, runs the workflow server, keeps the state under the profile, stops the process, and "
                           "lists every run again; a person installs the packages, and the agent answers with the git log and the test report.")}
            {:key "copy-buttons-use-copytext" :content "Copy buttons call copyText: navigator.clipboard fails in a frame."}
            {:key "merge-pull-rebase" :content "Never pull with rebase after a merge: it flattens the merge."}]
        long-question (str "Run the workflow again for the project app and change the profile page: add a colour picker with palettes, translate "
                           "every label to Korean, animate the sidebar, shrink the header, export invoices as spreadsheets and email them monthly, "
                           "then draw the architecture diagram and the glossary for new customers.")
        keys-of (fn [q opts] (mapv :key (memory/rank ms q opts)))]
    (testing "a long question's many ordinary words reach no memory, though they add up"
      (is (= ["browser-check-session"] (keys-of long-question (dissoc @tree-gates :min-cover))) "without the gate they did")
      (is (= [] (keys-of long-question @tree-gates))))
    (testing "a question about a memory still finds it, first"
      (is (= "copy-buttons-use-copytext" (first (keys-of "the copy buttons in the frame do nothing" @tree-gates))))
      (is (= "browser-check-session" (first (keys-of "open this session in the browser" @tree-gates)))))
    (testing "of two that hold the same words, the shorter memory is first"
      (let [two [{:key "a" :content (str "tmux pane " (str/join " " (map #(str "word" %) (range 60))))} {:key "b" :content "tmux pane"}]]
        (is (= ["a" "b"] (mapv :key (memory/rank two "tmux pane" {}))))
        (is (= ["b" "a"] (mapv :key (memory/rank two "tmux pane" {:length 0.25}))))))
    (testing "no memories, no hint"
      (is (= [] (memory/rank [] "tmux pane" @tree-gates))))))

(deftest a-korean-question-finds-its-memories
  ;; only a-z and 0-9 were words, so a Korean question had none (byj-hot8)
  (is (= ["권한" "모드" "세션" "멈추" "문제"] (memory/keywords "권한 모드에서 세션이 멈추는 문제")))
  (is (= ["세션"] (memory/keywords "세션이 세션을 세션에서는 세션")) "a word is itself under any particle")
  (is (= ["tui" "화면"] (memory/keywords "TUI에서 화면을 확인해줘")) "a particle after another script is no word")
  (is (= (memory/keywords "테스트결과") (memory/keywords "테스트결과를")) "a noun ending as a particle does is cut the same")
  (is (= [] (memory/keywords "이것 좀 해줘")))
  (let [ms [{:key "permission-prompt" :content "권한 창은 세션마다 한 번만 띄운다."}
            {:key "deploy-freeze" :content "배포는 금요일에 하지 않는다."}]]
    (is (= ["permission-prompt"]
           (map :key (memory/rank ms "세션에서 권한을 묻는 창이 자꾸 떠" @tree-gates)))
        "past the session tree's own gates")
    (is (empty? (memory/rank ms "화면 색을 바꿔줘" {})))))

(deftest the-suite-never-reaches-the-developers-store
  ;; the test runner sets this for every run (byj-gly.382); set here too, so the
  ;; test says the same standalone
  (let [was (System/getProperty "brainyard.memory-store")]
    (try
      (System/setProperty "brainyard.memory-store" "none")
      (is (nil? (memory/cmd {} :memory-list-cmd)) "the shipped default is off")
      (is (nil? (memory/cmd {:memory-list-cmd ["bd" "memories" "--json"]} :memory-list-cmd))
          "and off as a loaded config carries it, from the schema's default")
      (is (= ["./my-store" "list"] (memory/cmd {:memory-list-cmd ["./my-store" "list"]} :memory-list-cmd))
          "a store a test names is its own")
      (is (false? (memory/available? {})) "and none is looked for on PATH")
      (finally
        (if was (System/setProperty "brainyard.memory-store" was) (System/clearProperty "brainyard.memory-store"))))))
