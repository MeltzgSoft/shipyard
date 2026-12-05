# Shipyard

A desktop application for previewing Battlefleet Gothic miniatures assembled from
existing STL part libraries - choose a hull, prow, bridge and weapon loadout, see the
result rendered as a complete ship, orbit and zoom it, design a paint scheme for it,
and export selected saved ship classes as printable part bundles.

This document defines the intended product behavior and design.

---

## 1. Problem

The BFG model collection is a kitbash system. A Human Navy Cruiser is not one file - it
is a hull, one of twelve interchangeable prows, a bridge, two antennae, and a set of
weapon modules that repeat across several mount points. The combinatorics are large and
there is no way to see a combination before committing to it.

Today the only way to evaluate a loadout is to print it. A cruiser is hours of resin and
a one-way decision. Worse, the parts are not visually comparable in isolation: prows are
distinguished by silhouette details that only read once mounted on the hull.

Shipyard closes that loop. Pick parts, see the assembled ship, decide before printing.

## 2. Goals

- Browse the STL library by bundle, hull class, and part role.
- Assemble a ship from compatible parts and render it as one model.
- Orbit, pan and zoom with detail preserved on high-density meshes.
- Design a paint scheme against the assembled model.
- Save reusable ship classes and export selected classes as a print bundle, including
  inventory-only parts and adjustable stand sockets.
- Define how parts mate by picking faces in the viewport, and persist those mounts as
  durable data that accumulates across sessions.
- Ship a user manual that describes what Shipyard can actually do today, kept current
  with the software rather than written once at the end (§12).

## 3. Non-goals

Explicitly out of scope. These are deliberate exclusions, not deferred work.

- **No merged STL / 3MF export.** Parts are printed separately and magnet-assembled
  physically; there is no digital kitbash output. Per-part pitted variants are supported (§5.2).
- **No print plate layout, support generation, or slicer integration.**
- **No game rules.** No points values, weapon stats, fleet legality, or army lists.
- **No mesh repair as a feature.** Meshes are read as they are. Repair only happens
  incidentally where a boolean operation demands it.

## 4. Source material

Measured against one real collection: ~15 bundles, 19 GB, 3,160 STLs. Every figure in this
document and in TECHNICAL.md comes from it. Shipyard itself has no default library - the
user says where theirs is (TECHNICAL.md §7.3).

**One folder per part, holding all of that part's variants:**

```
<Bundle>/[<Class>/][weapons/]<Part Name>/
    unsupported.stl              the geometry Shipyard reads
    unsupported-pitted.stl       where magnet pits have been cut (4 across the library)
    supported.stl                print-prepared, with support scaffolding - ignored
```

- **The folder name is the part identity.** No parsing a part name out of a filename.
- **Variant selection is a filename lookup**, not path archaeology: read
  `unsupported.stl` only for editing and assembly. Record the other variants;
  import-review thumbnails may display `supported.stl` with its print scaffolding.
  Supported-only parts do not appear in the regular Part Browser.
- `<Class>` is absent in the four single-ship bundles, which are one ship each.
- `weapons/` is a role hint the scanner can trust.
- 1,661 part folders. 173 of them hold a single file, because those parts ship in only
  one form upstream - expected, not an error.

`other/` directories sit alongside and are not part folders: Lychee `.lys` project files
(1,489 across the collection, self-contained binaries embedding their own geometry) plus
occasional `README.txt` files carrying assembly notes in prose. Neither is consumed by
Shipyard v1, but the `.lys` names enumerate combinations the designers intended and may
be useful later for seeding the catalog.

Measured, `unsupported*.stl` only: 1,592 files, ~118M triangles, mean 74k per part.

| Subject | Triangles |
|---|---|
| Human Navy Cruiser, assembled | ~270k |
| Human Navy Battleship, assembled | ~600k |
| Heaviest single ship (Unbreakable Speculation, 3 hull sections) | ~2.7M |
| Ork Battle Krooza hull, one part | 679k |

Two structurally different kinds of model live in the same collection:

- **Kitbash classes** - Cruiser, Grand Cruiser, Battleship. Separate hull, prow, bridge,
  antenna and weapon files. These are what Shipyard is for.
- **Escorts are mixed.** Some bundles contain pre-combined whole ships, others contain
  genuine kitbash parts, and some contain both. Names do not distinguish them reliably;
  classification requires geometry and sibling-relative evidence.

`other/` directories contain Lychee `.lys` project files (1,489 across the collection),
named per configuration, plus occasional `README.txt` files carrying assembly notes in
prose. Shipyard does not consume either format.

### 4.1 Parts are not in a shared coordinate frame

The critical constraint. Parts are laid out for printing, not assembly. Human Navy
Cruiser bounding box minima:

```
Hull/                   (-19.06, -18.87,  5.00)   centred, Z is the long axis
Bridge/                 ( -7.58,  -9.63,  5.00)   shares the hull's frame
Classic Ram Prow/       (400.00,   0.00,  0.00)   parked at X=400 on the plate
Cyanide Nova Prow/      ( 90.00,   0.00,  0.00)   X=90
weapons/Weapon Battery/ (230.00,  25.00,  0.00)   X=230, Y=25
```

Every part except the hull and bridge sits at its own plate slot, rotated flat for
printing. Loading parts and rendering them as-is produces a scattered plate, not a ship.
Placement metadata is therefore unavoidable, and pre-aligning 1,661 parts by hand is not
a real option.

---

## 5. The mount model

The heart of the design. A mount is defined by **picking a face** - the flat surface where
two parts meet. On a weapon module you pick its backside; on a hull you pick each seat
where a weapon goes. That single interaction supplies all six degrees of freedom.

### 5.1 A picked face is a complete frame

