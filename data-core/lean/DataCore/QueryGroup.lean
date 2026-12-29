-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Lists

/-!
# A model of the query group

`RealQueryGroup.kt` keeps a group's writes apart from the answers its queries store. This file
describes the same rules as a state machine: a `State`, the `Event`s a test can cause, and the
steps the engine then takes by itself.

The model has two kinds of step, and the difference matters for everything built on it.

* An `Event` is something outside the engine: a call like `refresh`, or a gate that a test opens,
  like the server answering. `fire` takes one. The Kotlin `GroupWorld` has a step of the same name
  for each.
* An inner step is one part of the engine moving on once it can, like a fetch taking the free lock.
  `internal` lists every inner step a state allows. When two parts can move, the engine's
  dispatcher or its threads choose which goes first, so the model follows every order. `settle`
  returns all the states the model can come to rest in.

So one event can have several outcomes. The engine may pick any of them, and every one of them
has to keep the rules below.

What the model leaves out: a fetch that gives up after 10 runs, checks, failed requests, saves
that fail or cancel themselves, and a query without stored data. A query takes one refresh at a
time unless a world sets `Bounds.shares`. Then a second refresh shares the request in flight or
replaces it, as `RealQueryGroup.canShare` decides. `QueryFetch.lean` has the rest of a query's
sharing rules, for a query without a group.
-/

namespace DataCore.QueryGroup

/-! ## State -/

/-- What the server holds: a count of completions, and a version that every change raises. -/
structure Server where
  count : Nat := 0
  version : Nat := 0
  deriving DecidableEq, Repr, Hashable

/-- The server after one more completion. -/
def Server.complete (server : Server) : Server :=
  { count := server.count + 1, version := server.version + 1 }

/-- A query's stored value: the count, the server version it came from, and the stale mark. -/
structure Row where
  count : Nat
  version : Nat
  stale : Bool
  deriving DecidableEq, Repr, Hashable

/-- How long a write or a save waits for the requests in flight (`waitForFetches`). -/
inductive Wait where
  /-- Zero, the default. -/
  | none
  /-- A positive limit. The `timeout` event is that limit running out. -/
  | limited
  /-- No limit. The engine refuses this value, and `QueryGroupRegressions.lean` shows why. -/
  | unlimited
  deriving DecidableEq, Repr

/-- When a save takes its turn among the group's writes. -/
inductive SaveOrder where
  /-- The engine's rule: after the writes called before it. -/
  | afterEarlierWrites
  /-- As soon as the lock is free, which can be before a write called ahead of it. -/
  | atItsTurn
  /-- It takes a place on the writes' line at its call, so later fetches and writes wait for it. -/
  | reservesPlace
  deriving DecidableEq, Repr

/--
The choices the engine made, each of which a broken variant switches. A field with `:=` has a
default, so `{}` is the engine's design and `{ checksGeneration := false }` changes one choice.
-/
structure Design where
  /-- A fetch drops an answer when a write or a save started during its request. -/
  checksGeneration : Bool := true
  /--
  A fetch holds the lock while it stores its answer. When false it takes the lock only for the
  generation check and gives it back before the store call.
  -/
  storesUnderLock : Bool := true
  saveOrder : SaveOrder := .afterEarlierWrites
  wait : Wait := .none
  /-- A fetch sends a request only once the writes called before it have settled. -/
  fetchWaitsForWrites : Bool := true
  /--
  A refresh shares a request in flight only when no write is pending. When false it shares any
  request sent since the newest write started, also while a write waits behind that request.
  -/
  sharingChecksWrites : Bool := true

/-- How much a schedule may do. The Kotlin `GroupConfig` has the same fields. -/
structure Bounds where
  queries : Nat := 1
  /-- How many times each query may refresh. -/
  refreshes : Nat := 1
  writes : Nat := 1
  /-- How many saves the queries may make between them. -/
  saves : Nat := 0
  /-- How many writes may fail after their server call. -/
  failures : Nat := 0
  /--
  When true, the request of query 1 reads the server only once query 0 has no command left, like
  a page whose request waits for another page's data.
  -/
  needs : Bool := false
  /--
  When true, a query may refresh again while its request is in flight. A world with this set has
  one query, no saves and no failing writes, so the query's line holds one fetch at most.
  -/
  shares : Bool := false

/-- Who can hold the lock: a write, or the command at the head of a query's line. -/
inductive User where
  | write (index : Nat)
  | query (index : Nat)
  deriving DecidableEq, Repr, Hashable

