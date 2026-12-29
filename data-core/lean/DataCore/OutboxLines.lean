-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Lists

/-!
# A model of an outbox's lines

`RealOutbox.kt` sends its entries line by line. Entries on one line send one at a time, in the
order they were enqueued. An entry can supersede the waiting entry before it on its line, and a
reject key lets one entry in at a time. This file describes those rules as a state machine: a
`State`, and the `Event`s a test can cause.

Each event is a call, or a gate that a test opens, and the Kotlin `OutboxWorld` has a step of the
same name for each. The world holds every insert before it stores its row and every send before
it's delivered. It also holds the first head read of a line after one of its sends, with what that
read found, so the rows can change while the drain still acts on the old read.

Between two gates the engine runs on by itself, and here each event has one outcome, so `fire`
returns the one next state. The query group's model needs several outcomes per event, since two of
its parts can race for a lock. Here nothing that can run at the same moment touches the same row.

What the model leaves out: sends that fail, retries and backoff, entries on the default line,
`OutboxOrdering.Concurrent`, replies, an entry with both a reject key and a line it shares with
superseding entries, a restart while an insert is in flight, and a caller's discard of an entry
from an owner that stopped.

It also has one way to start a drain where the engine has two. Here a row's own enqueue starts the
drain of its line. The engine's watcher starts one too when it sees a line's head change, which
matters when the store throws, when another writer inserts a row, and when an insert has stored
its row and hasn't returned yet. None of those happens in this model, so it can't tell an engine
that lost one of the two ways from one that has both.
-/

namespace DataCore.OutboxLines

/-! ## A world's entries and the design -/

/-- One entry a schedule may enqueue. -/
structure Spec where
  /-- The line it queues on. `OutboxWorld.kt` gives line 2 the key `k2`. -/
  line : Nat := 0
  /-- `OutboxOrdering.Supersede` when true, else `OutboxOrdering.Keyed`. -/
  supersedes : Bool := false
  /-- Its reject key, or `none` for an entry without one. -/
  rejectKey : Option Nat := none
  deriving DecidableEq, Repr, Hashable, Inhabited

/-- The choices of the design. The defaults are the engine's, and each `false` is a design that was dropped. -/
structure Design where
  /--
  A drain that finds no row on its line forgets the line's superseding entry only when that entry
  is still the one it saw before it read. When false, it forgets whatever entry the line has.
  -/
  keepsNewerEntry : Bool := true
  /--
  A call holds its reject key from the moment it's made. When false, only a stored row holds the
  key, so a second call gets in while the first one's insert is still on its way.
  -/
  runnerHoldsRejectKey : Bool := true
  /-- A drain sends a row only if the row still has the status it read. -/
  claimChecksStatus : Bool := true

/-- How much a world may do in one schedule. -/
structure Bounds where
  /-- The entries, enqueued in this order. -/
  entries : List Spec
  /-- How many waiting entries the caller may discard. -/
  discards : Nat := 0
  /-- How many times the network may drop. -/
  drops : Nat := 0
  /-- How many times the owner may stop and a new one start over the same rows. -/
  restarts : Nat := 0
  /-- Whether the network is up at the start. -/
  online : Bool := true

/-- An entry on line 0 that waits behind the ones before it. -/
def keyed : Spec := {}

/-- An entry on line 0 that supersedes a waiting one before it. -/
def superseding : Spec := { supersedes := true }

/-- An entry on `line` with the reject key 0. -/
def rejecting (line : Nat) : Spec := { line := line, rejectKey := some 0 }

def specOf (b : Bounds) (entry : Nat) : Spec :=
  b.entries.getD entry {}

/-- How many lines the entries use. Lines count from 0. -/
def lineCount (b : Bounds) : Nat :=
  (b.entries.map (·.line + 1)).foldl max 0

/-! ## State -/

/-- A stored row's status. A `queued` or `sending` row still waits to be sent. -/
inductive Status where
  | queued
  | sending
  | sent
  | discarded
  deriving DecidableEq, Repr, Hashable

def Status.waits : Status → Bool
  | .queued | .sending => true
  | _ => false

