;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.env-files-test
  "A run's environment from its `.env` files (RFC-013, byj-tbku): the
  person's, the project's and a session's own, layered under the process's
  own variables; read again at a turn's start; given to what a session
  starts; the session's own kept from its tools and from the permissions."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.env-files :as env-files]
            [brainyard.llm :as llm]
            [brainyard.mcp :as mcp]
            [brainyard.permission :as permission]
            [brainyard.persist :as persist]
            [brainyard.tools :as tools]))

(defn- fresh-dir [name]
  (let [d (io/file "target/env-files-test" name)]
    (doseq [f (reverse (file-seq d))] (.delete f))
    (.mkdirs d)
    (.getCanonicalFile d)))

(defn- put! [f text] (io/make-parents f) (spit f text) f)

(defn- layered
  "A person's file, a project with its .env and a session's file under
  `root`, and `f` called with them, the person's file the one read."
  [root f]
  (let [user (put! (io/file root "home" ".brainyard" ".env")
                   "BYJT_A=user\nBYJT_B=user\nPATH=from-a-file\n")
        proj (io/file root "proj")
        _ (put! (io/file proj ".env") "BYJT_B=project\nBYJT_C=project\nBY_PERMISSION_MODE=ask-each-time\n")
        sess (put! (io/file root "sess" ".env")
                   "BYJT_C=session\nBYJT_D=session\nBY_PERMISSION_MODE=bypass-permissions\nBY_SANDBOX=0\n")]
    (with-redefs [env-files/user-file (constantly user)]
      (f {:user user :proj proj :sess sess}))))

(deftest the-files-are-layered-and-the-process-wins
  (layered (fresh-dir "layers")
           (fn [{:keys [proj sess]}]
             (let [b (env-files/box (str proj) (str sess))
                   env (env-files/env-fn b)]
               (testing "the person's, the project's, the session's: each over the one before"
                 (is (= ["user" "project" "session" "session"] (map env ["BYJT_A" "BYJT_B" "BYJT_C" "BYJT_D"])))
                 (is (= {"BYJT_A" :user "BYJT_B" :project "BYJT_C" :session "BYJT_D" :session}
                        (select-keys (:sources (:snapshot @b)) ["BYJT_A" "BYJT_B" "BYJT_C" "BYJT_D"]))))
               (testing "a variable the process has wins over every file"
                 (is (= (System/getenv "PATH") (env "PATH"))))
               (testing "the session's file sets no permission or sandbox key; the project's does, as it always has"
                 (is (= "ask-each-time" (env "BY_PERMISSION_MODE")))
                 (is (nil? (env "BY_SANDBOX")))
                 (is (= {"BY_PERMISSION_MODE" :session "BY_SANDBOX" :session} (:refused (:snapshot @b)))))
               (testing "read again: the names whose value changed, and nothing when none did"
                 (spit sess "BYJT_C=session-2\n")
                 (is (= ["BYJT_C" "BYJT_D"] (env-files/refresh! b))
                     "a refused key was never a value, so it does not change")
                 (is (= "session-2" (env "BYJT_C")))
                 (is (nil? (env "BYJT_D")))
                 (is (= [] (env-files/refresh! b))))
               (testing "without a session file, the person's and the project's"
                 (is (= ["BYJT_C"] (env-files/refresh! b nil)))
                 (is (= "project" (env "BYJT_C"))))))))

