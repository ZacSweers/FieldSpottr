-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Finding
import DataCore.Projection
import DataCore.ProjectionCases
import DataCore.ProjectionRegressions

/-!
# What `sentPlan` relies on, and what it gives in return

`sentPlan` can't see the server. It decides from three signals whether the stored row holds a sent
change: the row equals a value on record, the change landed in this row, or the row was fetched
after the send. This module writes down what each signal must mean for the result to be right.
Each such statement is a `Promise`.

Two laws follow from the promises.

* Nothing is lost: the view holds every sent change at least once.
* Nothing applies twice: the view holds every sent change exactly once. This one needs more
  promises, and the engine doesn't keep "missing means the row lacks it" in its accepted limits.
  It asks for an idempotent `apply` instead, so a second copy changes nothing.

The laws are checked by search, not proved. `searchLaw` tries every input in a `Bound` and reports
any input that keeps the promises and breaks the law. `lake exe check-models` runs it. It also runs
each law again with one promise left out, and expects a counterexample each time, since a promise
that could be left out would be dead text. Two promises can't be tested that way. Every input the
search builds keeps "ids in order", which only fixes how the model names changes. For the second
law, "answers carry earlier sends" follows from "answered sets commit in send order"
(`sendOrder_carriesEarlierSends`), so leaving it out changes nothing there.

What this does not show: that the store keeps the promises. `commit` and `land` in
`RealOptimisticQueryStores.kt` build the records, and no model of them exists here.
-/

namespace DataCore.Projection

/-- The records of one key and one read of its truth: an input of `withSent`. -/
structure Input where
  read : TruthRead
  sent : List Record

/-- Whether a stored value holds exactly one copy of change `c`. -/
def holdsOnce (c : ChangeId) (stored : Option Fetched) : Bool :=
  copies c stored == 1

/-- A record of a server answer that still has its value. -/
def Record.isAnswer (record : Record) : Bool :=
  record.replaced && record.hasValue

/-- `check earlier record` for every record, where `earlier` holds the records before it. -/
def allWithEarlier (check : List Record → Record → Bool) (earlier : List Record) :
    List Record → Bool
  | [] => true
  | record :: rest => check earlier record && allWithEarlier check (earlier ++ [record]) rest

/-- `check record later` for every record, where `later` holds the records after it. -/
def allWithLater (check : Record → List Record → Bool) : List Record → Bool
  | [] => true
  | record :: rest => check record rest && allWithLater check rest

/-! ## Promises -/

/--
The records are changes 1, 2, 3 and so on in commit order, and each adds its own id. This only
fixes how the model names changes.
-/
def idsInOrder (sent : List Record) : Bool :=
  sent.map (·.change) == List.range' 1 sent.length &&
    sent.all fun record => record.mutation == .add record.change

/--
A value on record, or a fold, holds its own change and every change committed before it. Each
commit folds the earlier changes in before it writes. A commit that writes nothing keeps no value,
which is the fix of PR 656.
-/
def valuesCarryEarlier (sent : List Record) : Bool :=
  allWithEarlier
    (fun earlier record =>
      let upTo := earlier ++ [record]
      let truthCarries := !record.hasValue || upTo.all fun each => holdsOnce each.change record.truth
      let foldCarries :=
        match record.folded with
        | none => true
        | some value => upTo.all fun each => (value.getD []).count each.change == 1
      truthCarries && foldCarries)
    [] sent

/--
A server answer on record holds every change that was sent before it and committed after it. The
server had those changes when it answered. The engine goes further and never has such a pair: a
set whose sender can answer takes one serial line only (`replies` in `RealOptimisticQueryStores`),
so its changes commit in the order they were sent. The send times follow that order as long as the
clock doesn't go back between two sends.
-/
def answersCarryEarlierSends (sent : List Record) : Bool :=
  allWithLater
    (fun answer later =>
      !answer.isAnswer ||
        later.all fun record =>
          !decide (record.sentAt < answer.sentAt) || holdsOnce record.change answer.truth)
    sent

