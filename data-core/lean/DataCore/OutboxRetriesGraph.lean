-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Finding
import DataCore.OutboxRetries
import DataCore.Search

/-!
# Every state of a bounded outbox with failing sends

`graphOf` follows every event from every state the model can reach, within some `Bounds`, with
`explore` from `Search.lean`.

* `retriesFindings` checks the model's rules on every state, so the rules are known to agree with
  each other. It also checks that each behavior the owner ruled out breaks the rule it should.
  `lake exe check-models` prints them.
* `retriesFile` prints the graphs for the Kotlin test `OutboxRetriesModelTest`, which runs the same
  events on the real engine. After each event the engine must show what the model shows: the same
  `observe` text and the same events on offer.

These are compiled searches. Their result is the program's word about the worlds in `worlds`, and
it says nothing about larger ones.
-/

namespace DataCore.OutboxRetries

/-- The events of a state, each with its one outcome, for `explore`. -/
def moves (d : Design) (b : Bounds) (s : State) : Except String (List (Move State)) :=
  .ok
    ((events b).filterMap fun event =>
      (fire d b s event).map fun next => (event.name, [next], next.sound b))

/-- Every state a world can reach. -/
def graphOf (d : Design) (b : Bounds) : Except String (Graph State) :=
  explore (start b) (State.sound b) (moves d b)

/-- A bounded world to check and print: its name and its bounds. -/
structure World where
  name : String
  bounds : Bounds

/-- The worlds the Kotlin test replays. Each is small enough to list every state. -/
def worlds : List World :=
  [ { name := "one entry that fails twice with two network drops"
      bounds := { entries := [plain], fails := 2, drops := 2 } },
    { name := "one entry that runs out of attempts or is rejected"
      bounds := { entries := [plain], maxAttempts := 2, fails := 2, rejects := 1 } },
    { name := "two entries on one line with a backoff, a failed entry and a network drop"
      bounds := { entries := [plain, plain], maxAttempts := 2, fails := 2, rejects := 1, drops := 1 } },
    { name := "two lines that back off side by side with a short tick"
      bounds := { entries := [plain, { line := 1 }], fails := 2, tick := 5 } },
    { name := "a wait that the policy's cap cuts short"
      bounds := { entries := [plain], maxDelay := some 4, fails := 2, drops := 1 } },
    { name := "two entries with retries that end a wait"
      bounds := { entries := [plain, plain], fails := 2, drops := 1, retriesOfWaits := 2 } },
    { name := "two entries with discards while they wait, after they failed and in flight"
      bounds :=
        { entries := [plain, plain]
          fails := 1, rejects := 1, discards := 2, discardsInFlight := 1 } },
    { name := "three entries with one reject key on three lines"
      bounds :=
        { entries := [rejecting 0, rejecting 1, rejecting 2]
          fails := 1, rejects := 1, discards := 1 } },
    { name := "three superseding entries with a backoff, a failed entry and a discard"
      bounds :=
        { entries := [superseding, superseding, superseding]
          fails := 1, rejects := 1, discards := 1 } },
    { name := "two entries with retries of failed ones and a discard"
      bounds :=
        { entries := [plain, plain]
          fails := 1, rejects := 2, retriesOfFailed := 2, discards := 1 } },
    { name := "two entries with sends that fail while the network is down"
      bounds :=
        { entries := [plain, plain]
          maxAttempts := 2, fails := 1, drops := 2, offlineFails := 2 } },
    { name := "three entries with a retry of a failed one and a network drop"
      bounds :=
        { entries := [plain, plain, plain]
          rejects := 1, drops := 1, retriesOfFailed := 1 } },
    { name := "two superseding entries with a retry of a failed one"
      bounds :=
        { entries := [superseding, superseding]
          fails := 1, rejects := 1, drops := 1, retriesOfFailed := 1 } } ]

def Spec.text (spec : Spec) : String :=
  let kind := if spec.supersedes then "s" else "k"
  let key :=
    match spec.rejectKey with
    | some key => s!"r{key}"
    | none => ""
  s!"{spec.line}{kind}{key}"

