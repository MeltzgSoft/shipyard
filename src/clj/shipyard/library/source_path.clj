(ns shipyard.library.source-path
  "Pure library-relative source-path admission."
  (:require [clojure.string :as str]))

(defn relative [path]
  (let [segments (str/split path #"/" -1)]
    (when (or (str/blank? path) (str/includes? path "\\")
              (str/includes? path ":") (some #{"" "." ".."} segments)
              (some #(Character/isISOControl ^char %) path))
      (throw (ex-info "Unsafe library-relative source path." {:path path})))
    path))