/-- A change that `landedIn` says landed in this row is in the row. -/
def landingsAccurate (rule : LandingRule) (input : Input) : Bool :=
  input.sent.all fun record =>
    !record.landedIn rule input.read || holdsOnce record.change input.read.truth

/-- A row that was fetched after a send holds that send's change. -/
def laterFetchesHoldSends (input : Input) : Bool :=
  input.sent.all fun record =>
    mayLack input.read.truth record.sentAt || holdsOnce record.change input.read.truth

/--
After a server answer that the row may lack, every later record is one the row may lack too, or
was sent before the answer. Without this, the answer would replace a row that holds a change the
answer has never seen.
-/
def nothingNewerInRowThanMissingAnswer (rule : LandingRule) (input : Input) : Bool :=
  let missing := missing rule input.read input.sent
  allWithLater
    (fun answer later =>
      !(answer.isAnswer && missing.contains answer) ||
        later.all fun record => missing.contains record || decide (record.sentAt < answer.sentAt))
    input.sent

/-- A change that no signal finds in the row is not in the row. -/
def missingMeansLacks (rule : LandingRule) (input : Input) : Bool :=
  (missing rule input.read input.sent).all fun record =>
    copies record.change input.read.truth == 0

/-- A server answer on record holds no change that was committed after it and sent no earlier. -/
def answersLackLaterSends (sent : List Record) : Bool :=
  allWithLater
    (fun answer later =>
      !answer.isAnswer ||
        later.all fun record =>
          decide (record.sentAt < answer.sentAt) || copies record.change answer.truth == 0)
    sent

/--
When a record is a server answer, the send times never go down in commit order. A set whose
sender can answer takes one serial line, so its sends finish in commit order. Each send reads the
clock when it finishes (`clock.now()` in `RealOutbox`), so the engine keeps this promise as long as
the clock doesn't go back between two sends. A clock that is set back breaks it, and the laws say
nothing about that input.
-/
def answeredSetsCommitInSendOrder (sent : List Record) : Bool :=
  !sent.any Record.isAnswer ||
    allWithLater (fun record later => later.all fun next => decide (record.sentAt ≤ next.sentAt))
      sent

/--
Records whose send times never go down have no record that was sent before an earlier one.

The claim holds for every list, so `decide` can't compute it. The proof goes by induction on the
list, which reads like a recursive function: one case for the empty list, and one for a record in
front of a list `rest`, where `ih` is the claim for `rest`, already proved.
-/
theorem sendOrder_carries (sent : List Record)
    (ordered :
      allWithLater (fun record later => later.all fun next => decide (record.sentAt ≤ next.sentAt))
        sent = true) :
    answersCarryEarlierSends sent = true := by
  -- Put the promise's definition in place of its name
  unfold answersCarryEarlierSends
  induction sent with
  -- For the empty list both sides compute to `true`, and `rfl` is "they're the same term"
  | nil => rfl
  | cons record rest ih =>
    -- `allWithLater` on `record :: rest` is a check of `record` and the same again for `rest`.
    -- `at ordered ⊢` rewrites the assumption `ordered` and the goal, which `⊢` stands for.
    simp only [allWithLater, Bool.and_eq_true] at ordered ⊢
    -- The goal is now two claims joined by "and". `ih` proves the second from the second half of
    -- `ordered`, and `?_` leaves the first to the lines below.
    refine ⟨?_, ih ordered.2⟩
    -- Turn the Boolean tests into statements: `all` into "for every member", `||` into "or"
    simp only [Bool.or_eq_true, List.all_eq_true, Bool.not_eq_true', decide_eq_true_eq,
      decide_eq_false_iff_not] at ordered ⊢
    -- Prove the right side of the "or", and for each later record `next` the left side of its own
    refine Or.inr fun next member => Or.inl ?_
    -- `record` was sent no later than `next`, so `next` wasn't sent before `record`
    exact Nat.not_lt.mpr (ordered.1 next member)

