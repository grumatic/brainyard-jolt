;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.dev.handover-candidates-spike
  "Do the sessions proposed for a handover hold the one the person named?
  (byj-yy5m.3, RFC-031 \"A handover that names no session\".) Every recorded
  `session$send` to another project's session is a case whose answer is known.

      jolt -A:dev -m brainyard.dev.handover-candidates-spike      # offline, no model
      jolt -A:dev -m brainyard.dev.handover-candidates-spike 1    # and N runs of each condition
      jolt -A:dev -m brainyard.dev.handover-candidates-spike closed [N]   # with a closed list to ask for (byj-yy5m.5)

  A case is a send that was accepted, to another project; a send by the same
  session to the same target within three turns is a follow-up, and left out.
  For each, `session$list :project \"*\"` is rebuilt as it stood at the send:
  the sessions with a turn before it and one after it (or a lock now), each
  with the recap, the last question and the age it had THEN. A topic is kept
  only as it is now, so rows have none: it would tell of later work. Goals are
  the profiles' of today. Session ids are taken out of every text.

  A model then judges by `session$list`'s own description, given the work as
  - :asked, the person's last three questions and nothing else (less than the
    session itself would know), or
  - :brief, the brief that was sent (more: it was written knowing the target),
  each over three kinds of row: :now, what `session$list` says; :mcp, that and
  the MCP servers the session had used by then; :past, that and its three
  recaps before the newest, cut short.

  `closed` splits the sessions of a case into the open and the closed: by the
  first list the sender read, where it read one, else as above. The model is
  given the open ones, says whether it would look at the closed ones, and is
  then given `channel/closed-rows` of them.

  It measures the judgement, not a whole turn. What is printed names cases by
  number and says nothing of what the conversations say; the details are in
  target/handover-candidates/results.edn. MODEL (sonnet) picks the model;
  six calls a case and run, on the claude CLI's subscription."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :as pp]
            [clojure.string :as str]
            [brainyard.channel :as channel]
            [brainyard.clock :as clock]
            [brainyard.history :as history]
            [brainyard.json :as json]
            [brainyard.llm :as llm]
            [brainyard.persist :as persist]
            [brainyard.profile :as profile]
            [brainyard.tool-words :as tool-words]
            [brainyard.trajectory :as trajectory]))

