/*
 * Copyright (C) 2026 The ORT Project Copyright Holders <https://github.com/oss-review-toolkit/ort/blob/main/NOTICE>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * SPDX-License-Identifier: Apache-2.0
 * License-Filename: LICENSE
 */

package org.ossreviewtoolkit.sbt

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

import sbt._
import sbt.Keys._

object OrtExportPlugin extends AutoPlugin {
  override def trigger = allRequirements
  override def requires = plugins.JvmPlugin

  @transient val ortProjectReport = taskKey[Option[String]]("The resolved dependencies of this project as JSON for ORT.")
  @transient val ortProjectReports = taskKey[Seq[String]]("The ORT reports of the projects to export.")

  private val artifactConfigurations = Set("pom", "sources", "docs")

  override def globalSettings: Seq[OrtCompat.AnySetting] = Seq(
    ortProjectReport := None,
    ortProjectReports := Nil,
    commands += exportCommand
  )

  override def projectSettings: Seq[OrtCompat.AnySetting] = Seq(
    ortProjectReport := {
      val info = projectInfo.value
      val crossVersion = CrossVersion(scalaVersion.value, scalaBinaryVersion.value)
      val crossedId = crossVersion(projectID.value)
      val configurations = ivyConfigurations.value.filter(c => c.isPublic && !artifactConfigurations(c.name)).map(_.name).toSet

      val resolution = updateFull.result.value.toEither match {
        case Right(report) =>
          "configurations" -> Json.arr(report.configurations.filter(c => configurations(c.configuration.name)).map { c =>
            Json.obj(
              "name" -> Json.str(c.configuration.name),
              "modules" -> Json.arr(c.modules.filterNot(_.evicted).map(moduleJson))
            )
          })

        case Left(incomplete) =>
          "error" -> Json.str(Incomplete.linearize(incomplete).flatMap(_.directCause).map(_.toString).mkString("\n"))
      }

      Some(Json.obj(
        "id" -> Json.str(thisProjectRef.value.project),
        "baseDirectory" -> Json.str(baseDirectory.value.getAbsolutePath),
        "organization" -> Json.str(crossedId.organization),
        "name" -> Json.str(crossedId.name),
        "version" -> Json.str(crossedId.revision),
        "description" -> Json.str(info.description),
        "homepage" -> Json.opt(info.homepage.map(_.toString)),
        "licenses" -> Json.arr(OrtCompat.licenseNames(info).map(Json.str)),
        "developers" -> Json.arr(info.developers.map(d => Json.str(d.name))),
        "repositories" -> Json.arr(fullResolvers.value.collect { case r: MavenRepository => Json.str(r.root) }),
        "declaredModules" -> Json.arr(
          libraryDependencies.value.filter(isExposedToDependents).map(crossVersion).map(m => Json.str(s"${m.organization}:${m.name}"))
        ),
        resolution
      ))
    }
  )

  private def isExposedToDependents(module: ModuleID): Boolean =
    module.configurations.forall(_.split(';').exists(mapping => Set("compile", "runtime")(mapping.split("->").head.trim)))

  private def moduleJson(report: ModuleReport): String =
    Json.obj(
      "organization" -> Json.str(report.module.organization),
      "name" -> Json.str(report.module.name),
      "revision" -> Json.str(report.module.revision),
      "callers" -> Json.arr(report.callers.map { c =>
        Json.str(s"${c.caller.organization}:${c.caller.name}:${c.caller.revision}")
      }),
      "artifacts" -> Json.arr(report.artifacts.map { case (artifact, file) =>
        Json.obj(
          "classifier" -> Json.opt(artifact.classifier),
          "extension" -> Json.str(artifact.extension),
          "file" -> Json.str(file.getAbsolutePath)
        )
      })
    )

  private val exportCommand = Command.single("ortExportDependencies") { (state, outputFile) =>
    val extracted = Project.extract(state)
    val rootDirectory = new File(extracted.structure.root).getCanonicalFile.toPath
    val projects = extracted.structure.allProjectRefs.filter { ref =>
      ref.build.getScheme == "file" && new File(ref.build).getCanonicalFile.toPath.startsWith(rootDirectory)
    }

    val exportState = extracted.appendWithoutSession(
      Seq(Global / ortProjectReports := ortProjectReport.all(OrtCompat.projectFilter(projects)).value.flatten),
      state
    )

    val (nextState, reports) = Project.extract(exportState).runTask(Global / ortProjectReports, exportState)
    val json = Json.obj("projects" -> Json.arr(reports))
    Files.write(new File(outputFile).toPath, json.getBytes(StandardCharsets.UTF_8))
    nextState
  }

  private object Json {
    def str(s: String): String = {
      val sb = new StringBuilder("\"")
      s.foreach {
        case '"' => sb.append("\\\"")
        case '\\' => sb.append("\\\\")
        case '\n' => sb.append("\\n")
        case '\r' => sb.append("\\r")
        case '\t' => sb.append("\\t")
        case c if c < ' ' => sb.append("\\u%04x".format(c.toInt))
        case c => sb.append(c)
      }
      sb.append('"').toString
    }

    def opt(s: Option[String]): String = s.map(str).getOrElse("null")

    def arr(items: Seq[String]): String = items.mkString("[", ",", "]")

    def obj(fields: (String, String)*): String = fields.map { case (k, v) => str(k) + ":" + v }.mkString("{", ",", "}")
  }
}
