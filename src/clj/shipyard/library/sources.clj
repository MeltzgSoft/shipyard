(ns shipyard.library.sources
  "Fresh, contained original source files shared by export and derived geometry."
  (:require [babashka.fs :as fs]
            [shipyard.library.source-path :as path]))

(defn file! [root {:keys [path size mtime]}]
  (path/relative path)
  (let [root (fs/real-path root) file (fs/path root path)]
    (when-not (and (fs/regular-file? file)
                   (fs/starts-with? (fs/real-path file) root)
                   (= size (fs/size file))
                   (= mtime (fs/file-time->millis (fs/last-modified-time file))))
      (throw (ex-info (str "Source changed or is outside the library: " path ". Rescan and retry.") {:path path})))
    file))
