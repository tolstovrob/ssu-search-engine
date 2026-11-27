ThisBuild / scalaVersion := "3.3.7"
ThisBuild / organization := "habrsearch"
ThisBuild / version := "0.1.0-SNAPSHOT"
ThisBuild / scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked", "-release:21")

lazy val root = project.in(file("."))
  .aggregate(scraper)
  .settings(name := "habr-search", publish / skip := true)

lazy val scraper = project.in(file("scraper"))
  .settings(name := "habr-search-scraper")
