-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import Std.Data.HashMap
import DataCore.Finding
import DataCore.QueryGroup

/-!
# Every state of a bounded query group

`explore` follows every event from every state the model can rest in, within some `Bounds`. The
result is a `Graph`: the states, and for each state and event the states the event can lead to.

Three things use the graph.

* `groupFindings` checks the model's rules on every state, and checks that each broken `Design`
  breaks the rule it should. `lake exe check-models` prints them.
* `groupFile` prints the graphs for the Kotlin test `QueryGroupModelTest`, which runs the same
  events on the real engine. After each event the engine must be in one of the states the model
  allows, judged by what both can see: `observe` and the events on offer.
* The file keeps only what a test can tell apart. `classify` merges states that look alike now and
  after any events.

These are compiled searches. Their result is the program's word about the worlds in `worlds`, and
it says nothing about larger ones.
-/

namespace DataCore.QueryGroup

/-- One letter per call: `s` for each that settled, then `p` for each still pending. -/
def letters (settled called : Nat) : String :=
  ("".pushn 's' settled).pushn 'p' (called - settled)

/--
What a test and the model can both see, in the format of `GroupWorld.observe`: the server's count
and version, then for each query its stored count and version (with `!` when marked stale), how
many requests it sent, and a letter per refresh and per save, then a letter per write.
-/
def observe (s : State) : String :=
  let queries :=
    (indexed s.queries 0).map fun (index, query) =>
      let row :=
        match query.row with
        | some row => s!"{row.count}.{row.version}" ++ (if row.stale then "!" else "")
        | none => "-"
      s!" q{index}={row}/{query.runs}/{letters query.refreshed query.refreshes}/" ++
        letters query.saved query.saves
  let writes :=
    (s.writes.filter (·.placeOf.isNone)).foldl
      (fun text write =>
        text.push (if write.phase != .settled then 'p' else if write.ok then 's' else 'f'))
      ""
  s!"{s.server.count}.{s.server.version}" ++ String.join queries ++ " w=" ++ writes

/-- The states a bounded world can rest in, and where each event leads from each. -/
structure Graph where
  states : Array State
  /-- For each state, each event it offers and the states that event can end in. -/
  edges : Array (List (Event × List Nat))
  /-- Whether every state passed on the way, between inner steps too, kept `State.sound`. -/
  sound : Bool

/--
Builds the graph of a world. `Std.HashMap` gives each state a number the first time it appears.
`Except String` is a result that is either a graph or the reason there is none.
-/
def explore (d : Design) (b : Bounds) (limit : Nat := 200000) : Except String Graph := Id.run do
  let first := start b
  let mut ids : Std.HashMap State Nat := ({} : Std.HashMap State Nat).insert first 0
  let mut states : Array State := #[first]
  let mut edges : Array (List (Event × List Nat)) := #[]
  let mut sound := first.sound
  let mut next := 0
  while next < states.size do
    if states.size > limit then
      return .error s!"more than {limit} states"
    let s := states[next]!
    let mut out : List (Event × List Nat) := []
    for event in events b do
      match fire d b s event with
      | none => pure ()
      | some fired =>
        match settle d State.sound stepFuel [fired] [] true with
        | none => return .error s!"the inner steps after {event.name} didn't end"
        | some (targets, kept) =>
          sound := sound && kept
          let mut targetIds : List Nat := []
          for target in targets do
            match ids[target]? with
            | some id => targetIds := targetIds ++ [id]
            | none =>
              let id := states.size
              ids := ids.insert target id
              targetIds := targetIds ++ [id]
              states := states.push target
          out := out ++ [(event, targetIds)]
    edges := edges.push out
    next := next + 1
  return .ok { states, edges, sound }

/-- Gives each distinct key a number, in order of first appearance, and counts them. -/
def number (keys : Array String) : Array Nat × Nat := Id.run do
  let mut seen : Std.HashMap String Nat := {}
  let mut classes : Array Nat := #[]
  for key in keys do
    match seen[key]? with
    | some id => classes := classes.push id
    | none =>
      let id := seen.size
      seen := seen.insert key id
      classes := classes.push id
  return (classes, seen.size)

def sortedDistinct (numbers : List Nat) : List Nat :=
  numbers.mergeSort.eraseDups

/-- The events of state `index` with the classes each can lead to, as text, or `-` for none. -/
def edgeText (graph : Graph) (classes : Array Nat) (index : Nat) : String :=
  match graph.edges[index]! with
  | [] => "-"
  | edges =>
    ",".intercalate
      (edges.map fun (event, targets) =>
        s!"{event.name}>" ++
          "/".intercalate ((sortedDistinct (targets.map (classes[·]!))).map toString))

