-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Finding
import DataCore.QueryGroup
import DataCore.Search

/-!
# Every state of a bounded query group

`graphOf` follows every event from every state the model can rest in, within some `Bounds`, with
`explore` from `Search.lean`.

* `groupFindings` checks the model's rules on every state, and checks that each broken `Design`
  breaks the rule it should. `lake exe check-models` prints them.
* `groupFile` prints the graphs for the Kotlin test `QueryGroupModelTest`, which runs the same
  events on the real engine. After each event the engine must be in one of the states the model
  allows, judged by what both can see: `observe` and the events on offer.

These are compiled searches. Their result is the program's word about the worlds in `worlds`, and
it says nothing about larger ones.
-/

namespace DataCore.QueryGroup

/-- One letter per call: `s` for each that settled, then `p` for each still pending. -/
def letters (settled called : Nat) : String :=
  ("".pushn 's' settled).pushn 'p' (called - settled)

/-- A letter per refresh, as in `letters`, with `=` after one that got the handle before it. -/
def refreshLetters (query : Query) : String :=
  String.join
    ((List.range query.refreshes).map fun index =>
      (if index < query.refreshed then "s" else "p") ++
        (if query.shared.contains index then "=" else ""))

/--
What a test and the model can both see, in the format of `GroupWorld.observe`: the server's count
and version, then for each query its stored count and version (with `!` when marked stale), how
many requests it sent, and a letter per refresh and per save, then a letter per write. A refresh
that got the handle of the one before it has `=` after its letter.
-/
def observe (s : State) : String :=
  let queries :=
    (indexed s.queries 0).map fun (index, query) =>
      let row :=
        s!"{query.row.count}.{query.row.version}" ++ (if query.row.stale then "!" else "")
      s!" q{index}={row}/{query.runs}/{refreshLetters query}/" ++
        letters query.saved query.saves
  let writes :=
    (s.writes.filter (·.placeOf.isNone)).foldl
      (fun text write =>
        text.push (if write.phase != .settled then 'p' else if write.ok then 's' else 'f'))
      ""
  s!"{s.server.count}.{s.server.version}" ++ String.join queries ++ " w=" ++ writes

/-- The events of a state with their outcomes, for `explore`. It fails when inner steps don't end. -/
def moves (d : Design) (b : Bounds) (s : State) : Except String (List (Move State)) := do
  let mut out : List (Move State) := []
  for event in events b do
    match fire d b s event with
    | none => pure ()
    | some fired =>
      match settle d State.sound stepFuel [fired] [] true with
      | none => throw s!"the inner steps after {event.name} didn't end"
      | some (targets, kept) => out := out ++ [(event.name, targets, kept)]
  return out

/-- Every state a world can rest in. -/
def graphOf (d : Design) (b : Bounds) : Except String (Graph State) :=
  explore (start b) State.sound (moves d b)

/-- A bounded world to check and print: its name, its design and its bounds. -/
structure World where
  name : String
  design : Design := {}
  bounds : Bounds

