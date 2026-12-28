;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.schedule
  "Prompts set to a time: a cron, a moment, or a delay (byj-gly.325) —
  brainyard's `agent/common/schedule.clj`, its names and its store
  (`~/.brainyard/projects/<slug>/schedule/<id>/spec.edn`, `:id :title :prompt :cron
  :fire-at :enabled :next-fire :last-run :last-status :created`).

  Where it differs (divergence `schedule-fires-into-the-session`): brainyard
  runs a due job as a separate agent run on a daemon thread and writes its
  answer to a file. Here a job is a turn of the session that made it
  (`:session`) — the prompt typed as if by the person, between turns, as
  Claude Code's `/loop` and its cron tasks are: a front end asks
  `ready-turn!` when it is idle, beside a parked turn's wakeup. So a job runs
  only while its session is open, and a recurring one expires after
  `recurring-ttl-ms` (Claude Code's seven days) unless told otherwise.

  Cron is five fields, in local time. jolt's java.time knows only UTC
  (provenance P-10), so the local offset is the OS's, as `brainyard.clock`
  keeps it — asked again every few minutes, so a daylight-saving change is
  noticed within them (byj-gly.382)."
  (:require [brainyard.tool-words :as tool-words]
            [brainyard.words :as words]
            [brainyard.projects :as projects]
            [brainyard.teams :as teams]
            [clojure.edn :as edn]
            [brainyard.clock :as clock]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.effect :as fx]
            [brainyard.flock :as flock]
            [clojure.set]))

(def recurring-ttl-ms
  "How long a recurring job lives unless told otherwise: Claude Code's seven days."
  (* 7 24 3600 1000))

;; --- cron: min hour day-of-month month day-of-week ---------------------------------------------

(def ^:private bounds [[0 59] [0 23] [1 31] [1 12] [0 6]])

