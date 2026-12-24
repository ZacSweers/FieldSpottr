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
        includeGroupAndSubgroups("com.google")
        includeGroupAndSubgroups("com.googlecode")
        includeGroupAndSubgroups("com.squareup")
        includeGroupAndSubgroups("com.sun")
        includeGroupAndSubgroups("commons-codec")
        includeGroupAndSubgroups("commons-io")
        includeGroupAndSubgroups("commons-logging")
        includeGroupAndSubgroups("dev.zacsweers")
        includeGroupAndSubgroups("jakarta")
        includeGroupAndSubgroups("javax")
        includeGroupAndSubgroups("net.java")
        includeGroupAndSubgroups("net.sf")
        includeGroupAndSubgroups("org.apache")
        includeGroupAndSubgroups("org.bitbucket")
        includeGroupAndSubgroups("org.bouncycastle")
        includeGroupAndSubgroups("org.checkerframework")
        includeGroupAndSubgroups("org.eclipse")
        includeGroupAndSubgroups("org.glassfish")
        includeGroupAndSubgroups("org.jdom")
        includeGroupAndSubgroups("org.jetbrains")
        includeGroupAndSubgroups("org.junit")
        includeGroupAndSubgroups("org.jvnet")
        includeGroupAndSubgroups("org.ow2")
        includeGroupAndSubgroups("org.slf4j")
        includeGroupAndSubgroups("org.sonatype")
        includeGroupAndSubgroups("org.tensorflow")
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