/-- A world's bounds in the words `RetryConfig.toString` uses. -/
def World.header (world : World) : String :=
  let b := world.bounds
  let cap :=
    match b.maxDelay with
    | some cap => toString cap
    | none => "-"
  s!"entries={",".intercalate (b.entries.map Spec.text)} maxAttempts={b.maxAttempts} " ++
    s!"delay={b.delay} maxDelay={cap} tick={b.tick} fails={b.fails} rejects={b.rejects} " ++
    s!"drops={b.drops} offlineFails={b.offlineFails} retriesOfWaits={b.retriesOfWaits} " ++
    s!"retriesOfFailed={b.retriesOfFailed} discards={b.discards} " ++
    s!"discardsInFlight={b.discardsInFlight} online={b.online}"

/-- Whether some entry and its slot pass `check`. -/
def anyEntry (s : State) (check : Nat → Slot → Bool) : Bool :=
  (indexed s.slots 0).any fun (entry, slot) => check entry slot

/-- States the file must contain, by name, so the worlds are known to reach the cases that matter. -/
def covers : List (String × (Bounds → State → Bool)) :=
  [ ("an entry sits out a backoff", fun _ s => anyEntry s fun entry _ => s.waits entry),
    ("an entry sits out a backoff while the network is down", fun _ s =>
      !s.online && anyEntry s fun entry _ => s.waits entry),
    ("a deadline passed while the network was down", fun _ s =>
      !s.online && anyEntry s fun entry slot =>
        slot.stage == .queued && slot.wait.isSome && !s.waits entry),
    ("an entry sends again after a backoff", fun _ s =>
      anyEntry s fun _ slot => slot.stage == .sending && slot.attempts > 0),
    ("an entry ran out of attempts", fun _ s =>
      anyEntry s fun _ slot => slot.stage == .failed && slot.notes.ranOut),
    ("the server rejected an entry on its first send", fun b s =>
      anyEntry s fun _ slot =>
        slot.stage == .failed && slot.requests == 1 && decide (slot.attempts < b.maxAttempts)),
    ("an entry waits behind a backoff", fun b s =>
      anyEntry s fun entry _ =>
        s.waits entry &&
          (onLine b (specOf b entry).line).any fun other =>
            other > entry && (s.slotOf other).stage == .queued),
    ("an entry sends behind one that failed", fun b s =>
      anyEntry s fun entry slot =>
        slot.stage == .failed &&
          (onLine b (specOf b entry).line).any fun other =>
            other > entry && (s.slotOf other).stage == .sending),
    ("two lines sit out backoffs with different deadlines", fun _ s =>
      anyEntry s fun entry slot =>
        s.waits entry &&
          anyEntry s fun other later => s.waits other && later.wait != slot.wait),
    ("a wait is shorter than the policy asked for", fun b s =>
      anyEntry s fun entry slot =>
        s.waits entry &&
          match slot.wait with
          | some time => decide (time < s.now + b.delay) && s.now % b.delay == 0 && waitOf b < b.delay
          | none => false),
    ("a retry ended a wait", fun _ s =>
      anyEntry s fun _ slot => slot.handles.contains .unknown),
    ("an entry in a backoff was discarded", fun _ s =>
      anyEntry s fun _ slot => slot.notes.discardedInBackoff),
    ("a failed entry was discarded", fun _ s =>
      anyEntry s fun _ slot => slot.notes.discardedFailed),
    ("a discard of an entry in flight was refused", fun _ s =>
      anyEntry s fun _ slot => slot.stage == .sending && slot.notes.discardRefused),
    ("a failed entry's reject key turned a call away", fun _ s =>
      anyEntry s fun _ slot => slot.stage == .turnedAway && slot.notes.turnedAwayByFailed),
    ("a reject key was free again after a discard", fun b s =>
      anyEntry s fun entry slot =>
        slot.stage.pending &&
          anyEntry s fun other earlier =>
            other < entry && earlier.stage == .discarded &&
              (specOf b other).rejectKey.isSome &&
              (specOf b other).rejectKey == (specOf b entry).rejectKey),
    ("an entry in a backoff was superseded", fun _ s =>
      anyEntry s fun _ slot => slot.superseded && slot.notes.supersededInBackoff),
    ("a superseding entry arrived behind a failed one", fun b s =>
      anyEntry s fun entry slot =>
        (specOf b entry).supersedes && slot.stage.pending && slot.notes.arrivedBehindFailed),
    ("an entry in flight with a newer one behind it failed and sits out a backoff", fun _ s =>
      anyEntry s fun entry slot => slot.passedOver && s.waits entry),
    ("a superseding entry is held back for the open step", fun b s =>
      let called := (s.slots.filter (·.stage != .notCalled)).length
      called < s.slots.length &&
        match dropsOnEnqueue b s called with
        | some earlier => (s.slotOf earlier).passedOver
        | none => false),
    ("a superseding entry is held back behind one that was retried after it failed", fun b s =>
      let called := (s.slots.filter (·.stage != .notCalled)).length
      called < s.slots.length &&
        match dropsOnEnqueue b s called with
        | some earlier => (s.slotOf earlier).requeued
        | none => false),
    ("an entry was rejected while the network was down", fun _ s =>
      anyEntry s fun _ slot => slot.notes.rejectedOffline),
    ("a failed entry was retried while the network was down and sent first on its line", fun b s =>
      anyEntry s fun entry slot =>
        slot.notes.retriedOffline && slot.stage == .sending && slot.requests == 2 &&
          (onLine b (specOf b entry).line).any fun other =>
            other > entry && (s.slotOf other).stage == .queued),
    ("a retried entry goes ahead of a newer one that waited behind a send", fun b s =>
      anyEntry s fun entry slot =>
        slot.requeued && slot.stage == .sending &&
          ((onLine b (specOf b entry).line).filter fun other =>
            other > entry && (s.slotOf other).requests > 0).length == 1 &&
          (onLine b (specOf b entry).line).any fun other =>
            other > entry && (s.slotOf other).stage == .queued && (s.slotOf other).requests == 0),
    ("a handle with no named outcome has settled once nothing is left", fun b s =>
      (enabled {} b s).isEmpty && anyEntry s fun _ slot => slot.handles.contains .unknown),
    ("a send failed while the network was down and its entry counts nothing", fun _ s =>
      anyEntry s fun _ slot =>
        slot.failedOffline && slot.stage == .queued && slot.attempts == 0 && slot.wait.isNone),
    ("an entry sends again after a failure made offline", fun _ s =>
      anyEntry s fun _ slot => slot.failedOffline && slot.stage == .sending),
    ("a failed entry was retried and applied again", fun _ s =>
      anyEntry s fun _ slot => slot.stage.pending && slot.applied == 2),
    ("a retried entry failed again and was reverted again", fun _ s =>
      anyEntry s fun _ slot => slot.stage == .failed && slot.reverted == 2),
    ("a retried entry was sent", fun _ s =>
      anyEntry s fun _ slot => slot.stage == .sent && slot.applied == 2),
    ("a retried entry was discarded", fun _ s =>
      anyEntry s fun _ slot => slot.stage == .discarded && slot.applied == 2 && slot.reverted == 2),
    ("a retried entry waits behind a newer one in flight", fun b s =>
      anyEntry s fun entry slot =>
        slot.stage == .queued && slot.applied == 2 &&
          (onLine b (specOf b entry).line).any fun other =>
            other > entry && (s.slotOf other).stage == .sending) ]

