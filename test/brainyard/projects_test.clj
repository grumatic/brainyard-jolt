;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.projects-test
  "The person's project registry, `~/.brainyard/projects` (RFC-074): the
  slug brainyard's `by` computes, the record it writes, and `byj projects`.
  Every registry here is in a temporary home."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.json :as json]
            [brainyard.main :as main]
            [brainyard.projects :as projects]))

(defn- temp-dir [prefix]
  (let [d (io/file (System/getProperty "java.io.tmpdir") (str prefix "-" (random-uuid)))]
    (.mkdirs d)
    (.getCanonicalPath d)))

(defn- root-in [home] (projects/projects-root home))

(deftest the-slug-is-brainyards-byte-for-byte
  ;; by and byj keep one folder for one project only if both name it alike:
  ;; the first 4 bytes of SHA-256 over the canonical path's UTF-8, pinned
  ;; here against shasum -a 256
  (is (= "acd543c9" (#'projects/path-hash "/srv/work/my-app")))
  (is (= "2956a2cf" (#'projects/path-hash "/srv/work/한글 app")) "UTF-8, not the platform's charset")
  (let [d (temp-dir "proj-slug")
        slug (projects/project-slug d)]
    (is (re-matches #"proj-slug-[0-9a-f-]+-[0-9a-f]{8}" slug))
    (is (= slug (projects/project-slug (str d "/."))) "the canonical path, so the same directory is one slug"))
  (testing "the basename reduced to [A-Za-z0-9._-], `root` for /"
    (is (str/starts-with? (projects/project-slug "/srv/My Cool App (v2)") "My-Cool-App-v2-"))
    (is (str/starts-with? (projects/project-slug "/") "root-"))
    (is (str/starts-with? (projects/project-slug "/srv/한글") "root-") "nothing left of the name")
    (is (nil? (projects/project-slug "  ")))))

(deftest a-registration-keeps-created-at-and-what-it-does-not-know
  (let [home (temp-dir "proj-home")
        root (root-in home)
        p (temp-dir "proj-a")
        _ (.mkdirs (io/file p ".git"))
        _ (spit (io/file p ".git" "config") "[core]\n\tbare = false\n[remote \"upstream\"]\n\turl = u\n[remote \"origin\"]\n\turl = git@example.invalid:o/r.git\n")
        a (projects/register-project! root p)
        f (io/file root (:slug a) "project.edn")]
    (is (= p (:path a)))
    (is (= (projects/project-slug p) (:slug a)))
    (is (= "git@example.invalid:o/r.git" (:git-remote a)) "origin's url, not another remote's")
    (is (inst? (:created-at a)))
    (is (= 1 (:schema-version a)))
    (testing "a newer by's key, and created-at, survive the next registration"
      (spit f (pr-str (assoc (edn/read-string (slurp f)) :future-key 7)))
      (let [b (projects/register-project! root p)]
        (is (= (:created-at a) (:created-at b)))
        (is (= 7 (:future-key b)))
        (is (<= (inst-ms (:last-opened-at a)) (inst-ms (:last-opened-at b))))))
    (testing "the index is derived from the records"
      (is (= {(:slug a) p} (:projects (edn/read-string (slurp (io/file root "index.edn")))))))
    (testing "slug -> path is read from the record"
      (is (= p (projects/project-path-for-slug root (:slug a))))
      (is (nil? (projects/project-path-for-slug root "nope-00000000")))
      (is (nil? (projects/project-path-for-slug root "../x"))))))

(defn- run-main
  "`byj args…` in this process: `{:exit :out :err}`, as main-test's."
  [in & args]
  (let [err (java.io.StringWriter.)
        code (atom nil)
        out (with-out-str
              (with-in-str (or in "")
                (binding [*err* err
                          main/*exit* (fn [c] (throw (ex-info "exit" {::exit c})))]
                  (try (apply #'main/main* args)
                       (catch clojure.lang.ExceptionInfo e
                         (if-let [c (::exit (ex-data e))] (reset! code c) (throw e)))))))]
    {:exit @code :out out :err (str err)}))

(deftest a-project-is-deleted-softly-undeleted-or-unlisted
  ;; byj-djq: a client's marks, the folder of the home and its sessions kept
  (let [home (temp-dir "proj-home")
        root (root-in home)
        p (temp-dir "proj-d")
        a (projects/register-project! root p)
        slug (:slug a)
        listed #(set (map :slug (projects/list-projects root)))]
    (spit (io/file root slug "keep.txt") "a session's stand-in")
    (testing "deleted: listed still, marked"
      (is (true? (:deleted (projects/update-record! root slug {:deleted true :deleted-at "t"}))))
      (is (true? (:deleted (first (projects/list-projects root))))))
    (testing "undeleted: the mark taken off"
      (is (not (contains? (projects/update-record! root slug {:deleted nil :deleted-at nil}) :deleted))))
    (testing "unlisted: off the list, its folder and what is in it kept, its slug still known"
      (projects/update-record! root slug {:listed? false})
      (is (not (contains? (listed) slug)))
      (is (.isFile (io/file root slug "keep.txt")))
      (is (= p (projects/project-path-for-slug root slug))))
    (testing "added again: listed, not deleted"
      (projects/update-record! root slug {:deleted true})
      (projects/update-record! root slug {:listed? false :unlisted-at "t"})
      (let [b (projects/register-project! root p)]
        (is (contains? (listed) slug))
        (is (not (contains? b :deleted)))
        (is (not (contains? b :listed?)))
        (is (not (contains? b :unlisted-at)) "nor said taken off the list")))
    (testing "byj project unlist says the person took it off: :unlisted-at, which byj's own record has not (byj-dgw)"
      (let [before (System/getProperty "brainyard.projects-home")]
        (System/setProperty "brainyard.projects-home" home)
        (try
          (is (= 0 (:exit (run-main nil "project" "unlist" slug))))
          (let [r (first (projects/list-projects root {:unlisted? true}))]
            (is (false? (:listed? r)))
            (is (string? (:unlisted-at r))))
          (let [q (temp-dir "proj-own")]
            (projects/ensure-record! root q)
            (is (not (contains? (first (filter #(= q (:path %)) (projects/list-projects root {:unlisted? true}))) :unlisted-at))))
          (finally
            (if before
              (System/setProperty "brainyard.projects-home" before)
              (System/clearProperty "brainyard.projects-home"))))))
    (is (nil? (projects/update-record! root "nope-00000000" {:deleted true})) "a slug not registered")))

(deftest a-record-by-wrote-is-read-as-byjs
  ;; the shape brainyard's register-project! pprints
  (let [home (temp-dir "proj-home")
        root (root-in home)
        p (temp-dir "proj-by")
        slug (projects/project-slug p)]
    (.mkdirs (io/file root slug))
    (spit (io/file root slug "project.edn")
          (str "{:path \"" p "\",\n :slug \"" slug "\",\n :name \"x\",\n :git-remote nil,\n"
               " :created-at #inst \"2026-09-16T16:24:25.164-00:00\",\n"
               " :last-opened-at #inst \"2026-09-16T16:24:41.454-00:00\",\n :schema-version 1}\n"))
    (let [[r] (projects/list-projects root)]
      (is (= p (:path r)))
      (is (= 1789575881454 (inst-ms (:last-opened-at r))))
      (is (false? (:missing? r))))
    (is (= 1789575865164 (inst-ms (:created-at (projects/register-project! root p))))
        "registering it again keeps by's created-at")))

(deftest a-missing-project-is-listed-and-only-pruned-when-asked
  (let [home (temp-dir "proj-home")
        root (root-in home)
        keep-dir (temp-dir "proj-keep")
        gone-dir (temp-dir "proj-gone")
        k (projects/register-project! root keep-dir)
        g (projects/register-project! root gone-dir)]
    (.delete (io/file gone-dir))
    (let [rows (projects/list-projects root)]
      (is (= #{(:slug k) (:slug g)} (set (map :slug rows))) "a missing one is listed, not dropped")
      (is (= {(:slug k) false (:slug g) true} (into {} (map (juxt :slug :missing?)) rows))))
    (is (= [(:slug g)] (mapv :slug (projects/prune-projects! root))))
    (is (= [(:slug k)] (mapv :slug (projects/list-projects root))))
    (is (= {(:slug k) keep-dir} (:projects (edn/read-string (slurp (io/file root "index.edn"))))))
    (testing "remove takes one, its directory there or not; the project is untouched"
      (is (= (:slug k) (:slug (projects/remove-project! root (:slug k)))))
      (is (.isDirectory (io/file keep-dir)))
      (is (empty? (projects/list-projects root)))
      (is (nil? (projects/remove-project! root (:slug k)))))))

(deftest a-slug-off-disk-never-aims-the-delete-elsewhere
  ;; the slug is read back from a record, so it is not trusted
  (let [home (temp-dir "proj-home")
        root (root-in home)
        victim (temp-dir "proj-victim")]
    (spit (io/file victim "keep.txt") "x")
    (.mkdirs (io/file root))
    (doseq [slug [".." "../x" victim "" nil]]
      (is (false? (#'projects/delete-record-dir! root slug)) (pr-str slug)))
    (is (.isFile (io/file victim "keep.txt")))))

(deftest byj-projects-lists-adds-and-forgets
  (let [home (temp-dir "proj-home")
        p (temp-dir "proj-cli")
        gone (temp-dir "proj-cli-gone")
        before (System/getProperty "brainyard.projects-home")]
    (System/setProperty "brainyard.projects-home" home)
    (try
      (is (= "No registered projects.\n" (:out (run-main nil "projects"))))
      (let [{:keys [exit out]} (run-main nil "projects" "add" p)
            slug (projects/project-slug p)]
        (is (= 0 exit))
        (is (= (str slug " " p "\n") out))
        (testing "add takes the working directory when no DIR is given"
          (is (= 0 (:exit (run-main nil "-C" gone "projects" "add" "--json")))))
        (testing "list: the table, the last opened first, and --json"
          (let [lines (str/split-lines (:out (run-main nil "projects" "list")))]
            (is (re-matches #"SLUG\s+NAME\s+KIND\s+OPENED\s+PATH" (first lines)))
            (is (str/includes? (second lines) gone))
            (is (str/ends-with? (nth lines 2) p)))
          (let [rows (json/read-str (:out (run-main nil "projects" "list" "--json")))]
            (is (= #{p gone} (set (map :path rows))))
            (is (re-matches #"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}-00:00" (:created-at (first rows))))))
        (testing "path"
          (is (= (str p "\n") (:out (run-main nil "projects" "path" slug))))
          (is (= 1 (:exit (run-main nil "projects" "path" "nope-00000000")))))
        (testing "add refuses what is not a directory"
          (is (= 1 (:exit (run-main nil "projects" "add" (str p "/no-such"))))))
        (.delete (io/file gone))
        (testing "prune asks, and with nothing to answer removes nothing"
          (let [{:keys [out]} (run-main nil "projects" "prune")]
            (is (str/includes? out gone))
            (is (str/includes? out "Cancelled.")))
          (is (= 2 (count (projects/list-projects (root-in home))))))
        (testing "prune --yes, then remove answered y"
          (is (str/includes? (:out (run-main nil "projects" "prune" "--yes")) "Pruned 1 entry."))
          (is (str/includes? (:out (run-main "y\n" "projects" "remove" slug)) (str "Removed: " slug)))
          (is (.isDirectory (io/file p)) "the project itself is never touched")
          (is (= 1 (:exit (run-main nil "projects" "remove" slug))))))
      (is (= 2 (:exit (run-main nil "projects" "bogus"))))
      (finally
        (if before
          (System/setProperty "brainyard.projects-home" before)
          (System/clearProperty "brainyard.projects-home"))))))

;; byj-vpaj: a chat's home is told apart by its kind, not by being off the list
(deftest a-project-says-its-kind-and-keeps-it
  (let [home (temp-dir "proj-home")
        root (root-in home)
        work (temp-dir "proj-work")
        chat (temp-dir "proj-chat")
        before (System/getProperty "brainyard.projects-home")]
    (System/setProperty "brainyard.projects-home" home)
    (try
      (testing "add --kind chats says so in the record; a project of work is default"
        (is (= 0 (:exit (run-main nil "project" "add" work))))
        (let [{:keys [exit out]} (run-main nil "project" "add" chat "--kind" "chats" "--json")]
          (is (= 0 exit))
          (is (= "chats" (:kind (json/read-str out)))))
        (is (= :chats (:kind (edn/read-string (slurp (io/file root (projects/project-slug chat) "project.edn"))))))
        (is (= :default (:kind (edn/read-string (slurp (io/file root (projects/project-slug work) "project.edn")))))))
      (testing "a registration that names no kind keeps the one it had: a session's, a teammate's run, a move"
        (is (= :chats (:kind (projects/register-project! root chat))))
        (is (= 0 (:exit (run-main nil "project" "add" chat))))
        (is (= :chats (:kind (edn/read-string (slurp (io/file root (projects/project-slug chat) "project.edn")))))))
      (testing "a record that says none, as by's, is default"
        (let [f (io/file root (projects/project-slug work) "project.edn")]
          (spit f (pr-str (dissoc (edn/read-string (slurp f)) :kind)))
          (is (= :default (:kind (first (filter #(= work (:path %)) (projects/list-projects root))))))))
      (testing "both listed, each with its kind; --kind lists one"
        (let [lines (str/split-lines (:out (run-main nil "project" "list")))]
          (is (some #(and (str/includes? % chat) (re-find #"\schats\s" %)) lines))
          (is (some #(and (str/includes? % work) (re-find #"\sdefault\s" %)) lines)))
        (is (= [chat] (map :path (json/read-str (:out (run-main nil "project" "list" "--kind" "chats" "--json"))))))
        (is (= [work] (map :path (json/read-str (:out (run-main nil "project" "list" "--kind" "default" "--json"))))))
        (is (= 2 (:exit (run-main nil "project" "list" "--kind" "bogus"))))
        (is (= 2 (:exit (run-main nil "project" "add" chat "--kind" "bogus")))))
      (testing "unlist still takes one off the list, and add lists it again, its kind kept"
        (is (= 0 (:exit (run-main nil "project" "unlist" (projects/project-slug chat)))))
        (is (= [] (json/read-str (:out (run-main nil "project" "list" "--kind" "chats" "--json")))))
        (is (= 0 (:exit (run-main nil "project" "add" chat))))
        (is (= [chat] (map :path (json/read-str (:out (run-main nil "project" "list" "--kind" "chats" "--json")))))))
      (testing "the index stays slug -> path"
        (is (= {(projects/project-slug work) work (projects/project-slug chat) chat}
               (:projects (edn/read-string (slurp (io/file root "index.edn")))))))
      (finally
        (if before
          (System/setProperty "brainyard.projects-home" before)
          (System/clearProperty "brainyard.projects-home"))))))

;; byj-1wfm: --all's rows told apart in the table, as --json tells them
(deftest the-table-marks-what-sets-a-row-apart
  (let [at #inst "2026-12-07T00:00:00Z"
        row (fn [slug & {:as m}] (merge {:slug slug :name slug :path (str "/p/" slug) :last-opened-at at} m))
        lines (vec (projects/table [(row "plain")
                                    (row "gone" :missing? true)
                                    (row "del" :deleted true)
                                    (row "off" :listed? false :unlisted-at "2026-12-07T01:00:00Z")
                                    (row "run" :listed? false)
                                    (row "wt" :worktree-of "plain")
                                    (row "both" :missing? true :deleted true :kind :chats)]
                                   0))]
    (is (re-matches #"SLUG\s+NAME\s+KIND\s+OPENED\s+PATH" (first lines)))
    (is (str/ends-with? (nth lines 1) "/p/plain") "nothing to say, nothing said")
    (is (str/ends-with? (nth lines 2) "/p/gone  (missing)"))
    (is (str/ends-with? (nth lines 3) "/p/del  (deleted)"))
    (is (str/ends-with? (nth lines 4) "/p/off  (unlisted)"))
    (is (str/ends-with? (nth lines 5) "/p/run  (unregistered)"))
    (is (str/ends-with? (nth lines 6) "/p/wt  (worktree of plain)"))
    (is (str/ends-with? (nth lines 7) "/p/both  (missing, deleted)"))
    (is (re-find #"\schats\s" (nth lines 7)))))

(deftest a-folder-of-another-project-is-not-added-as-one-of-its-own
  ;; byj-661: brainyard-apps/apps/rag added was the same repository as two
  ;; projects; a session started in it works in brainyard-apps
  (let [home (temp-dir "proj-home")
        repo (temp-dir "proj-repo")
        sub (str repo "/apps/rag")
        nested (str repo "/vendor/lib")
        plain (temp-dir "proj-plain")
        inner (str plain "/docs")
        before (System/getProperty "brainyard.projects-home")]
    (doseq [d [(str repo "/.git") sub (str nested "/.git") inner]] (.mkdirs (io/file d)))
    (System/setProperty "brainyard.projects-home" home)
    (try
      (testing "inside a repository not registered: refused, naming its root"
        (let [{:keys [exit err]} (run-main nil "project" "add" sub)]
          (is (= 1 exit))
          (is (str/includes? err (str "is a folder of " repo ", a project not registered")))
          (is (empty? (projects/list-projects (root-in home) {:unlisted? true})) "nothing registered")))
      (is (= 0 (:exit (run-main nil "project" "add" repo))))
      (testing "inside a registered one: refused, --json saying which"
        (let [{:keys [exit out]} (run-main nil "project" "add" sub "--json")
              r (json/read-str out)]
          (is (= 1 exit))
          (is (= {:path repo :slug (projects/project-slug repo) :registered? true :listed? true} (:inside r)))
          (is (str/includes? (:error r) "Add "))))
      (testing "a repository nested in it is its own"
        (is (= 0 (:exit (run-main nil "project" "add" nested)))))
      (testing "outside git, under a registered project's folder: refused"
        (is (= 0 (:exit (run-main nil "project" "add" plain))))
        (is (= 1 (:exit (run-main nil "project" "add" inner)))))
      (testing "a folder holding registered projects is added, and says them"
        (let [holder (temp-dir "proj-holder")
              child (str holder "/x")]
          (.mkdirs (io/file child ".git"))
          (is (= 0 (:exit (run-main nil "project" "add" child))))
          (let [{:keys [exit out]} (run-main nil "project" "add" holder "--json")]
            (is (= 0 exit))
            (is (= [(projects/project-slug child)] (map :slug (:contains (json/read-str out))))))))
      (finally
        (if before
          (System/setProperty "brainyard.projects-home" before)
          (System/clearProperty "brainyard.projects-home"))))))

(deftest a-question-registers-its-project-and-a-clones-does-not
  (let [home (temp-dir "proj-home")
        p (temp-dir "proj-ask")
        before (System/getProperty "brainyard.projects-home")]
    (System/setProperty "brainyard.projects-home" home)
    (try
      (run-main nil "ask" "-p" "mock" "-C" p "--no-persist" "hi")
      (is (= [p] (mapv :path (projects/list-projects (root-in home)))))
      (let [q (temp-dir "proj-clone")]
        (.mkdirs (io/file q ".brainyard"))
        (spit (io/file q ".brainyard" "config.edn") "{:agent {:config {:register-project? false}}}")
        (run-main nil "ask" "-p" "mock" "-C" q "--no-persist" "hi")
        (is (= [p] (mapv :path (projects/list-projects (root-in home)))) ":register-project? false"))
      (finally
        (if before
          (System/setProperty "brainyard.projects-home" before)
          (System/clearProperty "brainyard.projects-home"))))))

(defn- session-in!
  "A session kept in `slug`'s folder of `root`, last saved `at` (epoch ms),
  its snapshot and meta.edn naming project `p`."
  [root slug id at p]
  (let [d (io/file root slug "sessions" id)]
    (.mkdirs d)
    (spit (io/file d "session.edn") (pr-str {:id id :updated-at at :project-dir p :working-dir (str p "/src")}))
    (spit (io/file d "meta.edn") (pr-str {:session-id id :project-dir p}))
    d))

(deftest the-registry-keeps-a-projects-runtime
  ;; byj-84c.3: the project's folder in the registry keeps what its runs
  ;; left (RFC-016's second revision): prune keeps it while a session in it is
  ;; young, remove says what it holds, move adopts it, a worktree says whose
  (let [home (temp-dir "proj-home")
        root (root-in home)
        old-ms (- (System/currentTimeMillis) (* 20 24 60 60 1000))
        before (System/getProperty "brainyard.projects-home")]
    (System/setProperty "brainyard.projects-home" home)
    (try
      (testing "prune keeps a missing project whose sessions are young, and removes one whose are past the TTL, whole"
        (let [young (temp-dir "proj-young") stale (temp-dir "proj-stale")
              ys (:slug (projects/register-project! root young))
              ss (:slug (projects/register-project! root stale))]
          (session-in! root ys "1700000000001-aaaaaaaa" (System/currentTimeMillis) young)
          (session-in! root ss "1700000000002-bbbbbbbb" old-ms stale)
          (.delete (io/file young)) (.delete (io/file stale))
          (let [{:keys [out]} (run-main nil "projects" "prune")]
            (is (str/includes? out "and the 1 session(s) kept for them") "it says what goes with them"))
          (let [{:keys [out]} (run-main nil "projects" "prune" "--yes")]
            (is (str/includes? out "Pruned 1 entry."))
            (is (str/includes? out (str "Kept 1, whose sessions are younger than 14 days or open: " ys))))
          (is (not (.exists (io/file root ss))) "the stale one's folder, sessions and all")
          (is (.isDirectory (io/file root ys "sessions" "1700000000001-aaaaaaaa")))
          (is (= [ys] (mapv :slug (filter :missing? (projects/list-projects root)))) "listed missing still")))
      (testing "remove says how many sessions go with the project"
        (let [p (temp-dir "proj-rm")
              s (:slug (projects/register-project! root p))]
          (session-in! root s "1700000000003-cccccccc" old-ms p)
          (is (str/includes? (:out (run-main nil "projects" "remove" s)) "and the 1 session(s) kept for it?"))
          (is (.isDirectory (io/file root s)) "unanswered, nothing goes")))
      (testing "move: a moved project's folder adopted at its new path, its sessions told"
        (let [from (temp-dir "proj-from")
              s (:slug (projects/register-project! root from))
              _ (session-in! root s "1700000000004-dddddddd" old-ms from)
              to (temp-dir "proj-to")]
          (.delete (io/file from))
          ;; a run at the new path since the move registered it: its folder
          ;; holds its record alone, which the old one replaces
          (projects/register-project! root to)
          (let [{:keys [exit out]} (run-main nil "projects" "move" s to)
                ns (projects/project-slug to)]
            (is (= 0 exit) out)
            (is (str/includes? out "1 session(s) told their new place"))
            (is (not (.exists (io/file root s))))
            (is (= to (:path (edn/read-string (slurp (io/file root ns "project.edn"))))))
            (let [snap (edn/read-string (slurp (io/file root ns "sessions" "1700000000004-dddddddd" "session.edn")))
                  meta (edn/read-string (slurp (io/file root ns "sessions" "1700000000004-dddddddd" "meta.edn")))]
              (is (= to (:project-dir snap)))
              (is (= (str to "/src") (:working-dir snap)))
              (is (= to (:project-dir meta))))
            (testing "refused when the new path's folder holds what its own runs left"
              (let [other (temp-dir "proj-other")
                    os (:slug (projects/register-project! root other))]
                (session-in! root os "1700000000005-eeeeeeee" old-ms other)
                (let [{:keys [exit err]} (run-main nil "projects" "move" ns other)]
                  (is (= 1 exit))
                  (is (str/includes? err "has a folder of its own already")))
                (is (.isDirectory (io/file root ns "sessions" "1700000000004-dddddddd")) "nothing moved"))))))
      (testing "a worktree says whose it is, and the list shows worktrees and unlisted folders with --all only"
        (let [main-dir (temp-dir "proj-main")
              wt (temp-dir "proj-wt")
              gd (io/file main-dir ".git" "worktrees" "wt")]
          (.mkdirs gd)
          (spit (io/file gd "commondir") "../..")
          (spit (io/file wt ".git") (str "gitdir: " (.getPath gd)))
          (is (= main-dir (projects/main-checkout wt)))
          (is (nil? (projects/main-checkout main-dir)) "a main checkout is no one's worktree")
          (projects/register-project! root main-dir)
          (is (= (projects/project-slug main-dir) (:worktree-of (projects/register-project! root wt))))
          (projects/ensure-record! root (temp-dir "proj-unlisted"))
          (let [paths #(set (map :path (json/read-str (:out (apply run-main nil "projects" "list" "--json" %)))))]
            (is (contains? (paths []) main-dir))
            (is (not (contains? (paths []) wt)))
            (is (contains? (paths ["--all"]) wt))
            (is (= 1 (- (count (paths ["--all"])) (count (paths [])) 1)) "and the unlisted one"))))
      (finally
        (if before
          (System/setProperty "brainyard.projects-home" before)
          (System/clearProperty "brainyard.projects-home"))))))

(deftest only-the-registry-says-where-a-run-leaves-what
  ;; byj-84c.4: every path to what a project's runs leave is built by
  ;; projects/runtime-path (or persist/state-dir for sessions), so the place
  ;; is one function's; a namespace that builds `.brainyard/logs` itself
  ;; would write where nothing reads any more
  (let [kinds "logs|claude-agents|codex-agents|workflow-runs|deps-snapshots|config-snapshots|init|captures|exports|drive|store\\.edn|todos|rails\\.edn|schedule|deps-local\\.edn|teams|improve"
        re (re-pattern (str "\"\\.brainyard\"\\s+\"(" kinds ")\"|\"loops\"\\s+\"(proposals|evals)\""))
        offenders (for [f (file-seq (io/file "src/brainyard"))
                        :when (and (.isFile f) (str/ends-with? (.getName f) ".clj")
                                   (not= "projects.clj" (.getName f)))
                        [i line] (map-indexed vector (str/split-lines (slurp f)))
                        :when (re-find re line)]
                    (str (.getName f) ":" (inc i) " " (str/trim line)))]
    (is (empty? offenders) (str/join "\n" offenders))))

;; byj-60wn.1: a gate asks where a kind may be on every call, so the answer
;; names both places and touches neither: nothing moved, nothing created
(deftest runtime-locations-names-both-places-and-touches-neither
  (let [p (temp-dir "proj-locations")
        legacy (io/file p ".brainyard" "loops" "proposals" "p-1.edn")
        _ (io/make-parents legacy)
        _ (spit legacy "{}")
        rec (projects/project-user-dir (projects/projects-root) p)
        ls (with-redefs [projects/auto-migrate? (constantly true)]
             (projects/runtime-locations p "loops/proposals"))]
    (is (= [(str (io/file rec "loops/proposals")) (str (io/file p ".brainyard" "loops/proposals"))] ls)
        "the home's folder first, then the project's own")
    (is (.isFile legacy) "what an older byj left is not moved, as runtime-path would")
    (is (not (.exists (io/file rec))) "and the home's folder is not made")
    (is (= [(str (io/file p ".brainyard" "programs"))]
           (with-redefs [projects/projects-root (constantly nil)] (projects/runtime-locations p "programs")))
        "with no home, the project's own alone")))

(deftest what-a-run-left-in-the-project-is-moved-the-first-time-it-is-touched
  ;; byj-84c.4: a project's .brainyard/ keeps what its repository shares;
  ;; what an older byj's runs left there is moved to the project's folder in
  ;; the home the first time it is asked for — on its own only into the
  ;; person's home, which a test stands in for here
  (let [p (temp-dir "proj-legacy")
        b (io/file p ".brainyard")
        put! (fn [rel text] (let [f (io/file b rel)] (io/make-parents f) (spit f text) f))]
    (put! "logs/events.log" "old events\n")
    (put! "store.edn" "{\"k\" 1}")
    (put! "init/snapshots/1/AGENTS.md" "before")
    (put! "loops/react.edn" "{}")
    (put! "loops/proposals/p-1.edn" "{}")
    (put! "config-snapshots/20261201-142656-x.edn" "{}")
    (put! "config.edn" "{}")
    (testing "a test run's home is never moved into on its own"
      (is (false? (projects/auto-migrate?)))
      (projects/runtime-path p "logs")
      (is (.isFile (io/file b "logs" "events.log"))))
    (with-redefs [projects/auto-migrate? (constantly true)]
      (doseq [k ["logs" "store.edn" "init/snapshots" "loops/proposals" "config-snapshots"]] (projects/runtime-path p k))
      (testing "each kind moved, whole"
        (is (= "old events\n" (slurp (projects/runtime-path p "logs" "events.log"))))
        (is (= "{\"k\" 1}" (slurp (projects/runtime-path p "store.edn"))))
        (is (.isFile (projects/runtime-path p "init/snapshots" "1" "AGENTS.md")))
        (is (.isFile (projects/runtime-path p "loops/proposals" "p-1.edn")))
        (is (.isFile (projects/runtime-path p "config-snapshots" "20261201-142656-x.edn"))))
      (testing "and nothing it shares: the config and the loops stay, the folders emptied go"
        (is (.isFile (io/file b "config.edn")))
        (is (.isFile (io/file b "loops" "react.edn")))
        (doseq [gone ["logs" "store.edn" "init" "loops/proposals" "config-snapshots"]]
          (is (not (.exists (io/file b gone))) gone)))
      (testing "the folder holds the project's record"
        (is (= p (:path (first (filter #(= p (:path %)) (projects/list-projects (projects/projects-root) {:unlisted? true})))))))
      (testing "an older byj that wrote there again: what the home lacks is moved, what it has is left"
        (put! "logs/events.log.1" "older\n")
        (put! "logs/events.log" "clash\n")
        (projects/runtime-path p "logs")
        (is (= "older\n" (slurp (projects/runtime-path p "logs" "events.log.1"))))
        (is (= "old events\n" (slurp (projects/runtime-path p "logs" "events.log"))))
        (is (= "clash\n" (slurp (io/file b "logs" "events.log"))) "left where it was"))
      (testing "a git worktree is never moved, where git and a delegated session keep its path (byj-84c.5)"
        (put! "workflow-runs/1.edn" "{:n 1}")
        (put! "workflow-runs/1/worktree/.git" "gitdir: /x/.git/worktrees/w")
        (put! "worktrees/bd-x/.git" "gitdir: /x/.git/worktrees/bd-x")
        (projects/runtime-path p "workflow-runs")
        (projects/runtime-path p "worktrees")
        (is (.isFile (projects/runtime-path p "workflow-runs" "1.edn")) "the run moved")
        (is (.isFile (io/file b "workflow-runs" "1" "worktree" ".git")) "its worktree left")
        (is (.isFile (io/file b "worktrees" "bd-x" ".git")))
        (is (not (.exists (projects/runtime-path p "worktrees" "bd-x"))))))))

(deftest what-byj-made-beside-what-a-person-decided-moves-and-the-decision-stays
  ;; byj-3p0: a loop task set is built from the project's sessions, but the
  ;; cases beside it a person wrote; a program's datasets, evals and
  ;; proposals are made from its sessions, but its params a person accepted;
  ;; tool and skill proposals are drafted from them
  (let [p (temp-dir "proj-partial")
        b (io/file p ".brainyard")
        put! (fn [rel] (let [f (io/file b rel)] (io/make-parents f) (spit f rel) f))]
    (doseq [rel ["loops/tasks/live.edn" "loops/tasks/live.cases.edn"
                 "programs/react/think-act.edn" "programs/react/think-act/proposals/1/REVIEW.md"
                 "programs/react/think-act/datasets/d.edn" "programs/sum.edn" "programs/sum/evals/2.edn"
                 "tools/count.edn" "tools/proposals/grep-count/tool.edn"
                 "skills/mine/SKILL.md" "skills/proposals/draft/SKILL.md"]]
      (put! rel))
    (with-redefs [projects/auto-migrate? (constantly true)]
      (doseq [k ["loops/tasks" "programs" "tools/proposals" "skills/proposals"]] (projects/runtime-path p k)))
    (testing "what byj made is in the project's folder of the home"
      (doseq [rel ["loops/tasks/live.edn" "programs/react/think-act/proposals/1/REVIEW.md"
                   "programs/react/think-act/datasets/d.edn" "programs/sum/evals/2.edn"
                   "tools/proposals/grep-count/tool.edn" "skills/proposals/draft/SKILL.md"]]
        (is (.isFile (io/file (projects/runtime-path p ".") rel)) rel)
        (is (not (.exists (io/file b rel))) rel)))
    (testing "and what a person decided is where it was"
      (doseq [rel ["loops/tasks/live.cases.edn" "programs/react/think-act.edn" "programs/sum.edn"
                   "tools/count.edn" "skills/mine/SKILL.md"]]
        (is (.isFile (io/file b rel)) rel))
      (is (not (.exists (io/file b "programs/sum"))) "a folder emptied goes"))))

(deftest byj-project-path-says-where-a-projects-runs-leave-what
  ;; byj-84c.4 (S3): a program, an editor or a script asks byj, never
  ;; builds the path or works out the slug
  (let [p (temp-dir "proj-path")]
    (let [{:keys [exit out]} (run-main nil "-C" p "project" "path" "logs")]
      (is (= 0 exit))
      (is (= (str (.getCanonicalPath (projects/runtime-path p "logs")) "\n") out)))
    (let [j (json/read-str (:out (run-main nil "-C" p "project" "path" "--json")))]
      (is (= p (:project-dir j)))
      (is (= (str (projects/projects-root) "/" (projects/project-slug p)) (:dir j)))
      (is (= (str (:dir j) "/sessions") (get-in j [:kinds :sessions])))
      (is (= (str (:dir j) "/workflow-runs") (get-in j [:kinds :workflow-runs]))))
    (let [j (json/read-str (:out (run-main nil "-C" p "project" "path" "todos" "--json")))]
      (is (= {:project-dir p :kind "todos" :exists false} (dissoc j :path))))
    (is (= 1 (:exit (run-main nil "-C" p "project" "path" "config.edn"))) "what the project shares is not byj's to place")))