(def ^:private id-re #"\d{13}-[0-9a-f]{8}")

(defn- redact [s] (str/replace (str s) id-re "<session>"))

(defn- brief [k s]
  (let [s (str/trim (str/replace (redact s) #"\s+" " "))]
    (when-not (str/blank? s) (history/clip s (channel/about-chars k)))))

(defn sessions-on-disk
  "Every session of the home that has listened and has turns, of a project
  whose directory is still there; its records oldest first."
  []
  (vec (for [p (.listFiles (io/file (System/getProperty "user.home") ".brainyard" "projects"))
             :let [sd (io/file p "sessions")]
             :when (.isDirectory sd)
             s (.listFiles sd)
             :let [mf (io/file s "meta.edn")]
             :when (.isFile mf)
             :let [m (try (edn/read-string (slurp mf)) (catch Throwable _ nil))
                   dir (:project-dir m)]
             :when (and (:ask-socket-path m) dir (.isDirectory (io/file dir)))
             :let [rs (try (vec (sort-by :ts (trajectory/read-trajectories {:project-dir dir} (.getName s))))
                           (catch Throwable _ []))]
             :when (seq rs)]
         {:id (.getName s) :slug (.getName p) :dir dir :records rs
          :locked? (.exists (io/file s "lock.edn"))
          :snap (try (persist/read-session {:project-dir dir} (.getName s)) (catch Throwable _ nil))})))

(defn- own?
  "Did the person ask record `r`'s question, not a routine, the channel or a
  finished task?"
  [r]
  (not (or (:injected-by r) (str/starts-with? (str (:question r)) "[task-complete]"))))

(defn- calls [r] (for [it (:iterations r) c (:tools it)] c))

(defn- first-list
  "The first list of every project's live sessions that sender `s` read in the
  hour before `t`, as text; nil when it read none."
  [s t]
  (when-let [c (first (for [r (:records s) c (calls r)
                            :when (and (= "session$list" (:name c)) (= "*" (get-in c [:args :project]))
                                       (not (get-in c [:args :all]))
                                       (< (- t 3600000) (or (:started-at c) 0) t))]
                        c))]
    (str (:result c))))

(defn cases
  "The recorded handovers, oldest first (the namespace's docstring)."
  [all]
  (let [slug-of (into {} (map (juxt :id :slug) all))
        sends (sort-by :at
                       (for [s all r (:records s) c (calls r)
                             :let [to (get-in c [:args :session])
                                   listed (first-list s (:started-at c))]
                             :when (and (= "session$send" (:name c)) (not (:error? c)) (not (:failed? c))
                                        (slug-of to) (not= (:slug s) (slug-of to)))]
                         {:from s :to to :to-slug (slug-of to) :at (:started-at c) :turn (:turn r)
                          :brief (redact (get-in c [:args :question]))
                          :asked (->> (:records s)
                                      (filter #(<= (:ts %) (:ts r)))
                                      (filter own?)
                                      (take-last 3)
                                      (mapv #(redact (:question %))))
                          :first-ids (when listed (set (re-seq id-re listed)))
                          :first-listed (when listed (if (str/includes? listed to) :live :not-live))}))
        follow-up? (fn [c] (some #(and (= (:to %) (:to c)) (= (get-in % [:from :id]) (get-in c [:from :id]))
                                       (< (:at %) (:at c)) (<= (- (:turn c) (:turn %)) 3))
                                 sends))]
    (vec (map-indexed (fn [i c] (assoc c :n (inc i))) (remove follow-up? sends)))))

(defn- last-before [t s] (:ts (last (filter #(< (:ts %) t) (:records s)))))

(defn pool
  "The sessions case `c` could have gone to, newest first, each with the short
  id a row gives it."
  [all {:keys [from at]}]
  (->> all
       (remove #(= (:id from) (:id %)))
       (filter #(and (last-before at %) (or (:locked? %) (some (fn [r] (> (:ts r) at)) (:records %)))))
       (sort-by #(- (last-before at %)))
       (map-indexed (fn [i s] (assoc s :alias (str "s" (inc i)))))
       vec))

(defn- servers
  "The MCP servers the records `rs` called a tool of."
  [rs]
  (vec (sort (disj (set (keep #(second (re-find #"^mcp\$([^$]+)\$" (str (:name %)))) (mapcat calls rs)))
                   "servers" "restart" "auth"))))

(def earlier
  "How many recaps before the newest a :past row has, and the most characters of each."
  {:n 3 :chars 80})

(defn- row [t kind {:keys [slug dir records snap] :as s}]
  (let [before (filterv #(< (:ts %) t) records)
        ended (set (keep :turn before))
        ks (filter ended (keys (:recaps snap)))
        {:keys [recap next-step]} (when (seq ks) (get (:recaps snap) (apply max ks)))
        used (when (not= :now kind) (servers before))
        past (when (= :past kind)
               (vec (for [k (take (:n earlier) (rest (sort > ks)))]
                      (history/clip (str/trim (str/replace (redact (:recap (get (:recaps snap) k))) #"\s+" " "))
                                    (:chars earlier)))))]
    (cond-> {:session-id (:alias s) :live? (not (:closed? s)) :project {:slug slug :path dir}
             :last-question (brief :last-question (:question (last (filter own? before))))
             :updated (clock/ago (+ (System/currentTimeMillis) (- (last-before t s) t)))}
      recap (assoc :recap (brief :recap recap))
      next-step (assoc :next-step (brief :next-step next-step))
      (:leader snap) (assoc :leader true)
      (seq used) (assoc :mcp used)
      (seq past) (assoc :earlier past))))

(defn- listing [{:keys [at]} ps kind]
  {:goals (into {} (for [[slug dir] (distinct (map (juxt :slug :dir) ps))
                         :let [g (brief :goal (:goal (try (profile/read-profile dir) (catch Throwable _ nil))))]
                         :when g]
                     [slug g]))
   :count (count ps)
   :sessions (mapv #(row at kind %) ps)})

(def ^:private schema
  {:type "object"
   :properties {:candidates
                {:type "array" :maxItems 3
                 :items {:type "object"
                         :properties {:session {:type "string" :description "its :session-id; empty for a new session in the project"}
                                      :project {:type "string" :description "its project's :slug"}
                                      :reason {:type "string" :description "one line"}}
                         :required ["session" "project" "reason"]}}}
   :required ["candidates"]})

(defn messages [c ps input kind]
  [{:role "system"
    :content (str "You are a coding agent in a session of the project " (get-in c [:from :slug])
                  ". The person wants work of this conversation handed to another session, and which one is not known:"
                  " <session> stands where a session was named. Propose the candidates, best first, judging as the"
                  " description of session$list below says. Its result is given to you; you call no tool, and whether"
                  " a session is idle is not known.\n\nsession$list: " (tool-words/description "session$list")
                  (when (not= :now kind) " :mcp, the MCP servers the session has used; one without it has used none.")
                  (when (= :past kind) " :earlier, its recaps before the latest, newest first, cut short: the latest may be of a side errand, so judge what a session is for by these too."))}
   {:role "user"
    :content (str (case input
                    :asked (str "The person's last questions, oldest first:\n" (str/join "\n" (map #(str "- " %) (:asked c))))
                    :brief (str "The work, as a brief:\n" (:brief c)))
                  "\n\nsession$list :project \"*\" returned:\n" (pr-str (listing c ps kind)))}])

(defn- judge [lm c ps input kind]
  (let [r (try (llm/chat lm (messages c ps input kind) {:json-schema schema})
               (catch Throwable e {:error (ex-message e)}))
        found (when (:content r) (try (vec (take 3 (:candidates (json/read-str (:content r)))))
                                      (catch Throwable _ nil)))
        target (:alias (first (filter #(= (:to c) (:id %)) ps)))
        rank (some (fn [[i x]] (when (= target (str (:session x))) (inc i))) (map-indexed vector found))]
    {:case (:n c) :input input :row kind :target target :rank rank
     ;; a new session in the target's project, which the description prefers
     ;; to an old one on other work
     :new-there? (boolean (some #(and (str/blank? (str (:session %))) (= (:to-slug c) (:project %))) found))
     :project? (boolean (some #(= (:to-slug c) (:project %)) found))
     :candidates found :cost (get-in r [:usage :cost])
     :error (or (:error r) (when (empty? found) "no candidates"))}))

(defn- offline [cs pools]
  (println "cases:" (count cs))
  (doseq [c cs
          :let [ps (pools (:n c))
                at (some (fn [[i s]] (when (= (:to c) (:id s)) (inc i))) (map-indexed vector ps))
                target (first (filter #(= (:to c) (:id %)) ps))]]
    (println (format "  case %d: %2d sessions of %2d projects, %d in the target's; target %s by how recent; first list read: %s; target had used: %s; prompt %d/%d chars; list %d now, %d :past"
                     (:n c) (count ps) (count (set (map :slug ps)))
                     (count (filter #(= (:to-slug c) (:slug %)) ps))
                     (if at (str "no. " at) "NOT IN THE POOL")
                     (if-let [l (:first-listed c)] (name l) "none")
                     (pr-str (servers (filter #(< (:ts %) (:at c)) (:records target))))
                     (count (:content (second (messages c ps :asked :now))))
                     (count (:content (second (messages c ps :brief :past))))
                     (count (pr-str (listing c ps :now))) (count (pr-str (listing c ps :past)))))))

(defn- report [rows]
  (println "\ninput   row    runs  first  in three  or new there  its project  errors")
  (doseq [input [:asked :brief] kind [:now :mcp :past]
          :let [rs (filter #(and (= input (:input %)) (= kind (:row %))) rows)
                ok (remove :error rs)]]
    (println (format "%-7s %-5s  %4d  %5d  %8d  %12d  %11d  %6d" (name input) (name kind) (count ok)
                     (count (filter #(= 1 (:rank %)) ok)) (count (filter :rank ok))
                     (count (filter #(or (:rank %) (:new-there? %)) ok))
                     (count (filter :project? ok)) (- (count rs) (count ok)))))
  (println "cost:" (reduce + 0 (keep :cost rows))))

(defn- split-pool
  "The sessions of case `c` as `:open` and `:closed` (the namespace's
  docstring), newest first, and how many closed ones are left out, `:older`."
  [all {:keys [from at first-ids] :as c}]
  (let [before (->> all
                    (remove #(= (:id from) (:id %)))
                    (filter #(last-before at %))
                    (sort-by #(- (last-before at %))))
        open? (or first-ids (set (map :id (pool all c))))
        closed (remove #(open? (:id %)) before)
        named (fn [prefix ss] (vec (map-indexed (fn [i s] (assoc s :alias (str prefix (inc i)) :closed? (= "c" prefix))) ss)))]
    {:open (named "s" (filter #(open? (:id %)) before))
     :closed (named "c" (take channel/closed-rows closed))
     :older (max 0 (- (count closed) channel/closed-rows))}))

(def ^:private look-schema
  (-> schema
      (assoc-in [:properties :look_closed] {:type "boolean" :description "true to be given session$list with :closed before proposing"})
      (update :required conj "look_closed")))

(defn- judge-closed [lm c {:keys [open closed older]} input]
  (let [[sys user] (messages c open input :now)
        sys (update sys :content str " One exception to calling no tool: set look_closed to look once more with :closed; its result is then given to you, and the candidates of this answer are not read.")
        ask (fn [user schema]
              (let [r (try (llm/chat lm [sys user] {:json-schema schema}) (catch Throwable e {:error (ex-message e)}))]
                (assoc r :json (when (:content r) (try (json/read-str (:content r)) (catch Throwable _ nil))))))
        one (ask user look-schema)
        looked? (boolean (:look_closed (:json one)))
        two (when looked?
              (ask (update user :content str "\n\nsession$list :project \"*\" :closed true returned:\n"
                           (pr-str (assoc (listing c closed :now) :older older)))
                   schema))
        found (vec (take 3 (:candidates (:json (or two one)))))
        target (:alias (first (filter #(= (:to c) (:id %)) (concat open closed))))]
    {:case (:n c) :input input :target target :looked? looked?
     :rank (some (fn [[i x]] (when (and target (= target (str (:session x)))) (inc i))) (map-indexed vector found))
     :closed-proposed (count (filter #(str/starts-with? (str (:session %)) "c") found))
     :candidates found :cost (reduce + 0 (keep #(get-in % [:usage :cost]) [one two]))
     :error (or (:error one) (:error two) (when (empty? found) "no candidates"))}))

(defn- closed-main [n]
  (let [all (sessions-on-disk)
        cs (cases all)
        splits (into {} (map (juxt :n #(split-pool all %)) cs))
        out "target/handover-candidates/closed.edn"]
    (doseq [c cs :let [{:keys [open closed older]} (splits (:n c))
                       at (fn [ss] (some (fn [[i s]] (when (= (:to c) (:id s)) (inc i))) (map-indexed vector ss)))]]
      (println (format "  case %d: first list read: %s; %d open, %d closed and %d older; target %s; closed list %d chars"
                       (:n c) (if-let [l (:first-listed c)] (name l) "none") (count open) (count closed) older
                       (cond (at open) (str "open, no. " (at open)) (at closed) (str "closed, no. " (at closed)) :else "IN NEITHER")
                       (count (pr-str (listing c closed :now))))))
    (when (pos? n)
      (io/make-parents out)
      (let [lm (llm/create-lm :claude-code #(System/getenv %) {:model (or (System/getenv "MODEL") "sonnet")})
            rows (reduce (fn [acc [i c input]]
                           (let [r (assoc (judge-closed lm c (splits (:n c)) input) :run i)
                                 acc (conj acc r)]
                             (println (format "  run %d case %d %-5s target %s looked %s: %s; %d closed proposed%s" i (:n c) (name input) (:target r) (:looked? r)
                                              (if (:rank r) (str "no. " (:rank r)) "missed") (:closed-proposed r)
                                              (if (:error r) (str "  ERROR " (:error r)) "")))
                             (flush)
                             (spit out (with-out-str (pp/pprint acc)))
                             acc))
                         []
                         (for [i (range 1 (inc n)) c cs input [:asked :brief]] [i c input]))]
        (println "in three:" (count (filter :rank rows)) "of" (count rows) "cost:" (reduce + 0 (keep :cost rows)))))
    (shutdown-agents)
    (System/exit 0)))

(defn -main [& [n runs]]
  (when (= "closed" n) (closed-main (or (some-> runs parse-long) 0)))
  (let [n (or (some-> n parse-long) 0)
        all (sessions-on-disk)
        cs (cases all)
        pools (into {} (map (juxt :n #(pool all %)) cs))
        out "target/handover-candidates/results.edn"]
    (offline cs pools)
    (when (pos? n)
      (io/make-parents out)
      (let [lm (llm/create-lm :claude-code #(System/getenv %) {:model (or (System/getenv "MODEL") "sonnet")})
            rows (reduce (fn [acc [i c input kind]]
                           (let [r (assoc (judge lm c (pools (:n c)) input kind) :run i)
                                 acc (conj acc r)]
                             (println (format "  run %d case %d %-5s row %-5s target %s project %s%s" i (:n c) (name input) (name kind)
                                              (if (:rank r) (str "no. " (:rank r)) "missed") (:project? r)
                                              (if (:error r) (str "  ERROR " (:error r)) "")))
                             (flush)
                             ;; as it goes: a usage limit part way keeps what was paid for
                             (spit out (with-out-str (pp/pprint acc)))
                             acc))
                         []
                         (for [i (range 1 (inc n)) c cs input [:asked :brief] kind [:now :mcp :past]] [i c input kind]))]
        (report rows)))
    (shutdown-agents)
    (System/exit 0)))
