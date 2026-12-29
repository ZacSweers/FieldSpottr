-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Finding
import DataCore.QueryFetch
import DataCore.Search

/-!
# Every state of a bounded query

`graphOf` follows every event from every state the model can reach, within some `Bounds`, with
`explore` from `Search.lean`.

* `fetchFindings` checks the model's rules on every state, and checks that each dropped `Design`
  breaks the rule it should. `lake exe check-models` prints them.
* `fetchFile` prints the graphs for the Kotlin test `QueryFetchModelTest`, which runs the same
  events on the real query, once on the test dispatcher and once on one that resumes inline.
  After each event the query must show what the model shows: the same `observe` text and the same
  events on offer.

These are compiled searches. Their result is the program's word about the worlds in `worlds`, and
it says nothing about larger ones.
-/

namespace DataCore.QueryFetch

/-- The events of a state, each with its one outcome, for `explore`. -/
def moves (d : Design) (b : Bounds) (s : State) : Except String (List (Move State)) :=
  .ok
    ((events b).filterMap fun event =>
      (fire d b s event).map fun next => (event.name, [next], next.sound))

/-- Every state a world can reach. -/
def graphOf (d : Design) (b : Bounds) : Except String (Graph State) :=
  explore (start b) State.sound (moves d b)

/-- A bounded world to check and print: its name and its bounds. -/
structure World where
  name : String
  bounds : Bounds

/-! ## Worlds -/

/-- A check of fresh data, an `invalidate()` call and a forced request, with slow store reads. -/
def takeoverWhileReading : Bounds :=
  { start := .fresh, requests := 1, forces := 1, invalidates := 1, holdsReads := true }

/-- Two forced requests around an `invalidate()` call, with another writer. -/
def forcedAroundAnInvalidation : Bounds :=
  { forces := 2, invalidates := 1, changes := 1, fails := 1 }

/-- A request and a save around an `invalidate()` call. -/
def requestSaveInvalidation : Bounds :=
  { requests := 1, invalidates := 1, saves := 1 }

/-- Two forced requests and a save. -/
def forcedAroundASave : Bounds :=
  { forces := 2, saves := 1 }

/-- Two saves with follow-ups, and an owner that may stop. -/
def followUpsAndAStop : Bounds :=
  { followed := 2, stops := 1 }

/-- A request, two forced requests and an `invalidate()` call over stale data. -/
def staleWithAnInvalidation : Bounds :=
  { start := .stale, requests := 1, forces := 2, invalidates := 1 }

/-- Two requests around an `invalidate()` call. -/
def requestsAroundAnInvalidation : Bounds :=
  { requests := 2, invalidates := 1, fails := 1 }

def worlds : List World :=
  [ { name := "two requests and a forced one"
      bounds := { requests := 2, forces := 1, fails := 1 } },
    { name := "a request and two forced ones over stale data", bounds := staleWithAnInvalidation },
    { name := "two requests and a forced one over fresh data"
      bounds := { start := .fresh, requests := 2, forces := 1, invalidates := 1 } },
    { name := "two forced requests around an invalidation", bounds := forcedAroundAnInvalidation },
    { name := "three forced requests and two invalidations"
      bounds := { start := .fresh, forces := 3, invalidates := 2 } },
    { name := "a forced request, a save and an invalidation"
      bounds := { start := .fresh, forces := 1, invalidates := 1, saves := 1, writeFails := 1 } },
    { name := "a request, a save and an invalidation", bounds := requestSaveInvalidation },
    { name := "two forced requests and a save", bounds := forcedAroundASave },
    { name := "a request and two saves with follow-ups"
      bounds := { requests := 1, followed := 2 } },
    { name := "a save with a follow-up, a save and a forced request"
      bounds := { start := .stale, forces := 1, saves := 1, followed := 1 } },
    { name := "a takeover while a check reads the store", bounds := takeoverWhileReading },
    { name := "two requests and a forced one with slow store reads"
      bounds := { start := .stale, requests := 2, forces := 1, fails := 1, holdsReads := true } },
    { name := "two saves with follow-ups and a stop", bounds := followUpsAndAStop },
    { name := "a request, a forced one, a save and a stop"
      bounds := { requests := 1, forces := 1, saves := 1, stops := 1 } },
    { name := "two requests around an invalidation", bounds := requestsAroundAnInvalidation },
    { name := "saves with follow-ups that may fail, a request and an invalidation"
      bounds :=
        { start := .fresh, requests := 1, invalidates := 1, followed := 2, writeFails := 1 } },
    { name := "a check, a forced request and a save with slow store reads"
      bounds := { start := .stale, requests := 1, forces := 1, saves := 1, holdsReads := true } },
    { name := "a takeover while a check reads the store, and a stop"
      bounds :=
        { start := .fresh, requests := 1, forces := 1, invalidates := 1, stops := 1,
          holdsReads := true } },
    { name := "one call of each kind with another writer"
      bounds :=
        { requests := 1, forces := 1, invalidates := 1, saves := 1, fails := 1, changes := 1 } } ]

