;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.flock
  "One holder at a time of a file, among this process's threads and every other
  process: an exclusive flock(2), which the OS lets go of when its holder
  dies. What the file guards is the caller's. The schedule store's changes
  (byj-r0ke) and the taking up of an improvement run (byj-60wn.26) go by it."
  (:require [clojure.java.io :as io]
            [jolt.ffi :as ffi]))

(ffi/defcfn ^:private c-open "open" [:string :int] :int)
(ffi/defcfn ^:private c-flock "flock" [:int :int] :int)
(ffi/defcfn ^:private c-close "close" [:int] :int)

(def ^:private lock-ex-nb 6)
(def ^:private lock-un 8)
(defn- o-rdwr-cloexec
  "open(2)'s flags for the lock file: a process started while it is held does
  not inherit it. Asked when used, as the number is the OS's."
  []
  (bit-or 2 (if (re-find #"(?i)mac|darwin" (str (System/getProperty "os.name"))) 0x1000000 0x80000)))

(defn holding
  "`(f)` with the file `lock` held, made when it is not there. Throws, `f` not
  called, when another still holds it after `wait-ms`: `busy` says what that
  means. Not re-entrant: `f` calls nothing that takes it again, and nothing
  slow."
  [lock wait-ms busy f]
  (let [lock (io/file lock)]
    (io/make-parents lock)
    (.createNewFile lock)
    (let [fd (c-open (str lock) (o-rdwr-cloexec))]
      (when (neg? fd) (throw (ex-info (str "could not open " lock) {:file (str lock)})))
      (try
        (let [until (+ (System/currentTimeMillis) wait-ms)]
          (loop []
            (when-not (zero? (c-flock fd lock-ex-nb))
              (when (> (System/currentTimeMillis) until)
                (throw (ex-info (str busy " (" lock ")") {:file (str lock)})))
              (Thread/sleep 5)
              (recur))))
        (try (f) (finally (c-flock fd lock-un)))
        (finally (c-close fd))))))
