-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import Std.Data.HashMap

/-!
# Every state of a bounded model

A model of an engine part has states, and events that lead from one state to others. `explore`
follows every event from every state it finds and returns a `Graph`: the states, and for each
state and event the states that event can end in. An event can end in more than one state when
the engine's dispatcher or its threads decide what runs first.

Two things use a graph. A model's findings check a rule on every state. And `worldLines` prints
the graph for a Kotlin test that takes the same events on the real engine and checks, after each
one, that the engine shows what one of the model's states shows.

The printed graph keeps only what a test can tell apart. `classify` merges states that show the
same text now and after any events.

`σ` (sigma) stands for the model's state type, so each function here works for any model.
`[BEq σ] [Hashable σ]` asks for equality and a hash on it, which `Std.HashMap` needs for its keys.
-/

namespace DataCore

/-- The states a bounded world can rest in, and where each event leads from each. -/
structure Graph (σ : Type) where
  states : Array σ
  /-- For each state, the name of each event it offers and the states that event can end in. -/
  edges : Array (List (String × List Nat))
  /-- Whether every state passed on the way, between inner steps too, was sound. -/
  sound : Bool

/-- What one event does from a state: its name, where it can end, and whether the way was sound. -/
abbrev Move (σ : Type) := String × List σ × Bool

/--
Builds the graph from `first`. `moves` gives the events of a state, or the reason it can't. Each
state gets a number the first time it appears. `Except String` is a result that is either a graph
or the reason there is none.
-/
def explore {σ : Type} [BEq σ] [Hashable σ] [Inhabited σ] (first : σ) (sound : σ → Bool)
    (moves : σ → Except String (List (Move σ))) (limit : Nat := 200000) :
    Except String (Graph σ) := do
  let mut ids : Std.HashMap σ Nat := ({} : Std.HashMap σ Nat).insert first 0
  let mut states : Array σ := #[first]
  let mut edges : Array (List (String × List Nat)) := #[]
  let mut allSound := sound first
  let mut next := 0
  while next < states.size do
    if states.size > limit then
      throw s!"more than {limit} states"
    let mut out : List (String × List Nat) := []
    for (name, targets, kept) in ← moves states[next]! do
      allSound := allSound && kept
      let mut targetIds : List Nat := []
      for target in targets do
        match ids[target]? with
        | some id => targetIds := targetIds ++ [id]
        | none =>
          let id := states.size
          ids := ids.insert target id
          targetIds := targetIds ++ [id]
          states := states.push target
      out := out ++ [(name, targetIds)]
    edges := edges.push out
    next := next + 1
  return { states, edges, sound := allSound }

/-- Counts the states of a graph that pass `check`. -/
def Graph.count {σ : Type} (graph : Graph σ) (check : σ → Bool) : Nat :=
  (graph.states.filter check).size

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
def edgeText {σ : Type} (graph : Graph σ) (classes : Array Nat) (index : Nat) : String :=
  match graph.edges[index]! with
  | [] => "-"
  | edges =>
    ",".intercalate
      (edges.map fun (name, targets) =>
        s!"{name}>" ++ "/".intercalate ((sortedDistinct (targets.map (classes[·]!))).map toString))

/--
Sorts the states into classes that no test can tell apart: two states share a class when they show
the same `observe` text and each event leads both to the same classes. It starts from the text
alone and splits classes until nothing changes. Class 0 holds the first state.
-/
def classify {σ : Type} (graph : Graph σ) (observe : σ → String) : Array Nat × Nat := Id.run do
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

/-- How many events, over all states, can end in more than one class. -/
def choices {σ : Type} (graph : Graph σ) (classes : Array Nat) : Nat :=
  ((Array.range graph.states.size).map fun index =>
      ((graph.edges[index]!).filter fun (_, targets) =>
          (sortedDistinct (targets.map (classes[·]!))).length > 1).length).sum

/--
The classes the engine must be able to reach: those at the end of a path on which every event has
one outcome. A class behind a choice may be one the engine's dispatcher never picks.
-/
def certain {σ : Type} (graph : Graph σ) (classes : Array Nat) (count : Nat) : Array Bool :=
  Id.run do
    let mut reached := (Array.replicate count false).set! 0 true
    for _ in [0:count] do
      for index in [0:graph.states.size] do
        if reached[classes[index]!]! then
          for (_, targets) in graph.edges[index]! do
            match sortedDistinct (targets.map (classes[·]!)) with
            | [only] => reached := reached.set! only true
            | _ => pure ()
    return reached

/--
The lines of one world for a Kotlin model test, with how many classes it has and how many of its
events have more than one outcome. A `world` line starts a graph. A `state` line gives a class
its number, `!` when the engine must reach it or `?` when it lies behind a choice, the text a test
sees there, and each event with the classes it can lead to.
-/
def worldLines {σ : Type} [Inhabited σ] (name header : String) (graph : Graph σ)
    (observe : σ → String) : Array String × Nat × Nat := Id.run do
  let (classes, count) := classify graph observe
  let reached := certain graph classes count
  let mut lines : Array String := #[s!"world || {name} || {header}"]
  let mut printed := 0
  for index in [0:graph.states.size] do
    if classes[index]! == printed then
      let mark := if reached[printed]! then "!" else "?"
      lines := lines.push
        s!"state || {printed} || {mark} || {observe graph.states[index]!} || {edgeText graph classes index}"
      printed := printed + 1
  return (lines, count, choices graph classes)

end DataCore