/-- A request in flight: its query, and which of the query's requests it is. -/
abbrev Run := Nat × Nat

/-- Where a write is. The engine's code for each phase is in `RealQueryGroup.write` and `change`. -/
inductive WritePhase where
  /-- Waits for the writes ahead of it on the line. -/
  | queued
  /-- Waits for the lock to read which requests are in flight. -/
  | wantsRuns
  /-- Waits for those requests to end, or for the limit. -/
  | awaitsRuns (runs : List Run)
  /-- Waits for the lock to run its block. -/
  | wantsLock
  /-- In its block with the lock, before the server call. -/
  | atCommit
  /-- In its block with the lock, after the server call and before the row edit. -/
  | atEdit
  /-- Out of its block. The lock is free, but its command hasn't settled yet. -/
  | ending
  | settled
  deriving DecidableEq, Repr, Hashable

structure Write where
  phase : WritePhase := .queued
  /-- False once the block threw. -/
  ok : Bool := true
  /-- The server's version after this write's server call. -/
  version : Nat := 0
  /-- Set when this entry is a save's place on the line, in the `reservesPlace` design. -/
  placeOf : Option Nat := none
  deriving DecidableEq, Repr, Hashable

/-- A command on a query's line. A query runs them one at a time, in call order. -/
inductive Command where
  | fetch
  /-- A save, with how many entries the writes' line had at its call. -/
  | save (earlier : Nat)
  /-- The stale mark that a failed write asks for. -/
  | invalidate (ticket : Nat)
  deriving DecidableEq, Repr, Hashable

/--
Where the command at the head of a query's line is. `sentIn` is the group's generation when a
request was sent, and `started` is the query's ticket for it. The engine's code is
`RealQueryGroup.fetch`, and `RealDataQuery.saveOnce` for a save.
-/
inductive Phase where
  /-- The head command hasn't started, or the line is empty. -/
  | idle
  /-- A fetch waits for the writes called before this run, up to entry `upTo` of their line. -/
  | fetchWaitsWrites (upTo : Nat)
  /-- A fetch waits for the lock to note the generation. -/
  | fetchWantsSend
  /-- A request is sent and hasn't read the server. -/
  | fetchAtRead (sentIn started : Nat)
  /-- A request has read `answer` and hasn't returned it. -/
  | fetchAtAnswer (sentIn started : Nat) (answer : Server)
  /-- A fetch has its answer and waits for the lock. -/
  | fetchWantsStore (sentIn started : Nat) (answer : Server)
  /-- A fetch is in its store call. -/
  | fetchAtStore (sentIn started : Nat) (answer : Server) (stale : Bool)
  | saveWaitsWrites (upTo : Nat)
  | saveWantsRuns
  | saveAwaitsRuns (runs : List Run)
  | saveWantsLock
  /-- A save is in its block with the lock, before the server call. -/
  | saveAtCommit (started : Nat)
  /-- A save is in its block, after the server call and before it edits the other queries' rows. -/
  | saveAtEdit (started : Nat) (answer : Server)
  /-- A save is in the store call for its own answer, still with the lock. -/
  | saveAtStore (started : Nat) (answer : Server) (stale : Bool)
  deriving DecidableEq, Repr, Hashable

/-- The generation a request in flight was sent in. -/
def Phase.sentIn? : Phase → Option Nat
  | .fetchAtRead sentIn _ => some sentIn
  | .fetchAtAnswer sentIn _ _ => some sentIn
  | .fetchWantsStore sentIn _ _ => some sentIn
  | .fetchAtStore sentIn _ _ _ => some sentIn
  | _ => none

structure Query where
  row : Row := { count := 0, version := 0, stale := false }
  line : List Command := []
  phase : Phase := .idle
  /-- How many requests the query has sent. -/
  runs : Nat := 0
  /-- The query's ticket counter. Each request and each stale mark takes the next number. -/
  ticket : Nat := 0
  /-- The ticket of the newest stale mark asked for. -/
  lastInvalidation : Nat := 0
  /-- The ticket of the newest request whose answer was stored. -/
  lastWrite : Nat := 0
  /-- Refreshes called, and how many of them have settled. -/
  refreshes : Nat := 0
  refreshed : Nat := 0
  /-- The refreshes that got the handle of the refresh before them, by position. -/
  shared : List Nat := []
  saves : Nat := 0
  saved : Nat := 0
  /-- How many entries the writes' line had when the refresh in flight was called. -/
  floor : Nat := 0
  deriving DecidableEq, Repr, Hashable

