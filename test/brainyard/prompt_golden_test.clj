;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.prompt-golden-test
  "What byj sends a model, held byte for byte (byj-2e8.1).

  Each case drives one turn on the mock provider, in a project of its own
  outside this repository, and keeps the request a model would be sent at the
  moment the case is about — a ReAct turn's first call, the call after a
  FORMAT ERROR or a NO ACTION, the call after a refused tool, a subagent's and
  a skill-agent's first call, and the `claude -p` argv and stdin of a call with
  a schema — as `test/fixtures/prompts/<case>.txt`.

  It is what lets text move out of `src/` into resources (byj-2e8) and be
  shown to have changed no byte the model reads. A change that means to change
  the words writes the files again in the same commit —
  `BYJ_PROMPT_RECORD=1 jolt -M:test brainyard.prompt-golden-test` — and its
  diff is the change to what the model reads.

  What differs between two machines or two runs — the project's directory,
  the home, the user, the host, the shell, the clock — is written `<dir>`,
  `<home>`, `<user>`, `<os>`, `<arch>`, `<shell>` and `<now>`; anything else
  that varies is a finding, not something to write over."
  (:refer-clojure :exclude [record?])
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [brainyard.agent :as agent]
            [brainyard.json :as json]
            [jolt.process :as p]))

(def root "test/fixtures/prompts")

(def record? (= "1" (System/getenv "BYJ_PROMPT_RECORD")))

(defn- fresh-project
  "An empty project of its own for `case`, outside this repository, so no file
  of this repository's (its AGENTS.md, its .brainyard/) reaches the prompt. It
  has an AGENTS.md of its own, so the project's instructions are held too."
  [case]
  (let [d (io/file (System/getProperty "java.io.tmpdir") "byj-prompt-golden" case)]
    (doseq [f (reverse (file-seq d))] (.delete ^java.io.File f))
    (.mkdirs d)
    (spit (io/file d "AGENTS.md") "Answer in one sentence.\n")
    (spit (io/file d "notes.txt") "the build is green\n")
    (.getCanonicalPath d)))