(deftest a-childs-environment-says-which-keys-came-from-the-shared-files
  (layered (fresh-dir "child")
           (fn [{:keys [proj sess]}]
             (let [env (env-files/env-fn (env-files/box (str proj) (str sess)))
                   fe (env-files/file-env env)
                   pe (env-files/process-env env)]
               (is (= "session" (get fe "BYJT_D")))
               (is (nil? (get fe "PATH")) "what the process has is not the files' to give")
               (testing "the person's and the project's are named, for a byj child to read from its own files; the session's are not"
                 (is (= ["BYJT_A" "BYJT_B" "BY_PERMISSION_MODE"] (str/split (get fe env-files/keys-var) #","))))
               (is (= (System/getenv "HOME") (get pe "HOME")) "the whole environment, the process's under the files'")
               (is (= "session" (get pe "BYJT_D")))
               (is (nil? (env-files/process-env (fn [k] (System/getenv k))))
                   "an env-fn with no box gives a child nothing to change")))))

(deftest the-persons-file-is-never-the-projects
  (layered (fresh-dir "chat")
           (fn [{:keys [user]}]
             ;; a chat's home is under ~/.brainyard: walking up passes the person's file by
             (let [chat (doto (io/file (.getParentFile user) "chats" "trip") .mkdirs)]
               (is (not= (.getCanonicalPath user) (some-> (env-files/project-file (str chat)) .getCanonicalPath)))
               (put! (io/file chat ".env") "BYJT_E=chat\n")
               (is (= (.getCanonicalPath (io/file chat ".env")) (.getCanonicalPath (env-files/project-file (str chat)))))))))

(deftest a-session-env-file-is-written-for-its-owner-alone
  (let [f (io/file (fresh-dir "write") "s" ".env")]
    (env-files/write! f "BYJT_X=1")
    (is (= "BYJT_X=1\n" (slurp f)))
    (is (and (.canRead f) (.canWrite f)))
    (env-files/write! f "")
    (is (not (.exists f)) "an empty text removes it"))
  (is (= "" (env-files/mask "")))
  (is (= "•••" (env-files/mask "abc")))
  (is (= "••••••••wxyz" (env-files/mask "sk-0123456789-wxyz"))))

(deftest a-key-the-environment-gave-is-read-again-one-given-is-kept
  (let [lm (llm/create-lm :openai {"OPENAI_API_KEY" "k1"} {:model "gpt-4.1-mini"})]
    (is (= "k1" (:api-key lm)))
    (is (= "k2" (:api-key (llm/with-env-creds lm {"OPENAI_API_KEY" "k2"}))))
    (is (= "k1" (:api-key (llm/with-env-creds lm (constantly nil)))) "a key gone from the files leaves the last one"))
  (testing "one the caller gave stays the caller's"
    (let [lm (llm/create-lm :openai {"OPENAI_API_KEY" "k1"} {:model "gpt-4.1-mini" :api-key "given"})]
      (is (= "given" (:api-key (llm/with-env-creds lm {"OPENAI_API_KEY" "k2"}))))))
  (testing "a key written after the session opened reaches its next call"
    (let [lm (llm/create-lm :openai (constantly nil) {:model "gpt-4.1-mini"})]
      (is (nil? (:api-key lm)))
      (is (= "late" (:api-key (llm/with-env-creds lm {"OPENAI_API_KEY" "late"}))))))
  (is (= {:provider :mock} (llm/with-env-creds {:provider :mock} {"OPENAI_API_KEY" "x"}))))

(deftest the-bash-tool-runs-with-what-the-files-give
  (layered (fresh-dir "bash")
           (fn [{:keys [proj sess]}]
             (let [env (env-files/env-fn (env-files/box (str proj) (str sess)))
                   r (tools/bash {:command "echo \"$BYJT_A/$BYJT_C/${BYJT_UNSET:-none}\""}
                                 {:env-fn env :config {:working-dir (str proj)}})]
               (is (str/includes? (str (:output r)) "user/session/none") (pr-str r))))))

(deftest a-server-starts-with-the-files-and-again-when-a-variable-it-names-changes
  (layered (fresh-dir "mcp")
           (fn [{:keys [proj sess]}]
             (spit sess "BYJT_TOKEN=one\nBYJT_OTHER=other\n")
             (let [eb (env-files/box (str proj) (str sess))
                   b (mcp/box (env-files/env-fn eb))
                   stub {:command "python3" :args [(.getAbsolutePath (io/file "test/fixtures/mcp/stub_server.py"))]}
                   specs {"named" (assoc stub :needs ["BYJT_TOKEN"]) "plain" stub}
                   env-of (fn [n v] (some-> (get-in @b [:clients n]) (mcp/call-tool "env" {:name v}) :result))]
               (try
                 (is (= [["named" :started] ["plain" :started]] (sort (mcp/reconcile! b specs))))
                 (mcp/await-started b ["named" "plain"] 20000)
                 (is (= "=one" (env-of "named" "BYJT_TOKEN")))
                 (is (= "=other" (env-of "plain" "BYJT_OTHER")) "a server has every key the files give")
                 (testing "the token changed in the session's file: the server that names it starts again, the other stays"
                   (spit sess "BYJT_TOKEN=two\nBYJT_OTHER=other\n")
                   (is (= ["BYJT_TOKEN"] (env-files/refresh! eb)))
                   (is (= [["named" :restarted]] (mcp/reconcile! b specs)))
                   (mcp/await-started b ["named" "plain"] 20000)
                   (is (= "=two" (env-of "named" "BYJT_TOKEN"))))
                 (is (= [] (mcp/reconcile! b specs)) "nothing changed, nothing restarted")
                 (finally (mcp/stop-all! b)))))))

(deftest a-sessions-own-env-goes-with-a-fork-and-out-with-the-session
  (let [dir (str (fresh-dir "persist"))
        config {:working-dir dir :project-dir dir :session-id "1700000000000-aaaaaaaa" :persist-session? true}
        id "1700000000000-aaaaaaaa"
        fork-id "1700000000001-bbbbbbbb"
        f (persist/session-env-file config id)]
    (is (= ["sessions.env" id ".env"] (take-last 3 (str/split (str f) #"/"))))
    (persist/save! config id {:turn-count 1 :previous-turns [{:question "q" :answer "a"}]})
    (env-files/write! f "BYJT_F=1\n")
    (is (not (:problem (persist/fork! config id fork-id))))
    (is (= "BYJT_F=1\n" (slurp (persist/session-env-file config fork-id))) "a fork goes on with the same work")
    (is (true? (persist/delete! config id)))
    (is (not (.exists f)) "deleted with its session")
    (is (.exists (persist/session-env-file config fork-id)))
    (testing "one whose session is gone is pruned"
      (persist/delete! config fork-id)
      (env-files/write! (persist/session-env-file config "1700000000002-cccccccc") "BYJT_G=1")
      (persist/prune! config)
      (is (not (.exists (persist/session-env-file config "1700000000002-cccccccc")))))))

(deftest a-sessions-tools-cannot-reach-the-sessions-own-env-files
  (let [dir (str (fresh-dir "gate"))
        config {:working-dir dir :project-dir dir}
        own (str (persist/session-env-dir config))]
    (is (some #{own} (permission/denied-list {:config config})))
    (is (permission/denied-path (permission/denied-list {:config config})
                                [(str own "/1700000000000-aaaaaaaa/.env")]
                                (System/getenv "HOME")))))
