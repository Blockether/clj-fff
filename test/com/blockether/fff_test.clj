(ns com.blockether.fff-test
  (:require [clojure.data.json :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [com.blockether.fff :as fff])
  (:import [java.io File]
           [java.lang.foreign MemorySegment]
           [java.lang.invoke MethodHandle]
           [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- git-init!
  "fff honors `.gitignore` only inside a git work tree."
  [^File dir]
  (let [pb (doto (ProcessBuilder. ["git" "init" "--quiet"])
             (.directory dir))]
    (assert (zero? (.waitFor (.start pb))) "git init failed")))

(defn- temp-dir [prefix]
  (.toFile (Files/createTempDirectory prefix (make-array FileAttribute 0))))

(deftest library-specific-version-resource
  (testing "native resolution reads FFF_VERSION, never a generic VERSION resource"
    (let [resource (io/resource "FFF_VERSION")
          native-spec @(ns-resolve 'com.blockether.fff 'native-spec)]
      (is (some? resource))
      (is (= "FFF_VERSION" (:version-resource native-spec)))
      (is (= (str/trim (slurp (io/file "resources/FFF_VERSION")))
             (str/trim (slurp resource))))
      (is (nil? (io/resource "fff/VERSION")))
      (is (nil? (io/resource "VERSION"))))))

(deftest native-downcalls-cover-bound-handles
  ;; The JVM accepted list-directory, but a linked GraalVM image lacked its stub.
  (let [metadata (json/read-str
                  (slurp (io/resource "META-INF/native-image/com.blockether/fff/reachability-metadata.json"))
                  :key-fn keyword)
        carriers {MemorySegment "void*" Void/TYPE "void" Boolean/TYPE "jboolean"
                  Byte/TYPE "jbyte" Integer/TYPE "jint" Long/TYPE "jlong"}
        handles @(deref (ns-resolve 'com.blockether.fff 'handles))
        descriptors (into #{}
                          (map (fn [^MethodHandle handle]
                                 (let [signature (.type handle)]
                                   {:returnType (carriers (.returnType signature))
                                    :parameterTypes (mapv carriers (.parameterArray signature))})))
                          (vals handles))]
    (is (= descriptors (set (get-in metadata [:foreign :downcalls]))))))

(deftest binding-loads-and-searches
  (testing "real fff-c native binding: index, fuzzy search, glob, and grep"
    (let [^File dir (temp-dir "fff-src")]
      (spit (io/file dir "alpha.clj") "(ns alpha)
(defn hello [] :world)
")
      (spit (io/file dir "README.md") "hello fff
")
      (with-open [^com.blockether.fff.Fff idx (fff/create {:base-path (str dir) :watch? false :enable-content-indexing? true})]
        (is (fff/wait-for-scan idx 30000))
        (is (= (.getCanonicalPath dir) (.getCanonicalPath ^File (io/file (fff/base-path idx)))))
        (is (some #(= "alpha.clj" (:relative-path %)) (:items (fff/search idx {:query "alpha"}))))
        (is (some #(= "alpha.clj" (:relative-path %)) (:items (fff/glob idx {:pattern "*.clj"}))))
        (is (some #(= "alpha.clj" (:relative-path %)) (:matches (fff/grep idx {:query "defn" :page-limit 10}))))))))

(deftest literal-directory-scope
  (let [dir (temp-dir "fff-scope")
        scope "space [x]"
        rel (str scope "/child/file.txt")]
    (doseq [path [rel "space [x]2/child/file.txt" "other/space [x]/file.txt"]
            :let [file (io/file dir path)]]
      (io/make-parents file)
      (spit file "/src/\n"))
    (with-open [^com.blockether.fff.Fff idx (fff/create {:base-path (str dir) :ai-mode? true})]
      (is (fff/wait-for-scan idx 30000))
      (is (fff/contains-directory? idx scope))
      (is (not (fff/contains-directory? idx "space")))
      (is (= [rel] (mapv :relative-path (:items (fff/search idx {:query "child/file" :directory scope})))))
      (is (= [rel] (mapv :relative-path (:items (fff/glob idx {:pattern "child/**" :directory scope})))))
      (is (= [(str scope "/child")]
             (mapv :relative-path (:items (fff/search-directories idx {:directory scope})))))
      (is (= [rel] (mapv :relative-path (:matches (fff/grep idx {:query "/src/" :directory scope}))))))))

(deftest directory-and-mixed-searches
  (testing "directory searches retain empty directories and mixed searches preserve item kinds"
    (let [^File dir (temp-dir "fff-directories")]
      (.mkdirs (io/file dir "empty"))
      (.mkdirs (io/file dir "nested" "child"))
      (spit (io/file dir "nested" "child" "alpha.clj") "(ns alpha)\n")
      (with-open [^com.blockether.fff.Fff idx (fff/create {:base-path (str dir) :watch? false})]
        (is (fff/wait-for-scan idx 30000))
        (let [directories (fff/search-directories idx {:query "" :page-size 100})
              directory-paths (set (map :relative-path (:items directories)))
              mixed (fff/search-mixed idx {:query "" :page-size 100})
              mixed-by-path (into {} (map (juxt :relative-path identity) (:items mixed)))]
          (is (contains? directory-paths "empty"))
          (is (contains? directory-paths "nested"))
          (is (contains? directory-paths "nested/child"))
          (is (= (:count directories) (count (:items directories))))
          (is (<= (:count directories) (:total-matched directories)))
          (is (true? (get-in mixed-by-path ["empty" :directory?])))
          (is (false? (get-in mixed-by-path ["nested/child/alpha.clj" :directory?])))
          (is (= (:count mixed) (count (:items mixed))))
          (is (<= (:count mixed) (:total-matched mixed))))))))

(deftest follow-symlinks-option
  (testing "v2 create-options: :follow-symlinks? is accepted and follows a symlinked dir"
    (let [^File dir (temp-dir "fff-sym")
          real (io/file dir "real")]
      (.mkdirs real)
      (spit (io/file real "target.clj") "(ns target)\n")
      (Files/createSymbolicLink (.toPath (io/file dir "link"))
                                (.toPath real)
                                (make-array java.nio.file.attribute.FileAttribute 0))
      ;; Requires FffCreateOptions version 2 — an older native rejects this create.
      (with-open [^com.blockether.fff.Fff idx (fff/create {:base-path (str dir)
                                                           :follow-symlinks? true
                                                           :watch? false})]
        (is (fff/wait-for-scan idx 30000))
        ;; The file is reachable both directly and through the followed symlink.
        (is (some #(= "target.clj" (:file-name %)) (:items (fff/search idx {:query "target"}))))))))

(deftest respect-ignore-files-option
  (testing "v3 create-options: :respect-ignore-files? false indexes .gitignore'd files"
    (let [^File dir (temp-dir "fff-ignore")]
      ;; `.gitignore` is only honoured inside a git work tree.
      (.mkdirs (io/file dir ".git"))
      (spit (io/file dir ".gitignore") "hidden-by-ignore.clj\n")
      (spit (io/file dir "hidden-by-ignore.clj") "(ns hidden)\n")
      (spit (io/file dir "visible.clj") "(ns visible)\n")
      (with-open [^com.blockether.fff.Fff idx (fff/create {:base-path (str dir) :watch? false})]
        (is (fff/wait-for-scan idx 30000))
        (let [names (set (map :file-name (:items (fff/search idx {:query "" :page-size 100}))))]
          (is (contains? names "visible.clj"))
          (is (not (contains? names "hidden-by-ignore.clj")))))
      (with-open [^com.blockether.fff.Fff idx (fff/create {:base-path (str dir)
                                                           :watch? false
                                                           :respect-ignore-files? false})]
        (is (fff/wait-for-scan idx 30000))
        (let [names (set (map :file-name (:items (fff/search idx {:query "" :page-size 100}))))]
          (is (contains? names "visible.clj"))
          (is (contains? names "hidden-by-ignore.clj")))))))

(deftest default-exclude-globs
  (let [^File dir (temp-dir "fff-default-excludes")
        excluded [".git" "node_modules" "target" "build" "dist" "out"
                  ".gradle" ".m2" "__pycache__" ".venv" ".shadow-cljs"
                  "cljs-runtime" "vendor" ".next" ".cpcache" ".clj-kondo"
                  ".calva" ".lsp" ".rift"]
        paths (fn [idx]
                (set (map :relative-path (:items (fff/glob idx {:pattern "**" :limit 500})))))]
    (git-init! dir)
    (spit (io/file dir ".gitignore") "repositories/\n")
    (doseq [prefix ["" "repositories/app/"]
            name (conj excluded "src")]
      (let [file (io/file dir (str prefix name "/marker.clj"))]
        (io/make-parents file)
        (spit file "DEFAULTEXCLUDEMARKER\n")))
    (doseq [respect? [true false]]
      (testing (str "defaults prune root and re-included nested trees, respect=" respect?)
        (with-open [^com.blockether.fff.Fff idx
                    (fff/create {:base-path (str dir)
                                 :respect-ignore-files? respect?
                                 :unignore-globs ["repositories/**"]})]
          (is (fff/wait-for-scan idx 30000))
          (is (= #{"src/marker.clj" "repositories/app/src/marker.clj"}
                 (set (filter #(str/ends-with? % "/marker.clj") (paths idx)))))
          (is (= 2 (count (:matches (fff/grep idx {:query "DEFAULTEXCLUDEMARKER" :page-limit 100}))))))))
    (doseq [excludes [[] nil ["src/"]]]
      (testing (str "explicit excludes replace the defaults: " excludes)
        (with-open [^com.blockether.fff.Fff idx
                    (fff/create {:base-path (str dir) :exclude-globs excludes})]
          (is (fff/wait-for-scan idx 30000))
          (is (contains? (paths idx) "vendor/marker.clj"))
          (is (= (empty? excludes) (contains? (paths idx) "src/marker.clj"))))))))

(deftest ignore-overlay-options
  (testing "v4 create-options: custom ignore filenames, exclude + unignore globs"
    (let [^File dir (temp-dir "fff-overlay")
          _ (git-init! dir)
          paths (fn [idx]
                  (set (map :relative-path (:items (fff/glob idx {:pattern "**" :limit 500})))))]
      (spit (io/file dir ".gitignore") "vendor/\n.cpcache/\nsrc/.cpcache/\n")
      (spit (io/file dir ".rgignore") "generated/\n")
      (.mkdirs (io/file dir "vendor" "keep"))
      (.mkdirs (io/file dir "vendor" "drop"))
      (.mkdirs (io/file dir "generated"))
      (.mkdirs (io/file dir ".cpcache"))
      (.mkdirs (io/file dir "src" ".cpcache"))
      (spit (io/file dir "main.clj") "(ns main)\n")
      (spit (io/file dir "secret.pem") "key\n")
      (spit (io/file dir "generated" "out.clj") "(ns out)\n")
      (spit (io/file dir "vendor" "keep" "lib.clj") "(ns lib)\n")
      (spit (io/file dir "vendor" "drop" "junk.clj") "(ns junk)\n")
      (spit (io/file dir ".cpcache" "root.edn") "cache\n")
      (spit (io/file dir "src" ".cpcache" "nested.edn") "cache\n")

      (testing "no overlay: .rgignore is inert, vendor/ is dropped by .gitignore"
        (with-open [^com.blockether.fff.Fff idx (fff/create {:base-path (str dir) :watch? false})]
          (is (fff/wait-for-scan idx 30000))
          (let [ps (paths idx)]
            (is (contains? ps "generated/out.clj"))
            (is (not-any? #(str/starts-with? % "vendor/") ps)))))

      (testing "overlay: .rgignore honored, *.pem excluded, vendor/keep re-included"
        (with-open [^com.blockether.fff.Fff idx
                    (fff/create {:base-path (str dir)
                                 :watch? false
                                 :custom-ignore-filenames [".rgignore"]
                                 :exclude-globs ["*.pem"]
                                 :unignore-globs ["vendor/keep/**"
                                                  ".cpcache/**"
                                                  "src/.cpcache/**"]})]
          (is (fff/wait-for-scan idx 30000))
          (let [ps (paths idx)]
            (is (contains? ps "main.clj"))
            (is (contains? ps "vendor/keep/lib.clj"))
            (is (not (contains? ps "generated/out.clj")))
            (is (not (contains? ps "secret.pem")))
            (is (not (contains? ps "vendor/drop/junk.clj")))
            (is (not-any? #(str/includes? % ".cpcache") ps))))))))

(deftest grep-returns-native-context-lines
  (testing "context lines requested from fff-c reach Clojure instead of being dropped"
    (let [^File dir (temp-dir "fff-grep-context")]
      (spit (io/file dir "ctx.txt")
            (str/join "\n" ["L1" "L2" "L3 ZZNEEDLEZZ" "L4" "L5"]))
      (with-open [^com.blockether.fff.Fff idx (fff/create {:base-path (str dir)
                                                           :watch? false
                                                           :enable-content-indexing? true})]
        (is (fff/wait-for-scan idx 30000))
        (let [hit (first (:matches (fff/grep idx {:query "ZZNEEDLEZZ"
                                                  :page-limit 10
                                                  :before-context 2
                                                  :after-context 2})))]
          (is (some? hit))
          (is (= "L3 ZZNEEDLEZZ" (:line-content hit)))
          (is (= 3 (:line-number hit)))
          (is (= ["L1" "L2"] (:context-before hit)))
          (is (= ["L4" "L5"] (:context-after hit))))
        (testing "no context requested -> empty vectors, never nil"
          (let [hit (first (:matches (fff/grep idx {:query "ZZNEEDLEZZ" :page-limit 10})))]
            (is (= [] (:context-before hit)))
            (is (= [] (:context-after hit)))))))))

(deftest grep-enforced-time-budget-bounds-a-search-with-no-hits
  ;; vis#438: `:time-budget-ms` alone never stopped a page with no hits, so one
  ;; grep read every file of a large tree for minutes.
  (let [^File dir (temp-dir "fff-grep-budget")
        filler (str (apply str (repeat 4096 \x)) "\n")]
    (dotimes [i 10000] (spit (io/file dir (str "file-" i ".txt")) filler))
    (with-open [^com.blockether.fff.Fff idx (fff/create {:base-path (str dir)
                                                         :watch? false
                                                         :enable-content-indexing? false})]
      (is (fff/wait-for-scan idx 30000))
      (let [opts {:query "zzz-absent-literal" :page-limit 2000 :time-budget-ms 1}
            bounded (fff/grep idx (assoc opts :enforce-time-budget? true))
            unbounded (fff/grep idx opts)]
        (testing "enforced: the page stops early and returns a resume offset"
          (is (< (:total-files-searched bounded) 10000))
          (is (pos? (:next-file-offset bounded))))
        (testing "default: the budget waits for a first hit, so every file is read"
          (is (= 10000 (:total-files-searched unbounded)))
          (is (zero? (:next-file-offset unbounded))))))))

(deftest refresh-paths-shows-own-writes-without-a-rescan
  ;; vis#442: the read-your-writes `rescan!` of a large tree waited for the whole
  ;; content index, so it timed out at 30 s after every write.
  (let [^File dir (temp-dir "fff-refresh")
        edited (io/file dir "edited.txt")
        removed (io/file dir "removed.txt")
        added (io/file dir "nested/added.txt")]
    (spit edited "old text\n")
    (spit removed "removed marker\n")
    (with-open [^com.blockether.fff.Fff idx (fff/create {:base-path (str dir)
                                                         :watch? false
                                                         :enable-content-indexing? true})]
      (is (fff/wait-for-scan idx 30000))
      (spit edited "fresh edit\n")
      (io/make-parents added)
      (spit added "fresh file\n")
      (io/delete-file removed)
      (is (true? (fff/refresh-paths! idx [(str edited) (str added) (str removed)] 10000)))
      (testing "a repeated or empty refresh changes nothing"
        (is (true? (fff/refresh-paths! idx [(str edited) (str added) (str removed)] 10000)))
        (is (true? (fff/refresh-paths! idx [] 10000))))
      (let [hits (fn [query] (set (map :relative-path (:matches (fff/grep idx {:query query})))))]
        (is (= #{"edited.txt"} (hits "fresh edit")))
        (is (= #{"nested/added.txt"} (hits "fresh file")))
        (is (= #{} (hits "removed marker")))
        (is (= #{} (hits "old text")))))))

(deftest grep-reads-a-file-that-another-program-made-shorter
  ;; fff mapped a large file and kept the mapping. After a program made the file
  ;; shorter, the next grep read past the new end and SIGBUS ended the JVM.
  (let [^File dir (temp-dir "fff-shorter")
        target (io/file dir "notes.md")]
    (spit target (str/join (repeat 4096 "needle before the change\n")))
    (with-open [^com.blockether.fff.Fff idx (fff/create {:base-path (str dir)
                                                         :watch? false
                                                         :enable-content-indexing? true})]
      (is (fff/wait-for-scan idx 30000))
      (is (seq (:matches (fff/grep idx {:query "needle" :page-limit 10}))))
      (spit target "needle after\n")
      (is (= ["needle after"]
             (mapv :line-content (:matches (fff/grep idx {:query "needle" :page-limit 10}))))))))

(deftest list-directory-without-an-index
  (testing "stateless listing: bounded depth, ignore-aware, dotfiles on request"
    (let [^File dir (temp-dir "fff-list")]
      (git-init! dir)
      (spit (io/file dir ".gitignore") "ignored.txt\n")
      (spit (io/file dir "alpha.clj") "(ns alpha)\n")
      (spit (io/file dir "ignored.txt") "nope\n")
      (spit (io/file dir ".hidden") "psst\n")
      (.mkdirs (io/file dir "nested" "child"))
      (spit (io/file dir "nested" "child" "beta.clj") "(ns beta)\n")
      (let [names (fn [opts] (set (map :relative-path (fff/list-directory (str dir) opts))))]
        (is (= #{"alpha.clj" "nested"} (names {})))
        (is (contains? (names {:include-hidden? true}) ".hidden"))
        (is (contains? (names {:respect-ignore-files? false}) "ignored.txt"))
        (is (contains? (names {:max-depth 3}) "nested/child/beta.clj")))
      (let [entries (fff/list-directory (str dir))
            by-path (into {} (map (juxt :relative-path identity) entries))]
        (is (true? (:dir? (get by-path "nested"))))
        (is (false? (:dir? (get by-path "alpha.clj"))))
        (is (= "alpha.clj" (:name (get by-path "alpha.clj"))))
        (is (= 1 (:depth (get by-path "alpha.clj"))))
        (is (pos? (:size (get by-path "alpha.clj"))))
        (is (pos? (:modified (get by-path "alpha.clj"))))))))

(deftest list-directory-ignore-overlay
  ;; Cold Vis listings need the same ignore rules without a content index.
  (let [^File dir (temp-dir "fff-list-overlay")
        names (fn [opts] (set (map :relative-path (fff/list-directory (str dir) opts))))
        overlay {:custom-ignore-filenames [".rgignore"]
                 :exclude-globs ["blocked/" "*.secret"]
                 :unignore-globs ["vendor/**"]}]
    (git-init! dir)
    (spit (io/file dir ".gitignore") "vendor/\n")
    (spit (io/file dir ".rgignore") "hidden.txt\n")
    (.mkdirs (io/file dir "vendor" "deep"))
    (.mkdirs (io/file dir "blocked"))
    (doseq [path ["visible.txt" "hidden.txt" "key.secret" "vendor/keep.txt"
                  "vendor/deep/leaf.txt" "blocked/skip.txt"]]
      (spit (io/file dir path) "data\n"))
    (is (= #{"visible.txt" "vendor"} (names overlay)))
    (is (= #{"visible.txt" "vendor" "vendor/keep.txt" "vendor/deep"}
           (names (assoc overlay :max-depth 2))))
    (is (contains? (names (assoc overlay :max-depth 3)) "vendor/deep/leaf.txt"))
    (is (not (contains? (names (assoc overlay :respect-ignore-files? false)) "blocked")))
    (is (contains? (names (assoc overlay :respect-ignore-files? false)) "hidden.txt"))
    (is (contains? (names {}) "hidden.txt"))))

(deftest list-directory-in-a-filesystem-root-or-home
  (testing "the places an fff INDEX refuses: listing them still works"
    (is (seq (fff/list-directory "/")))
    (is (seq (fff/list-directory (System/getProperty "user.home") {:include-hidden? true})))
    (is (thrown? clojure.lang.ExceptionInfo (fff/list-directory "/definitely/not/here")))))