/-- The worlds the Kotlin test replays. Each is small enough to list every state. -/
def worlds : List World :=
  [ { name := "one refresh and one write", bounds := {} },
    { name := "two refreshes and one write", bounds := { refreshes := 2 } },
    { name := "one refresh and two writes", bounds := { writes := 2 } },
    { name := "two queries and one write", bounds := { queries := 2 } },
    { name := "two queries and two writes", bounds := { queries := 2, writes := 2 } },
    { name := "a save and a write", bounds := { saves := 1 } },
    { name := "a save and a refresh of another query", bounds := { queries := 2, writes := 0, saves := 1 } },
    { name := "two queries with a save and a write", bounds := { queries := 2, saves := 1 } },
    { name := "a write that may fail", bounds := { failures := 1 } },
    { name := "two writes that may fail and two refreshes",
      bounds := { refreshes := 2, writes := 2, failures := 2 } },
    { name := "a save and a write that may fail", bounds := { saves := 1, failures := 1 } },
    { name := "a save behind two writes", bounds := { refreshes := 0, writes := 2, saves := 1 } },
    { name := "a write that waits for requests", design := { wait := .limited }, bounds := {} },
    { name := "two queries and two writes that wait for requests",
      design := { wait := .limited }, bounds := { queries := 2, writes := 2 } },
    { name := "a save and a write that wait for requests",
      design := { wait := .limited }, bounds := { queries := 2, saves := 1 } },
    { name := "a request that waits for another query behind a waiting write"
      design := { wait := .limited }
      bounds := { queries := 2, needs := true } },
    { name := "a second refresh while the first is in flight"
      bounds := { refreshes := 2, shares := true } },
    { name := "a second refresh while a write waits for the first"
      design := { wait := .limited }
      bounds := { refreshes := 2, shares := true } },
    { name := "a second refresh around two writes"
      bounds := { refreshes := 2, writes := 2, shares := true } } ]

def World.header (world : World) : String :=
  let b := world.bounds
  s!"queries={b.queries} refreshes={b.refreshes} writes={b.writes} saves={b.saves} " ++
    s!"failures={b.failures} waits={decide (world.design.wait != .none)} needs={b.needs} " ++
    s!"shares={b.shares}"

/-- States the file must contain, by name, so the worlds are known to reach the cases that matter. -/
def covers : List (String × (State → Bool)) :=
  [ ("a fetch ran again", fun s => s.queries.any fun query => query.runs > query.refreshes),
    ("an answer waits for the lock",
      fun s => s.queries.any fun query =>
        match query.phase with
        | .fetchWantsStore .. => true
        | _ => false),
    ("a fetch waits for a write",
      fun s => s.queries.any fun query =>
        match query.phase with
        | .fetchWaitsWrites _ => true
        | _ => false),
    ("a save waits for a write",
      fun s => s.queries.any fun query =>
        match query.phase with
        | .saveWaitsWrites _ => true
        | _ => false),
    ("a write waits for a request",
      fun s => s.writes.any fun write =>
        match write.phase with
        | .awaitsRuns _ => true
        | _ => false),
    ("a save waits for a request",
      fun s => s.queries.any fun query =>
        match query.phase with
        | .saveAwaitsRuns _ => true
        | _ => false),
    ("a row is marked stale", fun s => s.queries.any (·.row.stale)),
    ("a stale mark left alone a row that a later request had filled", fun s => s.markSkipped),
    ("a refresh shared the request in flight", fun s => s.sharedRequest),
    ("a refresh replaced the request in flight", fun s => s.replacedRequest) ]

/--
The file that `QueryGroupModelTest` replays. A `world` line starts a graph. A `state` line gives a
class its number, `!` when the engine must reach it or `?` when it lies behind a choice, the text
a test sees there, and each event with the classes it can lead to. Class 0 is the start.
-/
def groupFile : Except String String := do
  let mut lines : Array String := #[]
  let mut counts : List Nat := covers.map fun _ => 0
  let mut choiceCount := 0
  let mut total := 0
  for world in worlds do
    let graph ← graphOf world.design world.bounds
    let (worldLines, count, choices) := worldLines world.name world.header graph observe
    lines := lines ++ worldLines
    total := total + count
    counts := (counts.zip covers).map fun (soFar, (_, check)) => soFar + graph.count check
    choiceCount := choiceCount + choices
  let named := (covers.map (·.1)).zip counts ++ [("an event with more than one outcome", choiceCount)]
  for (name, found) in named do
    if found == 0 then
      throw s!"no world reaches: {name}"
    lines := lines.push s!"cover || {name} || {found}"
  lines := lines.push s!"total || {total}"
  return "\n".intercalate lines.toList ++ "\n"

/-! ## Findings -/

