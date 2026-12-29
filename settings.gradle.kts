// Copyright (C) 2024 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
dependencyResolutionManagement {
  repositories {
    // Use -Pfs_maven_local to try local publications before the same version on Central.
    val local =
      if (providers.gradleProperty("fs_maven_local").isPresent) {
        mavenLocal()
      } else {
        null
      }
    val centralMirror = maven("https://maven-central.storage-download.googleapis.com/maven2/")
    val central = mavenCentral()
    val snapshots =
      maven("https://central.sonatype.com/repository/maven-snapshots/") {
        name = "snapshots-maven-central"
        mavenContent { snapshotsOnly() }
      }
    val centralRepositories = listOfNotNull(local, centralMirror, central, snapshots).toTypedArray()
    exclusiveContent {
      forRepositories(*centralRepositories)
      filter {
        includeGroupAndSubgroups("app.cash")
        includeGroupAndSubgroups("co.touchlab")
        includeGroupAndSubgroups("com.almworks")
        includeGroupAndSubgroups("com.bugsnag")
        includeGroupAndSubgroups("com.google.auto")
        includeGroupAndSubgroups("com.google.code")
        includeGroupAndSubgroups("com.google.errorprone")
        includeGroupAndSubgroups("com.google.guava")
        includeGroupAndSubgroups("com.google.j2objc")
        includeGroupAndSubgroups("com.google.jimfs")
        includeGroupAndSubgroups("com.google.maps")
        includeGroupAndSubgroups("com.google.protobuf")
        includeGroupAndSubgroups("com.google.re2j")
        includeGroupAndSubgroups("com.google.testparameterinjector")
        includeGroupAndSubgroups("com.ibm")
        includeGroupAndSubgroups("com.mikepenz")
        includeGroupAndSubgroups("com.mohamedrejeb")
        includeGroupAndSubgroups("com.slack")
        includeGroupAndSubgroups("com.squareup")
        includeGroupAndSubgroups("com.sun")
        includeGroupAndSubgroups("com.willowtreeapps")
        includeGroupAndSubgroups("commons-codec")
        includeGroupAndSubgroups("commons-io")
        includeGroupAndSubgroups("commons-logging")
        includeGroupAndSubgroups("dev.lysine")
        includeGroupAndSubgroups("dev.zacsweers")
        includeGroupAndSubgroups("io.github")
        includeGroupAndSubgroups("io.ktor")
        includeGroupAndSubgroups("jakarta")
        includeGroupAndSubgroups("javax")
        includeGroupAndSubgroups("junit")
        includeGroupAndSubgroups("net.bytebuddy")
        includeGroupAndSubgroups("net.harawata")
        includeGroupAndSubgroups("net.java")
        includeGroupAndSubgroups("net.sf")
        includeGroupAndSubgroups("org.apache")
        includeGroupAndSubgroups("org.bouncycastle")
        includeGroupAndSubgroups("org.checkerframework")
        includeGroupAndSubgroups("org.conscrypt")
        includeGroupAndSubgroups("org.eclipse")
        includeGroupAndSubgroups("org.glassfish")
        includeGroupAndSubgroups("org.hamcrest")
        includeGroupAndSubgroups("org.jspecify")
        includeGroupAndSubgroups("org.junit")
        includeGroupAndSubgroups("org.jvnet")
        includeGroupAndSubgroups("org.opentest4j")
        includeGroupAndSubgroups("org.ow2")
        includeGroupAndSubgroups("org.robolectric")
        includeGroupAndSubgroups("org.slf4j")
        includeGroupAndSubgroups("org.sonatype")
        includeGroupAndSubgroups("org.xerial")
        includeGroupAndSubgroups("org.yaml")
        includeGroupAndSubgroups("software")
      }
    }

    val composeDev = maven("https://redirector.kotlinlang.org/maven/compose-dev/")
    exclusiveContent {
      forRepositories(*centralRepositories, composeDev)
      filter { includeGroupAndSubgroups("org.jetbrains") }
    }

    exclusiveContent {
      forRepository { google() }
      filter {
        includeGroupAndSubgroups("androidx")
        includeGroupAndSubgroups("com.android")
        includeGroupAndSubgroups("com.google.android")
      }
    }
  }
}

