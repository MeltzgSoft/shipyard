# Shipyard - Technical Specification

Implementation-level design for the library scan, catalog, mesh pipeline, single-part
viewer, face selection, and mount authoring, plus the shared project layout, dependencies,
storage, and HTTP contract.

Companion to [SPEC.md](SPEC.md), which covers product scope and architecture rationale.

---

## 1. Resolved decisions

Three questions SPEC.md left open, now settled.

### 1.1 No glTF - a purpose-built wire format

SPEC §7 said encode to `.glb`. Dropped. We control both ends of the wire, so glTF's
interop value is close to zero here, while writing a GLB encoder on the JVM means a JSON
chunk, a BIN chunk, accessor/bufferView bookkeeping, and no mainstream Clojure library to
lean on.

Instead: a flat binary format (§6) that decodes straight into a three.js
`BufferGeometry` with no parsing beyond typed-array views over the received
`ArrayBuffer`. Roughly 40 lines to write, 15 to read.

The encoder lives behind `shipyard.mesh.wire` alone. If interop ever matters, swapping in
GLB touches one namespace.

### 1.2 One durable metadata database

Datalevin owns authored metadata, application-managed settings and the derived scan
index in `$XDG_DATA_HOME/shipyard/database` (normally
`~/.local/share/shipyard/database`). `:shipyard.store/db` owns the connection and
accepts `:data-home` or an explicit `:directory`. Library-index, catalog, loadout and
scheme components share it. Only one application process owns a database.

All mutations run inside `datalevin.core/with-transaction`, under the store's lock.
Validation, identity resolution, related changes and revision updates commit together.
An exception rolls back the entire transaction. The same lock protects materialization
of immutable domain maps. Pure domain logic receives those maps, never a live Datalevin
handle: dereferencing a Datalevin connection is not a historical DataScript snapshot.
Old domain snapshots remain ordinary immutable Clojure values after later writes.

Source STLs stay in their existing folders. Geometry and regenerable `.symesh` files
remain outside the database, as do explicit report exports. System/bootstrap
configuration stays in `config.edn`; Shipyard never rewrites that file. The selected
library root and library-scoped scan entries are stored in Datalevin. Scan entries
are derived data and can be rebuilt without deleting authored metadata.

Explicit report exports create their parent directories and use ordinary file writes.
Filesystem errors propagate to the command-line caller; an interrupted write may
leave a partial report that can be regenerated. Settings and scan-index persistence
use database transactions; a failed scan-index cache write does not invalidate an
already prepared mesh.

### 1.3 Source discovery and identities

Scanning creates or refreshes source-file facts in the database. Authored mounts,
orientations, shared layers, classes, schemes and named ships are written through
catalog and record transactions. Rescans preserve these edits. Missing sources
retain metadata but are excluded from the available catalog.

A library has a UUID and root location. A part has a stable UUID, library ref and
current relative path; HTTP/domain projections continue using that path for compatible
workspace and URL contracts. Rescanning the same location preserves its UUID. A new
path is a new discovery; automatic detection of moved parts is not implemented.
Copying an STL folder does not copy its current authored metadata. Back up the database
as well as the source library. Stop Shipyard before copying its database directory.

The native Datalevin binaries are pinned to 1.1.5 (DLMDB file format v2), including
the compressed overflow-page deletion fix needed for dense paint masks.

---

## 2. Project layout

**Source roots are split by runtime.** A single `src/` would put `.cljs` files on the JVM
classpath and ship them inside the uberjar - dead weight that also blurs which code runs
where. Splitting makes the boundary a build fact rather than a naming convention.

```
shipyard/
├── deps.edn                        :paths ["src/clj" "src/cljc" "resources"]
├── shadow-cljs.edn                 :deps {:aliases [:cljs]} - paths come from deps.edn
├── build.clj                       tools.build: npm, shadow release, uberjar
├── package.json / package-lock.json    pinned three.js + htmx
├── node_modules/                   GITIGNORED
├── SPEC.md  TECHNICAL.md
│
├── src/clj/shipyard/               JVM only
│   ├── main.clj                    entry point: read config, ig/init, shutdown hook
│   ├── system.clj                  integrant key derivation, halt ordering
│   ├── library/{scan,index}.clj    part-folder discovery; mtime+size scan cache
│   ├── catalog/db.clj             immutable catalog projections and authoring boundary
│   ├── store/{db,schema,transforms}.clj  shared Datalevin persistence
│   ├── mesh/{stl,weld,lod,cache}.clj
│   └── http/{server,routes,views,htmx,urls,jobs}.clj  server = jetty lifecycle
│
├── src/cljc/shipyard/              BOTH runtimes
│   ├── wire.cljc                   .symesh layout - encode JVM / decode CLJS
│   └── geom.cljc                   mount frames, assembly transform, mirroring
│
├── src/cljs/shipyard/              browser only
│   └── viewport.cljs               the island
│
├── resources/
│   ├── config.edn                  system configuration (§2.1)
│   └── public/
│       ├── app.css
│       └── js/                     GITIGNORED - shadow-cljs output + htmx copy
│
└── test/
    ├── clj/shipyard/               unit + integration + e2e (§10)
    ├── cljc/shipyard/wire_test.cljc    runs on BOTH runtimes
    └── fixtures/                   small generated STLs, committed
```

`geom.cljc` is new and belongs in `cljc` for the same reason `wire.cljc` does: the
assembly transform (SPEC §5.3) is computed server-side to place parts, and the viewport
needs the same maths for the M2 wizard's live gizmo preview. One definition, not two.

### 2.1 Configuration

**Configuration is data, not code.** `resources/config.edn` holds the integrant system map;
no namespace exists to hold constants.

```clojure
;; resources/config.edn - read with aero, which supplies #env / #or / #profile.
;; Component keys are namespaced to the namespace that implements them, so
;; integrant's load-namespaces finds each ig/init-key without a registry.
{:shipyard.store/db {}

 :shipyard.library/index
 {:root nil                       ; bootstrap fallback only - §7.3
  :store #ig/ref :shipyard.store/db}

 :shipyard.mesh/cache
 {:crease-deg 35
  :lod-tiers  [1.0 0.25 0.05]
  :cap-bytes  #profile {:default 4294967296 :test 67108864}}

 :shipyard.jobs/pool
 {:store #ig/ref :shipyard.store/db :threads 2 :queue-size 4096}

 :shipyard.http/jobs
 {:library #ig/ref :shipyard.library/index :cache #ig/ref :shipyard.mesh/cache
  :workers #ig/ref :shipyard.jobs/pool}

 :shipyard.http/routes
 {:library #ig/ref :shipyard.library/index
  :cache   #ig/ref :shipyard.mesh/cache}

 :shipyard.http/server
 {:port #or [#env PORT 8080] :host "127.0.0.1"
  :handler #ig/ref :shipyard.http/routes}}
```

`#ig/ref` is not built into aero - `shipyard.system` registers it with
`(defmethod aero/reader 'ig/ref ...)`. XDG directories are resolved in code rather
than by a config reader, since they need the documented per-variable fallbacks.

Each component namespace defines its own `ig/init-key` and `ig/halt-key!`, keeping
lifecycle next to the thing it constructs. `system.clj` holds only key derivation and
anything ordering-sensitive; `main.clj` reads the config, calls `ig/init`, and registers a
shutdown hook.

`load-config!` takes `:config-dir` and `:env` so the layering is testable without
mutating the process environment.

**System configuration has three layers, later winning over earlier:**

1. `resources/config.edn` - defaults, shipped in the jar.
2. `$XDG_CONFIG_HOME/shipyard/config.edn` - hand-authored system preferences,
   deep-merged if present.
3. Environment variables - `PORT`.

The selected library is application state, restored from the shared Datalevin store
before the library-index component scans. If the database has no selection yet, startup
imports an existing `$XDG_CONFIG_HOME/shipyard/library.edn` selection. A configured
`:shipyard.library/index :root` is a bootstrap fallback only when neither database nor
legacy setting supplies a root. The initial selection is persisted, and the database
wins on subsequent starts. `load-config!` passes the config directory to the index so
normal application startup can find the legacy setting; isolated components without a
config directory never read the user's legacy file.

Tool and fixture setup uses small classpath EDN graphs, read by
`shipyard.system/read-config!` with explicit runtime overrides and started/stopped
through the normal Integrant lifecycle. These graphs do not load user or environment
overrides. `resources/systems/` contains store-only, worker-only, library and catalog
graphs; `test/clj/shipyard/systems/` contains socket-free HTTP, browser and benchmark
graphs. The degraded browser graph overlays a handler component, so Jetty remains
owned by the system. `start!` halts partially initialized systems on failure; fixture
teardown halts before deleting its temporary paths. The shared assembly/Ship Browser
fixture uses its own `assembly.edn` graph and an optional `server.edn` overlay,
without the native chooser or application configuration layering. Its graph retains
the domain components required by these shared workflow tests. Setup also halts
on authoring failure after startup before removing working files.
Workflows that exercise desktop Browse add `file-picker.edn`, which declares the
chooser owner and its routes dependency. Swing still loads only on a chooser request.

Saved-root lookup is CLI setup (`shipyard.cli/configured-root!`): it starts a
store-only graph when a database already exists, injects that store into
`shipyard.settings.db/tool-root!`, then halts the graph. It does not create a database
on first use or change a saved root. Application startup still uses `initial-root!`
with the application-owned store. Library graphs for explicit tool roots set
`:resolve-settings? false`, which skips application selection initialization and
scans the supplied root without saving it; normal application/fixture graphs retain
the default settings resolution.

Shipyard neither writes `library.edn` nor rewrites the user's `config.edn`. Updating a
selection cannot evaluate and discard that file's aero tags or comments. Change the
selected folder through the settings form (§7.3), not by editing a legacy setting.

**The library root is deliberately not an environment variable.** It was one, with
`~/Documents/3D_models/BFG` behind it as a default, and both were wrong: the default is
one developer's home directory, and an env var that outranks the settings form makes the
form lie about what the application is using. There is no default and no
`SHIPYARD_LIBRARY`.

Tunables that spikes established live here rather than being hardcoded: the crease angle
(§6.2), the LOD tier ratios (§6.3), and the cache cap (§6.5). All three were measured
rather than derived, so all three should be adjustable without a rebuild.

Aero's `#profile` gives tests a small cache cap so eviction is exercisable in seconds.

## 3. Dependencies

**Java 25 is the canonical JDK.** Not a minimum to be negotiated down: the `:run` and
`:test` aliases pass `--sun-misc-unsafe-memory-access=allow`, which does not exist before
JDK 23 and makes an older JVM refuse to start, and `--enable-native-access=ALL-UNNAMED`,
which LWJGL needs to load its natives cleanly. CI pins 25 on every job and the uberjar declares
`Enable-Native-Access` in its manifest. There is deliberately no runtime version check:
the aliases already fail fast on an older JVM, and a jar run on one is the operator's
call to make.

```clojure
;; deps.edn
{:paths ["src/clj" "src/cljc" "resources"]
 :deps
 {org.clojure/clojure            {:mvn/version "1.12.0"}
  metosin/reitit-ring            {:mvn/version "0.7.2"}
  ring/ring-jetty-adapter        {:mvn/version "1.12.2"}
  hiccup/hiccup                  {:mvn/version "2.0.0-RC3"}
  datalevin/datalevin            {:mvn/version "1.1.0"}
  integrant/integrant            {:mvn/version "1.0.1"}
  aero/aero                      {:mvn/version "1.1.6"}
  org.clojure/tools.logging      {:mvn/version "1.3.0"}
  babashka/fs                    {:mvn/version "0.5.34"}
  digest/digest                  {:mvn/version "1.4.10"}
  org.lwjgl/lwjgl                {:mvn/version "3.3.6"}
  org.lwjgl/lwjgl-meshoptimizer  {:mvn/version "3.3.6"}}
 :aliases
 {:natives-linux   {:extra-deps {org.lwjgl/lwjgl$natives-linux               {:mvn/version "3.3.6"}
                                 org.lwjgl/lwjgl-meshoptimizer$natives-linux {:mvn/version "3.3.6"}}}
  :natives-windows {:extra-deps {org.lwjgl/lwjgl$natives-windows               {:mvn/version "3.3.6"}
                                 org.lwjgl/lwjgl-meshoptimizer$natives-windows {:mvn/version "3.3.6"}}}
  :natives-macos   {…}  ; natives-macos, natives-macos-arm64, natives-linux-arm64
  :build {:deps {io.github.clojure/tools.build {:mvn/version "0.10.5"}} :ns-default build}
  :cljs  {:extra-paths ["src/cljs" "src/cljc"]
          :extra-deps {thheller/shadow-cljs {:mvn/version "3.4.12"}}}
  :test  {:extra-paths ["test/clj" "test/cljc"]
          :extra-deps {lambdaisland/kaocha                  {:mvn/version "1.91.1392"}
                       com.microsoft.playwright/playwright  {:mvn/version "1.62.0"}}}}}
```

Natives load on every supported platform and meshoptimizer calls are deterministic across
threads. `MESHOPTIMIZER_VERSION = 220`.

tools.deps expresses a Maven classifier as `artifact$classifier`, **not** a `:classifier`
key - the latter resolves to the wrong artifact silently. Core `lwjgl` natives are
required alongside the module's, not merely the module's. Five classifiers resolve:
`natives-linux`, `natives-windows`, `natives-macos`, `natives-macos-arm64`,
`natives-linux-arm64`. The uberjar bundles all of them; LWJGL selects at runtime.

**Java 25 requires two JVM flags:**

```
--enable-native-access=ALL-UNNAMED
--sun-misc-unsafe-memory-access=allow
```

Both are warnings only on 25, but native access becomes a hard error in a later JDK, so
set them now. For the shipped uberjar use the `Enable-Native-Access: ALL-UNNAMED`
manifest attribute instead of the CLI flag.

LWJGL extracts natives to a temp directory at startup, so **the runtime needs a writable
temp dir** - override with `-Dorg.lwjgl.librarypath` where that does not hold. Its
`Failed to instantiate memory allocator: JEmallocAllocator` log line is harmless; it
falls back to the stdlib allocator.

Physical mount cuts use JCSG for JVM solid subtraction and JTS for face-boundary
insets and triangulation. JavaFX classes satisfy JCSG's public signatures;
generation is headless and requires no additional runtime beyond the JVM.
The browser uses Clipper for matching live polygon insets.

---

## 4. Datalevin schema

### Domain validation

`shipyard.domain.schemas` defines Malli schemas in `.cljc` for structured domain
values and their shared constraints. Named substructures describe materials,
classes/loadouts, named ships, paint and regions; a schema definition does
not imply a separate persisted entity. Simple fragments used in only one enclosing
shape remain inline. Live validation boundaries compile predicates once with
`malli/validator`; the JVM and ClojureScript use the same shapes. Malli is an
explicit dependency, also used by the HTTP coercion layer.

Schemas preserve the boundary's existing defaults and openness: omitted glow and
optional custom-paint collections stay omitted; durable records and materials
reject extra keys; per-part layer definitions remain open.
Focused predicates express finite numbers, distinct group
identities/orders/members, region ordering and within-record references. Structural
validation neither normalizes records nor decides catalog compatibility, ownership,
source freshness or reference availability.

HTTP coercion checks request encoding and form inputs. Domain validation also runs
for callers that bypass HTTP: `store/put-record!` invokes the domain transformations
inside `write!` before writing any record, and `catalog/save-regions!` validates the
region shape before its transactional revision and shared-layer checks. Pure
create/update conflict decisions keep their existing recoverable error codes.
Database-dependent references and revisions stay inside the existing transaction;
Datalevin's typed attributes, uniqueness constraints and rollback remain the final
storage boundary. Rejected domain records leave persisted and published snapshots
unchanged. These schemas do not replace Datalevin's schema below.

Tests exercise Shipyard's business decisions and validation integration: malformed
HTTP requests receive the application's error response, and rejected direct writes
leave persisted and published state unchanged. They do not enumerate Malli's shape
rules or repeat schema declarations as standalone validator tests.

### Storage constraints

`shipyard.store.schema/schema` is the executable, typed, closed schema. Store version
1 is checked at open. UUID and scoped identity attributes carry uniqueness constraints;
active layer names are unique within their library. Record and relationship validation
also runs at the transactional boundary.

| Entity | Identity and relationships |
|---|---|
| Application settings | Selected library root, appearance and mount-cut defaults |
| Library | UUID, root, shared-layer revision |
| Scan entry | Library-scoped part identity, file stamps, mesh key, triangle count, escort analysis |
| Part | UUID, unique `[library UUID, relative path]`, library ref, present flag, observed source facts, manual role/orientation |
| Source/content | Source identity `[part UUID, variant]`, file stamps; shared content keyed by SHA-256 |
| Mount | UUID, part-owned component, local mount ID, explicit order, frame, role profile, optional facet provenance |
| Layer | Unique `[library UUID, layer ID]`, label, stable preview label, builtin/deleted flags |
| Region set | Part-owned, content ref, revision; owned masks referring to shared layers |
| Mask/detail chunk | Owned, ordered, versioned face payload; Primary is implicit |
| Loadout | UUID, name, library and hull refs; owned full-path slot assignments and inventory extras with part refs and quantities |
| Scheme | UUID, name, library ref; owned shared region-layer material bindings |
| Target | Scheme-owned, full instance path and part ref; optional material and source-bound detail mask |
| Group membership | Group-owned, explicit order and target ref |

Ship Browser export state is transient and workspace-owned: selected class identities,
ordered source preference, optional stand diameter, output directory and completed path.
`export.transforms` expands hulls, every assigned full-path slot and per-class extras,
combines quantities by part identity within each class, chooses each part's first
available source and prefixes each archive filename with `<quantity>x-`. Each class
gets one flat directory containing readable part/variant filenames and its own
`index.csv`; shared parts are included separately for each ship. Directory and part
labels sanitize separators, control characters and unsafe filename characters;
case-insensitive collision resolution is deterministic and preserves every entry.
No fleet list is involved.
Inventory extras are normalized owned `:loadout/extras` component entities, with
`:extra/part` shared refs and `:extra/quantity` positive longs. Updates replace owned
entries without deleting referenced parts. Draft extras are independent of assignments
and never enter placements, appearance or mount compatibility calculations.
The inventory modal owns one staging cell under the Ship Browser workspace, separate
from the assembly draft and Part Browser selection/filters. Its token captures the
assembly revision and hull. Filter/page requests merge visible quantity edits into
that cell before rendering another window using the shared browser query, filter
fields, thumbnail/identity/variant cells and pagination controls. Rows have no drawer,
metadata editing or workspace-open handlers. Add checks the token/revision and applies
the entire inventory in one assembly transition; stale requests cannot replace newer
drafts. Cancel and Escape discard staging. Reopening copies current draft quantities
and resets filters to the hull faction/class. Native dialog focus and modality are
presentation only; no client quantity store is introduced.

`export.db` captures classes, attachment metadata and canonical source records under
library and shared-store locks. The same lock order guards source validation, copying
and publication. It rejects root escapes and changed stamps, writes one complete
same-directory temporary ZIP and publishes with `Files/createLink` to a unique final
name before removing the temporary link. This supplies atomic no-overwrite publication;
the destination filesystem must support hard links. Failures clean up temporary work.

`:shipyard.export.service/jobs` owns a scope on the shared bounded worker pool and one
transient result. Geometry and ZIP work run off the request thread, with status polling
subject to the Ship Browser activation guard. Preview preparation writes temporary STL
bytes, uses the existing mesh cache, computes backend paint topology and deletes the
temporary source. The viewport receives its own topology URL for this read-only mesh;
no preview source is registered in the durable library or scan index.

Stand mounts use `:mount/kind :stand`, `:mount/stand-depth` and optional
`:mount/stand-diameter`, plus the source-space orthonormal frame. Their position is
the socket opening and their positive axis points outward. The existing solid
geometry pipeline subtracts a circular cutter inward by the authored depth. Preview
and archive generation use `stand.db` with identical effective dimensions. A nil
export override uses saved sizing; an unsized legacy stand copies original geometry.
Saved artifacts, safe variant registration and atomic authoring are described under
“Authored stand sizing and derived variants” below. No assembly slot is generated.

Refs to shared parts, layers, content, schemes and targets are not components. Deleting
owned children must not delete their shared references. Deleted schemes/layers remain
tombstones so old references are preserved without reviving deleted definitions.
Material values belong to their binding or target. Dense face payloads and small numeric
vectors are EDN values inside Datalevin; whole parts, schemes and loadouts are not opaque
serialized documents. Region chunks contain face membership; their owning mask's layer
ref supplies the assignment. Derived projections reconstruct existing domain map shapes.

---

## 5. Library scan

### 5.1 Part-folder discovery

A directory is a part folder iff it contains at least one of `unsupported.stl`,
`unsupported-pitted.stl`, `supported.stl`. Directories named `other` are skipped whole.

Path decomposition, relative to library root:

```
<Bundle>/[<Class>/][weapons/]<Part Name>/
```

- **bundle** - first segment.
- **class** - second segment if present and not `weapons`/the part folder itself. Absent
  in the four single-ship bundles.
- **weapons** - presence of a `weapons` segment.
- **name** - the part folder's own name.

### 5.2 Role inference - a hint, never a fact

Measurements over 1,661 part folders show that the headline coverage hides important
false positives, so the design follows the inspected error rate instead.

Raw result: `:unknown` is **25.1%**, not the ~60% we braced for. But that 74.9%
"coverage" is inflated. 22.8 points of it come from directory facts, not filenames - a
`weapons/` path segment or an `ordinance` class - which are free and correct. Filename
matching alone classifies **52.1%**, and after removing demonstrable false positives,
roughly **45% of the library carries a filename-derived role you could defend.**

**The variance across bundles is the real finding.** This is nineteen designers'
vocabularies, not one library:

| bundle | `:unknown` |
|---|---:|
| Human Navy Fleet Bundle | 1.6% |
| Pirate Space Elves | 6.4% |
| Toaster Mechanics | 17.3% |
| Zombie Space Raider | 45.8% |
| Ork Fleet Bundle | 54.9% |
| Space Bugs Fleet Bundle | 69.2% |

Human Navy scores 1.6% because that designer puts "Prow" in nearly every escort folder
name - and those are not prows (see below). The table is tuned to Human Navy vocabulary
and degrades monotonically with distance from it.

#### Three failure classes no regex can fix

These are why role must never be authoritative.

**Whole ships wearing a part name.** Human Navy's `Escort/` holds 32 folders matching
`prow` and **zero hulls** - there is nothing for `Cyanide Prow Python` to attach to,
because it *is* the Python escort; "Cyanide Prow" is the styling. The identical object is
classified three ways depending on who named the folder:

| object | folder | inferred |
|---|---|---|
| Python escort | `Human Navy/Escort/Cyanide Prow Python` | `:prow` |
| Python escort | `Hazard Stripe/Escort/IW Python` | `:unknown` |
| Python escort | `Toaster Mechanics/Escort/Toaster Python` | `:unknown` |

45 parts affected. The table measures vocabulary, not geometry.

**Hull sections indistinguishable from whole hulls.** 35 of 171 `:hull` matches are
mandatory pieces of one hull, not interchangeable options - `Bloody Iron Forward hull` +
`Rear Hull`, `Unbreakable Speculation - Mid/Center/Rear Hull`. Worst case, `XVI -
Revengeful Specter` has `- hull`, `- multi part hull front` and `- multi part hull rear`:
the first is a one-piece print, the others are the same ship split for small printers.
Printing all three yields two ships' worth of hull. And bare numbering is genuinely
ambiguous - `Combatbarge Hull 1/Hull 2` are sections while `Pirate Elves Hull1/Hull2/Hull3`
are alternatives, with nothing in the name to separate them.

