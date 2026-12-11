;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.stamp
  "`stamp$now` and `stamp$new-id`: the time, and an id no record has had —
  what a user tool's body cannot make itself (byj-wxrb).

  Tool Lisp is data and has no clock and no random source, deliberately, so a
  body's run is its arguments' and its calls'. A call-routing tool that named
  its ticket from the summary gave two customers one ticket, and the second
  record replaced the first. These two are tools rather than Tool Lisp ops so
  the body stays data and what is not the same twice is a call the body makes
  — declared in its effects (:clock, :random), seen in static analysis, and
  gated like any other."
  (:require [brainyard.clock :as clock]
            [brainyard.tool-words :as tool-words]))

(defn now
  "The local time now: `{:iso :date :epoch-ms}`, `:iso` as `date` prints it
  with its UTC offset — UTC itself when the OS cannot say its offset."
  []
  (let [ms (System/currentTimeMillis)
        iso (or (clock/local-now false) (clock/stamp ms 0 false))]
    {:iso iso :date (subs iso 0 10) :epoch-ms ms}))

(defn new-id
  "`<prefix><yyyymmdd>-<12 hex>`: the date it was made, readable, and 48
  random bits, so ids made the same day do not meet."
  [prefix]
  (let [hex (subs (.replace (str (random-uuid)) "-" "") 0 12)]
    (str prefix (.replace ^String (:date (now)) "-" "") "-" hex)))

(defn commands
  "The `stamp$*` commands, for every run: one family line in the listing."
  [_config]
  [{:name "stamp$now" :kind :command
    :description (tool-words/description "stamp$now")
    :input-schema [:map]
    :output-schema [:map [:iso :string] [:date :string] [:epoch-ms :int]]
    :effects #{:clock}
    :fn (fn [_ _] (now))}
   {:name "stamp$new-id" :kind :command
    :description (tool-words/description "stamp$new-id")
    :input-schema [:map [:prefix {:optional true} [:string {:desc (tool-words/description "stamp$new-id :prefix")}]]]
    :output-schema [:map [:id :string]]
    :effects #{:random :clock}
    :fn (fn [{:keys [prefix]} _] {:id (new-id (str prefix))})}])
