(ns com.rpl.repo-hygiene-test
  "Source-tree invariants that no runtime test would catch.

   These read the repo off disk rather than exercising code, so they need no
   Rama cluster, no network and no browser - the whole namespace runs in a
   couple of seconds under a plain `lein test`."
  (:require
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]))

;; Kept in step with the @source directives in src/css/main.css: a file the
;; extractor does not read cannot contribute classes, and a file it does read
;; must not contain a class name it is unable to see.
(def ^:private scanned-roots ["src/cljs" "src/clj"])

(def ^:private scanned-extensions #{".cljs" ".cljc" ".clj"})

(def interpolated-utility-re
  "Matches a Tailwind utility whose name is finished at runtime.

   The old CDN build generated CSS from the live DOM, so `(str \"text-\" color
   \"-500\")` worked. The CLI extracts class names from source *text* and never
   runs the app, so the same expression now yields no CSS at all and the element
   renders unstyled. Use `com.rpl.agent-o-rama.ui.common/accent`, or any lookup
   that returns whole class-name literals.

   Shape: a string literal whose final whitespace-delimited token is an
   incomplete utility - optional variants (`hover:`, `md:`), a known prefix,
   optional colour/side segments, a trailing dash - immediately followed by an
   interpolated expression.

   Deliberate blind spots, so a green run is not over-trusted. Prefixes that
   read as ordinary English words are omitted, because they are likelier to
   begin an id than a class: `h- w- p- m- z- top- ms- order- duration- delay-
   aspect- basis- leading- tracking-`. `from- via- to-` are accepted only with
   an explicit colour segment, so `(str \"from-\" start-date)` stays quiet.
   The one known false positive is `(str \"text-\" x)` used to build an id -
   `text-` earns its keep by covering six of the ten interpolations this check
   exists for, so the collision is accepted; rename the id if you hit it."
  #"\"(?:[^\"\n]*\s)?(?:[a-z][a-z0-9-]*:)*!?(?:(?:text|bg|border|ring|fill|stroke|divide|outline|accent|shadow|decoration|placeholder|caret|grid-cols|col-span|row-span|translate-x|translate-y|space-x|space-y|max-w|min-w|max-h|min-h)(?:-(?:x|y|s|e|t|r|b|l|offset|slate|gray|grey|zinc|neutral|stone|red|orange|amber|yellow|lime|green|emerald|teal|cyan|sky|blue|indigo|violet|purple|fuchsia|pink|rose|white|black|current|transparent|inherit|primary|secondary|base|info|success|warning|error))*|(?:from|via|to)(?:-(?:slate|gray|grey|zinc|neutral|stone|red|orange|amber|yellow|lime|green|emerald|teal|cyan|sky|blue|indigo|violet|purple|fuchsia|pink|rose|white|black|current|transparent|inherit|primary|secondary|base|info|success|warning|error))+)-\"[ \t\r\n]*[^\s\"\)\]\}]")

(def interpolated-arbitrary-value-re
  "Matches an arbitrary-value utility completed at runtime, e.g.
   `(str \"bg-[#\" hex \"]\")` or `(str \"w-[\" px \"px]\")`.

   Distinct from `interpolated-utility-re` because the literal ends at the
   opening bracket rather than at a dash. A *complete* arbitrary value is not
   matched: it carries its own closing `]` before the quote."
  #"\"(?:[^\"\n]*\s)?(?:[a-z][a-z0-9-]*:)*!?[a-z][a-z0-9-]*-\[[^\]\"\n]*\"[ \t\r\n]*[^\s\"\)\]\}]")

(defn- scanned-files []
  (for [root  scanned-roots
        ^java.io.File f (file-seq (io/file root))
        :when (.isFile f)
        :let  [n (.getName f)]
        :when (some #(str/ends-with? n %) scanned-extensions)]
    f))

(defn- hits-for [re]
  (for [^java.io.File f (scanned-files)
        m (re-seq re (slurp f))]
    (str (.getPath f) "  =>  " (pr-str m))))

(deftest tailwind-class-names-are-statically-visible
  (testing "the source tree the Tailwind CLI scans is non-empty"
    ;; Guards the check itself: a bad relative path would silently pass.
    (is (seq (scanned-files))
        (str "found no source files under " (pr-str scanned-roots)
             " - cwd is " (System/getProperty "user.dir"))))

  (testing "no utility name is completed at runtime"
    (let [hits (hits-for interpolated-utility-re)]
      (is (empty? hits)
          (str "Tailwind class name built at runtime. The CLI extracts from "
               "source text, so this emits no CSS and renders unstyled. Use "
               "common/accent or a lookup returning whole class literals.\n"
               (str/join \newline hits)))))

  (testing "no arbitrary value is completed at runtime"
    (let [hits (hits-for interpolated-arbitrary-value-re)]
      (is (empty? hits)
          (str "Tailwind arbitrary-value class built at runtime; the CLI "
               "cannot see it.\n"
               (str/join \newline hits))))))
