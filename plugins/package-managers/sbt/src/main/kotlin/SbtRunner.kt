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

import org.apache.logging.log4j.kotlin.logger

import org.ossreviewtoolkit.utils.common.Os
import org.ossreviewtoolkit.utils.common.collectMessages
import org.ossreviewtoolkit.utils.common.suppressInput
import org.ossreviewtoolkit.utils.ort.JavaBootstrapper

internal class SbtRunner(private val workingDir: File, private val config: SbtConfig) {
    // TODO: Consider auto-detecting the Java version based on the SBT version. See:
    //       https://docs.scala-lang.org/overviews/jdk-compatibility/overview.html#build-tool-compatibility-table
    private val javaHome by lazy {
        val javaHome = config.javaVersion
            ?.takeUnless { JavaBootstrapper.isRunningOnJdk(it) }
            ?.let {
                JavaBootstrapper.installJdk("TEMURIN", it)
                    .onFailure { e -> logger.error { "Failed to bootstrap JDK version $it: ${e.collectMessages()}" } }
                    .getOrNull()
            } ?: config.javaHome?.let { File(it) }

        javaHome?.also {
            logger.info { "Setting Java home for project analysis to '$it'." }
        }
    }

    private val options by lazy {
        buildList {
            addAll(DEFAULT_SBT_OPTIONS)

            config.sbtVersion?.also {
                add("--sbt-version")
                add(it)
            }

            javaHome?.also {
                add("--java-home")
                add(it.absolutePath)
            }
        }
    }

    fun run(vararg args: String) =
        suppressInput {
            SbtCommand.run(workingDir, *options.toTypedArray(), *args).requireSuccess()
        }
}

private val DEFAULT_SBT_OPTIONS = listOfNotNull(
    // Batch mode (which suppresses interactive prompts) is not supported on Windows, compare
    // https://github.com/sbt/sbt-launcher-package/blob/25c1b96/src/universal/bin/sbt.bat#L861 with
    // https://github.com/sbt/sbt-launcher-package/blob/25c1b96/src/universal/bin/sbt#L449.
    "-batch".takeUnless { Os.isWindows },

    // Enable the CI mode which disables console colors and supershell, see
    // https://www.scala-sbt.org/1.x/docs/Command-Line-Reference.html#Command+Line+Options.
    "-Dsbt.ci=true",

    // Disable console colors explicitly as in some cases CI_MODE is not enough.
    "-Dsbt.color=false",

    // Disable the JLine terminal. Without this the JLine terminal can occasionally send a signal that causes the
    // parent process to suspend, for example IntelliJ can be suspended while running the SbtTest.
    "-Djline.terminal=none",

    // Set the correct user home dorectory in some Docker scenarios.
    "-Duser.home=${Os.userHomeDirectory}"
).map(::quoteOnWindows)

internal fun quoteOnWindows(arg: String) = if (Os.isWindows) "\"$arg\"" else arg
