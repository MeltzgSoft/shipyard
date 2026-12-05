(ns shipyard.e2e.authored-stand-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is testing]]
            [shipyard.assembly-fixture :as fixture]
            [shipyard.catalog.db :as catalog]
            [shipyard.e2e.support :as s]
            [shipyard.library.index :as index]
            [shipyard.library.scan :as scan]
            [shipyard.stand-fixture :as parts])
  (:import [java.nio.file Files]))

(defn- edit! [driver]
  (s/click! driver "form:has(input[name=mount-id][value='stand-1']) button:text-is('Edit')")
  (s/wait-visible! driver "input[name=stand-diameter]"))

(defn- save! [driver]
  (s/click! driver ".mount-wizard__actions button[value=update]")
  (is (s/wait-until #(and (zero? (s/count-els driver ".mount-wizard__form, [data-stand-saving]"))
                          (pos? (s/count-els driver "[data-stand-variant=unsupported]"))))))

(deftest authored-sizing-previews-variants-reloads-and-fails-without-changing-originals
  (s/assert-bundle!)
  (let [started (fixture/start! true parts/build! (fn [_])) sys (:system started)
        cat (:shipyard.catalog/db sys) root (index/root! (:shipyard.library/index sys))
        driver (s/make-driver) part #(-> (catalog/part-context! cat parts/id) :part)
        originals (into {} (for [file (fs/list-dir (fs/path root parts/id))]
                             [file (seq (Files/readAllBytes file))]))]
    (try
      (catalog/save-mounts! cat parts/id [(dissoc parts/mount :mount/stand-diameter)])
      (s/go! driver (s/base-url sys))
      (s/open-part! driver "Stand Hull") (s/await-part driver parts/id)
      (s/click! driver "[data-detail-tab=mounts]")
      (edit! driver)
      (is (= "" (s/js driver "() => document.querySelector('[name=stand-diameter]').value")))
      (s/fill-and-blur! driver "input[name=stand-diameter]" "0.5")
      (testing "the draft cylinder is visible before saving"
        (is (s/wait-until #(seq (get-in (s/stats driver) [:preview :cuts])))))
      (save! driver)
      (is (= 0.5 (get-in (part) [:part/mounts 0 :mount/stand-diameter])))
      (testing "each saved variant loads actual resized geometry in its own pose"
        (doseq [variant ["unsupported" "supported" "unsupported-pitted"]]
          (s/click! driver (str "[data-stand-variant='" variant "']"))
          (s/wait-visible! driver "[data-stand-sized]")
          (is (s/wait-until #(and (> (:triangles (s/stats driver)) 16)
                                  (s/js driver "() => document.querySelector('#viewport-loading').hidden"))))
          (when (= "supported" variant)
            (s/screenshot-el! driver "#viewport" (fs/file "/tmp/shipyard-authored-stand-supported.png")))
          (s/click! driver "[data-stand-authoring]")
          (s/await-part driver parts/id)
          (s/wait-visible! driver "[data-detail-panel=mounts]:not([hidden])")))
      (testing "reopening and a page reload preserve the saved diameter"
        (s/go! driver (s/base-url sys))
        (s/wait-visible! driver "[data-detail-tab=mounts]")
        (s/click! driver "[data-detail-tab=mounts]")
        (edit! driver)
        (is (= "0.5" (s/js driver "() => document.querySelector('[name=stand-diameter]').value")))
        (s/fill-and-blur! driver "input[name=stand-diameter]" "0.3")
        (save! driver)
        (is (= 0.3 (get-in (part) [:part/mounts 0 :mount/stand-diameter]))))
      (testing "invalid input restores the draft with a useful error"
        (edit! driver)
        (s/fill-and-blur! driver "input[name=stand-diameter]" "101")
        (s/js driver "() => document.querySelector('.mount-wizard__form').noValidate=true")
        (s/click! driver ".mount-wizard__actions button[value=update]")
        (s/wait-visible! driver ".detail__error:text-matches('Stand socket diameter')")
        (is (= 0.3 (get-in (part) [:part/mounts 0 :mount/stand-diameter])))
        (is (= "101" (s/js driver "() => document.querySelector('[name=stand-diameter]').value"))))
      (doseq [[file bytes] originals] (is (= bytes (seq (Files/readAllBytes file)))))
      (testing "a failing supported variant restores the form and leaves the saved mount intact"
        (parts/write! root :supported [[[-1.0 -1.0 0.0] [1.0 -1.0 0.0] [0.0 1.0 0.0]]])
        (catalog/reingest! cat (scan/scan! root) root)
        (s/fill-and-blur! driver "input[name=stand-diameter]" "0.7")
        (s/click! driver ".mount-wizard__actions button[value=update]")
        (s/wait-visible! driver ".detail__error:text-matches('Could not resize supported')")
        (is (= 0.3 (get-in (part) [:part/mounts 0 :mount/stand-diameter])))
        (is (= "0.7" (s/js driver "() => document.querySelector('[name=stand-diameter]').value"))))
      (finally (s/quit! driver) (fixture/stop! started)))))
