;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.config-proposals
  "`config/` proposals (byj-kre5.2, epic byj-kre5): a setting a session's own
  record shows it lacks (`brainyard.config-hints`), staged for a person to
  decide in `/proposals`, beside a skill, a user tool, predictor params and
  a loop.

    <project's folder of the home>/config/proposals/<key>.edn
      {:key :value :signal :count :evidence :why
       :status \"pending\"|\"accepted\"|\"rejected\"
       :created-ts :decided-ts :rejected #{value …} :scope :snapshot}

  One file per key, so a key has at most one proposal waiting. Staging
  refuses what `configbox/unwritable` refuses — a key of the permissions
  family, `:builtin-hooks?`, a per-run key, an undeclared one — a value the
  schema refuses or that looks like a secret, the value already in force,
  and a value a person has rejected for that key before: the rejection is
  kept in the file, so the same proposal is not made again.

  Accepting writes through `configbox/set-key!` at the project's scope (the
  person's own with `user`), the path `config$set` takes: snapshot first,
  read back, and `config$revert` puts it back. Nothing here is a tool; only
  a person accepts (RFC-017's rule, RFC-021's).

  brainyard suggests no settings; this is the port's own."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [brainyard.config :as config]
            [brainyard.configbox :as configbox]
            [brainyard.proposal-evidence :as evidence]
            [brainyard.projects :as projects]))

(defn- project-dir [config]
  (str (or (:project-dir config) (:working-dir config) ".")))

(defn proposals-dir
  "Where a project's config proposals wait: its folder of the home
  (`projects/runtime-path`), as every other proposal a run leaves."
  [config]
  (projects/runtime-path (project-dir config) "config/proposals"))

(defn- read-edn [f] (when (.isFile f) (try (edn/read-string (slurp f)) (catch Throwable _ nil))))

(defn- spit-edn [f x]
  (.mkdirs (.getParentFile f))
  (spit f (with-out-str (pp/pprint x))))

