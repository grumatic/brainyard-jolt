;; Copyright (c) 2026 Grumatic, Inc. and byj contributors
;; SPDX-License-Identifier: MIT

(ns brainyard.clipboard
  "Put text on the user's clipboard from inside the full-screen renderer —
  brainyard's `agent-tui.clipboard/copy!`, ported.

  Which mechanism is right depends on where the user's clipboard IS:

    tmux    `tmux load-buffer -w -` fills tmux's buffer and has tmux forward an
            OSC 52 to the real terminal itself, which is more reliable than
            relaying ours (tmux only passes one on with `set-clipboard` on).
    OSC 52  the terminal does the write, so the text reaches the machine the
            user sits at: the only thing that works over ssh. Unverifiable, and
            ignored by Terminal.app, GNOME Terminal and Konsole.
    native  `pbcopy` / `wl-copy` / `xclip` / `xsel` / `clip.exe`: verifiable,
            but it writes the clipboard of the host this process runs on, which
            over ssh is the wrong machine.

  `copy!` picks in that order of preference and says which one ran, so a
  caller can say \"copied\" when that is true and \"sent\" when it is a hope.

  Reading goes the other way: `read-text` for ctrl+v's text, and
  `read-image` for the image a screenshot or a copy left on the clipboard,
  which the session's prompt pastes as a marker (RFC-028, byj-t75f)."
  (:require [brainyard.user-home :as user-home]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [brainyard.effect :as fx]
            [jolt.process :as p]))

(def osc52-max-source-bytes
  "The most a single OSC 52 can carry. xterm caps a control string at 74994
  bytes of BASE64, and a terminal past its cap truncates silently — a partial
  copy that looks whole — so a copy past it is refused rather than corrupted.
  Base64 pads to whole 4-byte groups, hence the floor."
  (* 3 (quot 74994 4)))

(defn- env [k] (System/getenv k))

(defn- remote? [] (boolean (or (env "SSH_TTY") (env "SSH_CONNECTION") (env "SSH_CLIENT"))))

(defn- tmux? [] (boolean (env "TMUX")))

