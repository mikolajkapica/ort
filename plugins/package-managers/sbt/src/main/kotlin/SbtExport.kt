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

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream

@Serializable
internal data class SbtExport(val projects: List<SbtProject>)

@Serializable
internal data class SbtProject(
    val id: String,
    val baseDirectory: String,
    val organization: String,
    val name: String,
    val version: String,
    val description: String,
    val homepage: String?,
    val licenses: Set<String>,
    val developers: Set<String>,
    val repositories: List<String>,
    val declaredModules: Set<String>,
    val configurations: List<SbtConfiguration> = emptyList(),
    val error: String? = null
) {
    val coordinates get() = "$organization:$name:$version"
}

@Serializable
internal data class SbtConfiguration(val name: String, val modules: List<SbtModule>)

@Serializable
internal data class SbtModule(
    val organization: String,
    val name: String,
    val revision: String,
    val callers: List<String>,
    val artifacts: List<SbtArtifact>
) {
    val coordinates get() = "$organization:$name:$revision"
}

@Serializable
internal data class SbtArtifact(val classifier: String?, val extension: String, val file: String)

private val JSON = Json { ignoreUnknownKeys = true }

internal fun parseSbtExport(file: File): SbtExport = file.inputStream().use { JSON.decodeFromStream(it) }
