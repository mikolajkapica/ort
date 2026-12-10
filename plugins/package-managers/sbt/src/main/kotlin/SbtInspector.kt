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

package org.ossreviewtoolkit.plugins.packagemanagers.sbt

import java.io.File
import java.util.Properties

import org.apache.logging.log4j.kotlin.logger
import org.apache.maven.model.io.xpp3.MavenXpp3Reader

import org.eclipse.aether.artifact.Artifact
import org.eclipse.aether.repository.RemoteRepository
import org.eclipse.aether.repository.WorkspaceReader
import org.eclipse.aether.repository.WorkspaceRepository

import org.ossreviewtoolkit.analyzer.PackageManager
import org.ossreviewtoolkit.analyzer.PackageManagerFactory
import org.ossreviewtoolkit.analyzer.PackageManagerResult
import org.ossreviewtoolkit.downloader.VersionControlSystem
import org.ossreviewtoolkit.model.Identifier
import org.ossreviewtoolkit.model.Project
import org.ossreviewtoolkit.model.ProjectAnalyzerResult
import org.ossreviewtoolkit.model.VcsInfo
import org.ossreviewtoolkit.model.config.AnalyzerConfiguration
import org.ossreviewtoolkit.model.config.Excludes
import org.ossreviewtoolkit.model.config.Includes
import org.ossreviewtoolkit.model.createAndLogIssue
import org.ossreviewtoolkit.model.utils.DependencyGraphBuilder
import org.ossreviewtoolkit.model.utils.isScopeIncluded
import org.ossreviewtoolkit.plugins.api.OrtPlugin
import org.ossreviewtoolkit.plugins.api.PluginDescriptor
import org.ossreviewtoolkit.plugins.packagemanagers.maven.utils.MavenSupport
import org.ossreviewtoolkit.utils.common.div
import org.ossreviewtoolkit.utils.common.extractResource
import org.ossreviewtoolkit.utils.common.safeMkdirs
import org.ossreviewtoolkit.utils.ort.createOrtTempDir
import org.ossreviewtoolkit.utils.ort.ortToolsDirectory

import org.semver4j.Semver

private val POM_GROUP_ID_PROPERTIES = setOf("\${project.groupId}", "\${pom.groupId}", "\${groupId}")

private val PLUGIN_SOURCES = listOf(
    "shared/OrtExportPlugin.scala",
    "scala-2.12/OrtCompat.scala",
    "scala-3/OrtCompat.scala"
)