/--
The file that `OutboxRetriesModelTest` replays, in the form `Search.lean` describes. Each event has
one outcome here, so every state is one the engine must reach.
-/
def retriesFile : Except String String := do
  let mut lines : Array String := #[]
  let mut counts : List Nat := covers.map fun _ => 0
  let mut total := 0
  for world in worlds do
    let graph ← graphOf {} world.bounds
    let (worldLines, count, _) := worldLines world.name world.header graph (observe world.bounds)
    lines := lines ++ worldLines
    total := total + count
    counts :=
      (counts.zip covers).map fun (soFar, (_, check)) => soFar + graph.count (check world.bounds)
  for (name, found) in (covers.map (·.1)).zip counts do
    if found == 0 then
      throw s!"no world reaches: {name}"
    lines := lines.push s!"cover || {name} || {found}"
  lines := lines.push s!"total || {total}"
  return "\n".intercalate lines.toList ++ "\n"

/-! ## Findings -/

/-- Checks the rules in one world: every state sound, none stuck, every rest right. -/
def worldFinding (world : World) : Finding :=
  match graphOf {} world.bounds with
  | .error reason => { ok := false, line := s!"outbox retries, {world.name}: {reason}" }
  | .ok graph =>
    let (_, count) := classify graph (observe world.bounds)
    let wrong := graph.count fun s => !restful {} world.bounds s
    let rests := graph.count fun s => (enabled {} world.bounds s).isEmpty
    { ok := graph.sound && wrong == 0 && rests > 0
      line :=
        s!"outbox retries, {world.name}: {graph.states.size} states ({count} a test can tell " ++
          s!"apart), {rests} at rest, {if graph.sound then 0 else 1} unsound, " ++
          s!"{wrong} wrong at rest or stuck" }

