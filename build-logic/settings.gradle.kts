// Copyright (C) 2026 Zac Sweers
// SPDX-License-Identifier: Apache-2.0
pluginManagement {
  repositories {
    val centralMirror = maven("https://maven-central.storage-download.googleapis.com/maven2/")
    val central = mavenCentral()
    exclusiveContent {
      forRepositories(centralMirror, central)
      filter {
        includeGroupAndSubgroups("com.google")
        includeGroupAndSubgroups("org.jetbrains")
      }
    }

    val pluginPortalMirror = maven("https://cache-redirector.jetbrains.com/plugins.gradle.org/m2")
    val pluginPortal = gradlePluginPortal()
    exclusiveContent {
      forRepositories(pluginPortalMirror, pluginPortal)
      filter {
        includeGroupAndSubgroups("org.gradle")
      }
    }
  }
}

dependencyResolutionManagement {
  repositories {
    val centralMirror = maven("https://maven-central.storage-download.googleapis.com/maven2/")
    val central = mavenCentral()
    exclusiveContent {
      forRepositories(centralMirror, central)
      filter {
        includeGroupByRegex("(commons-(codec|io|logging)|jakarta|javax)(\\..*)?")
        includeGroupByRegex("com\\.(google|googlecode|squareup|sun)(\\..*)?")
        includeGroupAndSubgroups("dev.zacsweers")
        includeGroupAndSubgroups("net.java")
        includeGroupAndSubgroups("net.sf")
        includeGroupByRegex(
          "org\\.(apache|bitbucket|bouncycastle|checkerframework|eclipse|glassfish|jdom|jetbrains|junit|jvnet|ow2|slf4j|sonatype|tensorflow)(\\..*)?"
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
  }
  versionCatalogs { create("libs") { from(files("../gradle/libs.versions.toml")) } }
}

rootProject.name = "build-logic"
