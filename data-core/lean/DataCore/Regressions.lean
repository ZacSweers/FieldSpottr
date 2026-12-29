-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore.Projection

/-!
# Regressions and accepted limits

Each theorem here names one input and states what a design does with it. A theorem about a broken
variant shows the bug. Its twin about the engine's design shows the fix on the same input. A
theorem about an accepted limit records a case the engine leaves as it is.

Every proof is `by decide`. `decide` asks Lean's kernel to compute the claim. The claim must come
out true, or the build fails. So each theorem is a test that runs at build time and covers exactly
the one input it names.
-/

namespace DataCore.Projection

/-- One millisecond in nanoseconds. -/
def ms : Time := 1000000

/-- How many copies of change `c` a value holds. Nothing stored holds none. -/
def copies (c : ChangeId) (stored : Option Fetched) : Nat :=
  ((stored.map (·.value)).getD []).count c

/-! ## A record with a value that lacks an earlier record (PR 656)

Two lines send one change each. Change 2 is sent at 1 ms, and a fetch that holds it lands at 2 ms.
Change 1 is sent at 3 ms. Its commit records a value with both changes, and then its base write
fails, so the row still lacks change 1. Then the commit of change 2 runs. The row was fetched after
that send, so the commit writes nothing.

The old commit still recorded the row's value on change 2's record. A record with a value tells a
view that the row holds every record before it, so the view stopped putting change 1 back.
-/

/-- The row after the fetch: it holds change 2 only. -/
def owedWriteRow : Fetched :=
  { value := [2], fetchedAt := some (2 * ms) }

/-- Change 1's record. Its value has both changes, and its write never reached the row. -/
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

A row is fetched at 1.0003 ms. Change 1 is sent and finishes at 1.0009 ms. Its commit folds the
change into the row and lands. Then another query over the same base row stores an answer that
left the server before the send. That answer was fetched at 1.0007 ms and lacks the change.

The old rule compared whole milliseconds, so the new row counted as the landed one and the view
dropped a confirmed change.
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

Change 1 is sent and finishes at 1.0005 ms. Its commit lands in a row fetched at 0.5 ms. A refresh
begins at 1.0008 ms, after the send, so its answer holds the change. The answer also holds change
9 from another client, so it differs from the committed value.

A store that keeps exact times records 1.0008 ms, which is after the send. A store that keeps whole
milliseconds records 1 ms, which is before it. The view then takes the row for one that lacks the
change and applies it again. An idempotent `apply` hides the second copy, and the change shows as
saving until the next fetch. The engine accepts this, since only exact times in the stores fix it.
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