pluginManagement {
  includeBuild("build-logic")
  repositories {
    val local =
      if (providers.gradleProperty("fs_maven_local").isPresent) {
        mavenLocal()
      } else {
        null
      }
    val centralMirror = maven("https://maven-central.storage-download.googleapis.com/maven2/")
    val central = mavenCentral()
    val snapshots =
      maven("https://central.sonatype.com/repository/maven-snapshots/") {
        name = "snapshots-maven-central"
        mavenContent { snapshotsOnly() }
      }
    val centralRepositories = listOfNotNull(local, centralMirror, central, snapshots).toTypedArray()
    exclusiveContent {
      forRepositories(*centralRepositories)
      filter {
        includeGroupAndSubgroups("app.cash")
        includeGroupAndSubgroups("com.bugsnag")
        includeGroupAndSubgroups("com.github")
        includeGroupAndSubgroups("com.google")
        includeGroupAndSubgroups("com.googlecode")
        includeGroupAndSubgroups("com.squareup")
        includeGroupAndSubgroups("com.sun")
        includeGroupAndSubgroups("commons-codec")
        includeGroupAndSubgroups("commons-io")
        includeGroupAndSubgroups("commons-logging")
        includeGroupAndSubgroups("dev.lysine")
        includeGroupAndSubgroups("dev.zacsweers.metro")
        includeGroupAndSubgroups("jakarta")
        includeGroupAndSubgroups("javax")
        includeGroupAndSubgroups("net.java")
        includeGroupAndSubgroups("net.sf")
        includeGroupAndSubgroups("org.apache")
        includeGroupAndSubgroups("org.apfloat")
        includeGroupAndSubgroups("org.bitbucket")
        includeGroupAndSubgroups("org.bouncycastle")
        includeGroupAndSubgroups("org.checkerframework")
        includeGroupAndSubgroups("org.codehaus")
        includeGroupAndSubgroups("org.eclipse")
        includeGroupAndSubgroups("org.glassfish")
        includeGroupAndSubgroups("org.jdom")
        includeGroupAndSubgroups("org.jgrapht")
        includeGroupAndSubgroups("org.jheaps")
        includeGroupAndSubgroups("org.junit")
        includeGroupAndSubgroups("org.jvnet")
        includeGroupAndSubgroups("org.ow2")
        includeGroupAndSubgroups("org.slf4j")
        includeGroupAndSubgroups("org.sonatype")
        includeGroupAndSubgroups("org.tensorflow")
      }
    }

    val composeDev = maven("https://redirector.kotlinlang.org/maven/compose-dev/")
    exclusiveContent {
      forRepositories(*centralRepositories, composeDev)
      filter { includeGroupAndSubgroups("org.jetbrains") }
    }

    exclusiveContent {
      forRepository { google() }
      filter {
        includeGroupAndSubgroups("androidx")
        includeGroupAndSubgroups("com.android")
      }
    }

    val pluginPortalMirror = maven("https://cache-redirector.jetbrains.com/plugins.gradle.org/m2")
    val pluginPortal = gradlePluginPortal()
    exclusiveContent {
      forRepositories(pluginPortalMirror, pluginPortal)
      filter {
        includeGroup("com.gradle")
        includeGroup("com.mikepenz.aboutlibraries.plugin")
        includeModule("com.gradle.develocity", "com.gradle.develocity.gradle.plugin")
      }
    }
  }
}

plugins { id("com.gradle.develocity") version "4.6.2" }

develocity {
  buildScan {
    termsOfUseUrl = "https://gradle.com/terms-of-service"
    termsOfUseAgree = "yes"

    tag(if (System.getenv("CI").isNullOrBlank()) "Local" else "CI")

    obfuscation {
      username { "Redacted" }
      hostname { "Redacted" }
      ipAddresses { addresses -> addresses.map { "0.0.0.0" } }
    }
  }
}

rootProject.name = "field-spottr-root"

include(":android")

include(":data-core")

include(":data-core-testing")

include(":generator")

include(":models")

include(":shared")