/-- How far an entry's `enqueue` call has come. -/
inductive Call where
  | notCalled
  /-- Behind an earlier call on the same line, which hasn't finished. -/
  | waitsForLane
  /-- Applied, and parked before its insert stores the row. -/
  | atInsert
  | finished
  | rejected
  deriving DecidableEq, Repr, Hashable

def Call.inFlight : Call → Bool
  | .waitsForLane | .atInsert => true
  | _ => false

/-- What a handle shows. `none` is an entry that wasn't enqueued yet. -/
inductive Handle where
  | none
  | pending
  | succeeded
  | failed
  | cancelled
  deriving DecidableEq, Repr, Hashable

/-- One entry: its call, its row, what happened to it, and its two handles. -/
structure Slot where
  call : Call := .notCalled
  /-- The row's status, or `none` while no row is stored. -/
  status : Option Status := none
  applied : Nat := 0
  /-- How many sends started. A send that a restart cut off counts. -/
  attempts : Nat := 0
  delivered : Nat := 0
  reverted : Nat := 0
  /-- `OutboxOperation.stored`. -/
  stored : Handle := .none
  /-- The operation itself, which follows the send. -/
  handle : Handle := .none
  /-- The owner it was enqueued under, counted from 0. -/
  owner : Nat := 0
  callerDiscarded : Bool := false
  /-- Set when a stored row rejected the call. A call in flight rejects one without it. -/
  rejectedByRow : Bool := false
  deriving DecidableEq, Repr, Hashable, Inhabited

/-- Where a line's drain is. -/
inductive Drain where
  | idle
  /-- Its send of this entry is in flight. -/
  | sending (entry : Nat)
  /--
  Parked with a head it read: the entry and status it found, or `none` for an empty line. `seen`
  is the line's superseding entry from just before the read.
  -/
  | atHead (seen : Option Nat) (read : Option (Nat × Status))
  deriving DecidableEq, Repr, Hashable

/-- One line of the outbox. -/
structure Line where
  drain : Drain := .idle
  /-- The waiting entry a newer one may supersede (`RealOutbox.superseding`). Kept in memory. -/
  map : Option Nat := none
  /-- Whether the next head read parks. `OutboxWorld.kt` sets it as a send is delivered. -/
  armed : Bool := false
  /-- Whether another drain run was asked for while this one runs. It starts when this one ends. -/
  requested : Bool := false
  /-- Whether a drain stopped for the network, so a reconnect starts one (`offlineKeys`). -/
  stopped : Bool := false
  deriving DecidableEq, Repr, Hashable, Inhabited

structure State where
  online : Bool
  slots : List Slot
  lines : List Line
  /-- How many owners stopped. -/
  owner : Nat := 0
  discards : Nat := 0
  drops : Nat := 0
  /-- Each entry's first send, in the order they started. -/
  firstAttempts : List Nat := []
  /-- Whether a send started while the network was down. -/
  sentOffline : Bool := false
  deriving DecidableEq, Repr, Hashable, Inhabited

def start (b : Bounds) : State :=
  { online := b.online
    slots := b.entries.map fun _ => {}
    lines := (List.range (lineCount b)).map fun _ => {} }

def State.slotOf (s : State) (entry : Nat) : Slot :=
  s.slots.getD entry {}

def State.lineOf (s : State) (line : Nat) : Line :=
  s.lines.getD line {}

def State.setSlot (s : State) (entry : Nat) (f : Slot → Slot) : State :=
  { s with slots := update f entry s.slots }

def State.setLine (s : State) (line : Nat) (f : Line → Line) : State :=
  { s with lines := update f line s.lines }

/-- Whether the row of `entry` still waits to be sent. -/
def State.waits (s : State) (entry : Nat) : Bool :=
  match (s.slotOf entry).status with
  | some status => status.waits
  | none => false

/--
A line's head: its first entry whose row still waits, with that row's status. Entries on a line
are stored in the order of their numbers, since their calls run one at a time.
-/
def headOf (b : Bounds) (s : State) (line : Nat) : Option (Nat × Status) :=
  (indexed s.slots 0).findSome? fun (entry, slot) =>
    match slot.status with
    | some status =>
      if (specOf b entry).line == line && status.waits then some (entry, status) else none
    | none => none

