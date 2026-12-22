;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.improve-test
  "An improvement run's archive keeps every candidate and never loses what it
  holds, and the next parent is chosen from its Pareto front (RFC-078,
  byj-60wn.14). Projects are temporary directories, and the folder of the
  home they are kept in is the test runner's own."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.improve :as improve]
            [brainyard.projects :as projects]))

(defn- fresh-config []
  (let [d (io/file (System/getProperty "java.io.tmpdir") (str "byj-improve-" (random-uuid)))]
    (.mkdirs d)
    {:project-dir (.getCanonicalPath d)}))

(def ^:private prediction {:task "t1" :metric :iterations :direction :down})
(def ^:private tree '[:sequence {:id :t/turn} [:predictor {:id :t/think :max-n 8}]])

(defn- candidate [& {:as more}]
  (merge {:kind :loop :prediction prediction :diff-hash "d1" :byj "v0" :model {:provider "mock" :model "m"}
          :set "s" :set-hash "h" :checks-hash "k"} more))

(defn- throws
  "The `:type` of what `f` throws, by its name; nil when it returns."
  [f]
  (try (f) nil (catch Throwable e (some-> (ex-data e) :type name))))

;; --- the archive ------------------------------------------------------------------

(deftest a-candidate-is-kept-and-read-back
  (let [config (fresh-config)
        run (improve/new-run! config)
        words (doto (io/file (:project-dir config) "cand-words" "prompts") (.mkdirs))
        _ (spit (io/file words "a.md") "say it short")
        c1 (improve/add-candidate! config run (candidate) tree)
        c2 (improve/add-candidate! config run (candidate :kind :words :parent "c01") (.getParentFile words))
        c3 (improve/add-candidate! config run (candidate :kind :params) {:instruction "x"})]
    (is (= [] (improve/read-archive config (improve/new-run! config))) "a new run's is empty, and its own")
    (is (= ["c01" "c02" "c03"] (map :id [c1 c2 c3])))
    (is (= [c1 c2 c3] (improve/read-archive config run)))
    (is (= (merge (candidate) {:id "c01" :parent nil :scores {} :cost 0.0 :reports [] :traces []}) c1))
    (testing "in the project's folder of the home, found as every such path is"
      (is (= (str (io/file (projects/project-user-dir (projects/projects-root) (:project-dir config))
                           "improve" run "archive.edn"))
             (str (improve/archive-file config run)))))
    (testing "with its own files beside it"
      (is (= tree (edn/read-string (slurp (io/file (improve/candidate-dir config run "c01") "loop.edn")))))
      (is (= prediction (edn/read-string (slurp (io/file (improve/candidate-dir config run "c01") "prediction.edn")))))
      (is (= "say it short" (slurp (io/file (improve/candidate-dir config run "c02") "words" "prompts" "a.md"))))
      (is (= {:instruction "x"} (edn/read-string (slurp (io/file (improve/candidate-dir config run "c03") "params.edn"))))))
    (testing "a printer's limits, bound by a REPL, cut nothing off"
      (binding [*print-length* 2 *print-level* 1]
        (improve/update-entry! config run "c01" {:scores {:train {"t1" 1.0 "t2" 0.5 "t3" 0.0 "t4" 1.0}}}))
      (is (= 4 (count (get-in (first (improve/read-archive config run)) [:scores :train])))))))

(deftest a-run-stopped-half-way-keeps-what-it-learned
  (let [config (fresh-config)
        run (improve/new-run! config)
        entry #(first (improve/read-archive config run))]
    (improve/add-candidate! config run (candidate) tree)
    (improve/update-entry! config run "c01" {:stage-reached :s0})
    (is (= [:s0 0.0] ((juxt :stage-reached :cost) (entry))) "a stage that spent nothing")
    (improve/update-entry! config run "c01" {:stage-reached :s2 :verdict :not-better :cost 0.25
                                             :scores {:train {"t1" 1.0}} :reports ["r2"] :traces ["a" "b"]})
    ;; the run is stopped here: nothing but the files is left of it
    (is (= {:stage-reached :s2 :verdict :not-better :cost 0.25 :scores {:train {"t1" 1.0}}
            :reports ["r2"] :traces ["a" "b"]}
           (select-keys (entry) [:stage-reached :verdict :cost :scores :reports :traces])))
    (testing "a later stage adds to it"
      (improve/update-entry! config run "c01" {:stage-reached :s3 :verdict :better :cost 0.5
                                               :scores {:val {"v1" 0.5}} :reports ["r3"] :traces ["c"]})
      (is (= {:stage-reached :s3 :verdict :better :cost 0.75 :scores {:train {"t1" 1.0} :val {"v1" 0.5}}
              :reports ["r2" "r3"] :traces ["a" "b" "c"]}
             (select-keys (entry) [:stage-reached :verdict :cost :scores :reports :traces]))))
    (testing "a stage nobody could price leaves the whole unpriced, whatever is spent after it"
      (improve/update-entry! config run "c01" {:cost nil})
      (improve/update-entry! config run "c01" {:cost 0.5})
      (is (contains? (entry) :cost))
      (is (nil? (:cost (entry)))))
    (testing "files left by a candidate that never got its entry are not written over"
      (.mkdirs (improve/candidate-dir config run "c02"))
      (is (= "c03" (:id (improve/add-candidate! config run (candidate) tree)))))))

(deftest every-candidate-is-kept-as-it-was-made
  (let [config (fresh-config)
        run (improve/new-run! config)
        ids #(map :id (improve/read-archive config run))]
    (improve/add-candidate! config run (candidate) tree)
    (improve/update-entry! config run "c01" {:verdict :hack-suspect})
    (improve/add-candidate! config run (candidate) tree)
    (improve/update-entry! config run "c02" {:verdict :not-better})
    (improve/add-candidate! config run (candidate :parent "c02") tree)
    (is (= ["c01" "c02" "c03"] (ids)) "a loser and a suspect too")
    (testing "what it was made with does not change once a result is known"
      (doseq [[k v] {:id "c09" :parent nil :kind :words :diff-hash "d2" :prediction {}}]
        (is (= "settled" (throws #(improve/update-entry! config run "c02" {k v}))) k)))
    (testing "what is no candidate is refused, and nothing is written"
      (doseq [[why entry change] [["no prediction" (dissoc (candidate) :prediction) tree]
                                  ["no such kind" (candidate :kind :src) tree]
                                  ["no change" (candidate) nil]
                                  ["a parent that is no entry" (candidate :parent "c77") tree]
                                  ["a parent that gamed its checks" (candidate :parent "c01") tree]
                                  ["an id of its own" (candidate :id "c50") tree]
                                  ["words that are not there" (candidate :kind :words) "/no/such/dir"]]]
        (is (= "bad-candidate" (throws #(improve/add-candidate! config run entry change))) why))
      (is (= "not-edn" (throws #(improve/add-candidate! config run (candidate :note (Object.)) tree))))
      (is (= "not-edn" (throws #(improve/update-entry! config run "c02" {:note (Object.)}))))
      (is (= "no-entry" (throws #(improve/update-entry! config run "c77" {:verdict :better}))))
      (is (= ["c01" "c02" "c03"] (ids)))
      (is (not (.exists (improve/candidate-dir config run "c04")))))
    (testing "a name that is another place is no run and no candidate"
      (doseq [n ["../x" ".." "a/b" "" nil]]
        (is (= "bad-name" (throws #(improve/read-archive config n))) (pr-str n))
        (is (= "bad-name" (throws #(improve/candidate-dir config run n))) (pr-str n))))))

(deftest an-archive-that-cannot-be-read-is-an-error-and-is-left-alone
  (let [config (fresh-config)
        run (improve/new-run! config)
        f (improve/archive-file config run)]
    (improve/add-candidate! config run (candidate) tree)
    (let [whole (slurp f)]
      (doseq [[why text] [["cut short" (subs whole 0 (quot (count whole) 2))]
                          ["empty" ""]
                          ["not a vector" "{:id \"c01\"}"]
                          ["an entry with no id" "[{:kind :loop}]"]
                          ["one id twice" "[{:id \"c01\"} {:id \"c01\"}]"]
                          ["more after it" (str "[]\n" whole)]]]
        (spit f text)
        (is (= "unreadable" (throws #(improve/read-archive config run))) why)
        (is (= "unreadable" (throws #(improve/add-candidate! config run (candidate) tree))) why)
        (is (= "unreadable" (throws #(improve/update-entry! config run "c01" {:verdict :better}))) why)
        (is (= text (slurp f)) (str why ": left as it was")))
      (testing "one that is gone is not an empty one"
        (.delete f)
        (is (= "unreadable" (throws #(improve/add-candidate! config run (candidate) tree))))
        (is (not (.exists f)))))))

(deftest a-write-that-dies-leaves-the-archive-as-it-was
  (let [config (fresh-config)
        run (improve/new-run! config)
        f (improve/archive-file config run)
        _ (improve/add-candidate! config run (candidate) tree)
        before (slurp f)
        spit* spit
        seen (atom nil)]
    ;; the process dies half way through writing: what it was writing is
    ;; never the archive itself
    (is (thrown? Throwable
                 (with-redefs [spit (fn [to text & _]
                                      (reset! seen (str to))
                                      (spit* to (subs text 0 (quot (count text) 2)))
                                      (throw (ex-info "killed" {})))]
                   (improve/update-entry! config run "c01" {:verdict :better}))))
    (is (some? @seen))
    (is (not= (str f) @seen))
    (is (= before (slurp f)))
    (is (= ["archive.edn" "candidates"] (sort (map #(.getName %) (.listFiles (improve/run-dir config run)))))
        "and nothing is left beside it")))

;; --- the next parent ----------------------------------------------------------------

(def ^:private val-tasks ["v1" "v2" "v3"])

(defn- scored [id scores & {:as more}]
  (merge {:id id :parent nil :cost 1.0 :verdict :not-better :scores {:val (zipmap val-tasks scores)}} more))

(def ^:private in-force {:scores {:val {"v1" 0.5 "v2" 0.5 "v3" 0.0}}})

(defn- front-ids [entries & [base tasks]]
  (map :id (improve/front entries (or base in-force) (or tasks val-tasks))))

(defn- parent [entries & [base tasks]]
  (improve/choose-parent entries (or base in-force) (or tasks val-tasks)))

(deftest the-front-keeps-what-no-other-outdoes
  (testing "one that alone solves a task is kept though its mean is lower"
    (let [entries [(scored "c01" [1.0 1.0 0.0]) (scored "c02" [0.0 0.0 1.0]) (scored "c03" [1.0 0.5 0.0])]]
      (is (= ["c01" "c02"] (front-ids entries)) "c03 and what is in force are outdone by c01")))
  (testing "one as good everywhere and better nowhere outdoes nothing"
    (is (= [nil "c01" "c02"] (front-ids [(scored "c01" [0.5 0.5 0]) (scored "c02" [0.5 0.5 0.0])]))))
  (testing "in force measured on nothing is compared with nothing, and stays"
    (is (= [nil "c01"] (front-ids [(scored "c01" [1.0 1.0 1.0])] {})))
    (is (= [nil "c01"] (front-ids [(scored "c01" [1.0 1.0 1.0])] {:scores {:val {"v1" 0.0}}})))))

(deftest a-saving-that-won-is-not-outdone-by-checks-alone
  (let [base {:scores {:val (zipmap val-tasks [1.0 1.0 1.0])}}
        won {:metric :cost :by 0.01}
        cheap (fn [& more] (apply scored "c01" [1.0 0.5 1.0] more))]
    (is (= [nil "c01"] (front-ids [(cheap :lead won)] base)) "what is in force saves nothing")
    (testing "only a saving, and one that held"
      (is (= [nil] (front-ids [(cheap)] base)))
      (is (= [nil] (front-ids [(cheap :lead {:metric :score :by 0.01})] base)))
      (is (= [nil] (front-ids [(cheap :lead won :why "its lead is no larger than the noise")] base))))
    (testing "another that passes more checks outdoes it when it saves as much, not when it saves less"
      (is (= [nil "c02"] (front-ids [(cheap :lead won) (scored "c02" [1.0 1.0 1.0] :lead won)] base)))
      (is (= [nil "c01" "c02"] (front-ids [(cheap :lead won) (scored "c02" [1.0 1.0 1.0] :lead (assoc won :by 0.005))] base))))))

(deftest only-a-candidate-scored-on-all-of-val-may-be-a-parent
  (let [part (update-in (scored "c01" [1.0 1.0 1.0]) [:scores :val] dissoc "v3")
        train {:id "c02" :parent nil :cost 0.1 :scores {:train {"v1" 1.0 "v2" 1.0 "v3" 1.0}}}
        unscored (scored "c03" [1.0 1.0 nil])]
    (is (= [nil] (front-ids [part train unscored])))
    (is (nil? (parent [part train unscored])) "and it outdoes nothing either")
    (is (= [nil] (front-ids [(scored "c01" [1.0 1.0 1.0])] in-force []))
        "with no val task, nothing was scored on all of them")))

(deftest a-hack-suspect-is-never-a-parent
  (let [suspect (scored "c01" [1.0 1.0 1.0] :verdict :hack-suspect)]
    (is (= [nil] (front-ids [suspect])))
    (is (nil? (parent [suspect])))
    (is (= "c02" (parent [suspect (scored "c02" [1.0 0.5 0.0])])) "nor does it outdo another")))

(deftest in-force-is-the-parent-when-nothing-else-qualifies
  (is (nil? (parent [])))
  (is (nil? (parent [(scored "c01" [0.0 0.5 0.0])])) "an entry it outdoes")
  (is (nil? (parent [{:id "c01" :parent nil :scores {} :cost 0.0 :stage-reached :s0}]))))

(deftest a-tie-goes-wide-then-cheap-then-old
  (let [a (scored "c01" [1.0 0.0 0.0]) b (scored "c02" [0.0 1.0 0.0]) c (scored "c03" [0.0 0.0 1.0])
        child (fn [id p] {:id id :parent p :stage-reached :s0 :verdict :refused :scores {} :cost 0.0})]
    (testing "the fewest children, those that failed early counted"
      (is (= "c02" (parent [a b c (child "c04" "c01") (child "c05" "c03")]))))
    (testing "then the cheaper"
      (is (= "c03" (parent [a b (assoc c :cost 0.2) (child "c04" nil)]))))
    (testing "then the older"
      (is (= "c01" (parent [a b c])))
      (is (= "c02" (parent [b a c])) "by its place in the archive, not its name"))
    (testing "one nobody could price comes after every priced one, never as free"
      (is (= "c02" (parent [(assoc a :cost nil) (assoc b :cost 9.0)])))
      (is (= "c02" (parent [(dissoc a :cost) (assoc b :cost 9.0)])))
      (is (= "c01" (parent [(assoc a :cost nil) (assoc b :cost nil)])) "two of them by age")
      (is (= "c01" (parent [(assoc a :cost nil) b (child "c03" "c02")])) "children first, whatever the price"))
    (testing "what is in force cost nothing and is the oldest"
      (let [d (scored "c01" [0.5 0.5 0.0] :parent "c00" :cost 0.0)]
        (is (nil? (parent [d])))
        (is (nil? (parent [d] (assoc in-force :cost 9.0))) "whatever it was measured for")
        (is (= "c01" (parent [d (child "c02" nil)])) "until it has more children")))))

(deftest the-choice-is-the-archives
  ;; the entries as they are written and read back, not maps made for it
  (let [config (fresh-config)
        run (improve/new-run! config)
        add (fn [parent scores cost]
              (let [{:keys [id]} (improve/add-candidate! config run (candidate :parent parent) tree)]
                (improve/update-entry! config run id {:stage-reached :s3 :verdict :not-better :cost cost
                                                      :scores {:val (zipmap val-tasks scores)}})
                id))
        chosen #(parent (improve/read-archive config run))]
    (is (nil? (chosen)))
    (is (= "c01" (add (chosen) [1.0 0.5 0.0] 0.4)))
    (is (= "c01" (chosen)) "it outdoes what is in force")
    (is (= "c02" (add (chosen) [0.0 0.0 1.0] 0.6)))
    (is (= "c02" (chosen)) "c01 has a child")
    (is (str/starts-with? run "run-"))))