def StartRow.letter : StartRow → String
  | .empty => "e"
  | .fresh => "f"
  | .stale => "s"

/-- The text of `QueryConfig.toString()`, which `QueryFetchModelTest` reads back into a config. -/
def World.header (world : World) : String :=
  let b := world.bounds
  s!"start={b.start.letter} requests={b.requests} forces={b.forces} " ++
    s!"invalidates={b.invalidates} saves={b.saves} followed={b.followed} fails={b.fails} " ++
    s!"writeFails={b.writeFails} changes={b.changes} stops={b.stops} holds={b.holdsReads}"

/-- States the file must contain, by name, so the worlds are known to reach the cases that matter. -/
def covers : List (String × (State → Bool)) :=
  let shares := fun (s : State) (kind target : Kind) =>
    s.slots.any fun slot =>
      slot.kind == kind &&
        match slot.phase with
        | .shared call => (s.slotOf call).kind == target
        | _ => false
  [ ("a request shared a check", fun s => shares s .request .request),
    ("a request shared a forced fetch", fun s => shares s .request .force),
    ("a forced request took a check over", fun s => shares s .force .request),
    ("a forced request shared a forced fetch", fun s => shares s .force .force),
    ("a forced fetch was replaced and its handle followed", fun s =>
      s.slots.any fun slot => slot.follows.isSome),
    ("a handle followed its replacement to a third forced fetch", fun s =>
      s.slots.any fun slot =>
        match slot.follows with
        | some replacement => (s.slotOf replacement).follows.isSome
        | none => false),
    ("a value was stored already marked stale", fun s =>
      match s.store with
      | some stored => stored.stale && !stored.excused && s.lastWrite > 0 && s.lastMarked == 0
      | none => false),
    ("an invalidation skipped its mark", fun s => s.markSkipped),
    ("a takeover marked the stored value", fun s => s.takeoverMarked),
    ("a check found a value that wasn't stale", fun s => s.checkedWithoutFetch),
    ("a forced fetch ran while a save waited behind it", fun s =>
      s.slots.any (fun slot => slot.kind.isSave && slot.phase == .waiting) &&
        s.slots.any fun slot =>
          slot.kind == .force &&
            match slot.phase with
            | .fetching _ _ => true
            | _ => false),
    ("a follow-up waited for the one ahead", fun s => s.slots.any (·.phase == .followWaiting)),
    ("a fetch ran beside a follow-up", fun s =>
      s.inFlight.isSome && s.slots.any (·.phase == .following)),
    ("a save's write failed", fun s => s.writeFailsTaken > 0),
    ("a request failed", fun s => s.status == .failed),
    ("the owner stopped while a follow-up waited", fun s =>
      s.stopped && (s.slots.filter fun slot => slot.kind == .followed).length > 1) ]

/--
The file that `QueryFetchModelTest` replays, in the form `Search.lean` describes. Each event has
one outcome here, so every state is one the query must reach.
-/
def fetchFile : Except String String := do
  let mut lines : Array String := #[]
  let mut counts : List Nat := covers.map fun _ => 0
  let mut total := 0
  for world in worlds do
    let graph ← graphOf {} world.bounds
    let (worldLines, count, _) := worldLines world.name world.header graph observe
    lines := lines ++ worldLines
    total := total + count
    counts := (counts.zip covers).map fun (soFar, (_, check)) => soFar + graph.count check
  for (name, found) in (covers.map (·.1)).zip counts do
    if found == 0 then
      throw s!"no world reaches: {name}"
    lines := lines.push s!"cover || {name} || {found}"
  lines := lines.push s!"total || {total}"
  return "\n".intercalate lines.toList ++ "\n"

