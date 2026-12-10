ThisBuild / organization := "org.ossreviewtoolkit"
ThisBuild / version := "1.0.0"
ThisBuild / scalaVersion := "2.13.16"

lazy val root = (project in file("."))
  .aggregate(core, app)

lazy val core = project
  .settings(
    libraryDependencies ++= Seq(
      "com.fasterxml.jackson.core" % "jackson-databind" % "2.13.0",
      "com.fasterxml.jackson.module" %% "jackson-module-scala" % "2.15.0",
      "org.slf4j" % "slf4j-log4j12" % "2.0.9" % Runtime,
      "javax.servlet" % "javax.servlet-api" % "4.0.1" % Provided,
      "org.scalameta" %% "munit" % "1.0.0" % Test
    ),
    dependencyOverrides += "org.slf4j" % "slf4j-api" % "2.0.7",
    excludeDependencies += ExclusionRule("com.thoughtworks.paranamer", "paranamer")
  )

lazy val app = project
  .dependsOn(core % "compile->compile;test->test")
  .settings(
    libraryDependencies += "com.typesafe" % "config" % "1.4.3"
  )