/-- Records with no server answer among them keep "answers carry earlier sends". -/
theorem noAnswers_carries (sent : List Record) (none : sent.any Record.isAnswer = false) :
    answersCarryEarlierSends sent = true := by
  unfold answersCarryEarlierSends
  induction sent with
  | nil => rfl
  | cons record rest ih =>
    -- No answer in `record :: rest` means `record` isn't one and `rest` has none
    simp only [List.any_cons, Bool.or_eq_false_iff] at none
    simp only [allWithLater, Bool.and_eq_true]
    -- `record` isn't an answer, so its check passes at once. `ih` covers `rest`.
    exact ⟨by simp [none.1], ih none.2⟩

/--
"Answered sets commit in send order" gives "answers carry earlier sends" for any list of records,
so the second law can't lose the latter on its own.
-/
theorem sendOrder_carriesEarlierSends (sent : List Record)
    (kept : answeredSetsCommitInSendOrder sent = true) : answersCarryEarlierSends sent = true := by
  unfold answeredSetsCommitInSendOrder at kept
  -- Two cases by whether some record is an answer. `answers` names the fact in each case.
  cases answers : sent.any Record.isAnswer with
  | false => exact noAnswers_carries sent answers
  | true =>
    -- With an answer on record, `kept` says the send times never go down
    simp only [answers, Bool.not_true, Bool.false_or] at kept
    exact sendOrder_carries sent kept

/--
One statement about an input that a law assumes. `usesRead` is false when the promise looks only
at the records, so a search checks it once for each list of records.
-/
structure Promise where
  name : String
  usesRead : Bool
  holds : LandingRule → Input → Bool

/-- The promises that "nothing is lost" needs. -/
def lostPromises : List Promise :=
  [ { name := "ids in order", usesRead := false, holds := fun _ input => idsInOrder input.sent }
  , { name := "values carry earlier changes", usesRead := false
      holds := fun _ input => valuesCarryEarlier input.sent }
  , { name := "answers carry earlier sends", usesRead := false
      holds := fun _ input => answersCarryEarlierSends input.sent }
  , { name := "landings are accurate", usesRead := true, holds := landingsAccurate }
  , { name := "later fetches hold sends", usesRead := true
      holds := fun _ input => laterFetchesHoldSends input }
  , { name := "nothing newer in the row than a missing answer", usesRead := true
      holds := nothingNewerInRowThanMissingAnswer } ]

/-- The promises that "nothing applies twice" needs on top of `lostPromises`. -/
def twicePromises : List Promise :=
  [ { name := "missing means the row lacks it", usesRead := true, holds := missingMeansLacks }
  , { name := "answers lack later sends", usesRead := false
      holds := fun _ input => answersLackLaterSends input.sent }
  , { name := "answered sets commit in send order", usesRead := false
      holds := fun _ input => answeredSetsCommitInSendOrder input.sent } ]

/-- Whether an input keeps every promise in `promises`. -/
def keeps (promises : List Promise) (rule : LandingRule) (input : Input) : Bool :=
  promises.all fun promise => promise.holds rule input

/-! ## Laws -/

/-- The view of the input holds every sent change at least once. -/
def nothingLost (rule : LandingRule) (input : Input) : Bool :=
  let view := withSent rule input.read input.sent
  input.sent.all fun record => copies record.change view != 0

/-- The view of the input holds every sent change exactly once. -/
def eachOnce (rule : LandingRule) (input : Input) : Bool :=
  let view := withSent rule input.read input.sent
  input.sent.all fun record => holdsOnce record.change view

/-! ## Witnesses, read as promises

The inputs of `ProjectionRegressions.lean` again. Each bug is an input that breaks one promise, and each fix
is the same input with the promises kept.
-/

