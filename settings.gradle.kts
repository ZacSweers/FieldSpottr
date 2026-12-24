// Copyright (C) 2024 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
dependencyResolutionManagement {
  repositories {
    val centralMirror = maven("https://maven-central.storage-download.googleapis.com/maven2/")
    val central = mavenCentral()
    exclusiveContent {
      forRepositories(centralMirror, central)
      filter {
        includeGroupByRegex("(app|jakarta|javax|junit|software|commons-(codec|io|logging))(\\..*)?")
        includeGroupAndSubgroups("co.touchlab")
        includeGroupByRegex(
          "com\\.(almworks|bugsnag|ibm|mikepenz|mohamedrejeb|slack|squareup|sun|willowtreeapps)(\\..*)?"
        )
        includeGroupByRegex(
          "com\\.google\\.(auto|code|errorprone|guava|j2objc|jimfs|maps|protobuf|testparameterinjector)(\\..*)?"
        )
        includeGroupAndSubgroups("dev.lysine")
        includeGroupAndSubgroups("dev.zacsweers")
        includeGroupAndSubgroups("io.github")
        includeGroupAndSubgroups("io.ktor")
        includeGroupByRegex("net\\.(harawata|java|sf)(\\..*)?")
        includeGroupByRegex(
          "org\\.(apache|bouncycastle|checkerframework|conscrypt|eclipse|glassfish|hamcrest|jetbrains|jspecify|junit|jvnet|opentest4j|ow2|robolectric|slf4j|sonatype|xerial|yaml)(\\..*)?"
        )
      }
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
    val centralMirror = maven("https://maven-central.storage-download.googleapis.com/maven2/")
    val central = mavenCentral()
    exclusiveContent {
      forRepositories(centralMirror, central)
      filter {
        includeGroupByRegex("(app|jakarta|javax|commons-(codec|io|logging))(\\..*)?")
        includeGroupByRegex("com\\.(bugsnag|github|google|googlecode|squareup|sun)(\\..*)?")
        includeGroupAndSubgroups("dev.lysine")
        includeGroupAndSubgroups("dev.zacsweers.metro")
        includeGroupAndSubgroups("net.java")
        includeGroupAndSubgroups("net.sf")
        includeGroupByRegex(
          "org\\.(apache|apfloat|bitbucket|bouncycastle|checkerframework|codehaus|eclipse|glassfish|jdom|jetbrains|jgrapht|jheaps|junit|jvnet|ow2|slf4j|sonatype|tensorflow)(\\..*)?"
        )
      }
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
