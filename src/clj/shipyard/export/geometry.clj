(ns shipyard.export.geometry
  "Stand sizing shared with authoring; export diameter is a non-durable override."
  (:require [shipyard.stand.db :as stand]))

(defn bytes! [deps _database diameter entry _source]
  (stand/export-bytes! deps (:part-id entry) entry diameter))