(defn- key-of
  "A proposal's name — `claude-tools?`, `:claude-tools?` — as the config key."
  [nm]
  (when-let [s (some-> nm str str/trim (str/replace #"^:" "") not-empty)]
    (when (re-matches #"[A-Za-z0-9?!*+_.-]+" s) (keyword s))))

(defn- declared? [k] (boolean (and k (contains? config/config-keys k))))

(defn- file-of [config k] (io/file (proposals-dir config) (str (name k) ".edn")))

(defn- proposal [config nm]
  (let [k (key-of nm)]
    (when (declared? k)
      (some-> (read-edn (file-of config k)) (assoc :name (name k))))))

(defn- next-session? [k]
  (try (contains? (set config/next-session-keys) k) (catch Throwable _ false)))

;; --- staging ------------------------------------------------------------------------

(def evidence-keys
  "What the session's record showed of a proposal, which a machine wrote: its
  hashes are the proposal's `:staged-hashes`. `:key` and `:value` are the
  draft, which a person may edit, checked again at accept (byj-60wn.5)."
  [:signal :count :evidence :why])

(defn value-refusal
  "Why `value` may not be written to `key` — not a declared config key, a key
  no proposal writes, a value not of its type, a secret, or the value in
  force — as `{:error}` whose words begin with `verb`, or nil."
  [config key value verb]
  (let [k (key-of key)]
    (cond
      (nil? k) {:error (str "a config proposal names a config key, not " (pr-str key))}
      (configbox/unwritable k) {:error (str verb ": " (configbox/unwritable k))}
      (not (config/valid? k value))
      {:error (str verb ": " (config/value-problem k value) "; got " (pr-str (configbox/shown k value)))}
      (seq (configbox/secrets-in value)) {:error (str verb ": the value looks like a secret")}
      (= value (get config k)) {:error (str verb ": " k " is " (pr-str (configbox/shown k value)) " already")})))

(defn refusal
  "Why `stage!` would not stage `value` for `key` now — `{:error}`, with
  `:rejected? true` when a person rejected that value for that key before —
  or nil. Writes nothing: the session asks it before it spends a model call
  on a candidate (byj-kre5.3)."
  [config key value]
  (let [k (key-of key)]
    (or
      (value-refusal config key value "not staged")
      (let [old (read-edn (file-of config k))]
        (cond
          (contains? (set (:rejected old)) value)
          {:error (str "not staged: a person rejected " k " " (pr-str (configbox/shown k value)) " before")
           :rejected? true}
          (= "pending" (:status old))
          {:error (str "config/" (name k) " is waiting for a person already") :id (str "config/" (name k))})))))

(defn stage!
  "Stage a setting: `{:id :path}`, or `refusal`'s `{:error}`.

  `:key`       the config key
  `:value`     the value, already of the key's type
  `:signal`    what the record showed (`config-hints`' `:signal`)
  `:count`     how often
  `:evidence`  what a person is shown of it
  `:why`       why it is proposed, in words

  Nothing a tool calls: the session tree stages one (byj-kre5.3), a person
  decides it."
  [config {:keys [key value signal evidence why] n :count}]
  (or (refusal config key value)
      (let [k (key-of key)
            f (file-of config k)
            old (read-edn f)]
        (spit-edn f (let [p (cond-> {:key k :value value :status "pending" :created-ts (System/currentTimeMillis)}
                              signal (assoc :signal signal)
                              n (assoc :count n)
                              (seq evidence) (assoc :evidence (vec evidence))
                              (not (str/blank? (str why))) (assoc :why (str/trim (str why)))
                              (seq (:rejected old)) (assoc :rejected (set (:rejected old))))]
                      ;; what the record showed, hashed as staged (byj-60wn.5)
                      (assoc p :staged-hashes (evidence/value-hashes (edn/read-string (pr-str p)) evidence-keys))))
        {:id (str "config/" (name k)) :path (.getPath f)})))

;; --- reading ------------------------------------------------------------------------

(defn summary
  "One line of what a proposal would do."
  [config {:keys [key value signal] n :count}]
  (str "set " key " to " (pr-str (configbox/shown key value))
       " (now " (pr-str (configbox/shown key (get config key))) ")"
       (when signal (str " — " (name signal) (when n (str " ×" n))))))

(defn list-proposals
  "Pending config proposals: `[{:name :summary :created-ts}]`."
  [config]
  (let [d (proposals-dir config)]
    (vec (for [f (sort-by #(.getName %) (or (seq (.listFiles d)) []))
               :when (str/ends-with? (.getName f) ".edn")
               :let [p (proposal config (str/replace (.getName f) #"\.edn$" ""))]
               :when (= "pending" (:status p))]
           {:name (:name p) :created-ts (:created-ts p) :summary (summary config p)}))))

(defn read-proposal
  "One proposal with its `:body`: what it sets, what the key does, why, and
  what the record showed."
  [config nm]
  (when-let [{:keys [key why evidence signal] :as p} (proposal config nm)]
    (assoc p :body
           (str (summary config p)
                "\n\n" key ": " (get-in config/config-items [key :doc])
                (when why (str "\n\nWhy:\n" why))
                (when (seq evidence)
                  (str "\n\nWhat this session's record shows" (when signal (str " (" (name signal) ")")) ":\n"
                       (str/join "\n" (map #(str "  - " %) evidence))))
                "\n\nAccepted, it is written to the project's .brainyard/config.edn, a snapshot first."
                " `/proposals accept config/" (name key) " user` writes your own ~/.brainyard/config.edn instead."
                " config$revert puts it back. In force from the next "
                (if (next-session? key) "session" "turn") "."))))

;; --- a person's decision -----------------------------------------------------------

(defn- set-status! [config p status extra]
  (spit-edn (file-of config (:key p))
            (merge (dissoc p :name :body) {:status status :decided-ts (System/currentTimeMillis)} extra)))

(defn accept!
  "Write proposal `nm`'s value — a person's only, at `/proposals accept`; no
  tool calls it. `opts` `:scope` `user` writes the person's own file, anything
  else the project's. `configbox/set-key!`'s result with `:said`, or
  `{:error}`; `:in-force :next-session` for a key read only as a session
  starts. Refused when what the record showed (`evidence-keys`) is not what
  it hashed when staged, or it hashed nothing; and when its value, which a
  person may have edited, is one `value-refusal` refuses (byj-60wn.5)."
  [config nm {:keys [scope]}]
  (let [p (proposal config nm)
        moved (when p (evidence/problems (:staged-hashes p) (evidence/value-hashes p evidence-keys)
                                         #(str "its " %) "its file"))
        bad (when (and p (not moved)) (value-refusal config (:key p) (:value p) "not written"))]
    (cond
      (nil? p) {:error (str "no config proposal named '" nm "'")}
      (not= "pending" (:status p)) {:error (str "config/" (:name p) " is " (:status p) ", not pending")}
      moved {:error (str "config/" (:name p) " is not as it was staged: " (evidence/joined moved)
                         " — its evidence is what a person accepts; it must be staged again to be accepted here."
                         " Reject it, and the session stages it again when its record shows the need;"
                         " a value rejected is not staged again, so set it yourself in .brainyard/config.edn if you want it")}
      bad bad
      :else
      (let [k (:key p)
            sc (if (= "user" (some-> scope str str/trim str/lower-case)) :user :project)
            r (configbox/set-key! config sc k (:value p) {:reason (str "proposal config/" (name k))})]
        (if-not (:ok? r)
          {:error (str "config/" (name k) " was not written (" (some-> (:stage r) name) "): " (:error r))}
          (do (set-status! config p "accepted" {:scope (:scope r) :snapshot (:snapshot r)})
              (cond-> (assoc r :said (str k " is " (pr-str (:now r)) " in " (:path r)
                                          " (was " (pr-str (:was r)) "; config$revert puts it back)"))
                (next-session? k) (assoc :in-force :next-session))))))))

(defn reject!
  "Drop proposal `nm`, and keep its value as rejected for its key, so it is
  not staged again."
  [config nm]
  (let [p (proposal config nm)]
    (cond
      (nil? p) {:error (str "no config proposal named '" nm "'")}
      (not= "pending" (:status p)) {:error (str "config/" (:name p) " is " (:status p) ", not pending")}
      :else (do (set-status! config p "rejected" {:rejected (conj (set (:rejected p)) (:value p))})
                {:rejected (str "config/" (:name p))}))))
