;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.memory-proposals
  "`memory/` proposals (byj-4t3l): what a session learned that a later one
  would need, staged for a person to decide in `/proposals`. Accepted, it is
  stored as `memory$remember` stores it, through `:memory-store-cmd`.

    <project's folder of the home>/memory/proposals/<key>.edn
      {:key :memory :quote :session :turns [first last]
       :status \"pending\"|\"accepted\"|\"rejected\" :created-ts :decided-ts}

  One file per key, kept once decided, so a key a person rejected is not
  proposed again. Staging refuses a key that is no slug or is stored already,
  a text that looks like it holds a secret, and a quote the session does not
  hold: a judge that cannot show where it read a thing did not read it.

  brainyard consolidates its episodes into facts by itself; here a person
  decides (divergence `memory-suggestions`)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [brainyard.memory :as memory]
            [brainyard.projects :as projects]
            [brainyard.proposal-evidence :as evidence]
            [brainyard.secrets :as secrets]
            [brainyard.words :as words]))

(defn words-of
  "`prompts/memory-suggest.edn`, as the project's overlay has it."
  []
  (words/edn-map "prompts/memory-suggest.edn"))

(defn- fill [template m]
  (str/replace (str template) #"\{([a-z]+)\}" (fn [[all k]] (str (get m (keyword k) all)))))

(defn proposals-dir [config]
  (projects/runtime-path (str (or (:project-dir config) (:working-dir config) ".")) "memory/proposals"))

(defn- slug?
  "A key that is a file's name and a store's argument: no path, no flag."
  [k]
  (boolean (re-matches #"[a-z0-9가-힣][a-z0-9가-힣._-]{0,79}" (str k))))

(defn- file-of [config k] (io/file (proposals-dir config) (str k ".edn")))

(defn- read-edn [f] (when (.isFile f) (try (edn/read-string (slurp f)) (catch Throwable _ nil))))

(defn- spit-edn [f x]
  (.mkdirs (.getParentFile f))
  (spit f (with-out-str (pp/pprint x))))

(defn- proposal [config nm]
  (when (slug? nm) (some-> (read-edn (file-of config nm)) (assoc :name (str nm)))))

(defn- all [config]
  (vec (for [f (sort-by #(.getName %) (or (seq (.listFiles (proposals-dir config))) []))
             :when (str/ends-with? (.getName f) ".edn")
             :let [p (proposal config (str/replace (.getName f) #"\.edn$" ""))]
             :when p]
         p)))

(defn known-keys
  "Every key proposed before, whatever a person decided: with the store's,
  what a judge is told is already kept."
  [config]
  (mapv :name (all config)))

;; --- what a judge reads ---------------------------------------------------------------

(defn- cut [s n] (let [s (str/trim (str s))] (if (> (count s) n) (str (subs s 0 n) " …") s)))

(defn session-text
  "The last `:window` of `turns` (`session-history/texts`) as a judge reads
  them, each question and answer cut, secrets redacted."
  [turns {:keys [window question-chars answer-chars] :or {window 15 question-chars 1500 answer-chars 2500}}]
  (secrets/redact-str
   (str/join "\n\n" (for [t (take-last window turns)]
                      (str "[Turn " (:turn t) "]\nPERSON: " (cut (:question t) question-chars)
                           "\nAGENT: " (cut (:answer t) answer-chars))))))

(defn instructions-text
  "The project's instruction file, AGENTS.md or else CLAUDE.md: every session
  is given it, so nothing it says is worth remembering."
  [config]
  (or (some (fn [n] (let [f (io/file (str (or (:project-dir config) ".")) n)]
                      (when (.isFile f) (cut (secrets/redact-str (slurp f)) 60000))))
            ["AGENTS.md" "CLAUDE.md"])
      "(none)"))

(defn- norm [s] (str/trim (str/lower-case (str/replace (str s) #"[\s*`…]+" " "))))

(defn grounded?
  "Is `quote` a passage of `text`, whatever its blanks and markup?"
  [text quote]
  (let [q (norm quote)] (and (>= (count q) 10) (str/includes? (norm text) q))))

;; --- staging --------------------------------------------------------------------------

(def evidence-keys
  "What the session showed: the proposal's `:staged-hashes`. `:memory` is the
  draft, which a person may edit, checked again at accept."
  [:key :quote :session :turns])

(defn- draft-refusal [m]
  (cond
    (str/blank? (str m)) "it says nothing"
    (> (count (str m)) 1200) "it is longer than 1200 characters"
    (not= (str m) (secrets/redact-str (str m))) "it looks like it holds a secret"))

(defn stage!
  "Stage one candidate `{:key :memory :quote}` a judge named from `text`:
  `{:id :key :memory}`, or `{:error}`. `stored` are the store's keys;
  `:session` and `:turns` say where it was read."
  [config text stored {:keys [key memory quote session turns]}]
  (let [k (str/lower-case (str/trim (str key)))
        why (cond
              (not (slug? k)) "its key is no slug"
              (contains? (set stored) k) "that key is stored already"
              (proposal config k) "that key was proposed before"
              (not (grounded? text quote)) "its quote is not in the session"
              :else (draft-refusal memory))]
    (if why
      {:error (str "memory/" k " was not staged: " why)}
      (let [p {:key k :memory (str/trim (str memory)) :quote (str/trim (str quote))
               :session (str session) :turns (vec turns)
               :status "pending" :created-ts (System/currentTimeMillis)}]
        (spit-edn (file-of config k) (assoc p :staged-hashes (evidence/value-hashes p evidence-keys)))
        {:id (str "memory/" k) :key k :memory (:memory p)}))))

;; --- what /proposals shows and does ------------------------------------------------------

(defn list-proposals [config]
  (vec (for [p (all config) :when (= "pending" (:status p))]
         {:name (:name p) :created-ts (:created-ts p) :summary (cut (first (str/split-lines (str (:memory p)))) 200)})))

(defn read-proposal [config nm]
  (when-let [{:keys [memory quote session turns] :as p} (proposal config nm)]
    (assoc p :body (fill (:body (words-of))
                         {:memory memory :quote quote :session session :first (first turns) :last (last turns)
                          :store (str/join " " (or (memory/cmd config :memory-store-cmd) ["(no store)"]))}))))

(defn- decide! [config p status]
  (spit-edn (file-of config (:name p)) (assoc (dissoc p :name) :status status :decided-ts (System/currentTimeMillis))))

(defn- undecided
  "Proposal `nm` when it waits, or `{:error}`."
  [config nm]
  (let [p (proposal config nm)]
    (cond
      (nil? p) {:error (str "no memory proposal named '" nm "'")}
      (not= "pending" (:status p)) {:error (str "memory/" nm " is " (:status p) ", not pending")}
      :else p)))

(defn accept!
  "Store proposal `nm` under its key: a person's only, at `/proposals accept`.
  Refused when what the session showed is not as it was staged, and when the
  text, which a person may have edited, is one `stage!` refuses, and when the
  key has been stored since. A store that fails leaves it pending."
  [config nm _]
  (let [nm (str nm)
        p (undecided config nm)
        moved (when-not (:error p)
                (evidence/problems (:staged-hashes p) (evidence/value-hashes p evidence-keys) #(str "its " %) "its file"))
        bad (when-not (:error p) (draft-refusal (:memory p)))
        listed (when-not (or (:error p) moved bad) (memory/list-memories config))]
    (cond
      (:error p) p
      moved {:error (str "memory/" nm " is not as it was staged: " (evidence/joined moved))}
      bad {:error (str "memory/" nm " was not stored: " bad)}
      (:error listed) {:error (str "memory/" nm " was not stored: " (:error listed))}
      ;; the store replaces what a key holds, and this key was free when staged
      (some #(= nm (:key %)) (:memories listed))
      {:error (str "memory/" nm " was not stored: a memory has that key now; /memory show " nm " reads it")}
      :else (let [r (memory/rewrite! config (:key p) (:memory p))]
              (if (:error r)
                {:error (str "memory/" nm " was not stored: " (:error r))}
                (do (decide! config p "accepted")
                    {:said (str "remembered `" nm "`; /memory edit " nm " changes it, /memory delete " nm " forgets it")}))))))

(defn reject!
  "Drop proposal `nm`; its key is kept as decided, so it is not proposed again."
  [config nm]
  (let [p (undecided config nm)]
    (if (:error p) p (do (decide! config p "rejected") {:rejected (str "memory/" nm)}))))