@OrtPlugin(
    displayName = "SBT Inspector",
    summary = "The SBT package manager for Scala, reporting the dependencies as resolved by SBT itself.",
    factory = PackageManagerFactory::class
)
class SbtInspector(
    override val descriptor: PluginDescriptor = SbtInspectorFactory.descriptor,
    private val config: SbtConfig
) : PackageManager(PROJECT_TYPE) {
    override val globsForDefinitionFiles = listOf("build.sbt")

    private val cacheReader = SbtCacheReader()
    private val mavenSupport = lazy { MavenSupport(cacheReader) }
    private val graphBuilder = DependencyGraphBuilder(SbtDependencyHandler(mavenSupport))

    private val buildDirectories = mutableSetOf<File>()
    private val projectDirectories = mutableSetOf<File>()
    private val pomDependencies = mutableMapOf<String, Set<String>>()

    override fun mapDefinitionFiles(
        analysisRoot: File,
        definitionFiles: List<File>,
        analyzerConfig: AnalyzerConfiguration
    ): List<File> = definitionFiles.sortedBy { file -> file.invariantSeparatorsPath.count { it == '/' } }

    override fun afterResolution(analysisRoot: File, definitionFiles: List<File>) {
        if (mavenSupport.isInitialized()) mavenSupport.value.close()
    }

    override fun resolveDependencies(
        analysisRoot: File,
        definitionFile: File,
        excludes: Excludes,
        includes: Includes,
        analyzerConfig: AnalyzerConfiguration,
        labels: Map<String, String>
    ): List<ProjectAnalyzerResult> {
        val buildDirectory = definitionFile.parentFile.canonicalFile

        if (buildDirectories.any { buildDirectory.startsWith(it) }) {
            if (buildDirectory !in projectDirectories) {
                logger.warn { "Ignoring '$definitionFile' as it belongs to none of the analyzed SBT projects." }
            }

            return emptyList()
        }

        buildDirectories += buildDirectory

        val export = exportDependencies(definitionFile.parentFile)
        cacheReader.addRepositoryRoots(export)
        export.projects.mapTo(projectDirectories) { File(it.baseDirectory).canonicalFile }

        val declaredModulesByBuildProject = export.projects.associate { it.coordinates to it.declaredModules }

        return export.projects.map { project ->
            val projectId = Identifier(projectType, project.organization, project.name, project.version)
            val repositories = project.repositories.map { RemoteRepository.Builder(it, "default", it).build() }

            project.configurations.filter { isScopeIncluded(it.name, excludes, includes) }.forEach { configuration ->
                val dependencies = configuration.toDependencies(
                    project.coordinates,
                    declaredModulesByBuildProject,
                    repositories
                ) { module, dependency -> dependency in pomDependenciesOf(module) }

                graphBuilder.addDependencies(projectId, configuration.name, dependencies)
            }

            val baseDirectory = File(project.baseDirectory)

            ProjectAnalyzerResult(
                project = Project(
                    id = projectId,
                    definitionFilePath = VersionControlSystem.getPathInfo(baseDirectory / "build.sbt").path,
                    authors = project.developers,
                    declaredLicenses = project.licenses,
                    vcs = VcsInfo.EMPTY,
                    vcsProcessed = processProjectVcs(baseDirectory),
                    description = project.description,
                    homepageUrl = project.homepage.orEmpty(),
                    scopeNames = graphBuilder.scopesFor(projectId)
                ),
                packages = emptySet(),
                issues = listOfNotNull(
                    project.error?.let {
                        createAndLogIssue(
                            source = descriptor.displayName,
                            message = "Could not resolve the dependencies of SBT project '${project.id}': $it"
                        )
                    }
                )
            )
        }
    }

    override fun createPackageManagerResult(projectResults: Map<File, List<ProjectAnalyzerResult>>) =
        PackageManagerResult(projectResults, graphBuilder.build(), graphBuilder.packages())

    private fun pomDependenciesOf(module: SbtModule): Set<String> =
        pomDependencies.getOrPut(module.coordinates) {
            val pomFile = module.artifacts.firstOrNull()?.let {
                File(it.file).resolveSibling("${module.name}-${module.revision}.pom")
            }

            val model = pomFile?.takeIf { it.isFile }?.let { file ->
                runCatching { file.inputStream().use { MavenXpp3Reader().read(it) } }.getOrNull()
            }

            model?.dependencies.orEmpty().mapTo(mutableSetOf()) { dependency ->
                val groupId = dependency.groupId.takeUnless { it in POM_GROUP_ID_PROPERTIES } ?: module.organization
                "$groupId:${dependency.artifactId}"
            }
        }

    private fun exportDependencies(workingDir: File): SbtExport {
        val pluginDir = ortToolsDirectory / descriptor.id / "sbt-plugin"
        PLUGIN_SOURCES.forEach {
            extractResource("/sbt-plugin/$it", (pluginDir / it).apply { parentFile.safeMkdirs() })
        }

        val outputDir = createOrtTempDir()
        val exportFile = outputDir / "dependencies.json"

        val pluginSbtFile = (workingDir / "target" / "ort-plugin.sbt").apply {
            parentFile.safeMkdirs()

            val sources = pluginDir.invariantSeparatorsPath
            writeText(
                """
                Compile / unmanagedSourceDirectories ++= Seq(
                  file("$sources/shared"),
                  file("$sources/scala-" + scalaBinaryVersion.value)
                )
                """.trimIndent()
            )
        }

        return try {
            SbtRunner(workingDir, config).run(
                *listOfNotNull("--server".takeIf { usesSbt2(workingDir) }).toTypedArray(),
                quoteOnWindows("--addPluginSbtFile=${pluginSbtFile.relativeTo(workingDir).invariantSeparatorsPath}"),
                "ortExportDependencies ${exportFile.invariantSeparatorsPath}"
            )

            parseSbtExport(exportFile)
        } finally {
            pluginSbtFile.delete()
            outputDir.deleteRecursively()
        }
    }

    private fun usesSbt2(workingDir: File): Boolean {
        val buildProperties = workingDir / "project" / "build.properties"
        val sbtVersion = config.sbtVersion
            ?: buildProperties.takeIf { it.isFile }?.inputStream()?.use { Properties().apply { load(it) } }
                ?.getProperty("sbt.version")
            ?: SbtCommand.run(workingDir, "--script-version").takeIf { it.isSuccess }?.stdout?.trim()

        return sbtVersion?.let { Semver.coerce(it) }?.let { it.major >= 2 } == true
    }
}

private class SbtCacheReader : WorkspaceReader {
    private val workspaceRepository = WorkspaceRepository("sbt/remote-artifacts")
    private val repositoryRoots = mutableSetOf<File>()

    fun addRepositoryRoots(export: SbtExport) {
        export.projects.flatMap { it.configurations }.flatMap { it.modules }.forEach { module ->
            val moduleDir = "${module.organization.replace('.', '/')}/${module.name}/${module.revision}"

            module.artifacts.forEach { artifact ->
                val artifactDir = File(artifact.file).parentFile.invariantSeparatorsPath
                artifactDir.takeIf { it.endsWith("/$moduleDir") }?.also {
                    repositoryRoots += File(it.removeSuffix("/$moduleDir"))
                }
            }
        }
    }

    override fun findArtifact(artifact: Artifact): File? {
        val classifier = artifact.classifier.takeUnless { it.isNullOrEmpty() }?.let { "-$it" }.orEmpty()
        val path = "${artifact.groupId.replace('.', '/')}/${artifact.artifactId}/${artifact.version}/" +
            "${artifact.artifactId}-${artifact.version}$classifier.${artifact.extension}"

        return repositoryRoots.firstNotNullOfOrNull { root -> (root / path).takeIf { it.isFile } }
    }

    override fun findVersions(artifact: Artifact): List<String> =
        if (findArtifact(artifact) != null) listOf(artifact.version) else emptyList()

    override fun getRepository() = workspaceRepository
}
