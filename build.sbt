ThisBuild / scalaVersion := "3.3.7"
ThisBuild / organization := "habrsearch"
ThisBuild / version := "0.1.0-SNAPSHOT"
ThisBuild / scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked", "-release:21")

lazy val root = project.in(file("."))
  .aggregate(scraper, core, cli, evaluation, api, inference, webClient, mcp)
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

lazy val luceneVersion = "9.12.3"

lazy val core = project.in(file("core"))
  .settings(
    name := "habr-search-core",
    libraryDependencies ++=
      Seq("core", "analysis-common", "highlighter", "join", "facet", "suggest")
        .map(module => "org.apache.lucene" % s"lucene-$module" % luceneVersion) ++ Seq(
        "io.circe" %% "circe-parser" % "0.14.15",
        "org.scalameta" %% "munit" % "1.1.1" % Test
      )
  )

lazy val cli = project.in(file("cli"))
  .dependsOn(core)
  .settings(
    name := "habr-search-cli",
    libraryDependencies += "org.jsoup" % "jsoup" % "1.21.2",
    Compile / run / fork := true,
    Compile / run / baseDirectory := (ThisBuild / baseDirectory).value
  )

lazy val evaluation = project.in(file("eval"))
  .dependsOn(core)
  .settings(
    name := "habr-search-eval",
    Compile / run / fork := true,
    Compile / run / baseDirectory := (ThisBuild / baseDirectory).value
  )

lazy val api = project.in(file("api"))
  .dependsOn(core, evaluation, mcp)
  .settings(
    name := "habr-search-api",
    Compile / unmanagedResourceDirectories += (ThisBuild / baseDirectory).value / "web",
    Compile / resourceGenerators += Def.task {
      (webClient / Compile / fastLinkJS).value
      val linked = (webClient / Compile / fastLinkJS / scalaJSLinkerOutputDirectory).value / "main.js"
      val target = (Compile / resourceManaged).value / "workspace.js"
      IO.copyFile(linked, target)
      Seq(target)
    }.taskValue,
    Compile / run / fork := true,
    Compile / run / baseDirectory := (ThisBuild / baseDirectory).value
  )

lazy val inference = project.in(file("inference"))
  .dependsOn(core)
  .settings(
    name := "habr-search-inference",
    Compile / run / fork := true,
    Compile / run / baseDirectory := (ThisBuild / baseDirectory).value,
    libraryDependencies ++= Seq(
      "ai.djl.huggingface" % "tokenizers" % "0.36.0",
      "com.microsoft.onnxruntime" % "onnxruntime" % "1.23.2",
      "com.fasterxml.jackson.core" % "jackson-core" % "2.19.2",
      "org.xerial" % "sqlite-jdbc" % "3.50.3.0",
      "org.slf4j" % "slf4j-simple" % "2.0.17" % Runtime
    )
  )

lazy val webClient = project.in(file("web-client"))
  .enablePlugins(ScalaJSPlugin)
  .settings(
    name := "habr-search-web-client",
    scalaJSUseMainModuleInitializer := true,
    scalaJSLinkerConfig ~= (_.withSourceMap(false)),
    libraryDependencies += "org.scala-js" %%% "scalajs-dom" % "2.8.0"
  )

lazy val stageMcp = taskKey[File]("Write a Java argument file for the MCP stdio launcher")

lazy val mcp = project.in(file("mcp"))
  .settings(
    name := "habr-search-mcp",
    libraryDependencies += "io.circe" %% "circe-parser" % "0.14.15",
    stageMcp := {
      val entries = (Runtime / fullClasspath).value.map(_.data.getAbsolutePath)
      val quote = 34.toChar.toString
      val slash = 92.toChar.toString
      val classpath = entries.mkString(java.io.File.pathSeparator).replace(slash, slash + slash).replace(quote, slash + quote)
      val targetFile = target.value / "mcp-launch.args"
      IO.writeLines(targetFile, Seq("-cp", quote + classpath + quote, "habrsearch.mcp.bridge"))
      streams.value.log.info(targetFile.getAbsolutePath)
      targetFile
    }
  )
