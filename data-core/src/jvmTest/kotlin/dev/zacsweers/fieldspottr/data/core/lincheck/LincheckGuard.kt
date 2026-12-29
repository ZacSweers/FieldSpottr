// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
package dev.zacsweers.fieldspottr.data.core.lincheck

import java.io.File
import java.io.RandomAccessFile

/**
 * Runs [check], which is one Lincheck run, and fails if Lincheck's log shows that the run proves
 * less than a pass claims.
 *
 * Lincheck 4.0 can lose track of a coroutine's calls. It then logs an `[ERROR]` line, goes on, and
 * can still report a pass. A pass after such an error proves nothing, and the log is the only place
 * that tells of it. The build points Lincheck's log at a file with the `lincheck.logFile` system
 * property, and this reads what the run added to it.
 *
 * Lincheck also runs a class it can't rewrite as it is, and logs a warning. It tries no thread
 * switch inside such a class, so a race over that class's code passes unchecked. Lincheck rewrites
 * a class once for the whole test JVM, so this fails on that warning from any earlier run too.
 *
 * The class check reads warnings, which Lincheck logs by default. A `lincheck.logLevel` of ERROR or
 * OFF hides them and fails the run.
 */
internal fun failOnLincheckError(check: () -> Unit) {
  val path =
    checkNotNull(System.getProperty(LOG_FILE_PROPERTY)) {
      "Run Lincheck tests through Gradle, which sets the $LOG_FILE_PROPERTY system property"
    }
  val level = System.getProperty(LOG_LEVEL_PROPERTY)?.uppercase()
  check(level !in LEVELS_WITHOUT_WARNINGS) {
    "$LOG_LEVEL_PROPERTY is $level, which hides the warnings this check reads"
  }
  val log = File(path)
  // Lincheck creates the file when it first logs, so it can be missing here
  val before = log.length()
  check()
  // Lincheck empties the file when it first logs. A shorter file is all new, like a stale log that
  // the build couldn't delete.
  val from =
    if (log.length() < before) {
      0
    } else {
      before
    }
  val added =
    if (log.length() > from) {
      RandomAccessFile(log, "r").use { file ->
        file.seek(from)
        ByteArray((file.length() - from).toInt()).also(file::readFully).decodeToString()
      }
    } else {
      ""
    }
  added
    .lineSequence()
    .firstOrNull { it.startsWith(ERROR_TAG) }
    ?.let { line ->
      throw AssertionError(
        "Lincheck logged an internal error, so this run proves nothing: $line (see $log)"
      )
    }
  if (log.exists()) {
    log.useLines { lines ->
      lines
        .firstOrNull { line -> UNCHECKED_CLASS.any { it in line } }
        ?.let { line ->
          throw AssertionError(
            "Lincheck couldn't rewrite a class, so it checks no thread switch inside it: $line. " +
              "The first test that fails with this message loaded the class. Run that race with " +
              "modelChecked = false (see $log)"
          )
        }
    }
  }
}

private const val LOG_FILE_PROPERTY = "lincheck.logFile"
private const val LOG_LEVEL_PROPERTY = "lincheck.logLevel"
private const val ERROR_TAG = "[ERROR]"

/** The values of `lincheck.logLevel` that log no warning. Lincheck reads any other as WARN. */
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