structure State where
  server : Server := {}
  /-- Counts the writes and saves that have started. `RealQueryGroup.generation` is a new job each time. -/
  generation : Nat := 0
  holder : Option User := none
  /-- Who waits for the lock, first come first served, as a `Mutex` serves them. -/
  waiters : List User := []
  writes : List Write := []
  queries : List Query := []
  /-- Set when a request is sent before a write called ahead of its refresh has settled. -/
  earlyRequest : Bool := false
  /-- Set when a save reaches the server before a write called ahead of it has finished. -/
  earlySave : Bool := false
  /-- Set when a stale mark leaves a row alone, since a later request had stored its answer. -/
  markSkipped : Bool := false
  /-- Set when a refresh replaces the fetch of the one before it. -/
  replacedRequest : Bool := false
  deriving DecidableEq, Repr, Hashable, Inhabited

/-- The state before anything happens. -/
def start (bounds : Bounds) : State :=
  { queries := List.replicate bounds.queries {} }

/-! ## Reading a state -/

/-- Whether some refresh shared the fetch of the one before it. -/
def State.sharedRequest (s : State) : Bool :=
  s.queries.any (!·.shared.isEmpty)

/-- Whether the first `count` entries of the writes' line have settled. They settle in order. -/
def State.settledBefore (s : State) : Nat → Bool
  | 0 => true
  | last + 1 =>
    match s.writes[last]? with
    | some write => write.phase == .settled
    | none => true

/--
`RealQueryGroup.pendingWrites`: how many entries of the writes' line a fetch called now waits for,
or 0 when all of them have settled.
-/
def State.pendingWrites (s : State) : Nat :=
  if s.settledBefore s.writes.length then 0 else s.writes.length

/-- The requests that a write starting now would wait for: those sent in this generation. -/
def State.runsInFlight (s : State) : List Run :=
  (indexed s.queries 0).filterMap fun (index, query) =>
    if query.phase.sentIn? == some s.generation then some (index, query.runs) else none

/-- Whether a request has ended, by storing its answer or by dropping it. -/
def State.runDone (s : State) (run : Run) : Bool :=
  match s.queries[run.1]? with
  | some query => !(query.phase.sentIn?.isSome && query.runs == run.2)
  | none => true

/-- Whether the lock is free and `user` is next in line for it. -/
def State.granted (s : State) (user : User) : Bool :=
  s.holder.isNone && s.waiters.head? == some user

def State.enqueue (user : User) (s : State) : State :=
  { s with waiters := s.waiters ++ [user] }

def State.dequeue (s : State) : State :=
  { s with waiters := s.waiters.tail }

def State.release (user : User) (s : State) : State :=
  if s.holder == some user then { s with holder := none } else s

def State.setQuery (index : Nat) (f : Query → Query) (s : State) : State :=
  { s with queries := update f index s.queries }

def State.setPhase (index : Nat) (phase : Phase) (s : State) : State :=
  s.setQuery index fun query => { query with phase := phase }

def State.setWrite (index : Nat) (f : Write → Write) (s : State) : State :=
  { s with writes := update f index s.writes }

def State.setWritePhase (index : Nat) (phase : WritePhase) (s : State) : State :=
  s.setWrite index fun write => { write with phase := phase }

/-- The phase of the head command of query `index`. -/
def State.phaseOf (s : State) (index : Nat) : Option Phase :=
  (s.queries[index]?).map (·.phase)

/-- The position of the first write in `phase`. -/
def State.writeIn (s : State) (phase : WritePhase) : Option Nat :=
  ((indexed s.writes 0).find? fun (_, write) => write.phase == phase).map (·.1)

/-! ## Inner steps -/

