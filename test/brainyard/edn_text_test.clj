;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.edn-text-test
  "One value of an EDN file changed in its text (byj-1v78.85)."
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.edn-text :as et]))

(def ^:private at [:agent :config])

(def ^:private file
  (str ";; 우리 팀 설정 {\n"
       "{:agent {:config {;; the summary is off\n"
       "                  :recap? false ; it says } too much\n"
       "                  :max-iterations 7}}\n"
       " ;; another program's\n"
       " :other {:x \"a ; } b\" #_:gone :c \\}}}\n"))

(deftest a-value-changes-and-the-rest-stays
  (testing "a value there already"
    (is (= (str/replace file "7" "9") (et/put file (conj at :max-iterations) 9)))
    (is (= (str/replace file "false" "true") (et/put file (conj at :recap?) true))))
  (testing "a new key goes under the last, in its column"
    (is (= (str/replace file "7}}" "7\n                  :stream? true}}") (et/put file (conj at :stream?) true))))
  (testing "and not between the last value and the comment beside it"
    (is (= "{:agent {:config {:a 1 ; one\n                  :b 2\n}}}"
           (et/put "{:agent {:config {:a 1 ; one\n}}}" (conj at :b) 2))))
  (testing "sections not there are made"
    (doseq [s ["{}" "{ }" "; mine\n{}" "{:mcp {:servers {}}}" "{:agent {}}" "{:agent nil}" "{:agent {:config {; none yet\n}}}"]]
      (let [out (et/put s (conj at :b) {:c [1 "x"]})]
        (is (= (assoc-in (edn/read-string s) (conj at :b) {:c [1 "x"]}) (edn/read-string out)) out)
        (is (= (str/includes? s ";") (str/includes? out ";")))))))

(deftest a-key-goes-with-the-comment-beside-it
  (is (= (str/replace file "\n                  :recap? false ; it says } too much" "") (et/cut file (conj at :recap?))))
  (doseq [s [file "{:agent {:config {:a 1, :recap? false, :b 2}}}" "{:agent {:config {:recap? false}}}"
             "{:agent {:config {:recap? false :b 2}}}" "{:agent {:config {:a 1\n ; why\n :recap? false}}}"
             "{:agent {:config {:recap? false ; why\n :b 2}}}" "{:agent {:config {:a 1 :recap? false ; why\n}}}"
             "{:agent {:config {:a 1}}}"]]
    (is (= (update-in (edn/read-string s) at dissoc :recap?) (edn/read-string (et/cut s (conj at :recap?)))) s))
  (is (= "{:agent {:config {:a 1}}}" (et/cut "{:agent {:config {:a 1\n                  :recap? false}}}" (conj at :recap?)))))

(deftest what-cannot-be-followed-is-nil
  (doseq [s ["" "[1]" "{:agent" "{:agent {:config [1]}}" "#:agent{:config {}}" "{:agent \"x}"]]
    (is (nil? (et/put s (conj at :b) 1)) s)))
