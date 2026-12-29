-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Projection
import DataCore.ProjectionRegressions

/-!
# Projection cases for the Kotlin replay test

This module builds the inputs of `projection.txt` and prints, for each one, what the model's
`plan` and `project` give. `OptimisticProjectionModelTest` builds the same input in Kotlin, runs the
engine's `plan` and `project`, and compares.

The file has three kinds of lines.

* `case || name || input || expected` is one input with the model's plan and value.
* `cover || tag || count` says how many cases took one branch of the model. The generator fails
  when a count is zero, so the file can't quietly stop reaching a branch.
* `total || count` is the number of cases.

Times come from a short list chosen so that every time comparison in the model can go both ways.
-/

namespace DataCore.Projection

/-! ## Text form -/

/-- A list as text, with `/` between items and `_` for an empty list. -/
def encodeList {α : Type} (encode : α → String) (items : List α) : String :=
  if items.isEmpty then
    "_"
  else
    "/".intercalate (items.map encode)

/-- A value as its ids with `.` between them, and `e` for an empty value. -/
def encodeValue (value : Value) : String :=
  if value.isEmpty then
    "e"
  else
    ".".intercalate (value.map toString)

def encodeBool (flag : Bool) : String :=
  if flag then
    "1"
  else
    "0"

/-- A time in nanoseconds, or `-` for none. -/
def encodeTime : Option Time → String
  | none => "-"
  | some time => toString time

/--
A fetched value as `value@time`, with `!` at the end when it is marked stale, or `-` for nothing
stored. `s!"..."` is a string template, like Kotlin's `"$a"`.
-/
def encodeFetched : Option Fetched → String
  | none => "-"
  | some fetched =>
    let stale :=
      if fetched.invalidated then
        "!"
      else
        ""
    s!"{encodeValue fetched.value}@{encodeTime fetched.fetchedAt}{stale}"

def encodeMutation : Mutation → String
  | .add c => s!"a{c}"
  | .clear => "c"

def encodeLanding : Option Landing → String
  | none => "-"
  | some landing => s!"{landing.number}@{encodeTime landing.fetchedAt}"

/-- A fold: `-` for none, `n` for a fold that left nothing stored, else its value. -/
def encodeFold : Option (Option Value) → String
  | none => "-"
  | some none => "n"
  | some (some value) => encodeValue value

def encodeRecord (record : Record) : String :=
  ",".intercalate
    [ toString record.change, encodeMutation record.mutation, toString record.sentAt
    , encodeFetched record.truth, encodeBool record.replaced, encodeFold record.folded
    , encodeBool record.hasValue, encodeBool record.answerUnknown, encodeLanding record.landing ]

def encodeStatus : RowStatus → String
  | .queued => "q"
  | .sending => "s"
  | .failed => "f"
  | .sent => "t"
  | .discarded => "d"

def encodeRow (row : Row) : String :=
  ",".intercalate
    [ toString row.id, encodeMutation row.mutation, encodeStatus row.status
    , encodeTime row.sentAt, encodeBool row.committed ]

def encodeKind : Option KnownKind → String
  | none => "-"
  | some .pending => "p"
  | some .handedOff => "h"
  | some .sent => "s"
  | some .failed => "f"
  | some .dropped => "d"

def encodeKnown (known : Known) : String :=
  ",".intercalate [toString known.id, encodeMutation known.mutation, encodeKind known.kind]

def encodePlanned (planned : Planned) : String :=
  ",".intercalate
    [toString planned.change, encodeMutation planned.mutation, encodeBool planned.waits]

/-- One input of the projection, with a name for failure messages. -/
structure Case where
  name : String
  read : TruthRead
  slice : Option Slice

/-- The input fields of a case. `S` says whether the key has a slice at all. -/
def encodeInput (c : Case) : String :=
  let slice := c.slice.getD {}
  s!"T={encodeFetched c.read.truth} L={c.read.landings} S={encodeBool c.slice.isSome} " ++
    s!"R={encodeList encodeRow slice.rows} K={encodeList encodeKnown slice.known} " ++
    s!"C={encodeList encodeRecord slice.committed}"

