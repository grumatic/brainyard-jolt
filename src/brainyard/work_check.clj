;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.work-check
  "A check run on work somebody else says is done: one shell command in the
  work's own tree, what it exited with and the last lines it printed. A
  workflow stage's `:check` (RFC-076, byj-ijm7) and a delegation's
  (`claude$check`, `codex$check`: RFC-039, RFC-049, byj-3ob8) are both run
  here, held to the same gates.

  Mechanism only: what a failed check means — another go, the person — is the
  caller's, a tree's or a run's. brainyard has no counterpart."
  (:require [clojure.string :as str]
            [brainyard.effect :as fx]
            [brainyard.permission :as permission]
            [brainyard.tool-words :as tool-words]))

(defn timeout-ms
  "How long a check runs before it is stopped and taken as failed: config's
  `:workflow-check-timeout-ms` (byj-ijm7)."
  [config]
  (let [v (:workflow-check-timeout-ms config)]
    (or (if (string? v) (parse-long (str/trim v)) v) 1800000)))

(def ^:private tail-lines
  "How many of the last lines a check printed are kept, and handed on."
  60)

(def ^:private tail-chars
  "The most characters of those lines kept, the last ones."
  4000)

(defn- tail-of [out]
  (let [t (str/join "\n" (take-last tail-lines (str/split-lines (str/trimr (str out)))))]
    (if (> (count t) tail-chars) (str "…" (subs t (- (count t) tail-chars))) t)))

(defn ask-person
  "Ask the person through the turn's permission channel (RFC-012), as
  profile$edit does: nil when they allow it, else why not.
  In `:bypass` nobody is asked: nil (byj-br8z)."
  [ctx request]
  (when-not (permission/bypass? ctx)
    (if-let [pf (:permission-fn ctx)]
      (let [r (try (pf (permission/with-agent-mode ctx request)) (catch Throwable e {:denied true :reason (ex-message e)}))]
        (when-not (:allowed r) (or (not-empty (str (:reason r))) "declined")))
      "there is no person to ask in this run")))

(defn refusal
  "Why the check `cmd` may not run now, nil when it may, or `::asked` when the
  person just said yes. It is held to what a command a session runs is held
  to: `:bash-deny-commands` and `:bash-allow-commands`
  (`permission/command-problem`), and `task$run`'s verdict — refused, or asked
  through the turn's permission channel, unless `cmd` is among `allowed`, the
  commands already said yes to. `tool` is the command asking, `display` what
  the person is shown."
  [config ctx {:keys [cmd allowed tool display]}]
  (let [ctx (update ctx :config #(or % config))]
    (or (:reason (permission/command-problem (:config ctx) cmd))
        (let [{:keys [verdict why]} (permission/tool-verdict "task$run" ctx)]
          (case verdict
            :deny why
            :ask (when-not (some #{cmd} allowed)
                   (or (ask-person ctx {:type :command :action :run :tool tool :pattern tool
                                        :display display :args {:command cmd}})
                       ::asked))
            nil)))))

(defn run
  "Command `cmd` run in `dir` by bash, its output and errors as one, for at
  most `timeout` ms, its process tree ended then: `{:exit :tail :s}`, or
  `{:timeout true :tail :s}`. A cancelled turn ends it and is not taken as
  its result."
  [cmd dir timeout]
  (let [t0 (System/currentTimeMillis)
        r (fx/run!! (fx/process-task {:dir (str dir) :in "" :out :string :err :out :env (fx/tool-shell-env nil)} "bash" "-c" cmd) timeout)
        s (quot (- (System/currentTimeMillis) t0) 1000)]
    (cond
      (:interrupted r) (throw (InterruptedException. "interrupted while a check ran"))
      (contains? r :ok) {:exit (:exit (:ok r)) :tail (tail-of (:out (:ok r))) :s s}
      (:timeout r) {:timeout true :tail "" :s s}
      :else {:exit -1 :tail (str (or (some-> (:err r) ex-message) (:err r))) :s s})))

(defn failed?
  "Did check `c` run and not end with 0, or run out of time? One refused is
  not failed: it says nothing of the work."
  [c]
  (boolean (and c (not (:refused c)) (or (:timeout c) (not= 0 (:exit c))))))

;; --- a delegation's ------------------------------------------------------------------

(defn start
  "What a delegation's record holds of its check as it begins: the command its
  task named, when it did — a follow-up that names none keeps the one before —
  and nothing yet found."
  [check]
  (cond-> {:check nil :check-failures 0}
    (not (str/blank? (str check))) (assoc :check-command (str/trim (str check)))))

(defn delegation-command
  "The command that checks delegation record `rec`, and where it comes from:
  the one its task named (`:check-command`, kept by `claude$open` and
  `codex$open`), else the project's own `:check-command` for work on a branch
  of its own — a question asked of a session in the project changes nothing
  to check. `{:cmd :from \"task\"|\"project\"}`, or `{:why}`."
  [config rec]
  (let [given (not-empty (str/trim (str (:check-command rec))))
        own (not-empty (str/trim (str (:check-command config))))]
    (cond given {:cmd given :from "task"}
          (and own (:branch rec)) {:cmd own :from "project"}
          own {:why (tool-words/says "work-check/no-branch")}
          :else {:why (tool-words/says "work-check/no-command")})))

(defn check-delegation
  "The check of delegation `rec`'s work, run in its own tree and kept by
  `update!` (a fn of a record fn, as `update-record!` with its file) as the
  record's `:check` `{:command :from :result :exit :tail :s :at}`. `tool` is
  the command asking. Strings where a tree reads them:
  `:result` passed | failed | refused | none, `:failures` how many times
  running it has failed in this delegation, `:said` the line for the report,
  `:guidance` what the session is told of a failure."
  [config ctx tool rec update!]
  (let [{:keys [cmd from why]} (delegation-command config rec)
        dir (:dir rec)]
    (if-not cmd
      (do (update! #(assoc % :check {:result "none" :at (System/currentTimeMillis)}))
          {:result "none" :failures "0" :said why :guidance ""})
      (let [no (refusal config ctx {:cmd cmd :allowed (:checks-allowed rec) :tool tool
                                    :display (tool-words/says "work-check/ask" {:command cmd :dir dir})})
            c (if (string? no) {:refused no} (run cmd dir (timeout-ms config)))
            result (cond (:refused c) "refused" (failed? c) "failed" :else "passed")
            failures (if (= "failed" result) (inc (:check-failures rec 0)) 0)
            m {:command cmd :s (:s c) :why no :failures failures
               :exit (if (:timeout c) "none: stopped, out of time" (:exit c))
               :tail (or (not-empty (:tail c)) "(it printed nothing)")}]
        (update! #(cond-> (assoc % :check-failures failures
                                 :check (merge {:command cmd :from from :result result :at (System/currentTimeMillis)} c))
                    (= ::asked no) (update :checks-allowed (fnil conj []) cmd)))
        {:result result :failures (str failures)
         :said (case result
                 "passed" (tool-words/says "work-check/passed" m)
                 "failed" (tool-words/says "work-check/failed" m)
                 "refused" (tool-words/says "work-check/refused" m))
         :guidance (if (= "failed" result) (tool-words/says "work-check/guidance" m) "")}))))