(defn- normal
  "`text` with what differs between machines and runs written as a name."
  [text dir]
  (let [home (System/getenv "HOME")
        shell (System/getenv "SHELL")]
    (cond-> text
      true (str/replace dir "<dir>")
      (not (str/blank? home)) (str/replace home "<home>")
      true (str/replace (str "- User: " (System/getProperty "user.name")) "- User: <user>")
      true (str/replace (str "- OS: " (System/getProperty "os.name") " (" (System/getProperty "os.arch") ")")
                        "- OS: <os> (<arch>)")
      (not (str/blank? shell)) (str/replace (str "- Shell: " shell) "- Shell: <shell>")
      true (str/replace #"(?m)^- Now: .*$" "- Now: <now>"))))

(defn- messages-text
  "A request's messages, each under its role."
  [messages]
  (str/join "\n" (for [m messages]
                   (str "=== " (:role m) " ===\n" (:content m)))))

(defn- held
  "`text` is `<root>/<case>.txt`'s, or, recording, becomes it."
  [case text]
  (let [f (io/file root (str case ".txt"))]
    (if record?
      (do (io/make-parents f) (spit f text) (is true))
      (is (= (when (.isFile f) (slurp f)) text)
          (str root "/" case ".txt is not what byj sends now. If the change means to change what"
               " the model reads: BYJ_PROMPT_RECORD=1 jolt -M:test brainyard.prompt-golden-test,"
               " and review the diff")))))

(defn- reply [m] (json/write-str (merge {:reasoning "r" :tool-calls [] :answer ""} m)))

(def ^:private done (reply {:answer "done" :goal-achieved true}))

(defn- turn
  "Run one turn in a fresh project for `case`, the mock answering with
  `replies` in order (a reply is a string, or (fn [messages]) of one). Returns
  `{:dir :requests :result}`: every request's messages, in the order sent."
  [case replies & [{:keys [config question setup on-event]}]]
  (let [dir (fresh-project case)
        _ (when setup (setup dir))
        requests (atom [])
        left (atom (vec replies))
        r (agent/ask (or question "What does notes.txt say?")
                     {:lm {:provider :mock :format :mock
                           :responses (fn [messages]
                                        (swap! requests conj messages)
                                        (let [[x] (swap-vals! left #(vec (rest %)))
                                              x (or (first x) done)]
                                          (if (fn? x) (x messages) x)))}
                      :on-event on-event
                      :config (merge {:working-dir dir :project-dir dir
                                      :session-id "golden"
                                      :max-iterations 5
                                      ;; the person's own instruction files are theirs
                                      :user-instruction-paths []}
                                     config)})]
    {:dir dir :requests @requests :result r}))

(defn- hold-request [case {:keys [dir requests]} i]
  (is (< i (count requests)) (str case ": no request " i " was sent"))
  (when (< i (count requests))
    (held case (normal (messages-text (nth requests i)) dir))))

(deftest a-react-turn
  (hold-request "react-turn" (turn "react-turn" [done]) 0))

(deftest the-call-after-a-format-error
  (let [t (turn "repair-format-error" ["not json at all" done])]
    (is (str/includes? (:content (last (second (:requests t)))) "FORMAT ERROR"))
    (hold-request "repair-format-error" t 1)))

(deftest the-call-after-no-action
  (let [t (turn "repair-no-action" [(reply {}) done])]
    (is (str/includes? (:content (last (second (:requests t)))) "NO ACTION"))
    (hold-request "repair-no-action" t 1)))

(deftest the-call-after-a-refused-tool
  (let [t (turn "permission-refused"
                [(reply {:tool-calls [{:name "write-file" :args {:path "out.txt" :content "x"}}]}) done]
                {:config {:permission-mode :deny-by-default :tool-approval-patterns ["write-file"]}})]
    (is (str/includes? (:content (last (second (:requests t)))) "refused"))
    (hold-request "permission-refused" t 1)))

;; The project's own words (byj-8wu): an overlay in .brainyard/words/ of a
;; whole prompt (the answer format, think-act's thought), of keys of an EDN
;; one (a family's line, a refusal's hint, the NO ACTION notice) and of a
;; tool's description reaches the model where each is read — the prompt's
;; zones, the predictor's spec, a gate inside a tool call, a leaf, a tool's
;; result; a key and a file no bundled words have change nothing and are said.
(defn- overlay! [dir]
  (let [w (io/file dir ".brainyard" "words")
        put (fn [path text] (let [f (io/file w path)] (io/make-parents f) (spit f text)))]
    (put "prompts/answer-format.md" "- Overlaid: answer in one word.\n")
    (put "prompts/think-act-thought.md" "Overlaid: what you do next, in five words.\n")
    (put "prompts/tool-families.edn" "{\"config\" \"overlaid: this project's settings\"}")
    (put "prompts/permission.edn" "{:approval \"Overlaid: ask the person to allow it.\"}")
    (put "prompts/loop-notices.edn" "{:no-action \"OVERLAID NO ACTION: call a tool or answer.\" :bogus \"x\"}")
    (put "tools/descriptions/configbox.edn" "{\"config$read\" \"Overlaid: read the settings.\"}")
    (put "tools/read-file.edn" "{:description \"Overlaid: read a file.\" :desc {:limit \"Overlaid: how many lines.\"} :effects #{}}")
    (put "predictors/react/think-act.edn" "{:desc {:tool-calls \"Overlaid: the calls to run now.\"}}")
    (put "prompts/no-such-prompt.md" "x")))

(deftest a-turn-in-a-project-with-its-own-words
  (let [events (atom [])
        t (turn "overlaid-words"
                [(reply {:tool-calls [{:name "get-tool-info" :args {:tool-id "config$read"}}
                                      {:name "write-file" :args {:path "out.txt" :content "x"}}]})
                 (reply {})
                 done]
                {:setup overlay!
                 :on-event (fn [e d] (swap! events conj {:event e :data d}))
                 :config {:permission-mode :deny-by-default :tool-approval-patterns ["write-file"]}})
        [first-call _ third-call] (map messages-text (:requests t))]
    (testing "the system prompt's zones and the predictor's spec"
      (is (str/includes? first-call "- Overlaid: answer in one word."))
      (is (not (str/includes? first-call "Never return raw EDN or JSON dumps")) "a .md overlay is the whole file")
      (is (str/includes? first-call "Overlaid: what you do next, in five words."))
      (is (str/includes? first-call "overlaid: this project's settings"))
      (is (str/includes? first-call "the subagents you dispatched") "an EDN overlay changes its keys alone")
      (is (str/includes? first-call "- `read-file` — Overlaid: read a file.") "a primitive tool's line (byj-8wu.1)")
      (is (str/includes? first-call "`tool-calls` (list): Overlaid: the calls to run now.") "a built-in predictor's field"))
    (testing "a tool's description and a gate's hint, read inside the call; a leaf's notice"
      (is (str/includes? third-call "Overlaid: read the settings."))
      (is (str/includes? third-call "Overlaid: ask the person to allow it."))
      (is (str/includes? third-call "OVERLAID NO ACTION: call a tool or answer.")))
    (testing "the turn's record names what it was given, and what changed nothing"
      (let [by (fn [k] (filter #(= k (:event %)) @events))
            overlaid (:overlays (:data (first (by :agent.words/overlaid))))]
        (is (= #{"prompts/answer-format.md" "prompts/think-act-thought.md" "prompts/tool-families.edn"
                 "prompts/permission.edn" "prompts/loop-notices.edn" "tools/descriptions/configbox.edn"
                 "tools/read-file.edn" "predictors/react/think-act.edn"}
               (set (map :path overlaid))))
        (is (= [:effects] (:unknown-keys (first (filter #(= "tools/read-file.edn" (:path %)) overlaid))))
            "what a tool does is not words, and is not read")
        (is (= #{"prompts/no-such-prompt.md" "prompts/loop-notices.edn" "tools/read-file.edn"}
               (set (map (comp :path :data) (by :agent.words/not-read)))))))
    (hold-request "overlaid-words" t 2)))

(deftest a-subagents-first-call
  ;; the parent's first call, the child's (explore's persona in place of the
  ;; ReAct instruction), the parent's second
  (let [t (turn "subagent-explore"
                [(reply {:tool-calls [{:name "agent$explore" :args {:question "What does notes.txt say?"}}]})
                 done done])]
    (hold-request "subagent-explore" t 1)))

(deftest a-skill-agents-first-call
  ;; a skill that runs itself in an agent: skills.clj's instruction around
  ;; its SKILL.md is the child's
  (let [t (turn "skill-agent"
                [(reply {:tool-calls [{:name "skill$summarize-notes" :args {:question "Summarize notes.txt"}}]})
                 done done]
                {:setup (fn [dir]
                          (let [f (io/file dir ".brainyard" "skills" "summarize-notes" "SKILL.md")]
                            (io/make-parents f)
                            (spit f (str "---\nname: summarize-notes\n"
                                         "description: Summarize a notes file in one line.\n"
                                         "dispatch: agent\n---\n\n"
                                         "# Summarize notes\n\nRead the file and say what it says in one line.\n"))))})]
    (hold-request "skill-agent" t 1)))

(defn- cli-script
  "A stand-in `claude -p` that answers once, done."
  [dir]
  (let [script (io/file dir "fake-claude")]
    (spit script (str "#!/bin/bash\ncat > /dev/null\n"
                      "printf '{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":false,\"result\":\"{\\\\\"reasoning\\\\\":\\\\\"r\\\\\",\\\\\"tool-calls\\\\\":[],\\\\\"answer\\\\\":\\\\\"done\\\\\",\\\\\"goal-achieved\\\\\":true}\"}\\n'\n"))
    (p/sh "chmod" "+x" (.getPath script))
    (.getCanonicalPath script)))

(deftest a-claude-cli-call-with-a-schema
  ;; the structured-output directive is appended to the system prompt the
  ;; CLI is given; argv and stdin are what makes a call replayable (P-6)
  (let [dir (fresh-project "claude-cli")
        bin (doto (io/file (System/getProperty "java.io.tmpdir") "byj-prompt-golden" "claude-cli-bin") .mkdirs)
        script (cli-script bin)
        calls (atom [])
        _ (agent/ask "What does notes.txt say?"
                     {:lm {:provider :claude-code :format :claude-code :model "sonnet"
                           :cli-command script :timeout-ms 30000}
                      :config {:working-dir dir :project-dir dir :session-id "golden"
                               :max-iterations 2 :user-instruction-paths []}
                      :on-event (fn [e d] (when (= :llm.cli/call e) (swap! calls conj d)))})
        {:keys [args stdin]} (first @calls)]
    (is (some? args) "the CLI was called")
    (is (str/includes? (str/join " " args) "STRUCTURED OUTPUT"))
    (held "claude-cli"
          (normal (str (str/join "\n" (cons "=== argv 0 ===\nclaude"
                                            (map-indexed (fn [i a] (str "=== argv " (inc i) " ===\n" a)) (rest args))))
                       "\n=== stdin ===\n"
                       ;; one stream-json message, its blocks as the model reads
                       ;; them, each under its number (RFC-015)
                       (str/join "\n" (map-indexed (fn [i b] (str "--- block " (inc i) " ---\n" (:text b)))
                                                   (get-in (json/read-str stdin) [:message :content]))))
                  dir))))
