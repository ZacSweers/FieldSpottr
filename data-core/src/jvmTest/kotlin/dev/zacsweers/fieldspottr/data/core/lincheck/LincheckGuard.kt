// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.lincheck

import java.io.File
import java.io.RandomAccessFile

/**
 * Runs [block], which is one Lincheck run, and fails if Lincheck's log shows that the run proves
 * less than its result claims.
 *
 * Lincheck 4.0 can lose track of a coroutine's calls. It then logs an `[ERROR]` line, goes on, and
 * can still report a pass. A pass after such an error proves nothing, and the log is the only place
 * that tells of it. The `lincheckTest` Gradle task points Lincheck's log at a file with the
 * `lincheck.logFile` system property, and this reads what the run added to it. The task deletes an
 * earlier run's file before the tests start, so the file holds this JVM's lines only.
 *
 * Lincheck also runs a class it can't rewrite as it is, and logs a warning. It tries no thread
 * switch inside such a class, so a race over that class's code passes unchecked. Lincheck keeps its
 * rewritten classes between runs, and nothing here can tell which later runs a failed class
 * reaches. So this fails on that warning from any earlier run in the JVM too.
 *
 * The log is read when [block] throws as well, and a problem found there is thrown in place of what
 * [block] threw. A test that expects its Lincheck run to fail would otherwise take the failure of a
 * run that went wrong for the one it expects.
 *
 * The class check reads warnings, which Lincheck logs by default. A `lincheck.logLevel` of ERROR or
 * OFF hides them and fails the run.
 */
internal fun failOnLincheckError(block: () -> Unit) {
  val path =
    checkNotNull(System.getProperty(LOG_FILE_PROPERTY)) {
      "Run Lincheck tests with the :data-core:lincheckTest Gradle task, which sets the " +
        "$LOG_FILE_PROPERTY system property"
    }
  val level = System.getProperty(LOG_LEVEL_PROPERTY)?.uppercase()
  check(level !in LEVELS_WITHOUT_WARNINGS) {
    "$LOG_LEVEL_PROPERTY is $level, which hides the warnings this check reads"
  }
  failOnLogProblem(File(path), block)
}

/** Runs [block] and fails if [log] then shows a problem. [failOnLincheckError] says which. */
internal fun failOnLogProblem(log: File, block: () -> Unit) {
  // Lincheck creates the file when it first logs, so it can be missing here
  val before = log.length()
  val thrown = runCatching(block).exceptionOrNull()
  val problem = problemIn(log, before)
  if (problem != null) {
    val failure = AssertionError(problem)
    thrown?.let(failure::addSuppressed)
    throw failure
  }
  if (thrown != null) {
    throw thrown
  }
}

/**
 * The problem that [log] shows for a run that began when the file was [before] bytes long: an error
 * line since then, or a class without instrumentation from any run.
 */
private fun problemIn(log: File, before: Long): String? {
  if (!log.exists()) {
    return null
  }
  // A file that got shorter was started over, so all of it is new
  val from =
    if (log.length() < before) {
      0
    } else {
      before
    }
  val added =
    RandomAccessFile(log, "r").use { file ->
      file.seek(from)
      ByteArray((file.length() - from).toInt()).also(file::readFully).decodeToString()
    }
  val error = added.lineSequence().firstOrNull { it.startsWith(ERROR_TAG) }
  if (error != null) {
    return "Lincheck logged an internal error, so this run proves nothing: $error (see $log)"
  }
  val unchecked = log.useLines { lines ->
    lines.firstOrNull { line -> UNCHECKED_CLASS.any { it in line } }
  }
  if (unchecked != null) {
    return "Lincheck couldn't rewrite a class, so it checks no thread switch inside it: " +
      "$unchecked. The first test that fails with this message loaded the class. Run that race " +
      "with modelChecked = false (see $log)"
  }
  return null
}

private const val LOG_FILE_PROPERTY = "lincheck.logFile"
private const val LOG_LEVEL_PROPERTY = "lincheck.logLevel"
private const val ERROR_TAG = "[ERROR]"

/**
 * The values of `lincheck.logLevel` that log no warning. Every other value logs them, since
 * Lincheck reads one it doesn't know as WARN.
 */
private val LEVELS_WITHOUT_WARNINGS = setOf("ERROR", "OFF")

/**
 * What Lincheck 4.0 logs for a class that it runs without its own instrumentation: the first when
 * its rewrite of a class throws, the second when the JVM refuses the rewritten class.
 *
 * The second reads "Failed to retransform classes in batch", and says that Lincheck retries each
 * class. No line follows when the retry returns, but the class is still unchanged. Lincheck
 * rewrites a class when something asks for it, the failed batch used that request up, and so the
 * retry hands the JVM the class as it was.
 */
private val UNCHECKED_CLASS = listOf("Unable to transform", "Failed to retransform")
