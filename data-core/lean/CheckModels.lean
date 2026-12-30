-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore

/-!
Runs the bounded searches of the models and prints what each one found. Run it from
`data-core/lean`:

    lake exe check-models

A search is a compiled program, so it covers far more inputs than a `by decide` theorem can. Its
result is the program's word, with no proof behind it, and it says nothing about inputs outside
the bound.
-/

open DataCore

def main : IO UInt32 := do
  let mut failed := false
  for finding in
      Runner.runnerFindings ++ Runner.refinementFindings ++ ReleaseTail.releaseTailFindings ++
        QueryFetch.fetchFindings ++ OutboxLines.linesFindings ++
        OutboxRetries.retriesFindings ++ OutboxStore.storeFindings ++
        OutboxCommit.commitFindings ++
        QueryGroup.groupFindings ++
        QueryGroup.refinementFindings ++ Projection.lawFindings do
    if finding.ok then
      IO.println s!"ok    {finding.line}"
    else
      IO.println s!"FAIL  {finding.line}"
      failed := true
  if failed then
    return 1
  else
    return 0