/-! ## Drain of a line -/

/-- The drain marks the row as sending and starts its send, which parks. -/
def claim (line entry : Nat) (s : State) : State :=
  let first := (s.slotOf entry).attempts == 0
  let claimed :=
    s.setSlot entry fun slot =>
      { slot with
        status :=
          match slot.status with
          | some .queued => some .sending
          | other => other
        attempts := slot.attempts + 1 }
  let sending := claimed.setLine line fun l => { l with drain := .sending entry }
  { sending with
    firstAttempts := if first then s.firstAttempts ++ [entry] else s.firstAttempts
    sentOffline := s.sentOffline || !s.online }

/--
What a drain does with a head it read. `again` starts its loop over.

On an empty line the run ends. It forgets the line's superseding entry if that is still the one
it saw before the read: an entry put in the map later was stored after the read, so it may still
wait. A run that was asked for meanwhile starts then.

A row is sent if the network is still up and the row still has the status that was read. A caller
or a newer entry may have discarded it while the read was held, and then the drain reads again.
-/
def afterRead (d : Design) (again : State → State) (line : Nat) (seen : Option Nat)
    (read : Option (Nat × Status)) (s : State) : State :=
  let l := s.lineOf line
  match read with
  | none =>
    let map := if d.keepsNewerEntry && l.map != seen then l.map else none
    let ended := s.setLine line fun l => { l with drain := .idle, map := map, requested := false }
    if l.requested then again ended else ended
  | some (entry, status) =>
    if !s.online then
      again s
    else if !d.claimChecksStatus || (s.slotOf entry).status == some status then
      claim line entry s
    else
      again s

/--
Runs a line's drain from the top of its loop until it parks or ends. It stops while the network
is down. Else it notes the line's superseding entry, reads the head, and parks with that read if
the test armed the line.

The first argument is fuel: it drops by one per pass, so Lean can see the function ends. A pass
either parks, ends, or reads again once, so `loopFuel` passes are more than a run takes.
-/
def drainLoop (d : Design) (b : Bounds) : Nat → Nat → State → State
  | 0, _, s => s
  | fuel + 1, line, s =>
    let l := s.lineOf line
    if !s.online then
      s.setLine line fun l => { l with drain := .idle, requested := false, stopped := true }
    else
      let read := headOf b s line
      if l.armed then
        s.setLine line fun l => { l with armed := false, drain := .atHead l.map read }
      else
        afterRead d (drainLoop d b fuel line) line l.map read s

def loopFuel : Nat := 8

/-- Asks for a drain run of a line: it starts now, or once the run in progress ends. -/
def kick (d : Design) (b : Bounds) (line : Nat) (s : State) : State :=
  match (s.lineOf line).drain with
  | .idle => drainLoop d b loopFuel line s
  | _ => s.setLine line fun l => { l with requested := true }

/-! ## Calls -/

/-- Whether the stored row of `entry` holds the reject key `key`. -/
def holdsKey (b : Bounds) (s : State) (key : Option Nat) (entry : Nat) : Bool :=
  key.isSome && (specOf b entry).rejectKey == key && s.waits entry

/--
An `enqueue` call takes its turn on its line. It reads the rows once, and is rejected when a row
that still waits holds its reject key. Else it applies its change and goes on to its insert.
-/
def startCommand (b : Bounds) (entry : Nat) (s : State) : State :=
  if (List.range s.slots.length).any (holdsKey b s (specOf b entry).rejectKey) then
    s.setSlot entry fun slot =>
      { slot with
        call := .rejected
        stored := .failed
        handle := .failed
        owner := s.owner
        rejectedByRow := true }
  else
    s.setSlot entry fun slot =>
      { slot with
        call := .atInsert
        applied := slot.applied + 1
        stored := .pending
        handle := .pending
        owner := s.owner }

