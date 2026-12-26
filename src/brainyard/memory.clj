;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.memory
  "Memory (RFC-020) — durable knowledge the agent can look up, held OUTSIDE the
  port.

  brainyard's memory is a subsystem: SQLite with FTS5 and sqlite-vec, three
  layers, a bi-temporal context graph, communities, a capture sidecar, a
  consolidation reducer and six schema migrations. None of that is portable to
  jolt, and little of it is this layer's business. What an agent actually needs
  is two verbs — remember this, recall that — and those are a command away.

  So a memory store here is a COMMAND, named in config:

    :memory-recall-cmd  [\"bd\" \"memories\"]   query      → matches
    :memory-read-cmd    [\"bd\" \"recall\"]     key        → one entry
    :memory-store-cmd   [\"bd\" \"remember\"]   content    → stored

  `bd` is the default because a project using beads already has one, already
  populated; any program that takes a query and prints text works, and a test
  points these at a script. The store is absent unless its program is on PATH,
  and then the tools are simply not registered — the same rule the agent roster
  follows.

  **Nothing is injected into the prompt.** brainyard renders a `## Recalled
  Memory` block into every turn, up to `:recall-limit` × 600 characters, gated
  by keyword overlap when `:recall-mode` is conditional. Recall here is a tool
  the model calls, so memory costs the prompt one line until the moment it is
  worth more than that."
  (:require [brainyard.clock :as clock]
            [brainyard.tool-words :as tool-words]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.effect :as fx]
            [brainyard.json :as json]
            [brainyard.persist :as persist]
            [brainyard.projects :as projects]
            [brainyard.session-history :as session-history]
            [ebb.core :as m]))

(def default-cmds
  {:memory-recall-cmd ["bd" "memories"]
   :memory-read-cmd ["bd" "recall"]
   :memory-store-cmd ["bd" "remember"]
   ;; a person's, not the model's: /memory lists and deletes (byj-gly.327)
   :memory-list-cmd ["bd" "memories" "--json"]
   :memory-forget-cmd ["bd" "forget"]})

(defn defaults-off?
  "Whether the default store is switched off for this process: the system
  property `brainyard.memory-store` is `none`. The test runner sets it, so a
  test that names no store of its own never reaches the developer's — bd walks
  up from a test's directory under `target/` to this repository's beads, and
  listing them cost a quarter of a second a session, 80 times a suite, and made
  a turn's memory hint depend on whose machine ran it (byj-gly.382). A test
  that is about memory names its own commands, which this leaves alone
  (provenance P-40)."
  []
  (= "none" (System/getProperty "brainyard.memory-store")))

(defn cmd
  "The command for `k`, or nil when it is switched off (an empty vector) — or
  when it is the shipped default and `defaults-off?`. Compared by value, since
  a loaded config carries the default from the schema (RFC-013)."
  [config k]
  (let [c (get config k (get default-cmds k))]
    (when (and (seq c) (not (and (defaults-off?) (= (vec c) (get default-cmds k)))))
      (vec c))))

(defn available?
  "Is the store's program on PATH? A missing store is not an error — it is a
  project that keeps no memory, and the tools stay unregistered rather than
  failing at the moment the model tries one."
  [config]
  (boolean
   (when-let [[program] (cmd config :memory-recall-cmd)]
     (try (zero? (:exit (fx/sh {:out :string :err :string} "sh" "-c"
                                    (str "command -v " program))))
          (catch Throwable _ false)))))

(defn- cmd-task
  "A Task of a store command run with `args`, capped: {:out …} or {:error …}.
  It fails only when cancelled, because a memory lookup failing is not a turn
  failing."
  [config argv timeout-ms max-chars]
  (m/sp
   (try
    (let [r (m/? (fx/timeout (apply fx/process-task
                                    ;; the SESSION's project, not wherever the process
                                    ;; started: a team member runs from the checkout
                                    ;; that holds the code, and its memories are its
                                    ;; project's (byj-gly.255)
                                    (cond-> {:out :string :err :out :in ""}
                                      (or (:project-dir config) (:working-dir config))
                                      (assoc :dir (str (or (:project-dir config) (:working-dir config)))))
                                    argv)
                             (or timeout-ms 15000)
                             ::timeout))]
      (cond
        (= ::timeout r) {:error (str "memory command timed out: " (str/join " " argv))}
        (zero? (:exit r)) {:out (let [s (str (:out r))]
                                  (if (> (count s) max-chars)
                                    (str (subs s 0 max-chars) "\n…[truncated]")
                                    s))}
        :else {:error (str/trim (str (:out r)))}))
    (catch Throwable e
      (if (fx/cancelled? e)
        (throw e)
        {:error (str "memory command failed: " (ex-message e))})))))

(defn- run-cmd
  "`cmd-task`, waited on: the store's verbs are plain calls to their callers."
  [config argv timeout-ms max-chars]
  (fx/run-value!! (cmd-task config argv timeout-ms max-chars)))

;; --- what this project has already been asked -----------------------------------------

(defn- clip [s n]
  (let [s (str/trim (str s))]
    (if (> (count s) n) (str (subs s 0 n) "…") s)))

;; Korean puts its particles on the word — 세션이, 세션을, 세션에서는 are all 세션
;; — and its words are short: two syllables is the usual noun. Matched as
;; English is, a Korean question found nothing (byj-hot8). Not the model's to
;; read: a filter on what is matched, as `stopwords` is.
(def ^:private korean-endings
  "Particles, and the endings that make a noun a verb, the longest first."
  (sort-by (comp - count)
           ["은" "는" "이" "가" "을" "를" "의" "에" "로" "와" "과" "도" "만"
            "으로" "에서" "에게" "까지" "부터" "보다" "처럼" "마다" "이나" "라는" "이라는"
            "하는" "하고" "하면" "하기" "하지" "하여" "해서" "해줘" "한다" "했다" "합니다" "해주세요" "됩니다" "되는" "된다"]))

(def ^:private korean-ending? (set korean-endings))

(defn- korean? [w] (boolean (re-find #"[가-힣]" w)))

(defn- korean-stem
  "A word without the endings it carries, two characters or more kept: 세션에서는
  is 세션. Stripped until none is left, so a noun that happens to end in one
  (테스트결과) is cut the same with a particle as without."
  [w]
  (if-let [e (some (fn [e] (when (and (str/ends-with? w e) (>= (- (count w) (count e)) 2)) e))
                   korean-endings)]
    (recur (subs w 0 (- (count w) (count e))))
    w))

(declare stopwords)

(defn- query-tokens
  "The words of a history query: three characters or more, or two of Korean,
  whose endings are dropped, without the marks around them. Stopwords are
  left out, unless there is nothing else."
  [query]
  (let [ws (->> (str/split (str/lower-case (str query)) #"\s+")
                (map #(str/replace % #"^[^a-z0-9가-힣]+|[^a-z0-9가-힣]+$" ""))
                (keep (fn [w] (if (korean? w)
                                (when (>= (count w) 2) (korean-stem w))
                                (when (>= (count w) 3) w))))
                distinct)]
    (or (seq (remove stopwords ws)) ws)))

(defn- checkouts
  "The configs whose sessions are this project's record: its own, then its
  repository's other checkouts — for a linked worktree its main one, and
  every worktree of it with a record, one since removed and one the list
  leaves out (`:listed? false`) too. Each worktree is a
  project of its own (RFC-074), so work done in one was unknown to the
  others (byj-hot8)."
  [config]
  (let [own (persist/project-of config)
        main (projects/project-slug (or (projects/main-checkout own) own))]
    (into [config]
          (for [{:keys [slug path worktree-of]} (projects/list-projects (projects/projects-root) {:unlisted? true})
                :when (and path (not= path own) (or (= main slug) (= main worktree-of)))]
            {:project-dir path :working-dir path ::checkout path}))))

(defn- recorded-sessions
  "Every session of this project's `checkouts` that is not deleted, as
  `{:id :config}`: one with no snapshot too, whose trajectory a one-shot
  `ask` left."
  [config]
  (for [c (checkouts config)
        d (persist/session-dirs c)
        :let [id (.getName ^java.io.File d)]
        :when (not (persist/deleted-at c id))]
    {:id id :config c}))

(defn- texts-of [{:keys [id config]}]
  (try (session-history/texts config id) (catch Throwable _ [])))

(defn- best-turns
  "The `turns` that hold enough of `tokens`, best first: at least half of
  them, and by rarity at least half of what the best-matched turn holds — its
  length moves a turn down, never out. A word counts for more the
  fewer turns hold it, as in `rank`, and half as much again in the question;
  a turn longer than the average counts for a little less, since a long
  answer holds a word of everything. The weights are measured (RFC-020). Of
  two that score alike the newer is first. A turn that lacks some of the
  words says which, `:missing`."
  [turns tokens]
  (let [turns (mapv (fn [t] (let [q (str/lower-case (str (:question t)))
                                  hay (str q " " (str/lower-case (str (:answer t))))]
                              (assoc t ::len (count hay)
                                     ::held (filterv #(str/includes? hay %) tokens)
                                     ::asked (filterv #(str/includes? q %) tokens))))
                    turns)
        avg (/ (reduce + 1.0 (map ::len turns)) (max 1 (count turns)))
        df (frequencies (mapcat ::held turns))
        n (count turns)
        idf (memoize (fn [w] (Math/log (/ (+ 17.0 n) (+ 1.0 (get df w 0))))))
        hits (->> turns
                  (filter #(and (seq (::held %)) (>= (* 2 (count (::held %))) (count tokens))))
                  (map #(assoc % ::weight (reduce + (map idf (::held %)))))
                  (map #(assoc % ::score (/ (+ (::weight %)
                                              (* 0.5 (reduce + (map idf (::asked %)))))
                                           (+ 0.75 (* 0.25 (/ (::len %) avg))))))
                  (sort-by (juxt (comp - ::score) (comp - :at))))
        best (reduce max 0 (map ::weight hits))]
    (for [h hits :when (>= (* 2 (::weight h)) best)
          :let [lacks (vec (remove (set (::held h)) tokens))]]
      (cond-> (dissoc h ::held ::asked ::len ::weight ::score) (seq lacks) (assoc :missing lacks)))))

(defn search-history
  "Turns from EARLIER sessions of this project, its other checkouts' among
  them (`checkouts`), whose question or answer holds the words of `query`
  (`query-tokens`), the best match first (`best-turns`) — brainyard's L2,
  which it keeps in SQLite and this port already has on disk: a session's
  trajectory and snapshot hold its turns (`session-history/texts`), so the
  cross-session record of what was asked and answered was written the whole
  time. Nothing new is captured; what was missing was a way to read it. A turn
  of another checkout says which, `:checkout`; one a fork copied is given
  once.

  The current session is excluded, as brainyard's L2 recall excludes it: those
  turns are already in the history the model is looking at."
  [config query {:keys [limit snippet] :or {limit 5 snippet 500}}]
  (let [tokens (query-tokens query)
        current (str (:session-id config))]
    (when (seq tokens)
      (let [turns (->> (recorded-sessions config)
                       (remove #(= current (:id %)))
                       (mapcat (fn [s] (map #(assoc % :session (:id s) :checkout (::checkout (:config s))) (texts-of s))))
                       (sort-by (comp - :at))
                       ;; the newest of the turns that say the same
                       (reduce (fn [[seen out] t]
                                 (let [k [(:question t) (:answer t)]]
                                   (if (seen k) [seen out] [(conj seen k) (conj out t)])))
                               [#{} []])
                       second)]
        (vec (for [t (take limit (best-turns turns tokens))]
               (cond-> {:session (:session t) :turn (:turn t) :when (clock/ago (:at t))
                        :question (clip (:question t) 200)
                        :answer (clip (:answer t) snippet)}
                 (:missing t) (assoc :missing (:missing t))
                 (:checkout t) (assoc :checkout (:checkout t)))))))))

(defn earlier-turn
  "Turn `n` of session `id`, one of this project's or its other checkouts',
  whole, as `{:session :turn :question :answer}`, or nil. The id is matched
  against the sessions there are, never made a path."
  [config id n]
  (when-let [s (first (filter #(= (str id) (:id %)) (recorded-sessions config)))]
    (when-let [t (first (filter #(= n (:turn %)) (texts-of s)))]
      {:session (:id s) :turn n :question (:question t) :answer (:answer t)})))

;; --- what a person curates: /memory (byj-gly.327) -------------------------------------

(defn parse-listing
  "The list command's output as `[{:key :content}]`, by key. The contract is
  JSON: an object of key to content (`bd memories --json`), or an array of
  objects each with a `key` and a `value` or `content`. Anything else is nil."
  [s]
  (let [v (try (json/read-str (str s)) (catch Throwable _ ::bad))]
    (some->> (cond
               ;; read with keyword keys: a key holding a / would lose its half to `name`
               ;; a memory's content is text: bd's object carries a "schema_version": 1
               ;; beside them, which /memory listed as a memory (byj-gly.335)
               (map? v) (for [[k c] v :when (string? c)] {:key (if (keyword? k) (subs (str k) 1) (str k)) :content c})
               (sequential? v) (for [m v :when (map? m)
                                     :let [g #(or (get m %) (get m (keyword %)))]
                                     :when (some? (g "key"))]
                                 {:key (str (g "key")) :content (str (or (g "value") (g "content")))})
               :else nil)
             (sort-by :key)
             vec)))

(defn list-task
  "A Task of every memory the store holds, `{:memories [{:key :content}]}` or
  `{:error}` — the store's own listing, uncapped, since a person reads it
  in a picker or the left rail rather than a model in its context."
  [config]
  (if-let [c (cmd config :memory-list-cmd)]
    (m/sp
     (let [r (m/? (cmd-task config c (:memory-timeout-ms config 15000) Long/MAX_VALUE))]
       (cond
         (:error r) r
         :else (if-let [ms (parse-listing (:out r))]
                 {:memories ms}
                 {:error (str "the list command's output is not JSON of key to content: " (str/join " " c))}))))
    (fx/success {:error "no :memory-list-cmd — the store cannot be listed"})))

(defn list-memories
  "`list-task`, waited on: what `/memory` lists."
  [config]
  (fx/run-value!! (list-task config)))

(defn matching
  "The memories whose key or content holds every word of `query`, any case."
  [memories query]
  (let [words (remove str/blank? (str/split (str/lower-case (str/trim (str query))) #"\s+"))
        hay #(str/lower-case (str (:key %) " " (:content %)))]
    (filterv (fn [m] (every? #(str/includes? (hay m) %) words)) memories)))

;; --- which memories this question is about (byj-gly.335) -------------------------------

(def ^:private stopwords
  "Words that say nothing about what a question is about. Not the model's to
  read — a filter on what is matched, so it lives with the matcher."
  #{"the" "and" "for" "are" "but" "not" "you" "all" "any" "can" "had" "her" "was" "one" "our" "out"
    "has" "him" "his" "how" "its" "may" "new" "now" "own" "say" "she" "too" "use" "way" "who" "why"
    "did" "get" "got" "let" "put" "see" "set" "yes" "yet" "this" "that" "with" "from" "have" "what"
    "when" "where" "which" "will" "would" "could" "should" "there" "their" "them" "then" "than"
    "these" "those" "into" "about" "after" "before" "been" "being" "does" "doing" "done" "each"
    "just" "like" "make" "more" "most" "much" "must" "only" "other" "over" "same" "some" "such"
    "very" "also" "here" "want" "need" "please" "thing" "things" "something" "work" "works"
    "check" "look" "tell" "show" "know" "think" "it's" "i'm" "don't" "can't" "let's" "okay"
    ;; Korean, as `korean-stem` leaves them; the endings stand alone after a
    ;; word in another script (TUI에서)
    "이것" "그것" "저것" "여기" "거기" "우리" "무엇" "무슨" "어떤" "어떻게" "언제" "어디" "누가" "그리고" "그런데"
    "그러면" "하지만" "대해" "대한" "위해" "위한" "경우" "정도" "지금" "이제" "다시" "먼저" "우선" "모두" "모든" "다른"
    "있는" "있다" "있어" "있나" "있습니다" "없는" "없다" "없어" "없습니다" "같은" "해줘" "해주세요" "해봐" "주세요" "알려줘" "보여줘"
    "확인" "작업" "필요" "관련" "좋겠다" "싶다" "싶어" "인가" "인지" "니까" "이다" "입니다"})

(defn- stem
  "A word cut to what its forms share — retries and retry, tests and testing
  — crudely: enough for a lexical match, not a linguist's stemmer."
  [w]
  (let [cut (fn [w suf rep] (when (and (str/ends-with? w suf) (>= (- (count w) (count suf)) 3))
                              (str (subs w 0 (- (count w) (count suf))) rep)))]
    (or (cut w "ies" "y") (cut w "ing" "") (cut w "ed" "") (cut w "es" "") (cut w "s" "") w)))

(defn keywords
  "The words of `text` worth matching on: lower-case, three letters or more —
  two in Korean — no stopwords, each stemmed, distinct, in order. A word in
  two scripts is two: TUI에서 is tui."
  [text]
  (->> (re-seq #"[a-z0-9]+(?:'[a-z]+)?|[가-힣]+" (str/lower-case (str text)))
       ;; a possessive is its word: the TUI's is the TUI
       (map #(str/replace % #"'s$" ""))
       (keep (fn [w]
               (if (korean? w)
                 (let [s (korean-stem w)]
                   (when-not (or (< (count w) 2) (stopwords w) (stopwords s) (korean-ending? w)) s))
                 (when-not (or (< (count w) 3) (stopwords w)) (stem w)))))
       distinct
       vec))

(defn rank
  "The memories `question` is about, best first: `[{:key :content :matched
  :score}]`. A memory's words are its key's and its content's; a question
  word it shares counts for more the fewer memories share it (inverse
  document frequency), so `tmux` outweighs `test`. Kept only when it shares at
  least `min-terms` of the question's words — fewer when the question has
  fewer — scores at least `min-share` of the best match's score (so a word
  the best match shared with the question does not drag in every memory
  that mentions it), scores at least `min-score` in all — one ordinary word
  in common is not relevance — and at least `min-cover` of what all the
  question's words would score, so a long question does not reach a memory by
  its many ordinary words, and is not in `exclude`; at most `max`. A memory
  of more words than the store's average scores less, and a shorter one more,
  by `length` (0 to 1): one that tells a long story holds a word of
  everything. A question with no word worth matching matches nothing: nothing is better
  than everything. A word's rarity is reckoned as if the store held `prior`
  more memories without it, so a small store scores as a larger one would.
  What the thresholds buy is measured in RFC-042."
  [memories question {:keys [min-terms min-share min-score min-cover length max exclude prior]
                      :or {min-terms 1 min-share 0 min-score 0 min-cover 0 length 0 max 3 prior 16}}]
  (let [q (keywords question)
        docs (mapv (fn [m] (assoc m ::words (set (keywords (str (:key m) " " (:content m)))))) memories)
        n (count docs)
        df (frequencies (mapcat ::words docs))
        ;; `prior` memories that do not hold the word, besides the store's: a
        ;; store of one would make every word as common as can be and score
        ;; nothing, and a store of three barely more (byj-gly.335)
        idf (fn [w] (Math/log (/ (+ 1.0 n prior) (+ 1.0 (get df w 0)))))
        need (min min-terms (count q))
        asked (reduce + 0 (map idf q))
        average (/ (reduce + 0.0 (map (comp count ::words) docs)) (clojure.core/max 1 n))
        long-by (fn [d] (if (pos? average) (/ (count (::words d)) average) 1))
        excluded (set exclude)]
    (if (empty? q)
      []
      (->> docs
           (remove #(excluded (:key %)))
           (keep (fn [d] (let [hit (filterv (::words d) q)]
                           (when (and (seq hit) (>= (count hit) need))
                             (let [score (/ (reduce + (map idf hit)) (+ (- 1 length) (* length (long-by d))))]
                               (when (and (>= score min-score) (>= score (* min-cover asked)))
                                 (-> (dissoc d ::words)
                                     (assoc :matched hit :score score))))))))
           (sort-by (juxt (comp - :score) :key))
           ((fn [hits] (let [best (:score (first hits) 0)]
                         (filter #(>= (:score %) (* min-share best)) hits))))
           (take max)
           vec))))

(defn forget!
  "Delete the memory `key` with `:memory-forget-cmd`: `{:out}` or `{:error}`."
  [config key]
  (if-let [c (cmd config :memory-forget-cmd)]
    (run-cmd config (conj c (str key)) (:memory-timeout-ms config 15000) 4000)
    {:error "no :memory-forget-cmd — the store cannot delete"}))

(defn rewrite!
  "Store `content` under `key`, as `memory$remember` with a `:key` does — the
  store replaces what the key held: `{:out}` or `{:error}`."
  [config key content]
  (if-let [c (cmd config :memory-store-cmd)]
    (run-cmd config (conj c (str/trim (str content)) "--key" (str key)) (:memory-timeout-ms config 15000) 4000)
    {:error "no :memory-store-cmd — the store cannot write"}))

(defn session-turn
  "Turn `n` of the session `ctx` runs, whole, as `{:turn :question :answer}` —
  brainyard's `trajectory$search` for what history cut short (byj-9lir): the
  history the session holds, which keeps each answer whole, then what it left
  on disk (`session-history/turns`: its trajectory, then its snapshot). nil
  when it kept no such turn."
  [ctx n]
  (let [n (long n)
        held (some-> (:st-memory ctx) deref :previous-turns)
        pick (fn [t] (when (and t (not (:compacted t)))
                       {:turn n :question (str (:question t)) :answer (str (:answer t))}))]
    (or (pick (first (filter #(= n (:turn %)) held)))
        (when-let [id (some-> (:config ctx) :session-id str not-empty)]
          (pick (first (filter #(= n (:turn %))
                               (try (session-history/turns (:config ctx) id) (catch Throwable _ [])))))))))

(defn- tool-error
  "What a failed store command gives the model. bd with no database answers with
  its usage-metrics notice and its own commands, so that is said as the one
  thing it means (byj-1v78.32; /memory says the same, byj-1v78.8)."
  [argv r]
  (if (and (= "bd" (.getName (io/file (str (first argv)))))
           (str/includes? (str (:error r)) "no beads database"))
    {:error (tool-words/says "memory/no-beads")}
    r))

(defn commands
  "`memory$*`. `memory$history` needs nothing but what this project's sessions left;
  the other three need the store's command to exist."
  [config]
  (let [chars (:memory-max-chars config 4000)
        timeout (:memory-timeout-ms config 15000)]
    (remove
     nil?
     [{:name "memory$history" :kind :command
       :description (tool-words/description "memory$history")
       :input-schema [:map [:query {:optional true} [:string {:desc (tool-words/description "memory$history :query")}]]
                           [:turn {:optional true} [:int {:desc (tool-words/description "memory$history :turn")}]]
                           [:session {:optional true} [:string {:desc (tool-words/description "memory$history :session")}]]
                           [:limit {:optional true} [:int {:desc (tool-words/description "memory$history :limit")}]]]
       :output-schema [:or {:desc (tool-words/description "memory$history result")}
                 [:map [:turns [:vector [:map [:session :string] [:turn :int] [:when :string]
                                         [:question :string] [:answer :string]
                                         [:missing {:optional true} [:vector :string]]
                                         [:checkout {:optional true} :string]]]]
                  [:count :int]]
                 [:map [:session {:optional true} :string] [:turn :int] [:question :string] [:answer :string]]
                 [:map [:error :string]]]
       :effects #{:fs/read}
       :fn (fn [{:keys [query turn session limit]} ctx]
             (cond
               ;; a turn a search found, by the session it named; this session's
               ;; own id is the turn alone
               (and (some? turn) (not (str/blank? (str session)))
                    (not= (str session) (str (:session-id (:config ctx)))))
               (or (earlier-turn (:config ctx) session turn)
                   {:error (tool-words/says "memory/no-such-session-turn" {:session session :turn turn})})
               (some? turn)
               (if-let [t (session-turn ctx turn)]
                 t
                 {:error (tool-words/says "memory/no-such-turn" {:turn turn})})
               (str/blank? (str query))
               {:error (tool-words/says "memory/history-needs")}
               :else
               (let [hits (search-history (:config ctx) query
                                          {:limit (or limit 5)
                                           :snippet (:memory-snippet-chars (:config ctx) 500)})]
                 {:turns (vec hits) :count (count hits)})))}

      (when-let [c (and (available? config) (cmd config :memory-recall-cmd))]
        {:name "memory$recall" :kind :command
         :description (tool-words/description "memory$recall")
         :input-schema [:map [:query [:string {:desc (tool-words/description "memory$recall :query")}]]]
         :output-schema [:or {:desc (tool-words/description "memory$recall result")}
                   [:map [:memories :string]]
                   [:map [:error :string]]]
         :effects #{:process}
         :fn (fn [{:keys [query]} ctx]
               (if (str/blank? (str query))
                 {:error "query is required"}
                 (let [r (run-cmd (:config ctx) (conj c (str/trim (str query))) timeout chars)]
                   (if (:error r) (tool-error c r) {:memories (:out r)}))))})

      (when-let [c (cmd config :memory-read-cmd)]
        {:name "memory$read" :kind :command
         :description (tool-words/description "memory$read")
         :input-schema [:map [:key [:string {:desc (tool-words/description "memory$read :key")}]]]
         :output-schema [:or [:map [:key :string] [:memory :string]]
                   [:map [:error :string]]]
         :effects #{:process}
         :fn (fn [{:keys [key]} ctx]
               (if (str/blank? (str key))
                 {:error "key is required"}
                 (let [r (run-cmd (:config ctx) (conj c (str/trim (str key))) timeout chars)]
                   (if (:error r) (tool-error c r) {:key key :memory (:out r)}))))})

      (when-let [c (cmd config :memory-store-cmd)]
        {:name "memory$remember" :kind :command
         :description (tool-words/description "memory$remember")
         :input-schema [:map [:content [:string {:desc (tool-words/description "memory$remember :content")}]]
                             [:key {:optional true} [:string {:desc (tool-words/description "memory$remember :key")}]]]
         :output-schema [:or {:desc (tool-words/description "memory$remember result")}
                   [:map [:stored :string]]
                   [:map [:error :string]]]
         :effects #{:process :fs/write}
         :fn (fn [{:keys [content key]} ctx]
               (if (str/blank? (str content))
                 {:error "content is required"}
                 (let [argv (cond-> (conj c (str/trim (str content)))
                              (not (str/blank? (str key))) (conj "--key" (str/trim (str key))))
                       r (run-cmd (:config ctx) argv timeout chars)]
                   ;; the session's kept listing is stale now (byj-gly.335)
                   (some-> (:memory-cache ctx) (reset! nil))
                   (if (:error r) (tool-error argv r) {:stored (:out r)}))))})])))
