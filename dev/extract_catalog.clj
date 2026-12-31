(ns extract-catalog
  "Extract metadata from PhotoCraft's Rust CommandSpec registry and control protocol.
   Usage: bb -cp dev -e '(require (quote extract-catalog)) (extract-catalog/-main \"/path/to/photocraft\" \"<sha>\")'
   or in a REPL: (load-file \"dev/extract_catalog.clj\") (extract-catalog/-main root sha).
   Works for the v0.24.6 layout: the engine crates moved to crates/engine-core,
   crates/engine-paint and crates/engine-vector; ids come from cmd!/spec!/spec(...) and
   CommandSpec literals, generated families (adjustments ADJ, preferences sections, stack
   modes, stylistic sets, character and paragraph styles, Filter Gallery artistic filters),
   and the ordered full registry list in crates/engine/src/install/command_ids.txt."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- locate [text fragment start] (str/index-of text fragment start))
(defn- quoted [text start]
  (when (and (< start (count text)) (= 34 (int (.charAt text start))))
    (when-let [end (locate text "\"" (inc start))]
      [(subs text (inc start) end) (inc end)])))
(defn- skip-space [text start]
  (loop [i start]
    (if (and (< i (count text)) (Character/isWhitespace (.charAt text i))) (recur (inc i)) i)))
(defn- fields [text start delimiter]
  (when-let [[id i] (quoted text (skip-space text start))]
    (let [i (skip-space text i)]
      (when (and (< i (count text)) (= delimiter (.charAt text i)))
        (when-let [[label end] (quoted text (skip-space text (inc i)))]
          [id label end])))))
(defn- escape-char [nx]
  (case (int nx) 110 (char 10) 116 (char 9) 114 (char 13) 48 (char 0) nx))
(defn- read-ordinary [text i n]
  (loop [j (inc i) out (StringBuilder.)]
    (if (>= j n)
      nil
      (let [c (.charAt text j) code (int c)]
        (cond
          (= code 92) (let [k (inc j)]
                        (if (< k n)
                          (do (.append out ^Character (escape-char (nth text k))) (recur (+ j 2) out))
                          nil))
          (= code 34) {:raw (subs text i (inc j)) :value (.toString out) :end (inc j)}
          :else (do (.append out c) (recur (inc j) out)))))))
(defn- parse-string-token [text start]
  (let [i (skip-space text start) n (count text)]
    (cond
      (>= i n) nil
      (= 114 (int (.charAt text i)))
      (let [q (locate text "\"" i)]
        (if (and q (every? #(= 35 (int (.charAt text %))) (range (inc i) q)))
          (let [hashes (subs text (inc i) q) close (locate text (str "\"" hashes) (inc q))]
            (if close
              (let [end (+ close 1 (count hashes))]
                {:raw (subs text i end) :value (subs text (inc q) close) :end end})
              nil))
          nil))
      (= 34 (int (.charAt text i))) (read-ordinary text i n)
      :else nil)))
(defn- params-doc [text start end]
  (loop [i start]
    (if (>= i end)
      nil
      (let [c (int (.charAt text i))]
        (cond
          (or (= c 114) (= c 34))
          (if-let [tok (parse-string-token text i)]
            (if (str/starts-with? (:value tok) "{")
              (:value tok)
              (recur (max (inc i) (:end tok))))
            (recur (inc i)))
          :else (recur (inc i)))))))

(defn- const-map [text]
  (into {}
        (for [[_ n v] (re-seq #"(?:pub(?:\([^)]*\))?\s+)?const\s+([A-Z][A-Z0-9_]*)\s*:\s*&str\s*=\s*\"([^\"]+)\"\s*;" text)]
          [(keyword n) v])))
(defn- ident [text start]
  (let [m (re-find #"^[A-Za-z_][A-Za-z0-9_]*" (subs text start (min (count text) (+ start 80))))]
    (when m [m (+ start (count m))])))
(defn- first-arg [text open consts]
  (let [s (skip-space text open) n (count text)]
    (when (< s n)
      (if (= 34 (int (.charAt text s)))
        (when-let [tok (parse-string-token text s)]
          [(:value tok) (:end tok)])
        (when-let [[sym end] (ident text s)]
          (when-let [cv (consts (keyword sym))]
            [cv end]))))))
(defn- second-arg-string [text after-first n]
  (let [comma (skip-space text after-first)]
    (when (and (< comma n) (= 44 (int (.charAt text comma))))
      (let [s (skip-space text (inc comma))]
        (when (< s n)
          (when-let [tok (parse-string-token text s)]
            [(:value tok) (:end tok)]))))))
(defn- spec-entry [text at consts source prefix]
  (let [open (locate text "(" at)
        n (count text)
        [v1 e1] (when open (first-arg text (inc open) consts))]
    (when (and v1 e1)
      (when-let [[label e2] (second-arg-string text e1 n)]
        (let [doc (or (params-doc text e2 (min n (+ e2 1600))) "See upstream CommandSpec")]
          {:id (str prefix v1) :label label :params-doc doc :source source})))))
(defn- macro-positions [text marker]
  (let [ml (count marker) n (count text)]
    (loop [from 0 out []]
      (if-let [i (locate text marker from)]
        (let [prev (when (pos? i) (int (.charAt text (dec i))))
              boundary? (or (nil? prev) (not (or (<= 48 prev 57) (<= 65 prev 90) (<= 97 prev 122))))]
          (recur (+ i ml) (if boundary? (conj out i) out)))
        out))))
(defn- scan-macros [text consts source]
  (for [[macro prefix mark?] [["cmd" "" true] ["filter_cmd" "" true] ["style_cmd" "layer.layerStyle." true]
                              ["spec" "" true] ["spec" "" false]]
        :let [marker (if mark? (str macro "!") (str macro "("))]
        at (macro-positions text marker)
        :let [e (spec-entry text at consts source prefix)]
        :when e]
    e))
(defn- scan-structs [text consts source]
  (for [op (loop [from 0 out []]
             (if-let [i (locate text "CommandSpec" from)]
               (let [op (skip-space text (+ i (count "CommandSpec")))]
                 (recur (inc i) (if (and (< op (count text)) (= 123 (int (.charAt text op))))
                                  (conj out op) out)))
               out))
        :let [close (when op (locate text "}" op))
              block (when (and op close) (subs text op close))
              idm (when block (or (second (re-find #"id\s*:\s*\"([^\"]+)\"" block))
                                  (when-let [[_ sym] (re-find #"id\s*:\s*([A-Z][A-Z0-9_]*)\s*," block)]
                                    (get consts (keyword sym)))))
              lblm (when block (second (re-find #"label\s*:\s*\"([^\"]+)\"" block)))
              docm (when block (or (second (re-find #"params\s*:\s*r#+\"(.*?)\"#+" block))
                                   (second (re-find #"params\s*:\s*\"([^\"]*)\"" block))
                                   "See upstream CommandSpec"))]
        :when (and idm (str/includes? idm "."))]
    {:id idm :label (or lblm "") :params-doc docm :source source}))
(defn- test-file? [^java.io.File f]
  (let [p (str (.getPath f))]
    (or (str/ends-with? p "_tests.rs") (str/includes? p "/tests/") (str/includes? p "/tests.")
        (str/ends-with? p "/tests.rs") (str/ends-with? p "_test.rs") (str/includes? p "test_util"))))
(defn- read-file [root rel]
  (let [f (io/file root rel)]
    (when (.isFile f) (slurp f))))
(defn- generated-macros [root]
  (let [prefs (read-file root "crates/engine-core/src/prefs/cmds.rs")
        layer-menu (read-file root "crates/engine-core/src/cmd/layer_menu_cmds.rs")
        type-extra (read-file root "crates/engine-core/src/cmd/type_extra_cmds.rs")
        type-styles (read-file root "crates/engine-vector/src/cmd/type_styles_cmds.rs")
        artistic (read-file root "crates/algo/src/artistic.rs")]
    (concat
     (for [[_ id label] (re-seq #"section!\(\s*\"([^\"]+)\"\s*,\s*\"([^\"]+)\"" (or prefs ""))]
       {:id id :label label :params-doc "{}" :source "prefs/cmds.rs"})
     (for [[_ key label] (re-seq #"stack_spec!\(\s*\"([^\"]+)\"\s*,\s*\"([^\"]+)\"" (or layer-menu ""))]
       {:id (str "layer.smartObjects.stackMode." key) :label label
        :params-doc "{\"layer\":id?}" :source "layer_menu_cmds.rs"})
     (when (and type-extra (str/includes? type-extra "stylistic_sets!"))
       (for [n (range 1 21)]
         {:id (str "type.openType.stylisticSets.set" n) :label (str "Set " n)
          :params-doc "{\"layer\":id? or \"layers\":[id,…]? (default selected Type layers),\"on\":bool? (default: toggle representative),\"range\":[startChar,endChar]? (single layer; default all)}"
          :source "type_extra_cmds.rs"}))
     (when type-styles
       (for [[prefix noun] [["type.characterStyle" "Character"] ["type.paragraphStyle" "Paragraph"]]
             [suffix label params] [["new" (str "New " noun " Style") "{...}"]
                                    ["duplicate" "Duplicate Style" "{\"id\":u32}"]
                                    ["delete" "Delete Style" "{\"id\":u32} (text keeps its formatting as overrides)"]
                                    ["rename" "Rename Style" "{\"id\":u32,\"name\":str}"]
                                    ["set" (str noun " Style Options") "{...}"]
                                    ["apply" (str "Apply " noun " Style") "{...}"]
                                    ["redefine" (str "Redefine " noun " Style") "{...}"]
                                    ["clearOverride" "Clear Override" "{...}"]
                                    ["list" (str "List " noun " Styles") "{...}"]]]
         {:id (str prefix "." suffix) :label label :params-doc params :source "type_styles_cmds.rs"}))
     (when artistic
       (for [[_ key label params] (re-seq #"=\"([a-zA-Z]+)\"\s*,\s*\"([^\"]+)\"\s*,\s*\"[^\"]+\"\s*,\s*r#\"(.*?)\"#" artistic)]
         {:id (str "filter.gallery." key) :label label :params-doc params :source "artistic.rs"})))))
(defn- adjustments-file [root]
  (or (first (filter #(.isFile %) [(io/file root "crates/engine-core/src/cmd/table/image/adjustments.rs")
                                   (io/file root "crates/engine/src/cmd.rs")
                                   (io/file root "crates/engine/src/commands.rs")]))
      (throw (ex-info "No ADJ table file in source" {:root root}))))
(defn- generated-adjustments [root]
  (let [file (adjustments-file root) text (slurp file)
        from (locate text "const ADJ:" 0)
        to (when from (locate text "for &(kind, label, params) in ADJ" from))
        table (if (and from to) (subs text (+ from (count "const ADJ:")) to) "")
        rows (loop [from 0 out []]
               (if-let [open (locate table "(" from)]
                 (let [start (skip-space table (inc open))
                       data (fields table start \,)
                       after (when data (skip-space table (nth data 2)))
                       tok (when (and after (< after (count table)) (= 44 (int (.charAt table after))))
                             (parse-string-token table (inc after)))]
                   (recur (inc open) (if (and data tok)
                                       (conj out [(first data) (second data) (:value tok)]) out)))
                 out))]
    (for [[kind label params] rows prefix ["layer.newAdjustmentLayer." "image.adjustments."]]
      {:id (str prefix kind) :label label :params-doc params :source (str (.getName file) ":ADJ")})))
(defn- control-methods [text]
  (let [from (locate text "const METHODS" 0)]
    (if from
      (let [open (locate text "= &[" from)
            close (when open (locate text "];" open))
            body (when (and open close) (subs text open close))]
        (if body
          (->> (re-seq #"\"([A-Za-z0-9_.]+)\"" body) (mapv second) distinct sort vec)
          []))
      [])))
(defn- control-protocol-text [root]
  (let [control-file (io/file root "crates/ui-egui/src/control.rs")
        control-dir (io/file root "crates/ui-egui/src/control")
        parts (if (.isDirectory control-dir)
                (->> (file-seq control-dir)
                     (filter #(.isFile ^java.io.File %))
                     (filter #(str/ends-with? (.getName ^java.io.File %) ".rs"))
                     (remove #(str/includes? (.getName ^java.io.File %) "test"))
                     (sort-by #(.getPath ^java.io.File %)))
                [])]
    (str/join "\n" (map slurp (cons control-file parts)))))
(defn- registry-ids [root]
  (some-> (read-file root "crates/engine/src/install/command_ids.txt")
          str/split-lines
          (->> (map str/trim))
          (->> (remove str/blank?))))
(defn- cargo-version [root]
  (some-> (read-file root "Cargo.toml")
          (->> (re-find #"(?m)^version\s*=\s*\"([^\"]+)\""))
          second))
(defn extract [root revision]
  (let [files (->> (filter #(.isDirectory (io/file root %))
                           ["crates/engine-core/src" "crates/engine-paint/src" "crates/engine-vector/src"
                            "crates/engine/src"])
                   (mapcat #(file-seq (io/file root %)))
                   (filter #(and (.isFile %) (str/ends-with? (.getName %) ".rs") (not (test-file? %)))))
        consts (reduce (fn [m f] (merge m (const-map (slurp f)))) {} files)
        scanned (concat (mapcat #(scan-macros (slurp %) consts (.getName %)) files)
                        (mapcat #(scan-structs (slurp %) consts (.getName %)) files)
                        (generated-macros root)
                        (generated-adjustments root))
        deduped (reduce (fn [m e]
                          (update m (:id e)
                                  (fn [old]
                                    (if (and old (not= "See upstream CommandSpec" (:params-doc old)))
                                      old e))))
                        {} scanned)
        registry (registry-ids root)
        all-ids (sort (into (set (map :id scanned)) (set registry)))
        commands (mapv (fn [id]
                         (or (get deduped id)
                             {:id id
                              :label (last (str/split id #"\."))
                              :params-doc "See upstream CommandSpec"
                              :source "command_ids.txt"}))
                       (filter #(str/includes? % ".") all-ids))
        methods (control-methods (control-protocol-text root))]
    {:source "photocraft/crates/engine-core/src (CommandSpec, cmd!, spec!, ADJ), crates/engine-paint/src, crates/engine-vector/src, crates/engine/src/install/command_ids.txt"
     :control-source "photocraft/crates/ui-egui/src/control.rs"
     :reference-version (or (cargo-version root) "unknown")
     :reference-revision (or revision "unknown")
     :commands commands
     :methods methods}))
(defn -main [& [root revision]]
  (when-not root (throw (ex-info "Pass PhotoCraft source root" {})))
  (let [out (extract root revision)]
    (when (or (empty? (:commands out)) (empty? (:methods out)))
      (throw (ex-info "Incomplete extraction" {:commands (count (:commands out)) :methods (count (:methods out))})))
    (spit "resources/hive_photocraft/catalog.edn"
          (str ";; Generated by dev/extract_catalog.clj; do not edit by hand.\n"
               (pr-str out) "\n"))
    (println "Extracted" (count (:commands out)) "commands and" (count (:methods out)) "control methods"
             "at revision" (:reference-revision out) "version" (:reference-version out))))