**Folder names that enumerate fitted options.** `Blitz Deck 2 Supa boosta small` is a
10.6 MB whole Ork escort whose name lists its loadout. Any lexicon grabs it. There is no
syntax distinguishing "part named X" from "ship fitted with X", so every rule table over
these names carries an irreducible error rate.

#### The revised table

Ordered, first match wins, case-insensitive, matched against the folder name.

| Rule | Role |
|---|---|
| `turrets` path segment | `:turret` |
| `weapons` segment **and** a `prow`/`nose` name | `:prow` |
| `weapons` segment **and** a `turret` name | `:turret` |
| `weapons` path segment | `:weapon` |
| class segment is `ordinance` | `:ordinance` |
| class segment is `Terrain` | `:terrain` |
| positional word (`fore|forward|front|mid|center|rear|top|bottom|upper|lower`) adjacent to `hull` | `:hull-section` |
| `hull` | `:hull` |
| `prow|nose` | `:prow` |
| `bridge` | `:bridge` |
| `antenna|sensor` | `:antenna` |
| `engine|thruster|boosta|cowl|nozzle` | `:engine` |
| `turret` | `:turret` |
| `turret|batter(y|ie)|batery|gunz|guns|lance|torpedo|torp|launch|zzap|cannon|canon|missile|bombard|klaw|claw|blaster|\bram\b|bomb` | `:weapon` |
| `stern|rudder|tail|\baft\b` | `:stern` |
| `wing|fin|sail`, unless preceded by `no ` | `:fin` |
| `deck|keel|pod|section|spine|dome` | `:section` |
| `insert|plug|logo|gargoyle` | `:detail` |
| otherwise | `:unknown` |

Measured after these rules: `:prow` 440, `:weapon` 237, `:turret` 45, `:hull` 138,
`:unknown` 169 (10.2%). Takes `:unknown` from 25.1% to **~10%**; worst bundle from 69.2% to 23.1%; 13 of 19
bundles reach zero.

**Turrets are a weapon subtype, not a sibling of one.** A turret drops into a
socket on a weapon battery rather than mounting on the hull - a lance battery carries
the hole and the turret fills it - so it needs its own role before mount authoring can describe the
mount. The library was reorganised to put them under `weapons/turrets/` (45 folders,
recorded in `TURRET-MOVES.json`), which makes turret-ness a directory fact rather than a
name guess: all 45 now resolve with `:role-source :class`. The name rule stays as a
fallback for bundles acquired later and not yet reorganised.

**`:part/accepts-turrets?` marks the parts a turret drops into.** A hint on the same
footing as `:part/role-hint`, and superseded the moment M2 authors a socket with
`:mount/accepts #{:turret}` (SPEC §5.4) - that is the fact, this is only where to start
looking. Two sources:

| source | what it catches | count |
|---|---|---:|
| name says battery or turret bay | the housings that carry the holes | 62 |
| directory says cruiser class or larger, role is hull | dorsal turret pits | 118 |

**180 parts, 10.8%**, none of them turrets, and all 53 escort hulls correctly excluded -
escorts are the one class small enough not to carry pits.

Deliberately coarse, because **no name or directory can tell which individual part
actually has pits** - that is geometry. *Some* batteries take turrets, lance batteries
among them, and cruiser-and-larger hulls *tend* to. Over-flagging gives the mount wizard
a shortlist of 180 to work through; under-flagging would hide exactly the parts that most
need authoring.

**Turret housings are not turrets.** `Turret Bay 1` and `Weapon Battery Turrets` are
batteries drilled to accept turrets - the Greater Good cruisers carry the holes. Word
order is the discriminator: `Lancebay Turret` is a turret, `Turret Bay` is a bay. **Size
is not**, and it misled a first pass: housings run 272 KB to 1.6 MB, overlapping real
turrets exactly. Seven folders were moved into `turrets/` on that mistaken reasoning and
moved back; `TURRET-MOVES.json` records both.

**A prow fitted with a weapon is still a prow.** This fixes FP-2 from the role-inference
spike, where the `weapons/` directory overrode a more specific name. 26 folders under
`weapons/` have `prow` in the name - `Stalker Prow 1 with Lance Turret`, `GGDF Diplomat
Torpedo Prow A` - and every one of them is a prow, with no counter-example in the
library. The directory establishes weapon-ness; a more specific name refines it.

**Two regex details that matter.** Matching is **substring, not word-bounded** - 14
folders are CamelCase or underscore-joined (`Metis_Hull`, `GGRBridge`, `VossTorpedo`,
`BombCanon`) and word boundaries silently drop every one. **Except `ram` and `aft`, which
must be word-bounded**: `ram` as a substring hits 9 `Pyramid` folders, and `aft` hits 19
`Crafty` folders while matching nothing real, since `aft` is unused in this library.

**Rejected: an `Escort` → `:ship` fallback.** It would take `:unknown` to 1.9%, but it
asserts a fact from a directory name with no evidence, and 3 of its 137 hits are provably
wrong. Driving the number down while raising the error rate is exactly the failure this
investigation existed to prevent. Escorts get `:ship` deliberately (§5.5), not inferred.

Also rejected: `pyramid`, `mouth`, `acid`, `plasma`, `tendril`, `gland`, `KFF`, `skull`.
Each is one designer's private vocabulary worth 0.2-0.6 points. Chasing that tail is how
a rule table becomes a maintenance liability.

#### Consequences for the design

1. **The field is `:part/role-hint`, carrying `:part/role-source :inferred`.** Not
   `:part/role`. The name has to say what it is.
2. **It never feeds compatibility matching.** M3 reads mounts, which are ground truth
   established by the wizard. A ~10-20% error rate depending on bundle is fine for
   browsing and fatal for assembly.
3. **The UI renders it as a soft suggestion** - greyed and italic, overridable - the same
   treatment §5.3 gives supported-only parts. It must not look authoritative.
4. **A manual role set in the wizard overrides the hint permanently** and suppresses
   re-inference for that part.

### 5.5 Escorts: mixed, and only geometry can tell

Measurements across all 15 escort-bearing bundles show that escorts are pre-combined
whole ships in *some* bundles,
genuine kitbash in others, and **both inside the same folder** in five of them.

- **Fully pre-combined:** Human Navy, Toaster Mechanics, Ork, Anarchist Jarheads, Greater
  Good Defense, Greater Good Fish Market, Space Bugs.
- **Mixed - ships plus a real kit in one folder:** Hazard Stripe, Gloomy Jarheads,
  Interstellar Jarheads (both), Zombie Space Raider. Hazard Stripe holds 12 whole ships
  *and* a genuine two-piece `IW Barge Hull` + prow kit.
- **Genuinely kitbash, with pre-assembled convenience files alongside:** Pirate Space
  Elves, Edgy Space Elves, tiamat.

Human Navy is proven whole-ship three independent ways: cross-section extents identical
across all prow variants of a class while only length changes (Doubtless: 28.06 x 19.00
for all 8); siblings sharing 55-88% of their axial profile, against ≤36% for
known-kitbash Cruiser prows; and no `Rapier Hull` existing anywhere to attach to.

Decisive counter-case: `Pirate Elves Conium Destroyer 1` is **19 disjoint unmerged
components** whose volume multiset is exactly the union of three sibling parts (1011.21
vs 1009.78, 0.14% apart).

**This vindicates rejecting the `Escort → :ship` fallback in §5.2** - it would have been
wrong for eight bundles.

**Names cannot decide this.** `Cyanide Prow Rapier`, `Toaster Stalker Prow` and
`Gladiator Standard Prow` all say "Prow" and are whole ships; `Mercury hull and prow` says
both. Detection must be geometric, computing per part: sorted bbox extents, mesh volume,
connected-component count, and a 0.5 mm-binned axial cross-section profile - then a
variant-family test (cross-sections agreeing within `max(0.3 mm, 2%)` **and** profiles
agreeing over `≥ max(20 mm, 40% of min L)`; measured margin is 22-68 mm for ships against
≤10.5 mm for kitbash, a clean gap), plus an anchor test (a component needs a sibling of
≥2x its volume to plug into) and an assembly test via component-volume decomposition.

Absolute size does not discriminate - `Combatbarge Standard Prow` (a component) has
volume 5357 while `Gladiator Standard Prow` (a whole ship) has 1227. All comparisons must
be sibling-relative.

The classifier belongs in the lazy mesh-analysis path, not the metadata-only catalog
scan. Until that analysis exists, escort-class parts remain renderable with
`:role-hint :unknown, :role-source :inferred`.

### 5.3 Variant selection

```clojure
(defn source-stl [part-dir]
  (existing part-dir "unsupported.stl"))
;; library editing/assembly use plain unsupported geometry only
```

A part with only `supported.stl` (73 exist) is catalogued with `:part/variants
#{:supported}` and no renderable source. It remains in the catalog but is hidden from
the default Part Browser table. All variants and availability filters can include it;
expanded file rows open exact supported or pitted meshes in a read-only inspector.
Import review may use a supported file for a thumbnail;
that staging-only source does not make the part eligible for orientation or assembly.

### Source-variant registration

`mesh.source-alignment` owns proper rigid registration between original STL coordinate
frames. Distinctive scalene triangle correspondences propose a rotation/translation;
physical cut frames and outlines are transformed without carrying source facet IDs or
mesh-key provenance into another mesh. Shared-coordinate identity is admitted only
after geometric validation. A target triangle BVH checks 512 area-weighted source
surface samples at 0.03 mm, requiring 98% coverage plus the six source-axis extrema.
The validator rejects insufficient, contradictory or ambiguous correspondence and
inadequate whole-model coverage. It can conservatively reject remeshed or substantially
cut variants; callers must surface that failure and preserve prior authoring/outputs,
not fall back to identity. Registration is independent of closed-solid validation and
of multi-output publication. It owns no global cache or mutable state; consumers key
any cached result against both exact source identities and physical definitions.

### 5.4 Incremental index

**Never hash 19 GB at startup.** SPEC §7 specifies content-addressed mesh caching, but
computing SHA-256 over the library at every boot is unacceptable.

Two keys, two purposes:

- `:part/id` - the folder path. Free, computed during the walk.
- `:part/mesh-key` - SHA-256 of the source STL. Computed **only** when a part is first
  preprocessed, which is already lazy.

The shared Datalevin store holds scan entries scoped by library root and relative part
identity: mtime, size, mesh key, triangle count and cached escort analysis. At scan,
a part whose mtime and size are unchanged reuses its cached mesh key; anything else
has its entry invalidated and re-derives on next view. Re-pitting a hull changes
mtime and size, so the cache self-invalidates.

Each library has its own entries because the root is a setting and can change (§7.3).
Two roots containing the same relative part path cannot reuse one another's mesh keys
or escort analysis. Switching back can reuse that library's unchanged entries. Legacy
`index-<digest>.edn` files are not imported or written: this derived cache is rebuilt
from source facts. Discarding derived scan entries never discards authored records.

Budget: full scan of 1,661 folders, cold, **under 2 s**. It stats files and updates
source metadata without opening meshes.

---

### 5.6 Archive import review

`shipyard.importer` separates pure filename inference and destination planning from
ZIP IO and Ring orchestration. ZIP entry names are evidence only: extraction writes
UUID-named temporary files, never paths supplied by archive entries. Recursive extraction
bounds depth, entry count and expanded bytes, ignores non-STL extras, and hashes each
extracted STL for duplicate/collision planning. Zero-byte nested ZIP placeholders are
skipped, with their source chains retained in the review session for display. Invalid
nonempty ZIPs abort extraction with the offending archive chain in the error.

`POST /imports/choose` opens the ZIP selector and starts review on approval through
the same start and workspace transition handlers as `POST /imports/start`. Cancellation
returns 204; chooser and extraction failures report in the import status without
replacing the table. The route uses Part Browser's workspace admission guard.

The application-lifetime `:shipyard.importer/db` Integrant component owns import sessions.
Its configuration references the destination library/catalog, shared workers and caches.
Part Browser keeps its active review reference and previous UI state in its workspace;
resource ownership remains with the importer even before a review reaches the workspace.
Each session contains a disposable Datalevin catalog and library index in a temporary
tree, with mesh and PNG cancellation scopes borrowing the shared workers and caches. Browser
listing, thumbnails, metadata edits and orientation saves resolve this staging context;
Ship Browser continues to resolve the durable catalog. Workspace activation admission
also covers import routes. Mount, region and direct single-part authoring routes are
rejected during review. Normal Part Browser state is restored on commit or cancel.

At import preparation, `vocabulary/inference-values!` projects registered and effective
part/socket labels from the shared store across all libraries, including missing parts.
`importer.transforms/inference-rules` compiles their literal, case-insensitive word-boundary
patterns once. Space/underscore/hyphen normalization permits common archive spellings.
The session retains this immutable inference context; grouping and review projections
receive it explicitly and never read the database from pure inference. Closest source
components take precedence, then longest labels, with ties unresolved. Class aliases
compete with saved class labels at the same source component. Custom roles supplement
the scanner while preserving its specialized built-in precedence and exclusions.
Unmatched factions retain the outer ZIP name; unmatched classes and roles retain existing
heuristics. Reviewed labels continue to override inferred seeds.

Archive import keeps source files as stable entries and assigns them to review groups.
Each group is a catalog part in the disposable Datalevin store. Inference groups matching
bundle/class/role/name labels only when each variant identifies one content hash.
Group/split/variant edits transact the catalog labels and source assignments before
publishing the corresponding library index and entry membership. Preview sources are
explicit index-owned file references. The shared scan contract accepts optional
`:part/source-paths` (variant to root-relative path) for staged files; ordinary library
scans retain canonical variant paths. Group membership never renames the original files.
Split rows inherit reviewed labels with distinct editable names. Manual groups inherit
one selected row's labels; orientations survive only when the unsupported source stays
the same. Publication rejects competing variant contents and separate groups sharing
a destination folder. The member selectors can swap a clear pair's variant assignments.
Staging thumbnail source selection prefers the unambiguous unsupported file, falling
back to an unambiguous supported file only when no unsupported file exists. Its actual
variant is retained in the staging index and catalog source; `:part/renderable` still
means unsupported geometry is available for orientation. The import variant filter
matches membership, participates in pagination's stale-response checks and is stored
with Part Browser's workspace filters. Selection operates on all filtered rows.
Expanded file cells request `/imports/thumbnails/:file` only on intersection after
opening. Each archive entry has a stable, prefixed derived-index id independent of
its group. These ids are not catalog parts. File mesh preparation belongs to the
import's existing cancelable job scope; PNG workers only read the shared mesh cache.
Supported, unsupported and pitted files share the normal content-addressed thumbnail
cache, preserving image identity through grouping and variant reassignment.

Published variant corrections use `part-browser.variant-plan` for pure ownership and
variant decisions and `part-browser.variants` for filesystem/store effects. The library
state lock and shared store lock guard preflight stamps, reference validation and
publication. Source files stage in a hidden directory on the library filesystem; all
moves complete without overwrite before a single Datalevin write transaction reparents
existing source entities, updates their unique keys and rescans canonical folders.
`:source/origin-part` is a part ref used to restore original row identity on split.
Unchanged unsupported sources retain authored poses, mounts and regions. Source changes
invalidate derived mesh entries and clear unprotected poses; protected sources are
rejected. A transaction or move failure restores staged bytes to their previous paths.
A process interruption between filesystem and database publication can require recovery
from backups; there is no cross-filesystem/database crash transaction. Source previews
use source-id aliases in the existing bounded job/cache pipeline; no new executor or
durable catalog is introduced. Table listings pull only lightweight source metadata.

Publication preflights folder names, duplicate content and existing destinations,
rejecting symbolic-link destinations/ancestors. It moves staged files without replacing
existing files, rescans the destination library and publishes reviewed role/orientation
metadata in one shared-store transaction before activating the new index and catalog.
Adding a missing variant to an existing part preserves its authored metadata. Caught
publication failures return moved files to staging before reporting an error. File movement and the
Datalevin transaction are separate boundaries: abrupt process termination can leave a
partial file import, which is discoverable by scanning on restart. There is no durable
resume journal for an unfinished review. Cancel and normal shutdown stop staging workers,
close its temporary store and remove the temporary tree; source ZIPs are never deleted.
The importer registers resources as they open and serializes preparation, review changes,
publication and cleanup against halt. Halt rejects new sessions and drains every registered
session before Integrant stops its shared dependencies. Cleanup failures keep ownership
registered for retry. Sessions use ordinary resource functions, not direct lifecycle
multimethod calls or separate Integrant systems.

## 6. Mesh pipeline

### 6.1 Parse

Binary STL: 80-byte header, `uint32` little-endian triangle count, then 50 bytes per
triangle - 3 floats face normal, 3x3 floats vertices, `uint16` attribute count.

Read via a memory-mapped `ByteBuffer` in `LITTLE_ENDIAN` order. No per-triangle object
allocation; write straight into primitive `float[]`. The mapping belongs to a confined
Java arena closed before parsing returns or throws. Windows source files can therefore
be edited or removed immediately after a read, without waiting for garbage collection.

**One ASCII STL exists** and must be handled:
`Toaster Mechanics Fleet Bundle/Escort/Toaster Stalker Prow/
unsupported.stl`, 6.3 MB, CRLF line endings. Its binary header parses as 1,814,065,765
triangles, so a header-trusting parser allocates ~90 GB or reads garbage.

**Validate every file before parsing:** require `size == 84 + 50n` for the header's `n`.
On mismatch, fall back to the ASCII path rather than failing - a single unreadable part
in a 1,592-file library is not an acceptable outcome. A minimal ASCII reader is ~30 lines
and this is the only file needing it, but the validation guard matters more than the
reader: it is what stops a malformed or truncated file taking the process down.

### 6.2 Weld and crease-split normals

The single highest-value transform. STL shares no vertices, so raw upload costs ~3x what
it should.

**Weld on exact float bits. No fallback needed.** Measured across four Human Navy parts:
exact bit matching reaches **V/T = 0.497-0.498**, essentially the theoretical
closed-manifold ideal of 0.5, and quantized snapping to a 1e-4 mm grid produces
*identical* counts to three decimals. Exporters here emit bit-identical floats for shared
vertices, so a `HashMap` keyed on the three ints from `Float.floatToRawIntBits` is both
correct and sufficient. Do not add a quantized-snap fallback.

**Then split by crease angle.** Welding alone gives smooth normals everywhere, which
rounds off the hard mechanical edges all over these hulls. Build vertex→face adjacency,
cluster each vertex's incident faces into smoothing groups where adjacent face normals
are within a threshold (default **35°**), and emit one output vertex per
(position, smoothing group), with an area-weighted normal.

**Measured crease-split ratios** (V/T after splitting, by threshold):

| part | T | 15° | 25° | **35°** | 45° | 60° |
|---|---:|---:|---:|---:|---:|---:|
| Cruiser Hull | 132,892 | 1.093 | 1.071 | **1.053** | 1.015 | 0.943 |
| Battleship Hull | 209,560 | 0.947 | 0.934 | **0.918** | 0.835 | 0.782 |
| Classic Ram Prow | 77,296 | 0.779 | 0.722 | **0.698** | 0.677 | 0.649 |
| Bridge | 11,064 | 1.124 | 1.084 | **1.069** | 1.028 | 0.978 |

At 35° the range is **0.70-1.07**, against raw STL's 3.0 - a **2.8-4.3x reduction**, which
confirms the estimate these numbers replace.

**35° stands as the default, and the knob barely matters.** Across 15°→60° the ratio moves
only ~15%, so this is not a parameter worth tuning per bundle. Pick it for shading
quality, not memory.

**Test assertions.** Warn above **1.25** and fail at **≥ 2.5**. This keeps reference parts
within normal operation while detecting a weld that did not take.

**The weld is load-bearing for simplification, not just memory.** Measured (§6.3): a mesh
whose coincident positions differ by a single ULP tears badly under simplification -
6,684 boundary edges after decimation against 99 for the correctly welded mesh, on a model
with 896 genuine border edges. A near-miss weld does not degrade gracefully; it shreds the
LOD tiers. This makes the V/T ratio check a real guard rather than a nicety: if welding
silently fails, the visible symptom appears two stages later and looks like a simplifier
bug.

### 6.3 LOD

**`meshopt_simplifyWithAttributes`**, not plain `meshopt_simplify`, at tiers
**100% / 25% / 5%** of index count, run after `meshopt_optimizeVertexCache`.

We carry per-vertex normals, and the attribute term measurably restrains collapses that
damage shading - verified on a flat grid with varying normals, where geometric error is
zero by construction so only the attribute term can act. **Start at attribute
weight 0.5 per normal component.** On smooth geometry both functions produce identical
output, since normals there are derived from positions; the win is precisely on hard
edges and split normals, which is what these hulls are made of.

Measured cost on 131k triangles: `optimizeVertexCache` 8.8 ms, simplify 31.1 ms. Not a
factor in the §11 budgets.

**Pipeline order: weld -> simplify -> crease-split per tier.** Real seam-dense hulls lock
up when crease splitting happens before simplification.

The plate had 28.2% of its positions on a crease seam and floored at 3.05%, comfortably
below our tiers. The Cruiser Hull expands **2.12x** under crease splitting - 66,086
position-welded vertices become 139,949 - because nearly every vertex sits on a panel
edge. On that topology the seams lock the mesh solid:

| topology | 25% target | 5% target | unlimited error budget |
|---|---|---|---|
| crease-split | 34.4% | 34.4% | **34.1%, and will not move** |
| position-welded | **24.98%** | **4.93%** | collapses to zero |

So a 25% tier missed and a 5% tier was unreachable. Simplifying the position-welded mesh
and crease-splitting each tier afterwards reaches both targets exactly. Measured after the
change: Cruiser Hull 24.97% and 4.93%, Battleship Hull 24.98% and 4.97%.

Each tier is crease-split on **its own** geometry, since normals must describe the
decimated surface rather than the original.

Attributes still restrain shading damage, but they are fed smooth per-vertex normals
computed on the welded mesh - no split, so no topology lock. **The weighting tapers off
below `aggressive-below` (default 0.10).** At weight 0.5 the Cruiser Hull's 5% target
stops at 11.8%; at zero it reaches 4.9%. A 5% tier is a distant placeholder where size
matters more than shading fidelity, so it drops the weighting; the 25% tier, which
on-demand thumbnails may use, keeps it.

Cost of the reorder: crease-splitting runs once per tier instead of once. Measured at
416 ms for all three tiers of the Cruiser Hull, against a §11 budget of 2 s.

**The general lesson:** the plate was a synthetic mesh chosen to have creases, and it was
not seam-dense enough to expose the failure. Spike conclusions about geometry need a real
part before they are load-bearing.

**Simplification does not compact the vertex buffer** - output indices still reference the
original array. `meshopt_optimizeVertexFetch` compacts each tier to only the vertices it
uses, and the measured saving is large: the 5% tier needs 8,030 of 78,413 vertices, about
10%.

### 6.4 Wire format - `.symesh`

**Resolved:** one self-contained file per LOD tier, each compacted with
`meshopt_optimizeVertexFetch`. Not one shared vertex buffer with N index buffers.

Sharing a vertex buffer only pays if tiers are switched at runtime, and SPEC's Ship Browser
is a list rendering one ship at a time - so a viewer holds exactly one tier. Compaction
then shrinks the 5% tier's vertex buffer roughly tenfold (§6.3), useful for
on-demand thumbnails. Independent files also cache and evict independently over plain HTTP.

Path: `mesh/<sha256>.<tier>.symesh`, tier ∈ {0,1,2}.

Little-endian throughout, every field 4-byte aligned.

