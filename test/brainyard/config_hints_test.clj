;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.config-hints-test
  "Config suggestions' signals (byj-kre5.1): what a session's own record
  shows a setting would have spared it, counted at no model cost."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.config :as config]
            [brainyard.context :as context]
            [brainyard.json :as json]
            [brainyard.proposals :as proposals]
            [brainyard.session :as session]
            [brainyard.config-hints :as ch]
            [brainyard.words :as words]))

(def ^:private hints (delay (ch/hints)))

(deftest every-setting-the-hints-name-is-a-config-key
  (let [named (concat (vals (:tool-families @hints)) (keep :key (vals (:signals @hints))))]
    (is (seq named))
    (doseq [k named]
      (is (contains? config/config-keys k) (str k " is not a config key")))))

(defn- turn
  "A trajectory record, with only what a test cares about."
  [& {:keys [ok tools notices q] :or {ok true q "q"}}]
  {:v 3 :question q :success ok
   :iterations [(cond-> {:n 1 :channel "tool" :tools (vec tools)}
                  notices (assoc :notices notices))]})

(defn- unbound
  "The notice the loop queues for calls to tools that are not bound, worded
  as the bundled resource words it — so a change to that wording that the
  hints' regex no longer reads fails here."
  [& names]
  (str/replace (:unbound-tool (words/edn-map "prompts/loop-notices.edn")) "{tools}" (str/join ", " names)))

(defn- found [config records]
  (into {} (map (juxt :key identity)) (ch/candidates config records @hints)))

(deftest no-records-no-candidates
  (is (= [] (ch/candidates {:max-output-chars 16000} [] @hints))))

