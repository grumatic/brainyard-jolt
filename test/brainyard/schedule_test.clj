;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.schedule-test
  "Prompts set to a time (byj-gly.325): the cron, the interval /loop gives,
  and a job firing as a turn of the session that made it."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent :as agent]
            [brainyard.effect :as fx]
            [brainyard.json :as json]
            [brainyard.persist :as persist]
            [brainyard.schedule :as s]
            [brainyard.teams]
            [jolt.process :as process]))

(defn- fresh-dir [n]
  (.getCanonicalPath (doto (io/file (System/getProperty "java.io.tmpdir") (str "sched-" n "-" (System/nanoTime))) .mkdirs)))

(def ^:private fri-midnight-utc 1791504000000)   ; 2026-10-09T00:00:00Z, a Friday

(deftest a-cron-names-the-next-minute-it-fires
  (testing "fields: lists, ranges, steps; Sunday as 0 or 7"
    (is (= #{0 15 30 45} (:minute (s/parse-cron "*/15 * * * *"))))
    (is (= #{1 2 3 4 5} (:dow (s/parse-cron "0 9 * * 1-5"))))
    (is (= #{0} (:dow (s/parse-cron "0 9 * * 7"))))
    (is (nil? (s/parse-cron "0 9 * *")) "four fields")
    (is (nil? (s/parse-cron "61 * * * *")) "out of range"))
  (testing "the next minute, in local time"
    (is (= "2026-10-09T09:00:00Z" (str (java.time.Instant/ofEpochMilli
                                         (s/next-fire-after (s/parse-cron "*/15 9-17 * * 1-5") fri-midnight-utc 0)))))
    (is (= "2026-10-10T00:00:00Z" (str (java.time.Instant/ofEpochMilli
                                         (s/next-fire-after (s/parse-cron "0 9 * * *") fri-midnight-utc (* 9 3600)))))
        "09:00 at UTC+9 is midnight UTC; 09:00 today has just passed, so tomorrow's")
    (is (= "2026-10-12T09:00:00Z" (str (java.time.Instant/ofEpochMilli
                                         (s/next-fire-after (s/parse-cron "0 9 * * 1") fri-midnight-utc 0))))
        "the next Monday")))

(deftest an-interval-is-a-clean-cron-as-claude-codes-loop-makes-it
  (is (= ["*/5 * * * *" nil] ((juxt :cron :rounded) (s/interval->cron "5m"))))
  (is (= ["*/6 * * * *" "7m → 6m"] ((juxt :cron :rounded) (s/interval->cron "7m"))) "one that does not divide the hour is rounded, and said")
  (is (= ["* * * * *" nil] ((juxt :cron :rounded) (s/interval->cron "30s"))) "seconds round up to a minute")
  (is (= ["0 */2 * * *" "90m → 2h"] ((juxt :cron :rounded) (s/interval->cron "90m"))))
  (is (= ["0 */2 * * *" nil] ((juxt :cron :rounded) (s/interval->cron "2h"))))
  (is (= "0 0 * * *" (:cron (s/interval->cron "1d"))))
  (is (nil? (s/interval->cron "soon")))
  (is (= [90000 1200000 5000 nil] [(s/delay-ms "90s") (s/delay-ms "20m") (s/delay-ms 5000) (s/delay-ms "x")])))

(deftest a-due-job-is-its-sessions-next-turn
  (let [p (fresh-dir "fire")
        t0 fri-midnight-utc
        every (s/add! p {:prompt "check the build" :cron "*/10 * * * *" :session "s1"} t0)
        once (s/add! p {:prompt "/loop wait on CI" :in "15m" :session "s1"} t0)
        theirs (s/add! p {:prompt "theirs" :in "1m" :session "s2"} t0)]
    (is (= (+ t0 s/recurring-ttl-ms) (:expires-at every)) "a recurring job lives seven days")
    (is (nil? (:expires-at once)))
    (testing "nothing is due yet"
      (is (nil? (s/ready-turn! p "s1" t0))))
    (testing "a cron fires, then waits for its next minute"
      (is (= "check the build" (s/ready-turn! p "s1" (+ t0 (* 10 60000)))))
      (is (nil? (s/ready-turn! p "s1" (+ t0 (* 10 60000) 1000))))
      (is (= (+ t0 (* 20 60000)) (:next-fire (s/read-spec p (:id every))))))
    (testing "a one-shot fires once, and is gone — the job due longest first"
      (is (= "/loop wait on CI" (s/ready-turn! p "s1" (+ t0 (* 20 60000) 1))))
      (is (nil? (s/read-spec p (:id once))))
      (is (= "check the build" (s/ready-turn! p "s1" (+ t0 (* 20 60000) 2))) "then the cron that was due with it"))
    (testing "another session's job is not this one's"
      (is (nil? (s/ready-turn! p "s1" (+ t0 (* 25 60000)))))
      (is (= "theirs" (s/ready-turn! p "s2" (+ t0 (* 25 60000))))))
    (testing "run now: the next idle moment, its schedule after unchanged"
      (s/run-now! p (:id every) (+ t0 (* 21 60000)))
      (is (= "check the build" (s/ready-turn! p "s1" (+ t0 (* 21 60000)))))
      (is (= (+ t0 (* 30 60000)) (:next-fire (s/read-spec p (:id every))))))
    (testing "disabled, it does not fire; expired, it is removed"
      (s/set-enabled! p (:id every) false)
      (is (nil? (s/ready-turn! p "s1" (+ t0 (* 30 60000)))))
      (s/set-enabled! p (:id every) true (+ t0 (* 30 60000)))
      (is (nil? (s/ready-turn! p "s1" (+ t0 s/recurring-ttl-ms 1))))
      (is (nil? (s/read-spec p (:id every)))))))

(deftest jobs-are-listed-with-what-a-person-must-know
  (let [p (fresh-dir "list")]
    (is (str/starts-with? (s/listing p "s1") "No scheduled prompts or watches."))
    (s/add! p {:prompt "check the build" :cron "*/10 * * * *" :session "s1"})
    (let [l (s/listing p "s1")]
      ;; within a minute of a :x0, the next firing is "in under a minute" — the
      ;; suite ran at 09:29 once and this failed (byj-gly.37's suite run)
      (is (re-find #"check-the-build-\d+  in (\d+ min|under a minute)  cron \*/10 \* \* \* \*  · expires in (6|7) d" l))
      (is (str/includes? l "fire only while this session is open")))))

(deftest the-commands-refuse-where-no-turn-would-run
  (let [add (:fn (first (filter #(= "schedule$add" (:name %)) (s/commands {}))))
        p (fresh-dir "cmd")]
    (is (str/includes? (:error (add {:prompt "x" :in "5m"} {:config {:project-dir p}})) "one-shot run"))
    (let [r (add {:prompt "x" :in "5m"} {:config {:project-dir p :session-id "s1"} :wakeups (atom [])})]
      (is (:id r))
      (is (= "s1" (:session (s/read-spec p (:id r))))))
    (is (str/includes? (:error (add {:prompt "x" :cron "bad"} {:config {:project-dir p} :wakeups (atom [])})) "invalid :cron"))
    (is (str/includes? (:error (add {:prompt "x"} {:config {:project-dir p} :wakeups (atom [])})) "give :cron"))))

(deftest the-model-is-shown-the-schedule-tools
  ;; byj-gly.325, live: registered, listed by /tools, but left out of the
  ;; prompt's listing — Haiku said it had no schedule$add and the loop ended
  (let [ctx (agent/make-ctx {:config {:project-dir (fresh-dir "listed") :working-dir "." :compact-agent-tools true
                                      :tool-discovery? true}})
        listing (get-in ctx [:zones :session-context])]
    (is (re-find #"- `schedule\$…` \(8\) — turns of this session set to come later" (str listing)))
    (is (str/includes? (str listing) "`schedule$watch`"))
    (is (str/includes? (str listing) "`schedule$add`")))
  (testing "a subagent has none: its turn ends before a job could fire"
    (let [ctx (agent/make-ctx {:config {:project-dir (fresh-dir "sub") :working-dir "." :agent-instance-id "x/y"
                                        :compact-agent-tools true :tool-discovery? true}})]
      (is (not (str/includes? (str (get-in ctx [:zones :session-context])) "schedule$add"))))))

(deftest a-watch-is-told-what-changed-as-claude-codes-monitor
  ;; byj-gly.331: brainyard's watch$add, firing a turn of its session
  (testing "brainyard's predicates; the first look is the baseline"
    (is (not (s/predicate-met? {:op :changed} nil {:value "a"})) "a first look sets the baseline")
    (is (s/predicate-met? {:op :changed} {:value "a"} {:value "b"}))
    (is (not (s/predicate-met? {:op :changed} {:value "a"} {:value "a"})))
    (is (s/predicate-met? {:op :matches :re "ok|FAIL"} nil {:value "tests: FAIL"}))
    (is (s/predicate-met? {:op :zero-exit} nil {:value "" :exit 0}))
    (is (s/predicate-met? {:op :nonzero-exit} nil {:value "" :exit 2}))
    (is (s/predicate-met? {:op :increased} {:value "3"} {:value "5"}))
    (is (s/predicate-met? {:op :threshold :cmp :ge :value "90"} nil {:value "92"})))
  (let [p (fresh-dir "watch")
        f (io/file p "build.log")
        _ (spit f "building")
        w (s/add-watch! p {:cmd "cat build.log" :every "5s" :session "s1" :note "tell the person the result"})]
    (is (= [:watch {:type :shell :cmd "cat build.log"} {:op :changed} true 5000]
           ((juxt :kind :probe :when :once :every) w)))
    (testing "a look that changes nothing fires nothing"
      (is (nil? (:pending (s/run-watch! p (:id w)))))
      (is (= "building" (get-in (s/read-spec p (:id w)) [:last-observation :value])))
      (is (nil? (:pending (s/run-watch! p (:id w))))))
    (testing "a change waits for the session's next idle moment, then is its turn — once, and the watch is gone"
      (spit f "build ok")
      (is (some? (:pending (s/run-watch! p (:id w)))))
      (let [turn (s/ready-turn! p "s1" (System/currentTimeMillis) (fn [_] nil))]
        (is (str/starts-with? turn (str "[watch " (:id w) "] cat build.log — fired: what it saw changed.")))
        (is (str/includes? turn "Saw: build ok  [exit 0]"))
        (is (str/includes? turn "Your note: tell the person the result"))
        (is (str/includes? turn "The watch has stopped.")))
      (is (nil? (s/read-spec p (:id w))))))
  (testing "the idle poll starts a due probe in the background and does not wait on it"
    (let [p (fresh-dir "watch-bg")
          w (s/add-watch! p {:cmd "echo FAIL" :when {:op :matches :re "FAIL"} :once false :session "s1"})
          started (atom [])
          now (System/currentTimeMillis)]
      (is (nil? (s/ready-turn! p "s1" now #(swap! started conj %))) "nothing to say yet")
      (is (= 1 (count @started)) "one probe started")
      (is (number? (:probing (s/read-spec p (:id w)))))
      (is (nil? (s/ready-turn! p "s1" now #(swap! started conj %))))
      (is (= 1 (count @started)) "not again while it runs, nor before its next look")
      ((first @started))
      (let [turn (s/ready-turn! p "s1" now (fn [_] nil))]
        (is (str/includes? turn "fired: it matched /FAIL/"))
        (is (str/includes? turn "It keeps watching")))
      (is (some? (s/read-spec p (:id w))) "kept: :once false")))
  (testing "a file, and the refusals"
    (let [p (fresh-dir "watch-file")]
      (is (= {:type :file :path "out/done"} (:probe (s/add-watch! p {:path "out/done"}))))
      (is (= {:value nil :exit 1} (s/probe! p {:type :file :path "out/done"})))
      ;; the command gate reads a line as bash does, so bash is what runs it
      (is (= "bash" (:value (s/probe! p {:type :shell :cmd "echo ${BASH##*/}"}))))
      (is (str/includes? (:error (s/add-watch! p {})) "give :cmd"))
      (is (str/includes? (:error (s/add-watch! p {:cmd "x" :when {:op :matches}})) ":matches needs :re"))))
  (testing "one that could never fire is refused, and says why (byj-1v78.93)"
    (let [p (fresh-dir "watch-never")
          err (fn [w] (str (:error (s/add-watch! p w))))]
      (is (str/includes? (err {:cmd "x" :when {:op :matches :re "("}}) "not a regular expression"))
      (is (str/includes? (err {:cmd "x" :when {:op :zzz}}) "one of changed, increased, matches"))
      (is (str/includes? (err {:cmd "x" :when {:op :threshold :value "many"}}) "a number in :value"))
      (is (str/includes? (err {:cmd "x" :when {:op :threshold :value "3" :cmp :over}}) "gt, ge, lt, le, eq"))
      (is (str/includes? (err {:cmd "x" :every "soon"}) "invalid :every 'soon'"))
      (is (str/includes? (err {:cmd "x" :for "soon"}) "invalid :for 'soon'"))
      (is (= "give :cmd or :path, not both" (err {:cmd "x" :path "y"})))
      (is (empty? (s/specs p)))
      (is (= {:op :threshold :cmp :ge :value "90"} (:when (s/add-watch! p {:cmd "x" :when {:op :threshold :cmp :ge :value "90"}}))))))
  (testing "one kept before this was checked is an error at its look, not a probe that never ends"
    (let [p (fresh-dir "watch-kept")
          w (s/add-watch! p {:cmd "echo hi" :when {:op :matches :re "hi"}})
          f (io/file (s/root p) (:id w) "spec.edn")]
      (spit f (pr-str (assoc-in (s/read-spec p (:id w)) [:when :re] "(")))
      (is (= [:error nil nil] ((juxt :last-status :probing :pending) (s/run-watch! p (:id w)))))
      (spit f "[]")
      (is (= [] (s/specs p)) "a spec that is not a map is no job"))))

(deftest a-jobs-time-is-epoch-ms-or-it-is-refused-in-words
  ;; byj-1v78.95: it was a class-cast message
  (is (= "invalid :at '2020-01-01T00:00' — epoch ms, or give :in a delay like 20m"
         (:error (s/add! (fresh-dir "at") {:prompt "p" :at "2020-01-01T00:00"})))))

;; byj-6psj.15: run-now on a watch answered queued and waited for its next look
(deftest a-watch-run-now-looks-at-once-and-tells-what-it-sees
  (let [p (fresh-dir "watch-now")
        _ (spit (io/file p "state") "same")
        w (s/add-watch! p {:cmd "cat state" :every "5m" :once false :session "s1" :expires? false})
        started (atom [])
        now (System/currentTimeMillis)]
    ;; its first look, the idle poll's: the baseline, its next look set five minutes on
    (is (nil? (s/ready-turn! p "s1" now (fn [f] (f)))))
    (let [next-look (:next-fire (s/read-spec p (:id w)))]
      (is (nil? (s/ready-turn! p "s1" now #(swap! started conj %))))
      (is (empty? @started) "not due before its next look")
      (s/run-now! p (:id w) now)
      (is (nil? (s/ready-turn! p "s1" now #(swap! started conj %))))
      (is (= 1 (count @started)) "run now: looked at once")
      (is (= next-look (:next-fire (s/read-spec p (:id w)))) "its next look as it was")
      ((first @started))
      (let [turn (s/ready-turn! p "s1" now (fn [_] nil))]
        (is (str/includes? turn "fired: it was run now") "though nothing changed")
        (is (str/includes? turn "Saw: same")))
      (is (nil? (:run-now (s/read-spec p (:id w)))) "once"))))

(deftest a-program-sets-a-sessions-routines-and-they-do-not-expire
  ;; byj-6psj.2: `byj schedule`, for a program — the workbench's assistants —
  ;; that never writes the store: the job as JSON on stdin, for one of the
  ;; project's sessions; a person's job lives until removed, the model's seven days
  (let [p (fresh-dir "cli")
        cfg {:project-dir p :working-dir p}
        sid "1796470039889-9ad7cefd"
        _ (.mkdirs (persist/session-dir cfg sid))
        run (fn [opts input]
              (json/read-str
               (binding [*in* (java.io.BufferedReader. (java.io.StringReader. (str input)))]
                 (with-out-str ((requiring-resolve 'brainyard.main/schedule-command) (merge {:json true} opts) cfg)))))
        every (run {:questions ["add"] :session sid} (json/write-str {:prompt "check the inbox" :cron "*/30 9-18 * * 1-5" :title "inbox"}))
        watch (run {:questions ["watch"] :session sid} (json/write-str {:cmd "git status --short" :every "5m" :when "changed" :once false}))]
    (testing "a recurring job and a watch for the session, neither expiring"
      (is (= sid (:session every)))
      (is (= "*/30 9-18 * * 1-5" (:cron every)))
      (is (nil? (:expires-at every)) "a person's job lives until it is removed")
      (is (= "watch" (:kind watch)))
      (is (= 300000 (:every watch)))
      (is (false? (:once watch)))
      (is (nil? (:expires-at watch)))
      (is (some? (:expires-at (run {:questions ["add"] :session sid} (json/write-str {:prompt "p" :cron "0 9 * * *" :expires true}))))
          "unless it says it expires")
      (is (some? (:expires-at (run {:questions ["watch"] :session sid} (json/write-str {:path "notes.md" :for "2h"}))))
          "or a watch says for how long"))
    (testing "listed for the session, and the job is its turn when due"
      (is (= #{(:id every) (:id watch)} (set (map :id (filter #(#{"inbox" "git status --short"} (:title %))
                                                             (:schedules (run {:questions ["list"] :session sid} "")))))))
      (is (empty? (:schedules (run {:questions ["list"] :session "1700000000000-aaaaaaaa"} ""))) "another session's none")
      (s/run-now! p (:id every))
      (is (= "check the inbox" (s/ready-turn! p sid))))
    (testing "disabled, enabled, run now, removed"
      (is (= {:id (:id every) :enabled false} (run {:questions ["disable" (:id every)]} "")))
      (is (false? (:enabled (s/read-spec p (:id every)))))
      (is (= {:id (:id every) :enabled true} (run {:questions ["enable" (:id every)]} "")))
      (is (= {:id (:id every) :queued true} (run {:questions ["run-now" (:id every)]} "")))
      (is (= {:removed (:id watch)} (run {:questions ["remove" (:id watch)]} "")))
      (is (nil? (s/read-spec p (:id watch)))))
    (testing "what its turn's answer becomes, and its day's caps (byj-6psj.5, .6)"
      (let [r (run {:questions ["add"] :session sid}
                   (json/write-str {:prompt "p" :cron "0 9 * * *" :report "leader" :max-runs-per-day 3 :max-usd-per-day 0.5}))]
        (is (= "leader" (:report r)))
        (is (= 3 (:max-runs-per-day r)))
        (is (= 0.5 (:max-usd-per-day r))))
      (is (str/includes? (:error (run {:questions ["watch"] :session sid} (json/write-str {:cmd "true" :report "loud"}))) "invalid :report")))
    (testing "what it refuses"
      (is (str/includes? (:error (run {:questions ["add"]} "{}")) "needs --session"))
      (is (str/includes? (:error (run {:questions ["add"] :session "1700000000000-aaaaaaaa"} "{\"prompt\":\"p\",\"in\":\"5m\"}")) "no session"))
      (is (str/includes? (:error (run {:questions ["add"] :session "not-an-id"} "{}")) "--session takes a session id"))
      (is (str/includes? (:error (run {:questions ["add"] :session sid} "not json")) "no job on stdin"))
      (is (str/includes? (:error (run {:questions ["add"] :session sid} "{\"prompt\":\"p\"}")) "cron"))
      (is (str/includes? (:error (run {:questions ["remove" "../../etc"]} "")) "no schedule"))
      (is (str/includes? (:error (run {:questions ["bogus"]} "")) "no such schedule command")))))

(deftest a-job-removed-while-it-is-changed-stays-removed
  ;; byj-r0ke (provenance P-71): a look read its watch, the watch was removed,
  ;; and the look wrote it back. The removal is made to land right after each
  ;; read the look makes once it has probed, so no timing decides the order
  (doseq [nth-read [1 2]]
    (testing (str "removed after read " nth-read)
      (let [p (fresh-dir "removed")
            _ (spit (io/file p "state") "x")
            w (s/add-watch! p {:path "state" :once false :session "s1" :expires? false})
            read-spec s/read-spec
            looked? (atom false)
            reads (atom 0)
            removal (atom nil)]
        (with-redefs [s/read-spec (fn [project id]
                                    (let [spec (read-spec project id)]
                                      (when (and @looked? (= nth-read (swap! reads inc)))
                                        ;; done at once, or waiting for the look to finish its write
                                        (deref (reset! removal (future (s/remove! project id))) 300 nil))
                                      spec))]
          (s/run-watch! p (:id w) (fn [] (reset! looked? true) (System/currentTimeMillis))))
        (is (true? (some-> @removal deref)) "it was there to remove")
        (is (nil? (s/read-spec p (:id w))) "and is gone")))))

(deftest changes-made-to-a-job-at-once-are-all-kept
  (testing "each reads what the one before it wrote"
    (let [p (fresh-dir "at-once")
          j (s/add! p {:prompt "p" :cron "* * * * *" :session "s1"})
          now (System/currentTimeMillis)]
      (run! deref (doall (for [_ (range 8)] (future (dotimes [_ 10] (s/spent! p (:id j) 1 now))))))
      (is (= 80.0 (:usd-today (s/read-spec p (:id j)))))))
  (testing "a job of no session in particular is one session's turn, not each one's"
    (dotimes [_ 5]
      (let [p (fresh-dir "one-turn")
            _ (s/add! p {:prompt "once" :in "1m"})
            later (+ (System/currentTimeMillis) 120000)
            turns (mapv deref (doall (for [n (range 8)] (future (s/ready-turn! p (str "s" n) later (fn [_]))))))]
        (is (= ["once"] (vec (remove nil? turns)))))))
  (testing "a watch told to look at something else while it looks does not keep what it saw of the old"
    (let [p (fresh-dir "other-probe")
          _ (spit (io/file p "state") "x")
          w (s/add-watch! p {:cmd "cat state" :once false :session "s1"})]
      (s/run-watch! p (:id w))
      (spit (io/file p "state") "y")
      (s/run-watch! p (:id w) (fn [] (s/update! p (:id w) {:cmd "echo other"}) (System/currentTimeMillis)))
      (let [now-is (s/read-spec p (:id w))]
        (is (= "echo other" (get-in now-is [:probe :cmd])))
        (is (nil? (:last-observation now-is)) "its first look at the new one is the baseline")
        (is (nil? (:pending now-is)))
        (is (nil? (:probing now-is)))))))

(def ^:private holder
  "Another process holding a store: its lock taken, a file made to say so, and
  let go when a second file appears."
  "import fcntl, os, sys, time
lock, held, go = sys.argv[1:]
f = open(lock, 'r+')
fcntl.flock(f, fcntl.LOCK_EX)
open(held, 'w').close()
while not os.path.exists(go): time.sleep(0.01)
")

(deftest a-change-waits-for-another-processs-and-says-so-when-it-does-not-end
  ;; byj-r0ke: `byj schedule` is a process beside the session's
  (let [p (fresh-dir "held")
        now (System/currentTimeMillis)
        j (s/add! p {:prompt "check" :cron "* * * * *" :title "inbox" :session "s1" :expires? false} now)
        id (:id j)
        go (fn [n] (io/file p (str n ".go")))
        hold! (fn [n]
                (let [held (io/file p (str n ".held"))
                      proc (fx/start {:out :inherit :err :inherit} "python3" "-I" "-c" holder
                                     (str (io/file (s/root p) ".lock")) (str held) (str (go n)))]
                  (loop [i 0]
                    (cond (.exists held) proc
                          (> i 1200) (do (process/destroy-tree proc) (throw (ex-info "the holder did not start" {})))
                          :else (do (Thread/sleep 25) (recur (inc i)))))))]
    (testing "it waits, and is made on what the other left"
      (with-redefs [s/lock-wait-ms 60000]
        (let [proc (hold! "waits")]
          (try
            (let [change (future (s/spent! p id 1 now))]
              (is (= ::waiting (deref change 300 ::waiting)))
              (is (nil? (:usd-today (s/read-spec p id))) "nothing written while it is held")
              (spit (go "waits") "")
              (is (= 1.0 (:usd-today (deref change 30000 nil))))
              (is (= 1.0 (:usd-today (s/read-spec p id)))))
            (finally (process/destroy-tree proc))))))
    (testing "held too long, the change is refused and said, never made"
      (is (= "check" (s/ready-turn! p "s1" (+ now 120000))))
      (let [proc (hold! "stuck")
            before (s/read-spec p id)
            said (atom [])]
        (try
          (with-redefs [s/lock-wait-ms 50]
            (doseq [verb ["disable" "run-now" "remove"]]
              (is (str/includes?
                   (str (:error (json/read-str
                                 (with-out-str ((requiring-resolve 'brainyard.main/schedule-command)
                                                {:json true :questions [verb id]} {:project-dir p :working-dir p})))))
                   "held by another process")
                  (str "byj schedule " verb)))
            ((requiring-resolve 'brainyard.session/routine-ended!)
             {:config {:project-dir p :working-dir p :session-id "s1"} :st-memory (atom {}) :emit (fn [k t] (swap! said conj [k t]))}
             "check" {:answer "done" :usage {:cost 0.01}})
            (is (= 1 (count @said)) "the turn that ended is not the worse for it")
            (is (str/includes? (str (second (first @said))) "routine inbox: its cost was not counted")))
          (is (= before (s/read-spec p id)))
          (finally (process/destroy-tree proc)))
        (testing "and a holder that died holds nothing"
          (is (false? (:enabled (s/set-enabled! p id false)))))))))

(deftest a-job-past-its-days-cap-does-not-fire-and-counts-again-the-next-day
  ;; byj-6psj.6: a routine that runs while nobody watches is held to a day's
  ;; runs and dollars; past either it does not fire, saying :capped, and a new
  ;; local day counts again
  (let [p (fresh-dir "cap")
        t0 fri-midnight-utc
        at #(+ t0 (* % 60000))
        j (s/add! p {:prompt "check the inbox" :cron "* * * * *" :session "s1" :max-runs-per-day 2 :expires? false} t0)]
    (is (= "check the inbox" (s/ready-turn! p "s1" (at 1))))
    (is (= "check the inbox" (s/ready-turn! p "s1" (at 2))))
    (is (nil? (s/ready-turn! p "s1" (at 3))) "its two runs are the day's")
    (is (= {:last-status :capped :runs-today 2 :day (s/local-day (at 3))}
           (select-keys (s/read-spec p (:id j)) [:last-status :runs-today :day])))
    (testing "a new local day counts again"
      (is (= "check the inbox" (s/ready-turn! p "s1" (+ (at 3) (* 24 3600 1000)))))
      (is (= 1 (:runs-today (s/read-spec p (:id j))))))
    (testing "the day's dollars, counted as each turn it started ends"
      (let [k (s/add! p {:prompt "summarise" :cron "* * * * *" :session "s2" :max-usd-per-day 0.05 :expires? false} t0)]
        (is (= "summarise" (s/ready-turn! p "s2" (at 1))))
        (s/spent! p (:id k) 0.03 (at 1))
        (is (= "summarise" (s/ready-turn! p "s2" (at 2))))
        (s/spent! p (:id k) 0.03 (at 2))
        (is (nil? (s/ready-turn! p "s2" (at 3))) "past its dollars")
        (is (= :capped (:last-status (s/read-spec p (:id k)))))))
    (testing "a watch is held to its runs as well"
      (let [w (s/add-watch! p {:cmd "true" :every "5s" :once false :session "s3" :max-runs-per-day 1 :expires? false} t0)
            fired! (fn [text] (s/write-spec! p (assoc (s/read-spec p (:id w)) :pending text)))]
        (fired! "[watch] it changed")
        (is (= "[watch] it changed" (s/ready-turn! p "s3" (at 1) (fn [_]))))
        (fired! "[watch] again")
        (is (nil? (s/ready-turn! p "s3" (at 2) (fn [_]))) "its one run is the day's")
        (is (= :capped (:last-status (s/read-spec p (:id w)))))
        (is (nil? (:pending (s/read-spec p (:id w)))) "what it saw is dropped")))
    (testing "what a cap or a report refuses"
      (is (str/includes? (:error (s/add! p {:prompt "p" :cron "0 9 * * *" :max-runs-per-day 0})) "max-runs-per-day"))
      (is (str/includes? (:error (s/add! p {:prompt "p" :cron "0 9 * * *" :max-usd-per-day -1})) "max-usd-per-day"))
      (is (str/includes? (:error (s/add! p {:prompt "p" :cron "0 9 * * *" :report "loud"})) "invalid :report")))))

(deftest the-turn-a-job-started-knows-the-job
  ;; byj-6psj.5: what its turn's end reports, and to whom, is the job's — and
  ;; only that turn's
  (let [p (fresh-dir "fired")
        t0 fri-midnight-utc
        j (s/add! p {:prompt "check the inbox" :in "1m" :title "inbox" :session "s1" :report "leader"} t0)]
    (is (= :leader (:report j)))
    (is (= "check the inbox" (s/ready-turn! p "s1" (+ t0 60000))))
    (is (= {:id (:id j) :title "inbox" :report :leader} (s/take-fired! p "s1" "check the inbox")))
    (is (nil? (s/take-fired! p "s1" "check the inbox")) "taken once")
    (testing "a turn that is not the job's prompt is not the job's"
      (s/add! p {:prompt "again" :in "1m" :session "s1"} t0)
      (is (= "again" (s/ready-turn! p "s1" (+ t0 120000))))
      (is (nil? (s/take-fired! p "s1" "what the person typed"))))
    (testing "a job handed over that ran no turn is no one's once the session waits again"
      (s/add! p {:prompt "/schedule" :in "1m" :session "s1"} t0)
      (is (= "/schedule" (s/ready-turn! p "s1" (+ t0 180000))))
      (s/ready-turn! p "s1" (+ t0 180001))
      (is (nil? (s/take-fired! p "s1"))))))

;; byj-p5x0: a leader sets and changes its assistants' routines, as the workbench's rail does through
;; `byj schedule --session`, and each such call is asked about first
(deftest a-leader-works-on-its-assistants-routines
  (let [p (fresh-dir "members")
        leader "1790000000501-leader01"
        mail "1790000000502-mail0002"
        cfg {:project-dir p :working-dir p :session-id leader}
        _ (let [f (io/file (brainyard.teams/teams-dir cfg) "inbox" "team.edn")]
            (io/make-parents f)
            (spit f (pr-str {:id "inbox" :leader leader :created-at 1
                             :members [{:name "mail" :session-id mail :agent "mail"}
                                       {:name "gone" :session-id "1790000000503-gone0003" :closed? true}]})))
        tools (into {} (map (juxt :name identity)) (s/commands {}))
        call (fn [n args] ((:fn (tools n)) args {:config cfg :wakeups (atom [])}))]
    (testing "a routine of the member's: its session's, no expiry, its report and cap"
      (let [r (call "schedule$add" {:member "mail" :prompt "sort the inbox" :cron "0 9 * * 1-5" :report "leader" :max-runs-per-day 3})
            spec (s/read-spec p (:id r))]
        (is (= "mail" (:member r)))
        (is (= mail (:session spec)))
        (is (nil? (:expires-at spec)) "kept until removed")
        (is (= [:leader 3] [(:report spec) (:max-runs-per-day spec)]))
        (testing "listed as the member's, and every member's with *"
          (is (= [(:id r)] (map :id (:schedules (call "schedule$list" {:member "mail"})))))
          (is (= [["mail" (:id r)]] (map (juxt :member :id) (:schedules (call "schedule$list" {:member "*"})))))
          (is (empty? (:schedules (call "schedule$list" {}))) "not the leader's own"))
        (testing "changed in place: its cron and next fire, its report off, its cap; the rest kept"
          (let [u (call "schedule$update" {:member "mail" :id (:id r) :cron "30 8 * * *" :report "quiet" :max-runs-per-day 1})
                spec (s/read-spec p (:id r))]
            (is (= (:id r) (:id u)))
            (is (= ["30 8 * * *" "sort the inbox" nil 1] [(:cron spec) (:prompt spec) (:report spec) (:max-runs-per-day spec)]))
            (is (= (:next-fire spec) (:next-fire u))))
          (is (str/includes? (:error (call "schedule$update" {:member "mail" :id (:id r) :cron "bad"})) "invalid :cron"))
          (is (str/includes? (:error (call "schedule$update" {:member "mail" :id (:id r) :cmd "ls"})) "only a watch")))
        (testing "disabled, run now and removed as the member's"
          (is (= {:id (:id r) :enabled false} (call "schedule$disable" {:member "mail" :id (:id r)})))
          (is (= {:id (:id r) :queued true} (call "schedule$run-now" {:member "mail" :id (:id r)})))
          (is (= {:removed (:id r)} (call "schedule$remove" {:member "mail" :id (:id r)}))))))
    (testing "a member's watch repeats and stays until removed"
      (let [r (call "schedule$watch" {:member "mail" :cmd "ls" :every "5m"})
            spec (s/read-spec p (:id r))]
        (is (= [false nil mail] [(:once spec) (:expires-at spec) (:session spec)]))
        (is (= (* 10 60000) (:every (s/read-spec p (:id (call "schedule$update" {:member "mail" :id (:id r) :every "10m"})))))))
      (is (str/includes? (:error (call "schedule$update" {:member "mail" :id (:id (first (:schedules (call "schedule$list" {:member "mail"})))) :prompt "x"}))
                         "a watch has no prompt")))
    (testing "another session's job is not the member's"
      (let [own (s/add! p {:prompt "mine" :cron "0 * * * *" :session leader})]
        (is (str/includes? (:error (call "schedule$remove" {:member "mail" :id (:id own)})) "is not mail's"))))
    (testing "what names no member, and a session that leads no team, are refused"
      (is (str/includes? (:error (call "schedule$add" {:member "nobody" :prompt "x" :cron "0 9 * * *"})) "no member \"nobody\""))
      (is (str/includes? (:error ((:fn (tools "schedule$add")) {:member "mail" :prompt "x" :cron "0 9 * * *"}
                                  {:config (assoc cfg :session-id "1790000000599-other099") :wakeups (atom [])}))
                         "no open team")))
    (testing "a call on a member's routines carries :team/routine; one on this session's own does not"
      (is (= #{:team/routine} ((:effects-for (tools "schedule$add")) {:member "mail" :prompt "x"})))
      (is (nil? ((:effects-for (tools "schedule$add")) {:prompt "x"}))))))