/--
The calls that wait for `line` take their turn, first come first served. A call that is rejected
ends at once, so the one behind it starts too. `fuel` bounds the walk: each round ends one call.
-/
def startWaiting (b : Bounds) (line : Nat) : Nat → State → State
  | 0, s => s
  | fuel + 1, s =>
    let next :=
      (List.range s.slots.length).find? fun other =>
        (s.slotOf other).call == .waitsForLane && (specOf b other).line == line
    match next with
    | none => s
    | some other =>
      let started := startCommand b other s
      if (started.slotOf other).call == .rejected then
        startWaiting b line fuel started
      else
        started

/-- A newer entry discards `entry` if its row is still queued. A row whose send started stays. -/
def supersede (entry : Nat) (s : State) : State :=
  if (s.slotOf entry).status == some .queued then
    s.setSlot entry fun slot =>
      { slot with status := some .discarded, reverted := slot.reverted + 1, handle := .cancelled }
  else
    s

/-! ## Events -/

/-- What a test can cause. `OutboxWorld.kt` has a step of the same name for each. -/
inductive Event where
  /-- The caller enqueues the entry. Entries are enqueued in the order of their numbers. -/
  | enqueue (entry : Nat)
  /-- The entry's insert stores its row and returns. -/
  | insert (entry : Nat)
  /-- The entry's send in flight is delivered. -/
  | send (entry : Nat)
  /-- The caller discards the entry while its row is queued. -/
  | discard (entry : Nat)
  /-- The line's drain goes on with the head it read. -/
  | head (line : Nat)
  /-- The network drops. -/
  | drop
  /-- The network comes back. -/
  | reconnect
  /-- The owner stops and a new one starts over the same rows. -/
  | restart
  deriving DecidableEq, Repr, Hashable

def Event.name : Event → String
  | .enqueue entry => s!"enqueue{entry}"
  | .insert entry => s!"insert{entry}"
  | .send entry => s!"send{entry}"
  | .discard entry => s!"discard{entry}"
  | .head line => s!"head{line}"
  | .drop => "drop"
  | .reconnect => "reconnect"
  | .restart => "restart"

/--
Whether an event is the engine going on with a waiting entry. The others are the caller's: they
start new work, discard an entry, or take the network or the owner away. A caller's discard
doesn't count, or a line that never sends would pass while a discard is on offer.
-/
def Event.moves : Event → Bool
  | .insert _ | .send _ | .head _ | .reconnect => true
  | _ => false

/-- Every event of a world with these bounds, in the order `OutboxWorld.kt` declares its steps. -/
def events (b : Bounds) : List Event :=
  ((List.range b.entries.length).map fun entry =>
      [.enqueue entry, .insert entry, .send entry, .discard entry]).flatten ++
    (List.range (lineCount b)).map (.head ·) ++ [.drop, .reconnect, .restart]

