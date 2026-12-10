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

import io.kotest.core.spec.style.WordSpec
import io.kotest.matchers.collections.containExactly
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe

class SbtDependencyHandlerTest : WordSpec({
    "toDependencies()" should {
        "return the modules the project calls, with the modules they call as their dependencies" {
            val configuration = SbtConfiguration(
                "compile",
                listOf(
                    module("org.example:lib:1.0", callers = listOf(PROJECT)),
                    module("org.example:transitive:2.0", callers = listOf("org.example:lib:1.0"))
                )
            )

            configuration.dependencies().render() should containExactly(
                "org.example:lib:1.0 -> [org.example:transitive:2.0 -> []]"
            )
        }

        "not report a project of the build that does not depend on this configuration of the project" {
            val configuration = SbtConfiguration(
                "compile",
                listOf(
                    module(SIBLING, callers = emptyList()),
                    module("org.example:lib:1.0", callers = listOf(PROJECT))
                )
            )

            configuration.dependencies().render() should containExactly(
                "org.example:lib:1.0 -> []"
            )
        }

        "report a project of the build as a project with its own dependencies" {
            val configuration = SbtConfiguration(
                "test",
                listOf(
                    module(SIBLING, callers = listOf(PROJECT)),
                    module("org.example:lib:1.0", callers = listOf(SIBLING))
                )
            )

            val dependencies = configuration.dependencies()

            dependencies.render() should containExactly("$SIBLING -> [org.example:lib:1.0 -> []]")
            dependencies.single().isProject shouldBe true
            dependencies.single().dependencies.single().isProject shouldBe false
        }

        "keep the dependencies of a caller that SBT resolved without artifacts, like a relocation" {
            val configuration = SbtConfiguration(
                "runtime",
                listOf(module("org.example:relocated-to:1.0", callers = listOf("org.example:relocated:1.0")))
            )

            configuration.dependencies().render() should containExactly(
                "org.example:relocated:1.0 -> [org.example:relocated-to:1.0 -> []]"
            )
        }

        "attach a caller that SBT resolved without artifacts to the project of the build that declares it" {
            val configuration = SbtConfiguration(
                "test",
                listOf(
                    module(SIBLING, callers = listOf(PROJECT)),
                    module("org.example:relocated-to:1.0", callers = listOf("org.example:relocated:1.0"))
                )
            )

            val build = build(siblingDeclares = setOf("org.example:relocated"))

            configuration.dependencies(build).render() should containExactly(
                "$SIBLING -> [org.example:relocated:1.0 -> [org.example:relocated-to:1.0 -> []]]"
            )
        }

        "attach a caller that SBT resolved without artifacts to the module that declares it" {
            val configuration = SbtConfiguration(
                "compile",
                listOf(
                    module("org.example:lib:1.0", callers = listOf(PROJECT)),
                    module("org.example:relocated-to:1.0", callers = listOf("org.example:relocated:1.0"))
                )
            )

            val dependencies = configuration.dependencies { module, dependency ->
                module.name == "lib" && dependency == "org.example:relocated"
            }

            dependencies.render() should containExactly(
                "org.example:lib:1.0 -> [org.example:relocated:1.0 -> [org.example:relocated-to:1.0 -> []]]"
            )
        }

        "attribute the dependencies of an evicted caller to the version SBT resolved instead" {
            val configuration = SbtConfiguration(
                "compile",
                listOf(
                    module("org.example:lib:2.0", callers = listOf(PROJECT)),
                    module("org.example:transitive:1.0", callers = listOf("org.example:lib:1.0"))
                )
            )

            configuration.dependencies().render() should containExactly(
                "org.example:lib:2.0 -> [org.example:transitive:1.0 -> []]"
            )
        }

        "report a module that SBT lists more than once only once" {
            val configuration = SbtConfiguration(
                "compile",
                listOf(
                    module("org.example:lib:1.0", callers = listOf(PROJECT)),
                    module("org.example:transitive:1.0", callers = listOf("org.example:lib:1.0")),
                    module("org.example:transitive:1.0", callers = listOf("org.example:lib:1.0"))
                )
            )

            configuration.dependencies().render() should containExactly(
                "org.example:lib:1.0 -> [org.example:transitive:1.0 -> []]"
            )
        }

        "terminate for cyclic dependencies" {
            val configuration = SbtConfiguration(
                "compile",
                listOf(
                    module("org.example:a:1.0", callers = listOf(PROJECT, "org.example:b:1.0")),
                    module("org.example:b:1.0", callers = listOf("org.example:a:1.0"))
                )
            )

            val a = configuration.dependencies().single()

            a.dependencies.single().dependencies.single() shouldBe a
        }
    }
})

private const val PROJECT = "org.example:app_2.13:1.0.0"
private const val SIBLING = "org.example:core_2.13:1.0.0"

private fun SbtConfiguration.dependencies(
    build: Map<String, Set<String>> = build(),
    declaresDependency: (SbtModule, String) -> Boolean = { _, _ -> false }
) = toDependencies(PROJECT, build, emptyList(), declaresDependency)

private fun build(siblingDeclares: Set<String> = emptySet()) = mapOf(PROJECT to emptySet(), SIBLING to siblingDeclares)

private fun module(coordinates: String, callers: List<String>): SbtModule {
    val (organization, name, revision) = coordinates.split(':')
    return SbtModule(organization, name, revision, callers, artifacts = emptyList())
}

private fun List<SbtDependency>.render(): List<String> =
    map { "${it.module.coordinates} -> ${it.dependencies.render()}" }