/-- What the model gives for a case: the plan's start, its changes, and the projected value. -/
def encodeExpected (c : Case) : String :=
  let planned := plan .exact c.read c.slice
  s!"start={encodeFetched planned.start} " ++
    s!"changes={encodeList encodePlanned planned.changes} " ++
    s!"value={encodeFetched (project planned)}"

def encodeCase (c : Case) : String :=
  s!"case || {c.name} || {encodeInput c} || {encodeExpected c}"

/-! ## Which branches a case takes -/

/-- How a landing with a number the read has seen relates to the row's fetch time. -/
def landingTag (landing : Landing) (rowTime : Option Time) : String :=
  match rowTime, landing.fetchedAt with
  | none, _ => "landed-no-fetch"
  | some time, some fetchedAt =>
    if time == fetchedAt then
      "landed-same-time"
    else if time == cutTo 1000 fetchedAt then
      "landed-micro-cut"
    else if time == cutTo 1000000 fetchedAt then
      "landed-milli-cut"
    else
      "landing-other-row"
  | some _, none => "landing-other-row"

/-- A list with `tag` when `flag` holds, else an empty one. -/
def tagIf (flag : Bool) (tag : String) : List String :=
  if flag then
    [tag]
  else
    []

/-- The branches of `sentPlan` that the records of a case take. -/
def sentTags (read : TruthRead) (sent : List Record) : List String :=
  let stored := read.truth
  let storedValue := stored.map (·.value)
  let rest := afterHeld stored sent
  let landingTags :=
    rest.flatMap fun record =>
      match record.landing with
      | none => []
      | some landing =>
        if landing.number ≤ read.landings then
          [landingTag landing (stored.bind (·.fetchedAt))]
        else
          ["landing-too-new"]
  let answerTags :=
    match splitAtLast (fun record => record.replaced && record.hasValue) (missing .exact read sent) with
    | some (_, []) => ["answer-replaces-start"]
    | some (_, _ :: _) => ["answer-replaces-start", "change-after-answer"]
    | none => []
  tagIf (sent.any fun record => record.hasValue && record.truth.map (·.value) == storedValue)
      "held-by-truth" ++
    tagIf (sent.any fun record => record.folded == some storedValue) "held-by-fold" ++
    landingTags ++
    tagIf (rest.any fun record => !record.landedIn .exact read && !mayLack stored record.sentAt)
      "fetched-after-send" ++
    answerTags

/-- The tags `generate` requires at least one case for. -/
def requiredTags : List String :=
  [ "slice-none", "held-by-truth", "held-by-fold", "landed-no-fetch", "landed-same-time"
  , "landed-micro-cut", "landed-milli-cut", "landing-other-row", "landing-too-new"
  , "fetched-after-send", "answer-replaces-start", "change-after-answer", "waits-false"
  , "row-recorded-skipped", "known-overrides-row", "row-committed-hidden", "row-sent-shown"
  , "row-sent-hidden-by-fetch", "known-unlisted", "clear", "add-after-clear", "rules-differ" ]

/-- Every branch a case takes, each named once. -/
def caseTags (c : Case) : List String :=
  match c.slice with
  | none => ["slice-none"]
  | some slice =>
    let planned := plan .exact c.read c.slice
    let recorded := slice.committed.map (·.change)
    let listed := slice.rows.map (·.id)
    let rowTags :=
      slice.rows.flatMap fun row =>
        if recorded.contains row.id then
          ["row-recorded-skipped"]
        else
          match slice.kindOf row.id, row.status with
          | some kind, _ => tagIf (kind.shows != row.shows c.read.truth) "known-overrides-row"
          | none, .sent =>
            if row.committed then
              ["row-committed-hidden"]
            else if row.shows c.read.truth then
              ["row-sent-shown"]
            else
              ["row-sent-hidden-by-fetch"]
          | none, _ => []
    let unlisted :=
      slice.known.any fun known =>
        known.kind.map KnownKind.shows == some true &&
          !recorded.contains known.id && !listed.contains known.id
    let clears := planned.changes.any fun change => change.mutation == .clear
    let all :=
      sentTags c.read slice.committed ++ rowTags ++ tagIf unlisted "known-unlisted" ++
        tagIf (planned.changes.any fun change => !change.waits) "waits-false" ++
        tagIf clears "clear" ++
        tagIf (clears && (project planned).isSome) "add-after-clear" ++
        tagIf (plan .wholeMillis c.read c.slice != planned) "rules-differ"
    requiredTags.filter all.contains