```
offset  type         field
──────────────────────────────────────────────────────────────
 0      char[8]      magic "SYMESH\0\0"
 8      uint32       version = 1
12      uint32       flags            bit0 = normals present
16      uint32       vertexCount   V
20      uint32       indexCount    I
24      float32[3]   bboxMin
36      float32[3]   bboxMax
──────────────────────────────────────────────────────────────
48      float32[3*V] positions
        float32[3*V] normals          (if flags bit0)
        uint32[I]    indices
```

Client-side decode is a handful of typed-array views - no parsing. Offsets come from
`wire.cljc`, so encoder and decoder cannot drift:

```clojure
(defn decode [^js buf]
  (let [dv (js/DataView. buf)
        V  (.getUint32 dv off-vertex-count true)
        I  (.getUint32 dv off-index-count  true)
        p  off-payload
        g  (three/BufferGeometry.)]
    (doto g
      (.setAttribute "position"
        (three/BufferAttribute. (js/Float32Array. buf p (* 3 V)) 3))
      (.setAttribute "normal"
        (three/BufferAttribute. (js/Float32Array. buf (+ p (* 12 V)) (* 3 V)) 3))
      (.setIndex
        (three/BufferAttribute. (js/Uint32Array. buf (+ p (* 24 V)) I) 1)))))
```

`bboxMin/Max` sit in the header so the camera can frame a part without scanning vertices.

Served with `Content-Encoding: gzip`. Float data compresses poorly (~10%), so this is
minor - but it is one header, and it is free.

### 6.5 Cache and concurrency

`$XDG_CACHE_HOME/shipyard/mesh/<sha256>.<tier>.symesh` contains complete,
content-addressed tiers. `ensure!` hashes the source before admitting work to an
atom of mesh-key → delay. Distinct paths with identical bytes share one inline
preprocessing job. Cleanup removes only that job's own claim, including after
failure, so an older waiter cannot erase a newer retry.

Distinct meshes parse and encode concurrently into private staging directories.
A component-owned filesystem lock serializes publication, cache metadata reads,
and eviction. Completed tiers move atomically on the same filesystem, with tier
zero published last as the readiness marker. A filesystem without atomic moves
fails explicitly; incomplete tier bytes are never published. Staging files are
cleaned after success or failure. Eviction tolerates a disappeared file from an
external cache clear, while other I/O errors remain visible.

Preprocessing runs on the calling thread: the HTTP layer submits to the common
application executor (`shipyard.jobs`, §7). The standalone canary uses the same
executor implementation in its own process. Parsing and encoding do not hold the
filesystem lock.

**Cache budget and eviction.** With self-contained per-tier files, the Cruiser Hull's
tier 0 is 4.95 MB against a 6.64 MB source
(74.5%), and all three tiers together are 6.92 MB - **about 104% of source**. The earlier
82% figure was computed for the shared-vertex-buffer format that §6.4 replaced; separate
tiers duplicate the vertex data they use, which is the price of each tier being
independently loadable. Browsing the entire library would therefore accumulate roughly
**10 GB**, not 8.

So the cache is capped - **default 4 GB**, configurable, with LRU eviction by access time
after publication. Recency is the file's mtime, touched on every read, because
`lastAccessTime` is unreliable wherever a filesystem mounts `noatime`.

Every entry is regenerable from the source STL, so eviction is always safe and never
loses user data. A cold re-encode of an evicted part costs the same as its first view:
626 ms for the Cruiser Hull, against 5 ms for a warm hit.

### 6.6 LWJGL interop notes

These are the required working practices for the native interop boundary.

- **`MemoryStack` only for small out-params** such as `result_error`. It is
  `AutoCloseable`, so `(with-open [s (MemoryStack/stackPush)] …)` is correct from
  Clojure, but the default stack is **64 KB** and it is **thread-local** - never share
  one across threads. Mesh-sized buffers go through `MemoryUtil/memAlloc*` with an
  explicit `try/finally memFree`.
- **Views do not own memory.** `MemoryUtil/memFloatBuffer` gives a zero-copy view into an
  interleaved buffer; free the backing allocation, never the view.
- **Prefer `memFloatBuffer` to NIO `.slice()` / `.asFloatBuffer()`.** `ByteBuffer.slice()`
  resets byte order to big-endian, silently corrupting float reads.
- **Interleaved attribute views need tail padding.** LWJGL's bounds check requires
  `vertex_count * (stride/4)` floats measured from the *attribute* offset, overrunning by
  one attribute - allocate 12 extra bytes at the end of the vertex buffer.
- **Strides are bytes; buffer bounds are elements.** Easy to conflate.
- **`meshopt_simplify*` returns a count and never throws** on ordinary failure. Check it.
  The result is always a multiple of 3.
- **Never enable `meshopt_SimplifyPrune` without clamping `target_error`.** Measured: at
  `target_error = 1.0` it returns **zero indices - the entire mesh deleted** - while
  0.5 and below behave normally. It fails silently by returning a count, not by throwing.
  We do not need Prune; if it is ever enabled, cap the error budget well below 1.0.
- **Leave LWJGL's bounds checks on.** They caught a real undersized-destination bug during
  the spike. Do not set `-Dorg.lwjgl.util.NoChecks=true`.
- **meshopt is stateless and reentrant.** 8 threads x 4 tiers over shared read-only source
  buffers produced byte-identical results, confirming the §6.5 pool design. Each thread
  must own its output buffers.
- **Clojure specifics.** Reflection on these hot interop paths is a real cost, and it is
  enforced centrally rather than per namespace: `shipyard.unit.reflection-test` recompiles
  every namespace under `src/clj` and `src/cljc` with `*warn-on-reflection*` bound and
  fails on any warning. Per-namespace `(set! *warn-on-reflection* true)` only ever covered
  the namespaces somebody remembered to annotate - it missed a real reflective call in
  `http/server.clj` that the central check caught immediately. Primitive-hinted fns are
  limited to 4 args - use an options map for wide signatures. Parenthesize
  `(ByteOrder/nativeOrder)`; Clojure 1.12 reads the bare form as a method value.

---

### On-demand feature preparation

`:shipyard.preparation/service` owns an interactive cancellation scope on the shared
bounded job pool. Feature descriptors include source mesh identity, tier, preparation
format and every relevant authoring revision. The service deduplicates pending work,
rechecks source/root stamps before publication and delivery, and bounds completed
resources by byte budget and entry count. Immutable decoded meshes and source analysis
share a separate bounded worker-only cache; no library-wide startup pass runs.
Producers can supply an additional `:valid?!` revision guard checked before delivery.

Feature endpoints return small EDN `{ :state :resource }` envelopes. Clients poll
`GET /preparation/:resource` and fetch ready bytes from its `/data` resource. Expired
or changed-source resources return 410; overload remains retryable. EDN preparation
POST descriptors are capped at 1 MiB before Malli coercion. Binary resources are
prepared by workers, while the browser attaches typed arrays and owns GPU uploads.
Paint topology format 1 consists of two UInt32 header words (version and triangle
count), nonindexed positions and normals (9 Float32 values per source triangle),
canonical face identity words (9 UInt32 values), and source triangle ordinals sorted
by that identity (one UInt32). Face picking converts only touched identities to
strings; sparse durable masks use binary search including duplicate source faces.
Repeated instances share these immutable source buffers while color/finish buffers
remain instance-owned. Initial material preparation and palette/binary-baseline changes
write the complete buffers, yielding after 256 triangles. Once that preparation completes,
sparse brush edits update only changed face identities, including duplicates and erased
details, and upload only those vertex ranges to the GPU; metadata-only acknowledgements reuse the buffers without uploading vertices.
Resolved Float32 colors and finishes are compared with the existing buffers, so repainting
the same material over a saved numeric region also performs no vertex writes.
Incremental updates compare against the last completed preparation, so superseded partial
writes require a full refresh. Scene disposal invalidates the generation. Vertex colors
contain the resolved base color, so every appearance refresh restores a white material
multiplier while they are enabled, including refreshes that reuse unchanged buffers.
Source caches are bounded both on the backend and in the browser.
The shared client loader accepts cancellation and a consumer `:current?` predicate
for workspace, activation, source and settings guards; canceled or stale responses
never activate scene state.

## 7. HTTP surface

| Route | Returns |
|---|---|
| `GET /` | App shell - library panel, filter form, viewport canvas |
| `GET /library` | Hiccup fragment. Params `bundle` `class` `role` `q` |
| `GET /part/*id` | Detail fragment + `HX-Trigger-After-Swap` to load the mesh |
| `GET /mesh/:key.:tier.symesh` | Binary (§6.4). Immutable, content-addressed |
| `POST /settings` | Relocates the library (§7.3). 204 + `HX-Refresh`, or 422 |
| `GET /healthz` | Liveness |

`:id` is the library-relative folder path, percent-encoded **per segment**: separators
stay literal `/` and the route is a catch-all.

Encoding the separators too - one segment containing `%2F` - is the obvious alternative
and does not work. Jetty rejects an ambiguous path separator with 400 before the request
reaches a handler, so no amount of correct handler code recovers it. Most of this library
has spaces in its folder names, so this path is exercised by nearly every request.

The mesh path carries the LOD tier as well as the key, because §6.3 writes one file per
tier and all of them are derived from the same source hash.

Decoding is reitit's, not ours: `reitit.impl/url-decode-coll` decodes path parameters on
the way in. A handler that decoded again would corrupt any folder name containing a
literal percent sign, and `shipyard.http.urls` therefore holds only the encoding half.

**Caching.** `/mesh/*` is content-addressed and therefore immutable:
`Cache-Control: public, max-age=31536000, immutable`. Fragments send `no-store`.

**Preprocess latency.** A cold part takes seconds. `GET /part/*id` returns the fragment
immediately with a loading state, and the mesh URL is only issued once the job completes -
so the request never blocks on the pipeline.

**A failed index write must not fail a good part.** Recording the mesh key is an
optimisation: the mesh is on disk either way and the next run recomputes the key from the
source hash. If the scan-entry database transaction fails, `jobs` logs that failure
while retaining the successfully prepared mesh result. The failed write does not publish
an uncommitted index entry. Library/source context is checked before publishing job
completion, so a finished job cannot supply an old library's mesh to the active one.

`:shipyard.jobs/pool` owns the application's only background executor, separate from
Jetty's HTTP workers. Library/import mesh preprocessing, mount facet recovery and all
thumbnail rendering share its capacity. `:threads` defaults to 2 and `:queue-size` to
4,096 when missing or nil; both require positive integers. Pending descriptors live in
an explicitly bounded scheduler; only the fixed worker loops enter the executor queue.
`:interactive-reserve` defaults to the smaller of 32 or one quarter of queue-size,
reserving admission capacity from bulk work. Dispatch is FIFO within each priority,
with three interactive jobs followed by one bulk job while both queues have work.
Running jobs are not preempted. Full queues reject admission without blocking or running
work on HTTP threads; rejected thumbnail requests expose Retry preview. Ordinary mesh
loading drops rejected claims and retries on its existing poll route.

Import review atomically admits all eligible row previews as lightweight source and
appearance descriptors, including unloaded rows. A worker prepares the mesh and PNG
in the same job; it never waits on a dependent job submitted to this pool. Original-file
preview requests use the same combined pipeline. Acceptance survives navigation and
browser disconnection. Pending jobs are in memory and do not recover across restart;
complete mesh/PNG disk cache entries remain reusable. A batch larger than available
bulk capacity fails explicitly before partial admission and closes its staging resources.
`/imports/progress` reports accepted, pending, running, completed, failed, cancelled and
rejected counts from the import's preview owner; HTTP polling observes these counts
and does not admit the batch.

Each subsystem owns a scope that tracks queued and actually running tasks. Each import owns separate mesh and PNG scopes. Closing or publishing an
import removes only its queued tasks, interrupts its running work and waits for task
bodies to finish before moving its staged files or closing its staging store. Failed publication restores
staged files, reopens the drained scopes and admits missing previews again. The shared executor stays available
to other scopes. Tracking continues even if a task ignores interruption. Full shutdown
closes scopes and terminates the executor before the shared store closes; its explicit
Integrant dependency enforces that order. If work cannot drain within 30 seconds,
shutdown fails and leaves its resources open. Store closure also shares the transaction
lock with reads and writes, so it cannot close a native handle during an active operation.

Completion reaches the browser by polling, not by a push channel. The loading fragment
carries `hx-trigger="load delay:400ms"` pointed back at the same route, so the cycle
re-arms every time the server sends it and stops the moment a ready fragment arrives
without it. No SSE endpoint, no timer to cancel, and one route rather than two.

A **failed** job is terminal until asked again. The failure fragment carries a retry link
(`?retry=1`) rather than polling, because a poll that resubmits would retry the work
forever and never show the user the error.

`shipyard.http.jobs` writes each successful mesh key back into the scan index
(§5.4). That is the half of the index `refresh` was already written for and nothing yet
fed: it carries `:mesh-key` forward for any part whose source file is unchanged, so a
warm part is answered from the index with no job and no poll, and a restart does not
re-hash a 20 MB STL to name a URL it already knew.

### 7.1 htmx contract

Mutation forms declare HTML `method="post"` and `action` matching their `hx-post`
endpoint. Both native and HTMX submissions carry edit payloads in the request body;
query strings carry read-only filters and resource selection. In particular, face
keys and bulk orientation maps must never be serialized into navigation URLs.
Viewport strokes initialize their source form and invoke the HTMX POST API directly;
they must not rely on intercepting a native submit event. A replacement form can be
visible before HTMX's delayed settle initializes it. Unavailable transport rolls back
the preview and reports a retryable failure without navigating away.

Every route declares a Malli request and response schema. Reitit's Malli
coercion middleware enforces those schemas at the Ring boundary, before form
data reaches a handler and after a response leaves it. These schemas describe
transport shape; domain decisions such as whether a mount id is valid remain
in the pure mount and orientation functions.
Coercion failures return rendered HTML with status 400 (request) or 500 (response),
never raw Clojure maps. A `shipyard:request-error` notification lets region forms
display the failure without replacing the inspector; failed strokes restore their
saved preview and release the brush. Logs identify the route and invalid fields
without dumping stroke payloads.

The canvas is `hx-preserve` and never a swap target (SPEC §6.1). Small viewport
notifications use `HX-Trigger`; Browse mesh metadata uses `HX-Trigger-After-Swap`
so its matching region panel is available before loading. Assembly scene envelopes
and part region masks travel in the HTML response body to avoid HTTP header-size
limits (see §13.3 and §15.3).

**JSON is htmx's envelope; EDN is the payload.** htmx parses this header itself and
dispatches one event per key of the outer object (`handleTriggerHeader`), so the envelope
is not ours to choose. What rides inside each key is: the value is an EDN string, so
keywords, sets and vectors reach the viewport as themselves rather than as a JSON shape
re-mapped by hand on the client.

```clojure
{"HX-Trigger-After-Swap"
 (json/write-str
   {"shipyard:load-mesh"
    (pr-str {:url "/mesh/3f9a….0.symesh"
             :part-id "Human Navy Fleet Bundle/Cruiser/Hull"
             :frame true})})}
```

htmx wraps a non-object value as `{value: …}` before dispatching, so the client reads the
EDN at `event.detail.value`:

```clojure
(.addEventListener js/document.body "shipyard:load-mesh"
                   #(handle (edn/read-string (.. % -detail -value))))
```

Do not JSON-encode the payload map directly with keyword keys: that produces an event
named `:shipyard/load-mesh` rather than `shipyard:load-mesh`, and delivers JSON rather
than the EDN the rest of §7.2 assumes.

| Event | Payload | Meaning |
|---|---|---|
| `shipyard:load-mesh` | `url`, `part-id`, `frame` | Load and display; `frame` recentres the camera |
| `shipyard:clear` | - | Empty the scene |
| `shipyard:status` | `state`, `message` | Preprocessing progress / errors |

Event names are namespaced `shipyard:*` so they never collide with htmx's own, which are
all `htmx:*`.

**Where the filter form lives.** In the shell, not in the `/library` fragment. The library
does not change while the process runs, so there is nothing in the form to re-render - and
not re-rendering it is what keeps the caret in the search box while you type. `/library`
returns the results list alone, and the shell's copy of that element is the only one
carrying a `load` trigger: repeating it in the fragment would make the panel refetch
itself forever.

Shared control help is rendered by `shipyard.help.views` as data and accessible
descriptions. The shell sets `data-tooltips-enabled="false"` on the root HTML element.
`help.dom/show!` checks that presentation flag before opening help, while CSS hides
its tooltip and question-mark buttons. Descriptions, handlers and tooltip text stay
in place; enabling the flag restores the implementation for UX work and browser tests.
`shipyard.help.dom` installs delegated hover/focus handlers once, so help
also works on HTMX replacements. Its single tooltip lives outside scrolling panels,
clamps to the viewport and dismisses on Escape or removal of its control. It tracks
pointer versus keyboard help: pointer exit from the control or tooltip schedules
dismissal unless either remains hovered, regardless of retained focus. Only keyboard
help remains open solely on focus. Pointerdown dismisses help; focus caused by that
pointer gesture does not reopen it over adjacent controls. Unrelated pointer targets do not cancel dismissal;
re-entering the control or tooltip does. Scroll updates preserve the active trigger mode.
This transient presentation state does not own workspace selection or domain data. Group controls are
rendered from the server's full selection and replaced alongside selection feedback.

### 7.2 Viewport module

`src/shipyard/viewport.cljs`, compiled by shadow-cljs - the browser island, and the only
client-side code we write.

Owns: renderer, scene, camera, `OrbitControls`, an IBL environment, a map of part-id ->
`Object3D`, and the `.symesh` decoder. Listens for the `shipyard:*` events on
`document.body`.

`viewport-loading` projects pending preview work onto one server-rendered overlay
sharing the preserved canvas's grid area. Inspector HTMX requests, guarded mesh and
appearance promises, and opt-in preparation lifetimes retain independent completion
handles. Server-rendered `data-viewport-pending` poll markers keep feedback visible
between requests; failed self-polls remove their marker. Completion, failure, abort
and stale consumer guards release work independently, so overlapping operations do
not clear each other. Pending material uploads keep the overlay until the prepared
preview is usable. This registry holds transient presentation lifetimes only; it
does not own workspace/model state or count unrelated thumbnail and list requests.
Only brush-stroke operations and their derived appearance/material work omit the
overlay. HTMX request classification excludes region/detail strokes but includes
Undo/Redo. Stroke responses mark their region panel or assembly event with
`data-viewport-brush-stroke`; the browser consumes that policy when installing the
saved appearance. A scoped presentation binding is captured by asynchronous
callbacks, so a stroke's resources and material-upload chunks stay uncovered without
silencing unrelated jobs. Mount trimming passes the stroke origin into its delayed
preview request. Opening tools, loading schemes/region projections, changing surface
tolerance or mirror settings and enabling trimming use ordinary preparation
lifetimes. The overlay allows pointer events through to the
canvas, announces its status and respects reduced motion.

**The map holds several parts; browsing shows one.** `put-part!` is the primitive - it
replaces one part by id and leaves the rest alone, which assembly needs when a slot
changes. `show-only!` is the browsing policy on top of it: a new selection replaces the
scene so browsing does not accumulate meshes.

That policy lives on the client deliberately. The alternative - emitting `shipyard:clear`
alongside every `shipyard:load-mesh` - makes correct behaviour depend on the dispatch order
of two htmx events and empties the scene for a frame to no purpose. `shipyard:clear`
remains what it was: the scene is emptied when there is nothing to show, not as a step in
showing something.

Materials are `MeshStandardMaterial` with a neutral studio environment. PBR from the
start because M5 paint schemes depend on it, and retrofitting lighting is worse than
building on it.

**Why ClojureScript rather than hand-written JS.** The earlier decision (SPEC §6) rejected
a ClojureScript *frontend* - re-frame owning the whole UI - in favour of server-rendered
hiccup and htmx. That still stands: htmx renders every panel. This is only the viewport
island, and three arguments carry it:

1. **It removes build machinery rather than adding it.** shadow-cljs consumes npm packages
   directly, so `(:require ["three" :as three])` replaces the copy-four-files-into-vendor
   step, the import map, and the addon path juggling that §8 previously needed. We already
   required npm for three.js, so the toolchain is not new.
2. **`wire.cljc` gives the binary format one definition.** The `.symesh` layout (§6.4) is
   otherwise implemented twice - a JVM encoder and a JS decoder - with magic bytes, field
   offsets and flags hand-mirrored across two languages. A reader-conditional namespace
   holding the offsets makes a whole class of drift bug impossible.
3. **EDN over the wire.** `HX-Trigger` payloads can carry EDN read natively by the client,
   so mount frames and transforms need no JSON marshalling layer.

**The honest cost is three.js interop.** 3D code is heavy on property mutation and matrix
math, where `(set! (.-x (.-position obj)) 1.0)` is plainly worse than `obj.position.x =
1.0`. Keep the hot render loop small and imperative; the value of CLJS here is in the
decoder, the event handling and the scene bookkeeping, not the per-frame math.

**Watch item, now checked:** `:advanced` compilation against an external JS library relies
on shadow's externs inference. A release build is clean at three 0.185 with `^js` hints on
the three.js objects the scene code touches.

**The test hook needs a bare `^boolean` define, not an `and`.** `(when (and TEST-HOOKS sys)
…)` compiles to `cljs.core/truth_(false) ? window.__shipyard = … : null`, and Closure
cannot fold a call to `truth_` - the hook survives `:advanced` and ships. Testing the
define on its own emits a plain `if` that constant-folds away. `clojure -T:build uber`
greps the release bundle for `__shipyard` and fails rather than trusting this.

**`RoomEnvironment` is a `Scene` in three 0.185**, not an object with a `.scene`. Handing
`PMREMGenerator/fromScene` the old `(.-scene env)` spelling passes it `undefined` and it
throws inside `_sceneToCubeUV`.

**Guard only the context acquisition in degraded mode.** Wrapping the whole of scene
construction in the "no WebGL" catch hides real bugs behind the degraded-mode message: a
scene that failed to build is indistinguishable from a machine with no GPU. Only
`new WebGLRenderer` is allowed to answer nil.

**The environment is generated, not fetched.** A `MeshStandardMaterial` with no
environment renders as a flat silhouette, and an HDR file would put a megabyte of asset in
the jar. `RoomEnvironment` through `PMREMGenerator` costs nothing at build time.

### 7.3 Library selection and export destination

The library root is an application setting in the shared database, selected through
`POST /settings` and restored before scanning (§2.1). The export destination is entered
in Ship Browser export controls and retained in that workspace's transient export state.
It has no default and must be outside the library tree. Changing export options does
not rescan or relocate the library.

Library and archive inputs use Swing `JFileChooser`, opened by
`POST /files/choose/:field`. The field is restricted to library setup/settings
inputs and the ZIP archive input. The Integrant-owned `:shipyard.file-picker/db`
serializes desktop access; concurrent requests are refused instead of queued.
Swing classes load on demand. Choosers are constructed, displayed and disposed on
Swing's event dispatch thread; the request waits for the result without releasing
the dialog lock on interruption. Library selection uses `DIRECTORIES_ONLY`; archive
selection uses `FILES_ONLY` and a case-insensitive ZIP extension filter.
The runtime needs `java.desktop`, its desktop libraries and a graphical session.
Headless or unavailable desktop support reports a recoverable manual-entry message.
No external dialog helper or additional JNI dependency is required.
Selection updates only the owning input through an htmx out-of-band swap; cancel is
204. Applying the choice still goes through the settings/import POST validation.
The dialogs open on the server's local desktop. Manual path entry remains available
without a desktop. No browser upload or copy of the source library is involved.

