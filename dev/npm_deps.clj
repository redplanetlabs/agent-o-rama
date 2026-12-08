(ns npm-deps
  "Shadow-cljs build hook keeping node_modules in sync with package.json.

   `lein` re-resolves maven dependencies on every invocation; npm does not,
   so a `git pull` that adds a JS dependency leaves node_modules silently
   stale. Shadow won't catch it either: its file watcher is limited to
   cljs/cljc/clj/js on classpath directories, so package.json and the
   lockfile are watched by nothing.

   At :configure an install runs when a declared dependency is missing from
   node_modules, when the installed versions differ from package-lock.json,
   or when the manifest or lockfile changed since the last install run here.
   Outside release builds a daemon thread then watches the
   manifest and lockfile, reinstalling and forcing a recompile when either
   changes.

   The package manager is detected by shadow itself, so pnpm/yarn/bun trees
   work the same as npm. Overrides, both in shadow-cljs.edn:

     :npm-deps     {:managed-by :pnpm}     ;; shadow's, skips detection
     :node-modules {:auto-install false}   ;; ours, disables this hook

   Disable it when node_modules is deliberately not a function of
   package.json - `npm link`, a hand-patched package, a pinned local build."
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]
           [java.nio.file Files]
           [java.security MessageDigest]))

(def ^:private manifest "package.json")

(def ^:private install-commands
  {:bun  ["bun" "install"]
   :pnpm ["pnpm" "install"]
   :yarn ["yarn" "install"]
   :npm  ["npm" "install"]})

(def ^:private lockfiles
  {:bun  "bun.lockb"
   :pnpm "pnpm-lock.yaml"
   :yarn "yarn.lock"
   :npm  "package-lock.json"})

