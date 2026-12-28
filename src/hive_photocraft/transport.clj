(ns hive-photocraft.transport
  "Effect port for sending one already-validated PhotoCraft control request, plus optional
   transport introspection and lifecycle protocols."
  (:require [malli.core :as m]
            [hive-photocraft.schema :as s]))

(defprotocol ControlTransport
  (send-request [this request]
    "Send a single request and return a reply map; never silently retry an edit."))

(defprotocol TransportInfo
  "Self-description of a transport for doctor and health. Never carries a secret:
   {:kind :socket|:headless|:injected, :available? boolean, :program-version string?}."
  (describe [this] "What this transport is and whether it can send now; nil when unknown."))

(defprotocol TransportLifecycle
  (close-transport! [this] "Release the transport's resources (a child process); nil."))

(m/=> send-request [:=> [:cat any? s/Request] map?])
(m/=> describe [:=> [:cat any?] [:maybe map?]])
(m/=> send-request [:=> [:cat any? s/Request] map?])
(m/=> describe [:=> [:cat any?] [:maybe map?]])
(m/=> close-transport! [:=> [:cat any?] nil?])

