(ns hive-photocraft.headless-lifecycle-test
  "The life of the photocraft-cli child: hang, crash, late install, choice of version, reload,
   second initialize!. Every program here is hive-photocraft.fake-cli; no real one is started."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [hive-addon.protocol :as addon]
            [hive-photocraft.addon :as pc]
            [hive-photocraft.fake-cli :as fake]
            [hive-photocraft.transport :as port]
            [hive-photocraft.transport.headless :as headless]
            [malli.core :as m]))

(def no-env (constantly nil))

(defn- mounted
  "An initialized addon with `config` and nothing from this machine's environment."
  [config]
  (doto (pc/addon-ctor (merge {:getenv no-env} config)) (addon/initialize! {})))

(defn- transport [a] (get-in a [:config :transport]))

(defn- call
  "One file.new whose params carry `word` for the fake program."
  [a word]
  (pc/call (:config a) {"id" 1 "engine_command" "file.new" "params" {"word" word}}))

(defn- hint [r] (str (get-in r [:error :hint])))

(defn- doctor [a] (:ok (pc/doctor (:config a))))

(def works {:ok {"id" 1 "ok" true "result" {"program" "0.24.6"}}})

(deftest a-child-that-hangs-is-ended-and-replaced
  (let [dir (fake/tmp-dir) a (mounted {:cli (fake/install! dir "0.24.6") :timeout-ms 700})]
    (try
      (let [r (fake/within 8000 #(call a "hang"))]
        (is (not= :blocked r) "the call has a time limit")
        (is (str/includes? (hint r) "700 ms")))
      (is (fake/gone? (first (fake/pids dir))) "the hung child was ended")
      (is (= works (fake/within 8000 #(call a "echo"))) "the next call works")
      (finally (fake/within 3000 #(addon/shutdown! a)) (fake/kill-all! dir)))))

(deftest a-running-call-blocks-neither-health-nor-shutdown
  (let [dir (fake/tmp-dir)
        a (mounted {:cli (fake/install! dir "0.24.6") :timeout-ms 60000})
        running (future (call a "hang"))
        _ (Thread/sleep 1500)
        queued (future (call a "echo"))]
    (Thread/sleep 300)
    (try
      (is (= :ok (:status (fake/within 1500 #(addon/health a)))))
      (is (nil? (fake/within 4000 #(addon/shutdown! a))))
      (is (:error (deref running 4000 nil)) "the running call answers with an error")
      (is (:error (deref queued 4000 nil)) "a waiting call starts no child after shutdown!")
      (is (= 1 (count (fake/pids dir))))
      (is (every? fake/gone? (fake/pids dir)))
      (finally (fake/kill-all! dir)))))

(deftest a-child-that-never-greets-is-ended
  (let [dir (fake/tmp-dir) a (mounted {:cli (fake/install! dir "0.24.6-mute") :start-timeout-ms 1500})]
    (try
      (is (:error (fake/within 8000 #(call a "echo"))))
      (is (every? fake/gone? (fake/pids dir)))
      (finally (fake/kill-all! dir)))))

(deftest a-child-that-dies-is-started-again
  (let [dir (fake/tmp-dir) a (mounted {:cli (fake/install! dir "0.24.6")})]
    (try
      (is (str/includes? (hint (call a "die")) "exit 3"))
      (is (= works (call a "echo")))
      (testing "also when it dies between two calls, and the loss of its documents is told"
        (fake/kill-all! dir)
        (is (every? fake/gone? (fake/pids dir)))
        (is (= works (call a "echo")))
        (is (str/includes? (:hint (doctor a)) "documents")))
      (finally (addon/shutdown! a) (fake/kill-all! dir)))))

(deftest a-program-installed-after-a-failed-start-is-used
  (let [dir (fake/tmp-dir) a (mounted {:cli (str dir "/" fake/program-name)})]
    (try
      (is (str/includes? (hint (call a "echo")) "Cannot start"))
      (is (= :degraded (:status (addon/health a))))
      (fake/install! dir "0.24.6")
      (is (= :ok (:status (addon/health a))))
      (is (= works (call a "echo")))
      (finally (addon/shutdown! a) (fake/kill-all! dir)))))

(deftest an-old-program-first-on-the-path-is-passed-over
  (let [old (fake/tmp-dir) new (fake/tmp-dir)
        _ (fake/install! old "0.20.0")
        new-cli (fake/install! new "0.24.6")
        a (mounted {:getenv {"PATH" (str "/nonexistent:" old ":" new)}})]
    (try
      (is (= works (call a "echo")))
      (is (= new-cli (:cli (port/describe (transport a)))))
      (is (empty? (fake/pids old)) "the old one served nothing")
      (is (str/includes? (:hint (doctor a)) "0.20.0") "doctor names it")
      (finally (addon/shutdown! a) (fake/kill-all! old) (fake/kill-all! new)))))

(deftest an-old-program-alone-is-refused-by-name-and-version
  (let [old (fake/tmp-dir) cli (fake/install! old "0.20.0")]
    (doseq [config [{:getenv {"PATH" old}} {:cli cli} {:getenv {"PHOTOCRAFT_CLI" cli}}]
            :let [a (mounted config) h (hint (call a "echo"))]]
      (is (str/includes? h (str cli " (0.20.0)")))
      (is (str/includes? h "0.24.6"))
      (is (empty? (fake/pids old)))
      (is (= :degraded (:status (addon/health a))))
      (is (str/includes? (:hint (doctor a)) "0.20.0"))
      (addon/shutdown! a))
    (fake/kill-all! old)))

(deftest health-and-doctor-start-no-session
  (let [dir (fake/tmp-dir) a (mounted {:cli (fake/install! dir "0.24.6")})]
    (is (= :ok (:status (addon/health a))))
    (is (= "0.24.6" (:program-version (doctor a))) "doctor asks for the version")
    (is (empty? (fake/pids dir)))
    (addon/shutdown! a)))

(deftest a-missing-program-is-named-by-health-and-doctor
  (doseq [[config named] [[{:cli "/nonexistent/photocraft-cli"} "/nonexistent/photocraft-cli"]
                          [{} "photocraft-cli"]]
          :let [a (mounted config)
                health (addon/health a)]]
    (is (= :degraded (:status health)))
    (doseq [h [(get-in health [:details :hint]) (:hint (doctor a))]]
      (is (str/includes? (str h) (str "Cannot start " named)))
      (is (str/includes? (str h) "0.24.6"))
      (is (not (str/includes? (str h) "calls run"))))))

(deftest a-second-initialize-leaves-one-child
  (let [dir (fake/tmp-dir) a (mounted {:cli (fake/install! dir "0.24.6")})]
    (try
      (is (= works (call a "echo")))
      (addon/initialize! a {})
      (is (= works (call a "echo")))
      (is (= 1 (count (remove fake/gone? (fake/pids dir)))))
      (addon/shutdown! a)
      (is (every? fake/gone? (fake/pids dir)))
      (finally (fake/kill-all! dir)))))

(deftest shutdown-ends-the-child-after-the-protocols-were-loaded-again
  (let [dir (fake/tmp-dir)
        a (mounted {:cli (fake/install! dir "0.24.6")})
        before (mapv (fn [v] [v @v]) (vals (ns-interns 'hive-photocraft.transport)))]
    (is (= works (call a "echo")))
    (try
      (require 'hive-photocraft.transport :reload)
      (addon/shutdown! a)
      (is (every? fake/gone? (fake/pids dir)))
      (finally
        ;; The loaded namespaces still implement the first protocols: put those back.
        (doseq [[v value] before] (alter-var-root v (constantly value)))
        (fake/kill-all! dir)))))

(deftest a-picture-answer-keeps-its-text
  (let [dir (fake/tmp-dir) a (mounted {:cli (fake/install! dir "0.24.6")})]
    (try (is (= {"width" 40} (get-in (call a "picture") [:ok "result"])))
         (finally (addon/shutdown! a) (fake/kill-all! dir)))))

(deftest a-picture-with-a-path-is-written-by-doc-export
  (is (= {"name" "doc_export" "arguments" {"path" "/tmp/a.png"}}
         (headless/headless-tool-call {"method" "ui.screenshot" "params" {"path" "/tmp/a.png"}})))
  (is (= {"name" "render_preview" "arguments" {"max_side" 64}}
         (headless/headless-tool-call {"method" "ui.screenshot" "params" {"max_side" 64}}))))

(deftest a-method-that-needs-the-window-is-refused-with-the-reason
  (let [dir (fake/tmp-dir) a (mounted {:cli (fake/install! dir "0.24.6")})
        r (pc/control (:config a) {"id" 1 "method" "app.quit" "params" {}})]
    (is (= :photocraft/needs-window (get-in r [:error :kind])))
    (is (str/includes? (hint r) ":control-port"))
    (is (empty? (fake/pids dir)))
    (addon/shutdown! a) (fake/kill-all! dir)))

(deftest the-declared-contracts-are-true
  (let [output (fn [f] (-> (get-in (m/function-schemas) ['hive-photocraft.transport.headless f :schema])
                           m/form last))]
    (is (m/validate (output 'headless-tool-call)
                    (headless/headless-tool-call {"method" "engine.execute" "params" {"command" "c"}})))
    (doseq [reply [{"error" {"message" "bad"}} {"result" {"isError" true "content" [{"text" "x"}]}}
                   {"result" {"content" [{"type" "text" "text" "1"}]}}]]
      (is (m/validate (output 'mcp-result) (headless/mcp-result reply))))))
