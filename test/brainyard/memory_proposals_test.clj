;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.memory-proposals-test
  "Memory suggestions (byj-4t3l): what a session learned, proposed to a person
  and stored only when they accept."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.context :as context]
            [brainyard.effect :as fx]
            [brainyard.json :as json]
            [brainyard.memory-proposals :as mp]
            [brainyard.proposals :as proposals]
            [brainyard.session :as session]))

(defn- fresh-dir [name]
  (let [d (io/file "target/memory-proposals-test" name)]
    (doseq [f (reverse (file-seq d))] (.delete f))
    (.mkdirs d)
    ;; the project's folder of the run's home outlives the directory
    (doseq [f (reverse (file-seq (mp/proposals-dir {:project-dir (.getCanonicalPath d)})))] (.delete f))
    (.getCanonicalPath d)))

(defn- store
  "Config of a store that lists `listed` and appends what it is given to `kept`."
  [dir & [listed store-body]]
  (let [script (fn [n body]
                 (let [f (io/file dir n)]
                   (spit f (str "#!/bin/sh\n" body "\n"))
                   (fx/sh {:out :string :err :string} "chmod" "+x" (.getPath f))
                   (.getPath f)))]
    {:working-dir dir :project-dir dir
     :memory-recall-cmd [(script "recall.sh" "echo none")]
     :memory-list-cmd [(script "list.sh" (str "echo '" (json/write-str (or listed {})) "'"))]
     :memory-store-cmd [(script "store.sh" (or store-body (str "echo \"$*\" >> " dir "/kept")))]}))

(def ^:private text "[Turn 3]\nPERSON: never deploy on a Friday, the on-call is one person\nAGENT: noted")
(def ^:private good {:key "deploy-freeze" :memory "No deploys on Fridays: only one person is on call."
                     :quote "never deploy on a **Friday**" :session "s1" :turns [1 3]})

(deftest a-candidate-is-staged-only-when-the-session-shows-it
  (let [dir (fresh-dir "stage") config (store dir)
        refused (fn [c & [stored]] (:error (mp/stage! config text (or stored []) (merge good c))))]
    (testing "refused: words the session does not hold, a key that is a path or a flag, one stored already, a secret, nothing"
      (is (str/includes? (refused {:quote "deploy whenever you like"}) "not in the session"))
      (is (str/includes? (refused {:quote "never"}) "not in the session") "too short to show anything")
      (doseq [k ["../x" "a/b" "--force" "" "with space"]] (is (str/includes? (refused {:key k}) "no slug") k))
      (is (str/includes? (refused {} ["deploy-freeze"]) "stored already"))
      (is (str/includes? (refused {:memory "The key is sk-ant-api03-abcdefghijklmnopqrstuvwxyz0123456789ABCD"}) "secret"))
      (is (str/includes? (refused {:memory " "}) "says nothing"))
      (is (empty? (proposals/list-all config "memory"))))
    (testing "staged, listed, and read with what it rests on and where it would go"
      (is (= "memory/deploy-freeze" (:id (mp/stage! config text [] good))))
      (is (= [["memory/deploy-freeze" (:memory good)]] (map (juxt :id :summary) (proposals/list-all config "memory"))))
      (let [b (:body (proposals/read-one config "memory/deploy-freeze"))]
        (doseq [s [(:memory good) (:quote good) "session s1, turns 1–3" "store.sh"]] (is (str/includes? b s))))
      (is (not (.exists (io/file dir "kept"))) "nothing is stored by staging"))))

(deftest a-person-decides-what-is-remembered
  (testing "accepted: stored under its key, once"
    (let [dir (fresh-dir "accept") config (store dir)]
      (mp/stage! config text [] good)
      (is (str/includes? (:said (proposals/accept! config "deploy-freeze" {})) "remembered `deploy-freeze`"))
      (is (= (str (:memory good) " --key deploy-freeze\n") (slurp (io/file dir "kept"))))
      (is (empty? (proposals/list-all config "memory")))
      (is (str/includes? (:error (proposals/accept! config "memory/deploy-freeze" {})) "accepted, not pending"))))
  (testing "rejected: nothing stored, and not proposed again"
    (let [dir (fresh-dir "reject") config (store dir)]
      (mp/stage! config text [] good)
      (proposals/reject! config "memory/deploy-freeze")
      (is (not (.exists (io/file dir "kept"))))
      (is (= ["deploy-freeze"] (mp/known-keys config)) "a judge is told of it")
      (is (str/includes? (:error (mp/stage! config text [] good)) "proposed before"))))
  (testing "a key stored since it was staged is not written over"
    (let [dir (fresh-dir "taken") config (store dir {"deploy-freeze" "Written by another session."})]
      (mp/stage! config text [] good)
      (is (str/includes? (:error (proposals/accept! config "memory/deploy-freeze" {})) "has that key now"))
      (is (not (.exists (io/file dir "kept"))))))
  (testing "a store that fails leaves it waiting"
    (let [dir (fresh-dir "fails") config (store dir {} "echo no database; exit 1")]
      (mp/stage! config text [] good)
      (is (str/includes? (:error (proposals/accept! config "memory/deploy-freeze" {})) "no database"))
      (is (= 1 (count (proposals/list-all config "memory"))))))
  (testing "a person may reword it, but not what the session showed"
    (let [dir (fresh-dir "edited") config (store dir)
          f (io/file (mp/proposals-dir config) "deploy-freeze.edn")]
      (mp/stage! config text [] good)
      (spit f (str/replace (slurp f) "No deploys on Fridays" "Friday is frozen"))
      (spit f (str/replace (slurp f) "never deploy" "always deploy"))
      (is (str/includes? (:error (proposals/accept! config "memory/deploy-freeze" {})) "not as it was staged"))
      (spit f (str/replace (slurp f) "always deploy" "never deploy"))
      (is (:said (proposals/accept! config "memory/deploy-freeze" {})))
      (is (str/includes? (slurp (io/file dir "kept")) "Friday is frozen")))))

