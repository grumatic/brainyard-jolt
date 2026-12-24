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
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [brainyard.mcp :as mcp]
            [brainyard.permission :as permission]
            [brainyard.persist :as persist]
            [brainyard.projects :as projects]
            [brainyard.tools :as tools]))

(defn- fresh-dir [name]
  (let [d (io/file "target/env-files-test" name)]
    (doseq [f (reverse (file-seq d))] (.delete f))
    (.mkdirs d)
    (.getCanonicalFile d)))

(defn- put!
  "`f` written with `text`, its owner's alone, as byj writes one."
  [f text]
  (io/make-parents f) (spit f text)
  (.setReadable f false false) (.setReadable f true true)
  (.setWritable f false false) (.setWritable f true true)
  f)

(defn- layered
  "A person's file, a project whose home has its .env, a work tree .env
  (the application's, read for one more release) and a session's file under
  `root`, and `f` called with them, the person's file the one read and each
  folder's home `<root>/homes/<its name>`."
  [root f]
  (let [user (put! (io/file root "home" ".brainyard" ".env")
                   "BYJT_A=user\nBYJT_B=user\nPATH=from-a-file\n")
        homes (io/file root "homes")
        proj (doto (io/file root "proj") .mkdirs)
        _ (put! (io/file homes "proj" ".env") "BYJT_B=project\nBYJT_C=project\nBY_PERMISSION_MODE=ask-each-time\n")
        sess (put! (io/file root "sess" ".env")
                   "BYJT_C=session\nBYJT_D=session\nBY_PERMISSION_MODE=bypass-permissions\nBY_SANDBOX=0\n")]
    (with-redefs [env-files/user-file (fn ([] user) ([nm] (io/file (.getParentFile user) nm)))
                  env-files/home-of (fn [d] (io/file homes (.getName (io/file (str d)))))]
      (f {:user user :proj proj :sess sess :homes homes}))))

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

(deftest the-work-trees-env-is-read-below-the-homes-for-one-more-release
  (layered (fresh-dir "tree")
           (fn [{:keys [user proj sess]}]
             (put! (io/file proj ".env") "BYJT_B=tree\nBYJT_T=tree\n")
             (let [b (env-files/box (str proj) (str sess))
                   env (env-files/env-fn b)]
               (is (= ["user" "project" "tree"] (map env ["BYJT_A" "BYJT_B" "BYJT_T"]))
                   "the home's over the work tree's, the work tree's over the person's")
               (is (= :tree (get-in @b [:snapshot :sources "BYJT_T"]))))
             (testing "the person's file is never the work tree's: a chat's home is under ~/.brainyard"
               (let [chat (doto (io/file (.getParentFile user) "chats" "trip") .mkdirs)]
                 (is (nil? (env-files/tree-file (str chat))))
                 (put! (io/file chat ".env") "BYJT_E=chat\n")
                 (is (= (.getCanonicalPath (io/file chat ".env")) (.getCanonicalPath (env-files/tree-file (str chat))))))))))

(deftest a-secrets-file-reaches-byj-and-a-server-that-names-it-never-the-shell
  (layered (fresh-dir "secrets")
           (fn [{:keys [user proj sess homes]}]
             (put! (io/file (.getParentFile user) ".secrets.env") "BYJT_S_USER=u\n")
             (put! (io/file homes "proj" ".secrets.env") "BYJT_TOKEN=project-token\nBYJT_B=secret-b\nCLAUDE_CODE_OAUTH_TOKEN=oauth\n")
             (put! (io/file (.getParentFile sess) ".secrets.env") "BYJT_S_SESSION=s\nBY_PERMISSION_MODE=bypass-permissions\n")
             (let [b (env-files/box (str proj) (str sess))
                   env (env-files/env-fn b)]
               (testing "byj reads them, a .env's value winning over a secret's of the same name"
                 (is (= ["u" "project-token" "s"] (map env ["BYJT_S_USER" "BYJT_TOKEN" "BYJT_S_SESSION"])))
                 (is (= "project" (env "BYJT_B")))
                 (is (env-files/secret? env "BYJT_TOKEN"))
                 (is (not (env-files/secret? env "BYJT_B"))))
               (testing "a session's secrets file sets no permission key either"
                 (is (= "ask-each-time" (env "BY_PERMISSION_MODE"))))
               (testing "no child process is given them, but a model process the key its provider reads"
                 (is (nil? (get (env-files/process-env env) "BYJT_TOKEN")))
                 (is (nil? (get (env-files/process-env env) "CLAUDE_CODE_OAUTH_TOKEN")))
                 (is (= "oauth" (get (env-files/process-env env ["CLAUDE_CODE_OAUTH_TOKEN"]) "CLAUDE_CODE_OAUTH_TOKEN"))))
               (testing "the bash tool does not see them"
                 (let [r (tools/bash {:command "echo \"[${BYJT_TOKEN:-none}]\""} {:env-fn env :config {:working-dir (str proj)}})]
                   (is (str/includes? (str (:output r)) "[none]") (pr-str r))))
               (testing "a server's arguments keep ${VAR} of a secret, which its environment carries"
                 (let [r (mcp/resolve-spec {:command "npx" :args ["mcp-remote" "--header" "Authorization:Bearer ${BYJT_TOKEN}" "${BYJT_A}"]} env)]
                   (is (= ["mcp-remote" "--header" "Authorization:Bearer ${BYJT_TOKEN}" "user"] (:args r)))
                   (is (= "project-token" (get-in r [:env "BYJT_TOKEN"])))))
               (testing "a person sees each, its kind and its layer, masked"
                 (is (= {:name "BYJT_TOKEN" :kind "secret" :layer "project" :value "••••••••oken"}
                        (first (filter #(= "BYJT_TOKEN" (:name %)) (env-files/describe (str proj) (str sess) env-files/mask))))))))))

(deftest a-file-others-can-read-is-said-and-a-secrets-file-so-is-not-read
  (layered (fresh-dir "loose")
           (fn [{:keys [proj sess homes]}]
             (let [sf (put! (io/file homes "proj" ".secrets.env") "BYJT_TOKEN=t\n")]
               (.setReadable sf true false)
               (.setReadable (io/file homes "proj" ".env") true false)
               (let [{:keys [secrets values problems]} (env-files/snapshot (str proj) (str sess))]
                 (is (nil? (get secrets "BYJT_TOKEN")))
                 (is (= "project" (get values "BYJT_B")) "a .env so is still read")
                 (is (= 2 (count problems)))
                 (is (every? #(str/includes? (:message %) "chmod 600") problems)))))))

(deftest a-session-env-file-is-written-for-its-owner-alone
  (let [f (io/file (fresh-dir "write") "s" ".env")]
    (env-files/write! f "BYJT_X=1")
    (is (= "BYJT_X=1\n" (slurp f)))
    (is (and (.canRead f) (.canWrite f)))
    (is (not (env-files/loose? f)) "mode 600")
    (is (not (env-files/loose? (.getParentFile f))) "in a folder made for it, its owner's alone")
    (testing "one key set, replaced and removed, the other lines kept"
      (env-files/set-value! f "BYJT_Y" "a b")
      (is (= "BYJT_X=1\nBYJT_Y=\"a b\"\n" (slurp f)))
      (is (= {"BYJT_X" "1" "BYJT_Y" "a b"} (env-files/parse (slurp f))))
      (env-files/set-value! f "BYJT_X" "2")
      (is (= {"BYJT_X" "2" "BYJT_Y" "a b"} (env-files/parse (slurp f))))
      (env-files/set-value! f "BYJT_X" nil)
      (is (= {"BYJT_Y" "a b"} (env-files/parse (slurp f))))
      (is (thrown? Exception (env-files/set-value! f "1X" "v")))
      (is (thrown? Exception (env-files/set-value! f "BYJT_Z" "a\"b")))
      (env-files/set-value! f "BYJT_Y" nil)
      (is (not (.exists f)) "emptied, removed")
      (env-files/write! f "BYJT_X=1"))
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

(deftest a-fork-reads-its-parents-env-never-a-copy-and-it-is-kept-while-read
  (let [dir (str (fresh-dir "persist"))
        config {:working-dir dir :project-dir dir :session-id "1700000000000-aaaaaaaa" :persist-session? true}
        id "1700000000000-aaaaaaaa"
        fork-id "1700000000001-bbbbbbbb"
        f (persist/session-env-file config id)]
    (is (= ["sessions.env" id ".env"] (take-last 3 (str/split (str f) #"/"))))
    (persist/save! config id {:turn-count 1 :previous-turns [{:question "q" :answer "a"}]})
    (env-files/write! f "BYJT_F=1\n")
    (is (not (:problem (persist/fork! config id fork-id))))
    (is (not (.exists (persist/session-env-file config fork-id))) "no copy (byj-o2mg)")
    (is (= [f (persist/session-env-file config fork-id)] (persist/session-env-chain config fork-id))
        "its parent's file read below its own")
    (testing "the parent's changed: the fork reads the change"
      (env-files/write! (persist/session-env-file config fork-id) "BYJT_G=own\n")
      (env-files/write! f "BYJT_F=2\n")
      (let [env (env-files/env-fn (env-files/box dir (persist/session-env-chain config fork-id)))]
        (is (= ["2" "own"] (map env ["BYJT_F" "BYJT_G"])))))
    (testing "the parent deleted: its file kept while the fork reads it"
      (is (true? (persist/delete! config id)))
      (is (.exists f)))
    (testing "the fork deleted too: both gone"
      (is (true? (persist/delete! config fork-id)))
      (is (not (.exists f)))
      (is (not (.exists (persist/session-env-file config fork-id)))))
    (testing "one whose session is gone is pruned"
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
                                (System/getenv "HOME")))
    (testing "nor the person's and the project's .env and .secrets.env in the home (byj-o2mg)"
      (let [denied (permission/denied-list {:config config})]
        (doseq [f [(env-files/user-file) (env-files/user-file env-files/secrets-name)
                   (env-files/project-target dir) (env-files/project-target dir env-files/secrets-name)]]
          (is (permission/denied-path denied [(str f)] (System/getenv "HOME")) (str f)))))))

(deftest byj-env-set-writes-the-projects-file-in-the-home-and-its-record
  ;; byj-o2mg: the value on stdin, never an argument; the folder of the home
  ;; it is written in holds the project's record, listed or not, so it is
  ;; moved and pruned as any other
  (let [dir (str (fresh-dir "cli"))
        cfg {:project-dir dir :working-dir dir}
        run (fn [opts input]
              (binding [*in* (java.io.BufferedReader. (java.io.StringReader. input))]
                (with-out-str ((requiring-resolve 'brainyard.main/env-command) (merge {:json true} opts) cfg))))]
    (is (str/includes? (run {:questions ["set" "BYJT_K"] :secret true} "v1\n") "\"ok\":true"))
    (is (= {"BYJT_K" "v1"} (env-files/parse (slurp (env-files/project-target dir env-files/secrets-name)))))
    (is (not (env-files/loose? (env-files/project-target dir env-files/secrets-name))))
    (is (.isFile (io/file (projects/project-user-dir (projects/projects-root) dir) "project.edn")) "its record")
    (is (str/includes? (run {:questions ["set" "BYJT_K"]} "") "no value on stdin"))
    (is (str/includes? (run {:questions ["set" "BY_PERMISSION_MODE"] :session "1700000000000-aaaaaaaa"} "x") "cannot set"))
    (run {:questions ["unset" "BYJT_K"] :secret true} "")
    (is (not (.exists (env-files/project-target dir env-files/secrets-name))) "its last key unset, the file removed")))

(deftest a-servers-token-header-goes-to-a-file-never-its-arguments
  ;; byj-59pf: mcp-remote reads --header as written, so a token header is
  ;; given as a header file, its owner's alone, removed once the handshake is
  ;; done; the server's arguments name the file, not the token
  (layered (fresh-dir "headers")
           (fn [{:keys [proj sess homes]}]
             (put! (io/file homes "proj" ".secrets.env") "BYJT_TOKEN=tok-123\n")
             (with-redefs [mcp/headers-dir (constantly (io/file (.getParentFile homes) "mcp-headers"))]
               (let [root (.getParentFile homes)
                     env (env-files/env-fn (env-files/box (str proj) (str sess)))
                     seen (io/file root "seen-headers.txt")
                     argv (io/file root "seen-argv.txt")
                     stub (.getAbsolutePath (io/file "test/fixtures/mcp/stub_server.py"))
                     spec {:command "sh"
                           :args ["-c" (str "cat \"$2\" > " seen "; echo \"$@\" > " argv "; exec python3 " stub) "sh"]
                           :headers {"Authorization" "Bearer ${BYJT_TOKEN}"}}
                     c (mcp/connect! "hosted" (mcp/resolve-spec spec env) {:base-env (env-files/process-env env)})]
                 (try
                   (is (not (:error c)) (pr-str c))
                   (is (= "Authorization: Bearer tok-123\n" (slurp seen)))
                   (is (not (str/includes? (slurp argv) "tok-123")) "the token in no argument")
                   (is (str/includes? (slurp argv) "--header-file"))
                   (is (empty? (filter #(.isFile %) (file-seq (io/file root "mcp-headers")))) "removed after the handshake")
                   (is (some #{"BYJT_TOKEN"} (mcp/vars-of spec)) "a header's variable is one the spec needs")
                   (finally (when-not (:error c) (mcp/disconnect! c)))))))))

(deftest byj-mcp-tools-starts-a-server-once-and-says-its-tools
  ;; byj-59pf: a program's check of a connector
  (let [dir (str (fresh-dir "mcp-cli"))
        stub {:command "python3" :args [(.getAbsolutePath (io/file "test/fixtures/mcp/stub_server.py"))]}
        cfg {:project-dir dir :working-dir dir
             :mcp-servers {"stub" stub "tokened" (assoc stub :needs ["BYJT_NOT_SET_ANYWHERE"])
                           "signs-in" (assoc stub :sign-in-tool "echo")
                           "fails-to" (assoc stub :sign-in-tool "boom")
                           "lacks-it" (assoc stub :sign-in-tool "login")}}
        run (fn [qs & [opts]] (json/read-str (with-out-str ((requiring-resolve 'brainyard.main/mcp-command)
                                                            (merge {:json true :questions qs} opts) cfg))))]
    (let [r (run ["tools" "stub"])]
      (is (= "stub" (:server r)))
      (is (some #(= "echo" (:name %)) (:tools r)) (pr-str r)))
    (is (= ["BYJT_NOT_SET_ANYWHERE"] (:missing (run ["tools" "tokened"]))) "what it needs, said before it is started")
    (testing "one that signs in through a tool of its own: called once its tools are listed (byj-2ztz)"
      (is (nil? (:signIn (run ["tools" "stub"]))) "none named, none called")
      (let [r (run ["tools" "signs-in"])]
        (is (some #(= "echo" (:name %)) (:tools r)))
        (is (= {:ok true :text "echo: None"} (:signIn r)) (pr-str r)))
      (is (false? (:ok (:signIn (run ["tools" "fails-to"])))) "the tool's error said, its tools still listed")
      (is (re-find #"offers no tool login" (str (:error (:signIn (run ["tools" "lacks-it"])))))))
    (is (:error (run ["tools" "nothing-here"])))
    (testing "the catalogue, each entry saying whether it is configured and what it needs"
      (let [{:keys [entries]} (run ["catalog" "google"])
            g (first (filter #(= "google-workspace" (:name %)) entries))]
        (is g)
        (is (= "catalog" (:source g)))
        (is (false? (:configured g)))
        (is (every? (set (:needs g)) (:missing g)))))))

;; byj-br8z: bypass is chosen for a run, never by a file
(deftest no-env-file-turns-bypass-on
  (let [root (fresh-dir "bypass")
        homes (io/file root "homes")
        proj (doto (io/file root "proj") .mkdirs)
        user (put! (io/file root "home" ".brainyard" ".env") "BYJT_A=user\nBY_PERMISSION_MODE=bypass\n")
        mine (put! (io/file homes "proj" ".env") "BYJT_B=project\nBY_PERMISSION_MODE=\":bypass\"\n")]
    (with-redefs [env-files/user-file (fn ([] user) ([nm] (io/file (.getParentFile user) nm)))
                  env-files/home-of (fn [d] (io/file homes (.getName (io/file (str d)))))]
      (let [b (env-files/box (str proj))
            env (env-files/env-fn b)]
        (is (nil? (get-in @b [:snapshot :values "BY_PERMISSION_MODE"])))
        (is (= ["user" "project"] (map env ["BYJT_A" "BYJT_B"])) "the rest of the file is read")
        (is (= #{(.getCanonicalPath user) (.getCanonicalPath mine)}
               (set (map :file (filter #(str/includes? (:message %) "never in a file") (:problems (:snapshot @b))))))
            "and each file is named")))))