/-! ## Inputs -/

/--
The times cases use, in nanoseconds. 1002300 cut to a microsecond is 1002000, and cut to a
millisecond is 1000000. 2000000 is in the next millisecond.
-/
def caseTimes : List Time :=
  [1000000, 1002000, 1002300, 2000000]

/-- Every time of `caseTimes`, and none. -/
def optionalTimes : List (Option Time) :=
  none :: caseTimes.map some

/-- The inputs of `ProjectionRegressions.lean`, so the engine runs the same ones. -/
def namedCases : List Case :=
  [ { name := "record-with-value-lacks-earlier-record"
      read := { truth := some owedWriteRow, landings := 0 }
      slice := some { committed := [owedWriteRecord, alreadyFetchedWithValue] } }
  , { name := "record-without-value-keeps-earlier-record"
      read := { truth := some owedWriteRow, landings := 0 }
      slice := some { committed := [owedWriteRecord, alreadyFetchedWithoutValue] } }
  , { name := "row-of-another-query-in-the-landing-millisecond"
      read := { truth := some otherQueryRow, landings := 1 }
      slice := some { committed := [landedRecord] } }
  , { name := "refresh-in-send-millisecond-exact-store"
      read := { truth := some (refreshedRow 1000800), landings := 1 }
      slice := some { committed := [sameMillisRecord] } }
  , { name := "refresh-in-send-millisecond-milli-store"
      read := { truth := some (refreshedRow (cutTo ms 1000800)), landings := 1 }
      slice := some { committed := [sameMillisRecord] } } ]

/--
One record without a value, over every send time, landing, landing count and row time.

`Id.run do` lets a pure function use loops and `let mut` variables, like a Kotlin function with a
local `var`. Nothing outside the function can see the variable.
-/
def landingGrid : List Case := Id.run do
  let landings : List (Option Landing) :=
    none :: [1, 2].flatMap fun number =>
      optionalTimes.map fun time => some { number := number, fetchedAt := time }
  let truths : List (Option Fetched) :=
    none :: optionalTimes.map fun time => some { value := [], fetchedAt := time }
  let mut cases : Array Case := #[]
  for sentAt in caseTimes do
    for landing in landings do
      for seen in [0, 1, 2] do
        for truth in truths do
          let record : Record :=
            { change := 1, mutation := .add 1, sentAt := sentAt, truth := none, replaced := false
              hasValue := false, landing := landing }
          cases := cases.push
            { name := s!"landing-{cases.size}"
              read := { truth := truth, landings := seen }
              slice := some { committed := [record] } }
  return cases.toList

/-- One record sent at 2 ms, over every mix of its value fields and three stored rows. -/
def valueGrid : List Case := Id.run do
  let truths : List (Option Fetched) :=
    [ none, some { value := [], fetchedAt := some 1002300 }
    , some { value := [1], fetchedAt := some 1002300 } ]
  let folds : List (Option (Option Value)) := [none, some none, some (some []), some (some [1])]
  let flags := [false, true]
  let mut cases : Array Case := #[]
  for stored in truths do
    for truth in truths do
      for replaced in flags do
        for hasValue in flags do
          for folded in folds do
            for answerUnknown in flags do
              let record : Record :=
                { change := 1, mutation := .add 1, sentAt := 2000000, truth := truth
                  replaced := replaced, folded := folded, hasValue := hasValue
                  answerUnknown := answerUnknown }
              cases := cases.push
                { name := s!"value-{cases.size}"
                  read := { truth := stored, landings := 0 }
                  slice := some { committed := [record] } }
  return cases.toList