/-- Checks the engine's design in one world: every state sound, none stuck, every rest right. -/
def worldFinding (world : World) : Finding :=
  match graphOf world.design world.bounds with
  | .error reason => { ok := false, line := s!"query group, {world.name}: {reason}" }
  | .ok graph =>
    let (classes, count) := classify graph observe
    let wrong := graph.count fun s => !restful world.design world.bounds s
    { ok := graph.sound && wrong == 0
      line :=
        s!"query group, {world.name}: {graph.states.size} states ({count} a test can tell apart), " ++
          s!"{choices graph classes} events with more than one outcome, " ++
          s!"{if graph.sound then 0 else 1} unsound, {wrong} wrong at rest or stuck" }

/-- A broken design, the world that shows it, and the fault its graph must contain. -/
structure Variant where
  name : String
  design : Design
  /-- The engine's design for the same world, which must not have the fault. -/
  kept : Design := {}
  bounds : Bounds
  fault : String
  /-- Whether the graph of the broken design has the fault. -/
  found : Design → Bounds → Graph State → Bool

def atRestWrong (_ : Design) (_ : Bounds) (graph : Graph State) : Bool :=
  graph.sound && graph.states.any fun s => !s.pending && !s.rightAtRest

def variants : List Variant :=
  [ { name := "no generation check"
      design := { checksGeneration := false }
      bounds := {}
      fault := "a count at rest that misses a completion"
      found := atRestWrong },
    { name := "a store call outside the lock"
      design := { storesUnderLock := false }
      bounds := {}
      fault := "a count at rest that misses a completion"
      found := atRestWrong },
    { name := "no generation check and a store call outside the lock"
      design := { checksGeneration := false, storesUnderLock := false }
      bounds := {}
      fault := "a completion counted twice"
      found := fun _ _ graph => graph.states.any fun s =>
        s.queries.any fun query => decide (query.row.count > s.server.count) },
    { name := "a fetch that doesn't wait for the writes called before it"
      design := { fetchWaitsForWrites := false }
      bounds := { writes := 2 }
      fault := "a request sent before a write called ahead of its refresh settled"
      found := fun _ _ graph => graph.states.any (·.earlyRequest) },
    { name := "a refresh that shares a request while a write waits behind it"
      design := { sharingChecksWrites := false }
      bounds := { refreshes := 2, shares := true }
      fault := "a request sent before a write called ahead of its refresh settled"
      found := fun _ _ graph => graph.states.any (·.earlyRequest) },
    { name := "a save that takes its turn between queued writes"
      design := { saveOrder := .atItsTurn }
      bounds := { refreshes := 0, writes := 2, saves := 1 }
      fault := "a save at the server before a write called ahead of it"
      found := fun _ _ graph => graph.states.any (·.earlySave) },
    { name := "a save that reserves its place at its call"
      design := { saveOrder := .reservesPlace }
      bounds := { saves := 1 }
      fault := "work that hangs"
      found := fun d b graph => graph.states.any (stuck d b) },
    { name := "a wait for requests without a limit"
      design := { wait := .unlimited }
      kept := { wait := .limited }
      bounds := { queries := 2, needs := true }
      fault := "work that hangs"
      found := fun d b graph => graph.states.any (stuck d b) } ]

/-- Checks that a broken design has its fault, and that the engine's design in the same world doesn't. -/
def variantFinding (variant : Variant) : Finding :=
  match graphOf variant.design variant.bounds, graphOf variant.kept variant.bounds with
  | .ok broken, .ok kept =>
    let found := variant.found variant.design variant.bounds broken
    let clean := !variant.found variant.kept variant.bounds kept
    { ok := found && clean
      line :=
        s!"query group, {variant.name}: {if found then "has" else "lacks"} {variant.fault}" ++
          (if clean then "" else ", and so does the engine's design") }
  | _, _ => { ok := false, line := s!"query group, {variant.name}: the search didn't end" }

def groupFindings : List Finding :=
  worlds.map worldFinding ++ variants.map variantFinding

end DataCore.QueryGroup