/-- The record that the old commit built breaks "values carry earlier changes". -/
theorem recordWithValue_breaksPromise :
    valuesCarryEarlier [owedWriteRecord, alreadyFetchedWithValue] = false := by
  decide

/-- With the record that the engine builds now, the same input keeps every promise. -/
theorem recordWithoutValue_keepsPromises :
    keeps lostPromises .exact
      { read := { truth := some owedWriteRow, landings := 0 }
        sent := [owedWriteRecord, alreadyFetchedWithoutValue] } = true := by
  decide

/-- Under the whole-millisecond rule, the landing signal is wrong about another query's row. -/
theorem wholeMillisRule_breaksPromise :
    landingsAccurate .wholeMillis
      { read := { truth := some otherQueryRow, landings := 1 }, sent := [landedRecord] } = false := by
  decide

/-- Under the exact rule, the same input keeps every promise. -/
theorem exactRule_keepsPromises :
    keeps lostPromises .exact
      { read := { truth := some otherQueryRow, landings := 1 }, sent := [landedRecord] } = true := by
  decide

/--
The accepted limit keeps every promise of "nothing is lost". It breaks "missing means the row
lacks it", which only "nothing applies twice" needs.
-/
theorem refreshInSendMilli_breaksOnlyTwicePromise :
    let input : Input :=
      { read := { truth := some (refreshedRow (cutTo ms 1000800)), landings := 1 }
        sent := [sameMillisRecord] }
    keeps lostPromises .exact input = true ∧ missingMeansLacks .exact input = false := by
  decide

/-! ## Bounded search -/

/-- Which inputs a search tries. -/
structure Bound where
  /-- The most records an input has. -/
  records : Nat
  /-- The send and fetch times to choose from. -/
  times : List Time
  /-- The landings a record can have, `none` included. -/
  landings : List (Option Landing)
  /-- Whether records can carry folds. -/
  folds : Bool
  /--
  Whether a value can be any set of ids. When false, a value always holds its own change and the
  ones before it, which skips inputs that "values carry earlier changes" rejects anyway.
  -/
  anyValues : Bool

/-- Every ascending list of some of `ids`. -/
def sublists : List ChangeId → List Value
  | [] => [[]]
  | id :: rest => (sublists rest).flatMap fun value => [value, id :: value]