/--
The worlds with the step that `Bounds.takesTheOpenStep` describes. The Kotlin test doesn't replay
them, and the rules must still agree with each other there.
-/
def openWorlds : List World :=
  [ { name := "three superseding entries with the open step"
      bounds :=
        { entries := [superseding, superseding, superseding]
          fails := 2, rejects := 1, drops := 1, discards := 1, takesTheOpenStep := true } },
    { name := "three superseding entries with a retry of a failed one and the open step"
      bounds :=
        { entries := [superseding, superseding, superseding]
          fails := 1, rejects := 1, drops := 1, retriesOfFailed := 1
          takesTheOpenStep := true } } ]

/-- A behavior the owner ruled out, the world that shows it, and the one fault it must have. -/
structure Variant where
  name : String
  design : Design
  bounds : Bounds
  fault : String
  /-- Whether a state has the fault. -/
  found : Bounds → State → Bool

def variants : List Variant :=
  [ { name := "a send that fails offline counts like one that fails online"
      design := { offlineFailureIsFree := false }
      bounds := { entries := [plain], maxAttempts := 2, fails := 1, drops := 1, offlineFails := 1 }
      fault := "an entry that counts a failed send from while the network was down"
      found := fun _ s => s.slots.any Slot.countsOfflineFailure },
    { name := "a retry that requeues a failed entry without applying its change"
      design := { retryAppliesAgain := false }
      bounds := { entries := [plain], rejects := 1, retriesOfFailed := 1 }
      fault := "an entry that the server took while its change stays reverted"
      found := fun _ s => s.slots.any fun slot => slot.stage == .sent && slot.unbalanced } ]

/-- Checks that a ruled-out behavior has its fault, and that the rules in the same world don't. -/
def variantFinding (variant : Variant) : Finding :=
  match graphOf variant.design variant.bounds, graphOf {} variant.bounds with
  | .ok broken, .ok kept =>
    let found := broken.states.any (variant.found variant.bounds)
    let clean := !kept.states.any (variant.found variant.bounds)
    { ok := found && clean
      line :=
        s!"outbox retries, {variant.name}: {if found then "has" else "lacks"} {variant.fault}" ++
          (if clean then "" else ", and so do the rules") }
  | _, _ => { ok := false, line := s!"outbox retries, {variant.name}: the search didn't end" }

def retriesFindings : List Finding :=
  (worlds ++ openWorlds).map worldFinding ++ variants.map variantFinding

end DataCore.OutboxRetries
