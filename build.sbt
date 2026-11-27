ThisBuild / scalaVersion := "3.3.7"
ThisBuild / organization := "habrsearch"
ThisBuild / version := "0.1.0-SNAPSHOT"
ThisBuild / scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked", "-release:21")

lazy val root = project.in(file("."))
  .aggregate(scraper)
  .settings(name := "habr-search", publish / skip := true)

lazy val scraper = project.in(file("scraper"))
  .settings(
    name := "habr-search-scraper",
    Compile / run / fork := true,
    Compile / run / baseDirectory := (ThisBuild / baseDirectory).value,
    libraryDependencies ++= Seq(
      "org.jsoup" % "jsoup" % "1.21.2",
      "io.circe" %% "circe-core" % "0.14.15",
      "io.circe" %% "circe-parser" % "0.14.15",
      "com.github.crawler-commons" % "crawler-commons" % "1.4",
      "org.xerial" % "sqlite-jdbc" % "3.50.3.0",
      "org.slf4j" % "slf4j-simple" % "2.0.17" % Runtime,
      "org.scalameta" %% "munit" % "1.1.1" % Test
    )
  )