(defn- on-path? [cmd]
  (boolean
   (when-let [path (env "PATH")]
     (some #(let [f (io/file % cmd)] (and (.isFile f) (.canExecute f)))
           (str/split path #":")))))

(defn- native-argv
  "The platform's clipboard-writing command, or nil. The display server in use
  wins: a Wayland session with XWayland has both wl-copy and xclip, and only
  wl-copy reaches the compositor the user is looking at."
  []
  (let [os (str/lower-case (or (System/getProperty "os.name") ""))]
    (cond
      (str/includes? os "mac") (when (on-path? "pbcopy") ["pbcopy"])
      (str/includes? os "win") (when (on-path? "clip.exe") ["clip.exe"])
      (and (env "WSL_DISTRO_NAME") (on-path? "clip.exe")) ["clip.exe"]
      (and (env "WAYLAND_DISPLAY") (on-path? "wl-copy")) ["wl-copy"]
      (and (env "DISPLAY") (on-path? "xclip")) ["xclip" "-selection" "clipboard"]
      (and (env "DISPLAY") (on-path? "xsel")) ["xsel" "--input" "--clipboard"]
      :else nil)))

(defn- pipe!
  "Run `argv` with `text` on its stdin; true on a clean exit. Bounded: a helper
  that hangs — a stale X11 connection is the classic — must not wedge the
  loop thread the renderer copies from."
  [argv text]
  (try
    (let [proc (apply fx/start {:in text :out :string :err :string} argv)]
      (let [r (deref proc 3000 ::timeout)]
        (if (= ::timeout r)
          (do (p/destroy-tree proc) false)
          (zero? (:exit r)))))
    (catch Throwable _ false)))

(defn- paste-argv
  "The platform's clipboard-reading command, or nil — `native-argv`'s other
  half, in the same order: the display server in use wins. Under tmux with no
  native one, tmux's own buffer, which `copy!` fills."
  []
  (let [os (str/lower-case (or (System/getProperty "os.name") ""))]
    (cond
      (str/includes? os "mac") (when (on-path? "pbpaste") ["pbpaste"])
      (and (env "WAYLAND_DISPLAY") (on-path? "wl-paste")) ["wl-paste" "--no-newline"]
      (and (env "DISPLAY") (on-path? "xclip")) ["xclip" "-selection" "clipboard" "-o"]
      (and (env "DISPLAY") (on-path? "xsel")) ["xsel" "--output" "--clipboard"]
      (and (or (str/includes? os "win") (env "WSL_DISTRO_NAME")) (on-path? "powershell.exe"))
      ["powershell.exe" "-NoProfile" "-Command" "Get-Clipboard"]
      (and (tmux?) (on-path? "tmux")) ["tmux" "save-buffer" "-"]
      :else nil)))

(defn read-text
  "The user's clipboard as text, for ctrl+v: `{:text s}`, or `{:detail why}`
  where it cannot be read. A terminal's own paste (cmd+v) arrives as a
  bracketed paste and needs none of this. Over ssh it reads this host's
  clipboard, which is the wrong one — OSC 52 reads are rarely allowed."
  []
  (if-let [argv (paste-argv)]
    (try
      (let [proc (apply fx/start {:out :string :err :string} argv)
            r (deref proc 3000 ::timeout)]
        (cond (= ::timeout r) (do (p/destroy-tree proc) {:detail (str (first argv) " did not answer")})
              (zero? (:exit r)) {:text (str (:out r))}
              :else {:detail (str (first argv) " failed")}))
      (catch Throwable e {:detail (ex-message e)}))
    {:detail "no clipboard command here (pbpaste, wl-paste, xclip, xsel)"}))

(def image-max-bytes
  "The largest image ctrl+v attaches: read-file's own cap (`:max-image-bytes`,
  3.75 MB), which keeps a request under the 5 MB a provider takes in one
  image once base64 has grown it. A larger one is scaled down where the
  platform can (`sips` on macOS), else refused."
  3750000)

(def image-long-edge
  "The longest side a too-large image is scaled to: the size past which
  Anthropic scales an image down itself, so nothing the model would have
  seen is lost."
  1568)

(defn image-media-type
  "An image's type from its first bytes — PNG, JPEG, GIF or WebP, the four
  every provider that takes images takes — or nil."
  [^bytes bs]
  (let [n (alength bs)
        b (fn [i] (when (< i n) (bit-and 0xff (aget bs i))))
        at? (fn [i xs] (every? true? (map-indexed #(= (b (+ i %1)) %2) xs)))]
    (cond
      (at? 0 [0x89 0x50 0x4E 0x47]) "image/png"
      (at? 0 [0xFF 0xD8 0xFF]) "image/jpeg"
      (at? 0 [0x47 0x49 0x46 0x38]) "image/gif"
      (and (at? 0 [0x52 0x49 0x46 0x46]) (at? 8 [0x57 0x45 0x42 0x50])) "image/webp"
      :else nil)))

(defn- run-cmd
  "`argv` run to its end, bounded: `{:exit :out}`, or nil when it hung or
  could not start."
  [argv]
  (try
    (let [proc (apply fx/start {:out :string :err :string} argv)
          r (deref proc 5000 ::timeout)]
      (if (= ::timeout r) (do (p/destroy-tree proc) nil) r))
    (catch Throwable _ nil)))

(defn- ok-file
  "`f` when `argv` ran cleanly and left bytes in it."
  [argv ^java.io.File f]
  (when (and (zero? (or (:exit (run-cmd argv)) 1)) (.isFile f) (pos? (.length f))) f))

(defn- mac-write-clipboard
  "AppleScript that writes the clipboard as `class` to the file its argv names."
  [class]
  ["on run argv"
   "set f to open for access (POSIX file (item 1 of argv)) with write permission"
   "set eof f to 0"
   (str "write (the clipboard as " class ") to f")
   "close access f"
   "end run"])

(defn- osascript [lines & args]
  (into (into ["osascript"] (mapcat #(vector "-e" %) lines)) args))

(defn- mac-image-file
  "The clipboard's image on macOS, in a file under `dir`, or nil. A file
  copied in Finder is that file when it is an image (its own icon is on the
  clipboard too, and is not what was meant); else the clipboard's PNG; else
  its TIFF — what some apps put there alone — made a PNG by `sips`."
  [^java.io.File dir]
  (let [info (str (:out (run-cmd ["osascript" "-e" "clipboard info"])))
        furl (when (str/includes? info "furl")
               (some-> (run-cmd ["osascript" "-e" "POSIX path of (the clipboard as «class furl»)"])
                       :out str/trim not-empty io/file))
        png (io/file dir "clipboard.png")
        tiff (io/file dir "clipboard.tiff")]
    (cond
      furl (when (and (.isFile furl) (pos? (.length furl))) furl)
      (str/includes? info "PNGf") (ok-file (osascript (mac-write-clipboard "«class PNGf»") (str png)) png)
      (str/includes? info "TIFF") (when (ok-file (osascript (mac-write-clipboard "«class TIFF»") (str tiff)) tiff)
                                    (ok-file ["sips" "-s" "format" "png" (str tiff) "--out" (str png)] png))
      :else nil)))

(def ^:private wanted-types ["image/png" "image/jpeg" "image/gif" "image/webp"])

(defn- unix-image-file
  "The clipboard's image under Wayland or X11, in a file under `dir`, or nil:
  the first of the types a provider takes that the clipboard offers."
  [^java.io.File dir]
  (let [f (io/file dir "clipboard.img")
        [types-argv read-cmd]
        (cond
          (and (env "WAYLAND_DISPLAY") (on-path? "wl-paste"))
          [["wl-paste" "--list-types"] "wl-paste --no-newline --type \"$1\" > \"$2\""]
          (and (env "DISPLAY") (on-path? "xclip"))
          [["xclip" "-selection" "clipboard" "-t" "TARGETS" "-o"] "xclip -selection clipboard -t \"$1\" -o > \"$2\""]
          :else nil)]
    (when types-argv
      (let [offered (set (str/split-lines (str (:out (run-cmd types-argv)))))]
        (when-let [t (first (filter offered wanted-types))]
          (ok-file ["sh" "-c" read-cmd "sh" t (str f)] f))))))

(defn- scaled-down
  "`f` scaled so its longest side is `image-long-edge`, in a file of its own
  under `dir`, where the platform can (`sips`), or nil."
  [^java.io.File f ^java.io.File dir]
  (when (on-path? "sips")
    (let [out (io/file dir "clipboard-scaled.png")]
      (ok-file ["sips" "-s" "format" "png" "-Z" (str image-long-edge) (str f) "--out" (str out)] out))))

(defn- image-of
  "The image in file `f`, scaled down first when it is too large and the
  platform can (`scratch`, a directory for the smaller copy): `{:media-type
  :data :bytes}`, `{:none? true}` when it is no image a provider takes, or
  `{:detail why}`."
  [^java.io.File f ^java.io.File scratch]
  (let [f (if (> (.length f) image-max-bytes) (or (scaled-down f scratch) f) f)
        bs (java.nio.file.Files/readAllBytes (.toPath f))
        n (alength bs)
        t (image-media-type bs)]
    (cond
      (nil? t) {:none? true}
      (> n image-max-bytes) {:detail (str "the image is " n " bytes; the most that can be attached is " image-max-bytes)}
      :else {:media-type t :bytes n :data (.encodeToString (java.util.Base64/getEncoder) bs)})))

(defn- with-scratch
  "`(f dir)` with a temporary directory, removed after; a throw is `{:detail}`."
  [what f]
  (let [dir (doto (java.io.File/createTempFile "byj-clipboard-" "") (.delete) (.mkdirs))]
    (try (f dir)
         (catch Throwable e {:detail (str what " could not be read: " (ex-message e))})
         (finally (doseq [^java.io.File x (reverse (file-seq dir))] (.delete x))))))

(defn read-image
  "The image on the user's clipboard, for ctrl+v: `{:media-type :data :bytes}`
  (`:data` base64), `{:none? true}` when the clipboard holds no image — the
  caller then reads its text — or `{:detail why}` when it holds one that
  cannot be attached. Like `read-text`, it reads this host's clipboard."
  []
  (let [os (str/lower-case (or (System/getProperty "os.name") ""))]
    (with-scratch "the clipboard's image"
      (fn [dir]
        (if-let [f (if (str/includes? os "mac") (mac-image-file dir) (unix-image-file dir))]
          (image-of f dir)
          {:none? true})))))

(def ^:private image-extensions #{"png" "jpg" "jpeg" "gif" "webp"})

(defn pasted-image-path
  "The image file a paste names, or nil: what a terminal pastes for a file
  dragged onto it — one path, absolute or under ~, maybe quoted, its spaces
  maybe backslash-escaped, maybe a file:// URL — when it ends in an image's
  extension and is there."
  [text]
  (let [t (str/trim (str text))
        t (if-let [[_ inner] (or (re-matches #"'(.*)'" t) (re-matches #"\"(.*)\"" t))] inner t)
        t (if (str/starts-with? t "file://")
            (java.net.URLDecoder/decode (str/replace (subs t 7) "+" "%2B") "UTF-8")
            (str/replace t #"\\(.)" "$1"))
        t (if (str/starts-with? t "~/") (str (user-home/dir) (subs t 1)) t)
        ext (some-> (re-find #"\.([A-Za-z0-9]+)$" t) second str/lower-case)]
    (when (and (str/starts-with? t "/") (not (str/includes? t "\n")) (image-extensions ext))
      (let [f (io/file t)] (when (.isFile f) f)))))

(defn read-image-file
  "The image in file `f`, as `read-image` gives the clipboard's."
  [f]
  (with-scratch (str f) #(image-of (io/file f) %)))

(defn osc52
  "The OSC 52 sequence that asks the terminal to set its clipboard to `text`."
  [text]
  (str "\033]52;c;" (.encodeToString (java.util.Base64/getEncoder) (.getBytes (str text) "UTF-8")) "\007"))

(defn- write-osc52! [text]
  (try (print (osc52 text)) (flush) true (catch Throwable _ false)))

(defn copy!
  "Copy `text` to the user's clipboard: `{:ok? :via :bytes :verified? :detail}`.
  `:via` is what ran — `:tmux`, `:tmux-buffer` (a tmux without `-w`: its own
  buffer only), `:osc52` or the native command. `:verified?` false means it
  cannot confirm the text reached the system clipboard: OSC 52 always."
  [text]
  (let [text (str text)
        n (alength (.getBytes text "UTF-8"))
        done (fn [via verified?] {:ok? true :via via :bytes n :verified? verified?})
        ;; OSC 52's size limit is OSC 52's: pbcopy, xclip and tmux take a
        ;; selection of any size (byj-gly.213)
        too-big {:ok? false :via :osc52 :bytes n :verified? false
                 :detail (str "too large for the terminal's clipboard (" n " bytes; the limit is " osc52-max-source-bytes ")")}
        osc52! #(cond (> n osc52-max-source-bytes) too-big
                      (write-osc52! text) (done :osc52 false)
                      :else {:ok? false :via :osc52 :bytes n :verified? false :detail "could not write to the terminal"})]
    (cond
      (str/blank? text) {:ok? false :via nil :bytes 0 :verified? false :detail "nothing to copy"}
      (and (tmux?) (pipe! ["tmux" "load-buffer" "-w" "-"] text)) (done :tmux true)
      ;; a tmux older than 3.2 has no -w: the text is in tmux's own buffer,
      ;; which is not the system clipboard, and saying "copied" overclaimed
      (and (tmux?) (pipe! ["tmux" "load-buffer" "-"] text)) (done :tmux-buffer false)
      (remote?) (osc52!)
      :else (let [argv (native-argv)]
              (if (and argv (pipe! argv text))
                (done (keyword (first argv)) true)
                (osc52!))))))

(defn describe
  "One line on what `copy!` did: copied when it can say so, sent when it
  cannot, and why not when it did not."
  [{:keys [ok? via bytes verified? detail]}]
  (cond
    (not ok?) (str "not copied: " detail)
    verified? (str "copied " bytes " bytes · " (name via))
    (= :tmux-buffer via) (str "put " bytes " bytes in tmux's paste buffer, not the system clipboard · tmux")
    :else (str "sent " bytes " bytes to the terminal's clipboard · " (name via))))