/--
Sorts the states into classes that no test can tell apart: two states share a class when they show
the same `observe` text and each event leads both to the same classes. It starts from the text
alone and splits classes until nothing changes.
-/
def classify (graph : Graph) : Array Nat × Nat := Id.run do
  let (first, firstCount) := number (graph.states.map observe)
  let mut classes := first
  let mut count := firstCount
  for _ in [0:graph.states.size] do
    let keys :=
      (Array.range graph.states.size).map fun index =>
        s!"{classes[index]!}|" ++ edgeText graph classes index
    let (refined, refinedCount) := number keys
    if refinedCount == count then
      break
    classes := refined
    count := refinedCount
  return (classes, count)

/-- How many events of how many states can end in more than one class. -/
def choices (graph : Graph) (classes : Array Nat) : Nat :=
  ((Array.range graph.states.size).map fun index =>
      ((graph.edges[index]!).filter fun (_, targets) =>
          (sortedDistinct (targets.map (classes[·]!))).length > 1).length).sum

/--
The classes the engine must be able to reach: those at the end of a path on which every event has
one outcome. A class behind a choice may be one the engine's dispatcher never picks.
-/
def certain (graph : Graph) (classes : Array Nat) (count : Nat) : Array Bool := Id.run do
  let mut reached := (Array.replicate count false).set! 0 true
  for _ in [0:count] do
    for index in [0:graph.states.size] do
      if reached[classes[index]!]! then
        for (_, targets) in graph.edges[index]! do
          match sortedDistinct (targets.map (classes[·]!)) with
          | [only] => reached := reached.set! only true
          | _ => pure ()
  return reached

/-- A bounded world to check and print: its name, its design and its bounds. -/
structure World where
  name : String
  design : Design := {}
  bounds : Bounds
  /-- Whether `GroupWorld.kt` can run this world. One that can't is checked here and not printed. -/
  replayed : Bool := true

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
    { name := "a write that waits for requests", design := { wait := .limited }, bounds := {} },
    { name := "two queries and two writes that wait for requests",
      design := { wait := .limited }, bounds := { queries := 2, writes := 2 } },
    { name := "a save and a write that wait for requests",
      design := { wait := .limited }, bounds := { queries := 2, saves := 1 } },
    { name := "a request that waits for another query behind a waiting write"
      design := { wait := .limited }
      bounds := { queries := 2, needs := true }
      replayed := false } ]

def World.header (world : World) : String :=
  let b := world.bounds
  s!"queries={b.queries} refreshes={b.refreshes} writes={b.writes} saves={b.saves} " ++
    s!"failures={b.failures} waits={decide (world.design.wait != .none)}"

/-- Counts the states of a graph that pass `check`. -/
def Graph.count (graph : Graph) (check : State → Bool) : Nat :=
  (graph.states.filter check).size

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
    ("a row is marked stale", fun s => s.queries.any fun query => (query.row.map (·.stale)).getD false),
    ("a failed write left a row fresh",
      fun s => s.writes.any (!·.ok) && !s.pending &&
        s.queries.any fun query => !(query.row.map (·.stale)).getD true) ]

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
  for world in worlds.filter (·.replayed) do
    let graph ← explore world.design world.bounds
    let (classes, count) := classify graph
    let reached := certain graph classes count
    lines := lines.push s!"world || {world.name} || {world.header}"
    let mut printed := 0
    for index in [0:graph.states.size] do
      if classes[index]! == printed then
        let mark := if reached[printed]! then "!" else "?"
        lines := lines.push
          s!"state || {printed} || {mark} || {observe graph.states[index]!} || {edgeText graph classes index}"
        printed := printed + 1
    total := total + count
    counts := (counts.zip covers).map fun (soFar, (_, check)) => soFar + graph.count check
    choiceCount := choiceCount + choices graph classes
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
  match explore world.design world.bounds with
  | .error reason => { ok := false, line := s!"query group, {world.name}: {reason}" }
  | .ok graph =>
    let (classes, count) := classify graph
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
  found : Design → Bounds → Graph → Bool

def atRestWrong (_ : Design) (_ : Bounds) (graph : Graph) : Bool :=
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
        s.queries.any fun query => (query.row.map fun row => decide (row.count > s.server.count)).getD false },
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
  match explore variant.design variant.bounds, explore variant.kept variant.bounds with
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
