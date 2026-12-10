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

import org.apache.maven.project.ProjectBuildingException

import org.eclipse.aether.RepositoryException
import org.eclipse.aether.artifact.DefaultArtifact
import org.eclipse.aether.repository.RemoteRepository

import org.ossreviewtoolkit.model.Identifier
import org.ossreviewtoolkit.model.Issue
import org.ossreviewtoolkit.model.Package
import org.ossreviewtoolkit.model.PackageLinkage
import org.ossreviewtoolkit.model.createAndLogIssue
import org.ossreviewtoolkit.model.utils.DependencyHandler
import org.ossreviewtoolkit.model.utils.toPurl
import org.ossreviewtoolkit.plugins.packagemanagers.maven.utils.MavenSupport
import org.ossreviewtoolkit.plugins.packagemanagers.maven.utils.identifier
import org.ossreviewtoolkit.utils.common.collectMessages

private const val PACKAGE_TYPE = "Maven"

internal class SbtDependency(
    val module: SbtModule,
    val isProject: Boolean,
    val repositories: List<RemoteRepository>,
    dependencies: Lazy<List<SbtDependency>>
) {
    val dependencies by dependencies
}

internal fun SbtConfiguration.toDependencies(
    projectCoordinates: String,
    declaredModulesByBuildProject: Map<String, Set<String>>,
    repositories: List<RemoteRepository>,
    declaresDependency: (SbtModule, String) -> Boolean
): List<SbtDependency> {
    val buildProjectCoordinates = declaredModulesByBuildProject.keys
    val resolvedCoordinatesByName = modules.associate { "${it.organization}:${it.name}" to it.coordinates }

    val resolvedModules = modules.map { module ->
        module.copy(
            callers = module.callers.map { resolvedCoordinatesByName[it.substringBeforeLast(':')] ?: it }.distinct()
        )
    }

    val callersWithoutArtifacts = resolvedModules.flatMap { it.callers }.distinct().filterNot {
        it == projectCoordinates || it in resolvedCoordinatesByName.values || it in buildProjectCoordinates
    }.map { caller ->
        val (organization, name, revision) = caller.split(':', limit = 3)
        val moduleName = "$organization:$name"

        val declaringModules = resolvedModules.filter {
            it.coordinates !in buildProjectCoordinates && declaresDependency(it, moduleName)
        }.map { it.coordinates }

        val declaringProjects = declaredModulesByBuildProject.filter { (coordinates, declaredModules) ->
            moduleName in declaredModules &&
                (coordinates == projectCoordinates || coordinates in resolvedCoordinatesByName.values)
        }.keys

        SbtModule(
            organization,
            name,
            revision,
            callers = (declaringModules + declaringProjects).ifEmpty { listOf(projectCoordinates) },
            artifacts = emptyList()
        )
    }

    val modulesByCaller = (resolvedModules + callersWithoutArtifacts)
        .flatMap { module -> module.callers.map { it to module } }
        .groupBy({ it.first }, { it.second })

    val dependencies = mutableMapOf<String, SbtDependency>()

    fun dependencyFor(module: SbtModule): SbtDependency =
        dependencies.getOrPut(module.coordinates) {
            SbtDependency(
                module = module,
                isProject = module.coordinates in buildProjectCoordinates,
                repositories = repositories,
                dependencies = lazy { modulesByCaller[module.coordinates].orEmpty().map(::dependencyFor).distinct() }
            )
        }

    return modulesByCaller[projectCoordinates].orEmpty().map(::dependencyFor).distinct()
}

internal class SbtDependencyHandler(private val maven: Lazy<MavenSupport>) : DependencyHandler<SbtDependency> {
    override fun identifierFor(dependency: SbtDependency): Identifier =
        with(dependency.module) {
            Identifier(if (dependency.isProject) PROJECT_TYPE else PACKAGE_TYPE, organization, name, revision)
        }

    override fun dependenciesFor(dependency: SbtDependency): List<SbtDependency> = dependency.dependencies

    override fun linkageFor(dependency: SbtDependency): PackageLinkage =
        if (dependency.isProject) PackageLinkage.PROJECT_DYNAMIC else PackageLinkage.DYNAMIC

    override fun createPackage(dependency: SbtDependency, issues: MutableCollection<Issue>): Package? {
        if (dependency.isProject) return null

        val artifact = with(dependency.module) {
            val mainArtifact = artifacts.firstOrNull { it.classifier == null } ?: artifacts.firstOrNull()
            DefaultArtifact(organization, name, mainArtifact?.classifier, mainArtifact?.extension ?: "pom", revision)
        }

        return runCatching {
            maven.value.parsePackage(artifact, dependency.repositories)
        }.getOrElse { e ->
            if (e !is ProjectBuildingException && e !is RepositoryException) throw e

            issues += createAndLogIssue(
                source = SbtInspectorFactory.descriptor.displayName,
                message = "Could not get package information for dependency '${artifact.identifier()}': " +
                    e.collectMessages()
            )

            val id = identifierFor(dependency)
            Package.EMPTY.copy(id = id, purl = id.toPurl())
        }
    }
}