/-- The one inner step write `index` can take now, if any. -/
def writeStep (d : Design) (s : State) (index : Nat) : Option State :=
  match s.writes[index]? with
  | none => none
  | some write =>
    if write.placeOf.isSome then
      -- A save's place takes no steps. The save settles it.
      none
    else
      match write.phase with
      | .queued =>
        if s.settledBefore index then
          let next := if d.wait == .none then WritePhase.wantsLock else WritePhase.wantsRuns
          some ((s.setWritePhase index next).enqueue (.write index))
        else
          none
      | .wantsRuns =>
        if s.granted (.write index) then
          some (s.dequeue.setWritePhase index (.awaitsRuns s.runsInFlight))
        else
          none
      | .awaitsRuns runs =>
        if runs.all s.runDone then
          some ((s.setWritePhase index .wantsLock).enqueue (.write index))
        else
          none
      | .wantsLock =>
        if s.granted (.write index) then
          some
            ({ s.dequeue with holder := some (.write index), generation := s.generation + 1 }
              |>.setWritePhase index .atCommit)
        else
          none
      | .ending => some (s.setWritePhase index .settled)
      | _ => none

/-- A fetch begins a run: it waits for the writes called so far, then for the lock. -/
def startRun (d : Design) (index : Nat) (s : State) : State :=
  if !d.fetchWaitsForWrites || s.pendingWrites == 0 then
    (s.setPhase index .fetchWantsSend).enqueue (.query index)
  else
    s.setPhase index (.fetchWaitsWrites s.pendingWrites)

/-- A save begins `RealQueryGroup.change`. -/
def startChange (d : Design) (index : Nat) (s : State) : State :=
  let next := if d.wait == .none then Phase.saveWantsLock else Phase.saveWantsRuns
  (s.setPhase index next).enqueue (.query index)

/-- The one inner step the head command of query `index` can take now, if any. -/
def queryStep (d : Design) (s : State) (index : Nat) : Option State :=
  match s.queries[index]? with
  | none => none
  | some query =>
    match query.phase with
    | .idle =>
      match query.line with
      | [] => none
      | .fetch :: _ => some (startRun d index s)
      | .save earlier :: _ =>
        if d.saveOrder != .atItsTurn && !s.settledBefore earlier then
          some (s.setPhase index (.saveWaitsWrites earlier))
        else
          some (startChange d index s)
      | .invalidate ticket :: rest =>
        -- The mark skips when a request with a later ticket has stored its answer
        let lands := decide (query.lastWrite < ticket)
        some
          { s.setQuery index fun query =>
              { query with
                line := rest
                row := if lands then { query.row with stale := true } else query.row } with
            markSkipped := s.markSkipped || !lands }
    | .fetchWaitsWrites upTo =>
      if s.settledBefore upTo then
        some ((s.setPhase index .fetchWantsSend).enqueue (.query index))
      else
        none
    | .fetchWantsSend =>
      if s.granted (.query index) then
        -- It notes the generation with the lock and gives the lock back before it sends
        some
          { s.dequeue.setQuery index fun query =>
              { query with
                runs := query.runs + 1
                ticket := query.ticket + 1
                phase := .fetchAtRead s.generation (query.ticket + 1) } with
            earlyRequest := s.earlyRequest || !s.settledBefore query.floor }
      else
        none
    | .fetchWantsStore sentIn started answer =>
      if s.granted (.query index) then
        if !d.checksGeneration || sentIn == s.generation then
          let stale := decide (query.lastInvalidation > started)
          let s := s.dequeue.setPhase index (.fetchAtStore sentIn started answer stale)
          some (if d.storesUnderLock then { s with holder := some (.query index) } else s)
        else
          -- A write or a save started during the request, so the answer is dropped
          some (startRun d index s.dequeue)
      else
        none
    | .saveWaitsWrites upTo =>
      if s.settledBefore upTo then some (startChange d index s) else none
    | .saveWantsRuns =>
      if s.granted (.query index) then
        some (s.dequeue.setPhase index (.saveAwaitsRuns s.runsInFlight))
      else
        none
    | .saveAwaitsRuns runs =>
      if runs.all s.runDone then
        some ((s.setPhase index .saveWantsLock).enqueue (.query index))
      else
        none
    | .saveWantsLock =>
      if s.granted (.query index) then
        some
          ({ s.dequeue with holder := some (.query index), generation := s.generation + 1 }
            |>.setQuery index fun query =>
              { query with ticket := query.ticket + 1, phase := .saveAtCommit (query.ticket + 1) })
      else
        none
    | _ => none

/-- Every inner step the state allows, one per part of the engine that can move. -/
def internal (d : Design) (s : State) : List State :=
  (List.range s.writes.length).filterMap (writeStep d s) ++
    (List.range s.queries.length).filterMap (queryStep d s)

