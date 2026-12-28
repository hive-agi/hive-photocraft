(ns hive-photocraft.headless-test
  "Windowless MCP stdio transport, doctor version reporting and transport precedence."
  (:require [clojure.test :refer [deftest is testing]]
            [hive-addon.protocol :as addon]
            [hive-photocraft.addon :as pc]
            [hive-photocraft.transport :as port]
            [hive-photocraft.transport.headless :as headless]
            [hive-photocraft.transport.socket :as socket]
            [hive-photocraft.stub :as stub]
            [clojure.string :as str]))

(def ^:private fake-token (apply str (repeat 64 "a")))

(deftest tool-call-mapping
  (testing "engine.execute maps to command_run with id and params"
    (is (= {"name" "command_run"
            "arguments" {"id" "file.new" "params" {"width" 64}}}
           (headless/headless-tool-call {"id" 1 "method" "engine.execute"
                                         "params" {"command" "file.new" "params" {"width" 64}}}))))
  (testing "catalogued control methods map to their MCP tools"
    (is (= "doc_inspect" (get (headless/headless-tool-call {"method" "document.inspect" "params" {}}) "name")))
    (is (= "command_list" (get (headless/headless-tool-call {"method" "engine.commands" "params" {}}) "name"))))
  (testing "an unmapped method goes to command_run (refused headless, never a silent success)"
    (is (= "command_run" (get (headless/headless-tool-call {"method" "ui.menu.invoke" "params" {"id" "x"}}) "name")))))

(deftest mcp-result-shapes
  (is (= {:ok {"document" 0}} (headless/mcp-result {"result" {"content" [{"text" "{\"document\":0}"}]}})))
  (is (= {:ok "plain text"} (headless/mcp-result {"result" {"content" [{"text" "plain text"}]}})))
  (is (= {:ok "flattened preview"}
         (headless/mcp-result {"result" {"content" [{"type" "image" "data" "QUJD"} {"type" "text" "text" "flattened preview"}]}})))
  (is (= {:error {:kind :photocraft/upstream-error :hint "bad command"}}
         (headless/mcp-result {"result" {"isError" true "content" [{"text" "bad command"}]}})))
  (is (= {:error {:kind :photocraft/upstream-error :hint "photocraft-cli mcp: nope"}}
         (headless/mcp-result {"error" {"code" -32602 "message" "nope"}}))))

(deftest doctor-names-versions-and-mismatch
  (let [matching (reify port/TransportInfo
                   (describe [_] {:kind :headless :available? true :cli "photocraft-cli"
                                  :program-version "0.24.6"}))
        newer (reify port/TransportInfo
                (describe [_] {:kind :headless :available? true :cli "photocraft-cli"
                               :program-version "0.25.0"}))
        catalogue (get-in (pc/doctor {}) [:ok :catalogue-version])]
    (testing "catalogue version and revision are reported"
      (is (= "0.24.6" catalogue))
      (is (= "3d66f4ef4448acd3ff969884df052d4b" (subs (get-in (pc/doctor {}) [:ok :catalogue-revision]) 0 32))))
    (testing "matching program version has no mismatch"
      (let [{:keys [ok]} (pc/doctor {:transport matching})]
        (is (= "0.24.6" (:program-version ok)))
        (is (false? (:version-mismatch? ok)))
        (is (= :headless (:transport ok)))
        (is (re-find #"mcp --headless" (:hint ok)))))
    (testing "differing program version gives a clear hint naming both"
      (let [{:keys [ok]} (pc/doctor {:transport newer})]
        (is (true? (:version-mismatch? ok)))
        (is (re-find #"0\.24\.6" (:hint ok)))
        (is (re-find #"0\.25\.0" (:hint ok)))
        (is (re-find #"regenerate" (:hint ok)))))))

(deftest socket-describe-never-leaks-token
  (let [none (socket/socket-transport {:port 7878 :token-ref {:scheme :env :name "PHOTOCRAFT_CONTROL_TOKEN"}})
        file (socket/socket-transport {:port 7878 :token-ref {:scheme :file :path "/nonexistent/token"}})
        summary (dissoc (port/describe none) :token)]
    (is (map? summary))
    (is (not (re-find #"token" (pr-str summary))) "describe has no token field unless configured/checked")
    (is (not= :configured (get-in (port/describe file) [:token :status])) "a missing file is not configured")
    (is (not (str/includes? (pr-str (port/describe file)) fake-token)))))

(deftest a-token-pasted-as-a-path-is-refused-and-not-printed
  (doseq [path [fake-token (str "/tmp/" fake-token) (str fake-token "\n")]
          :let [e (try (socket/socket-transport {:port 7878 :token-ref {:scheme :file :path path}})
                       (catch clojure.lang.ExceptionInfo e e))]]
    (is (= :photocraft/unauthorized (:kind (ex-data e))))
    (is (not (str/includes? (pr-str e) fake-token)))))

(deftest transport-precedence
  (let [injected (stub/stub {:ok {"id" 1 "ok" true}})
        cfg-inj (pc/addon-ctor {:transport injected})
        cfg-headless (pc/addon-ctor {})]
    (testing "an injected transport wins"
      (is (identical? injected (get-in cfg-inj [:config :transport]))))
    (testing "with neither transport nor control-port, the headless transport is the default"
      (is (satisfies? port/ControlTransport (get-in cfg-headless [:config :transport])))
      (is (= :headless (:kind (port/describe (get-in cfg-headless [:config :transport]))))))
    (testing "control-port still resolves the window socket (token required)"
      (is (= :photocraft/unauthorized
             (try (pc/addon-ctor {:control-port 7878}) nil
                  (catch clojure.lang.ExceptionInfo e (:kind (ex-data e)))))))
    (testing "a headless CLI that cannot start refuses as a value at the boundary"
      (let [handler (:handler (first (addon/tools (pc/addon-ctor {:cli "/definitely/not/photocraft-cli"}))))]
        (is (= :photocraft/headless-unavailable
               (get-in (handler {"command" "call" "id" 1 "engine_command" "file.new" "params" {}}) [:error :kind])))))))