(defn- parse-part
  "One comma-separated part of a field: `*`, `n`, `a-b`, with an optional `/step`."
  [part lo hi]
  (let [[range-s step-s] (str/split part #"/" 2)
        step (if step-s (parse-long step-s) 1)
        [a b] (cond (= "*" range-s) [lo hi]
                    (str/includes? range-s "-") (mapv parse-long (str/split range-s #"-" 2))
                    :else (let [n (parse-long range-s)] [n (if step-s hi n)]))]
    (when (and a b step (pos? step) (<= lo a b hi))
      (set (range a (inc b) step)))))

(defn parse-cron
  "A 5-field cron as five sets of allowed values, or nil when it is not one. A
  day-of-week 7 is Sunday, as 0."
  [s]
  (let [fields (str/split (str/trim (str s)) #"\s+")]
    (when (= 5 (count fields))
      (let [sets (map (fn [f [lo hi]]
                        (let [hi (if (= [0 6] [lo hi]) 7 hi)
                              parts (map #(parse-part % lo hi) (str/split f #","))]
                          (when (every? some? parts) (apply clojure.set/union parts))))
                      fields bounds)]
        (when (every? seq sets)
          (let [[m h dom mon dow] (vec sets)]
            {:minute m :hour h :dom dom :month mon
             :dow (cond-> dow (contains? dow 7) (-> (disj 7) (conj 0)))
             :dom-any? (= "*" (nth fields 2)) :dow-any? (= "*" (nth fields 4))}))))))

(defn- local-offset-s [] (or (clock/offset-seconds) 0))

(defn- civil
  "Days since 1970-01-01 as `[year month day]` — Hinnant's civil_from_days:
  jolt's java.time has no ZoneOffset to do it with."
  [days]
  (let [z (+ days 719468)
        era (quot (if (>= z 0) z (- z 146096)) 146097)
        doe (- z (* era 146097))
        yoe (quot (- doe (quot doe 1460) (- (quot doe 36524)) (quot doe 146096)) 365)
        y (+ yoe (* era 400))
        doy (- doe (- (+ (* 365 yoe) (quot yoe 4)) (quot yoe 100)))
        mp (quot (+ (* 5 doy) 2) 153)
        d (inc (- doy (quot (+ (* 153 mp) 2) 5)))
        m (if (< mp 10) (+ mp 3) (- mp 9))]
    [(if (<= m 2) (inc y) y) m d]))

(defn- local-fields
  "`ms` as local `{:minute :hour :dom :month :dow}`, at `offset-s` from UTC
  (Sunday 0)."
  [ms offset-s]
  (let [secs (+ (Math/floorDiv (long ms) 1000) offset-s)
        days (Math/floorDiv secs 86400)
        sod (- secs (* days 86400))
        [_ month dom] (civil days)]
    {:minute (quot (mod sod 3600) 60) :hour (quot sod 3600) :dom dom :month month
     ;; 1970-01-01 was a Thursday
     :dow (mod (+ days 4) 7)}))

(defn matches?
  "Does local minute `ms` match `cron`? Day of month and day of week are
  either one, as cron's are, when both are restricted."
  [cron ms & [offset-s]]
  (let [{:keys [minute hour dom month dow]} (local-fields ms (or offset-s (local-offset-s)))
        day? (cond (and (:dom-any? cron) (:dow-any? cron)) true
                   (:dom-any? cron) (contains? (:dow cron) dow)
                   (:dow-any? cron) (contains? (:dom cron) dom)
                   :else (or (contains? (:dom cron) dom) (contains? (:dow cron) dow)))]
    (and (contains? (:minute cron) minute) (contains? (:hour cron) hour)
         (contains? (:month cron) month) day?)))

(defn next-fire-after
  "The first whole minute after `ms` that `cron` matches, within a year and a
  day, or nil."
  [cron ms & [offset-s]]
  (let [start (* 60000 (inc (quot ms 60000)))]
    (loop [t start n 0]
      (cond (> n (* 366 24 60)) nil
            (matches? cron t offset-s) t
            :else (recur (+ t 60000) (inc n))))))

;; --- an interval as a cron: Claude Code's /loop -----------------------------------------------

(defn interval->cron
  "`5m`, `2h`, `1d`, `30s` as `{:cron :every-text :rounded}` — Claude Code's
  /loop rules: seconds round up to a minute; minutes that do not divide 60, and
  hours that do not divide 24, round to the nearest that does, and say so.
  nil when it is not an interval."
  [s]
  (when-let [[_ n u] (re-matches #"(\d+)([smhd])" (str/trim (str s)))]
    (let [n (parse-long n)
          nearest (fn [x opts] (apply min-key #(Math/abs (- % x)) opts))
          mins (case u "s" (max 1 (long (Math/ceil (/ n 60.0)))) "m" n "h" (* 60 n) "d" (* 1440 n))]
      (when (pos? n)
        (cond
          (< mins 60) (let [m (nearest mins [1 2 3 4 5 6 10 12 15 20 30])]
                        {:cron (if (= 1 m) "* * * * *" (str "*/" m " * * * *")) :every-text (str m " min")
                         :rounded (when (not= m mins) (str s " → " m "m"))})
          (< mins 1440) (let [h (nearest (quot (+ mins 30) 60) [1 2 3 4 6 8 12])]
                          {:cron (if (= 1 h) "0 * * * *" (str "0 */" h " * * *")) :every-text (str h " h")
                           :rounded (when (not= (* 60 h) mins) (str s " → " h "h"))})
          :else (let [d (max 1 (quot mins 1440))]
                  {:cron (if (= 1 d) "0 0 * * *" (str "0 0 */" d " * *")) :every-text (str d " d")
                   :rounded (when (not= (* 1440 d) mins) (str s " → " d "d"))}))))))

(defn delay-ms
  "`20m`, `90s`, `2h` or a number of ms as ms, or nil."
  [x]
  (cond (number? x) (long x)
        :else (when-let [[_ n u] (re-matches #"(\d+)\s*([smhd]?)" (str/trim (str x)))]
                (* (parse-long n) (case u "s" 1000 "m" 60000 "h" 3600000 "d" 86400000 "" 1)))))

;; --- the store, brainyard's layout ---------------------------------------------------------------

(defn root [project] (projects/runtime-path project "schedule"))
(defn- spec-file [project id] (io/file (root project) (str id) "spec.edn"))
(def ^:private id-re #"^[a-z0-9][a-z0-9-]*$")
(defn valid-id? [id] (boolean (and (string? id) (re-matches id-re id))))

(def ^:private lock-wait-ms
  "How long a change waits for another's, which takes milliseconds: past it,
  whoever holds the store is stopped, and the change fails rather than hang."
  2000)

(defn- with-store
  "`(f)` with `project`'s store held: no other change to it, by a thread here
  or by another process (`byj schedule` beside a session), runs meanwhile
  (`flock/holding`, on `.lock` in the store). Not re-entrant: `f` calls
  nothing that takes it again, and nothing slow."
  [project f]
  (flock/holding (io/file (root project) ".lock") lock-wait-ms
                 "the project's schedules are held by another process" f))

(defn- write-held!
  "Write `spec` whole, through a temporary file, the store held."
  [project {:keys [id] :as spec}]
  (let [f (spec-file project id)
        tmp (io/file (.getParentFile f) "spec.edn.tmp")]
    (io/make-parents f)
    (spit tmp (pr-str spec))
    (.renameTo tmp f)
    spec))

(defn- remove-held!
  "Delete job `id`, the store held. True when there was one."
  [project id]
  (let [d (io/file (root project) id)]
    (when (.isDirectory d)
      (doseq [f (reverse (file-seq d))] (.delete ^java.io.File f))
      true)))

(defn write-spec!
  "Write `spec` (with an `:id`) whole, whatever is there: a new job. One that
  is there already is changed with `change!`."
  [project {:keys [id] :as spec}]
  (when-not (valid-id? id) (throw (ex-info (str "invalid schedule id: " (pr-str id)) {:id id})))
  (with-store project #(write-held! project spec)))

(defn read-spec [project id]
  (let [f (spec-file project id)]
    (when (.isFile f)
      (let [s (try (edn/read-string (slurp f)) (catch Throwable _ nil))]
        (when (map? s) s)))))

(defn specs
  "Every job of `project`, oldest first."
  [project]
  (->> (or (.listFiles (root project)) [])
       (filter #(.isDirectory ^java.io.File %))
       (keep #(read-spec project (.getName ^java.io.File %)))
       (sort-by :created)
       vec))

(defn remove! [project id]
  (when (and (valid-id? id) (.isDirectory (io/file (root project) id)))
    (with-store project #(remove-held! project id))))

(defn- change!
  "Change job `id`, read and written with the store held, so a change or a
  removal made meanwhile is neither lost nor undone (byj-r0ke, provenance
  P-71). `f` is given the job as it is now and returns `[to answer]`: `to` the
  spec to write, `:remove` to remove the job, or nil to leave it. The answer;
  nil when there is no such job, `f` then not called."
  [project id f]
  ;; asked first without the lock: a project with no jobs gets no store
  (when (and (valid-id? id) (read-spec project id))
    (with-store project
      (fn []
        (when-let [s (read-spec project id)]
          (let [[to answer] (f s)]
            (cond (= :remove to) (remove-held! project id)
                  to (write-held! project to))
            answer))))))

(defn- no-schedule [id] {:error (str "no schedule '" id "'")})

(defn- gen-id [title now]
  (let [slug (-> (str (or (not-empty (str title)) "job")) str/lower-case
                 (str/replace #"[^a-z0-9]+" "-") (str/replace #"(^-+|-+$)" ""))
        slug (if (str/blank? slug) "job" slug)]
    (str (subs slug 0 (min 24 (count slug))) "-" now)))

(def report-modes
  "What a job's turn does with its answer when it ends (byj-6psj.5): kept in
  the session (`:quiet`), put into the session's leader as a turn from it
  (`:leader`), or a note for the leader's people (`:note`)."
  #{:quiet :leader :note})

(defn- limits-error
  "Why a job's `:report`, `:max-runs-per-day` or `:max-usd-per-day` is not
  one, or nil."
  [{:keys [report max-runs-per-day max-usd-per-day]}]
  (cond
    (and (some? report) (not (report-modes (keyword (str (if (keyword? report) (name report) report))))))
    (str "invalid :report '" (if (keyword? report) (name report) report) "' — quiet, leader or note")
    (and (some? max-runs-per-day) (not (and (integer? max-runs-per-day) (pos? max-runs-per-day))))
    (str "invalid :max-runs-per-day " (pr-str max-runs-per-day) " — a whole number above 0")
    (and (some? max-usd-per-day) (not (and (number? max-usd-per-day) (pos? max-usd-per-day))))
    (str "invalid :max-usd-per-day " (pr-str max-usd-per-day) " — a number of dollars above 0")))

(defn- with-limits
  "`spec` with `opts`' report mode and daily caps, when given."
  [spec {:keys [report max-runs-per-day max-usd-per-day]}]
  (let [mode (some-> report (#(if (keyword? %) % (keyword (str %)))))]
    (cond-> spec
      (and mode (not= :quiet mode)) (assoc :report mode)
      max-runs-per-day (assoc :max-runs-per-day max-runs-per-day)
      max-usd-per-day (assoc :max-usd-per-day max-usd-per-day))))

(defn add!
  "A job of session `session` in `project`: `:prompt`, and `:cron` (a
  recurring one), or `:at` (epoch ms) or `:in` (a delay: `20m`, ms) for a
  one-shot. A recurring job expires after `recurring-ttl-ms` unless
  `:expires? false`. `:report` says what its turn's answer becomes
  (`report-modes`), `:max-runs-per-day` and `:max-usd-per-day` cap a
  recurring one's local day (byj-6psj.5, .6). The spec, or `{:error}`."
  [project {:keys [prompt cron at in title session expires?] :as opts} & [now]]
  (let [now (or now (System/currentTimeMillis))
        parsed (when-not (str/blank? (str cron)) (parse-cron cron))
        wait (when (some? in) (delay-ms in))]
    (cond
      (str/blank? (str prompt)) {:error ":prompt is required"}
      (limits-error opts) {:error (limits-error opts)}
      (and (str/blank? (str cron)) (nil? at) (nil? in)) {:error (tool-words/says "schedule/add!")}
      (and (not (str/blank? (str cron))) (nil? parsed))
      {:error (str "invalid :cron '" cron "' — five fields: minute hour day-of-month month day-of-week")}
      (and (some? in) (not (and wait (pos? wait)))) {:error (str "invalid :in '" in "' — a delay like 90s, 20m, 2h, or ms")}
      (and (some? at) (not (number? at))) {:error (str "invalid :at '" at "' — epoch ms, or give :in a delay like 20m")}
      :else
      (let [nxt (cond parsed (next-fire-after parsed now) at (long at) :else (+ now wait))
            spec (cond-> {:id (gen-id (or title prompt) now)
                          :title (or (not-empty (str title)) (subs (str prompt) 0 (min 80 (count (str prompt)))))
                          :prompt (str prompt) :enabled true :next-fire nxt
                          :last-run nil :last-status nil :created now}
                   parsed (assoc :cron (str/trim (str cron)))
                   (not parsed) (assoc :fire-at nxt)
                   session (assoc :session (str session))
                   (and parsed (not (false? expires?))) (assoc :expires-at (+ now recurring-ttl-ms)))]
        (write-spec! project (with-limits spec opts))))))

(defn set-enabled!
  "Enable or disable job `id`, its next fire worked out again when enabled."
  [project id on? & [now]]
  (or (change! project id
               (fn [s]
                 (let [now (or now (System/currentTimeMillis))
                       s' (cond-> (assoc s :enabled on?)
                            (and on? (:cron s)) (assoc :next-fire (some-> (parse-cron (:cron s)) (next-fire-after now))))]
                   [s' s'])))
      (no-schedule id)))

(defn run-now!
  "Make job `id` due now: it is the session's next turn when the session is
  idle. Its schedule after that is unchanged."
  [project id & [now]]
  (or (change! project id
               (fn [s]
                 (let [s' (assoc s :enabled true :run-now true
                                 :next-fire (or (:next-fire s) (or now (System/currentTimeMillis))))]
                   [s' s'])))
      (no-schedule id)))

(defn update!
  "Job `id` changed in place (byj-p5x0): its `:prompt`, `:cron` (its next fire worked out again), `:title`,
  `:report` (`:quiet` takes it off) and `:max-runs-per-day`; a watch's `:cmd`, `:every` and `:note`. What a change
  does not name stays. The spec, or `{:error}`."
  [project id {:keys [prompt cron title report max-runs-per-day cmd every note] :as changes} & [now]]
  (or (change! project id
       (fn [s]
         (let [now (or now (System/currentTimeMillis))
               watch? (= :watch (:kind s))
               parsed (when-not (str/blank? (str cron)) (parse-cron cron))
               mode (some-> report (#(if (keyword? %) % (keyword (str %)))))
               error (cond
                       (limits-error changes) (limits-error changes)
                       (and (not (str/blank? (str cron))) (nil? parsed))
                       (str "invalid :cron '" cron "' — five fields: minute hour day-of-month month day-of-week")
                       (and watch? (not (str/blank? (str prompt)))) "a watch has no prompt: change its :cmd, :every or :note"
                       (and (not watch?) (or cmd every note)) "only a watch has a :cmd, an :every or a :note"
                       (and (some? every) (not (pos? (or (delay-ms every) 0)))) (str "invalid :every '" every "' — 30s, 5m, 1h"))]
           (if error
             [nil {:error error}]
             (let [s' (cond-> s
                        (not (str/blank? (str prompt))) (assoc :prompt (str prompt))
                        (not (str/blank? (str title))) (assoc :title (str title))
                        parsed (-> (assoc :cron (str/trim (str cron)) :next-fire (next-fire-after parsed now)) (dissoc :fire-at))
                        (not (str/blank? (str cmd))) (assoc :probe {:type :shell :cmd (str cmd)} :last-observation nil)
                        (some? every) (assoc :every (max 5000 (delay-ms every)))
                        (some? note) (assoc :note (str note))
                        (= :quiet mode) (dissoc :report)
                        (and mode (not= :quiet mode)) (assoc :report mode)
                        max-runs-per-day (assoc :max-runs-per-day max-runs-per-day))]
               [s' s'])))))
      (no-schedule id)))

(defn- mine? [s session] (or (nil? (:session s)) (nil? session) (= (str session) (:session s))))

;; --- which job a turn is, and its day (byj-6psj.5, byj-6psj.6) -----------------------------

(defonce ^:private fired
  ;; [project session] → the job whose prompt that session's next turn is:
  ;; set where ready-turn! hands it over, taken at that turn's end
  (atom {}))

(defn- fire! [project session s]
  (swap! fired assoc [(str project) (some-> session str)] (select-keys s [:id :title :prompt :pending :report])))

(defn take-fired!
  "The job (`{:id :title :report …}`) whose prompt the turn of `session` that
  just ended was, taken — `ready-turn!` set it as it handed the prompt over;
  nil for a turn no job started. With `question`, the turn's, a job whose
  prompt it is not is no answer: a job handed over that ran no turn (a
  command) is not the next turn's."
  [project session & [question]]
  (let [k [(str project) (some-> session str)]
        [old] (swap-vals! fired dissoc k)
        job (get old k)
        said (str/trim (str (or (:pending job) (:prompt job))))]
    (when (and job (or (nil? question) (= said (str/trim (str question)))))
      (dissoc job :pending :prompt))))

(defn fired?
  "Is `question` the prompt of a job `ready-turn!` handed `session` and no turn
  has taken yet: a turn a time started, not the person (byj-2sk7)? Leaves the
  job for `take-fired!`."
  [project session question]
  (let [job (get @fired [(str project) (some-> session str)])
        said (str/trim (str (or (:pending job) (:prompt job))))]
    (boolean (and job (= said (str/trim (str question)))))))

(defn local-day
  "The local calendar day of `ms`, as \"YYYY-MM-DD\": what a job's daily cap
  counts in, at the offset a cron is read in (byj-6psj.6)."
  [ms]
  (let [days (Math/floorDiv (+ (Math/floorDiv (long ms) 1000) (local-offset-s)) 86400)
        [y m d] (civil days)]
    (format "%04d-%02d-%02d" y m d)))

(defn- today
  "Job `s` with its counters for `now`'s local day, set again on a new one."
  [s now]
  (let [day (local-day now)]
    (if (= day (:day s)) s (assoc s :day day :runs-today 0 :usd-today 0))))

(defn capped?
  "Has job `s` used its day's runs (`:max-runs-per-day`) or spend
  (`:max-usd-per-day`)? Its counters are for the day it last counted in:
  `today` sets them again on a new one."
  [s]
  (boolean (or (and (:max-runs-per-day s) (>= (or (:runs-today s) 0) (:max-runs-per-day s)))
               (and (:max-usd-per-day s) (>= (double (or (:usd-today s) 0)) (double (:max-usd-per-day s)))))))

(defn spent!
  "Count `cost` (dollars) against job `id`'s day, as the turn it started
  ended (byj-6psj.6): what `:max-usd-per-day` holds it to. A one-shot is gone
  by then, and so not counted."
  [project id cost & [now]]
  (when (and id (number? cost) (pos? cost))
    (change! project id
             (fn [s]
               (let [s' (update (today s (or now (System/currentTimeMillis))) :usd-today
                                #(+ (double (or % 0)) (double cost)))]
                 [s' s'])))))

(declare fill)

(defn- report-templates
  "`prompts/routine-report.edn`, as the project's overlay has it."
  []
  (words/edn-map "prompts/routine-report.edn"))

(defn report-text
  "What job `job`'s answer becomes for the leader (byj-6psj.5): as a turn
  (`:leader`) or a note (`:note`), naming the routine and `member`
  (`prompts/routine-report.edn`)."
  [mode job member answer]
  (fill (get (report-templates) mode "") {:member member :title (or (:title job) (:id job)) :answer answer}))

(defn due?
  [s now]
  (and (:enabled s) (or (:run-now s) (and (number? (:next-fire s)) (<= (:next-fire s) now)))))

(declare watch-due!)

(defn- ready-job!
  "The first due prompt job of `session` (not a watch), advanced or removed,
  and kept as the job its next turn is (`take-fired!`). A recurring one past
  its day's cap does not fire: it says `:capped` and waits for its next
  minute, counting again on a new local day (byj-6psj.6)."
  [project session now]
  ;; the one due longest first: a run-now, then the earliest fire
  (loop [due (sort-by (juxt #(if (:run-now %) 0 1) #(or (:next-fire %) 0) #(or (:created %) 0))
                      (filter #(and (not= :watch (:kind %)) (mine? % session) (due? % now)) (specs project)))]
    (when-let [{:keys [id]} (first due)]
      (if-let [s (change! project id
                          (fn [s]
                            ;; due still: not disabled, nor fired by another session, since it was listed
                            (when (due? s now)
                              (let [s (if (:cron s) (today s now) s)
                                    next-minute #(some-> (parse-cron (:cron s)) (next-fire-after now))]
                                (cond
                                  (not (:cron s)) [:remove s]
                                  (capped? s) [(-> s (dissoc :run-now) (assoc :last-status :capped :next-fire (next-minute))) nil]
                                  :else [(-> s (dissoc :run-now)
                                             (assoc :last-run now :last-status :fired
                                                    :runs-today (inc (or (:runs-today s) 0))
                                                    :next-fire (if (:run-now s) (:next-fire s) (next-minute))))
                                         s])))))]
        (do (fire! project session s)
            (:prompt s))
        (recur (rest due))))))

(defn ready-turn!
  "The turn to run next for `session` in `project`, at `now` — or nil. A front
  end asks this while it waits for input, as it asks for a parked turn's
  wakeup. First a watch that fired (what it saw is news), then the due prompt
  job (`ready-job!`). Due watches are probed in the background (`run-bg`),
  never here: the TUI asks from its drawing thread. Anything past
  `:expires-at` is removed instead."
  [project session & [now run-bg]]
  (let [now (or now (System/currentTimeMillis))
        run-bg (or run-bg #(fx/run-detached (fx/task-of %) :watch-probe))]
    ;; asked again, the session is waiting: a job handed over that ran no turn
    ;; (a command) is no later turn's (byj-6psj.5)
    (swap! fired dissoc [(str project) (some-> session str)])
    (doseq [s (specs project) :when (and (:expires-at s) (> now (:expires-at s)) (mine? s session))]
      (remove! project (:id s)))
    ;; a watch that fired is told first: what it saw is news (byj-gly.331) —
    ;; but one past its day's cap is dropped, saying :capped (byj-6psj.6)
    (or (some (fn [{:keys [id]}]
                (when-let [w (change! project id
                                      (fn [w]
                                        (when (:pending w)
                                          (let [w (today w now)]
                                            (cond
                                              (capped? w) [(-> w (dissoc :pending) (assoc :last-status :capped)) nil]
                                              (:once w) [:remove w]
                                              :else [(-> w (dissoc :pending) (update :runs-today #(inc (or % 0)))) w])))))]
                  (fire! project session w)
                  (:pending w)))
              (filter #(and (= :watch (:kind %)) (mine? % session) (:pending %)) (specs project)))
        (do (watch-due! project session now run-bg)
            (ready-job! project session now)))))

;; --- watches: brainyard's watch$add, firing a turn (byj-gly.331) ------------------------------

(def watch-ttl-ms
  "How long a watch lives unless `:for` says: a day."
  (* 24 3600 1000))

(def probe-timeout-ms 20000)

(defn probe!
  "Look once: a `:shell` probe runs `:cmd` (bash -c, in the project; brainyard's
  is `bash -lc`) -- the shell the command gate reads a line as -- and keeps
  its exit and its trimmed output; a `:file` probe, the file's modification
  time. `{:value :exit}` or `{:error}`. Blocks up to `probe-timeout-ms`."
  [project {:keys [type cmd path]}]
  (case (keyword (or type :shell))
    :shell (let [r (fx/run!! (fx/process-task {:dir (str project) :out :string :err :string :in "" :env (fx/tool-shell-env nil)} "bash" "-c" (str cmd))
                             probe-timeout-ms)]
             (cond (:timeout r) {:error (str "no answer in " (quot probe-timeout-ms 1000) " s")}
                   (:err r) {:error (str (ex-message (:err r)))}
                   :else (let [o (str/trim (str (get-in r [:ok :out])))]
                           {:value (subs o (max 0 (- (count o) 4000))) :exit (get-in r [:ok :exit])})))
    :file (let [f (io/file (str path))
                f (if (.isAbsolute f) f (io/file (str project) (str path)))]
            (if (.exists f) {:value (str (.lastModified f)) :exit 0} {:value nil :exit 1}))
    {:error (str "unknown probe type: " (pr-str type))}))

(defn- as-num [v] (when (some? v) (let [s (str v)] (or (parse-long s) (parse-double s)))))

(defn predicate-met?
  "Should a watch fire, `obs` the fresh observation and `prev` the last —
  brainyard's ops: `:changed` (the default), `:matches` (`:re`), `:zero-exit`,
  `:nonzero-exit`, `:increased`, `:threshold` (`:cmp` `:value`). A first
  observation is the baseline for `:changed` and `:increased`: brainyard's
  fired on it, so a watch for a change fired at once."
  [when-spec prev obs]
  (let [op (keyword (or (:op when-spec) :changed))
        v (:value obs) pv (:value prev)]
    (case op
      :changed (and (some? prev) (not= v pv))
      :zero-exit (zero? (or (:exit obs) 1))
      :nonzero-exit (not (zero? (or (:exit obs) 0)))
      :matches (boolean (and v (:re when-spec) (re-find (re-pattern (str (:re when-spec))) v)))
      :increased (let [n (as-num v) p (as-num pv)] (boolean (and n p (> n p))))
      :threshold (let [n (as-num v) t (as-num (:value when-spec))]
                   (boolean (and n t (case (keyword (or (:cmp when-spec) :gt))
                                       :gt (> n t) :ge (>= n t) :lt (< n t) :le (<= n t) :eq (== n t) false))))
      false)))

(defn- watch-templates
  "`prompts/watch.edn`, as the project's overlay has it (byj-8wu)."
  []
  (words/edn-map "prompts/watch.edn"))

(defn- fill [t m] (reduce-kv (fn [t k v] (str/replace t (str "{" (name k) "}") (str v))) t m))

(defn- why-text [{:keys [op re cmp value]}]
  (case (keyword (or op :changed))
    :changed "what it saw changed" :matches (str "it matched /" re "/")
    :zero-exit "it exited 0" :nonzero-exit "it exited non-zero" :increased "the number rose"
    :threshold (str "the number is " (name (or cmp :gt)) " " value) (str op)))

(defn fired-text
  "The turn a watch that fired wakes its session with (`prompts/watch.edn`);
  `asked?`, run now though its condition did not hold (byj-6psj.15)."
  [{:keys [id title probe note once] :as spec} obs & [asked?]]
  (let [t (watch-templates)
        seen (let [v (str (:value obs))] (if (> (count v) 1500) (str "…" (subs v (- (count v) 1500))) v))]
    (fill (:fired t) {:id id :title (or title id) :why (if asked? "it was run now" (why-text (:when spec)))
                      :probe (if (= :file (keyword (or (:type probe) :shell))) (str "file " (:path probe)) (str "$ " (:cmd probe)))
                      :seen (if (str/blank? seen) "(nothing)" (str seen (when (some? (:exit obs)) (str "  [exit " (:exit obs) "]"))))
                      :note (if (str/blank? (str note)) "" (str "\nYour note: " note))
                      :after (fill (if (false? once) (:again t) (:once t)) {:id id})})))

(def ^:private watch-ops #{:changed :matches :zero-exit :nonzero-exit :increased :threshold})

(defn- when-error
  "Why a watch's `:when` could never hold, or nil (byj-1v78.93). One that read
  as a watch and never fired looked like a thing still waited for."
  [{:keys [op re cmp value]}]
  (let [op (keyword (or op :changed))]
    (cond
      (not (watch-ops op)) (str "unknown :when '" (name op) "' — one of " (str/join ", " (sort (map name watch-ops))))
      (and (= :matches op) (str/blank? (str re))) ":matches needs :re"
      (= :matches op) (try (re-pattern (str re)) nil
                           (catch Throwable _ (str "invalid :re '" re "' — not a regular expression")))
      (and (= :threshold op) (nil? (as-num value))) (str ":threshold needs a number in :value, not " (pr-str value))
      (and (= :threshold op) (some? cmp) (not (#{:gt :ge :lt :le :eq} (keyword cmp))))
      (str "unknown :cmp '" (name cmp) "' — one of gt, ge, lt, le, eq"))))

(defn- delay-error
  "Why `v`, given for `k`, is no length of time, or nil."
  [k v]
  (when (and (some? v) (not (str/blank? (str v))) (not (pos? (or (delay-ms v) 0))))
    (str "invalid " k " '" v "' — 30s, 5m, 1h")))

(defn add-watch!
  "A watch of session `session`: a `:cmd` run, or a `:path` looked at, every
  `:every` (\"30s\", default 30 s, at least 5 s) or on `:cron`, firing when
  `:when` holds (`{:op …}`, default `:changed`). `:once` (default true) stops
  it after it fires; it lives `:for` (default a day), or with `:expires? false`
  and no `:for` until it is removed (one a person sets, byj-6psj.2). The spec,
  or `{:error}`."
  [project {:keys [cmd path every cron title note once for session expires?] :as opts} & [now]]
  (let [now (or now (System/currentTimeMillis))
        w (or (:when opts) {:op :changed})
        every-ms (when-not cron (max 5000 (or (delay-ms every) 30000)))
        parsed (when cron (parse-cron cron))
        life (or (delay-ms for) watch-ttl-ms)]
    (cond
      (and (str/blank? (str cmd)) (str/blank? (str path))) {:error (tool-words/says "schedule/add-watch!")}
      (and cron (nil? parsed)) {:error (str "invalid :cron '" cron "'")}
      (not (or (str/blank? (str cmd)) (str/blank? (str path)))) {:error "give :cmd or :path, not both"}
      (when-error w) {:error (when-error w)}
      (or (delay-error :every every) (delay-error :for for)) {:error (or (delay-error :every every) (delay-error :for for))}
      (limits-error opts) {:error (limits-error opts)}
      :else
      (write-spec! project
                   (with-limits
                    (cond-> {:id (gen-id (or title cmd path) now) :kind :watch
                            :title (or (not-empty (str title)) (str (or cmd path)))
                            :probe (if (str/blank? (str cmd)) {:type :file :path (str path)} {:type :shell :cmd (str cmd)})
                            :when (update w :op #(keyword (or % :changed)))
                            :enabled true :once (not (false? once))
                            :next-fire (if parsed (next-fire-after parsed now) now)
                            :created now
                            :last-run nil :last-status nil :last-observation nil}
                     (or (some? for) (not (false? expires?))) (assoc :expires-at (+ now life))
                     every-ms (assoc :every every-ms)
                     cron (assoc :cron (str/trim cron))
                     (not (str/blank? (str note))) (assoc :note (str note))
                     session (assoc :session (str session)))
                    opts)))))

(defn run-watch!
  "Probe watch `id` once, now, and keep what it saw: when its predicate holds,
  the turn it fires with waits in `:pending` for the session's next idle
  moment (`ready-turn!`). `asked?`: it was run now (`run-now!`), and fires
  though its predicate does not hold, saying so — the person asked to hear
  what it sees (byj-6psj.15). Blocks while it probes; run it off the poll. The
  watch as kept, or nil when it was removed meanwhile, which it stays. One
  told meanwhile to look at something else keeps nothing of this look."
  [project id & [now-fn asked?]]
  (when-let [s (read-spec project id)]
    (let [obs (probe! project (:probe s))
          now ((or now-fn #(System/currentTimeMillis)))
          ;; one kept before its :when was checked is an error each look, not a
          ;; probe that never ends (byj-1v78.93)
          obs (if-let [e (and (nil? (:error obs)) (when-error (:when s)))] {:error e} obs)
          held? (and (nil? (:error obs)) (predicate-met? (:when s) (:last-observation s) obs))
          fire? (and (nil? (:error obs)) (or held? (boolean asked?)))
          text (when fire? (fired-text s obs (and asked? (not held?))))]
      (change! project id
               (fn [w]
                 (let [w' (if (= (:probe s) (:probe w))
                            (cond-> (assoc w :probing nil :last-run now
                                           :last-status (cond (:error obs) :error fire? :fired :else :ok)
                                           :last-observation (when-not (:error obs) (select-keys obs [:value :exit])))
                              fire? (assoc :pending text :last-fired now))
                            (cond-> (assoc w :probing nil)
                              asked? (assoc :run-now true)))]
                   [w' w']))))))

(defn- look-due?
  "Is watch `s` to be looked at now: enabled, nothing it saw waiting, no look
  running (one that has not ended in twice its time is dead), and run now or
  its next look come?"
  [s now]
  (and (:enabled s) (not (:pending s))
       (or (nil? (:probing s)) (> (- now (:probing s)) (* 2 probe-timeout-ms)))
       (or (:run-now s) (and (number? (:next-fire s)) (<= (:next-fire s) now)))))

(defn- watch-due!
  "Start the probe of each due watch of `session` in the background, its next
  look set first, so the poll that found it never waits on it. One run now
  (`run-now!`) is due at once, its next look left as it was (byj-6psj.15)."
  [project session now run-bg]
  (doseq [{:keys [id]} (filter #(and (= :watch (:kind %)) (mine? % session) (look-due? % now)) (specs project))]
    (when-let [s (change! project id
                          (fn [s]
                            (when (look-due? s now)
                              [(cond-> (assoc (dissoc s :run-now) :probing now)
                                 (not (:run-now s)) (assoc :next-fire (if (:cron s)
                                                                        (some-> (parse-cron (:cron s)) (next-fire-after now))
                                                                        (+ now (:every s 30000)))))
                               s])))]
      (run-bg #(run-watch! project id nil (boolean (:run-now s)))))))

(defn watches-since
  "The enabled watches of `session` in `project` set at or after `since`
  (epoch ms): what a turn armed to wake it."
  [project session since]
  (filterv #(and (= :watch (:kind %)) (:enabled %) (mine? % session) (>= (or (:created %) 0) (or since 0)))
           (specs project)))

;; --- as text ---------------------------------------------------------------------------------

(defn- when-text [ms now]
  (when ms
    (let [mins (quot (- ms now) 60000)]
      (cond (neg? mins) "due" (< mins 1) "in under a minute" (< mins 120) (str "in " mins " min")
            (< mins 2880) (str "in " (quot mins 60) " h " (mod mins 60) " min") :else (str "in " (quot mins 1440) " d")))))

(defn listing
  "Every job of `project` a line each — id, when it fires, how often, how long
  it lives, its prompt — and what a person must know: jobs fire only while
  their session is open, between turns."
  [project session & [now]]
  (let [now (or now (System/currentTimeMillis))
        ss (filter #(mine? % session) (specs project))]
    (str/join "\n"
              (concat
               (if (empty? ss)
                 ["No scheduled prompts or watches. /loop [interval] <prompt> sets one; schedule$add and schedule$watch too."]
                 (for [{:keys [id cron enabled next-fire expires-at prompt kind probe every last-status] :as sp} ss
                       :let [what (if (= :watch kind)
                                    (str "watch " (if (= :file (:type probe)) (str "file " (:path probe)) (str "$ " (:cmd probe)))
                                         " · when " (name (get-in sp [:when :op] :changed)))
                                    (str prompt))]]
                   (str "  " id "  " (if enabled (or (when-text next-fire now) "—") "off")
                        "  " (cond cron (str "cron " cron) every (str "every " (quot every 1000) " s") :else "once")
                        (when expires-at (str "  · expires " (when-text expires-at now)))
                        (when (and (= :watch kind) last-status) (str "  · last " (name last-status)))
                        "\n      " (subs what 0 (min 100 (count what))))))
               ["" "Jobs fire only while this session is open, between turns; a recurring one expires after 7 days. /schedule remove ID stops one."]))))

;; --- the commands: brainyard's schedule$* -------------------------------------------------------

(defn- project-of [ctx] (let [c (:config ctx)] (or (:project-dir c) (:working-dir c) ".")))
(defn- session-of [ctx] (some-> (:config ctx) :session-id str))
(def ^:private err [:map [:error :string]])
(defn- id-arg []
  [:map [:id [:string {:desc (tool-words/description "schedule$* :id")}]]])

(defn- summary [s]
  (select-keys s [:id :kind :title :prompt :probe :when :every :once :cron :fire-at :enabled :next-fire
                  :expires-at :last-run :last-status :last-observation
                  ;; what its turn's answer becomes, and its day's caps and counts (byj-6psj.5, .6)
                  :report :max-runs-per-day :max-usd-per-day :day :runs-today :usd-today]))

(defn row
  "What a program is told of job `s` (`byj schedule --json`, byj-6psj.2): the
  tool's summary, and the session whose turn it is."
  [s]
  (cond-> (summary s) (:session s) (assoc :session (:session s))))

(defn- target
  "Whose jobs a call works on (byj-p5x0): this session's, or with `member` the assistant of that name in the
  team this session leads — its session, and its project (its worktree when it has one). `{:project :session
  :member}`, or `{:error}`."
  [ctx member]
  (if (str/blank? (str member))
    {:project (project-of ctx) :session (session-of ctx)}
    (let [config (:config ctx)
          m (teams/member-named config member)]
      (cond
        (nil? (teams/current-team config))
        {:error "no open team: :member names an assistant of the team this session leads (team$create, team$spawn)"}
        (nil? m) {:error (str "no member " (pr-str member) " in this session's team — team$status names them")}
        (str/blank? (str (:session-id m))) {:error (str "member " (:name m) " has no session yet")}
        :else {:project (or (:worktree m) (project-of ctx)) :session (str (:session-id m)) :member (:name m)}))))

(defn- job-of
  "Job `id` where `t` (`target`) keeps its jobs, or `{:error}`: a member's must be that member's."
  [t id]
  (let [s (read-spec (:project t) id)]
    (cond (nil? s) {:error (str "no schedule '" id "'")}
          (and (:member t) (not= (:session t) (:session s))) {:error (str "schedule '" id "' is not " (:member t) "'s")}
          :else s)))

(defn- member-effect
  "A tool's `:effects-for` (byj-p5x0): a call that works on a team member's routines carries `:team/routine`,
  which `:tool-ask-effects` asks about by default — an assistant repeats it on its own."
  [{:keys [member]}]
  (when-not (str/blank? (str member)) #{:team/routine}))

(defn- member-arg [] [:member {:optional true} [:string {:desc (tool-words/description "schedule$* :member")}]])
(defn- limit-args []
  [[:report {:optional true} [:enum {:desc (tool-words/description "schedule$* :report")} "quiet" "leader" "note"]]
   [:max-runs-per-day {:optional true} [:int {:desc (tool-words/description "schedule$* :max-runs-per-day")}]]])

(defn- with-member
  "A tool's `fn` working where `target` says, or its error."
  [f]
  (fn [{:keys [member] :as args} ctx]
    (let [t (target ctx member)]
      (if (:error t) t (f args ctx t)))))

(defn commands
  "`schedule$add|watch|list|remove|enable|disable|run-now|update` — brainyard's names, and update (byj-p5x0). A
  job fires as a turn of its session (`ready-turn!`), so only a session's top-level agent sets its own; with
  `:member`, a leader sets its team's assistants' routines, which fire as their turns, do not expire, and are
  asked about first (`:team/routine`). `schedule$run-due`, brainyard's ticker pass, has no counterpart, as the
  front end's idle poll is that pass."
  [_config]
  [{:name "schedule$add" :kind :command
    :description (tool-words/description "schedule$add")
    :input-schema (into [:map
                         [:prompt [:string {:desc (tool-words/description "schedule$add :prompt")}]]
                         [:cron {:optional true} [:string {:desc (tool-words/description "schedule$add :cron")}]]
                         [:in {:optional true} [:string {:desc (tool-words/description "schedule$add :in")}]]
                         [:at {:optional true} [:int {:desc (tool-words/description "schedule$add :at")}]]
                         [:title {:optional true} [:string {:desc (tool-words/description "schedule$add :title")}]]
                         (member-arg)]
                        (limit-args))
    :output-schema [:or [:map [:id :string] [:next-fire [:maybe :int]] [:expires-at {:optional true} :int] [:note :string]] err]
    :effects #{:fs/write}
    :effects-for member-effect
    :fn (with-member
          (fn [{:keys [prompt cron in at title report max-runs-per-day]} ctx {:keys [project session member]}]
            (cond
              (and (not member) (nil? (:wakeups ctx)))
              {:error "nothing here runs a later turn — this is a one-shot run; schedule from a session"}
              (and (not member) (not= "root" (or (:agent-instance-id (:config ctx)) "root")))
              {:error "schedule$add is for the top-level agent only: a subagent's turn ends before a job could fire"}
              :else
              (let [r (add! project (cond-> {:prompt prompt :cron cron :in in :at at :title title :session session
                                             :report report :max-runs-per-day max-runs-per-day}
                                      member (assoc :expires? false)))]
                (if (:error r)
                  r
                  (cond-> {:id (:id r) :next-fire (:next-fire r)
                           :note (if member
                                   (str "set: a routine of " member "'s, a turn of its own when due while it runs")
                                   (tool-words/says "schedule/commands"))}
                    member (assoc :member member)
                    (:expires-at r) (assoc :expires-at (:expires-at r))))))))}
   {:name "schedule$watch" :kind :command
    :description (tool-words/description "schedule$watch")
    :input-schema (into [:map
                         [:cmd {:optional true} [:string {:desc (tool-words/description "schedule$watch :cmd")}]]
                         [:path {:optional true} [:string {:desc (tool-words/description "schedule$watch :path")}]]
                         [:when {:optional true} [:enum {:desc (tool-words/description "schedule$watch :when")} "changed" "matches" "zero-exit" "nonzero-exit" "increased" "threshold"]]
                         [:re {:optional true} [:string {:desc (tool-words/description "schedule$watch :re")}]]
                         [:cmp {:optional true} [:enum {:desc (tool-words/description "schedule$watch :cmp")} "gt" "ge" "lt" "le" "eq"]]
                         [:value {:optional true} [:string {:desc (tool-words/description "schedule$watch :value")}]]
                         [:every {:optional true} [:string {:desc (tool-words/description "schedule$watch :every")}]]
                         [:once {:optional true} [:boolean {:desc (tool-words/description "schedule$watch :once")}]]
                         [:for {:optional true} [:string {:desc (tool-words/description "schedule$watch :for")}]]
                         [:title {:optional true} [:string {:desc (tool-words/description "schedule$watch :title")}]]
                         [:note {:optional true} [:string {:desc (tool-words/description "schedule$watch :note")}]]
                         (member-arg)]
                        (limit-args))
    :output-schema [:or [:map [:id :string] [:next-fire :int] [:expires-at {:optional true} [:maybe :int]] [:note :string]] err]
    :command-params [:cmd]
    :effects #{:process :dynamic}
    :effects-for member-effect
    :fn (with-member
          (fn [{:keys [cmd path re cmp value every once for title note report max-runs-per-day] w :when} ctx
               {:keys [project session member]}]
            (cond
              (and (not member) (nil? (:wakeups ctx)))
              {:error "nothing here runs a later turn — this is a one-shot run; watch from a session"}
              (and (not member) (not= "root" (or (:agent-instance-id (:config ctx)) "root")))
              {:error "schedule$watch is for the top-level agent only: a subagent's turn ends before a watch could fire"}
              :else
              (let [r (add-watch! project
                                  (cond-> {:cmd cmd :path path :every every :once once :for for :title title :note note
                                           :session session :report report :max-runs-per-day max-runs-per-day
                                           :when (cond-> {:op (keyword (or w "changed"))}
                                                   re (assoc :re re) cmp (assoc :cmp (keyword cmp)) value (assoc :value value))}
                                    ;; an assistant's watch repeats and stays until removed, as the rail's does
                                    (and member (nil? once)) (assoc :once false)
                                    (and member (nil? for)) (assoc :expires? false)))]
                (if (:error r)
                  r
                  (cond-> {:id (:id r) :next-fire (:next-fire r) :expires-at (:expires-at r)
                           :note (if member
                                   (str "watching for " member ": a turn of its own when it fires while it runs")
                                   (str "Watching. End this turn; you will be woken with a turn when it fires"
                                        (when (:once r) ", once") ". schedule$remove " (:id r) " stops it."))}
                    member (assoc :member member)))))))}
   {:name "schedule$list" :kind :command
    :description (tool-words/description "schedule$list")
    :input-schema [:map (member-arg)]
    :output-schema [:map [:schedules [:vector :any]]]
    :effects #{:fs/read}
    :fn (fn [{:keys [member]} ctx]
          (if (= "*" (str/trim (str member)))
            ;; every assistant's of the team this session leads, each saying whose
            {:schedules (vec (for [m (teams/open-members (:config ctx))
                                   :let [sid (some-> (:session-id m) str)]
                                   :when sid
                                   s (specs (or (:worktree m) (project-of ctx)))
                                   :when (= sid (:session s))]
                               (assoc (summary s) :member (:name m))))}
            (let [t (target ctx member)]
              (if (:error t)
                (assoc t :schedules [])
                {:schedules (mapv #(cond-> (summary %) (:member t) (assoc :member (:member t)))
                                  (filter (if (:member t) #(= (:session t) (:session %)) #(mine? % (:session t)))
                                          (specs (:project t))))}))))}
   {:name "schedule$remove" :kind :command
    :description (tool-words/description "schedule$remove")
    :input-schema (conj (id-arg) (member-arg)) :output-schema [:or [:map [:removed :string]] err] :effects #{:fs/write}
    :effects-for member-effect
    :fn (with-member
          (fn [{:keys [id]} _ t]
            (let [s (job-of t id)]
              (cond (:error s) s
                    (remove! (:project t) id) {:removed id}
                    :else {:error (str "no schedule '" id "'")}))))}
   {:name "schedule$enable" :kind :command
    :description (tool-words/description "schedule$enable")
    :input-schema (conj (id-arg) (member-arg)) :output-schema [:or [:map [:id :string] [:enabled :boolean]] err] :effects #{:fs/write}
    :effects-for member-effect
    :fn (with-member
          (fn [{:keys [id]} _ t]
            (let [s (job-of t id)
                  r (if (:error s) s (set-enabled! (:project t) id true))]
              (if (:error r) r {:id id :enabled true}))))}
   {:name "schedule$disable" :kind :command
    :description (tool-words/description "schedule$disable")
    :input-schema (conj (id-arg) (member-arg)) :output-schema [:or [:map [:id :string] [:enabled :boolean]] err] :effects #{:fs/write}
    :effects-for member-effect
    :fn (with-member
          (fn [{:keys [id]} _ t]
            (let [s (job-of t id)
                  r (if (:error s) s (set-enabled! (:project t) id false))]
              (if (:error r) r {:id id :enabled false}))))}
   {:name "schedule$run-now" :kind :command
    :description (tool-words/description "schedule$run-now")
    :input-schema (conj (id-arg) (member-arg)) :output-schema [:or [:map [:id :string] [:queued :boolean]] err] :effects #{:fs/write}
    :effects-for member-effect
    :fn (with-member
          (fn [{:keys [id]} _ t]
            (let [s (job-of t id)
                  r (if (:error s) s (run-now! (:project t) id))]
              (if (:error r) r {:id id :queued true}))))}
   {:name "schedule$update" :kind :command
    :description (tool-words/description "schedule$update")
    :input-schema (into (conj (id-arg)
                              [:prompt {:optional true} [:string {:desc (tool-words/description "schedule$add :prompt")}]]
                              [:cron {:optional true} [:string {:desc (tool-words/description "schedule$add :cron")}]]
                              [:title {:optional true} [:string {:desc (tool-words/description "schedule$add :title")}]]
                              [:cmd {:optional true} [:string {:desc (tool-words/description "schedule$watch :cmd")}]]
                              [:every {:optional true} [:string {:desc (tool-words/description "schedule$watch :every")}]]
                              [:note {:optional true} [:string {:desc (tool-words/description "schedule$watch :note")}]]
                              (member-arg))
                        (limit-args))
    :output-schema [:or [:map [:id :string] [:next-fire {:optional true} [:maybe :int]]] err]
    :command-params [:cmd]
    :effects #{:fs/write :process :dynamic}
    :effects-for member-effect
    :fn (with-member
          (fn [{:keys [id] :as args} _ t]
            (let [s (job-of t id)
                  r (if (:error s) s (update! (:project t) id (select-keys args [:prompt :cron :title :report :max-runs-per-day :cmd :every :note])))]
              (if (:error r)
                r
                (cond-> {:id id :next-fire (:next-fire r)} (:member t) (assoc :member (:member t)))))))}])