/-- Every record that can stand at position `index` (from 0) of `count` records. -/
def recordOptions (bound : Bound) (count index : Nat) : List Record := Id.run do
  let change := index + 1
  let values : List Value :=
    if bound.anyValues then
      sublists (List.range' 1 count)
    else
      (sublists (List.range' (change + 1) (count - change))).map (List.range' 1 change ++ ·)
  let folds : List (Option (Option Value)) :=
    if !bound.folds then
      [none]
    else if bound.anyValues then
      none :: some none :: values.map fun value => some (some value)
    else
      none :: values.map fun value => some (some value)
  let mut options : Array Record := #[]
  for sentAt in bound.times do
    for landing in bound.landings do
      for folded in folds do
        options := options.push
          { change, mutation := .add change, sentAt, truth := none, replaced := false, folded
            hasValue := false, landing }
        for value in values do
          for replaced in [false, true] do
            options := options.push
              { change, mutation := .add change, sentAt
                truth := some { value, fetchedAt := none }, replaced, folded, landing }
  return options.toList

/-- Every stored row an input of `count` records can have. -/
def truthOptions (bound : Bound) (count : Nat) : List (Option Fetched) :=
  none ::
    (sublists (List.range' 1 count)).flatMap fun value =>
      (none :: bound.times.map some).map fun time => some { value, fetchedAt := time }

/--
Calls `visit` with every list of `remaining` more records after `sent`, and threads `state`
through the calls. It builds no list of lists, so memory stays flat. `σ` is the type of the state,
like a generic `<S>`. `sent` is kept newest first while it grows.
-/
def foldSent {σ : Type} (options : Nat → List Record) (visit : σ → List Record → σ) :
    (remaining : Nat) → (sent : List Record) → σ → σ
  | 0, sent, state => visit state sent.reverse
  | remaining + 1, sent, state =>
    (options sent.length).foldl
      (fun state record => foldSent options visit remaining (record :: sent) state)
      state

/-- What one search found. -/
structure Tally where
  /-- Inputs tried. -/
  inputs : Nat := 0
  /-- Inputs that keep every promise. -/
  kept : Nat := 0
  /-- Of those, inputs whose plan applies a change again. -/
  putBack : Nat := 0
  /-- Of those, inputs whose plan starts from a server answer. -/
  answered : Nat := 0
  /-- Of those, inputs that break the law. -/
  failures : Nat := 0
  /-- The first input that broke the law. Smaller inputs come first. -/
  first : Option Input := none

/-- Tries every input in `bound` that keeps `promises` against `law`. -/
def searchLaw (rule : LandingRule) (bound : Bound) (promises : List Promise)
    (law : LandingRule → Input → Bool) : Tally := Id.run do
  let ofSent := promises.filter (!·.usesRead)
  let ofRead := promises.filter (·.usesRead)
  let mut tally : Tally := {}
  for count in List.range (bound.records + 1) do
    let truths := truthOptions bound count
    tally :=
      foldSent (recordOptions bound count)
        (fun tally sent => Id.run do
          let mut tally := { tally with inputs := tally.inputs + truths.length * 3 }
          if !keeps ofSent rule { read := { truth := none, landings := 0 }, sent } then
            return tally
          for truth in truths do
            for landings in [0, 1, 2] do
              let input : Input := { read := { truth, landings }, sent }
              if keeps ofRead rule input then
                let missing := missing rule input.read sent
                let answer := splitAtLast Record.isAnswer missing
                let putBack :=
                  match answer with
                  | some (_, rest) => !rest.isEmpty
                  | none => !missing.isEmpty
                tally :=
                  { tally with
                    kept := tally.kept + 1
                    putBack := tally.putBack + putBack.toNat
                    answered := tally.answered + answer.isSome.toNat }
                if !law rule input then
                  tally :=
                    { tally with
                      failures := tally.failures + 1
                      first := tally.first <|> some input }
          return tally)
        count [] tally
  return tally

/-- An input as the text form of `ProjectionCases.lean`, for a counterexample. -/
def encodeSearchInput (input : Input) : String :=
  s!"T={encodeFetched input.read.truth} L={input.read.landings} " ++
    s!"C={encodeList encodeRecord input.sent}"

/--
Up to two records with any values and folds. Small enough to try every value, so it can show what
goes wrong without each promise.
-/
def smallBound : Bound :=
  { records := 2
    times := [1, 2]
    landings :=
      [none, some ⟨1, none⟩, some ⟨1, some 1⟩, some ⟨1, some 2⟩, some ⟨2, some 1⟩, some ⟨2, some 2⟩]
    folds := true
    anyValues := true }

/-- Up to three records without folds, with values that hold their earlier changes. -/
def wideBound : Bound :=
  { records := 3
    times := [1, 2, 3]
    landings := [none, some ⟨1, some 1⟩, some ⟨1, some 2⟩, some ⟨2, some 1⟩]
    folds := false
    anyValues := false }

/--
Checks one law. The law must hold on every input of both bounds that keeps the promises, and some
of those inputs must put a change back and start from an answer. Then each promise in `needed` is
left out in turn, and the small bound must give a counterexample.
-/
def checkLaw (name : String) (promises needed : List Promise)
    (law : LandingRule → Input → Bool) : List Finding := Id.run do
  let mut findings : Array Finding := #[]
  for (label, bound) in [("small", smallBound), ("wide", wideBound)] do
    let tally := searchLaw .exact bound promises law
    let counterexample :=
      match tally.first with
      | some input => s!" first: {encodeSearchInput input}"
      | none => ""
    findings := findings.push
      { ok := tally.failures == 0 && tally.putBack != 0 && tally.answered != 0
        line :=
          s!"{name}, {label} bound: {tally.inputs} inputs, {tally.kept} keep the promises, " ++
            s!"{tally.putBack} put a change back, {tally.answered} start from an answer, " ++
            s!"{tally.failures} break the law{counterexample}" }
  for promise in needed do
    let others := promises.filter (·.name != promise.name)
    let tally := searchLaw .exact smallBound others law
    let counterexample :=
      match tally.first with
      | some input => encodeSearchInput input
      | none => "none found, so the promise is not needed in this bound"
    findings := findings.push
      { ok := tally.failures != 0
        line := s!"{name} without \"{promise.name}\": {counterexample}" }
  return findings.toList

/-! ## Order of a plan

`plan` promises an order in its KDoc: records first, then the list's rows in queue order, then the
changes the set knows that the list doesn't show, and each change at most once. The first two
theorems hold for every input, and Lean accepts `rfl` as their proof since both sides compute to
the same term. The rest is checked on the generated cases of `ProjectionCases.lean`.
-/

/-- Without a slice, the plan is the truth as it is. -/
theorem plan_withoutSlice (rule : LandingRule) (read : TruthRead) :
    plan rule read none = { start := read.truth, changes := [] } :=
  rfl

/-- A plan with no changes projects to its start. -/
theorem project_withoutChanges (start : Option Fetched) :
    project { start := start, changes := [] } = start :=
  rfl

/-- Whether a list of numbers never goes down. -/
def ascending : List Nat → Bool
  | first :: second :: rest => decide (first ≤ second) && ascending (second :: rest)
  | _ => true

/--
Whether `changes`, the ids a plan applies for `slice`, are in the order `plan` promises: each
change at most once, records before rows before unlisted known changes, and each of the three
groups in its own order. Records keep commit order, rows keep queue order, and unlisted known
changes keep the order the set learned of them.
-/
def inPlanOrder (slice : Slice) (changes : List ChangeId) : Bool :=
  let recorded := slice.committed.map (·.change)
  let listed := (slice.rows.map (·.id)).filter (!recorded.contains ·)
  let unlisted :=
    (slice.known.map (·.id)).filter fun id => !recorded.contains id && !listed.contains id
  let group (change : ChangeId) : Nat :=
    if recorded.contains change then
      0
    else if listed.contains change then
      1
    else
      2
  -- Whether the changes of one group come in the order `source` has them
  let keeps (source : List ChangeId) : Bool :=
    changes.filter source.contains == source.filter changes.contains
  changes.eraseDups.length == changes.length &&
    ascending (changes.map group) &&
    keeps recorded && keeps listed && keeps unlisted

/-- Whether the plan of a case is in the order `plan` promises. -/
def planInOrder (c : Case) : Bool :=
  match c.slice with
  | none => true
  | some slice => inPlanOrder slice ((plan .exact c.read c.slice).changes.map (·.change))

/-- Whether every generated case with distinct ids has its plan in order. -/
def orderFinding : Finding :=
  let cases := allCases
  let broken := cases.filter (!planInOrder ·)
  let first :=
    match broken with
    | c :: _ => s!" first: {c.name} {encodeInput c}"
    | [] => ""
  { ok := broken.isEmpty && !cases.isEmpty
    line := s!"plan order: {cases.length} cases, {broken.length} out of order{first}" }

/-- Every finding about the projection's laws. -/
def lawFindings : List Finding :=
  checkLaw "nothing is lost" lostPromises (lostPromises.drop 1) nothingLost ++
    checkLaw "nothing applies twice" (lostPromises ++ twicePromises)
        ((lostPromises.drop 1).filter (·.name != "answers carry earlier sends") ++ twicePromises)
        eachOnce ++
    [orderFinding]

end DataCore.Projection
