# Notes on the SbtInspector

These notes collect what was learned while building the `SbtInspector` for [#633].
They are meant for reviewers and for whoever continues this work, not for the final pull request.

## What the inspector does

1. ORT extracts a small SBT `AutoPlugin` as Scala source (`src/main/resources/sbt-plugin/`) to `ortToolsDirectory`.
   There is one shared source file plus a compatibility shim each for Scala 2.12 (SBT 1) and Scala 3 (SBT 2).
2. ORT writes `target/ort-plugin.sbt` into the build, which adds those sources to the meta-build, and runs:
   `sbt [--server] --addPluginSbtFile=target/ort-plugin.sbt "ortExportDependencies <file>"`.
   The build compiles the plugin with its own SBT and Scala versions, so nothing is published or downloaded.
   ORT deletes the `.sbt` file afterwards.
3. The plugin evaluates `updateFull` for every project of the root build and of local nested builds.
   For each public configuration except `pom`, `sources` and `docs`, it writes the non-evicted modules with their callers and artifacts as JSON.
   It also writes the project metadata, the Maven repositories, and the modules each project declares in `compile` or `runtime`.
4. The Kotlin side builds the graph with `DependencyGraphBuilder`:
   - Scopes are the configuration names.
   - Edges come from the callers.
   - Projects of the build are linked as `PROJECT_DYNAMIC`.
   - Packages are created with `MavenSupport.parsePackage()`, using a `WorkspaceReader` over SBT's cache roots, so POMs and parent POMs are read locally where possible.

## Alternatives that were tried and dropped

All of these were run against small test builds on SBT 1.4 to 2.1.

- **`dependencyTree json`** (SBT 2, sbt/sbt#8199)
  - SBT 2 only offers `Compile` and `Test`, so runtime-only and provided dependencies are folded into them.
  - Unresolvable dependencies disappear silently (`missingOk`), and the run still exits with 0.
  - The output format differs between versions, and 2.0.0 to 2.0.3 emit broken trees.
  - On SBT 1, the tree target setting is ignored before 1.11, so every configuration overwrites the same `tree.json`.
- **scalacenter/sbt-dependency-submission** (`githubGenerateSnapshot`)
  - It keeps one configuration label per package (the first seen), which drops test-scope edges.
  - It cannot tell `provided` from `compile`.
  - Version 3.2.x only installs on SBT 1.9 or later.
  - The plugin must be downloaded at analysis time.
- **Coursier CLI JSON output**: does not know the build's dependencies, overrides, exclusions or resolvers.
- **Build Server Protocol** `buildTarget/dependencyModules`: only exists in SBT 2.1, and returns a flat list without edges or scopes.
- **Prebuilt plugin JARs** instead of source: this would need Scala compilation in ORT's Gradle build, and two artifacts. It would also need the same test matrix as the source approach.

## SBT behaviour that matters

- **SBT 2 reports stale caller versions.** On SBT 2, `ModuleReport.callers` can name the version a caller had *before* eviction, for example `jackson-databind:2.13.0` while 2.15.0 was resolved. Callers are therefore mapped to the resolved version of the same organization and name within the configuration. SBT 1 (lm-coursier) already reports the reconciled version.
- **Modules without artifacts are dropped.** lm-coursier leaves them out of the report, and neither `modules` nor `details` contain them. This mainly affects relocations such as `mysql-connector-java`, `slf4j-log4j12` 2.x and `groovy`.
  - Their children still name them as callers, so the inspector creates a node for them.
  - That node goes under the modules whose cached POM declares the dependency, or under the build projects that declare it in `compile` or `runtime`. Only if neither applies does it go under the analysed project.
- **Sibling projects appear in configurations that don't depend on them.** lm-coursier lists sibling projects in configurations that do not depend on them, with empty callers. The inspector only takes modules as roots when their callers include the project, so these siblings are not linked.
- **Configuration reports are cumulative.** `test` contains `runtime`, which contains `compile`. Scope excludes keep working, as with the configurations of the `GradleInspector`.
- **Versions can differ per configuration.** A project can resolve a library at one version in `compile` and another in `test`. Both are real and both are reported.
- **SBT 1 and SBT 2 can resolve differently.**
  - SBT 2 does not apply a dependency's `excludeDependencies` to projects that depend on it, while SBT 1 does.
  - `dependencyOverrides` apply only in the declaring project on both.
  - The functional test results differ for this reason, which was checked against SBT's own classpaths.
- **SBT 2 caches task results.** The plugin's task keys must be `@transient`, or the plugin fails to compile.
- **The SBT 2 runner defaults to the thin client.** ORT therefore passes `--server` when the build uses SBT 2.
  - The version comes from the `sbtVersion` option, then `project/build.properties`, then `sbt --script-version`.
  - `sbt --version` is not used for this: on older runners it boots SBT on the `PATH` Java.
  - The 1.10.0 runner in ORT's Docker image accepts `--server`. Its `sbt.bat` does not; this is untested on Windows.
- **`--addPluginSbtFile` has limits.**
  - It cannot take a path that contains a space, quoted or not (fixed in SBT main only in 2026-12). The inspector therefore passes the relative path `target/ort-plugin.sbt`.
  - It is ignored on SBT 1.3.3 when `~/.sbt/1.0/plugins` does not exist (sbt/sbt#4395). This is why the inspector needs 1.3.4 or later.
  - `updateFull` does not exist before 1.3.0.
- **Offline mode.** `-Dsbt.offline=true` has no effect on Coursier resolution. `COURSIER_MODE=offline` works, but only with a warm cache.
- **Some modules are added to internal configurations only.** SBT adds compiler plugins such as `semanticdb-javac` to `compile-internal` and `test-internal`, so they are on SBT's classpath but correctly not reported.
- **SemanticDB output can land in the plugin sources.** When a build enables SemanticDB, SBT 2 writes `.semanticdb` files next to the plugin sources. This is harmless in `ortToolsDirectory`, but don't point a manual test at the resource directory.

## A bug in ORT found on the way

`AnalyzerResult.withResolvedScopes()` mapped a project type to only one package manager. With two package managers of the same type on the classpath, like `SBT` and `SbtInspector` (or `Gradle` and `GradleInspector`), projects of the other one were left unresolved. That is why the old `SbtFunTest` failed as soon as the new plugin existed.

The fix in this branch chooses among the graphs of the package managers for the project's type. It must not search all graphs, because `DependencyGraph.qualifyScope()` leaves out the type, and projects that only differ in type would then get the wrong graph.

## How it was verified

- **Functional tests.** These cover an eviction, a dependency override, an exclusion, a relocation, `provided`, `runtime`, a `test->test` project dependency and an aggregate-only root. The same build runs on SBT 1.3.13 (JDK 11) and SBT 2.1.2 (JDK 17), with an expected-output file for each.
- **Unit tests.** `SbtDependencyHandlerTest` covers building the graph, and `AnalyzerResultBuilderTest` covers the scope resolution. Each new test was checked to fail without its fix.
- **Manual runs.** These covered SBT 1.3.4, 1.3.13, 1.4.7, 1.10.11, 1.13.2, 2.0.12 and 2.1.2, plus the Docker image's 1.10.0 runner with an SBT 2 build.
- **Comparison with SBT's own classpaths.** The comparison used every project's `Compile`, `Runtime` and `Test` `externalDependencyClasspath`.
  - The inspector matched `http4s-template` exactly. The `makePom` approach differed in seven packages there.
  - On a few real-world SBT 2 builds, the inspector matched SBT's classpaths and the output of `sbt-sbom`. The only exceptions were relocated modules and build-only compiler plugins, as explained above. The `makePom` approach missed most transitive dependencies on these builds.
- **Adversarial reviews.** Two rounds of adversarial review found the issues fixed in this branch:
  - wrong-graph selection in `withResolvedScopes()`
  - a project without `JvmPlugin` failing the whole export
  - paths with spaces
  - builds without `build.properties`
  - nested builds
  - placement of relocated modules
  - leaked `MavenSupport` instances
- **Checks that held up.** `kill -9` during a run, Ivy instead of Coursier, fatal-warning compiler flags in the meta-build, classifiers, `intransitive()`, version ranges and `compile->test` mappings.

## Known limitations

- Windows is untested: argument quoting through `sbt.bat`, and paths.
- Projects built with sbt-projectmatrix get definition file paths below `.sbt/matrix/`.
- An independent SBT build nested in another one, which the outer build does not reference, is skipped with a warning rather than analysed.
  - Analysing such builds on their own would also pick up the scripted-test builds of SBT plugins.
- Builds referenced via `RootProject(uri(...))` from outside the root directory are reported as packages, with an issue for missing metadata.
- Only the default `scalaVersion` is analysed, not every `crossScalaVersions` entry, as with `makePom` before.
- Binary and source artifact URLs come from `MavenSupport`, which only knows Maven's credentials, not SBT's. Packages from repositories that need credentials therefore get empty artifact URLs. The Maven and Gradle package managers behave the same way.
- `updateFull` downloads all JARs, while the `makePom` approach skips binaries.
- Analysing the same checkout from two ORT runs at once fails on SBT's server socket, as it does for the old `SBT` package manager.

## Practical hints

- On Apple Silicon, SBT 1.4.x fails to start, with an `UnsatisfiedLinkError` from JNA. This is why the existing `SbtFunTest` "multi-project" test fails locally on `main` too.
- When regenerating expected results from the unified diff of a failing functional test, the Gradle log can interleave other log lines into the diff. Check that every package a scope references is also listed under `packages`.
- `JavaBootstrapper` once left a JDK directory that held only the downloaded archive, and then reused it as if it were installed. Deleting the directory below `~/.ort/tools/jdks` fixes this.

## Open questions for the maintainers

- Should this stay a separate, opt-in package manager next to `SBT`, as `GradleInspector` was introduced, or replace the `makePom` approach right away?
- Is shipping Scala sources as resources acceptable, given that ORT's build never compiles them and only the functional tests catch a broken shim?
- Should the Docker image's SBT launcher be bumped for SBT 2 builds?

[#633]: https://github.com/oss-review-toolkit/ort/issues/633