/--
Every state the model can come to rest in from the states in `todo`, whatever order the inner
steps take. `fuel` bounds the work, so the function always ends, and the result is `none` when it
runs out. `seen` keeps `check` true only while every state on the way passes it.
-/
def settle (d : Design) (check : State → Bool) :
    Nat → List State → List State → Bool → Option (List State × Bool)
  | _, [], quiet, seen => some (quiet, seen)
  | 0, _ :: _, _, _ => none
  | fuel + 1, s :: todo, quiet, seen =>
    match internal d s with
    | [] => settle d check fuel todo (if quiet.contains s then quiet else quiet ++ [s]) (seen && check s)
    | next => settle d check fuel (next ++ todo) quiet (seen && check s)

/-! ## Events -/

/-- What a test can do. `GroupWorld.kt` has a step of the same name for each. -/
inductive Event where
  | refresh (query : Nat)
  /-- The request of a query reads the server. -/
  | read (query : Nat)
  /-- The request returns what it read. -/
  | answer (query : Nat)
  /-- The store call of a fetch or a save finishes. -/
  | store (query : Nat)
  | save (query : Nat)
  /-- The save's server call. -/
  | saveCommit (query : Nat)
  /-- The save edits the other queries' rows and returns its answer. -/
  | saveEdit (query : Nat)
  | write
  /-- The write's server call. -/
  | commit
  /-- The write edits every query's rows and returns. -/
  | edit
  /-- The write throws after its server call. -/
  | fail
  /-- The limit of a wait for requests runs out, at a moment when nothing holds the lock. -/
  | timeout
  deriving DecidableEq, Repr, Hashable

def Event.name : Event → String
  | .refresh query => s!"refresh{query}"
  | .read query => s!"read{query}"
  | .answer query => s!"answer{query}"
  | .store query => s!"store{query}"
  | .save query => s!"save{query}"
  | .saveCommit query => s!"saveCommit{query}"
  | .saveEdit query => s!"saveEdit{query}"
  | .write => "write"
  | .commit => "commit"
  | .edit => "edit"
  | .fail => "fail"
  | .timeout => "timeout"

/-- Whether an event starts new work. Every other event lets waiting work go on. -/
def Event.isStart : Event → Bool
  | .refresh _ | .save _ | .write => true
  | _ => false

/-- Every event of a world with these bounds, in the order `GroupWorld.kt` declares its steps. -/
def events (b : Bounds) : List Event :=
  ((List.range b.queries).map fun query =>
      [.refresh query, .read query, .answer query, .store query, .save query, .saveCommit query,
        .saveEdit query]).flatten ++
    [.write, .commit, .edit, .fail, .timeout]

/-- One more completion in every row for which `keep` is true. -/
def addCompletion (keep : Nat → Bool) (queries : List Query) : List Query :=
  (indexed queries 0).map fun (index, query) =>
    if keep index then
      { query with row := { query.row with count := query.row.count + 1 } }
    else
      query

/-- A failed write asks every query for a stale mark, which takes its turn on the query's line. -/
def invalidate (query : Query) : Query :=
  { query with
    ticket := query.ticket + 1
    lastInvalidation := query.ticket + 1
    line := query.line ++ [.invalidate (query.ticket + 1)] }

/-- A store call ends: the row holds the answer, and the command leaves its query's line. -/
def stored (started : Nat) (answer : Server) (stale : Bool) (query : Query) : Query :=
  { query with
    row := { count := answer.count, version := answer.version, stale := stale }
    lastWrite := max query.lastWrite started
    line := query.line.tail
    phase := .idle }

/-- Settles the first open place that the save of `query` holds on the writes' line. -/
def settlePlace (query : Nat) : List Write → List Write
  | [] => []
  | write :: rest =>
    if write.placeOf == some query && write.phase != .settled then
      { write with phase := .settled } :: rest
    else
      write :: settlePlace query rest

/--
A refresh of query `index` while its fetch is in flight, in a world with `Bounds.shares`.