| Derived from | Supplies |
|---|---|
| Facet bounding-box midpoint | **Position** |
| Facet normal | **Axis** (the frame's +Z) |
| Canonical part up projected onto the face | **Twist reference** (the frame's +X) |

A **socket** is such a frame on a hull; a **plug** is the corresponding frame on a module.

Two details matter, both learned the hard way in the existing `/stl-modify` workflow and
worth carrying over rather than rediscovering:

- **Use the bounding-box midpoint, not the vertex average.** On facets with four or more
  triangles the vertex average is skewed, because interior vertices get counted multiple
  times and pull the centre off.
- **Use the longest hull *edge*, not the longest diagonal.** The diagonal connects
  non-adjacent corners and sits at a steeper angle than the true long axis, which
  produces a visibly wrong roll.

### 5.2 Pitting is decoupled from alignment

This is the significant consequence: **magnet pits are no longer needed for alignment.**
An unpitted part can be mounted the moment its face is picked. Pitting reduces to a
purely physical concern - where to drill for magnets - and its location is *derived from*
the retained face outline rather than the other way round. Its centre is the
retained facets' bounding-box midpoint in the mount plane; trimming may move the
pit without moving the assembly alignment frame.

That removes the dependency on the 4 currently-pitted files, unblocks the other ~1,588
parts immediately, and means alignment work no longer has to wait on boolean geometry.
Mount authoring optionally generates physical cuts independently of assembly alignment.
Plugs default to recesses; sockets default to pits. A pit is a cylinder defined by
depth and diameter, centered in the retained face bounds or in each equal capacity
section of those bounds. Legacy cuts without an outline use the mount frame and
saved section bounds. A recess
follows the selected face's actual edge, inset by its border, and extends inward
by its depth. All dimensions are millimetres. Mirrored mounts mirror the complete
cut definition and face outline. Wireframes remain visible through the source
model whenever mount-color display is enabled, across Part Browser inspector tabs.
Disabling mount colors hides saved cut wireframes. Cut controls appear last before
the mount save actions; pits show diameter and recesses show border. Dimension edits update the
preview; saving cut or mount changes regenerates a sibling `-pitted.stl` variant
from the original source and all enabled cuts. Original sources stay intact.
Cut generation accepts closed joined solids with exact opposing internal face pairs,
cancelling those pairs only for subtraction. It preserves source bytes and authored
face identity, and rejects open or otherwise invalid surfaces.

Where both pitted and unpitted variants of a hull exist, the boolean difference between
them still isolates the cut volumes and can *seed* socket positions automatically. That
remains a useful accelerator for those four models, but it is now an optimisation rather
than the mechanism.

### 5.3 Assembly transform

Given parent and child mount frames, both with +Z pointing outward from their mating
surfaces, assembly keeps the child's saved source-to-canonical pose `Qc`. It adds only
the global-Y turn `Ry(θ)` needed to oppose the two mount normals, then translates the
child mount onto the parent mount:

```
M = T(parent-pos + g · parent-axis - Ry(θ) · Qc · child-pos) · Ry(θ) · Qc
```

`θ` is chosen in world space, so the configured top remains up on either side of a hull.
For vertical mount faces, yaw is unconstrained by the normals; the child instead inherits
the assembled parent's canonical forward heading. A pair whose normals cannot oppose
under a global-Y turn is rejected rather than intersected. `g` is an optional gap along
the parent outward axis, default 0 - the virtual model mates flush, but a small positive
value can represent the physical standoff introduced by magnets if that turns out to
matter visually.

Mounts may additionally set an optional directed **Alignment axis**: **Horizontal (+X)**
is the mount's `roll` direction, **Horizontal (−X)** its opposite, **Vertical (+Y)**
is `axis × roll`, and **Vertical (−Y)** its opposite. If both mating mounts set a
direction, assembly turns the child about the parent outward normal until the arrows
point the same way. Opposite arrows require a 180° turn; parallel but reversed axes
do not satisfy the constraint. The signed turn lies in [-π, π]. Mirroring reflects
the arrow itself; the mirrored vertical axis uses the opposite local sign to retain
that reflected direction. This explicit
constraint may override the child's configured top; face mating, the gap and mount
positions remain unchanged. Twist adjusts the authored arrow. If either axis is unset,
that join uses the existing normal/forward rule. An ancestor's alignment correction
is inherited by its descendants, including joins without their own constraint.
Incompatible face normals still require correcting the part orientation; alignment
does not bypass that validation.

Frames are persisted in source mesh coordinates. The root matrix is its
source-to-canonical orientation; every child matrix already includes its saved pose and
the alignment turn, so the viewport must not apply another part-orientation transform.
Matrix payloads use 16 column-major numbers (TECHNICAL.md §13).

Socket capacity divides the selected face into equal-width **vertical** sections or
equal-height **horizontal** sections in its authored frame. The user chooses the
direction and sees boundaries and section centers on the model. For new faces, the
initial horizontal alignment direction and capacity divider lines are perpendicular
to the longest face boundary edge, independent of global axes or the part pose.
Tied edges use a deterministic boundary choice; Twist and the two direction choices
remain adjustable. Reopening preserves the saved frame and split direction. Each section supplies
one independently assignable socket; capacity alone cannot supply their positions.

### 5.4 The face-picking wizard

The primary authoring interaction. Two flows, differing only in how many faces are picked.

**For a module** (weapon, prow, bridge, antenna) - pick **one** face, its mating back
surface. Shipyard shows the complete frame as arrows: outward normal `+Z`, roll reference
`+X`, and derived up `+Y`; the user confirms or adjusts, names it, saves. One plug per
module.

**For a hull** - pick **N** faces, one per seat: each weapon shelf, the prow cap, the
bridge deck. Each gets an id and an acceptance profile. Most profiles contain exactly
one role and are presented as radios. Hulls additionally offer one named shared profile,
`#{:turret :antenna}`; weapon sockets offer only `#{:turret}`. Multiple sockets per hull
remain available.

**Turret pits are a socket like any other**, and the wizard must let a picked face be
classified as one - `:mount/accepts #{:turret}`. They are worth calling out for two
reasons. First, a turret does not mount on the hull at all in the usual sense: it drops
into a pit, and those pits appear both on weapon batteries and on hulls of cruiser class
and larger, so **a socket can live on a part that is itself a component**. That is the
first case of part-on-part mounting, and the wizard cannot assume a socket implies a
hull. Second, **no name tells you which parts have them** - it is geometry, and the
catalog's `:part/accepts-turrets?` is a coarse hint (180 parts, 10.8%) meant only to give
this step a shortlist to work through.

Turret pits are also the case where picking many similar faces in a row is normal: a
cruiser dorsal spine can carry several. Saving keeps face picking active while the
Mounts tab is selected. Each newly picked face starts with its geometry hint and
default acceptance profile, gets an available id, and requires explicit confirmation
before persistence.

**Symmetry mirroring halves the work.** These ships are bilaterally symmetric - the Human
Navy Cruiser hull spans X ∈ [-19.06, 19.06] about a centreline at zero. Picking `port-1`
offers to generate `starboard-1` by mirroring the frame across the hull's symmetry plane.
New mount forms default the offset to the dense mesh bounds midpoint on the selected
canonical axis after applying the saved part orientation; source translations are
retained. Changing the plane selects its midpoint. Explicit and saved offsets remain
editable and are preserved when reopening a pair.
Since mount authoring is the project's main cost centre (§11), this is one of the
highest-leverage features in the application.

**Vocabulary.** Weapon mounts are often protrusions with two candidate faces, and the
existing workflow already names them: the **seat** is the outward-facing end cap at the
tip, the **back** is the broad face flush with the hull. The wizard uses the same terms.

#### Interaction mechanics

Face picking fits the server-rendered model unusually well, because the geometry
reasoning stays on the JVM:

1. The client raycasts the click against the mesh and gets a **triangle index**.
2. It POSTs that index. The server groups coplanar adjacent triangles into a **facet**,
   computes the frame, and returns the facet's triangle list plus the derived frame in an
   `HX-Trigger` event.
3. The viewport draws the highlight overlay and all three orientation-frame indicators.

One round trip per click, which is entirely acceptable for a deliberate authoring action,
and it means no facet-grouping or convex-hull code has to exist in JavaScript.

Trimming retains immediate local visible-face highlighting. Selected-face boundary
reconstruction and cut preview offsets run on backend workers, using the same
pit/recess profiles as generated physical cuts. A brief coalescing interval combines
rapid edits; pending or failed preparation never saves a draft, blocks navigation,
or replaces a later selection. Cancel discards pending previews. The browser receives
compact line buffers and applies only rendering and guide transforms.

#### Facet indices are never persisted

Coplanar-facet grouping is order-dependent and not stable between runs - the existing
Python tooling documents this explicitly and warns against hardcoding a facet index from
one script into another. Shipyard therefore stores only the **derived frame**, which is
stable geometry independent of traversal order. A facet index is a transient handle valid
within a single request, never a stored reference.

Mount-face authoring offers **Face angle tolerance (°)** from 0–90° after the first
pick. An explicit angular selection grows by geometric edge connectivity, comparing
the angle between neighboring triangle normals, using the region painter Faces
rule. It does not require a shared seed plane. Gradual bends can carry selection
around a curved surface; a neighboring bend above the tolerance stops growth.
Connectivity includes overlapping collinear edge segments, so a triangulation
T-junction does not split an otherwise connected face. A global seam-distance
tolerance in Settings defaults to 0.005 mm and can be set from 0 to 0.1 mm
(0 requires touching edges). It bridges tiny source gaps in derived topology
without changing source STLs. Picks retain their seam tolerance for preview,
trimming, saving and later editing; changing Settings affects new picks and
angle re-selections. There is no per-mount seam control. Point contacts alone do
not connect faces. This supports curved ball-joint patches. The initial form value is 1°; requests with
no angular override retain the legacy planar API. The mount-authoring first pick
uses the displayed 1° neighboring-angle rule. Changing tolerance reselects the
full patch and recomputes its frame while preserving other draft fields and resetting
trim history. Saving retains the mesh-scoped clicked seed, angle and selected indices;
editing restores them, including when trimming removed the seed triangle itself.
Older saved seed-bound selections retain their membership and rule until a new
pick or angle change reselects them with neighboring-angle growth.
Selection and save/preview validation use the same backend rules. A valid face
selection can be saved as a mount without a generated cut even if no usable closed
outline can be reconstructed; retain its frame and selected triangles. Physical
cut generation requires a supported closed boundary. The feature changes
surface selection, not assembly joint movement or physical cut primitives.

### 5.5 Mount records are the durable artefact

The existing `/stl-modify` workflow discards its working data - its instructions delete
the scripts after each run, so the only record of a mount is baked into an output STL.
Recording mounts as first-class data makes them serve three purposes at once: alignment
frames for the virtual preview, magnet drill locations for the physical build, and a
reproducible recipe that can be re-applied when a designer ships an updated STL.

Mount authoring includes draft face trimming: show triangle borders and erase visible
triangles with an adjustable screen-space brush. Provide Undo/Reset and orbit access.
Save commits exact nonempty source-bound membership and updates pit centers and recess boundaries;
trimming preserves the mount frame, optional alignment axis and assembly capacity placements,
and never modifies the
source STL. Cancel discards trimming. Reject stale, invalid or unsupported selections
without committing partial authoring changes.

---

## 6. Architecture

Single Clojure JVM process, server-rendered UI, with the 3D viewport as the one
client-side island.

```
Clojure JVM (single process)
├─ Ring / Jetty + reitit
├─ hiccup → catalog, loadouts, export, paint UI
├─ catalog store: parts, mounts, loadouts, schemes
├─ mesh pipeline: STL parse → weld/index → meshopt simplify → glTF cache
├─ facet grouping + frame derivation for the mount wizard
└─ /mesh/{key}.glb  binary, cached on disk, generated lazily

browser
├─ htmx - all UI
└─ viewport.js - three.js island, driven by HX-Trigger events
```

The desktop release is a thin Electron window over the same local web UI, with a
ClojureScript main process and bundled Java 25 backend runtime. Native release
packages target Linux x64, Windows x64 and Apple Silicon macOS. The backend binds
the first available loopback port at or above 8080 and reports its actual bound
port to its owning shell before a window opens; the shell never assumes a fixed
port. Closing the app gracefully stops that backend. A second desktop launch
focuses the existing instance. The renderer has no Node access and stays on the
owned backend's origin. Ordinary jar/browser execution remains a supported
development workflow.

### 6.1 Why the viewport is an island

A three.js canvas is a long-lived stateful object holding GPU buffers. If htmx swaps it,
the WebGL context is destroyed and hundreds of megabytes of geometry must be re-uploaded.
The canvas is therefore marked `hx-preserve` and never targeted by a swap.

Pending viewport work shows an accessible spinner until the current preview is ready,
including scheme and model loading while a brush tool is open. Only brush strokes
and their resulting appearance updates use brush save feedback instead. Other work
remains visible when it overlaps a stroke; failed or obsolete work clears its feedback.
The spinner preserves canvas interaction and respects reduced motion.

The server communicates with it through `HX-Trigger` response headers: a request updates
server-side state, returns the normal hiccup fragment for the UI panel, and carries a
JSON event that the viewport listens for.

```clojure
(defn select-part [req]
  (let [loadout (update-loadout! req)]
    {:status  200
     :headers {"HX-Trigger"
               (json/write-str
                 {"shipyard:set-part"
                  (pr-str {:slot      "prow"
                           :mesh      (str "/mesh/" (mesh-key loadout :prow) ".0.symesh")
                           :transform (mount-transform loadout :prow)})})}
     :body    (h/html (picker-panel loadout))}))
```

The outer object is JSON because htmx parses this header itself and dispatches one event
per key; the payload inside is EDN. TECHNICAL.md §7.1 has the details and the client
side.

The server stays authoritative over loadouts, export inventory and schemes - which is what we want,
since all three are persisted anyway.

### 6.2 What stays in JavaScript

Accepted, and inherent to the problem rather than a limitation of the approach:

- Camera orbit, pan and zoom. Cannot round-trip per mouse-move.
- Any manual part-nudging gizmo used during mount authoring.
- **Paint scheme scrubbing.** Dragging a colour slider at 60fps cannot be htmx requests.
  The material updates locally on `input`; `hx-trigger="change"` persists on release.
  This is the feature in most tension with the server-rendered model and carries more
  client-side logic than the rest of the UI.

### 6.3 Frontend dependencies

three.js (~600KB) and htmx are fetched at **build time** at pinned versions and packaged
into the jar's resources. **No vendored copies in the repo** - the vendor directory is
gitignored. `package.json` + `npm ci` gives version pinning and integrity checking for
free; a `tools.build` step copies the dist files into `resources/public/vendor/` before
the uberjar is assembled. three.js ships as an ES module, so an import map and
`<script type="module">` covers loading it. No bundler.

---

## 7. Mesh pipeline

Performance is determined here, not by the renderer.

STL is the worst possible GPU format: no vertex sharing, so every triangle carries three
independent vertices. Pushing raw STL for a heavy scene costs several hundred megabytes
of VRAM and will stutter on integrated graphics. Welding vertices - a closed mesh has
roughly V ≈ T/2 - and using an index buffer cuts that by about two thirds, and quantized
normals reduce it further.

Stages, all server-side:

1. **Scan.** Walk the library root for part folders. Bundle, class and `weapons/` come
   straight from the path; the folder name is the part name. Within a folder, read only
   `unsupported.stl`; record other variants. Supported geometry is previewed only in
   import-review thumbnails, never in editing or assembly.
   Skip `other/`. Produce part records. Cheap; no mesh parsing.
2. **Preprocess**, lazily on first view of a part:
   - Parse binary STL via `ByteBuffer` - an 84-byte header plus 50 bytes per triangle.
   - Weld and index by quantized position.
   - Recompute smooth normals with a hard-edge angle threshold.
   - Generate LOD tiers with meshoptimizer `simplify` (100% / 25% / 5%).
   - Encode to `.glb` with meshopt compression.
3. **Cache**, content-addressed by SHA of the source file. Re-pitting a hull changes the
   hash, which invalidates the cache automatically - no manual cache management.
4. **Serve** `/mesh/{key}.glb` as static binary.

Preprocessing the whole 118M-triangle library up front is an hours-long job with no
payoff. Lazy generation means the cache only ever holds what has actually been looked at.

**LOD tiers are not needed on day one.** The Ship Browser is a list rendering one ship at
a time (§8.4), so the working budget is a single ship - 270k to 600k triangles, which any
GPU handles without help. The pipeline generates the tiers regardless, because doing so
costs almost nothing once meshoptimizer is already in the path, and it means thumbnails
and any future simultaneous-fleet view are cheap to add.

JVM notes: STL parsing, welding and batch preprocessing are CPU grunt work where real
parallelism across cores is a substantial advantage. LWJGL 3 ships meshoptimizer bindings
with prebuilt natives for all three platforms, covering simplification, vertex-cache
optimization and the meshopt encoder - no FFI work required. JOML covers transform math.

Face picking and assembly do not require CSG. Optional physical cut generation
uses JVM solid subtraction scoped to polygons whose bounds overlap each cutter,
retaining the rest of the source directly. It remains independent of display
preprocessing and assembly transforms. Generation failures retain saved cut
definitions and the previous output. Automatic mount seeding from existing pitted
models remains a separate optional path (§5.2).

What the wizard needs instead is **coplanar facet grouping** - a flood fill over adjacent
triangles with a normal-dot threshold - plus a 2D convex hull for the roll axis. Both are
modest, self-contained JVM code with no native dependency.

---

## 8. Domain model

Authored metadata, application-managed settings and the derived scan index are stored
in a shared Datalevin database. System/bootstrap configuration remains in `config.edn`;
Shipyard never rewrites it. The selected library root is restored before scanning, and
scan entries remain isolated by library. Shared concepts such as
layers are entities referenced by parts and schemes. Owned children and shared refs
have distinct lifecycles; related changes commit atomically. The maps below are domain
projections, not serialized storage documents. Source STLs and derived mesh files stay
outside the database, as do explicit report exports. Authored metadata is created and
edited in Datalevin.

### 8.1 Part

```clojure
{:part/id       "human-navy/cruiser/hull"
 :part/source   "Human Navy Fleet Bundle/Cruiser/Hull/unsupported.stl"
 :part/sha      "3f9a…"
 :part/bundle   "Human Navy Fleet Bundle"
 :part/class    :cruiser
 :part/role     :hull                    ; :hull :prow :bridge :antenna :weapon
 :part/name     "Hull"
 :part/tris     133922
 :part/orientation [0.0 0.0 0.0 1.0]     ; source mesh -> canonical pose
 :part/mounts   [ … ]}                   ; sockets if a hull, plug if a module
```

The canonical part pose is `+Y` up, `+Z` forward and `+X` starboard/right. The editor
uses fixed canonical axes: yaw around Y, pitch around X and roll around Z, composing
them in ZXY order. A yaw therefore does not move the axis controlled by a later roll or
pitch input. It persists a normalized quaternion so repeated edits do not accumulate
Euler conversion error. Missing orientation metadata means identity for backward
compatibility.

### 8.2 Mount

```clojure
{:mount/id      :port-1
 :mount/kind    :socket                  ; :socket, :plug, or :stand for socket cuts
 :mount/accepts #{:weapon}               ; sockets only
 :mount/pos     [-19.06 4.2 52.0]
 :mount/axis    [-1.0 0.0 0.0]           ; frame +Z, outward from the seat
 :mount/roll    [0.0 0.0 1.0]            ; frame +X
 :mount/magnet  {:r 1.5 :depth 1.0}      ; optional; physical drilling only
 :mount/origin  :picked                  ; :picked :mirrored :seeded - provenance
 :mount/mirror-id :starboard-weapon-1}   ; reciprocal id when symmetry-linked
```

Position and axis come from one picked face (§5.1). Roll is the canonical in-plane twist
reference, with an optional per-mount Twist adjustment. `:mount/magnet` is optional and
carries no weight in assembly - it records where to drill, nothing more.

`:mount/origin` records provenance so lower-confidence entries can be surfaced for
review: `:picked` was chosen directly by the user, `:mirrored` was generated by symmetry
from another mount, `:seeded` was proposed automatically from a pitted/unpitted diff.
A mirrored pair carries reciprocal `:mount/mirror-id` values so either side always edits
or deletes the same pair.

No facet index appears in this record, deliberately - see §5.4.

### 8.3 Assembly draft and loadout

M3 edits one ephemeral draft: a hull and assignments keyed by paths of socket ids and
zero-based section ordinals. Repeating a printable part in different paths is allowed;
repeating a part on its own ancestor chain is a cycle and is rejected. Replacing or
clearing a component removes its descendants. Sockets on components expose further
slots, including turrets on weapons.

Candidates need a role accepted by the socket, exactly one valid plug, and an
available unsupported mesh source. Roles may come from a manual override, a folder,
or filename inference; manual overrides take precedence. Save, preview, edit and
duplicate use the same role and compatibility rules as Assemble. Candidates must
share the root's bundle unless the assembly enables **Allow parts from other factions**.
Candidates must match the root's class, except parts classified as **Universal** can
be used with any hull class. Universal does not bypass the faction setting. An absent
class matches another absent class; it is not a wildcard. The faction setting defaults
off, is saved with the reusable class, and applies to nested parts and all saved-class
operations. Disabling it while foreign-faction parts are assigned is rejected without
changing the draft or removing parts. Multi-section ships use one manually selected root hull and authored
plugs/sockets joining its sections; filenames never imply those attachments.

The draft retains its working name and optional saved-class identity in memory.
Only Save writes the reusable class below, using the same path identity rather than
a flat mount-id map that loses repeated/nested slots.

A reusable ship class: a named hull and slot configuration. Named painted ships reference this class rather than copying its assembly.

```clojure
{:loadout/id      #uuid "…"
 :loadout/name    "Dominator-pattern, Voss ram"
 :loadout/hull    "human-navy/cruiser/hull"
 :loadout/allow-other-factions? true ; optional, absent means false
 :loadout/slots   {[[:prow 0]]   "human-navy/cruiser/voss-ram-prow"
                   [[:bridge 0]] "human-navy/cruiser/bridge"
                   [[:port-1 0]] "human-navy/cruiser/lance-battery"
                   [[:port-1 1]] "human-navy/cruiser/weapon-battery"}}
```

An assembly may also have inventory-only additional parts with positive integer
quantities. These accept any present library part without requiring a plug or matching
mount compatibility. They persist with the class, survive Edit and Duplicate, and
contribute only to print inventory. They never create viewport instances or slots.
Zero quantity removes an extra from the draft; Save persists the revised inventory.
An **Additional parts…** button opens a modal browser with the Part Browser's shared
name, faction, class and role filters, defaulted to the hull's faction and class.
Rows are read-only and non-expandable apart from an editable quantity column.
Quantities persist across filtering and pagination within the modal. **Add** applies
all staged quantities atomically to the current assembly draft; **Cancel** (including
Escape) discards staging. Reopening starts from the current draft inventory, including
quantities loaded from the saved class. It does not change Part Browser state.

Class and named-ship thumbnails are generated on demand from their current assembly
and paint; thumbnail paths are not part of the durable class record.

Saved loadouts may be incomplete: a hull alone or any valid subset of its reachable
assignments can be saved, previewed, edited and duplicated. Unassigned mounts are
allowed. Assigned parts must still exist, be available and be compatible with their
mounts; stale assignment paths and malformed catalog data remain errors.

### 8.4 Ship Browser print bundles

Ship Browser provides export checkboxes on saved class rows. Each selected class
contributes one hull, every assigned full-path slot occurrence (including nested and
repeated parts), and its inventory-only extra quantities. Named painted ships do not
have export checkboxes. Counts combine by durable part identity within each selected
class. Shared parts appear separately in each ship's inventory. Filtering and workspace
round trips preserve the export selection.

The export control lists source variant types in preference order with individual
Up/Down buttons. For each required part, choose the highest-priority variant available;
different parts may use different variants. The initial order is unsupported-pitted,
unsupported, supported. Selection, order, stand diameter and output directory belong
to the Ship Browser's transient export state. They do not create fleet entities or
change saved classes. The control shows each selected source variant and total count.

Choose an output directory outside the model library. Each selected ship has one
directory named for the class. All of that ship's files are directly inside it, with
no nested directories. Each required part appears once per ship, with a readable
filename prefixed by its quantity, for example `Cruiser/4x-Turret-unsupported.stl`.
Folder and part names are sanitized and collisions are resolved without overwrites.
Each ship directory contains `index.csv` recording its filenames, selected variants
and quantities. Missing references or sources prevent export. Complete ZIPs
publish atomically under unique filenames; failures leave no partial published ZIP.

Stand mounts define a cylindrical socket opening, an outward axis, an inward depth,
and an optional saved diameter in millimetres (depth and diameter: 0.1–100 mm).
They do not create assembly slots or require a stand model. Saving a diameter in
mount authoring prepares resized geometry for every registered variant before
committing the mount. Source STLs remain intact. A failed variant, stale source or
revision conflict leaves the previous definitions and resized geometry active.

The mount wizard previews the proposed cylinder; its saved-variant buttons open
read-only previews of the actual cut geometry. Face selection and paint retain the
original authoring mesh and its triangle identity. Physical cutters transfer by a
validated rigid alignment to differently oriented variants, never by facet ordinal.
Ambiguous or unsupported alignments produce a recoverable error.

A blank export diameter uses each stand's saved diameter; a legacy stand without one
leaves its original geometry unchanged. An explicit export diameter temporarily
overrides every stand's saved diameter without changing the mount. Preview model
uses the same variant geometry and sizing as export. Edits and overrides regenerate
from originals, so a smaller saved diameter can undo a previous authored enlargement.
Cylinder subtraction never fills an opening already present in the source STL and
preserves material beyond the authored depth. Cutting requires consistently wound
closed meshes. Paint and assembly orientation do not alter exported STLs.

### 8.5 Paint scheme

Schemes describe a fleet palette, independently of ship classes. A scheme maps
shared region/layer IDs to materials (`:base` sRGB, `:metalness`, `:roughness`, `:glow`, and
optional free-text `:paint` name). Channels and finishes must be finite numbers in
`[0,1]`. Glow is self-lighting in the base color, with zero as the default for older
materials. Glowing surfaces produce a soft halo and approximate colored illumination
on nearby parts. Local lighting uses a bounded set of unshadowed lights, rather than
global illumination. UV/texture painting is outside v1.

```clojure
{:scheme/id #uuid "…" :scheme/name "Gothic Sector, 2nd Fleet"
 :scheme/layers {"Primary" {:base [0.12 0.18 0.32] :metalness 0.3 :roughness 0.6}
                 "Secondary" {:base [0.55 0.45 0.15] :metalness 0.8 :roughness 0.35}}}
```

The Ship Browser floating inspector has **Assembly**, **Schemes**, and **Customize** tabs.
Schemes creates, edits and previews palettes against any selected class, without
assigning the palette to that class or creating a named ship. Palette authoring also
works without a preview model. Region layers appear as a named color-swatch list;
selecting a swatch makes that layer the target of the shared color, metalness,
roughness and glow controls. The active layer is visibly marked. There is no separate Customize workspace.
The shared color control offers a two-dimensional saturation/brightness spectrum,
a hue slider and a hex input. Save current color sits directly below those controls
and requires a nonblank color name. Users can save and remove named color presets shared across
schemes and named ships; choosing a preset changes color without changing metalness, roughness or glow.
Customize uses the same picker and saved colors for the detail brush. Brush color
selection affects subsequent strokes.
Layer selection updates only editor controls. Palette edits reuse loaded geometry
and region assignments rather than retransmitting the ship's face masks.

Customize creates a named ship of the selected class and edits its own custom face details:

```clojure
{:ship/id #uuid "…" :ship/name "Resolute" :ship/class #uuid "…"
 :ship/scheme #uuid "…" :ship/paint {:paint/details {}}}
```

Named ships follow the latest class hull and assignments. Details match the full
slot path (hull `[]`), part identity and source mesh hash. Incompatible details stay
stored but do not apply to replacement parts or changed meshes. A missing class
blocks authoring with a recoverable error. Selecting another scheme preserves details.
**Reset custom paint** explicitly clears all details after confirmation, preserving
the name, class and selected scheme. Scheme changes remain live beneath face details.

Resolution is detail face, fleet region layer, Primary fallback, then neutral.
Customize offers only the detail brush; Select painting and whole-instance/group/custom
layer material overrides are retired. Left-drag paints visible faces; right-drag erases
details to the inherited scheme material. Save status accompanies the brush controls.
Its named-ships table and Ship Browser's
expanded named-ship rows each offer **Edit** and confirmed **Delete** controls.
Delete removes only the named ship and its details, preserving classes and schemes.
An unavailable scheme retains its reference and warns; custom details remain usable.

Export uses selected saved classes for print planning; named-ship palette assignment remains
part of Customize and does not affect exported files.

Material controls preview locally on input, and commit on change/release. A failed
commit reports an error and retains the last durable value; controls remain available
for retry. Leaving Customize restores committed values on return, discarding uncommitted
scrubbing. Pending responses cannot change another selection or activation. Mount
colors temporarily override base colour and suppress glow; turning them off restores
paint. Metalness and roughness remain visible in both modes.

Parts may carry reusable, source-bound face regions authored in Part Browser's
Regions tab. Primary and Secondary are permanent layer identities with fixed labels.
Detail layers are shared entities with stable IDs and editable names, stored in a
library-wide registry independently of part usage. A layer can be added, renamed or
deleted from any selected part, including parts that do not use it. Renaming changes
only its shared label, preserving face assignments, scheme colors and preview colors.
Duplicate active names are rejected.

Region preview colors are allocated across the library for visual separation,
including separation from Primary and Secondary. Each chosen color is stored with
its layer and remains stable across parts, rename, add/delete, restart and rescan.
Existing layers without a stored color receive new separated colors once. These
identification colors are independent of scheme materials.

A single selectable layer list combines preview colors with pencil rename and
confirmed delete actions. Selection drives both brushing and full-part assignment.
Deleting a detail layer requires confirmation, removes it from every part in the
current library, and returns those regions to Primary. Primary and Secondary remain
protected. The shared registry survives rescan, restart and resetting part regions.
The visible inspector tab selects the tool: Regions enables brushing, Mounts enables
face picking with a crosshair, and Part returns to navigation.

Part Browser can display mount faces or layer types, remembering its own display
choice independently. Apply layer to entire part replaces all face assignments,
including hidden faces, with the selected layer. Primary clears assignments without
removing shared layers. Unassigned faces belong to Primary. Right-drag temporarily
erases without changing the selected layer, material or mode; Alt retains camera
controls. Freehand erase reveals the inherited material.

Regions start with the same visible-triangle brush selection as detail painting.
Facets mode assigns touched triangles. Faces mode follows connected triangles whose
neighboring normals differ by at most the selected angle tolerance (0–90°, default
1°), allowing painting around curves while stopping at larger creases. Expansion can
include triangles outside the brush or behind occluders. Erasing uses the same
mode and tolerance. Reusable surface analysis runs on bounded backend workers,
starts when the part or tolerance changes, and caches source-bound compact components.
Faces brushing waits for preparation without freezing camera or other controls.
These settings survive region saves and layer operations.
Regions optionally mirror painting and erasing across a selected canonical part
plane (YZ/X, XZ/Y or XY/Z). The plane defaults to a center estimated from opposing
outer surfaces, resisting small asymmetric details. Geometry without opposing
surfaces falls back to the bounding midpoint. Backend workers prepare source-bound,
orientation-specific centers and bounds when mirror settings change. Pending results
cannot change another axis, part or workspace activation. An explicit offset supports off-center parts
and remains immediate and authoritative while automatic preparation is pending. While Regions mirroring is enabled,
a translucent plane marks that location in the normal axis color (X red, Y green,
Z blue); it follows offset edits immediately and never intercepts painting.
The brush's picking rays and footprint are reflected across the plane; each side
independently selects its frontmost surfaces, tolerating different triangulation
and small shape differences. Mirrored selections can be hidden from the original
view and save atomically with the original stroke. Faces mode expands each side's
hits independently using the same angle tolerance. Rays that miss the model select
nothing; Facets mode does not paint through the first surface hit. Mirror controls
survive saves and layer operations for the current part, and reset on part/source/orientation changes. This is a Regions
brush option; the Ship Browser Customize tab detail brush keeps its existing behavior.
Changed source meshes retain old regions but cannot display or extend them until
reset. Shared rename and delete remain available even for stale masks.

`:scheme/layers` maps stable layer IDs to complete materials. Deleted IDs
may retain dormant palette entries, but cannot reappear in available layers; a newly
created layer has a new identity even if its label matches a deleted layer.
Per-face resolution is freehand detail, assigned fleet region-layer material,
Primary material, then neutral. Layer identities
are shared across parts. Scheme defaults are reusable without a preview model;
detail brush requires a named ship. Before creation, explain how
to name a ship of the selected class and hide unavailable editing controls.

Schemes can be deleted after confirmation explaining the effect on referencing
named ships. Deletion preserves those references and custom paint. A failed write
keeps the scheme and selection intact. Successful deletion clears the Schemes tab's
selected palette.

Reusable tier-zero picking positions prepare on backend workers alongside paint
topology. Camera changes and subsequent strokes retain those source buffers while
refreshing the local depth-tested visibility pass. Picking geometry is shared by live
instances and released on scene teardown; instance paths and mutable paint stay separate.
The **Detail brush** paints across visible instances. The rail shows touched
instances and their running face counts. Alt+drag permits orbiting.
Occluded instances identified behind the brush are explanatory only and are not painted. Its adjustable circular
screen-space footprint selects triangles with at least one visible pixel centre
inside the circle. It fills entire triangles, not partial faces, including at the
footprint boundary. Occluded and back-facing triangles are excluded; there is no
paint-through volume. Drag samples overlap along the pointer path. Left-drag paints
in Customize; Alt+drag permits ordinary orbiting. Face deltas flush
periodically during a drag; release commits atomically as one undo step across all
touched instances. **Detail colour**, **Detail metalness**, **Detail roughness** and **Detail glow**
are captured together for each stroke. Finish controls initially use the selected
scheme’s Primary material; changing controls alone does not repaint details.
**Erase to base** removes all face material overrides. Mount colors replaces displayed
colour and suppresses glow, preserving metalness and roughness without changing saved details.

Detail masks belong to named ships, scoped to full slot path, part id and source
mesh identity. Changed parts or source meshes never receive an old mask silently;
retain the old data and warn in Customize. **Reset custom paint** explicitly removes
all details so the new source can be painted. Undo/redo retains up to 20 detail
strokes for the current named ship. Ship or scheme changes and reset clear history.
Failed writes leave durable masks/history untouched and allow retry.
There are no per-stroke or per-layer face limits. A failed chunk or final save restores
the pre-stroke preview on every touched instance and leaves the stroke available for
retry. Buffered parts do not change durable state; leaving or canceling discards them.
Undo is unavailable until the current drag has finished.

---

## 9. UI surfaces

All server-rendered hiccup driven by htmx, except the viewport.

Part Browser, import review and Ship Browser table filters live in
collapsible sidebars beside their tables. Name search appears first;
Clear filters appears last where available. Sidebars start collapsed,
expand on hover and collapse when the cursor leaves. A pin control keeps them open
until unpinned, preserving the pin through panel updates and workspace navigation
until the page is reloaded. Filters are also accessible using Tab and Enter/Space.
Collapsing hides controls without changing active filters, selection or viewport state.
Floating inspectors have no collapsible filter sidebar. Assembly hull filters remain
visible above the hull picker in the inspector, retaining their filtering behavior.

- **Part Browser** — a full-width table of library parts, with row thumbnails and
  filters by bundle/faction, class, role, name, saved-orientation status and variant availability. Select
  rows to edit metadata or open the orientation grid (§9.4). Double-click a row (or
  press Enter on it) to open the individual editor. Double-click a file row inside
  an expanded row's Files / variants (or press Enter on it) to preview that exact
  STL read-only, including supported and pitted variants. The floating inspector
  exposes only Back to table; metadata, orientation, mount, region, assembly and
  Previous/Next controls are absent. Variant selection is workspace-owned and
  never makes the source editable or assembly-eligible. Back to table restores filters,
  selected rows and scroll position; the individual editor has no listing sidebar.
- **Assembly view** - the viewport plus a slot panel. Each slot lists compatible parts by name only,
  filtered by the socket's `:mount/accepts`. Selecting one issues the `HX-Trigger` event
  that swaps geometry in the scene.
- **Mount wizard** (§5.4) - pick a face in the viewport, review the computed frame,
  adjust roll, name it, save. Offers symmetry mirroring on hulls. Surfaces
  `:mount/origin` so mirrored and seeded mounts can be confirmed.
- **Customize inspector tab** - named-ships table with Edit/Delete, ship management and visible-face detail brushing in Ship Browser.
- **Settings** - library folder selection, shared classification management and defaults for new pit/recess cuts. See §9.6.
- **Ship Browser** - a table of saved classes and named ships that opens the Assemble editor. See §9.3.

Form controls share the dark application palette, accent, keyboard focus and disabled
states across all workspaces and import review. Tabs, primary actions and material
color controls retain their purposeful visual distinctions. Mount wizard fields fit
the inspector's available width; face, acceptance, mirror and cut sections align
without forcing extra columns when the application window is wide.

Shared control tooltips and their help buttons are disabled. Help descriptions
remain available as accessibility metadata, and the implementation and text are retained.
Standing workflow
explanations belong in the manual; conditional prerequisites, warnings, counts and live
save/progress feedback remain visible.

### 9.1 Thumbnails

Part-table thumbnails are lazy, shaded PNG previews with saved orientation and the
same region-type colors as the Regions tab. Use the original mesh for compatible face
assignments and the lowest cached LOD otherwise. Stale source-bound assignments are
retained but omitted from the preview. They require neither a browser WebGL context per row
nor preprocessing the entire library on entry.

Ship-table thumbnails are lazy software-rendered PNGs of the saved class assembly,
including all reachable installed parts and their saved orientations. Expanded named
ships show their scheme and compatible custom paint. Previews require no prior visit
to the editor and never change a workspace draft. Use the lowest cached mesh tier
except where source-bound region or detail colors require the original tier. Lighting
is simplified; the editor remains the reference for metallic and roughness finishes.
Missing sources show an unavailable placeholder. Browser lists show actual running
and queued thumbnail jobs across the shared generator, independent of loaded row counts,
cache downloads and unrequested rows. Generation remains lazy outside import review;
review accepts every eligible row preview at startup (§9.5). Skipped rows expose the
reason they cannot be previewed.
All part, import, class and named-ship PNGs use a shared bounded background rendering
pool and a disposable disk cache that survives application restarts. Identical visual
inputs share an image. Source geometry, saved orientation, assembly placements, region
colors, shared schemes and custom paint determine image identity, so returning to a list
after editing resolves the current preview automatically. Nonvisual metadata changes
reuse existing images. Content-addressed image URLs allow browser caching without stale
previews, and clearing or evicting cached images safely regenerates them on demand.
Cached part and ship previews resolve without materializing or hashing dense region assignments
on each page refresh; resolving changed inputs happens on background workers.
Thumbnail rendering, library/import mesh preparation and mount recovery share one
bounded application background pool, separate from HTTP request workers. Missing worker
and queue limits default to 2 and 4,096 respectively, reserving up to 32 pending slots
from bulk admission for interactive work. Dispatch favors interactive work three to one
while preserving progress for bulk work. Canceling or publishing an import drains its work
before discarding staging data and leaves the common pool available to other jobs.

### 9.2 Independent workspace state

Each workspace, Part Browser, Ship Browser and Settings, owns its
own selection, transient working state, filters and viewport display settings.
Switching workspaces restores the destination's state on both the server and in the
viewport. A workspace with no selection shows its own empty state. Returning to a
workspace restores its previous selection and settings.

The mount-color toggle belongs to its workspace: changing it affects only that
workspace, and leaving and returning preserves its value and rendered effect.
Within Ship Browser, Assembly defaults mount colors on, while Schemes and Customize
default them off. Each editor tab retains its own explicit choice independently,
including across table/back navigation, workspace changes and page reloads during
the running application session. Opening another class does not reset these choices.
Part Browser likewise retains independent mount-color choices for Part, Mounts,
Regions, the orientation grid and exact-file previews. Part and Mounts default on;
Regions defaults to layer colors. Selecting a tool preserves unsaved inspector
fields. Returning to a tool restores its choice, including an explicit mount-color
view in Regions. Filling a whole part switches only Regions to layer colors.
Shared durable catalog facts remain authoritative; workspace independence does not
create separate copies of authored parts or saved loadouts.

Every workspace transition, whether selected manually or triggered by an action,
updates the workspace selector to match the active workspace, panels and viewport.
Loading or previewing a model in one workspace does not implicitly replace another
workspace's model or assembly draft. Transfers such as Edit and Duplicate are explicit
actions with defined destinations.

### 9.3 Ship Browser, classes and named ships

Ship Browser opens as a full-width table of reusable classes (saved loadouts), filtered
by the root hull's bundle/faction, class and class or named-ship name. Each class row
shows its name, classification and reachable empty-mount count. Missing hulls remain
listed with an error. Class tables load successive batches of 50 rows as the user
scrolls. Expand a row to load its named custom painted ships, whose batches load
independently. Manual Load more remains available for retry.

Double-click a class row, press Enter on it, or choose Edit to open the Assemble
editor. A named-ship row opens the same editor on Customize. Back to ships restores table
filters, loaded classes, scroll and expanded rows. New class starts an empty assembly; Resume assembly
returns to the retained draft and is disabled when that draft has no hull. The main workspace selector contains Part Browser and
Ship Browser; Assemble is a view within Ship Browser.

The editor's floating inspector contains Assembly, Schemes and Customize tabs. Assembly
edits the reusable class's hull and nested mount assignments. Schemes edits shared
fleet layer palettes and previews them on the current assembly, including an unsaved
draft. Customize creates or edits a named ship of the saved class. Save assembly changes
before entering Customize through its tab. Named ships retain compatible custom paint
when their class changes. All editor tabs share one camera and mount-color setting,
initially off, independent of Part Browser. Tab transitions use the same admission and
activation contract as workspace transitions.

Opening a saved class retains its saved identity; Save changes updates it. Reopening
the class already being edited resumes its unsaved work. Opening another class,
Duplicate, New class and Start assembly ask to discard a dirty draft or cancel before
replacing it. Confirmation applies to the current draft revision. Returning to the
table or Part Browser retains that draft and its name.

Duplicate opens an independent draft named `<original name> - Copy`; only saving
creates a new identity. It copies the assembly, not the source class's named ships.
Delete confirms the class name, removes that identity, and leaves library parts and
other classes unchanged. Named ships retain paint but require their missing class to
be restored. A draft editing a deleted class is detached from that identity, retaining
its contents so its next Save creates a new class. Failed writes preserve state.

Missing or invalid saved data produces an actionable error without replacing the
usable draft. Hull-only and partly populated classes can be opened, edited and
saved. Empty-mount counts include reachable nested and capacity-expanded mounts,
not hypothetical mounts on absent parts. Class and named-ship rows include thumbnails
(§9.1). Fleet ordering remains outside this workflow.

### 9.4 Part Browser table and orientation grid

Part Browser provides bulk part-orientation authoring. It establishes which way a source
mesh faces in Shipyard's canonical coordinates (§8.1): `+Y` up, `+Z` forward and `+X`
starboard/right. It edits reusable part metadata, so saved poses apply wherever those
parts are subsequently viewed or assembled. Source STL files and existing mount
records remain unchanged. Table, grid and individual editor are views within one workspace.

**Select.** A table fills the workspace and supports filters by bundle, class, role,
name, saved-orientation status (any, unset or saved) and variant availability.
The toolbar below the table holds Import ZIP, the selection count and Orient selection;
the import action does not require a separate header. Active import review retains its
archive status, publication and cancellation controls above the filters. Each row shows a thumbnail,
part name, bundle/faction, role, class, Unsupported/Supported/Pitted or recessed availability,
mount summary, whether saved regions exist,
saved yaw/pitch/roll and orientation status. Each availability filter chooses Any,
Available or Missing; the three requirements combine with the other filters. Active
availability filters include supported-only rows and apply to incremental batches,
select-all, individual navigation and workspace restoration. Pits and recesses share
one cut-variant category (`:unsupported-pitted`). Availability uses observed variant facts.
Saving generated cuts updates the affected part's inventory immediately; returning to
the table or refreshing shows the output without a rescan. External file changes require
rescan. Mount summary counts plugs and socket
capacity grouped by accepted roles. Regions is Yes when any non-Primary face assignments
are saved, and No when assignments are empty. An explicitly saved identity
pose counts as Saved; a part without saved orientation is Unset. Parts that cannot be
previewed remain visible as No preview and can still be selected for metadata edits. No matches produces
an explicit empty state. Tables load successive batches of 50 rows as the user scrolls.
Selections persist across batches; changing filters restarts loading, and Back from an
editor restores the loaded rows and scroll position. The table header checkbox selects
or deselects every filtered result, including unloaded rows, retaining hidden selections.
It reflects all, some or no matching rows selected. Clear filters beside the filters
resets every filter to its default without changing selection. The header checkbox
and Clear filters are available during import review.

Group creation controls sit immediately above the table and appear only when at least
two parts are selected, including selections retained across filters. Successful grouping
clears selection and hides these controls again. Grouping and splitting are available
in the Part Browser and during import review.

Each part and import row expands into a drawer with a larger preview and name, faction/bundle, class, role and yaw/pitch/roll degree fields. Save part atomically saves that row's labels and explicitly edited orientation independently of bulk selection; typing, resetting and closing a drawer do not save. Untouched orientation fields preserve the exact saved quaternion or Unset state. Reset orientation drafts the source pose (zero angles). Invalid angles or metadata commit neither. Orientation requires an unambiguous unsupported source; other rows keep metadata editing with disabled orientation controls and explanatory text. Import edits remain staged until publication and are discarded on cancel. Saving one row preserves other open drawers and their drafts; successful saves refresh its angle/status columns and thumbnail.

The individual Part view exposes the same Name, Bundle / faction, Class and Role
inputs as row drawers. All classification fields use the shared picker and vocabulary,
including adding valid typed values. Save metadata writes the four labels atomically;
invalid fields commit no changes and retain the draft. Saving refreshes the heading and
labels while preserving authored data, source identity, region editor and loaded pose.
Individual editing remains unavailable during import review.

Part Browser and import review show bulk controls above the editable columns only
when at least two rows are selected, including selections hidden by filters or not yet
loaded. Name, Bundle / faction, Role and Class can be set together with **Update
selected**. Empty or whitespace-only inputs leave each part's existing value unchanged.
All entered fields and selected targets must be valid before any change is saved;
invalid batches retain their inputs and save nothing. Selection updates preserve the
entered values and focus. There is no separate Field/Value/Apply section or name
operation selector.

Bundle / faction, Class and Role use the shared editable classification selector,
listing saved values, filtering as the user types and offering valid missing values
for addition. Typing or choosing values does not save. Import review additionally
provides a Variant selector for single-file rows, with Unchanged as the default.
Grouped rows require per-file variant selectors. Combined label/variant updates are
atomic within the review. Saved classifications become editor suggestions and filter
choices; import values remain staged until publication.
Custom roles are available to metadata editing and socket acceptance, with the same
role matching rules as built-in roles; weapon sockets remain turret-only.

Selection persists across filter changes, including selected parts hidden by the
current filters. The selected count describes the whole selection. **Orient selection**
is enabled only for a nonempty selection and replaces the table with a workspace-width
grid. Each selected previewable part has its own named preview card, independently
framed from a common viewing direction. Preparing or failed meshes show their status;
scrolling and resizing must keep each model within its own card.

**Bulk fields.** Apply bundle/faction, class or role to selected rows, including rows
hidden by filters. Names support setting a value, literal find/replace, prefix and
suffix. An edit is atomic and rejects missing parts or blank resulting labels.
Authored values survive library rescans and preserve part identity, source paths,
mounts, regions and references. Bulk orientation changes use the preview grid; individual row drawers also provide absolute angle fields.

**Preview.** One toolbar applies to every loaded model in the selection:

- Pitch (X), Yaw (Y) and Roll (Z) **−/+** buttons apply a relative turn around the fixed
  canonical axis. Choose a 1°, 15° or 90° step; the initial step is 90°.
- The numeric field for each axis sets that absolute Euler angle on each model,
  preserving its other two Euler components. This is distinct from a relative turn.
  Finite values preview locally when committed; invalid/non-finite values must not
  corrupt the pose.
- **Copy first** copies the first loaded part's current complete pose to every loaded
  part. The order is stable by part id, not mesh-load completion order.
- **Reset** restores each part's own last successfully saved pose and clears its dirty
  state. For a part without a saved pose that is identity. Bulk Reset is a preview
  action; the single-part editor's Reset instead persists the source orientation.

**Save.** Preview changes do not write to disk. **Save orientations** is enabled when
there are dirty poses and saves only those parts. Success establishes a new saved
baseline for each saved part. A partial failure reports the failed parts and retains
their dirty previews for retry; successful writes remain saved. Saving preserves other
part metadata and mount records. **Back to table** ends the grid preview, discards its
unsaved changes and releases its rendering resources while preserving the selected ids.

**Workspace ownership.** Merely switching to another workspace is not Back to table
or Reset. Under §9.2, Part Browser must retain its filters, selection, table/grid mode,
rotation step, current poses, saved baselines, dirty state and display
settings. Returning restores that session and synchronizes the selector. Unsaved poses
must not change another workspace's model or the durable catalog.

TECHNICAL.md §12.6.1 defines the implementation boundaries and required verification
for this workflow, including workspace-session restoration under §9.2.

---

### 9.5 Archive import

Part Browser can enter an import review mode for a local ZIP, including recursively
nested ZIPs with arbitrary source layouts. Library folders and ZIP archives are selected
with Swing desktop selectors on the computer running Shipyard. The ZIP chooser accepts
a typed path in its filename field and approval immediately starts review, without a
separate web path field or review button. ZIP import requires a graphical desktop;
library-folder path entry remains available without one. All discovered STLs remain accessible in review.
Unambiguous supported/unsupported versions with matching inferred labels share a row.
Review thumbnails prefer an unambiguous unsupported source and fall back to an
unambiguous supported source when no unsupported file exists. Supported thumbnails
include print scaffolding; they do not enable orientation editing. Import review accepts
all eligible row previews as one bounded batch, including unloaded rows. Accepted mesh
and PNG preparation completes independently of HTTP polling, workspace navigation or
browser connection. A batch exceeding available capacity receives an explicit error.
Review shows pending, running, completed, failed and cancelled preview counts; failed
previews allow explicit retry. Pending work is temporary and does not survive restart.
A variant filter
offers all variants, unsupported, supported and unsupported-pitted. Grouped rows match
each variant they contain. The filter applies across batches and select-all-matching,
and survives workspace switches. Supported-only rows remain available throughout
review and publication but are hidden in the regular Part Browser.
Expanding Files / variants lazily previews each original file independently, including
supported and pitted variants. Reassigning a variant label does not change the file's
thumbnail. These images use the shared bounded generator and content cache.
Users can split inferred groups, explicitly group selected rows and assign each file's
supported/unsupported variant. Splits receive distinct editable names; publication
never silently combines separate review groups. Changing a group's unsupported source
invalidates its saved orientation. Bundle,
class, role and supported status are editable filename/path hints, with explicit inner
source markers taking precedence over outer archive labels. Every new review uses an
immutable snapshot of registered classification values and effective durable labels
across all libraries, including missing parts and custom socket roles. Saved names match
case-insensitively at word boundaries, treating spaces, underscores and hyphens alike.
Closer source components win; within a component the longest label wins. Equal matches
remain unresolved (blank class, Unknown role, outer-ZIP faction fallback). Existing class
aliases and specialized built-in role rules remain fallbacks, and closer built-in markers
retain precedence over outer custom hints. Review edits take precedence throughout grouping
and publication; additions, renames and deletion affect subsequent reviews. Uncertain classifications
remain reviewable. Bulk label edits and the orientation grid operate on the staged
import; mount authoring and region painting are unavailable. Switching workspaces
preserves the review, without changing Ship Browser's catalog or draft.

The individual Part Browser inspector offers Previous and Next beside Back to table.
They follow the complete filtered table order, including unloaded pages, with disabled
controls at boundaries. Back retains filters, pagination and scroll context. Unsaved
metadata, orientation previews and mount authoring require discard confirmation before
navigation; canceling leaves the server workspace and client preview unchanged. Saves
lock navigation until completion and successful saves clear draft status. Part changes
use the shared workspace activation/admission contract without altering another workspace.

The Part Browser exposes the same grouping, splitting and per-file variant controls for
published library rows. A variant filter includes supported-only rows when requested.
Durable corrections retain the unsupported row's identity and authored data while moving
variant bytes to canonical filenames in its folder, without overwriting files. Source
entities follow their bytes; splitting can restore original rows. Missing/stale members,
duplicate variants and changes that invalidate authored data or saved references are
rejected before publication. Successful grouping clears all selected ids. Normal edits
commit immediately in the shared store; import review remains staged.

Commit moves extracted models into the canonical library hierarchy and names variants
according to §4, persisting the reviewed roles and orientations. The original ZIPs
remain intact. Identical entries sharing a destination can coalesce; different content
and existing destinations must never be silently overwritten. Failed validation retains
the review for correction, and cancel discards it without changing library parts.

Successful manual grouping clears the import selection, including selected rows
hidden by filters. A second grouping operation must preserve unrelated groups and
their reviewed labels. Group submission waits for pending checkbox selection updates.

### 9.6 Settings

Settings is a separate workspace with no model selection. It owns unsaved library-folder
and mount-cut default fields and preserves the browser workspaces on a round trip.
Library selection appears only here, with direct path entry and the desktop chooser.
A successful folder change rescans the library and clears obsolete Part Browser
selection and filters; a failed change preserves the active library and allows retry.

Appearance offers Light, Dark and Auto, with Dark as the initial default. The saved
choice applies across libraries and workspaces and survives application restarts.
Auto follows the system color scheme, including changes while the application is
open. UI controls and panels use the resolved theme; viewport backgrounds stay dark
in every mode. Authored material colors, geometry, working poses and import staging
are preserved. Appearance remains available during import review and when the
viewport bundle is unavailable.

Faction, class and role values are shared across libraries. Settings includes registered
values and values used by all durable parts and socket acceptance lists, including
missing parts. Rename updates all effective part labels and role acceptance lists in
one transaction, preserving identity, geometry, paint and downstream references.
Renaming to an existing value is rejected. Delete is allowed only when unused. Built-in
roles cannot be renamed or deleted. Library and classification changes are blocked
while an import review is active; staging is preserved across workspace navigation.

Pit depth/diameter and recess depth/border are separate durable application defaults
in millimeters. Depth and diameter are finite positive numbers; border is finite and
nonnegative. New cuts use the defaults, while saved cuts and user-entered dimensions
are retained. Defaults do not enable cutting or regenerate existing STL variants.

## 10. Delivery planning

Milestone scope, progress, and outstanding work live in the
[Forgejo milestones](https://forgejo.tail943578.ts.net/MeltzgSoft/shipyard/milestones).

## 10.1 CI

Forgejo Actions runs ordinary CI on Linux, Windows and Apple Silicon macOS.
GitHub Actions builds native desktop packages on those platforms and attaches
them to a GitHub Release after all packaging and desktop tests pass.

The JVM is portable but **the native dependencies are not** - LWJGL ships
platform-specific meshoptimizer natives, and that is precisely the layer most likely to
break silently on one platform. Windows and macOS runners earn their place by exercising
the mesh pipeline end to end on their actual natives, not merely by compiling.

Per platform: build, unit tests, and a pipeline smoke test that parses a known STL, welds
it, generates LOD tiers, encodes a `.glb`, and asserts triangle and vertex counts against
fixtures. Committing a small fixture STL rather than depending on the 19 GB library keeps
CI self-contained.

---

## 12. Documentation requirements

Two documents are deliverables of this project, not artefacts of it, and both carry a
standing obligation to stay current.

### 12.1 The user manual

`docs/MANUAL.md` describes how to run Shipyard and get a ship on screen, written for
someone who owns STL models and wants to preview them - not for someone reading the code.

It documents **supported behavior only**. Planned features and delivery status belong in
Forgejo issues and milestones, so a reader never mistakes a promise for a capability.

**Every change to user-facing behaviour updates the manual in the same pull request.**
Not in a follow-up or at the end of a milestone.

Scope: installation, pointing Shipyard at a library, every user-facing workflow, and
troubleshooting for failures a user can actually hit. Where the software has a rough
edge - roles being guesses, parts that only ship as `supported.stl`, malformed STLs in
the wild - the manual says so plainly rather than letting the user discover it and assume
the software is broken.

### 12.2 The README

`README.md` serves contributors: what Shipyard is, the required toolchain, how to build,
run, test, lint and format it, and where the other documents are.

**Every change to how the project is set up, run, or tested updates the README in the
same pull request.** A README that lags is worse than none, because people trust it and
lose an hour before doubting it.

### 12.3 Why these are requirements

This project's specifications have already been wrong three times in ways only
measurement caught - the claim that no ASCII STLs existed, that escorts were uniformly
whole ships, that welding would reach `V ≈ T/2`. Documentation drifts the same way and
more quietly, because nothing fails when it does. Making currency a merge obligation is
the only mechanism that reliably works; a periodic documentation pass is a promise to
future-you that future-you will not keep.

### 12.4 Behavior changes require E2E coverage

Every behavior change must include new or updated E2E tests in the same pull request.
Tests exercise the changed workflow through the running application and assert its
observable results, including state preservation and failure behavior where relevant.
Unit and integration tests supplement this coverage. Workspace changes must verify
the selector, server-owned model state and rendered viewport agree, including after
leaving and returning. See TECHNICAL.md §10.3 and §14.4.
