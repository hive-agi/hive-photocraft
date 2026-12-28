(ns hive-photocraft.addon
  "JVM IAddon boundary. Construct with an injected transport; no network side effects
   at initialization. The portable core handles validation, this boundary routes
   effects and gives refusals their user-facing wording."
  (:require [hive-addon.protocol :as addon]
            [hive-photocraft.catalog :as inventory]
            [hive-photocraft.core :as core]
            [hive-photocraft.transport :as transport]
            [hive-help.core :as help]
            [malli.core :as m]
            [hive-photocraft.schema :as s]
            [hive-photocraft.transport.socket :as socket]
            [clojure.string :as str]
            [hive-photocraft.transport.headless :as headless]))

(defn catalog
  "List the source-extracted engine commands and control methods."
  [_]
  {:ok (inventory/load-catalog)})

(def ^:private version-mismatch-hint
  "Catalogue version %s differs from the PhotoCraft program %s: use photocraft-cli %s, or, for a newer program, regenerate the catalogue (dev/extract_catalog.clj at that tag).")

(defn- headless-hint
  "Why the windowless transport cannot run, or what runs, what was passed over and what was lost."
  [{:keys [available? cli hint skipped last-end]}]
  (if (false? available?)
    hint
    (str/join " " (remove nil? [(str "Headless: calls run `" cli " mcp --headless`, no window, no port, no token.")
                                skipped last-end]))))

(defn- report
  "doctor's answer from what the transport remembers; starts nothing, so health can use it."
  [config]
  (let [catalog (inventory/load-catalog)
        catalog-version (:reference-version catalog)
        catalog-revision (:reference-revision catalog)
        info (when (and (:transport config) (satisfies? transport/TransportInfo (:transport config)))
               (transport/describe (:transport config)))
        program-version (:program-version info)
        mismatch? (boolean (and program-version (or (nil? catalog-version) (not= program-version catalog-version))))
        token (:token info)
        kind (cond (nil? (:transport config)) :absent (:kind info) (:kind info) :else :injected)
        base-hint (cond
                    (= kind :headless) (headless-hint info)
                    (= kind :absent) "No control transport is configured. Set :control-port with a :token-ref secret reference for a running PhotoCraft window, or install photocraft-cli 0.24.6 on PATH and set :cli / PHOTOCRAFT_CLI for the headless transport (no window)."
                    :else "Injected control transport is available.")
        version-hint (when mismatch?
                       (format version-mismatch-hint (or catalog-version "unknown") program-version (or catalog-version "of the catalogue")))]
    {:ok (cond-> {:catalog-present? (boolean catalog)
                  :transport-present? (boolean (:transport config))
                  :transport kind
                  :version "0.2.0"
                  :program-version program-version
                  :catalogue-version catalog-version
                  :catalogue-revision catalog-revision
                  :version-mismatch? mismatch?
                  :hint (if version-hint (str version-hint " " base-hint) base-hint)}
           (= kind :headless) (assoc :cli (:cli info) :available? (:available? info))
           token (assoc :token (cond-> (select-keys token [:status])
                                 (:hint token) (assoc :hint (:hint token)))
                        :hint (case (:status token)
                                :configured (if version-hint (str version-hint " " base-hint) base-hint)
                                :none (str "token wanted, none configured for the window transport: set :token-ref {:scheme :env :name \"PHOTOCRAFT_CONTROL_TOKEN\"} or {:scheme :file :path \"...\"}; or use the headless transport. " base-hint)
                                (:token-missing :token-refused) (str (:hint token) " " base-hint)
                                base-hint)))}))

(defn doctor
  "Report the transport, program version, catalogue version and a clear hint when they differ or
   the program cannot run. Asks the installed programs for their versions; opens no session."
  [config]
  (let [t (:transport config)]
    (when (and t (satisfies? transport/TransportProbe t)) (transport/probe! t)))
  (report config))

(defn- send!
  "Send one request through the transport, converting a thrown transport error (for example a
   headless CLI that cannot start) into a refusal value at the boundary."
  [transport request]
  (try
    (transport/send-request transport request)
    (catch Exception e
      (let [data (ex-data e)]
        (if (:kind data)
          {:error {:kind (:kind data) :hint (or (:hint data) (ex-message e))}}
          {:error {:kind :photocraft/transport-failed :hint (str "PhotoCraft transport failed: " (ex-message e))}})))))