**Relocating mutates three components in place; it does not rebuild them.** The route
table closes over its dependencies at build time - `routes` is a tree of
`(partial handler deps)` - so a rebuilt component would be invisible to every handler
already holding the old one. `shipyard.http.settings/relocate!` therefore:

1. scans the candidate root without changing the active library;
2. commits its scan entries, source metadata and selected root in one shared-store
   transaction;
3. publishes the new library and catalog state only after that commit succeeds;
4. clears the job table (`jobs/clear!`).

A failed preparation or database transaction leaves the active library and durable
selection unchanged. Previously used libraries retain their records for later reuse.

**A success answers `HX-Refresh: true`, not a fragment.** The library has been replaced
wholesale: the filter facets in the shell were built from the old one, and so was every
part id the detail panel and the viewport are holding. Swapping only the results list
would leave a page describing two libraries at once.

**Two things outlive the root that created them**, and both are handled where they are
observed rather than by trying to stop them:

- *A preprocess job in flight.* Jobs capture the library root, source path and scanned
  mtime/size when submitted. `index/record-mesh-key!` records a result only while that
  context still matches the active index and the source file is still fresh. A late
  completion cannot write a mesh key into another library's same relative part path
  or overwrite metadata for a changed source.
- *The stored scan index.* Part ids are library-relative: two libraries can each hold
  `Cruiser/Hull`. Entries are scoped to their library in Datalevin (§5.4), so switching
  roots never substitutes another library's mesh key or escort analysis. Unchanged
  entries remain available when returning to an inactive library.

**Whether the root is there is checked, not remembered.** A drive can be unmounted, or a
folder renamed, under a running server. The cost of asking is one `stat` per `/library`
request; the cost of remembering is a panel that lists a library which is no longer
mounted, every row of which 404s when clicked.

**What the validator refuses is deliberately narrow**: a path that is blank, absent, not a
directory, or unreadable. An empty folder is accepted, because "there is nothing here" is
a true and fixable answer to *where is your library*, whereas refusing the path is
Shipyard telling the user they are wrong about where their own files are.

## 8. Build

**npm is the single source of truth for JavaScript dependencies.** Every JS dependency is
declared in `package.json`, pinned, and installed with `npm ci` so the lockfile is
authoritative and integrity-checked. Nothing is vendored into the repo, and nothing is
fetched from a CDN at runtime (SPEC §6.3).

```json
{ "devDependencies": { "shadow-cljs": "3.4.12" },
  "dependencies":    { "three": "0.185.1", "htmx.org": "2.0.10" } }
```

```clojure
;; shadow-cljs.edn - source paths are NOT set here. With :deps, shadow-cljs
;; takes them from the deps.edn :cljs alias and ignores any :source-paths
;; in this file (it warns if you set them anyway).
{:deps   {:aliases [:cljs]}
 :builds {:viewport {:target     :browser
                     :output-dir "resources/public/js"
                     :asset-path "/js"
                     :modules    {:viewport {:init-fn shipyard.viewport/init}}
                     :release    {:compiler-options {:optimizations :advanced}}}}}
```

`build.clj` steps:

1. `npm ci` - pinned versions, integrity-checked.
2. `npx shadow-cljs release viewport` - emits `resources/public/js/viewport.js` with
   three.js bundled in. No import map, no manual copying, no addon path rewriting.
3. Copy `node_modules/htmx.org/dist/htmx.min.js` into `resources/public/js/`.
4. `compile-clj`, then `uber` with all four LWJGL native classifiers.

**Why htmx is copied rather than bundled**, given it is an npm dependency like any other
and shadow-cljs could `(:require ["htmx.org"])` it. Two reasons, and the first is the one
that matters:

- **Failure isolation.** htmx drives every panel in the application; the CLJS bundle drives
  one canvas. Bundling them means a broken or slow viewport build takes the entire UI down
  with it. Kept separate, a viewport failure costs you the 3D preview and nothing else -
  browsing, loadouts and export selection keep working. The dependency direction should
  match the importance: the UI must not depend on the island.
- **Initialization timing.** htmx scans the DOM for `hx-*` attributes on load. A plain
  `<script>` tag makes that ordering explicit and independent of module graph evaluation.

This is a delivery decision, not a dependency-management one. Both libraries are managed
identically by npm; only how they reach the browser differs.

Dev runs two processes: `npx shadow-cljs watch viewport` for hot-reloaded CLJS, and the
JVM server for HTML and meshes. Only the JVM process is needed to serve a release build.

`resources/public/js/` is gitignored.

### 8.1 Desktop shell and native packages

The Electron main process is CLJS, compiled by shadow-cljs's `:desktop`
`:node-script` target to `electron/compiled/main.js`. Electron and its builder
have a separate pinned npm manifest and lockfile under `electron/`; ordinary
frontend installs do not download the desktop tooling. The shell displays the
existing server-rendered application rather than introducing renderer state,
preload bridges or a second frontend.

Desktop startup passes `--desktop` and a unique launch token to an owned JVM
child. Jetty binds ports in ascending order from 8080, retrying only bind
collisions and releasing each failed server. Once startup completes, the JVM
emits `SHIPYARD_DESKTOP_READY <token> <actual-port>` on stdout; application logs
use stderr. The shell validates that message on its own child's bounded output
stream before checking `/healthz` and opening its loopback origin. This eliminates
the check-then-bind race and prevents another local server's health response from
being mistaken for the owned backend's readiness.

The private stdin command `SHIPYARD_DESKTOP_STOP`, or pipe EOF if the parent
disappears, stops the Integrant system once. Electron waits for exit on quit and
uses forced termination only after its grace period. This works on Windows
without relying on POSIX signals. Single-instance locking focuses the existing
window; tests use isolated data profiles. BrowserWindow disables Node integration
and enables context isolation and sandboxing. Navigation is restricted to the
owned origin; external HTTP(S) links use the system browser.