`RealQueryGroup.canShare` lets it share that fetch when no write is pending and the fetch either
hasn't sent a request yet or sent its latest one since the newest write started. The refresh then
gets the same handle. Otherwise the query cancels the fetch, wherever it is, and starts one for the
new refresh, which waits for the writes called so far. The first refresh's handle follows the new
fetch, so both settle with it.
-/
def refreshAgain (d : Design) (index : Nat) (query : Query) (s : State) : State :=
  let sent := query.phase.sentIn?
  let shares :=
    (s.pendingWrites == 0 || !d.sharingChecksWrites) && (sent.isNone || sent == some s.generation)
  if shares then
    { s.setQuery index fun query =>
        { query with
          refreshes := query.refreshes + 1
          shared := query.shared ++ [query.refreshes]
          floor := s.writes.length } with
      -- The request went out before a write that this refresh was called after
      earlyRequest := s.earlyRequest || (sent.isSome && s.pendingWrites != 0) }
  else
    let cancelled :=
      { s.setQuery index fun query =>
          { query with
            refreshes := query.refreshes + 1
            floor := s.writes.length
            phase := .idle } with
        waiters := s.waiters.filter (· != User.query index)
        replacedRequest := true }
    cancelled.release (.query index)

/-- The state right after an event, before the engine's inner steps. `none` when it can't happen now. -/
def fire (d : Design) (b : Bounds) (s : State) : Event → Option State
  | .refresh index =>
    match s.queries[index]? with
    | some query =>
      if query.refreshes ≥ b.refreshes then
        none
      else if query.refreshed == query.refreshes then
        some
          (s.setQuery index fun query =>
            { query with
              refreshes := query.refreshes + 1
              line := query.line ++ [.fetch]
              floor := s.writes.length })
      else if b.shares then
        some (refreshAgain d index query s)
      else
        none
    | none => none
  | .read index =>
    let waitsForOther :=
      b.needs && index == 1 && !((s.queries[0]?).map (·.line.isEmpty)).getD true
    match s.phaseOf index with
    | some (.fetchAtRead sentIn started) =>
      if waitsForOther then
        none
      else
        some (s.setPhase index (.fetchAtAnswer sentIn started s.server))
    | _ => none
  | .answer index =>
    match s.phaseOf index with
    | some (.fetchAtAnswer sentIn started answer) =>
      if d.checksGeneration || d.storesUnderLock then
        some ((s.setPhase index (.fetchWantsStore sentIn started answer)).enqueue (.query index))
      else
        -- With no check and no lock to hold, the fetch has nothing to wait for
        let stale :=
          match s.queries[index]? with
          | some query => decide (query.lastInvalidation > started)
          | none => false
        some (s.setPhase index (.fetchAtStore sentIn started answer stale))
    | _ => none
  | .store index =>
    match s.queries[index]? with
    | some query =>
      match query.phase with
      | .fetchAtStore _ started answer stale =>
        let next :=
          s.setQuery index fun query =>
            -- Every refresh that shared this fetch, or was replaced by it, settles with it
            { stored started answer stale query with refreshed := query.refreshes }
        some (next.release (.query index))
      | .saveAtStore started answer stale =>
        let next :=
          s.setQuery index fun query =>
            { stored started answer stale query with saved := query.saved + 1 }
        some { next.release (.query index) with writes := settlePlace index s.writes }
      | _ => none
    | none => none
  | .save index =>
    if index < s.queries.length && (s.queries.map (·.saves)).sum < b.saves then
      let next :=
        s.setQuery index fun query =>
          { query with saves := query.saves + 1, line := query.line ++ [.save s.writes.length] }
      some
        (if d.saveOrder == .reservesPlace then
          { next with writes := next.writes ++ [{ placeOf := some index }] }
        else
          next)
    else
      none
  | .saveCommit index =>
    match s.queries[index]? with
    | some query =>
      match query.phase, query.line with
      | .saveAtCommit started, .save earlier :: _ =>
        let unfinished :=
          (s.writes.take earlier).any fun write =>
            write.phase != .ending && write.phase != .settled
        let server := s.server.complete
        some
          { s.setPhase index (.saveAtEdit started server) with
            server := server
            earlySave := s.earlySave || unfinished }
      | _, _ => none
    | none => none
  | .saveEdit index =>
    match s.queries[index]? with
    | some query =>
      match query.phase with
      | .saveAtEdit started answer =>
        let stale := decide (query.lastInvalidation > started)
        some
          ({ s with queries := addCompletion (· != index) s.queries }
            |>.setPhase index (.saveAtStore started answer stale))
      | _ => none
    | none => none
  | .write =>
    if (s.writes.filter (·.placeOf.isNone)).length < b.writes then
      some { s with writes := s.writes ++ [{}] }
    else
      none
  | .commit =>
    match s.writeIn .atCommit with
    | some index =>
      let server := s.server.complete
      some
        ({ s with server := server }.setWrite index fun write =>
          { write with phase := .atEdit, version := server.version })
    | none => none
  | .edit =>
    match s.writeIn .atEdit with
    | some index =>
      some
        ({ s with queries := addCompletion (fun _ => true) s.queries, holder := none }
          |>.setWritePhase index .ending)
    | none => none
  | .fail =>
    match s.writeIn .atEdit with
    | some index =>
      if (s.writes.filter (!·.ok)).length < b.failures then
        some
          ({ s with queries := s.queries.map invalidate, holder := none }.setWrite index
            fun write => { write with phase := .ending, ok := false })
      else
        none
    | none => none
  | .timeout =>
    let waits (phase : WritePhase) : Bool :=
      match phase with
      | .awaitsRuns _ => true
      | _ => false
    let saveWaits (phase : Phase) : Bool :=
      match phase with
      | .saveAwaitsRuns _ => true
      | _ => false
    -- A test can only tell that something waits for requests while the lock is free, so the limit
    -- runs out only then. `GroupWorld.waitsForRequests` explains how it tells.
    if d.wait == .limited && s.holder.isNone &&
        (s.writes.any (waits ·.phase) || s.queries.any (saveWaits ·.phase)) then
      some
        { s with
          writes :=
            s.writes.map fun write =>
              if waits write.phase then { write with phase := .awaitsRuns [] } else write
          queries :=
            s.queries.map fun query =>
              if saveWaits query.phase then { query with phase := .saveAwaitsRuns [] } else query }
    else
      none