(defn call
  "Validate one engine command then send it through the installed transport exactly once."
  [config {:strs [id engine_command params]}]
  (let [prepared (core/execute (inventory/load-catalog) id engine_command params)]
    (cond
      (:error prepared) prepared
      (not (:transport config))
      (core/refuse :photocraft/unavailable
                   "Supply :transport implementing ControlTransport, or :control-port with a :token-ref secret reference, or the headless photocraft-cli.")
      :else (send! (:transport config) (:ok prepared)))))

(defn control
  "Validate a catalogued control method, then send one request via the installed transport."
  [config {:strs [id method params]}]
  (let [prepared (core/request (inventory/load-catalog) (or id 0) method (or params {}))]
    (cond
      (:error prepared) prepared
      (not (:transport config))
      (core/refuse :photocraft/unavailable "Supply an authenticated control transport.")
      :else (send! (:transport config) (:ok prepared)))))


(defn dispatch
  "Dispatch the sole photocraft tool's closed command vocabulary."
  [config {:strs [command] :as params}]
  (case command
    "catalog" (catalog config)
    "doctor" (doctor config)
    "call" (call config params)
    "control" (control config params)
    (assoc (core/refuse :tool/unknown
                        "Use photocraft command catalog, doctor, call or control.")
           :message (help/unknown-command
                     {:tool "photocraft" :command (str command)
                      :valid-commands ["catalog" "doctor" "call" "control"]}))))

(m/=> control [:=> [:cat s/Config map?] s/Envelope])

(defn tool-defs
  "One consolidated host tool; descriptions are not a live transport promise."
  [config]
  [{:name "photocraft"
    :description "Catalog PhotoCraft commands, diagnose transport, or call an engine or control method. Without a configured window (:control-port) calls run `photocraft-cli mcp --headless` (no window, no port, no token)."
    :inputSchema {:type "object"
                  :properties {"command" {:type "string" :enum ["catalog" "doctor" "call" "control"]}
                               "id" {:type ["integer" "string"]}
                               "method" {:type "string"}
                               "params" {:type "object"}
                               "engine_command" {:type "string"}}
                  :required ["command"]}
    :handler (fn [input] (dispatch config input))}])

(defn- closer
  "A function that closes `t`. It holds today's protocol function: after a reload of the transport
   namespace `t` still implements the protocol it was built with, not the new one."
  [t]
  (if (and t (satisfies? transport/TransportLifecycle t))
    (let [close transport/close-transport!] #(close t))
    (constantly nil)))

(defrecord PhotoCraftAddon [config close]
  addon/IAddon
  (addon-id [_] "hive.photocraft")
  (addon-type [_] :native)
  (capabilities [_] #{:tools :health-reporting})
  (initialize! [_ _] {:success? true :errors [] :metadata {:tools ["photocraft"]}})
  (shutdown! [_] (close) nil)
  (tools [_] (tool-defs config))
  (schema-extensions [_] [])
  (health [_]
    (let [t (:transport config)
          info (when (and t (satisfies? transport/TransportInfo t)) (transport/describe t))
          ok? (cond (nil? t) false
                    info (not (false? (:available? info)))
                    :else true)]
      {:status (if ok? :ok :degraded)
       :details (:ok (report config))}))
  (excluded-tools [_] #{})
  (hooks [_] {}))

(defn addon-ctor
  "Pure constructor, resolved by the hive-addon manifest. Precedence: an injected :transport
   (even :transport nil, meaning explicitly no transport); else a window socket transport when
   :control-port is configured (with :token-ref; the socket refuses to install without one);
   else the windowless headless transport driving `photocraft-cli mcp --headless`, which needs
   no window, port or token (:cli or PHOTOCRAFT_CLI names the program, :read-roots and
   :write-roots confine files, :timeout-ms limits one request)."
  [config]
  (let [t (cond
            (contains? config :transport) (:transport config)
            (:control-port config)
            (socket/socket-transport {:port (:control-port config)
                                      :host (or (:control-host config) "127.0.0.1")
                                      :token-ref (:token-ref config)})
            :else
            (headless/headless-transport
             (into {} (filter (comp some? val))
                   (select-keys config [:cli :args :env :read-roots :write-roots
                                        :timeout-ms :start-timeout-ms :getenv]))))]
    (->PhotoCraftAddon (assoc config :transport t) (closer t))))

(m/=> catalog [:=> [:cat s/Config] s/Envelope])
(m/=> doctor [:=> [:cat s/Config] s/Envelope])
(m/=> call [:=> [:cat s/Config map?] s/Envelope])
(m/=> dispatch [:=> [:cat s/Config map?] s/Envelope])
(m/=> tool-defs [:=> [:cat s/Config] [:vector map?]])
(m/=> addon-ctor [:=> [:cat s/Config] any?])