/-- At most one row and what the set knows of its change, over four stored rows. -/
def rowGrid : List Case := Id.run do
  let statuses : List RowStatus := [.queued, .sending, .failed, .sent, .discarded]
  let sendTimes : List (Option Time) := [none, some 1002300, some 2000000]
  let rows : List (Option Row) :=
    none :: statuses.flatMap fun status =>
      sendTimes.flatMap fun sentAt =>
        [false, true].map fun committed =>
          some { id := 1, mutation := .add 1, status := status, sentAt := sentAt
                 committed := committed }
  let kinds : List (Option KnownKind) :=
    [none, some .pending, some .handedOff, some .sent, some .failed, some .dropped]
  let knowns : List (Option Known) :=
    none :: kinds.map fun kind => some { id := 1, mutation := .add 1, kind := kind }
  let truths : List (Option Fetched) :=
    [ none, some { value := [], fetchedAt := none }
    , some { value := [], fetchedAt := some 1002300 }
    , some { value := [], fetchedAt := some 2000000 } ]
  let mut cases : Array Case := #[]
  for row in rows do
    for known in knowns do
      for truth in truths do
        cases := cases.push
          { name := s!"row-{cases.size}"
            read := { truth := truth, landings := 0 }
            slice := some { rows := row.toList, known := known.toList } }
  return cases.toList

/-! ## Seeded random inputs -/

/--
A computation that draws numbers from a seeded generator. `StateM Nat` threads one `Nat`, the
generator's state, through each step, so the same seed gives the same file on every run. Inside a
`do` block, `←` runs a step and takes its result.
-/
abbrev Gen := StateM Nat

/-- The next number of a 64-bit linear congruential generator, from its high bits. -/
def nextNat : Gen Nat := do
  let state := ((← get) * 6364136223846793005 + 1442695040888963407) % 18446744073709551616
  set state
  return state / 4294967296

/-- A number below `bound`. -/
def below (bound : Nat) : Gen Nat := do
  return (← nextNat) % bound

/-- True `num` times out of `den`. -/
def chance (num den : Nat) : Gen Bool := do
  return (← below den) < num

/-- One of `first :: rest`. -/
def pick {α : Type} (first : α) (rest : List α) : Gen α := do
  return (first :: rest).getD (← below (rest.length + 1)) first

def genTime : Gen Time :=
  pick 1000000 [1002000, 1002300, 2000000]

def genOptionalTime : Gen (Option Time) := do
  if ← chance 1 5 then
    return none
  else
    return some (← genTime)

/-- The ids from 1 to `upTo`, each kept half of the time. They come out ascending. -/
def genValue (upTo : Nat) : Gen Value := do
  let mut value : Value := []
  for id in List.range upTo do
    if ← chance 1 2 then
      value := value ++ [id + 1]
  return value

def genFetched (upTo : Nat) : Gen (Option Fetched) := do
  if ← chance 1 8 then
    return none
  else
    return some
      { value := ← genValue upTo, fetchedAt := ← genOptionalTime, invalidated := ← chance 1 6 }

def genMutation (id : ChangeId) : Gen Mutation := do
  if ← chance 1 12 then
    return .clear
  else
    return .add id

/--
Record number `index` of `count`. Half of the values hold every record up to this one, as the
engine's do, and the rest are arbitrary.
-/
def genRecord (index count : Nat) : Gen Record := do
  let change := index + 1
  let shape ← below 8
  let hasValue := shape < 5
  let truth ←
    if !hasValue then
      pure none
    else if ← chance 1 2 then
      pure (some
        { value := (List.range change).map (· + 1), fetchedAt := ← genOptionalTime
          invalidated := false })
    else
      genFetched count
  let folded ←
    if ← chance 1 4 then
      if ← chance 1 4 then
        pure (some none)
      else
        pure (some (some (← genValue count)))
    else
      pure none
  let landing ←
    if ← chance 1 2 then
      pure (some { number := (← below 3) + 1, fetchedAt := ← genOptionalTime })
    else
      pure none
  return {
    change := change
    mutation := ← genMutation change
    sentAt := ← genTime
    truth := truth
    replaced := hasValue && shape < 2
    folded := folded
    hasValue := hasValue
    answerUnknown := shape == 7
    landing := landing }

