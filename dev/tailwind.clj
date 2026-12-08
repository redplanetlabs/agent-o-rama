(ns tailwind
  "Shadow-cljs build hooks compiling Tailwind CSS alongside the ClojureScript.

   Dispatch is on :shadow.build/mode rather than build id: `watch :frontend`
   is the documented dev command, so keying the watcher to the :dev *build*
   would leave the everyday workflow without one.

   Watch mode gets a `tailwindcss --watch` child, because shadow cannot
   provide this itself - its file watcher only looks at cljs/cljc/clj/js, so
   nothing it does would ever notice an edit to main.css. Every other build
   gets a synchronous one-shot at :flush instead; the two never both run.

   The binary is invoked out of node_modules rather than through npx, so a
   tree that predates this dependency fails loudly instead of silently
   fetching some floating version of Tailwind from the registry."
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io File]))

(def ^:private css-input "src/css/main.css")
(def ^:private css-output "resource/public/main.css")

(defn- binary
  "Path to the Tailwind CLI, verified present so a stale node_modules produces
   a clear error at build time."
  ^String []
  (let [^File f (io/file "node_modules" ".bin"
                         (if (str/includes? (System/getProperty "os.name") "Windows")
                           "tailwindcss.cmd"
                           "tailwindcss"))]
    (when-not (.exists f)
      (throw (ex-info (str "[tailwind] " (.getPath f) " not found - "
                           "node_modules is missing @tailwindcss/cli")
                      {:path (.getPath f)})))
    (.getPath f)))

(defn- command [& args]
  (into [(binary) "-i" css-input "-o" css-output] args))

(defn- spawn ^Process [cmd]
  (.start (doto (ProcessBuilder. ^java.util.List (vec cmd))
            (.inheritIO))))

(defonce ^:private watcher (atom nil))

#_{:clj-kondo/ignore [:unused-private-var]} ;; registered for its side effect
(defonce ^:private kill-on-exit
  ;; Ctrl-C kills the whole process group, so this only matters for the exits
  ;; that don't - but an orphaned watcher rebuilding CSS forever is bad enough
  ;; to be worth four lines of insurance. defonce so repeated :configure runs
  ;; in one JVM don't stack up hooks.
  (.addShutdownHook (Runtime/getRuntime)
                    (Thread. ^Runnable
                             (fn []
                               (when-let [^Process p @watcher]
                                 (when (.isAlive p)
                                   (.destroyForcibly p)))))))

(defn watch-css
  "Build hook (:configure). Starts `tailwindcss --watch` for watch builds,
   replacing any child left over from a previous run in the same JVM."
  {:shadow.build/stage :configure}
  [build-state & _args]
  (when (and (not= :release (:shadow.build/mode build-state))
             ;; only a real `watch` has a devtools server; a one-shot compile
             ;; would exit before the child produced anything useful
             ((requiring-resolve 'shadow.cljs.devtools.server.runtime/get-instance)))
    (swap! watcher
           (fn [^Process prev]
             (when (and prev (.isAlive prev))
               (.destroyForcibly prev))
             (println "[tailwind] watching" css-input)
             ;; =always, not plain --watch: the child inherits the JVM's stdin,
             ;; and a plain --watch quits the moment that closes - which it has
             ;; whenever shadow runs detached, backgrounded or under CI.
             (spawn (command "--watch=always")))))
  build-state)

(defn compile-css
  "Build hook (:flush). One-shot compile for builds with no watcher running,
   minified for release."
  {:shadow.build/stage :flush}
  [build-state & _args]
  (let [^Process running @watcher]
    (when-not (and running (.isAlive running))
      (let [release? (= :release (:shadow.build/mode build-state))
            cmd      (if release? (command "--minify") (command))
            exit     (.waitFor (spawn cmd))]
        (when-not (zero? exit)
          (throw (ex-info (str "[tailwind] " (str/join " " cmd) " failed")
                          {:exit exit :cmd cmd})))
        (println "[tailwind] wrote" css-output
                 (if release? "(minified)" "")))))
  build-state)