(defn- run-turns
  "A session of `n` turns whose judge names `cands`; what it was asked, said and reported."
  [n config cands]
  (let [asked (atom []) out (atom []) events (atom [])
        queue (atom (vec (cons "never deploy on a Friday, one person is on call" (map #(str "question " %) (range 2 (inc n))))))
        lm {:provider :mock :format :mock
            :responses (fn [messages]
                         (let [all (str/join "\n" (map :content messages))]
                           (if (str/includes? all "worth remembering for LATER sessions")
                             (do (swap! asked conj all) (json/write-str {:candidates cands}))
                             (json/write-str {:reasoning "r" :tool-calls [] :answer "ok"}))))}]
    (session/run {:lm lm
                  ;; the judge runs off the turn, and the session's end cancels one
                  ;; still at it after :self-improve-drain-ms, which then reports
                  ;; nothing. A loaded machine can take longer than the 3 s default
                  ;; over the list script, failing a test, or passing one that
                  ;; expects no judge (byj-jjau)
                  :config (merge {:max-iterations 2 :session-id (context/session-id) :show-recap? false :memory-hint? false
                                  :self-improve-drain-ms 60000}
                                 config)
                  :read-input (fn [_] (let [[l] @queue] (swap! queue #(vec (rest %))) l))
                  :emit (fn [k t] (swap! out conj [k t]))
                  :on-event (fn [e d] (swap! events conj [e d]))})
    {:asked @asked :out @out :suggested (map second (filter #(= :session.memory/suggested (first %)) @events))}))

(deftest a-session-proposes-what-it-learned
  (let [dir (fresh-dir "session") config (assoc (store dir {"old-key" "An old memory."}) :enable-memory-suggestions true)
        _ (spit (io/file dir "AGENTS.md") "Sign every commit.")
        {:keys [asked out suggested]} (run-turns 16 config [good (assoc good :key "made-up" :quote "words nobody said here")])]
    (testing "the session's end did not cancel the judge, which would report nothing"
      (is (empty? (filter #(str/includes? (str (second %)) "did not finish in time") out))))
    (testing "once in :every turns, a judge reads the turns, the project's instructions and the keys kept"
      (is (= 1 (count asked)))
      (doseq [s ["PERSON: never deploy on a Friday" "Sign every commit." "old-key"]] (is (str/includes? (first asked) s))))
    (testing "what the session shows is staged and said; what it does not is refused"
      (is (= ["memory/deploy-freeze"] (map :id (proposals/list-all config "memory"))))
      (is (some #(and (= :info (first %)) (str/includes? (str (second %)) "`memory/deploy-freeze` — No deploys on Fridays")) out))
      (is (= [{:outcome :staged :turn 15 :candidates 2 :ids ["memory/deploy-freeze"]}]
             (map #(select-keys % [:outcome :turn :candidates :ids]) suggested)))
      (is (= 1 (count (:refused (first suggested)))))
      (is (not (.exists (io/file dir "kept"))) "nothing is stored until a person accepts"))))

(deftest memory-suggestions-are-off-until-asked-for
  (testing "off by default"
    (is (empty? (:asked (run-turns 16 (store (fresh-dir "off")) [good])))))
  (testing "not before :every turns"
    (is (empty? (:asked (run-turns 14 (assoc (store (fresh-dir "short")) :enable-memory-suggestions true) [good])))))
  (testing "nor where there is no store to keep one"
    (let [dir (fresh-dir "no-store")]
      (is (empty? (:asked (run-turns 16 {:working-dir dir :project-dir dir :enable-memory-suggestions true
                                         :memory-recall-cmd ["no-such-store-cmd"] :memory-store-cmd ["no-such-store-cmd"]} [good])))))))