/-- The ids from 1 to `upTo`, each kept `num` times out of `den`, ascending or descending. -/
def genIds (upTo num den : Nat) : Gen (List ChangeId) := do
  let mut ids : List ChangeId := []
  for id in List.range upTo do
    if ← chance num den then
      ids := ids ++ [id + 1]
  if ← chance 1 2 then
    return ids.reverse
  else
    return ids

def genRow (id : ChangeId) : Gen Row := do
  return {
    id := id
    mutation := ← genMutation id
    status := ← pick RowStatus.queued [.sending, .failed, .sent, .sent, .sent, .discarded]
    sentAt := ← genOptionalTime
    committed := ← chance 1 4 }

def genKnown (id : ChangeId) : Gen Known := do
  return {
    id := id
    mutation := ← genMutation id
    kind := ← pick none [some .pending, some .handedOff, some .sent, some .failed, some .dropped] }

/-- One mixed case: up to four records, rows and known changes whose ids can overlap. -/
def genCase (number : Nat) : Gen Case := do
  let name := s!"random-{number}"
  let count ← below 5
  let mut records : List Record := []
  for index in List.range count do
    records := records ++ [← genRecord index count]
  let truth ←
    match records.getLast? with
    | some newest =>
      -- A third of the rows hold what the newest record wrote or folded.
      match ← below 6 with
      | 0 => pure (newest.truth.map fun fetched => { fetched with fetchedAt := some 1002000 })
      | 1 =>
        let time ← genOptionalTime
        pure ((newest.folded.getD none).map fun value =>
          ({ value := value, fetchedAt := time } : Fetched))
      | _ => genFetched count
    | none => genFetched count
  let read : TruthRead := { truth := truth, landings := ← below 4 }
  if ← chance 1 25 then
    return { name := name, read := read, slice := none }
  let mut rows : List Row := []
  for id in ← genIds (count + 3) 1 3 do
    rows := rows ++ [← genRow id]
  let mut known : List Known := []
  for id in ← genIds (count + 4) 1 4 do
    known := known ++ [← genKnown id]
  return { name := name, read := read, slice := some { rows, known, committed := records } }

/-- `count` cases from one seed. `run'` runs a `Gen` from a start state and gives its result. -/
def randomCases (count seed : Nat) : List Case :=
  let gen : Gen (List Case) := do
    let mut cases : Array Case := #[]
    for number in List.range count do
      cases := cases.push (← genCase number)
    return cases.toList
  (gen.run' seed).run

def allCases : List Case :=
  namedCases ++ landingGrid ++ valueGrid ++ rowGrid ++ randomCases 2500 20261229

/-! ## Generated file -/

/--
The text of `projection.txt`, or a message that names a branch no case takes. `Except String α` is
a result that is either an error message or an `α`, like Kotlin's `Result`. `throw` returns the
error from the `do` block.
-/
def projectionFile : Except String String := do
  let cases := allCases
  let tags := cases.map caseTags
  let mut lines : Array String :=
    #[ "# Generated by `lake exe gen-schedules` from data-core/lean. Do not edit."
     , "# case || name || input || the model's plan and value"
     , "# cover || branch || cases that take it" ]
  for c in cases do
    lines := lines.push (encodeCase c)
  for tag in requiredTags do
    let count := (tags.filter fun caseTags => caseTags.contains tag).length
    if count == 0 then
      throw s!"no projection case covers {tag}"
    lines := lines.push s!"cover || {tag} || {count}"
  lines := lines.push s!"total || {cases.length}"
  return "\n".intercalate lines.toList ++ "\n"

end DataCore.Projection