(deftest a-call-to-an-unregistered-tool-points-at-the-setting-that-registers-it
  (let [rs [(turn :notices (unbound "claude$open")) (turn :notices (unbound "claude$say" "nope$x"))]
        c (get (found {} rs) :claude-tools?)]
    (is (= :unbound-tool (:signal c)))
    (is (= 2 (:count c)))
    (is (= ["claude$open" "claude$say"] (:evidence c)))
    (testing "a name no setting registers points at none"
      (is (= #{:claude-tools?} (set (keys (found {} rs)))))) 
    (testing "the notice is read among the iteration's others"
      (is (= 2 (:count (get (found {} [(turn :notices (str "[background] task-1 still running\n\n"
                                                          (unbound "drive$next" "drive$check")))])
                            :drive-tools?)))))
    (testing "nothing when the setting is on, or the call was seen once"
      (is (nil? (get (found {:claude-tools? true} rs) :claude-tools?)))
      (is (nil? (get (found {} (take 1 rs)) :claude-tools?))))))

(deftest results-the-prompt-cut-and-the-model-read-back-point-at-the-cap
  (let [big (fn [i] {:name "bash" :result "…" :full-chars 40000 :spilled (str "/t/it" i "-bash.txt")})
        back (fn [i] {:name "read-file" :args {:path (str "/t/it" i "-bash.txt")}})
        rs [(turn :tools [(big 1) (back 1) (big 2)])
            (turn :tools [(back 2) (big 3) (back 3) {:name "read-file" :full-chars 5000}])]
        c (get (found {:max-output-chars 16000} rs) :max-output-chars)]
    (is (= :cut-result (:signal c)))
    (is (= 3 (:count c)) "a result the record cut but the prompt kept whole is not counted")
    (is (= ["bash 40000 chars"] (:evidence c)))
    (testing "a cut the model never read back spared nothing (byj-kre5.4)"
      (is (nil? (get (found {:max-output-chars 16000} [(turn :tools [(big 1) (big 2) (big 3)])]) :max-output-chars))))
    (testing "a tree's own call is not the model's"
      (let [tree (fn [i] (assoc (big i) :node :x/y))]
        (is (nil? (get (found {:max-output-chars 16000}
                              [(turn :tools [(tree 1) (back 1) (tree 2) (back 2) (tree 3) (back 3)])])
                       :max-output-chars)))))
    (testing "under the threshold"
      (is (nil? (get (found {:max-output-chars 16000} (take 1 rs)) :max-output-chars))))))

(deftest turns-that-answered-by-one-procedure-point-at-skill-distillation
  (let [proc [{:name "bash"} {:name "agent$claude"} {:name "agent$claude"} {:name "bash"}]
        rs [(turn :tools proc) (turn :tools proc) (turn :ok false :tools proc)]
        c (get (found {} rs) :enable-skill-distillation)]
    (is (= :repeated-procedure (:signal c)))
    (is (= 2 (:count c)))
    (is (= ["bash → agent$claude → bash ×2"] (:evidence c)))
    (testing "an edit cycle of the plain tools is no procedure (byj-kre5.4)"
      (let [edit [{:name "bash"} {:name "write-file"} {:name "update-file"} {:name "bash"}]]
        (is (nil? (get (found {} [(turn :tools edit) (turn :tools edit) (turn :tools edit)])
                       :enable-skill-distillation)))))
    (testing "a turn that failed is no evidence"
      (is (nil? (get (found {} [(first rs) (last rs)]) :enable-skill-distillation))))
    (testing "one tool is no procedure"
      (is (nil? (get (found {} [(turn :tools [{:name "bash"}]) (turn :tools [{:name "bash"}])])
                     :enable-skill-distillation))))
    (testing "nothing when distillation is on"
      (is (nil? (get (found {:enable-skill-distillation true} rs) :enable-skill-distillation))))))

(deftest tool-run-bodies-of-one-shape-point-at-tool-distillation
  (let [run (fn [p] {:name "tool$run" :args {:body (str "(fn [_] (read-file {:path \"" p "\"}))")}})
        rs [(turn :tools [(run "a")]) (turn :tools [(run "b")])]
        c (get (found {} rs) :enable-tool-distillation)]
    (is (= :repeated-body (:signal c)))
    (is (= 2 (:count c)))
    (testing "args with string keys, as a model's JSON gives them"
      (is (= 2 (:count (get (found {} [(first rs) (turn :tools [{:name "tool$run" :args {"body" "(fn [_] (read-file {:path \"c\"}))"}}])])
                            :enable-tool-distillation)))))
    (testing "a run that failed is no evidence"
      (is (nil? (get (found {} [(first rs) (turn :tools [(assoc (run "b") :error? true)])]) :enable-tool-distillation))))
    (testing "nothing when tool distillation is on"
      (is (nil? (get (found {:enable-tool-distillation true} rs) :enable-tool-distillation))))))

;; --- the session runs it (byj-kre5.3) ----------------------------------------------

(defn- fresh-dir [name]
  (let [d (io/file "target/config-hints-test" name)]
    (doseq [f (reverse (file-seq d))] (.delete f))
    (.mkdirs d)
    (.getCanonicalPath d)))

(defn- judge? [messages] (some #(str/includes? (str (:content %)) "propose ONE setting") messages))

(defn- cutting-session
  "Two turns: the first reads three long files, each result past a small
  :max-output-chars, then reads back each whole the prompt cut (byj-kre5.4);
  the second answers at once. The judge, asked, picks
  :max-output-chars."
  [dir config]
  (let [calls (atom []) step (atom 0) out (atom []) events (atom []) sid (context/session-id)
        llm (fn [messages]
              (swap! calls conj (str/join "\n" (map :content messages)))
              (if (judge? messages)
                (json/write-str {:reasoning "r" :propose true :key ":max-output-chars"
                                 :why "Three reads were cut."})
                (case (swap! step inc)
                  1 (json/write-str {:reasoning "r" :answer ""
                                     :tool-calls (vec (for [i [1 2 3]]
                                                        {:tool-name "read-file" :tool-args {:path (str "big" i ".txt")}}))})
                  ;; read back what the prompt cut, by the spill each cut names:
                  ;; the calls a larger cap would have spared (byj-kre5.4)
                  2 (let [ps (distinct (re-seq #"/[A-Za-z0-9_./-]*/transcripts/[A-Za-z0-9_./-]+\.txt"
                                               (str/join "\n" (map :content messages))))]
                      (if (seq ps)
                        (json/write-str {:reasoning "r" :answer ""
                                         :tool-calls (vec (for [p ps] {:tool-name "read-file" :tool-args {:path p}}))})
                        (json/write-str {:reasoning "r" :tool-calls [] :answer "read"})))
                  (json/write-str {:reasoning "r" :tool-calls [] :answer "read"}))))]
    (doseq [i [1 2 3]] (spit (io/file dir (str "big" i ".txt")) (apply str (repeat 5000 (str i)))))
    (let [queue (atom ["read the big files" "again"])]
      (session/run {:lm {:provider :mock :format :mock :responses llm}
                    ;; a session id, as main gives a run: the trajectory the
                    ;; signals are counted from is kept under it
                    :config (merge {:working-dir dir :project-dir dir :max-iterations 4
                                    :session-id sid
                                    :show-recap? false :max-output-chars 1000}
                                   config)
                    :read-input (fn [_] (let [[l] @queue] (swap! queue #(vec (rest %))) l))
                    :emit (fn [kind text] (swap! out conj [kind text]))
                    :on-event (fn [ev data] (swap! events conj [ev data]))}))
    {:calls @calls :out @out
     :suggested (map second (filter #(= :session.config/suggested (first %)) @events))}))

(deftest config-suggestions-are-off-until-asked-for
  (let [dir (fresh-dir "session-off")
        {:keys [calls suggested]} (cutting-session dir {})]
    (is (not-any? #(str/includes? % "propose ONE setting") calls))
    (is (empty? suggested))
    (is (empty? (proposals/list-all {:project-dir dir} "config")))))

(deftest a-session-stages-one-setting-its-record-shows-it-lacks
  (let [dir (fresh-dir "session-on")
        {:keys [calls out suggested]} (cutting-session dir {:enable-config-suggestions true})]
    (testing "one judge, which read the candidate, its value and what the key does"
      (let [judged (filter #(str/includes? % "propose ONE setting") calls)]
        (is (= 1 (count judged)))
        (is (str/includes? (first judged) ":max-output-chars → 2000 (now 1000)"))
        (is (str/includes? (first judged) "signal: cut-result ×3"))
        (is (str/includes? (first judged) "Cap on a tool result in the prompt."))))
    (testing "staged at /proposals, said to the person, reported"
      (is (= ["config/max-output-chars"] (map :id (proposals/list-all {:project-dir dir} "config"))))
      (is (some #(and (= :info (first %)) (str/includes? (second %) "setting proposal staged: `config/max-output-chars`")) out))
      (is (= [{:outcome :staged :key :max-output-chars}] (map #(select-keys % [:outcome :key]) suggested))))))

(deftest a-staged-setting-is-named-once-in-the-next-turn
  (let [m (atom {:config-suggestion {:id "config/x" :summary "set :x to true" :why "W."}})]
    (session/config-hint {:st-memory m})
    (is (str/includes? (:config-hint @m) "/proposals accept config/x"))
    (is (str/includes? (:config-hint @m) "set :x to true"))
    (session/config-hint {:st-memory m})
    (is (nil? (:config-hint @m)))))
