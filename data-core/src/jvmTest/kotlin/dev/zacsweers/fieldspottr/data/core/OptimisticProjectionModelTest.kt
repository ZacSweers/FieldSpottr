// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThan
import assertk.assertions.isNotEmpty
import dev.zacsweers.fieldspottr.data.core.impl.CommittedMutation
import dev.zacsweers.fieldspottr.data.core.impl.FoldedValue
import dev.zacsweers.fieldspottr.data.core.impl.KeySlice
import dev.zacsweers.fieldspottr.data.core.impl.KnownMutation
import dev.zacsweers.fieldspottr.data.core.impl.Landing
import dev.zacsweers.fieldspottr.data.core.impl.MutationStatus
import dev.zacsweers.fieldspottr.data.core.impl.OptimisticProjection
import dev.zacsweers.fieldspottr.data.core.impl.OptimisticProjection.Planned
import dev.zacsweers.fieldspottr.data.core.impl.TruthRead
import kotlin.test.Test
import kotlin.time.Instant
import kotlinx.collections.immutable.PersistentMap
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.collections.immutable.toPersistentList

/**
 * Replays the cases of `lean/projection.txt` through [OptimisticProjection].
 *
 * The Lean model in `data-core/lean/DataCore/Projection.lean` wrote each case's plan and value, so
 * a failure here means the engine and the model disagree on that input. Either can be the wrong
 * one. `data-core/lean/DataCore/ProjectionCases.lean` builds the cases and documents the text form.
 * After a change to the model or the cases, run `lake exe gen-schedules` in `data-core/lean` to
 * write the file again.
 *
 * A value here is the sorted list of the change ids applied to it. So a change applied twice shows
 * as two copies of its id, which an idempotent `apply` would hide.
 */
class OptimisticProjectionModelTest {
  private val projection =
    OptimisticProjection<String, List<Int>, Change>(
      apply = ::applyChange,
      reportApply = { change, cause, _ ->
        throw AssertionError("apply threw for change ${change.value}", cause)
      },
    )

  @Test
  fun `the engine gives the plan and value of the model for every case`() {
    val lines = resourceLines(FILE)
    val cases = lines.filter { it.startsWith("case || ") }.map(::parseCase)
    val failures = ArrayList<String>()
    for (case in cases) {
      val plan = projection.plan(case.read, case.slice)
      // A plan compares its start by identity, so each part is compared on its own.
      val actual = Expected(plan.start, plan.changes, projection.project(plan))
      if (actual != case.expected) {
        failures += "${case.name}: ${case.input}\n  model:  ${case.expected}\n  engine: $actual"
      }
    }
    val total = lines.single { it.startsWith("total || ") }.substringAfter("total || ").toInt()
    assertThat(cases.size, "cases replayed").isEqualTo(total)
    assertThat(total, "cases in the file").isGreaterThan(0)
    assertThat(failures.take(10), "${failures.size} cases differ, the first of them").isEmpty()
  }

  @Test
  fun `every branch the file names has a case`() {
    val counts =
      resourceLines(FILE)
        .filter { it.startsWith("cover || ") }
        .associate { line ->
          val (_, tag, count) = line.split(" || ")
          tag to count.toInt()
        }
    assertThat(counts.keys, "branches the file counts").isNotEmpty()
    assertThat(counts.filterValues { it == 0 }.keys, "branches without a case").isEmpty()
  }

  private companion object {
    const val FILE = "/lean/projection.txt"
  }
}

/** A change of the model: add one id to the value, or remove the value. */
private sealed interface Change {
  data class Add(val id: Int) : Change

  data object Clear : Change
}

/** One case of the file: its input, and what the model gives for it. */
private class Case(
  val name: String,
  val input: String,
  val read: TruthRead<List<Int>>,
  val slice: KeySlice<String, List<Int>, Change>?,
  val expected: Expected,
)

/** A plan's start and changes, and the value the plan projects to. */
private data class Expected(
  val start: Fetched<List<Int>>?,
  val changes: List<Planned<Change>>,
  val value: Fetched<List<Int>>?,
)

/** The one key every case uses. A slice holds one key's changes, so the key never matters. */
private const val KEY = "key"

/**
 * The model's `applyMutation`: an added id goes before the first id that isn't smaller, and a clear
 * removes the value.
 */
private fun applyChange(value: List<Int>?, change: Change): List<Int>? =
  when (change) {
    is Change.Add -> {
      val current = value.orEmpty()
      val index = current.indexOfFirst { change.id <= it }.takeIf { it >= 0 } ?: current.size
      current.subList(0, index) + change.id + current.subList(index, current.size)
    }
    Change.Clear -> null
  }

private fun resourceLines(path: String): List<String> {
  val stream =
    checkNotNull(OptimisticProjectionModelTest::class.java.getResourceAsStream(path)) {
      "missing test resource $path"
    }
  return stream.bufferedReader().use { it.readLines() }
}