/-! ## Findings -/

/-- Checks the engine's design in one world: every state sound, none stuck, every rest right. -/
def worldFinding (world : World) : Finding :=
  match graphOf {} world.bounds with
  | .error reason => { ok := false, line := s!"query, {world.name}: {reason}" }
  | .ok graph =>
    let (_, count) := classify graph observe
    let wrong := graph.count fun s => !restful {} world.bounds s
    let rests := graph.count fun s => (enabled {} world.bounds s).isEmpty
    { ok := graph.sound && wrong == 0 && rests > 0
      line :=
        s!"query, {world.name}: {graph.states.size} states ({count} a test can tell apart), " ++
          s!"{rests} at rest, {if graph.sound then 0 else 1} unsound, " ++
          s!"{wrong} wrong at rest or stuck" }

/-- A dropped design, the world that shows it, and the one fault it must have. -/
structure Variant where
  name : String
  design : Design
  bounds : Bounds
  fault : String
  /-- Whether a state has the fault. -/
  found : State → Bool

/--
Each dropped design in a world from `worlds`, so the engine's half of the comparison is a graph
the Kotlin test replays. `QueryFetchRegressions.lean` has one schedule for each as a theorem.
-/
def variants : List Variant :=
  [ { name := "a takeover that leaves the marks for the invalidations behind it"
      design := { marksAtTakeover := false }
      bounds := takeoverWhileReading
      fault := "an unmarked value under a fetch from after an invalidate() call"
      found := fun s => s.freshUnderALaterFetch },
    { name := "a replaced forced fetch whose handle settles cancelled"
      design := { replacedFollows := false }
      bounds := forcedAroundAnInvalidation
      fault := "a cancelled handle while the owner runs"
      found := fun s => s.cancelledHandle },
    { name := "a fetch that decides at its start whether its value is stale"
      design := { flagAtWrite := false }
      bounds := requestSaveInvalidation
      fault := "an unmarked value from before an invalidate() call"
      found := fun s => s.wroteFreshAcrossInvalidate },
    { name := "a forced request that shares any forced fetch"
      design := { forcedSharesOnlyAfterInvalidation := false }
      bounds := forcedAroundAnInvalidation
      fault := "a request that settled on a value from before an invalidate() call"
      found := fun s => s.settledOnOldValue },
    { name := "a forced request that cancels across a queued save"
      design := { cancelStopsAtSave := false }
      bounds := forcedAroundASave
      fault := "a fetch cancelled though a queued save waited for it"
      found := fun s => s.cancelledAcrossSave },
    { name := "a follow-up that doesn't check its owner"
      design := { followUpChecksOwner := false }
      bounds := followUpsAndAStop
      fault := "a follow-up that started after its owner stopped"
      found := fun s => s.followUpAfterStop },
    { name := "an invalidation that marks whatever is stored"
      design := { markSkipsNewerData := false }
      bounds := staleWithAnInvalidation
      fault := "a mark on a value newer than every invalidate() call"
      found := fun s => s.markedWithoutCause },
    { name := "a request that shares a fetch behind an invalidation"
      design := { requestSharesNewestOnly := false }
      bounds := requestsAroundAnInvalidation
      fault := "a request that settled on a value from before an invalidate() call"
      found := fun s => s.settledOnOldValue } ]

/-- Checks that a dropped design has its fault, and that the engine's design in the same world doesn't. -/
def variantFinding (variant : Variant) : Finding :=
  match graphOf variant.design variant.bounds, graphOf {} variant.bounds with
  | .ok broken, .ok kept =>
    let found := broken.states.any variant.found
    let clean := !kept.states.any variant.found
    { ok := found && clean
      line :=
        s!"query, {variant.name}: {if found then "has" else "lacks"} {variant.fault}" ++
          (if clean then "" else ", and so does the engine's design") }
  | _, _ => { ok := false, line := s!"query, {variant.name}: the search didn't end" }

def fetchFindings : List Finding :=
  worlds.map worldFinding ++ variants.map variantFinding

end DataCore.QueryFetch
