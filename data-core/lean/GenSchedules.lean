-- Copyright (C) 2026 Zac Sweers
-- SPDX-License-Identifier: Apache-2.0
import DataCore

/-!
Writes the files that the Kotlin model tests replay. Run it from `data-core/lean`:

    lake exe gen-schedules

The files go to `../src/jvmTest/resources/lean`, or to the directory given as the first argument.
The output depends only on the models, so two runs give the same bytes.
-/

open DataCore

/-- One file to write: its name and its text, or the reason it can't be built. -/
def files : List (String × Except String String) :=
  [ ("projection.txt", Projection.projectionFile),
    ("query_group.txt", QueryGroup.groupFile),
    ("outbox_lines.txt", OutboxLines.linesFile),
    ("outbox_retries.txt", OutboxRetries.retriesFile),
    ("outbox_store.txt", OutboxStore.storeFile),
    ("outbox_commit.txt", OutboxCommit.commitFile),
    ("runner.txt", Runner.runnerFile),
    ("query_fetch.txt", QueryFetch.fetchFile) ]

/--
`IO` marks a function that reads or writes the outside world, like a file. The returned number is
the process's exit code, and a code other than 0 fails the CI step.
-/
def main (args : List String) : IO UInt32 := do
  let dir := System.FilePath.mk (args.headD "../src/jvmTest/resources/lean")
  IO.FS.createDirAll dir
  for (name, content) in files do
    match content with
    | .ok text =>
      IO.FS.writeFile (dir / name) text
      IO.println s!"wrote {dir / name}"
    | .error message =>
      IO.eprintln s!"{name}: {message}"
      return 1
  return 0