(defn- shadow-config []
  ((requiring-resolve 'shadow.cljs.devtools.api/get-config)))

(defn- recompile!
  "Forces a rebuild of a running watch. No-op when there is no devtools server,
   which is the case for one-shot compiles - `watch-compile!` would otherwise
   throw, since it reaches the runtime through the asserting `get-instance!`."
  [build-id]
  (when ((requiring-resolve 'shadow.cljs.devtools.server.runtime/get-instance))
    ((requiring-resolve 'shadow.cljs.devtools.api/watch-compile!) build-id)))

(defn- package-manager [config]
  ;; shadow-cljs 3.4.1 moved this out of shadow.cljs.devtools.server.npm-deps
  ((requiring-resolve
     (if (io/resource "shadow/cljs/npm_deps.clj")
       'shadow.cljs.npm-deps/guess-node-package-manager
       'shadow.cljs.devtools.server.npm-deps/guess-node-package-manager))
   config))

(defn- declared-deps
  "Every name under dependencies and devDependencies in package.json."
  []
  (let [pkg (json/read-str (slurp manifest))]
    (into #{}
          (mapcat keys)
          [(get pkg "dependencies") (get pkg "devDependencies")])))

(defn- missing-deps
  "Declared dependencies that don't resolve under node_modules. Deliberately a
   stat rather than a lockfile comparison: npm, pnpm, yarn and bun all lay out
   node_modules differently but all leave <name>/package.json resolvable, so
   this stays correct whichever one installed the tree."
  []
  (into []
        (remove #(.exists (io/file "node_modules" % "package.json")))
        (declared-deps)))

(defn- installed-version [path]
  (let [f (io/file path manifest)]
    (when (.exists f)
      (get (json/read-str (slurp f)) "version"))))

(defn- npm-lock-drift
  "Why node_modules is behind package-lock.json, or nil. Needs no earlier run
   to compare against, so it also catches a tree that was stale before the
   hook first ran. npm only: the other lockfiles are not JSON."
  []
  (let [lock (io/file "package-lock.json")]
    (when (.exists lock)
      ;; lockfileVersion 1 has no "packages"
      (when-let [packages (get (json/read-str (slurp lock)) "packages")]
        (let [declared #(select-keys % ["dependencies" "devDependencies"])
              differs  (for [[path entry] (sort packages)
                             :when (and (seq path) (not (get entry "link")))
                             :let  [installed (installed-version path)]
                             :when (and (not= installed (get entry "version"))
                                        ;; optional packages for other platforms are not installed
                                        (not (and (nil? installed) (get entry "optional"))))]
                         (str/replace-first path "node_modules/" ""))]
          (cond
            (not= (declared (json/read-str (slurp manifest)))
                  (declared (get packages "")))
            "package.json and package-lock.json disagree"

            (seq differs)
            (str "node_modules differs from package-lock.json: " (str/join ", " differs))))))))

(def ^:private fingerprint-file ".shadow-cljs/npm-deps-fingerprint")

(defn- sha1 [file]
  (let [^File f (io/file file)]
    (when (.exists f)
      (->> (.digest (MessageDigest/getInstance "SHA-1")
                    (Files/readAllBytes (.toPath f)))
           (map #(format "%02x" %))
           (str/join)))))

(defn- fingerprint
  "Content hashes of the manifest and lockfile. Not mtimes: a checkout resets
   those, and a version bump has to be recognized across restarts."
  [pm]
  (pr-str (mapv sha1 [manifest (lockfiles pm)])))

(defn- install!
  "Runs the detected package manager's install, inheriting stdio. Throws on a
   non-zero exit so a broken install fails the build rather than leaving it to
   surface later as a confusing unresolved-require error.

   NODE_ENV is dropped from the child environment: release builds export
   NODE_ENV=production, under which every package manager skips
   devDependencies - which is where build tooling lives, so the install would
   quietly fail to restore the very packages the build is about to need."
  [pm]
  (let [cmd (cond->> (install-commands pm)
              (str/includes? (System/getProperty "os.name") "Windows")
              (into ["cmd" "/C"]))]
    (println "[npm-deps] running:" (str/join " " cmd))
    (let [^ProcessBuilder pb (doto (ProcessBuilder. ^java.util.List (vec cmd))
                               (.inheritIO))
          _                  (.remove ^java.util.Map (.environment pb) "NODE_ENV")
          ^Process proc      (.start pb)
          exit               (.waitFor proc)]
      (when-not (zero? exit)
        (throw (ex-info (str "[npm-deps] " (str/join " " cmd) " failed")
                        {:exit exit :cmd cmd})))
      ;; after the install, which may itself rewrite the lockfile
      (io/make-parents fingerprint-file)
      (spit fingerprint-file (fingerprint pm))
      exit)))

(defn- install-if-stale!
  "Installs when something declared is absent, or when a pulled version bump
   left nothing missing: npm's lockfile is checked against node_modules, the
   other package managers against the last install run here."
  [pm]
  (let [missing  (seq (missing-deps))
        drift    (when (= :npm pm) (npm-lock-drift))
        recorded (when (.exists (io/file fingerprint-file))
                   (slurp fingerprint-file))]
    (cond
      missing
      (do (println "[npm-deps] missing from node_modules:" (str/join ", " (sort missing)))
          (install! pm))

      drift
      (do (println "[npm-deps]" drift)
          (install! pm))

      ;; first run: nothing to compare against, trust the tree
      (nil? recorded)
      (do (io/make-parents fingerprint-file)
          (spit fingerprint-file (fingerprint pm)))

      (not= recorded (fingerprint pm))
      (do (println "[npm-deps] package.json or lockfile changed since the last install")
          (install! pm)))))

(defn- stamp [files]
  (mapv #(.lastModified ^File (io/file %)) files))

(defonce ^:private watching (atom #{}))

(defn- start-watch!
  "Polls the manifest and lockfile once a second. On change installs
   unconditionally - a version bump leaves nothing missing, so the
   missing-deps check would not catch it - then forces a recompile.
   Shadow re-resolves from disk because it caches package.json by mtime and
   npm resources by content hash, so nothing stale survives the rebuild."
  [build-id pm]
  (when (and build-id (not (contains? @watching build-id)))
    (swap! watching conj build-id)
    (let [files [manifest (lockfiles pm)]]
      (doto (Thread.
              ^Runnable
              (fn []
                (loop [prev (stamp files)]
                  (Thread/sleep 1000)
                  (let [now (stamp files)]
                    (if (= now prev)
                      (recur now)
                      (do
                        (println "[npm-deps] dependencies changed, syncing...")
                        (try
                          (install! pm)
                          (recompile! build-id)
                          (catch Exception e
                            (println "[npm-deps]" (ex-message e))))
                        ;; re-stamp: the install itself touches the lockfile
                        (recur (stamp files)))))))
              "npm-deps-watch")
        (.setDaemon true)
        (.start)))))

(defn ensure-node-modules
  "Build hook (:configure stage)."
  {:shadow.build/stage :configure}
  [build-state & _args]
  (let [config (shadow-config)]
    (when-not (false? (get-in config [:node-modules :auto-install]))
      (let [pm (package-manager config)]
        (install-if-stale! pm)
        (when (not= :release (:shadow.build/mode build-state))
          (start-watch! (:shadow.build/build-id build-state) pm)))))
  build-state)
