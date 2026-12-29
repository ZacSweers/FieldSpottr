-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Projection

/-!
# Regressions and accepted limits

Each theorem here names one input and states what a design does with it. A theorem about a broken
variant shows the bug. Its twin shows the fix. For a broken rule that's the engine's rule on the
same input. For the record of PR 656 the input itself was the bug, so the twin uses the record the
engine builds now. A theorem about an accepted limit records a case the engine leaves as it is.

Every proof is `by decide`. `decide` asks Lean's kernel to compute the claim. The claim must come
out true, or the build fails. So each theorem is a test that runs at build time and covers exactly
the one input it names.
-/

namespace DataCore.Projection

/-- One millisecond in nanoseconds. -/
def ms : Time := 1000000

/-! ## A record with a value that lacks an earlier record (PR 656)

The input has the shape that the engine test "a commit retry on another line never hides a sent
change whose commit is owed" (`OptimisticQueryStoreLinesTest`) reaches. Change 2 is C in that test
and change 1 is B.

Two lines send one change each. Change 2 is sent at 1 ms, and the row comes from a fetch at 2 ms
that holds it. Change 1 is sent at 3 ms. Its record has a value with both changes, and the row
still lacks change 1, as it does while the commit's write is owed. The record of change 2 comes
last, from a commit that wrote nothing since the row was fetched after its send.

The old commit still put the row's value on change 2's record. A record with a value tells a view
that the row holds every record before it, so the view stopped putting change 1 back.
-/

/-- The row after the fetch: it holds change 2 only. -/
def owedWriteRow : Fetched :=
  { value := [2], fetchedAt := some (2 * ms) }

/-- Change 1's record. Its value has both changes, and the row lacks change 1. -/
def owedWriteRecord : Record :=
  { change := 1, mutation := .add 1, sentAt := 3 * ms
    truth := some { value := [1, 2], fetchedAt := some (2 * ms) }, replaced := false }

/-- Change 2's record as the old commit built it, with the row's value. -/
def alreadyFetchedWithValue : Record :=
  { change := 2, mutation := .add 2, sentAt := 1 * ms, truth := some owedWriteRow
    replaced := false }

/-- Change 2's record as the engine builds it now, with no value. -/
def alreadyFetchedWithoutValue : Record :=
  { change := 2, mutation := .add 2, sentAt := 1 * ms, truth := none, replaced := false
    hasValue := false }

/-- With the old record, change 1 is gone from the view. -/
theorem alreadyFetchedWithValue_losesChange :
    copies 1
      (withSent .exact { truth := some owedWriteRow, landings := 0 }
        [owedWriteRecord, alreadyFetchedWithValue]) = 0 := by
  decide

/-- With the record the engine builds now, the view holds both changes once. -/
theorem alreadyFetchedWithoutValue_keepsChange :
    withSent .exact { truth := some owedWriteRow, landings := 0 }
        [owedWriteRecord, alreadyFetchedWithoutValue] =
      some { value := [1, 2], fetchedAt := some (2 * ms) } := by
  decide

/-! ## The whole-millisecond landing rule (replaced by `f30bb90`)

The input has the shape of the engine test "a fetch by another query from the same millisecond
still gets the change back" (`OptimisticQueryStoreRowEditTest`), with other times.

Change 1 is sent and finishes at 1.0009 ms, and its record says it landed in a row fetched at
1.0003 ms. The row that the view reads comes from another query's fetch at 1.0007 ms and lacks the
change. Both fetch times are in the same millisecond.

The old rule compared whole milliseconds, so the other query's row counted as the landed one and
the view dropped a sent change.
-/

/-- The other query's row: fetched in the landing's millisecond, without the change. -/
def otherQueryRow : Fetched :=
  { value := [], fetchedAt := some 1000700 }

/-- Change 1's record, landed in the row that was fetched at 1.0003 ms. -/
def landedRecord : Record :=
  { change := 1, mutation := .add 1, sentAt := 1000900
    truth := some { value := [1], fetchedAt := some 1000300 }, replaced := false
    landing := some { number := 1, fetchedAt := some 1000300 } }

/-- The old rule takes the other query's row for the landed one and loses the change. -/
theorem wholeMillisRule_losesConfirmedChange :
    copies 1
      (withSent .wholeMillis { truth := some otherQueryRow, landings := 1 } [landedRecord]) = 0 := by
  decide

/-- The exact rule sees another fetch time and puts the change back. -/
theorem exactRule_keepsConfirmedChange :
    copies 1
      (withSent .exact { truth := some otherQueryRow, landings := 1 } [landedRecord]) = 1 := by
  decide

/-! ## Accepted limit: a refresh in the send's own millisecond

This input is built for the model. No engine test has this shape.

Change 1 is sent and finishes at 1.0005 ms, and its record says it landed in a row fetched at
0.5 ms. The row that the view reads comes from a refresh that began at 1.0008 ms, after the send,
so it holds the change. It also holds change 9 from another client, so it differs from the value
on record.

A store that keeps exact times gives the row the time 1.0008 ms, which is after the send. A store
that keeps whole milliseconds gives it 1 ms, which is before the send. The view then takes the row
for one that lacks the change and applies it again. An idempotent `apply` hides the second copy.
The engine accepts this, since only exact times in the stores fix it.
-/

/-- Change 1's record, landed in the row from 0.5 ms. -/
def sameMillisRecord : Record :=
  { change := 1, mutation := .add 1, sentAt := 1000500
    truth := some { value := [1], fetchedAt := some 500000 }, replaced := false
    landing := some { number := 1, fetchedAt := some 500000 } }

/-- The refresh's answer with the time `fetchedAt` that the store kept for it. -/
def refreshedRow (fetchedAt : Time) : Fetched :=
  { value := [1, 9], fetchedAt := some fetchedAt }

/-- Over a store that keeps exact times, the view holds the change once. -/
theorem refreshInSendMilli_exactStore_once :
    copies 1
      (withSent .exact { truth := some (refreshedRow 1000800), landings := 1 }
        [sameMillisRecord]) = 1 := by
  decide

/-- Over a store that keeps whole milliseconds, the view applies the change a second time. -/
theorem refreshInSendMilli_milliStore_appliesAgain :
    copies 1
      (withSent .exact { truth := some (refreshedRow (cutTo ms 1000800)), landings := 1 }
        [sameMillisRecord]) = 2 := by
  decide

end DataCore.Projection
