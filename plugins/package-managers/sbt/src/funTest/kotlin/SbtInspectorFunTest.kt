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

import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

import java.io.File

import org.ossreviewtoolkit.analyzer.analyze
import org.ossreviewtoolkit.analyzer.getAnalyzerResult
import org.ossreviewtoolkit.model.config.PackageManagerConfiguration
import org.ossreviewtoolkit.model.toYaml
import org.ossreviewtoolkit.utils.test.getAssetFile
import org.ossreviewtoolkit.utils.test.matchExpectedResult
import org.ossreviewtoolkit.utils.test.patchActualResult

@Tags("RequiresExternalTool")
class SbtInspectorFunTest : StringSpec({
    "Dependencies resolved by SBT 1 should be reported as resolved, overridden, and excluded by SBT" {
        analyzeAndMatch("projects/synthetic/multi-module-sbt1", javaVersion = "11")
    }

    "Dependencies resolved by SBT 2 should be reported as resolved, overridden, and excluded by SBT" {
        analyzeAndMatch("projects/synthetic/multi-module-sbt2", javaVersion = "17")
    }
})

private fun analyzeAndMatch(projectPath: String, javaVersion: String) {
    val definitionFile = getAssetFile("$projectPath/build.sbt")
    val expectedResultFile = getAssetFile("$projectPath-expected-output.yml")
    val expectedResult = matchExpectedResult(expectedResultFile, definitionFile)

    runGit("clean", "-fd", workingDir = definitionFile.parentFile)

    val result = analyze(
        definitionFile.parentFile,
        packageManagers = setOf(SbtInspectorFactory()),
        packageManagerConfiguration = mapOf(
            "SbtInspector" to PackageManagerConfiguration(options = mapOf("javaVersion" to javaVersion))
        )
    ).getAnalyzerResult()

    patchActualResult(result.toYaml()) shouldBe expectedResult
}

private fun runGit(vararg args: String, workingDir: File) =
    check(ProcessBuilder("git", *args).directory(workingDir).start().waitFor() == 0)