private fun parseCase(line: String): Case {
  val (_, name, input, expected) = line.split(" || ")
  val fields = fieldsOf(input)
  val read = TruthRead(parseFetched(fields.getValue("T")), fields.getValue("L").toInt())
  val slice =
    if (fields.getValue("S") == "1") {
      KeySlice(
        rows = parseList(fields.getValue("R"), ::parseRow),
        known = parseKnown(fields.getValue("K")),
        committed = parseList(fields.getValue("C"), ::parseRecord).toPersistentList(),
      )
    } else {
      null
    }
  val result = fieldsOf(expected)
  return Case(
    name = name,
    input = input,
    read = read,
    slice = slice,
    expected =
      Expected(
        start = parseFetched(result.getValue("start")),
        changes = parseList(result.getValue("changes"), ::parsePlanned),
        value = parseFetched(result.getValue("value")),
      ),
  )
}

/** The `name=text` fields of one part of a line, by name. */
private fun fieldsOf(text: String): Map<String, String> =
  text.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }

private fun <T> parseList(text: String, parse: (String) -> T): List<T> =
  if (text == "_") {
    emptyList()
  } else {
    text.split('/').map(parse)
  }

private fun parseFlag(text: String): Boolean = text == "1"

private fun parseValue(text: String): List<Int> =
  if (text == "e") {
    emptyList()
  } else {
    text.split('.').map(String::toInt)
  }

/** A time in nanoseconds since the epoch, or null for `-`. */
private fun parseTime(text: String): Instant? =
  if (text == "-") {
    null
  } else {
    Instant.fromEpochSeconds(0, text.toLong())
  }

private fun parseFetched(text: String): Fetched<List<Int>>? {
  if (text == "-") {
    return null
  }
  val (value, time) = text.removeSuffix("!").split('@')
  return Fetched(parseValue(value), parseTime(time), invalidated = text.endsWith("!"))
}

private fun parseChange(text: String): Change =
  if (text == "c") {
    Change.Clear
  } else {
    Change.Add(text.removePrefix("a").toInt())
  }

private fun parseFold(text: String): FoldedValue<List<Int>>? =
  when (text) {
    "-" -> null
    "n" -> FoldedValue(null)
    else -> FoldedValue(Fetched(parseValue(text), fetchedAt = null))
  }

private fun parseLanding(text: String): Landing? {
  if (text == "-") {
    return null
  }
  val (number, time) = text.split('@')
  return Landing(number.toInt(), parseTime(time))
}

private fun parseRecord(text: String): CommittedMutation<String, List<Int>, Change> {
  val fields = text.split(',')
  return CommittedMutation(
    change = EntryId(fields[0]),
    key = KEY,
    mutation = parseChange(fields[1]),
    sentAt = checkNotNull(parseTime(fields[2])) { "a record needs a send time: $text" },
    truth = parseFetched(fields[3]),
    replaced = parseFlag(fields[4]),
    folded = parseFold(fields[5]),
    hasValue = parseFlag(fields[6]),
    answerUnknown = parseFlag(fields[7]),
    landing = parseLanding(fields[8]),
  )
}

private fun parseRow(text: String): OutboxEntry<KeyedMutation<String, Change>> {
  val fields = text.split(',')
  return OutboxEntry(
    id = EntryId(fields[0]),
    key = "line",
    payload = KeyedMutation(KEY, parseChange(fields[1])),
    status =
      when (val status = fields[2]) {
        "q" -> OutboxStatus.Queued
        "s" -> OutboxStatus.Sending
        "f" -> OutboxStatus.Failed("failed")
        "t" -> OutboxStatus.Sent
        "d" -> OutboxStatus.Discarded
        else -> error("unknown row status $status")
      },
    sentAt = parseTime(fields[3]),
    committed = parseFlag(fields[4]),
  )
}

/** The known changes in the order the file lists them, which is the order the set learned them. */
private fun parseKnown(text: String): PersistentMap<EntryId, KnownMutation<String, Change>> {
  val known = persistentMapOf<EntryId, KnownMutation<String, Change>>().builder()
  for (entry in parseList(text) { it.split(',') }) {
    val settled =
      when (val kind = entry[2]) {
        "-" -> null
        "p" -> MutationStatus.Pending
        "h" -> MutationStatus.HandedOff
        "s" -> MutationStatus.Sent
        "f" -> MutationStatus.Failed
        "d" -> MutationStatus.Dropped
        else -> error("unknown kind $kind")
      }
    known[EntryId(entry[0])] = KnownMutation(settled, KeyedMutation(KEY, parseChange(entry[1])))
  }
  return known.build()
}

private fun parsePlanned(text: String): Planned<Change> {
  val fields = text.split(',')
  return Planned(EntryId(fields[0]), parseChange(fields[1]), waits = parseFlag(fields[2]))
}