/-- The state after `event`, or `none` when the event can't happen now. -/
def fire (d : Design) (b : Bounds) (s : State) : Event → Option State
  | .enqueue entry =>
    let called := (s.slots.filter (·.call != .notCalled)).length
    if called == entry && entry < s.slots.length then
      let spec := specOf b entry
      let others := List.range s.slots.length
      let inFlight := fun other => (s.slotOf other).call.inFlight
      if d.runnerHoldsRejectKey && spec.rejectKey.isSome &&
          others.any (fun other => inFlight other && (specOf b other).rejectKey == spec.rejectKey)
      then
        -- An earlier call with the key hasn't finished, so this one is turned away at once
        some
          (s.setSlot entry fun slot =>
            { slot with call := .rejected, stored := .failed, handle := .failed, owner := s.owner })
      else if others.any (fun other => inFlight other && (specOf b other).line == spec.line) then
        some
          (s.setSlot entry fun slot =>
            { slot with
              call := .waitsForLane, stored := .pending, handle := .pending, owner := s.owner })
      else
        some (startCommand b entry s)
    else
      none
  | .insert entry =>
    if (s.slotOf entry).call == .atInsert then
      let spec := specOf b entry
      let earlier := if spec.supersedes then (s.lineOf spec.line).map else none
      let stored :=
        s.setSlot entry fun slot =>
          { slot with call := .finished, status := some .queued, stored := .succeeded }
      -- A superseding entry becomes the one a newer entry may discard. Any other entry clears it.
      let mapped :=
        stored.setLine spec.line fun l =>
          { l with map := if spec.supersedes then some entry else none }
      let superseded :=
        match earlier with
        | some old => supersede old mapped
        | none => mapped
      -- The next call on the line takes its turn
      some (kick d b spec.line (startWaiting b spec.line s.slots.length superseded))
    else
      none
  | .send entry =>
    let line := (specOf b entry).line
    if (s.lineOf line).drain == .sending entry then
      let delivered :=
        s.setSlot entry fun slot =>
          { slot with
            delivered := slot.delivered + 1
            status := if slot.status == some .sending then some .sent else slot.status
            handle := if slot.handle == .pending then .succeeded else slot.handle }
      let armed := delivered.setLine line fun l => { l with armed := true }
      -- The same run goes back to the top of its loop
      some (drainLoop d b loopFuel line armed)
    else
      none
  | .discard entry =>
    let slot := s.slotOf entry
    if s.discards < b.discards && slot.call == .finished && slot.owner == s.owner &&
        slot.status == some .queued
    then
      let discarded :=
        s.setSlot entry fun slot =>
          { slot with
            status := some .discarded
            reverted := slot.reverted + 1
            handle := .cancelled
            callerDiscarded := true }
      some (kick d b (specOf b entry).line { discarded with discards := s.discards + 1 })
    else
      none
  | .head line =>
    match (s.lineOf line).drain with
    | .atHead seen read => some (afterRead d (drainLoop d b loopFuel line) line seen read s)
    | _ => none
  | .drop =>
    if s.online && s.drops < b.drops then
      some { s with online := false, drops := s.drops + 1 }
    else
      none
  | .reconnect =>
    if s.online then
      none
    else
      -- A line gets a run if one stopped for the network or a row waits on it
      some
        ((List.range s.lines.length).foldl
          (fun s line =>
            if (s.lineOf line).stopped || (headOf b s line).isSome then
              kick d b line (s.setLine line fun l => { l with stopped := false })
            else
              s)
          { s with online := true })
  | .restart =>
    if s.owner < b.restarts && s.slots.all (!·.call.inFlight) then
      -- The old owner's sends and held reads end, its handles are cancelled, and what it kept in
      -- memory is gone. A row that was sending stays so, and the new owner sends it again.
      let stopped :=
        { s with
          owner := s.owner + 1
          slots :=
            s.slots.map fun slot =>
              { slot with handle := if slot.handle == .pending then .cancelled else slot.handle }
          lines :=
            s.lines.map fun l =>
              { l with drain := .idle, map := none, requested := false, stopped := false } }
      if stopped.online then
        some
          ((List.range s.lines.length).foldl
            (fun s line => if (headOf b s line).isSome then kick d b line s else s)
            stopped)
      else
        some stopped
    else
      none

/-- The events a state offers, in the order of `events`. -/
def enabled (d : Design) (b : Bounds) (s : State) : List Event :=
  (events b).filter fun event => (fire d b s event).isSome

/-! ## What a test sees -/

def statusLetter : Option Status → String
  | none => "-"
  | some .queued => "q"
  | some .sending => "s"
  | some .sent => "t"
  | some .discarded => "d"

def Handle.letter : Handle → String
  | .none => "-"
  | .pending => "p"
  | .succeeded => "s"
  | .failed => "f"
  | .cancelled => "c"

/--
The text `OutboxWorld.observe` builds from the engine: the network, how many lines hold a
superseding entry, then for each entry its row's status, how often it was applied, attempted,
delivered and reverted, and its two handles.
-/
def observe (s : State) : String :=
  let network := if s.online then "up" else "down"
  let held := (s.lines.filter (·.map.isSome)).length
  let slots :=
    (indexed s.slots 0).map fun (entry, slot) =>
      s!" e{entry}={statusLetter slot.status}{slot.applied}{slot.attempts}{slot.delivered}" ++
        s!"{slot.reverted}{slot.stored.letter}{slot.handle.letter}"
  s!"{network} map={held}" ++ String.join slots

/-! ## What must hold -/