`clojure -T:build desktop` builds the uberjar and shell, then delegates to
`package-desktop`. That packaging task consumes the exact versioned jar and
compiled shell without rebuilding them, stages app metadata under
`target/desktop/app`, and puts `shipyard.jar` plus a `jlink` runtime under
`target/desktop/resources`. electron-builder copies the payload outside ASAR,
where the JVM can open real files. The runtime includes Java SE,
`jdk.management` (Datalevin's GC notifications), `jdk.unsupported`,
`jdk.crypto.ec`, `jdk.zipfs` and `jdk.localedata`; reflection
and native loading make static `jdeps` minimization insufficient. Installed
startup fails explicitly if its bundled payload is missing, without selecting a
system Java or an unrelated development jar.

Native outputs are AppImage and deb on Linux x64, NSIS on Windows x64, and DMG on
macOS arm64. `SHIPYARD_VERSION` stamps only staged metadata and jar output names.
Each package is built on its target OS with that runner's Java 25 runtime;
`desktop :dir true` emits unpacked output for smoke testing. Signing credentials
can be supplied through electron-builder's usual environment variables.

## 9. CI

Forgejo Actions, matrix over the `linux`, `windows` and `macos` runner labels.

The JVM is portable; **LWJGL natives are not**. The natives are prebuilt jars on Maven
Central, so a Linux
runner can resolve and package the Windows and macOS classifiers without trouble.
The backend jar can still be built on Linux for all platforms. Desktop installers
bundle a native Java runtime and therefore require the matching Windows and macOS
build runners as well.

They still earn their place - running the pipeline against each platform's natives is the
only way to catch a platform-specific failure before a user does - but if CI capacity gets
tight, retain native coverage on Forgejo and the separate GitHub packaging matrix
for supported desktop platforms.

**Java 25, not 21.** The `:run` and `:test` aliases pass
`--sun-misc-unsafe-memory-access=allow`, which does not exist before JDK 23 - an older
JVM refuses to start rather than ignoring it.

Workflows live in `.forgejo/workflows/`: `lint.yml` (clj-kondo + cljfmt, one runner, since
neither is platform-dependent), `pr-description.yml` (its own workflow because it triggers
on `edited`), and `test.yml`, which holds seven jobs:

| Job | Runner | What it is for |
|---|---|---|
| `test-linux` | linux | unit + integration |
| `test-windows` | windows | unit + integration - path separators, file locking, `Files.move` |
| `test-macos` | macos | unit + integration - Apple Silicon natives and macOS filesystem semantics |
| `test-cljs` | linux | the cljc tests on the browser runtime, proving encoder and decoder agree |
| `test-e2e` | linux | headless Chrome (§10.3) |
| `readme` | linux | runs README's own Development commands (§9.2) |
| `package` | linux | the uberjar, and the only proof one runs |

Desktop packaging runs separately in `.github/workflows/desktop.yml` on
GitHub-hosted runners. One Linux build validates JVM/CLJS unit tests and produces
the universal jar plus released shell; the native matrix downloads those same
bytes and calls `package-desktop`, linking a Java runtime on each target OS.
Each leg checks the owned-child protocol against its bundled runtime, and Linux
drives the packaged Electron window. Branch pushes and installer-only manual
runs retain installers as GitHub Actions artifacts without publishing. A version
tag attaches all four installers and `SHA256SUMS` to a GitHub Release only after
the entire matrix succeeds. Only that release job has `contents: write`; the
end-user release assets are desktop packages. Forgejo retains ordinary CI.

Level mapping (§10): **unit and integration run on all three platforms**, since those are
what exercise natives and filesystem semantics. **E2E runs on Linux only** - it tests
application behaviour, not platform behaviour, and paying for a second headless browser
buys nothing. The library canary (§10.4) is not a CI job at all.

**No `actions/cache`, and this is not an oversight.** The sketch above used to show a
`~/.m2` cache step. It does not work on this forge: the runner serves its actions cache on
a random port, so every restore dies with `getCacheEntry failed: connect EHOSTUNREACH`.
Each Linux job therefore downloads its dependencies cold; Windows and macOS are
host mode and keep `~/.m2` between jobs. Reinstate the cache step when the Linux runner
pins its cache port, not before.

**Chrome comes from Chrome for Testing**, downloaded from the manifest that names the
browser and the driver together. Nothing else here is safe:

- `apt install chromium-browser` on Ubuntu 22.04 installs a snap shim, and there is no
  snapd in the job container - it installs and then fails to launch.
- `browser-actions/setup-chrome` failed twice, for two different reasons. It unpacks the
  `.deb` rather than installing it, so **nothing resolves Chrome's dependencies** and the
  binary dies on its first run with `libnspr4.so: cannot open shared object file`. And
  with `chrome-version: stable` it installed **Chrome 151 beside chromedriver 152**, which
  refuses the session outright: *This version of ChromeDriver only supports Chrome
  version 152*.

Downloading Chrome for Testing from its own manifest fixed the skew - the driver is
published beside the browser it was built for - at the cost of twenty-five lines of
version lookup, two zips and an apt block for the runtime libraries.

Playwright ships the
browser it drives, versioned with the library, so `playwright install --with-deps chromium`
is the whole step: no manifest, no matching, and `--with-deps` covers the shared libraries
that were the other half of that block. There is no driver binary to skew against, because
Playwright speaks CDP rather than WebDriver.

The same command works on a developer's machine, which is the part that matters. The old
setup could only be reproduced locally by installing Chrome system-wide, so in practice
nobody ran the E2E level before pushing - and an E2E failure discovered in CI is a round
trip that the browser being one command away would have saved.

### 9.1 What `package` actually asserts

Starting the jar and pinging `/healthz` proves almost nothing. The job instead walks the
whole user path against a one-part fixture library: choose its folder through
`POST /settings`, scan, catalog, preprocess through
LWJGL, poll `/part/*id` the way the browser does, and fetch the `.symesh` the trigger
names. That covers three things no other job does.

**LWJGL native extraction from inside the uberjar.** Picking the right classifier out of
the shaded jar, unpacking it and dlopening it is a different code path from resolving a
natives jar off the classpath, and it needs a writable temp dir. A runner without one
fails here rather than later in something that reads like a mesh bug.

**`Enable-Native-Access` in the manifest works**, so the shipped jar needs no flag on
the command line. Worth knowing: **the manifest entry applies to `java -jar`
only.** Launching the same jar with `-cp` ignores it and warns about restricted native
access - which makes a `-cp` invocation useless as a check of it.

**The frontend inside the jar is the one the shell asks for**, since the page is fetched
and the response actually contains the island.

### 9.2 Why a job runs the README

Documentation examples are also exercised because a health check cannot detect a missing
htmx copy or native classifier.

**CI could not have caught any of them, and staying green was the proof.** The workflows
spelled every command correctly. Two lists have to agree - what the README prints and what
CI runs - and only one of them was ever executed.

So `readme` executes the other one. `.forgejo/scripts/check-readme-commands.sh` parses the
fenced block under `## Development` out of README.md and runs it. **The commands are
extracted, never restated in the script**, because a copy is exactly the failure being
prevented.

Two of them get assertions rather than an exit code, because both natives bugs let the
process start:

- *The server* is asked for the shell, for `/js/htmx.min.js`, for the library listing, and
  for a rendered part. Only the last of those needs the natives, and only the second
  catches a missing htmx; both failures are invisible to a health check.
- *The canary* is checked for `liblwjgl` in its output, not for its exit code. Without the
  natives it exits 0 and reports every part in the library as a finding, because
  `canary.clj` catches per-part exceptions on purpose (§10.4). A probe that names broken
  models instead names all of them, and an exit code cannot tell the difference.

What cannot run is skipped **by name, with its reason, printed**: the watcher never exits,
`:outdated` reaches the network and reports newer releases by design, and the suites that
own their own jobs are not run twice. A silent skip is indistinguishable from a pass, and
this job exists because things that looked like passes were not.

## 10. Testing

Three levels, distinguished by **what they are allowed to touch**, not by how big they
are. The boundary is the point: a test that needs the filesystem is not a unit test, and
pretending otherwise is what makes suites slow and flaky.

| level | may touch | budget | runs |
|---|---|---|---|
| **Unit** | nothing outside the process | < 10 s whole suite | every save |
| **Integration** | filesystem, natives, HTTP, real Datalevin | < 2 min | every push |
| **E2E** | a real browser against the running system | < 5 min | pull requests |

Runner is kaocha with one suite per level, so `clojure -M:test:unit` is a sub-second
feedback loop and CI can fan the levels out across jobs.

### 10.1 Unit - pure functions

No files, no sockets, no natives. Meshes are generated in memory (cube, icosphere,
greebled plate); STL parsing is tested against a `byte[]`, never a path.

| Subject | Asserts |
|---|---|
| STL parse | Triangle count and bbox on generated solids |
| Malformed STL | `size != 84 + 50n` is detected; ASCII input routes to the ASCII reader (§6.1) |
| Weld | Cube welds to 8 positions; V/T warns above 1.25, fails at 2.5 (§6.2) |
| Crease split | Cube keeps hard edges - 24 vertices, not 8 |
| LOD monotonicity | Each tier's index count strictly decreases; tier 0 is lossless |
| Wire roundtrip | encode -> decode -> geometry equal within float tolerance |
| Role inference | Table-driven over real folder names taken from the library (§5.2) |
| Mount frame | Facet -> position/axis/roll; bbox midpoint not vertex average; longest hull **edge** not diagonal |
| Assembly transform | Global-Y alignment mates a known child face to a parent face while preserving the saved child pose |
| Symmetry mirroring | Mirrored mount is the exact reflection; roll handedness preserved |
| Settings validation | Path normalization and validation messages from inspected facts |
| Scan index refresh | Unchanged sources retain derived keys; changed sources drop them |
| Catalog authoring | Storage entities and domain projections are converted without I/O |
| Cache eviction | Oldest entries are selected until the remaining bytes fit the cap |
| Job claiming | An existing result wins; only an unclaimed part receives a job |

**`wire.cljc` is tested on both runtimes from one namespace** - JVM via kaocha, CLJS via
shadow-cljs `:target :node-test`. That cross-runtime run is the actual proof that encoder
and decoder agree on the binary layout, and it is the highest-value test in the project:
a drift bug here corrupts geometry silently rather than throwing.

### 10.2 Integration - side effects

Real filesystem, real natives, real HTTP. Each test gets a temp directory; none touch the
user's library.

| Subject | Asserts |
|---|---|
| Scanner | Fixture tree yields expected ids, roles, variants; `other/` skipped; supported-only flagged not dropped |
| Variant selection | Plain `unsupported.stl` for editing/assembly; supported import thumbnails only (§5.3) |
| Cache lifecycle | Miss -> generate -> hit; touching an STL invalidates its `mesh-key`; LRU evicts at the cap |
| Atomic writes | A concurrent reader never observes a partial `.symesh` |
| Concurrent preprocess | Two requests for one part produce one job, not two (§6.5) |
| Metadata | Commit -> durable reopen -> equal; failed transactions preserve authored state |
| Atomic metadata writes | A failed transaction preserves all prior entities (§1.2) |
| meshoptimizer | Real native calls: simplify hits target, `optimizeVertexFetch` compacts, Prune is not enabled |
| HTTP | Routes return expected fragments; `/mesh/*` sends immutable cache headers; `HX-Trigger` payloads parse |

**This level is what the Windows and macOS runners are for.** Beyond executing each
platform's LWJGL natives (§9), the operating systems differ on the things this level
exercises: path separators, file locking, and `Files.move` atomicity - and the cache
depends on temp-file-plus-rename being atomic.

### 10.3 E2E - headless browser

**Every behavior change includes new or updated E2E coverage in the same pull request**
(SPEC §12.4). Exercise the user action through the UI and verify the resulting behavior;
unit tests of an event handler or HTML fragment alone do not establish that the flow
works. For workspace transitions, verify selector synchronization, restored model and
display settings, and preservation of the other workspaces' state. M4's required
scenarios are in §14.4.

**Playwright** driving its own Chromium against a real server started on an ephemeral
port, backed by the fixture library. Clojure end to end, no separate JS test stack.

The driver verbs live in `shipyard.e2e.support` - `go!`, `click!`, `select-option!`, `js`
and the rest - rather than inline in the tests. The suite has changed drivers once and may
again; a test should read as what it is doing, not as interop.

**Typing is typing, not assignment.** `fill!` presses keys one at a time rather than
setting `value` and firing one `input` event: the filter form triggers on
`keyup changed delay:300ms` (§7), so a value that arrives without keystrokes leaves the
box full and the list unfiltered.

| Flow | Asserts |
|---|---|
| Browse and filter | Library panel lists fixture parts; filters narrow correctly |
| Load a part | Selecting a part fires `shipyard:load-mesh`; the viewport reports it loaded |
| Canvas survives swaps | An htmx swap elsewhere leaves the WebGL context alive (`hx-preserve`, §6.1) |
| Selecting another part | Exactly the new part is in the scene, and geometry count does not grow (§7.2) |
| Mount wizard (M2) | Clicking a face returns a highlighted facet and a plausible frame |
| Assembly (M3) | Choosing a prow places it at the socket transform |
| Schemes / Customize (M5) | Scheme colours preview and save on release; brush finish saves with the released stroke |
| Degraded mode | With the viewport bundle blocked, browsing and loadouts still work (§8) |

**Asserting on WebGL is the hard part, and pixels are the wrong answer.** Screenshot
diffing a 3D scene is brittle - driver, antialiasing and timing all move it. Instead the
viewport exposes a **test-only introspection hook**, `window.__shipyard.stats()`,
returning scene facts: loaded part ids, vertex and draw counts, camera target, material
colours, and three's live geometry count. Assertions read that. It is compiled out of
release builds via a `goog-define`, so it cannot ship.

**One of those fields is not derived from the part map, and that is the point.** Everything
else - part ids, vertices, materials - is computed from `parts`, so it shrinks the moment a
part is removed from the map whether or not its GPU buffers were released. `:geometries`
comes from `renderer.info.memory`, which `geometry.dispose()` decrements, so it is the only
field that distinguishes *removed from the scene* from *actually freed*.

One screenshot test remains, and it only asks the crudest question: **is the canvas
non-blank?** Sample pixels and assert they are not uniform. That catches "nothing rendered
at all", which the stats hook cannot - the hook would happily report a loaded mesh that
never reached the screen.

**Headless Chrome needs software rendering for WebGL in CI** (SwiftShader). Verify this in
the first E2E test written, not at M6 - a CI box with no GPU will otherwise fail in a way
that looks like an application bug.

The flags that work are ANGLE over SwiftShader, and since Chrome 128 the fallback must be
asked for explicitly - without `--enable-unsafe-swiftshader` the context is refused and
`WebGLRenderer` throws:

    --headless=new --use-gl=angle --use-angle=swiftshader --enable-unsafe-swiftshader
    --disable-dev-shm-usage --no-sandbox

`webgl-works-in-this-browser` asserts `gl.VERSION` directly and runs before anything else,
so a runner without software rendering says so rather than failing eight scene assertions.

**The suite is hermetic.** `:shipyard.mesh/cache` takes an isolated `cache-home`, and
`:shipyard.store/db` takes an isolated database directory or `data-home`. The index
receives that same store through `:store`. Libraries, authored metadata, settings,
scan entries and mesh caches stay inside temporary test trees. Isolated index
components omit `:config-dir` so legacy settings cannot import the developer's root.

**Degraded mode is blocked at the server, not in the browser**: the suite starts a second
Jetty whose handler 404s `/js/viewport.js`. That is what a failed frontend build or a
blocking proxy looks like from the page's side, and it needs no CDP.

**The bundle must be built first.** The hook only exists in a dev build
(`:dev {:closure-defines {shipyard.viewport/TEST-HOOKS true}}`), so the suite fails with
the command to run rather than with a confusing WebGL error.

### 10.4 Fixtures, and the library canary

Fixtures are small generated STLs committed to the repo, in a directory tree mirroring the
real structure including its edge cases: an ASCII STL, a supported-only folder, an
`other/` directory, a `weapons/` subdirectory, and a pitted variant. **CI never depends on
the real library.**

But fixtures only contain problems we already know about. The ASCII STL (§6.1) was found
by scanning the real collection, and no fixture suite would ever have produced it. So
there is a fourth thing, deliberately not a test level:

**A library canary** - `clojure -M:natives-linux:canary` - runs the scanner and
preprocessor across the whole real library and reports anomalies. Run on demand and after
acquiring new bundles.
It is a data-quality probe, not a pass/fail gate, it belongs to no CI job, and it **always
exits 0** - a non-zero exit invites somebody to wire it in, where it would fail on data
the repository does not control.

| Finding | What it means |
|---|---|
| `:no-renderable-variant` | Only `supported.stl` ships. |
| `:header-size-mismatch` | `84 + 50n` does not hold, so the header is not to be trusted. |
| `:empty-mesh` | A valid binary header declaring zero triangles. |
| `:zero-volume` | Flat: an axis under 0.1 µm, or a signed volume near zero. |
| `:vertex-ratio-breach` | Welding did not take: V/T at or above 2.5 (§6.2). |
| `:high-vertex-ratio` | V/T above the 1.25 warning line but still welding. |
| `:missing-tiers` | Fewer LOD tiers came back than were asked for. |
| `:preprocess-failed` | Anything else, with the path and the message. |

Every kind is printed even at zero. `0 header-size-mismatch` is information; a missing
row is not.

**It never writes, and that is checked by content.** It parses, welds and simplifies
entirely in memory and never calls the mesh cache - filling a 10 GB cache as a side effect
of auditing would evict everything the user actually looks at. The integration test hashes
every file in a fixture library before and after a run and compares; a weaker check would
miss a rewrite that preserved length.

The standalone canary uses the common executor implementation with its default of two
workers; `--threads` explicitly overrides it. It submits one worker-sized batch at a
time rather than queueing the whole library. Each worker holds a parsed hull plus its
welded and simplified derivatives, so concurrency is a memory budget rather than an
automatic function of CPU count. The four-thread benchmark below remains an explicit
benchmark configuration.

**Findings are classified from `ex-data`, never from the message text.** Both the parser
and the weld guard say what went wrong in data. A canary that grepped their prose would
silently reclassify everything the day somebody rewrote a sentence.

It has already earned its place: a 0-triangle binary STL used to fail with
`Value out of range for float: Infinity` - the bbox accumulators stay at their infinities
when there is nothing to accumulate - which is true and tells the reader nothing. The
parser now refuses that file by name, and only the binary path can make that call, since
a truncated file reaches the ASCII fallback with zero vertices too and is corrupt rather
than empty.

## 11. Performance budgets

These budgets define the performance contract. Measurements and delivery status belong in
the associated Forgejo issue.

| Operation | Budget |
|---|---:|
| Cold start, fresh scan index | < 2 s |
| Warm start from the scan index (§5.4) | < 500 ms |
| Preprocess a representative Cruiser hull | < 2 s |
| Preprocess the largest renderable part | < 15 s |
| Serve a cached `.symesh` | < 50 ms |
| Hardware viewport at the dense tier | >= 60 fps |
| Peak heap while preprocessing | < 2 GiB |
| Canary, whole library, 4 threads | < 4 min under `-Xmx1g` |

**Method.** Run `clojure -M:natives-linux:benchmark --root /path/to/library --machine
"CPU; RAM; GPU; storage"`. The alias fixes the JVM at `-Xmx1g`. Scan/start,
preprocessing and HTTP figures use five samples from one JVM and report the median and
maximum. A cold start gets a new empty Shipyard index directory; its warm
partner immediately reopens that index. Each preprocess gets a new content cache, so SHA,
parse, weld, all three LOD encodes and disk writes are included. Heap `used` is sampled
from `MemoryMXBean` every 2 ms.

The HTTP figure is a complete Java `HttpClient` body read over localhost through the real
Jetty/reitit route, after one connection warm-up. The viewport loads the dense tier into
the real three.js island, verifies that all 679,380 triangles arrived, identifies the GL
renderer, then counts `requestAnimationFrame` callbacks for ten seconds. A short control
run through CPU-only SwiftShader produced 5.61 fps; that is useful evidence that renderer
identity matters, not a measurement of the hardware-GPU budget. The canary is one complete
four-thread pass, including its initial scan.

The four-minute canary budget retains the important property: bounded memory on a
deliberately non-interactive data-quality probe. No user request waits for the canary,
and it remains outside CI (§10.4).

If the cold preprocess budget fails, the lazy-cache design is what protects the user
experience - it is paid once per part, ever.

## 12. M2 mount-authoring contract

M2 turns a triangle clicked in the browser into a durable mount frame. The apparently
small word "triangle" crosses the mesh cache, meshoptimizer, Three.js, HTTP and the
metadata write path, so this section fixes that contract before any handler or viewport
code grows its own interpretation. It does not specify assembly transforms or compatible
part selection; those are outside this contract (SPEC §5.3).

### 12.1 The authoring mesh and selection identity

**Tier 0 of the cached `.symesh` is the authoritative authoring mesh.** More precisely,
it is the exact byte stream served at `/mesh/<mesh-key>.0.symesh`, after tier 0 has been
crease-split, reordered by `meshopt_optimizeVertexCache`, and compacted by
`meshopt_optimizeVertexFetch` (§6.3). Three.js `Raycaster` reports `faceIndex` as the
triangle ordinal in that indexed `BufferGeometry`, so only that file has the same
triangle order the browser clicked.

The server decodes that existing file with `shipyard.wire/decode`; it never reparses the
STL or reruns `shipyard.mesh.lod/generate` to answer a selection. Regeneration would be
wasted work and, across a meshoptimizer upgrade or different native build, is not a
contract that the triangle order remains identical. Lower LOD tiers are never used for
authoring: their triangles describe simplified geometry and do not map back to tier 0.

A selection is the transient triple `(part-id, mesh-key, triangle-index)`:

- `part-id` is resolved against the current catalog and current library root. No path or
  root supplied by the browser is trusted.
- `mesh-key` must equal the key currently recorded for that part, the recorded source
  `mtime` and size must still match the selected source, and the tier-0 file must exist.
  A mismatch is a stale selection, never an invitation to apply the old triangle index
  to a new mesh.
- `triangle-index` is zero-based and must be less than `indexCount / 3`. `indexCount`
  must itself be divisible by three.

The handler validates those facts against one coherent view of the world: read the
catalog snapshot, the library root, and the scan-index entry once, then decide. It does
not read the part from one catalog value and the mesh freshness from a later root after
the settings form may have relocated the library. If the root changes mid-request, the
old coherent view may still return a preview, but it belongs to the part and mesh named
in the event; the next authoring action will be against the new root.

Editing passes a valid retained facet directly to both the form and preview; it does
not infer a replacement from the mount frame. Saved mirrored highlights reflect the
linked original selection using the same part-oriented mirror plane as the preview,
so their display remains exact even when legacy mirror recovery selected a different
nearby component. Frame and capacity guides remain durable source-space geometry.
For legacy mounts without retained IDs, both server and browser choose the nearest
point on a candidate triangle surface, then grow the connected coplanar component.
Triangle centers cannot rank surfaces: a small nearby detail may have a closer center
than the large face containing the mount position. This distance calculation is shared
with proof tools in `shipyard.triangle`.

Triangle order is derived cache state and may change when the STL or mesh pipeline
changes. A confirmed mount therefore retains its selected facet only as
`{:mesh-key ... :indices [...]}`: the entries are ignored unless the current mesh key
matches and can always be regenerated from the static tier-0 mesh.

#### Authored stand sizing and derived variants

`shipyard.stand.transforms` chooses effective physical cylinder cuts: nil export
width uses `:mount/stand-diameter`; an explicit width overrides each stand. Depth
remains `:mount/stand-depth`. Both are finite 0.1–100 mm values. Saved stands retain
`:mount/stand-source-hash` to reject a replaced authoring source.

`shipyard.stand.db` resolves registered source entities by durable owner, reads
fresh contained originals, and transfers cutters using `mesh.source-alignment`.
Facet ordinals never transfer between variants. Recognized generated pitting is
replayed with stand cuts in one Boolean pass from the original: the ordinary pitting
recipe must exactly reproduce the target STL hash first. This avoids feeding Boolean
output with triangle junctions back through strict closed-input validation; arbitrary
imported pitted files receive no exemption. Immutable resized STLs live in
`stand-variants/<part-uid>/<definition-hash>.stl` beside the store directory. Keys
include the original reference and target byte hashes, physical cuts and algorithm
version. Identical sources can share an artifact. Cache misses regenerate from
originals; no source path, source entity or canonical mesh is replaced.

`pitting.db/save!` prepares every registered resized variant before committing
mount definitions. A prospective regenerated pitted STL participates before its
existing compensating publication transaction. Source stamps and authoring revision
are checked before activation. Failure removes newly prepared artifacts; successful
activation prunes obsolete per-part artifacts on a best-effort basis. A crash may
leave unreferenced cache files, never partially activated mount definitions.

HTTP stand saves run on the bounded preparation worker. Poll results are admitted
only for their initiating workspace activation, part selection and source. The
mount form's backend wire preview shares cylinder geometry with subtraction.
`stand.preview` prepares read-only resized variants with source/revision guards and
separate ephemeral mesh identities; the mount inspector and region painter retain
original face/paint identity. The Ship Browser export worker uses the same stand
boundary, with nil meaning saved sizing and an explicit diameter a transient
original-based override. Assembly continues to use its canonical authoring mesh.

#### Mount face trimming

`shipyard.mount.face-brush` reuses the depth-tested visible ID pass from Paint.
Erase strokes remove touched tier-0 triangle ordinals from a form-local draft; no
network write occurs until the mount form is submitted. The viewport adds triangle
wireframes for the selection opened by the form, while preview highlighting follows
the retained subset. History is capped at 30 strokes and supports Undo/Reset. Alt-drag
retains orbit control, and interrupted strokes restore their preceding selection.

Save accepts a distinct, nonempty vector with no triangle-count cap from one
connected authoritative planar or angular selection. It checks current mesh key, source stamps, cache
presence, bounds and facet membership before storing anything. Invalid selections
return feedback into the form status without replacing the erase draft. Trimmed
boundaries are reconstructed from tier-0 triangles. A valid retained selection can
save an ordinary mount even when it has no usable closed outline: keep its frame
and exact triangle membership, omit the outline, and retain direct highlighting.
Require a supported closed outline only when a generated physical cut is requested;
feedback must offer saving without a cut rather than assuming the user trimmed.
Mount position/axes/roll and assembly capacity bounds stay fixed; membership and the cut
outline change, and pit centers derive from the retained outline bounds. Linked mirrors reflect the original subset. Definitions and cut
exports retain the existing atomic publication contract.

Draft selected-face boundary reconstruction, triangle-border lines and pit/recess
profiles are prepared on the shared bounded preparation service (On-demand feature preparation), with the
same `shipyard.pitting.geometry/profiles` JTS inset rules used for physical cuts.
The browser performs highlighting, picking and guide transforms only; it does not
run `cut/outline`, Clipper offsets or `WireframeGeometry` for trimming.
`POST /mounts/preview` accepts a bounded Malli-validated EDN descriptor containing
the current part/mesh, frame, selected triangle ordinals, optional opening
selection, dimensions, capacity and mirror settings. It returns a small resource
envelope immediately. `GET /mounts/previews` prepares the saved cuts independently
of the draft. Neither endpoint writes mounts or STL outputs.
Prepared resources use a little-endian 20-byte header (magic, version and three
segment counts) followed by float32 XYZ endpoint pairs for cuts, mirrored cuts and
opening-selection borders. Shared CLJC validation checks format, capacity and exact
length; the browser attaches aligned typed-array views directly to line buffers.
Keys include source mesh, preparation version, selected ordinals, dimensions,
orientation/mirror settings and authoring revision. Source and authoring freshness
are rechecked at publication and delivery. Draft requests coalesce after 100 ms of
edits and cancel their preceding fetch; installation also checks preview sequence,
form identity, current mesh and workspace activation. Cancel and teardown release
line geometries and reject all late results. Failed preparation leaves highlighting
and form editing available; the next edit can retry. Saved cut lines retain the
workspace-owned Mount colors visibility.
Live highlights reuse up to four selection-position buffers per displayed source,
with a 2 MiB cap, so dimension edits do not rematerialize unchanged selected faces.
Form frames are decoded once per unchanged form value. Teardown clears the selection
cache and disposes every rendered line/highlight geometry.

### 12.2 Geometric edges and facet growth

Crease splitting deliberately gives one geometric point several vertex ids (§6.2), so
adjacency cannot use index-buffer ids. A geometric point is keyed by the three exact
float32 position bits, with `-0.0` folded onto `0.0`, exactly as the position weld does.
A geometric edge is the unordered pair of those point keys. Source positions and
triangle indices are never rewritten or snapped.

Angular mount picking shares `regions.surfaces/angle-adjacency` with the region
painter: filter each edge connection by its two neighboring triangle normals.
Flood exact coordinate-shared edges first. Repair only boundary triangles and
nearby candidate triangles using the seam tolerance, then expand their exact
components; repeat until no new triangles join. This keeps geometric seam
processing local instead of subdividing every edge in a large source mesh.
Legacy planar/seed-bound callers retain their admission rule below. Split directed
edges at existing interior vertices before geometric seam lookup. Thus an unsplit edge A–B
connects to A–M and M–B at a T-junction, and wholly contained overlapping edges
also connect. A positive-length common segment is required: point contacts,
crossing edges and disconnected coplanar islands are not connections. A JTS
STRtree over the two widest coordinate axes limits vertex candidates; final
segment-line distance is checked in all three dimensions. The global Settings
seam tolerance defaults to **0.005 mm**, validates finite values in **[0, 0.1] mm**,
and persists as `:settings/mount-seam-tolerance-mm` in the shared store. No saved
value means the default; reading it does not write settings.

For picked topology and outline derivation only, deterministically map nearby
vertices to fixed representatives within that tolerance, then split edges at
existing vertices within `max(1e-6 mm, seam tolerance)` of the segment line.
Representatives are selected in coordinate order, nearest first with coordinate
tie-breaking; only representatives can absorb later points, preventing transitive
tolerance creep. Collapsed edges are ignored. Zero disables endpoint clustering
and retains strict connectivity with the arithmetic line-test epsilon. The same
rule handles seams with differing edge subdivisions. Source mesh buffers and
triangle ordinals stay unchanged. A shared positive-length segment remains
required after normalization; point-only and crossing contacts are not adjacency.

Every triangle sharing a resulting geometric segment is a candidate regardless
of incident-triangle count. Mirrored closed hull halves can retain internal caps
at their seam; those caps must not divide the exterior mounting surface. Winding
and the applicable neighboring-angle or legacy seed/plane test governs admission. Server-derived outlines
use the same edge splitting before internal edge cancellation, so the seam does
not become an outline, influence the roll default, or block preview/Save.
After endpoint normalization, outline reconstruction first subdivides using the
arithmetic line epsilon alone. Preserve a complete single loop rather than
inserting merely nearby vertices into an already-connected face: thin source
triangulation can put intentional vertices within the seam tolerance of an edge.
Only try approximate line subdivision when needed; if that fails, retain any
valid strict loops. Never discard a valid strict boundary because an approximate
reconstruction fails.

Starting at the selected triangle, flood through neighbours that satisfy both tests
against the **starting triangle**, not against the most recently visited triangle:

1. their oriented unit normals differ by at most **1.0 degree**
   (`dot(candidate, start) >= cos(1 degree)`); and
2. every candidate vertex is within **0.01 mm** of the starting triangle's plane
   (`abs(dot(start-normal, vertex - start-point)) <= 0.01`).

For mount authoring with a finite 0–90° `face-angle`, each neighboring pair must
satisfy `dot(normal-a, normal-b) >= cos(angle) - 1e-10`, exactly as the region
painter. Do not compare every face with the clicked normal or apply a seed-plane
bound. Gradual curvature can therefore connect a complete component. The first
`/facet` pick supplies the configured 1° default explicitly, and angle changes use
the same rule. Callers without an angular override retain the legacy planar tests.

The mesh-scoped `face-seed` anchors the chosen component even after trimming removes
that triangle. Preview and Save validate subsets against its component. Persist
`:seed`, `:angle-deg` and `:angle-rule :adjacent` with the retained indices in
`:mount/facet`. Hidden `face-rule` metadata carries `adjacent` or `seed` through
HTML and preview requests. Old records without the rule edit using `seed`,
preserving their previous selection; any new pick or angle re-selection always
uses `adjacent`. Neither hidden rule nor the old seed-bound mode is a user control.
The global seam default is captured once per pick and transported as hidden
`face-seam` metadata (not an authoring control), validated at the same bounds in
HTML and preview requests, and persisted as `:seam-mm`. Changing Settings applies
to fresh picks/re-selections; editing, trimming, preview and Save use the retained
value. Legacy retained faces without `:seam-mm` edit with zero seam tolerance.
Asynchronous preparation keys include the captured tolerance.
They are ignored with the other facet data after a source identity change.

The form's tolerance field reissues `/facet` for its original seed. Re-selection
resets trimmed membership and recomputes the frame; other unsaved mount controls
survive. The client supplies the seed/tolerance to the existing bounded asynchronous
`/mounts/preview` descriptor too, so border/cut preparation shares Save's admission
rules. Membership and geometry remain server-computed; client code only posts values
and consumes the admitted response under the existing request/activation guard.

For legacy planar callers, the seed angle admits exporter noise without joining
a visible bevel; the plane distance is two orders of magnitude below the 1 mm
features being picked in the reference collection. Both values live in `resources/config.edn` as
`:facet-angle-deg` and `:facet-plane-epsilon-mm` under `:shipyard.mesh/cache` when the M2
geometry component is added, so the real Cruiser probe can tune them without changing
the algorithm.

A triangle is degenerate when any coordinate is non-finite or the magnitude of its cross
product (twice its area) is at most **1e-12 mm²**. A degenerate selected triangle is an
error. Degenerate neighbours and triangles whose winding reverses their normal are not
crossed. The returned facet indices are sorted ascending for repeatable tests and event
payloads, although they remain transient.

Within each flood, a triangle is expanded only once. All connected triangles
meeting the applicable neighboring-angle or legacy seed/plane tests are included, even if the source has
duplicated same-facing coplanar triangles. Picking does not repair or deduplicate source
geometry; unsupported outlines retain the frame fallback and selected faces for
ordinary mounts. Cut requests retain their boundary validation.
Disconnected coplanar islands are never joined by plane alone. The manifold-only adjacency
used for boundary kind hints and legacy frame recovery retains its existing behavior;
the expanded candidate rule belongs to explicit face picking.

For a newly picked face, the wizard uses the facet boundary as a non-binding kind hint.
If every non-coplanar boundary neighbour lies on the positive side of the selected
normal, the face is surrounded by a recess and the initial kind is `:socket`; a convex,
mixed, or open boundary starts as `:plug`. The select remains editable, and an explicit
form value or existing mount always wins over this geometric suggestion.

### 12.3 A stable mount frame

Frame derivation is pure JVM geometry over the selected facet and proceeds in sorted
triangle order:

1. `:mount/pos` is the component-wise midpoint of the minimum and maximum coordinates of
   all facet vertices. It is not a vertex average, which weights vertices by how often
   triangulation happens to reference them.
2. `:mount/axis` is the normalized sum of the facet triangles' unnormalized cross
   products. It therefore weights by area and follows the mesh winding. A zero or
   non-finite result is an error. If a neighboring-angle
   selection wraps a closed surface and its area-weighted normals cancel, use the
   clicked triangle's normal to retain a valid authored frame.
3. Recover actual wound boundary loops, cancelling internal triangle edges, and
   collapse collinear boundary vertices. Choose the longest boundary edge and set
   `:mount/roll` to the normalized in-plane perpendicular `axis × edge`. Canonicalize
   its sign by the first nonzero source component. This follows the face geometry,
   including concave boundaries, independently of the part's orientation. Equal
   non-parallel longest edges report `:roll-ambiguous? true` but still choose an actual
   edge deterministically. Only an unavailable usable boundary falls back to a world
   axis projected into the plane.

The authoring boundary retains this geometric frame and reports
`:roll-source :boundary-edge-normal`. New capacity splits default to `:horizontal`,
whose divider lines follow roll, so both the initial horizontal alignment arrow and
capacity dividers are perpendicular to the chosen edge. Section centers run along
that edge. Explicit horizontal/vertical choices and Twist remain adjustable; existing
saved frames and split directions are retained when reopening. Saving Twist encodes
the adjustment in durable `:mount/roll` rather than an editor-only angle.

Optional `:mount/alignment-axis :horizontal|:horizontal-negative|:vertical|:vertical-negative`
selects a directed tangent in the authored plane: ±`roll` for horizontal and
±`axis × roll` for vertical. Absence means no alignment constraint. The wizard exposes
None and the four signed directions; Twist updates the arrow with the frame. Live and
saved white arrows use the same shared `shipyard.mount.alignment` geometry and follow
mirrored frames. Reflection preserves the local horizontal sign and reverses the
local vertical sign because the reconstructed right-handed Y is inverted. The optional keyword is stored on the existing Datalevin mount
component, validated before writes, and omitted when cleared. Edits/re-picks, face
trimming, capacity sections and linked mirrors carry it without changing source-face
identity or mount positions.

The viewport renders a second Three.js scene through an orthographic camera into a
scissored upper-right corner of the canvas. Its asymmetric wireframe box follows the part
quaternion; red `+X`, green `+Y`, and blue `+Z` arrows stay aligned to the canonical frame.
Matching circular arrows show positive rotation around each axis using the right-hand
rule. Each render frame copies the main camera quaternion to the orthographic camera and
places it on the equivalent viewing ray, so orbit controls rotate both views together
without moving the widget on screen.

On every successful result, position and all vector components are finite, axis and roll
are unit length within `1e-9`, and `abs(dot(axis, roll)) <= 1e-9`. The derived +Y is
`axis × roll`, making `(roll, +Y, axis)` a right-handed frame; the authoring preview draws
all three directions. Computation uses doubles; only the final durable vectors are
ordinary EDN numbers.

### 12.4 Symmetry plane and mirroring

Physical cut settings are optional `:mount/cut` data, with `:kind :pit|:recess`,
`:depth`, `:diameter` (pit) or `:border` (recess), and the authoring `:mesh-key`.
`:mount/outline` contains oriented source-space boundary loops, including holes.
The server derives them from authoritative tier-0 triangles before generating;
it does not trust a posted outline for subtraction. Reflection reverses loop winding
and reflects every source point while preserving the stored right-handed frame.
Pit positions use the shared capacity-section calculation on temporary frames and
bounds derived from the retained outline, independently of assembly alignment.

`pitting.geometry` accepts closed positive-volume surfaces whose directed edges
have balanced opposing uses, including shared edges where closed sheets meet.
Before subtraction it cancels exactly coincident, opposite-wound triangle pairs
on internal boundaries of joined solids, retaining every other triangle in source
order. This preprocessing applies only to the solid used for cuts; source STL bytes,
render geometry, facet indices and authored frames remain unchanged. It requires
exact coordinates and an unambiguous pair of nondegenerate faces; no tolerance-based
welding or general mesh repair occurs. The remaining surface must still be nonempty,
closed, consistently oriented and positive-volume. Same-facing or ambiguous duplicates,
open edges, unbalanced winding and degenerate/nonfinite faces remain invalid. Inward cavity winding and source
coordinates are preserved; generation does not fill holes, repair intersections
or require a manifold boundary.

`pitting.geometry` uses JTS even-odd polygons, a negative mitered buffer and polygon
triangulation for recesses; pits use 64 circular segments. Shared `mount.cut/pit-rings`
projects the retained outline into the mount plane, recenters a temporary cut frame
at its bounding-box midpoint and splits those retained bounds for multiple pits.
Authored attachment frames and assembly section bounds stay unchanged. Cuts without
an outline retain the legacy frame/section fallback. Both extrude from 0.02 mm
outside the face to the requested inward depth. JCSG's polygon-bound optimization
limits BSP subtraction to source polygons overlapping each cutter. The browser's
Clipper mitered inset uses 0.00001 mm coordinates and displays opening, floor and
wall wireframes with depth testing/writes disabled and render order 1000. Saved cuts
follow the mount-color display flag across Part Browser inspector tabs, and live form edits use the same
source-space frames and section centers.

`pitting.db/save!` serializes generation with the library-relocation lock, checks
source freshness and all cut mesh keys, requires a closed source with consistent
winding and positive signed volume, generates from the original STL, and stages the complete binary
result beside its source. A shared-store transaction saves definitions, atomically
replaces the sibling `-pitted.stl`, and records its variant/source metadata (relative
path, size and mtime) on the existing part. The source entity retains its identity
across regeneration. After commit, the library's in-memory inventory gains the variant
without invalidating the original source's mesh cache or rescanning other parts.
Publication or transaction failure rolls back the database and restores the prior
output bytes and timestamp, or removes a newly published file. Removing the
last cut writes the original bytes to that sibling. An expected part revision guards
the commit against concurrent authoring changes; save/publication/rollback hold the
shared store lock. Datalevin and filesystem writes
are separate transactions: a process interruption between them can leave a new
output beside older definitions; saving again regenerates it. Neither generation nor
publication overwrites the original source.

M2 supports the three axis-aligned planes in the part's canonical coordinates. A plane is the
transient pair `{:axis :x|:y|:z :offset number}`. The UI defaults the offset to the dense
mesh bounding-box midpoint on the chosen axis after rotating dense vertices into canonical
coordinates, retaining source translation, and defaults the axis to `:x`, but always
shows both for confirmation; print layouts mean neither the origin nor a guessed axis is
universally correct. The offset is editable, which covers parts whose symmetry plane is
away from zero. The server supplies per-axis midpoint defaults on each new picked face
and pair-edit form. Plane changes select the corresponding default before updating
the preview; explicit/saved offsets survive rendering, validation and reopening.
The submitted offset drives both preview reflection and durable mirror generation.

For unit plane normal `n` and plane offset `d`, choose `q = d n`. Reflection is:

```
point'  = point - 2 n dot(point - q, n)
vector' = vector - 2 n dot(vector, n)
```

Transform the selected canonical plane normal into source space with the inverse part
orientation. Reflect `:mount/pos` as a point and both `:mount/axis` and `:mount/roll` as vectors, then
renormalize and remove any accumulated roll component along the axis:

```
axis'' = normalize(axis')
roll'' = normalize(roll' - axis'' dot(roll', axis'') axis'')
```

If that final roll length is not usable, fall back to the same world-axis projection rule
used when a picked facet has no usable boundary, and keep the preview marked as manually adjustable.
Reconstructing +Y as `axis'' × roll''` preserves a right-handed stored frame; applying a
reflection matrix to all three basis vectors would instead create a left-handed frame. A
position within the facet plane epsilon of the symmetry plane is a centreline mount and
is not offered as a duplicate. Plane choice, offset, and suggested port/starboard ids
remain wizard state; only an accepted mirrored mount is durable. Both members carry
reciprocal `:mount/mirror-id` values, with the generated member marked
`:mount/origin :mirrored`, so edits and deletion remain pair operations.

### 12.5 HTTP and htmx contract

The endpoint is `POST /facet`, using the existing form parameter middleware. Its fields
are `part-id`, `mesh-key`, and decimal `triangle-index`. The triangle field is an
unsigned base-10 integer string; blanks, signs, decimals, exponents and negative values
are malformed selections. A route outside `/part/*id` avoids the catch-all path and the
encoded-separator ambiguity described in §7.

A valid request returns status 200 and a small facet-preview fragment for the wizard. The
handler passes this event map to the existing `htmx/fragment` helper:

```clojure
{:events
 {:facet-preview
  {:part-id "Human Navy Fleet Bundle/Cruiser/Hull"
   :mesh-key "3f9a..."
   :triangle-index 42
   :facet-indices [40 41 42 43]
   :frame {:mount/pos [0.0 2.0 4.0]
           :mount/axis [0.0 0.0 1.0]
           :mount/roll [1.0 0.0 0.0]}
   :roll-ambiguous? false
   :roll-source :boundary-edge-normal}}}
```

`htmx/fragment` names the event `shipyard:facet-preview`; on the wire it follows §7.1
exactly, with JSON as the envelope and the event value as one EDN string. The browser must
treat the returned `facet-indices` as indices into the mesh named by the same payload, not
whichever mesh happens to be visible when an asynchronous response arrives.

Errors return an explanatory HTML fragment and a `shipyard:facet-error` event whose EDN
payload is `{:code keyword :message string :part-id string-or-nil}`. The viewport listener
clears any existing preview when it handles this event, so correctness does not depend on
the dispatch order of a second clear event.

| Condition | Status | `:code` |
|---|---:|---|
| missing or malformed field | 400 | `:invalid-selection` |
| part absent from the current catalog | 404 | `:part-not-found` |
| part has no current mesh key or tier-0 cache file | 409 | `:mesh-not-ready` |
| key mismatch or source mtime/size changed | 409 | `:stale-mesh` |
| triangle index outside the decoded mesh | 422 | `:triangle-out-of-range` |
| selected triangle or derived frame is degenerate | 422 | `:degenerate-facet` |
| cached bytes fail `.symesh` validation | 500 | `:invalid-mesh-cache` |

The 409 responses tell the user to reopen the part and wait for preprocessing; the 422
responses tell them to pick another face. Internal exception text and filesystem paths
never enter the response.

Two additional viewport events complete the lifecycle. `shipyard:authoring` carries
`{:state :enter :part-id ... :mesh-key ...}` for preview/edit entry. Raycast selection
follows the active Mounts inspector tab in Part Browser; saving keeps that tab selected,
and switching to Part or leaving the workspace exits face picking.
`shipyard:clear-preview` has no payload and is
sent on part change, wizard cancellation, or a successful save. A new preview replaces
and disposes the previous highlight and gizmo before adding its replacements.

### 12.6 Durable and transient values

The shared database is the source of truth. A confirmed mount stores only durable authoring
data:

```clojure
{:mount/id :port-weapon-1
 :mount/kind :socket
 :mount/accepts #{:weapon}
 :mount/pos [0.0 2.0 4.0]
 :mount/axis [0.0 0.0 1.0]
 :mount/roll [1.0 0.0 0.0]
 :mount/origin :picked}
```

`:mount/id`, kind, accepts, position, axis, roll, optional alignment axis and origin
are durable. The normalized
`:part/orientation` quaternion is durable on the part entity; missing or malformed
values resolve to identity. A manual
`:part/role` override is durable on the part entity and takes precedence over
`:part/role-hint`; inferred role and its evidence remain derived catalog data. Once M2
adds manual roles to the catalog transaction, browsing displays the manual role as
authoritative and keeps the original hint only as evidence, never as a compatibility
fact.

The selected triangle, ambiguity flag, roll source, symmetry plane, unsaved Twist
adjustment, form validation state and preview geometry are
transient. A confirmed mount additionally keeps its selected facet's mesh-key-scoped
triangle indices as derived render data, in the same database transaction (§1.2). Positions, normals and index buffers never otherwise enter Datalevin.

#### 12.6.1 Bulk orientation

The **Part Browser** orientation grid implements SPEC §9.4. Its server boundary is
`shipyard.bulk-orientation.{routes,handlers,transforms,views}`. The workspace registry
owns selection and filters; interactive pose editing and card rendering live in
`src/cljs/shipyard/viewport.cljs`. Shared quaternion math
lives in `src/cljc/shipyard/part/orientation.cljc` and runs on both runtimes. This section
describes the Part Browser grid workflow and its workspace contract.

**Authority and selection.** The server owns catalog queries, preview eligibility, mesh
preparation and durable writes. Table filters reuse catalog bundle/class/role/name
queries and add `orientation=all|unset|saved`; absent orientation filter means all.
Published rows expose three Yes/No variant columns from `:part/variants`. The independent
`has-unsupported`, `has-supported` and `has-pitted` filters accept an empty value,
`available` or `missing`; `has-pitted` covers both generated pit and recess outputs.
`part-browser.transforms/matches-availability?` intersects the requirements with the
existing Variant filter and catalog filters. Active availability filters include
supported-only rows. The shared pagination filter keys also drive workspace retention,
chunk admission and select-all transport; individual navigation reuses the complete
filtered cohort. No variant geometry or new durable state is loaded for these columns.

Saved means a valid saved quaternion exists, including identity. Missing/invalid
metadata is treated as unset and previews at identity at this boundary (§12.6).

The server holds the selected part ids independently of which filtered rows are
currently visible. The table header checkbox adds or removes the complete matching
set, preserving selected nonmatches. Clear filters resets all controls, submits the
ordinary filter request and retains the selected set. Its checked,
mixed and disabled states are projected from all matching ids, including unloaded rows,
and refreshed after individual selection changes. Checkbox changes submit the visible ids and checked values; the
server replaces that visible subset and retains selected parts hidden by filters.
Server-rendered table rows, selection counts and Render controls reflect this state.
An accepted workspace transition disables native selection checkboxes, row actions and
enabled inputs/selects in `data-workspace-filters` forms until the response arrives.
Part Browser, Ship Browser and assembly filter forms share this admission guard, so
late responses cannot overwrite edits to outgoing filters. Already-disabled filter
controls are excluded from the temporary guard and retain their disabled state.
Selection responses replace count/Render controls, grouping visibility, column-editor
visibility, its Update selected button and status. The column form uses `hx-preserve`
to retain entered values and focus/caret across selection and table responses. Import
and destination-library forms have different ids, preventing draft fields or Variant
controls from crossing contexts. Visibility and button availability derive from the
whole server-owned selection (at least two ids). Column controls and row summaries use
one shared CSS grid track definition, within the sticky table header.
The bottom selection toolbar holds separate sibling forms for Import ZIP and orientation.
Selection responses replace only the orientation form, preserving the import action's
library-root availability and chooser transport. Empty status elements occupy no space;
active import review keeps its archive/publication controls above the filters.
Render submissions sort the selection by id for stable card order. The server parses
an EDN vector of string ids, removes duplicates while preserving order, resolves ids
against the current catalog, and excludes unknown or unpreviewable parts. Empty/invalid
selections, or selections with no remaining previewable entries, return 422.

**HTTP and mesh preparation.** Routes declare Malli transport schemas, sharing common
contracts through `shipyard.http.contracts`; malformed transport is rejected before handlers.
The nested EDN values have separate shape and domain validation.

| Route | Inputs | HTML result |
|---|---|---|
| GET /workspace/browse | optional filters, `part-id` to open the editor, `table=1` to return to the table | Workspace context, selector, filters and retained grid or table |
| POST /orient/selection | `visible`: EDN vector; optional checked `selected` ids | Updated server selection, count and Render controls |
| GET /orient/parts | optional bundle, class, role, q, orientation | Filtered rows in `#bulk-orient-results` |
| POST /orient/render | `part-ids`: EDN vector of string ids | Preview grid inside `#bulk-orient`, or 422 selection error |
| POST /orient/save | `orientations`: nonempty EDN map of string ids to quaternion vectors | Result inside `#bulk-orient-status`; 200 all saved, 422 invalid payload or any failed part |

Render uses cached tier-0 meshes or queues source preprocessing through the existing
background jobs. Cards carry `data-bulk-part`, `data-orientation` and, when ready,
`data-mesh-key`/`data-mesh-url`. Render starts a server activation; a 400 ms HTMX poll posts the selected ids with
`poll=1` to retain that activation while
any entry is preparing; polling stops once every entry is ready or failed. Rotation,
angle, copy and reset controls are disabled while server preparation remains pending.
Polls replace those server-owned controls separately from the rotation-step choices,
whose stable DOM lets a press finish even when a preparation response arrives mid-click.
Missing sources and preprocessing failures are reported per card. Each client mesh
fetch has a token; a completion may install a mesh only if its entry still owns that
token and activation. Each client entry has loading, ready or failed state. Network,
HTTP and decode failures render on the named card; Retry clears only that failed entry
and starts a fresh token, retaining healthy cards and dirty poses. DOM replacement
reprojects each entry’s status onto the current card. Scene cleanup invalidates pending
completions, including failures and retries from previous grids.

**Editing semantics.** Each loaded entry has a normalized source-to-canonical
quaternion `[x y z w]`, a saved baseline and a dirty flag. Selection, working quaternions,
rotation step and dirty flags are transient; they are not durable entities.

Relative toolbar turns use `rotate-around-world-axis`, multiplying the delta on the
left: `q-next = q-axis(delta) * q-current`. That preserves fixed canonical axes after
earlier turns. The numeric controls instead read `[yaw pitch roll]` from the current
quaternion, replace the selected component, and rebuild with
`q = qZ(roll) * qX(pitch) * qY(yaw)` (ZXY convention). Input commits on `change`, accepts
finite degree values, and applies independently to each loaded entry. Do not implement
an absolute field as a delta or overwrite the other two components across the set.

Copy first chooses the loaded entry with the lowest part id and copies its complete
current quaternion to all loaded entries. Relative turns, absolute edits and copy mark
the affected entries dirty. Reset restores each entry's saved baseline and clears dirty
flags without sending a save request. Save is disabled when there are no dirty entries.

**Grid rendering and lifetime.** Each preview card has its own Three.js scene and
perspective camera, framed around that model's bounding sphere with a common viewing
direction. One shared WebGL renderer draws these scenes into the cards' DOM rectangles.
Use the full card rectangle as the viewport and its intersection with the scrolling
grid and canvas as the scissor rectangle. Recompute camera aspect/framing for the card
size; scrolling clips the model without changing its framing. A collection of parts in
one shared world-space scene does not implement independent card previews.

Back to table ends the preview session: dispose its meshes/materials, invalidate
pending mesh fetches and retain the selected-id set. Its server-owned workspace transition
marks the session as table mode and renders the current filters. Rows, angles, counts
and filter membership come from the catalog after Save, including partial successes;
the server-owned selection survives the swap. A subsequent Render selection
starts from the catalog's saved poses. This explicit action is distinct from changing
workspaces, which must preserve Part Browser's logical session under §14. Preparation polls replace only the cards and editing controls; the Back button stays
in place so polling cannot remove or move it during a click.

**Persistence and partial failure.** In the capture phase of form submission, serialize
only dirty entries into the hidden `orientations` field before HTMX reads the form.
The server parses and validates the entire map before writing: it must be nonempty,
have string keys and have four-component, finite, nonzero quaternions that can be
normalized. Shared `math/normalize` scales by the largest component before squaring,
so large finite quaternions cannot overflow into zero. New save requests use this strict
normalization; only missing/invalid legacy metadata retains the preview identity
fallback. An invalid member rejects the whole payload without writing any member.

For a valid map, save known parts individually through `catalog.db/save-part-orientation!`.
Each write atomically updates `:part/orientation` on that part’s database entity, preserving mounts and unrelated metadata (§1.2). This is atomic per part,
not one transaction across the selection. Unknown ids and write failures are reported
as failed; successful writes are retained. The result carries saved ids, request sequence and activation in the HTML
`data-bulk-save-result` attribute and names failures in the visible status text. CLJS
captures submitted poses before serialization; the shared pure `save-state/acknowledge`
transition advances only those baselines, preserving newer previews and dirty flags.
Each result is consumed once. Failed parts remain dirty and retryable. Duplicate or
older request sequences are rejected before writes; Back and Render advance activation
to reject responses from finished grids. On workspace restoration, current catalog
baselines are reconciled while dirty working poses remain intact. No orientation map or accumulated session state is carried
in response headers.

**Workspace restoration.** Preserve Part Browser's filters, selected
ids, table/grid mode, step, working poses, baselines, dirty flags and display settings
across workspace switches, reconstruct its own preview and synchronize the selector.
Resource disposal may release GPU objects while retaining this logical state. Delayed
mesh, poll and save responses must respect the owning workspace and activation (§14.2).

**Verification.** Required E2E coverage for behavior changes (§10.3) includes
per-card rendering across rotation, scrolling and resizing, filter/selection retention,
disabled unpreviewable rows, all three axes and step sizes, deterministic Copy first,
Reset to differing saved baselines, no writes before Save, partial-save retry and
round-trip persistence. M4 must additionally exercise leaving and returning with dirty
poses and distinct workspace settings, plus delayed responses, as required by §14.4.

### 12.7 Fixture that fixes the contract

`test/fixtures/m2-facets.stl` is one small binary STL, generated by the fixture helpers
and passed through the real tier-0 pipeline before selection tests. In millimetres it
contains:

- a 4 × 2 rectangle on Z=0, split into two triangles;
- a vertical rectangle sharing the first rectangle's Y=2 edge, exercising a hard edge
  and the distinct vertex ids created by crease splitting;
- a second 2 × 1 rectangle on Z=0 beginning at X=6, coplanar but disconnected; and
- a disconnected 2 × 2 square on Z=3, whose equal non-parallel boundary edges require a
  deterministic edge choice and an ambiguity flag.

The first pick returns exactly the two triangles of the 4 × 2 rectangle, not the vertical
or disconnected rectangles, with position `[2 1 0]`, axis `[0 0 1]`, roll `[0 1 0]`, and
`:roll-ambiguous? false`. Picking the square returns its two triangles and
`:roll-ambiguous? true`. Tests also construct reversed, non-manifold, invalid-index and
degenerate cases in memory; they do not need more committed binary fixtures.

### 12.8 M2/M3 boundary

M2 may derive, preview, mirror, classify and persist frames. It may not place one part on
another, evaluate `:mount/accepts`, choose compatible components, create loadout slots or
align a child mount to its parent with the global-Y assembly transform. Those are M3
behaviours even though the shared frame representation and `geom.cljc` make them
technically possible earlier. The M2
end-to-end proof stops after mounts reload from the database and render plausibly on the
individual parts that own them.

## 13. M3 assembly contract

### 13.1 Authored compatibility and draft identity

The current catalog stores a durable `:part/role-override` as `:part/role-hint` with
`:part/role-source :manual`. The effective `:part/role-hint` authorizes compatibility
regardless of whether its source is `:manual`, `:inferred` or `:class`; a manual role
overrides scan inference. Filter the immutable catalog for accepted roles, then validate exactly
one plug, finite orthonormal frames, renderability and
source availability. Bundle must match the root unless the draft's
`:allow-other-factions?` setting is true. Class must match the root unless the candidate
has the built-in `Universal` class. Missing class is an ordinary value, not a wildcard;
Universal candidates also work on classless hulls. The shared model receives the same
explicit options for candidate lists, assignments, nested slots, placements, mount
markers and saved-class validation. Disabling cross-faction use validates the whole
tree and rejects foreign assignments without pruning the draft. The checkbox is a
revision-guarded server mutation; it does not create a browser model store.
Selecting a root requires a renderable `:hull` or `:hull-section`. Save, preview, edit
and duplicate reuse these assembly rules without imposing a manual-role requirement.

Save stores the optional `:loadout/allow-other-factions?` boolean on the loadout entity.
Missing values default false. Edit, Duplicate, previews and named ships carry it into
their own draft projections. Canonical draft saves omit false, and dirty detection
treats explicit false as equivalent to absence. Universal is owned by the shared
vocabulary built-ins and cannot be renamed or deleted in Settings.

The Integrant-managed draft is immutable data held in one atom, with no durable writes:

```clojure
{:revision 3
 :hull "Human Navy Fleet Bundle/Cruiser/Hull"
 :assignments
 {[[:port-1 0]] "Human Navy Fleet Bundle/Cruiser/weapons/Weapon Battery"
  [[:port-1 1]] "Human Navy Fleet Bundle/Cruiser/weapons/Weapon Battery"
  [[:port-1 0] [:turret-pit 0]]
  "Human Navy Fleet Bundle/Cruiser/weapons/turrets/Dorsal Turret"}}
```

The root slot path is `[]`. Each child appends `[mount-id ordinal]` to its parent's
path. Ordinals start at zero and are stable under assignment changes. The same mesh
may occupy any number of sibling slots; ancestor part repetition is forbidden.
Replace/clear prunes the entire descendant subtree. Missing parts, duplicate mount ids,
invalid frames, incomplete splits, cycles and unreachable assignments return structured
diagnostics; they never silently invent positions or compatibility. Catalog changes
are validated again on every operation, including library relocation and authoring edits.

### 13.2 Capacity authoring

Capacity one uses the authored mount frame directly. Capacity N > 1 requires persisted
split metadata alongside that frame:

```clojure
{:mount/id :port-1 :mount/kind :socket :mount/accepts #{:weapon}
 :mount/capacity 2
 :mount/pos [-19.061 0.0 48.0]
 :mount/axis [-1.0 0.0 0.0] :mount/roll [0.0 0.0 1.0]
 :mount/split {:direction :vertical :bounds [[-12.0 -4.0] [12.0 4.0]]}}

{:mount/id :turret-pit :mount/kind :socket :mount/accepts #{:turret}
 :mount/capacity 1 :mount/pos [238.53 29.31 4.263]
 :mount/axis [0.0 0.0 1.0] :mount/roll [1.0 0.0 0.0]}
```

Bounds are the picked facet's extents projected onto mount +X (roll) and +Y
(`axis × roll`), relative to mount position, in source-space millimeters. Vertical
divides the X extent into equal widths; horizontal divides Y into equal heights.
Each slot origin is its section bounding-box center with the original axis and roll.
There is no arbitrary angle control. The preview and the durable interface overlay draw
the section dividing lines in the same frame on the model. Nonrectangular faces use projected
bounds, not equal-area partitioning. The selected facet indices are retained with the mesh
key that produced them: they are a derived render cache, ignored when that key changes, not
portable geometric identity. Changes to twist or mirrored authoring must recompute/transform
those bounds consistently.
When an older record has no retained face, the server recovers the connected component nearest
its saved frame once, on a bounded background job, then persists the resulting indices. The
detail fragment polls while that happens. This preserves the lightweight viewport path and
keeps legacy mesh scanning out of the browser.
Legacy capacity > 1 records without bounds need reauthoring; show an actionable error.
Capacity is bounded to 256 sections per socket, nesting to 16 levels, and traversal
to 4096 slots per draft; malformed authoring returns diagnostics instead of unbounded work.

### 13.3 Placement and viewport protocol

All shared math is pure CLJC in `shipyard.geom`, reusing `shipyard.math` and
`shipyard.part.orientation`. Serialized matrices are column-major 16-element vectors,
acting on column vectors, with translation at indices 12–14. Validate finite unit
axis/roll and perpendicularity to tolerance `1e-9`, deriving right-handed +Y by cross
product. Gaps default to zero. A child source mesh matrix retains its saved
source-to-canonical pose `Qchild`, with a world-space `Ry(θ)` chosen to oppose the
parent and child mount normals. The resulting translation maps the child mount position
onto the parent mount position plus the gap along the parent axis. For vertical faces,
where the normals do not determine yaw, `θ` aligns the child's canonical forward heading
with the assembled parent's. Incompatible normals are rejected rather than forcing a
non-Y rotation. The root's matrix is its source-to-canonical rotation.

With both mounts' alignment axes set, apply an additional rotation about the assembled
parent normal so the directed tangents agree, choosing a signed angle in [-π, π].
Antiparallel arrows require a half turn. Rotate the
child pose before computing the translation; the gap and mating point remain fixed.
The parent's inherited assembly correction is its rotation with its saved part pose
removed (`C = Rparent · inverse(Qparent)`). Compute the ordinary face/forward yaw in
that canonical parent frame, compose `C · Ry(θ) · Qchild`, then apply the optional
direction turn. This preserves legacy placement when no axes are authored and carries an
opted-in ancestor rotation through descendants whose own joins have no axis.
Malformed optional axes produce `:invalid-mount-alignment`; existing incompatible-normal
validation still applies. Nested matrices are already composed server-side; the viewport applies no additional part quaternion.

Each assembly response carries an EDN envelope in an inert hidden input's
`data-assembly-event` attribute, alongside the panel HTML. Hiccup escapes the
attribute; the viewport reads the decoded attribute after `htmx:afterSwap`,
removes the input, and applies the envelope. Assembly payloads must not be sent
in `HX-Trigger`: matrices, URLs and mount markers can exceed Jetty's response
header limit even for a modest assembly.

```clojure
{:revision 3 :sequence 5 :commands
 [{:op :reset}
  {:op :set :slot [] :part-id "Human Navy Fleet Bundle/Cruiser/Hull"
   :mesh-key "<sha256>" :url "/mesh/<sha256>.0.symesh"
   :matrix [1 0 0 0 0 1 0 0 0 0 1 0 0 0 0 1]}]}
```

`:set` replaces only its slot; `:remove` removes its named slot. Reset clears all
assembly objects and invalidates pending mesh fetches. Commands are ordered, removals
precede sets, and every mutation increases revision. Ignore older/equal revision
events by their monotonically increasing response `:sequence` (including mesh-ready
poll responses at the same draft revision), and reject fetch completion unless both the active mode generation and that
slot's request token still match. A resume snapshot resets at the current revision;
entering browsing or authoring invalidates assembly fetches and disposes its resources.
Duplicate part ids are distinct objects keyed by slot paths. Frame the camera from
loaded assembly object bounds. htmx swaps HTML panels only; the canvas is hx-preserve.

### 13.4 Ring boundary and progressive HTML

Routes are reitit with Malli request/response coercion. Forms carry string ids, a
nonnegative revision and (for slot operations) an EDN path, parsed with a bounded,
validated vector shape. Client transforms are never used. HTML is always available,
including with a missing viewport bundle. Successful responses expose the current
draft as EDN data and the viewport commands as the event above.

| Route | Inputs | Result |
|---|---|---|
| GET /assembly | none | Current panel and resume snapshot |
| POST /assembly/hull | part-id, revision | New root, empty assignments |
| POST /assembly/assign | slot, part-id, revision | Validated assignment/replacement |
| POST /assembly/clear | slot, revision | Remove assignment and descendants |
| POST /assembly/compatibility | revision, optional allow-other-factions=true | Validate and update faction permission; unchecked means false |
| POST /assembly/reset | revision | Empty draft |

Malformed transport returns 400 through middleware. Recoverable domain errors render
in the panel without losing the draft (409 stale revision, 422 incompatibility or
incomplete authoring). Every mutation rechecks authoritative catalog facts. Mesh
preparation uses the existing background jobs/poll/retry flow; do not block requests
on preprocessing, and do not emit a mesh set until its source is ready. No authentication
is introduced for the existing local application. Names, saved loadouts, duplication,
paint schemes and thumbnails remain outside M3.

### 13.5 Named-loadout storage

`:shipyard.loadout/db` is a domain facade over the shared Datalevin store (§1.2).
Its immutable projection is `{:version 1 :loadouts {uuid loadout-record}}`.
Records retain SPEC §8.3's UUID, name, hull, full path-keyed slots and optional
scheme UUID. Names are not unique identities. Creates require unused active UUIDs;
updates and deletes require an existing explicit UUID. Slot assignments are owned
entities referring to shared parts. Deletion tombstones the loadout. Transient
workspace state and unsaved drafts never enter the database. A failed transaction
leaves the previous durable record intact.

The `shipyard.loadout.operations` boundary revalidates the hull and assigned parts against
current authored catalog facts and fresh source files for every Save, Preview, Edit
and Duplicate. Assemble retains `:loadout-id`, `:name` and optional `:scheme` in its
ephemeral draft. Save creates only when identity is absent, otherwise updates that
explicit id. Edit and Duplicate validate before replacing the draft, with no durable
write. Empty mounts are valid, including a hull-only ship. Preserve sparse assignments
exactly; validate only assigned parts for availability and compatibility while retaining
catalog/slot-shape validation. Listing derives the count of reachable unassigned mounts
from the current catalog; it does not persist completeness or invent descendants of
unassigned parts. Invalid trees have no reliable empty-mount count.
Preview uses its own assembly state cell and the shared placement protocol.
`POST /assembly/save` accepts a revision and name through Malli middleware and returns
an ordinary assembly fragment with recoverable validation or persistence errors.

## 14. Workspace ownership and M4 named-loadout workflows

This is the required contract for M4 and subsequent workspace changes. It extends the
M3 draft and viewport protocol in §13. Product requirements are in SPEC §9.2–9.3.

### 14.1 State ownership

`workspace.views/filter-sidebar` shares the filter layout across part tables, import
review, ship tables and the Assembly hull picker. Native `details` and `summary`
provide keyboard behavior; `filter-sidebars.js` opens on pointer entry, closes on
pointer exit, and keeps an in-memory set of pinned sidebar IDs across fragment
replacements. Pinning affects presentation only and resets on page reload. Existing
filter forms, IDs, HTMX requests and workspace state ownership stay unchanged. The
table or assembly controls retain their own scrolling area.

`resources/public/app.css` owns ordinary control appearance globally through low-specificity
element rules: typography, surfaces, borders, focus, disabled states and native accents.
Root palette variables and `color-scheme` theme native dropdowns, checkboxes, radios
and ranges in both Light and Dark.
Component selectors own layout and deliberate visual variants, such as tabs, primary
actions, mount candidates and material color pickers. New or swapped forms inherit
the control theme without needing a panel selector. Mount authoring grids size to
their container and share full-width group shells rather than using viewport-width
breakpoints to choose a column count inside the floating inspector.

Application appearance is a shared durable preference, `:settings/theme` on the
application settings entity, with `:dark` as the default and `:light` and `:auto` as
the other values. `POST /settings/theme` validates and saves it. The shell renders
the hidden `#app-appearance` marker; settings fragments update it out of band. CSS
resolves explicit Light or Auto's `prefers-color-scheme` media query without requiring
the viewport bundle. The shared renderer reads `--viewport-bg` after HTMX swaps and
system-theme changes and updates every existing workspace scene's background. This
token and the canvas CSS background remain dark in every appearance mode. Lights,
materials and model state remain unchanged. This app-wide preference is separate from
workspace-owned model display settings and may change during import review.
Derived part and ship PNG previews have transparent backgrounds so their CSS surfaces
follow either palette. Thumbnail renderer version 2 invalidates older opaque previews.

Model transient application state by workspace identity. Each workspace owns its
selection, filters, working state and applicable viewport settings. In particular,
Ship Browser owns its class table and Assemble editor. The assembly draft and named-ship paint
projection remain distinct model cells within this workspace, so palette preview cannot overwrite
class edits or custom paint. Table filters are separate from assembly hull filters. Part Browser owns a `:view` (`:table`, `:part`, `:variant`, or `:grid`), an
individual `:selection`, a separate `:bulk-selection`, and `:variant-selection`
for the read-only `:variant` view. Exact-file previews use the existing workspace
transition with a source entity key (`variant-file`), not a user-supplied path.
`part-browser.variants/preview-source!` validates and registers the current source
under a distinct library-file preview identity, shared with source thumbnails;
`part-browser.preparation/entry!` handles guarded background mesh preparation.
Variant responses load the exact tier-0 mesh without authored mounts or regions,
and render only Back to table plus file/status text in the inspector. Supported
and pitted sources remain ineligible for authoring and assembly. Its polls preserve
the workspace activation and late responses obey the existing admission guard.
Its table filters and scroll
position survive opening an individual part and returning. `/orient/*` routes are
owned by `:browse`, whose entry point is `/workspace/browse`.
Ship Browser owns export selection and options separately from its assembly draft.
Opening export controls does not transfer a class into Assemble. A read-only export
preview uses the Ship Browser viewport; opening or resuming the assembly reconstructs
its own scene through the existing transition contract. Export routes use `/ships/export`
and the existing Ship Browser activation guard.
Settings is owned by `:settings`, with `/workspace/settings` as its entry point and
`/settings/*` mutations guarded by the same workspace activation boundary. It owns
folder/default form drafts on the server and an empty client runtime sharing the
renderer. The existing canvas remains mounted while the Settings page occupies the
layout. Model runtimes keep their selections, poses and display settings.

Client display state must have the same workspace ownership. A single shared renderer
and canvas may be reused without sharing the logical selection or display settings.

Saved loadouts and authored catalog data remain shared durable facts. Opening a
workspace resolves its own selection against those facts and produces its own viewport
snapshot. If it has no selection, clear the previous workspace's scene and show the
destination's empty state. Invalid selections render an actionable error rather than
silently falling back to another workspace's model.

Implement ownership at the state and operation boundaries. Refactor shared mutable
selection/toggle state and callers that violate this contract; hiding panels, adding
workspace-specific reset callbacks, or restoring only the visible checkbox does not
establish independent state. Workspace switching itself must preserve each workspace's
working state. Opening a class and Duplicate explicitly load the assembly model (§14.3).

Classification management materializes only labels, revisions and socket acceptance
lists for all stored parts, including other libraries and absent sources. Pure plans
validate names, collisions, built-in protection and usage. The store write boundary
reads a coherent snapshot and applies renames or unused deletions atomically; renames
write authored overrides, socket acceptance datoms and one revision increment per
affected part. Registered vocabulary values share that transaction. Active import
review blocks these durable mutations. Cut defaults use `:settings/mount-cut-defaults`
on the application settings entity; HTTP passes them explicitly to mount form views.

Catalog table queries use `catalog/listing!`, a metadata-only projection that excludes
mount geometry and dense region masks. Compact mount kind/acceptance/capacity fields
produce row summaries; mask reference existence supplies the saved-regions boolean
without loading face chunks. Bulk label edits write dedicated name/bundle/class
and role override attributes in one Datalevin transaction; scan observations remain
separate. Source identity and downstream references do not change.

`part-browser.views/metadata-fields` owns the Name/Bundle/Class/Role field set for
individual forms and drawers; classification fields and bulk column inputs use
`vocabulary.views` and its shared picker behavior. Individual saves use the same pure
row edit plan and atomic catalog transaction with only metadata parameters. Opening
an individual part retains the server-rendered vocabulary datalists in the hidden
library panel so classification suggestions survive removal of the table. The response
refreshes the detail panel and shared vocabulary suggestions, preserves the region
editor with `hx-preserve`, and retains the loaded model/pose through the existing
interface refresh event. Transport schemas share the metadata field contract. The old
role-only form, endpoint and request parser are removed. Workspace guards continue to
block the individual editor during imports and reject stale activations.

`part.orientation-views/angle-fields` owns the absolute Yaw/Pitch/Roll input rendering,
rounding and fractional-degree input step used by individual parts and library/import
drawers. Each caller retains its field names, save endpoint, preview behavior and Reset
contract. Relative grid controls continue to use the shared Euler math.
`vocabulary.views` renders fixed-field classification pickers through one combobox
implementation, retaining the server-provided vocabulary and transient dropdown behavior.
`thumbnail.views/lazy-attrs` owns intersection-request attributes; callers supply the
scroll root, endpoint and disabling policy. `loadout.views/named-delete-form` owns named-ship
UUID/confirmation inputs and deletion copy across tables and Manage ship; caller context
and workspace transport guards remain explicit. These rendering helpers own no mutable state.

Row saves can include an explicit pose edit in the same transaction as labels.
Server-rendered degree fields reuse shared Euler math and angle validation; ordinary
form input marks an edited pose without creating a browser model store. Unchanged
fields retain the exact quaternion or absence of a saved pose. The view passes
renderability explicitly, and pure edit plans reject pose writes without an unambiguous
unsupported source. Import rows use the staging catalog/store and existing publication
and cancellation boundaries. A row response refreshes only that drawer and its preview,
preserving other row drafts and bulk selection.

Thumbnails use lazy intersection-triggered HTMX requests, existing preparation jobs and the lowest
cached mesh LOD, except part regions require tier 0 for stable face identities.
Part thumbnail workers load only their own region map on a cache miss and use persisted
region-type preview colors before applying the saved pose. Incompatible source masks are ignored.
A small software renderer produces shaded PNGs from saved poses;
there is no per-row WebGL context or new durable thumbnail entity. Ship previews
compose saved class placements independently of workspace model cells. Named-ship
previews resolve the current scheme and compatible paint against each source mesh.
Use tier 0 when projecting source-bound face masks, otherwise the lowest cached tier;
repeated instances share decoded geometry within a render job. Thumbnail requests are
read-only and do not take the workspace transition lock. Workers resolve current durable
values into immutable render inputs when a source reference is missing. A canonical SHA-256 over these
inputs and an explicit renderer version identifies each derived PNG. Part inputs include
source mesh key, tier, normalized pose and effective region colors; assembly inputs
include every reachable instance's source key, tier, placement matrix and resolved
appearance. Names and other nonvisual metadata do not invalidate images.

`:shipyard.thumbnail/cache` owns a scope on the common background executor and
per-content duplicate suppression. Import preview scopes have independent claims and
cancellation but share the disk cache, render deduplication and worker budget. PNG rendering
and mesh decoding run off HTTP threads and share capacity with mesh preprocessing and
mount recovery. Queue saturation shows an explicit Retry preview action. Failed renders
remain visible and terminal for their input stamp; only an explicit retry or changed
input starts a new attempt. There is no periodic automatic render retry.
PNG files live beside the mesh cache in `shipyard/thumbnails`, survive restarts and use
atomic publication plus LRU eviction (default 128 MiB, retaining at least the newest
entry). Small `.ref` files map part and assembly thumbnail source stamps to existing content keys.
Stamps contain library identity, pose, region entity/revision references and the used
palette, plus mesh identity and tier configuration; they never load face chunks. On a
reference miss, a worker verifies the stamp, materializes immutable rendering inputs,
reuses any existing content PNG and atomically publishes the reference. References share
the cache budget; a missing PNG is a miss even if its reference remains. Concurrent
requests resolving the same image share its render. No durable catalog schema changes
are needed. Assembly stamps add class, named-ship and scheme revisions plus dependency
metadata. HTTP preparation loads attachment metadata only; queued thumbnail closures
retain stamps and mesh keys, while workers read the coherent paint/region snapshot and
decode meshes. Mount-recovery closures retain part ids and mounts, not entire part records.
PNGs and references are disposable derived files, not catalog records. `/thumbnail-images/:key`
validates a 64-hex content key and serves PNGs with immutable HTTP cache headers. Old
jobs can only publish their own immutable key, so they cannot overwrite newer previews.

Control responses must not grow with unrelated mesh or paint data. Assembly validation
and table metadata use attachment-only catalog projections; painted scenes load region
masks only for their installed parts. Scene envelopes omit unchanged geometry and masks, use `:paint`
commands for appearance fields, and carry shared source masks once in
`:region-data`, referenced by `:region-ref`. Appearance patches preserve geometry tokens
and explicitly send nil to clear a prior mask. Compact material and layer values are
reasserted on responses to replace any unsaved local color preview. Polling must still send newly ready meshes. The browser echoes its last applied scene
sequence in `X-Shipyard-Scene-Sequence`; a mismatch forces a full snapshot so canceled
or missed responses cannot strand incremental state. Recovery starts with `:snapshot`
and its authoritative ready-slot paths, followed by complete `:set` payloads. The client
prunes slots absent from that list, retains matching geometry and in-flight fetch tokens,
and replaces changed geometry. Recovery does not reopen a workspace that has left assembly.
Explicit hull, reset and resume operations still use `:reset` and invalidate every slot.
Each workspace records the sequence of its last intentional reset. An acknowledgment
older than that boundary receives another reset, so losing the original response cannot
skip initialization or reuse geometry from before the reset. Retransmission does not
advance that boundary.
Paint detail changes use source-bound `:detail-delta` patches (sets/removals or a smaller
replacement); the acknowledged scene sequence establishes their baseline. Initial scene
loads and sequence recovery still include authoritative full details. Scheme selectors
pull ID/name summaries, and palette previews pull only layer bindings. Face details belong to named ships.
Browser lists request batches of at most 50 rows through HTMX intersection sentinels.
New batches append without replacing earlier rows; restoring a workspace renders its
loaded prefix. CSS content visibility skips layout/painting for offscreen batches,
while image requests remain lazy. Ordinary browsing admits previews on demand; import
review admits every eligible row preview at startup. Mesh preparation and rendering
use the common background pool. Part selection is server-owned and independent of loaded
rows; select-all queries the full filtered catalog. Filter changes restart the list.
Append requests must match the current workspace filters, and the list transport
rejects responses whose originating element was detached. Named hulls load on expansion
through `/ships/hulls/:id` and fetch independent batches; their loaded counts survive
leaving and returning to the table. Table and hull responses never
embed named-ship paint maps. The small independent `browser-lists.js` asset projects loaded-page markers and the
server-rendered selection checkbox's indeterminate property; it owns no workspace or
selection state and does not require the viewport bundle. `GET /thumbnail-progress`
polls the normal and active import preview scopes for actual executing and admitted
queued task counts, including accepted import rows not yet loaded in the browser. It
excludes browser requests, cached downloads and terminal work. A preview job includes
its inline mesh preparation; standalone mesh preparation and mount recovery scopes
remain separate from these counts.

The shared store keeps explicitly added classifications as vocabulary entities keyed by
`[field value]`, with a keyword field and string value. Choice projections combine these
application-wide values with observed/authored labels in the selected library and, during
review, the staging catalog. Role identifiers are normalized by a pure transform.
Part and import row disclosures lazily load the same server-rendered metadata editor through `GET /parts/metadata/row`. `POST /parts/metadata/row` validates all four labels and commits their overrides in one catalog transaction, without changing bulk selection. Its response replaces only the saved drawer and classification/filter choices, preserving other row drafts. Larger 256×176 previews are requested lazily on expansion and use a size-specific thumbnail cache key; list summaries remain metadata-only.

The shared bulk column form uses fixed-field editable classification selectors.
A small ClojureScript DOM enhancement projects datalist values into searchable
dropdowns with keyboard navigation and missing-value choices, independently of WebGL.
Menus remain transient element state; choices and saves remain server-owned.
`POST /parts/metadata` accepts optional string `name`, `bundle`, `class`, `role` fields
and an optional blank or enumerated `variant`. `part-browser.transforms/bulk-edits`
ignores blank/whitespace labels and validates every supplied field before returning one
combined change vector. Metadata fields are excluded from workspace filter retention;
only table scroll/page parameters are remembered by this save path. Empty submissions and selections smaller than two return 422.
Library edits use one `catalog/save-metadata!` transaction. Import label edits use the
staging catalog; when a Variant is supplied, `importer.transforms/bulk-metadata`
validates all single-file targets and builds a combined entry/label plan, published by
`importer.db/bulk-metadata!` through the existing atomic review boundary. Grouped-row
variant errors preserve labels and entries. Neither path changes source identities or
selection. Successful responses refresh table summaries and classification/filter
choices; invalid responses retain the controls and update the status only.
Custom singleton roles participate in socket acceptance and existing assembly matching;
the built-in weapon/turret and shared hull hardpoint constraints remain in force.
Variable-size viewport events exceeding 2 KiB are carried in escaped
`data-viewport-events` body nodes instead of HX-Trigger headers. The viewport consumes
and removes these nodes after an admitted swap, preserving existing event payloads.
Direct mount-face picks use the same event consumer, scoped to their returned form,
immediately after inserting and enhancing the fragment. They consume both header and
body envelopes before any unrelated swap can replay them. The response must still match
the latest pick request, Part Browser activation, authoring part/mesh and connected
target element before it can replace a form or dispatch events. Leaving authoring
invalidates pending picks, including leaving and returning to the same part/tab.
Mount/role/orientation responses preserve the existing region-editor DOM island.
HTMX's default settle delay is zero so new forms are enhanced before the next queued
user action can submit them as ordinary document navigation.

### 14.2 Workspace transition contract

All manual and programmatic navigation uses one transition contract: select the
destination workspace, resolve its state, synchronize the selector and panels, and
render its model with its display settings. The selector must reflect automated
transitions such as Edit and Duplicate without requiring another user action.

Scope server operations, response envelopes, polling and client mesh requests to their
owning workspace. Extend the revision/sequence and request-token guards in §13.3 with
workspace identity and activation generation so late responses from a previous
activation cannot replace the active scene, panels, selector or settings. Returning to
the same workspace must also reject responses from its earlier activation. Reuse the
assembly placement and snapshot logic across editor tabs while keeping class drafts
separate from named-ship paint projections. Preserve the canvas and dispose superseded scene resources as in §13.3.

### 14.3 Ship table and editor

Ship Browser owns `:view` (`:table` or `:editor`), `:inspector-tab`, table `:filters`,
`:assembly-filters`, drawer state and display settings. Table filters include scroll
and comma-separated expanded class UUIDs. Native details render named ships under
their class; double-click and Enter submit an ordinary server-rendered form outside
the replaceable results. Edit, Duplicate and Delete remain explicit row actions.

Mount-color choices are server-owned `:tab-colors` entries keyed by editor tab.
Assembly defaults on; Schemes and Customize default off. Explicit false values are
retained. The most recent inspector tab remains the display context through table
navigation; a fresh table without an inspector uses the workspace's base setting.
`workspace/colors!` projects the effective value for full-page context, transition
events and the toggle response, so the toolbar and viewport share one source of truth.
These transient choices survive navigation and reloads within the running app.
Part Browser uses the same `:tab-colors` projection, with separate keys for Part,
Mounts, Regions, orientation grid and variant preview. Regions defaults off; other
tools default on. Its inspector buttons retain DOM drafts and POST the selected tool
and part identity to `/workspace/display/part-tool`; stale identities or inactive
workspaces are ignored. Tool selection and the color toggle serialize through the
workspace navigation owner. The response updates the toolbar, context and viewport
from the same backend preference. Reloading or resuming the same part restores its
inspector; opening a row from the table starts at Part while retaining all tool choices. Mount
responses select Mounts coherently. Whole-part fill changes only the Regions choice,
and the browser no longer clicks the color toggle automatically on entering Regions.

`/assembly/*`, `/ships/*` and their asynchronous responses belong to `:ships`.
`/ships/tab/assembly` opens its Assembly editor. The client retains only `:browse`
and `:ships` viewport runtimes. A shared
workspace scene baseline and sequence order assembly, scheme and paint projections;
model cells keep distinct drafts. Reusing a baseline allows material/tab changes to
retain geometry and camera while diffing removals and additions correctly. Activation
guards reject responses from a previous tab, model or workspace.

The floating editor wraps the existing assembly, scheme and paint forms. Assembly
controls render inside that inspector, with the unchanged hull-filter form above the
hull picker. Floating inspectors have no collapsible filter sidebar; that layout
is reserved for table views.
The table replaces the workspace width. Back restores table state without clearing
the editable draft. New class resets the draft only after the existing revision-bound
discard confirmation. The table renders Resume assembly's enabled state from the
assembly draft snapshot; a draft without a hull cannot be resumed. Opening another
class and duplicating use the same protection.
Opening the current class resumes its working copy. All durable class, scheme and
named-ship edits retain their existing store operations and identity contracts.

Browser coverage exercises table filters and expansion, class and named-ship opening,
keyboard access, Back restoration, assembly/scheme/paint transitions, class save and
duplication, dirty-draft confirmation, deletion, independent Part Browser state and
late-response rejection. Core navigation and forms work without the viewport bundle.

### 14.5 Workspace implementation

`shipyard.workspace.db` owns the active workspace, monotonically increasing activation
and per-workspace selection, filters, drawer disclosure and display settings. Ship Browser
owns distinct assembly and paint model cells within its editor. Only the server advances an
activation; request headers echo previously rendered context and cannot select a
workspace or mint a generation. The workspace middleware serializes admission,
transitions and mutations and rejects stale or mismatched requests before effects.

`GET /workspace/:mode` and validated Edit/Duplicate transfers use one transition
handler. It renders the destination panels, selector, mount-color control and context
in one HTMX response. HTMX disables transition controls until that response arrives;
a later click cannot abort an accepted transition and strand the old context.
Region mutations compose this same guard with their editor controls, keeping Back
to table unavailable until the response arrives instead of silently dropping its
navigation while the shared synchronization scope is busy.
Ordinary navigation never transfers models. Filters and unsaved
draft names accompany navigation using `hx-include`; Part Browser checkbox changes and drawer
disclosure use ordinary HTTP operations. Mount-color changes are server operations.
Reloading the page reconstructs the active workspace from server state. The initial
restore request uses the same navigation synchronization and disabled controls as
manual transitions, so replacing the restored controls cannot race the first click.

Assembly requests and navigation carry the current inspector scroll offset in a scalar
transport header. The workspace admission boundary retains it for Ship Browser only
after validating the owning workspace and activation. Assembly fragments restore that
offset after insertion, including preparation polls, without requiring the viewport
bundle. A successful new hull, reset, duplicate or different class clears the previous
drawers and scroll; failed operations keep their existing context.

There is no workspace JavaScript/CLJS module or browser application store. HTMX reads
request headers from the server-rendered context. A small stateless `hx-on` transport
guard compares each request's captured generation with that context before applying a
response, including responses whose originating element has been detached. It neither
changes workspace state nor renders controls. Server `shipyard:workspace` and
`shipyard:display` events tell the viewport what to display. Navigation, filters,
selection and settings remain functional with the viewport bundle unavailable.

One renderer and shared studio environment serve independently retained viewport runtimes.
Their local state is confined to cameras, render resources, interactive unsaved poses
and mesh request tokens. Pending mesh loads carry server activation and request tokens;
leaving invalidates those loads while retaining installed objects and unsaved orientation-grid
poses. Superseded geometry is disposed when that workspace replaces it. Reloading loses
unsaved viewport poses, while selections and settings remain in the running server.

## 15. Fleet schemes and named-ship paint

`:shipyard.scheme/db` projects `{:version 1 :schemes {uuid record}}` from the shared
Datalevin store. New scheme authoring changes only name and shared layer materials.
`:shipyard.ship/db` projects `{:version 1 :ships {uuid record}}`. Each named ship has a
stable `:ship/class` ref to a loadout, optional `:ship/scheme` ref and an owned
`:ship/paint` component. Source-bound detail targets and face chunks are normalized
entities; only dense face masks use data values. Custom paint contains only
`:paint/details`; fleet region-layer bindings remain owned by schemes.
All writes and graph replacements use the shared transaction lock.

Ship Browser owns one preview cell and one workspace context. `:shipyard.paint/db`
shares `:shipyard.loadout.operations/preview`'s state atom and adds face-cache and
brush-flush configuration only. Scheme-preview selection and brush history live in
the `:ships` workspace. Class table rows contain native expandable lists of
named ships. Hiccup renders Assembly, Schemes and Customize in the same floating inspector.
Tab and ship selection transitions advance the shared activation; endpoints live
under `/ships/paint/*` and `/ships/schemes/*`, with Ship Browser admission guards.
Scheme layer swatches submit the selected stable layer ID through the existing
layer endpoint. The server marks the active row and renders its shared material
controls; client input previews update the swatches alongside the viewport.
Layer and material responses replace only `.scheme-editor`, reading the shared
registry without materializing the part catalog. Material responses carry an
activation-scoped palette in the response body; both scene projections retain their
geometry and face masks. Layer selection sends no scene event. HSV gestures stay
local until release and use the existing material form, sequence guards and save
path. Successful saves retain the submitted HSV coordinates in transient Ship Browser
state scoped to the scheme and layer, provided they still produce the saved hex color.
This preserves hue for gray and hue/saturation for black through form replacement;
the durable material remains RGB. Local gestures do not round-trip through hex.
The shared Hiccup color control and delegated gesture handlers also serve the
Customize detail brush. Scheme gestures preview on input and save on release;
brush color gestures set the next stroke material without saving a stroke.
Saved-color controls read the active scheme or brush form.
Shared presets are unique normalized `:color-preset/hex` entities in Datalevin with
`:color-preset/name`. Add requires a nonblank name of at most 200 characters through
Malli transport validation; persistence normalizes the hex and trims the name.
Saving an existing hex updates its name. Legacy entities without names display their
hex until renamed. Add/remove endpoints replace only the saved-color panel.
The save controls appear immediately after the picker and use native `form` ownership
for the separate preset form, avoiding nested forms or material submission. Empty
preset names do not block palette editing or strokes; name changes do not autosave
palette material.
Material `:glow` is an optional finite scalar in `[0,1]`, stored as `:material/glow`
in Datalevin; absence means zero. The viewport uses linearized base color as
MeshStandardMaterial emission and glow as its intensity. While visible paint emits,
a half-resolution emission-only pass (including black depth occluders) feeds selective
bloom; the halo is composed over the normally lit scene. Non-emissive highlights do
not bloom. Up to eight area-weighted surface patches supply colored, unshadowed point
lights with model-scaled intensity and falloff. Emission patches are cached by material
and vertex-buffer versions; camera frames do not rescan triangles. Zero glow bypasses
postprocessing. Render targets resize with the canvas and are disposed on workspace
exit or scene reset; emission materials are disposed with their mesh.
Presets change only base color. Mount identification temporarily suppresses emission.
The Assembly tab stores reusable class configurations; scheme preview uses its current draft without changing it.

Before rendering a named ship, resolve its current class. Saving custom paint checks
that the class hull/slots still match the admitted preview. Face details
match path, part identity and source hash. Retain
incompatible data and report source mismatches rather than applying them silently.
A missing class blocks authoring. Scheme selection persists on the named vessel and
preserves custom paint. Reset replaces only the owned paint graph after confirmation.

`paint.job/editor-record` adapts a sparse ship job to shared material operations;
`:scheme/base` carries its fleet palette for resolution only. `from-profile` selects
only custom fields before persistence, never freezing inherited palette materials.
Material resolution is detail, fleet region layer, Primary, then neutral. RGB is sRGB and is converted at the
three.js boundary. Mount colors change display only. Missing schemes keep their refs.

Scheme inputs preview viewport resources locally and commit complete materials on
change. Brush inputs capture the next stroke’s finish without changing durable paint.
Monotonic brush sequences, activation guards, selected-ship/source identity and
transaction boundaries reject stale work. Scheme preview resolves only its fleet
palette. Late mesh completion reads current slot payload materials. There is no
client store for class, ship, scheme or navigation ownership.

### 15.1 Customize and named-ship tables

Customize contains named-ship creation and management, a named-ships table, and the
detail brush. Both Assembly and Schemes create a named-ship draft from the class editor's
assembly model cell and the selected scheme; the separate named-ship paint preview is
never the source of this transfer. Both entry points reject unsaved class changes.
The transfer performs no durable write; Create ship persists the named vessel. Both its table and expanded Ship Browser named-ship rows render native
Edit and Delete forms. Edit uses `/ships/open` and the shared class/draft admission
contract; Delete posts the row's ship UUID with confirmation to `/ships/paint/delete`.
Deleting another ship preserves the active vessel and its brush history. The server
renders at most 50 rows per table page and never includes face maps in table markup.
Retired material, target, default, tool and group routes are removed, together with
their schemas, storage projections and viewport override-preview code.

### 15.2 Visible detail brush

Optional `:paint/details` maps each full instance path to
`{:part-id string :mesh-key source-sha256 :faces {face-key detail}}`.
Details are `{:base [sRGB r g b] :metalness number :roughness number :glow number}`, with
finite channels in `[0,1]`; optional glow defaults to zero. The HTTP endpoint requires
color, metalness and roughness and rejects incomplete or invalid finishes.
Retry reuses the material captured at stroke start.
A face key is the concatenation of the nine lower-case, eight-digit Float32 hex
coordinates of the lexicographically smallest cyclic rotation of its three
source-space vertices, with negative zero normalized. It survives triangle/index
reordering while keeping opposite-facing coincident triangles distinct. Identical
same-winding triangles intentionally share a geometric face identity. Masks use
tier 0 only, never facet indices or decimated LOD indices. Rendering filters by both
part id and current source hash. A mismatch retains data and warns in Customize.

The browser creates one temporary depth-tested RGB triangle-ID render at CSS canvas
resolution per stroke. Immutable backend-expanded tier-zero positions also supply
picking geometry. The pinned WebGL2/GLSL3 shader computes the local triangle ordinal
as `gl_VertexID / 3`, adding an instance-specific uint uniform; no RGB ID attribute
or browser deindexing is needed. Shared-material draws explicitly refresh that uniform
for each instance. ID zero remains background and aggregate IDs must fit 24 bits.
One refcounted position-only geometry is shared by each source's live instances,
retained across strokes and camera changes and released when the last owner is
removed. Scene teardown releases those geometries even when a readback failed.
Its arrays share the bounded paint topology; preparation performs no whole-library scan. All assembly instances occlude. The ID ranges map to full
instance paths and admit every frontmost instance. The pass uses front faces, no MSAA, blending, lighting or
colour conversion. Readback is sampled at pixel centres inside the circular brush;
pointer segments are sampled at intervals of at most half the radius. Camera updates
pause during a stroke. Temporary ID materials and render targets are disposed immediately after readback;
source picking geometries persist for their live owners. A painted instance uses a nonindexed tier-0
geometry with linear vertex colours and a three-channel `shipyardFinish` attribute,
not materials/draws per face. A narrowly scoped MeshStandardMaterial `onBeforeCompile`
extension substitutes face metalness/roughness at the pinned Three.js shader's PBR
input chunks, and face color multiplied by glow at its emission chunk. An explicit program cache key and per-material enable uniform prevent
program collisions and restore base finish when all details are removed. All three
vertices of each triangle receive the same finish; unpainted faces
use inherited finish. Mount colours disable vertex colour and emission, leaving metalness/roughness intact.
Base material changes refresh inherited buffer values while explicit detail materials
stay fixed. This preserves normals, studio lighting and placement; erase restores
the complete underlying material. Tests check the pinned shader insertion points,
actual browser compilation and rendered finish buffers.
Emissive area, centroid and dominant-normal integration runs on the shared backend
preparation workers. A bounded source cache retains immutable weighted moments by
mesh hash; separate region/custom-detail summaries group those moments by stable
layer selector or complete detail material. Palette changes combine at most six
directional sums per selector in the viewport without reading triangle attributes.
Custom paint acknowledgements request a new summary; its asynchronous installation
checks both the mounted object and its current resource. Source changes invalidate
cached publication and delivery. Pending summaries temporarily disable that object's
surface lighting, while the GPU material/bloom state remains local. World transforms,
scale, final emitter selection and the eight-light limit stay in the viewport.

Source triangle keys and the face-to-triangle index are shared by repeated instances
of the same immutable mesh URL within the viewport runtime. Mutable color/finish
buffers remain instance-owned. Scene reset clears the source cache. Browser key encoding
uses one Float32 scratch buffer per triangle, preserving the existing wire identity.

`POST /ships/paint/stroke` uses workspace/activation admission, a separate monotonic brush
sequence and selected named-ship guards. It validates face keys against the
current tier-0 source geometry, caching membership sets per mesh in the paint component.
It commits through the same atomic named-ship boundary; no partial strokes. Undo/redo
history is bounded to 20 snapshots in server workspace state, with before/after guards;
only successful commits change history. Navigation restores committed masks. Stroke saves disable competing controls until acknowledgement. Success emits
material/detail commands without replacing geometry or changing mesh fetch tokens.


A drag generates a UUID and sends ordered parts containing only newly sampled face
keys per instance. `:paint/flush-interval-ms` in the `:shipyard.paint/db` system config
(default 120) sets the interval; it is rendered onto the brush form, with no UI
setting. Fetch transports intermediate parts sequentially with the captured workspace
headers; HTMX handles the final form and acknowledgement. Own brush requests do not
cancel the active drag. Competing controls are disabled from pointerdown through final
acknowledgement. Intermediate requests return 204 with `X-Shipyard-Brush: buffered`.

The workspace buffers one drag, incrementally extending validated per-instance layers.
Parts must have a matching UUID, next part number, target, named ship and captured material.
Finalization rechecks all touched source identities and the pre-stroke details before
one database transaction. Undo/redo records the complete before/after details map once;
final UUID acknowledgements are idempotent. Failure or cancellation never persists a
partial stroke. A new drag or workspace transition discards abandoned buffered parts.
No face-count limits apply to strokes, layers or schemes. Local preview updates only
new face keys; dirty-key hints avoid rescanning the accumulated layer on pointer moves.
The existing 20-entry undo bound remains in transient server workspace state.
The detail brush has no stroke-summary panel or paint/erase mode switch. Pointer
button selects paint (left) or erase to inherited material (right); status text reports
save progress. Paint eligibility comes exclusively from the depth-tested ID buffer;
no summary-only ray intersections are performed.


### 15.3 Reusable part regions and scheme palettes

Layers are shared, library-scoped entities. Detail IDs are `layer:<UUID>` strings;
the protected builtins use stable IDs `"Primary"` and `"Secondary"`. Active names
are unique within a library. Adding an unused layer persists it independently of
parts. Renaming changes one entity's name and preserves identity and preview color.

`:layer/preview-color` stores the chosen RGB triple as a small mathematical value.
Allocation maximizes the minimum OKLab distance from all assigned library colors
and both builtin colors over a bounded-brightness RGB grid. The grid grows with
the number of types. Layer creation assigns colors inside its database transaction; subsequent scans retain them. Browser
geometry and server legends use the same stored values, including on parts that
use only a subset of the types. Name hashing provides a deterministic fallback for incomplete in-memory projections;
it does not allocate registry colors.

`:part/paint-regions` is an immutable compatibility projection containing version,
source hash, revision, builtins and used layer IDs, face assignments, and shared layer
definitions. Labels are looked up from layer refs, never persisted on each part.
Palettes reference the same stable IDs. Tombstones prevent deleted layers from
reappearing during later scans.

`POST /parts/regions` accepts fill/add/rename/delete/reset. Brush assignment is
accepted only through the CBOR stroke endpoint; there is no EDN assignment fallback.
Add and rename
operate independently of selected-part usage. Confirmed deletion queries masks by
layer ref and removes those masks, advances affected part/region revisions, releases
the active name, and tombstones the layer in one transaction, including stale-source
masks. Scheme bindings retain the deleted layer ref. Assignment checks part revision
and layer existence under the same transaction lock. Source guards and workspace
admission remain in force.
Fill enumerates
all stable face keys from the validated source mesh on the server and uses the same
revision-guarded assignment and atomic persistence path; no face list travels from
the browser. The Browse display toggle uses its existing workspace-owned colors
flag: true renders mounts, false renders layer types. Entering Regions selects
layer display; users can subsequently toggle display independently. Tool activation
is derived from the visible inspector tab, including after fragment swaps and mesh
loads: Regions enables brushing, Mounts enables face picking and its crosshair,
and Part disables both. A new part opens Part; mount responses retain Mounts. Full-part assignment is available in either display mode; a
successful fill switches Browse to layer display using the same workspace context
and display event as the toggle. Failed fills preserve the display setting.
Part Browser owns the selection. Small region metadata and a source/revision-addressed
preparation URL travel in the server-rendered panel body, never in HTTP headers. Full
masks load asynchronously as binary ordinal projections, shared by repeated mounted
instances. The mesh-load event fires after the swap and starts the matching panel
projection; geometry installation rechecks the latest resolved panel. Successful region mutations carry face-map deltas with
the prior revision and source mesh key. A preserved DOM snapshot holds the authoritative
baseline separately from optimistic brush state. Later panel swaps apply a delta only
when that baseline matches; otherwise `/parts/regions/snapshot` restores the selected
part's full saved mask. Errors and source changes retain full snapshot behavior.
Workspace admission still rejects stale responses before either events or swaps.
Large deltas (more than 256 changed/removed keys) use a full binary resource instead.
Small deltas update a sparse overlay over the immutable numeric baseline. Region
removals explicitly restore Primary; detail removals shadow the custom baseline and
restore the region underneath. An authoritative small replacement disables the prior
numeric baseline. A missing revision baseline requests the full saved snapshot again.
Its Regions tab is server-rendered. Selectable layer rows combine preview swatches,
selection, inline rename forms and confirmed delete actions. A hidden stroke-form
layer value drives brushing and full-part assignment; selection and its visible
pressed state are restored together after temporary right-button erasing.
Transient stroke state submits the union of touched faces on release through
the existing body transport. Optional Regions symmetry samples a second ID/depth
buffer with the same screen-space brush disk and interpolated path. That pass
premultiplies each part's world matrix by reflection in the canonical plane,
mathematically equivalent to reflecting the camera's picking rays. Three.js adjusts
front-face winding for the negative determinant. Depth testing selects the first
surface from the reflected viewpoint, without coplanarity or triangle correspondence
requirements. Union both sets of brush hits before connected-surface expansion,
preview and submission, so Faces mode expands independently on each side.
CPU picking buffers are cached by viewport size, camera/projection, source mesh,
world transforms and reflection matrix. Temporary GPU resources are disposed after
readback. Mirror controls are transient client brush settings scoped to the current
part/source/orientation; server-rendered controls are restored after panel swaps. A translucent, double-sided
plane with an axis-colored outline is kept in the Browse scene, outside the part
map used for picking. GET `/parts/regions/mirror` prepares precise oriented mesh
bounds and automatic offsets on the bounded shared workers. Its small EDN resource
contains only `:bounds` and `:offset`, cached by immutable tier-0 source, normalized
orientation, axis and estimator version. Source stamps are checked both when publishing
and delivering; the browser checks part, source, orientation, axis and workspace
activation before installation. Enabling mirror or changing axis eagerly requests
preparation. Pending automatic planes keep brushing available for retry after
readiness. Explicit offsets apply immediately and remain authoritative, with a cheap
oriented source box for guide extent until precise bounds arrive. No browser vertex
scan or projected-grid estimate occurs. Precise oriented mesh bounds are cached. A blank offset uses the median
midpoint of outer intersections on a uniform 64×64 ray grid along the chosen axis.
This resists small asymmetric details and avoids triangle-density bias; missing
opposing intersections fall back to the bounding midpoint. The estimate is cached
per object/source/orientation/axis and shared by guide and picking; explicit offsets
take precedence. The guide updates
its transform for live offset/axis changes without preparing a picking buffer.
It uses the orientation gizmo palette, does not write depth, and disposes its GPU
resources when disabled or outside the Regions tab. No new persistence fields
or wire fallback are needed: original and mirrored ordinals commit together through
`POST /parts/regions/stroke`, with an `application/cbor` body. The version-1 wire
envelope is `[1, metadata, triangle-count, encoding, selection]`. Metadata contains
string-valued `part-id`, `mesh-key`, `revision`, `layer-revision`, `action` (assign),
`layer`, `mode` and `angle`; revisions stay decimal strings to avoid JavaScript
integer precision loss. Encoding `indices` carries an RFC 8746 tag-70 little-endian
uint32 array of tier-0 triangle ordinals. Encoding `bitset` carries an untagged byte
string, least-significant bit first, with zero padding after the final triangle.
The browser chooses a bitset only when `ceil(triangle-count / 8)` is smaller than
four times the selected triangle count. No face list or command metadata is placed
in the URL. HTMX's encoding extension sends the binary body through the existing
background POST, workspace headers, swap admission and completion/error lifecycle.

The Ring boundary caps stroke bodies at 16 MiB and rejects malformed/trailing CBOR,
unknown versions, invalid fields, wrong typed-array tags, out-of-range indices and
incorrect mask length/padding. The handler checks the selected part and fresh source
before resolving indices against the exact decoded tier-0 `.symesh` order (§12).
Its claimed triangle count must match that mesh. The ordered stable face keys are
cached alongside the existing known-face set; duplicate geometric faces retain their
shared durable identity. Persistence still receives stable face keys and uses the
existing atomic revision/layer guards. Failed saves restore the prior preview.
Responses remain server-rendered HTML panels, with body-carried region masks;
layer management and whole-part fill/reset continue to use ordinary form POSTs.

Regions and Customize each reuse one CPU visible-ID buffer until the source objects, their transforms, the camera
or viewport size changes; radius, layer and mask changes do not affect visibility.
Stable face keys are cached by source triangle and survive render-only deindexing.
Each replacement panel carries small EDN metadata plus a binary resource reference.
The version-1 appearance format is little-endian: uint32 magic `0x53595250`, version,
triangle count and UTF-8 metadata byte length occupy the 16-byte header; padded
metadata follows, then two uint32 arrays in exact tier-0 triangle order, for layer
and custom-material indices. Layer table index 0 is Primary; custom table index 0
is absent. The metadata contains mesh identity, a decimal region revision and
deduplicated stable-layer/material tables. Decoder checks magic, version, exact
length, table shape and every index before installation. Browser arrays are views
over the downloaded buffer, with no dense coordinate-key persistent map construction.
Assembly/resource installation additionally checks current slot/resource identity,
source mesh, triangle count and region revision. Failed snapshots remain recoverable
by reopening; failed region decoding automatically restores the authoritative panel.
The shared backend pool and cache own preparation, source validation, deduplication,
format identity and captured-mask memory accounting. Browser assembly deduplication
retains at most 32 recent resources and 64 MiB of binary buffers and clears on scene reset; installed objects own
their immutable views. Unchanged mount-interface highlights survive region panel swaps.
Region brushing reuses the Paint brush's depth-tested picker and stable face keys. Facets mode retains sampled
triangles. Faces mode uses a cached partition by the angle between adjacent triangle
normals, in degrees (0–90, default 1). There is no distance-to-seed-plane constraint:
small neighboring bends can join a curved surface. Coordinate-shared edges connect
triangles despite hard-normal seams; non-manifold seams and degenerate triangles
stop growth. Groups retain tier-0 order across indexed/nonindexed rendering. The
application preparation service retains bounded source/angle partitions. Normals and
coordinate-shared edge adjacency are prepared once per immutable tier-0 source on
shared workers; each angle builds a compact component projection. GET
`/parts/regions/surfaces` admits only the selected part and a valid angle, reusing source topology while the partition resource prepares. Its binary data is little-endian
uint32 triangle count, component count, triangle component IDs, component offsets
(including the final sentinel), and triangle members. Browser typed-array views
perform only seed component lookup; no mesh graph or normal analysis runs there.
Part/mode/tolerance changes eagerly prepare the resource. Faces strokes wait for
readiness while camera controls and Facets remain available. Late results check
part, source hash, tolerance and workspace activation before installation. Mode and angle are captured per stroke,
apply equally to assignment and erasing, and survive region saves and layer operations.
Only valid stable face keys cross the persistence boundary; expanded surfaces may
include occluded triangles. Navigation/cancellation drops
uncommitted preview. A failed save restores the prior preview and exposes retry by
repeating the stroke. Part and scheme selection remain server-owned. Both brushes
capture right-button strokes as erase, suppress the canvas context menu while
painting, and preserve the selected mode/material/layer for the next left stroke.
Region erasing submits Primary; freehand erasing uses the existing atomic erase
operation and undo history. Alt-modified gestures retain camera control.

Preview materials use each shared layer’s persisted preview color on the JVM and
in the browser. Rename, ordering and membership do not change existing colors.
Region colors expand the displayed mesh into nonindexed triangle vertices without
changing triangle order. Mount highlights, frame-based facet recovery and authoring
previews accept both indexed and nonindexed geometry, retaining saved facet IDs.

Optional `:scheme/layers` maps stable shared IDs to validated full materials.
Assembly payloads carry source-bound regions and layer materials unless an instance
or group overrides them. These fields are material updates, excluded from mesh-fetch
identity. The renderer projects regions underneath freehand details into the existing
vertex color/finish buffers, reusing the shader and draw calls. Source mismatch skips
the mask. Primary supplies the unassigned-face material; absent layer materials fall
back through Primary, role and neutral. Live layer edits update matching payloads and
installed objects so asynchronous geometry completion uses the latest palette.

Scheme deletion uses the same serialized database transaction boundary as scheme updates.
The UI confirms deletion and lists referencing saved ships. Their UUID references
remain untouched; consumers resume with the existing missing-scheme warning. Only a
successful deletion clears the Schemes inspector's palette selection.


Individual Part Browser navigation snapshots the full `bulk-orientation.handlers/filtered-parts!`
result order in the browse workspace's `:part-order`, using the same query as the table.
Table refreshes discard the cohort so the next opened part uses the latest filters;
individual saves retain order. Missing rows are pruned. A pure neighbor function handles
boundaries. Previous/Next use the existing `/workspace/browse?part-id=…` transition and
its generation guard, so stale saves, polls and mesh responses cannot cross activations.
A DOM-local WeakMap records initial values of metadata, orientation and mount forms.
New/re-picked mount drafts are explicitly marked by the server. HTMX confirmation runs
before request configuration, sending no request on Cancel. Successful form replacement
captures a fresh baseline. Individual save forms share the navigation request mutex and
disable transition controls until completion. This introduces no browser workspace store.
