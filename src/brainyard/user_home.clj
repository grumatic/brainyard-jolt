;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.user-home
  "The person's home directory, read one way. jolt's `user.home` property does
  not follow `$HOME`, so what byj read by the property came from another home
  than the one it was run with (byj-1v78.5).")

(defn dir
  "`$HOME`, else the `user.home` property."
  []
  (or (not-empty (System/getenv "HOME")) (System/getProperty "user.home")))