/-- The entries on a line, in the order of their numbers. -/
def onLine (b : Bounds) (line : Nat) : List Nat :=
  (List.range b.entries.length).filter fun entry => (specOf b entry).line == line

/--
Whether a newer entry on the line superseded `entry` by the rules: both supersede, and the newer
one is the next entry on the line and is stored.
-/
def supersededByNext (b : Bounds) (s : State) (entry : Nat) : Bool :=
  match (onLine b (specOf b entry).line).find? (· > entry) with
  | some next =>
    (specOf b entry).supersedes && (specOf b next).supersedes && (s.slotOf next).status.isSome
  | none => false

/--
Whether a superseding entry still waits right before a stored superseding entry on its line, when
one owner enqueued both. The newer one should have discarded it.
-/
def State.supersededStillWaits (b : Bounds) (s : State) : Bool :=
  (List.range s.lines.length).any fun line =>
    let here := onLine b line
    (here.zip here.tail).any fun (earlier, later) =>
      (specOf b earlier).supersedes && (specOf b later).supersedes &&
        (s.slotOf earlier).owner == (s.slotOf later).owner && (s.slotOf later).status.isSome &&
        (s.slotOf earlier).status == some .queued

/-- Whether two rows that still wait hold one reject key. -/
def State.twoHolders (b : Bounds) (s : State) : Bool :=
  let entries := List.range s.slots.length
  entries.any fun entry =>
    match (specOf b entry).rejectKey with
    | none => false
    | key => (entries.filter (holdsKey b s key)).length > 1

/-- Whether an entry was delivered or reverted more than once in all. -/
def State.endsTwice (s : State) : Bool :=
  s.slots.any fun slot => slot.delivered + slot.reverted > 1

/--
What must hold in every state:

* An entry is applied once at most, and delivered or reverted once at most, never both.
* No send starts while the network is down.
* A line first sends its entries in the order they were enqueued.
* A superseding entry that is stored leaves no queued superseding entry right before it on its
  line, when one owner enqueued both.
* Only the caller or the next entry on its line discards an entry.
* At most one row that still waits holds a reject key.
-/
def State.sound (b : Bounds) (s : State) : Bool :=
  let entries := List.range s.slots.length
  let slot := s.slotOf
  s.slots.all (fun slot => slot.applied ≤ 1) && !s.endsTwice && !s.sentOffline &&
    (List.range s.lines.length).all (fun line =>
      ascending (s.firstAttempts.filter fun entry => (specOf b entry).line == line)) &&
    !s.supersededStillWaits b &&
    entries.all (fun entry =>
      (slot entry).status != some .discarded || (slot entry).callerDiscarded ||
        supersededByNext b s entry) &&
    !s.twoHolders b

/-- Whether some row still waits to be sent. -/
def State.waiting (s : State) : Bool :=
  (List.range s.slots.length).any s.waits

/-- Whether a row waits and no event would move it. -/
def stuck (d : Design) (b : Bounds) (s : State) : Bool :=
  s.waiting && !(enabled d b s).any Event.moves

/--
What must hold once no event is left: every entry was rejected or ended delivered or reverted,
and no line holds a superseding entry.
-/
def State.rightAtRest (s : State) : Bool :=
  s.slots.all (fun slot =>
    if slot.call == .rejected then
      slot.applied == 0 && slot.status.isNone
    else
      slot.delivered + slot.reverted == 1) &&
    s.lines.all (·.map.isNone)

/-- The whole check of one state. -/
def restful (d : Design) (b : Bounds) (s : State) : Bool :=
  s.sound b && !stuck d b s && (!(enabled d b s).isEmpty || s.rightAtRest)

/-! ## Schedules -/

/-- The state after the events of a schedule, in order, or `none` when one of them can't happen. -/
def after (d : Design) (b : Bounds) : List Event → State → Option State
  | [], s => some s
  | event :: rest, s =>
    match fire d b s event with
    | some next => after d b rest next
    | none => none

/-- Whether a schedule runs and ends in a state that passes `check`. -/
def leads (d : Design) (b : Bounds) (schedule : List Event) (check : State → Bool) : Bool :=
  match after d b schedule (start b) with
  | some s => check s
  | none => false

end DataCore.OutboxLines