/-- The events a state offers, in the order of `events`. -/
def enabled (d : Design) (b : Bounds) (s : State) : List Event :=
  (events b).filter fun event => (fire d b s event).isSome

/-! ## What must hold -/

/-- Whether some write, refresh or save hasn't settled. -/
def State.pending (s : State) : Bool :=
  s.writes.any (·.phase != .settled) || s.queries.any (!·.line.isEmpty)

/--
What must hold in every state, between inner steps too: no stored count holds a completion
twice, no request was sent before a write called ahead of its refresh had settled, and no save
reached the server before a write called ahead of it.
-/
def State.sound (s : State) : Bool :=
  !s.earlyRequest && !s.earlySave &&
    s.queries.all fun query => decide (query.row.count ≤ s.server.count)

/-- Whether work is pending and no event lets it go on, so it has hung. -/
def stuck (d : Design) (b : Bounds) (s : State) : Bool :=
  s.pending && (enabled d b s).all (·.isStart)

/--
What must hold once nothing is pending: the lock is free, and every stored count is the server's
or is marked stale. A stale mark needs a failed write.
-/
def State.rightAtRest (s : State) : Bool :=
  s.holder.isNone && s.waiters.isEmpty &&
    s.queries.all fun query =>
      if query.row.stale then s.writes.any (!·.ok) else query.row.count == s.server.count

/-- What must hold in a state at rest between events. -/
def restful (d : Design) (b : Bounds) (s : State) : Bool :=
  s.sound && !stuck d b s && (s.pending || s.rightAtRest)

/-! ## Schedules -/

/-- How many inner steps `step` follows before it gives up. No bounded world comes near it. -/
def stepFuel : Nat := 2000

/-- Every state the model can rest in after `event`, and whether each state on the way was sound. -/
def step (d : Design) (b : Bounds) (s : State) (event : Event) : Option (List State × Bool) :=
  match fire d b s event with
  | some next => settle d State.sound stepFuel [next] [] true
  | none => none

/--
Every state the model can rest in after the events of a schedule, in order. `none` when some event
can't happen in one of the states the schedule has reached, so a claim about a schedule is a
claim about every way the schedule can go.
-/
def outcomes (d : Design) (b : Bounds) : List Event → List State → Option (List State)
  | [], states => some states
  | event :: rest, states =>
    let stepped := states.map (step d b · event)
    if stepped.any (·.isNone) then
      none
    else
      outcomes d b rest
        (((stepped.filterMap id).map (·.1)).flatten.foldl
          (fun kept s => if kept.contains s then kept else kept ++ [s]) [])

/-- Whether every outcome of a schedule passes `check`. False when the schedule can't run. -/
def always (d : Design) (b : Bounds) (schedule : List Event) (check : State → Bool) : Bool :=
  match outcomes d b schedule [start b] with
  | some states => states.all check
  | none => false

end DataCore.QueryGroup
