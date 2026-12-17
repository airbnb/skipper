import com.vanniktech.maven.publish.JavadocJar
import com.vanniktech.maven.publish.KotlinJvm
import java.util.Base64
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
    // Dokka produces the javadoc jar Maven Central requires; the vanniktech plugin owns the
    // publication and the Central Portal upload. It applies maven-publish and signing itself,
    // but they are listed here too: Gradle only generates the type-safe `publishing { }` and
    // `signing { }` accessors used below for plugins declared in this block. Re-applying an
    // already-applied plugin is a no-op.
    alias(libs.plugins.dokka)
    alias(libs.plugins.vanniktech.maven.publish)
    `maven-publish`
    signing
    alias(libs.plugins.spotless)
    alias(libs.plugins.kover)
    alias(libs.plugins.pitest)
}

group = "com.airbnb.skipper"

// Sentinel version for a build that was not given one. Deliberately not a valid release
// version so it cannot be mistaken for one, and guarded against in the publish tasks below.
val LOCAL_VERSION = "0.0.0-LOCAL"

// The version is supplied by CI as -PVERSION_NAME (see .github/workflows/release.yml); a plain
// local build stays on the sentinel below, which the publish guard refuses to upload.
version = providers.gradleProperty("VERSION_NAME").getOrElse(LOCAL_VERSION)

// Build with a JDK 17 toolchain but emit JVM 8 bytecode, maximizing OSS runtime
// compatibility.
java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(8)
}

tasks.withType<KotlinCompile>().configureEach {
    kotlinOptions {
        jvmTarget = "1.8"
        // Pin the Kotlin language/API level for reproducible OSS builds.
        apiVersion = "1.8"
        languageVersion = "1.8"
    }
}

// The OSS main source subset lives under src/main/java (mixed Java + Kotlin; the
// Kotlin plugin adds src/main/java to the Kotlin compilation for joint
// compilation) and src/main/resources, which carries both the MySQL db/migration
// and the SQLite db/sqlite Flyway script directories.
//
// The OSS test subset = everything under src/test + testutils except files that depend on
// Airbnb-only test infrastructure. src/test/thrift-beans holds the hand-authored,
// libthrift-0.9.3-compatible Thrift beans (the Gradle toolchain has no thrift compiler);
// it is a Gradle-only source dir.
val testSubsetExcludes = listOf<String>()

sourceSets {
    main {
        java.setSrcDirs(listOf("src/main/java"))
        resources.setSrcDirs(listOf("src/main/resources"))
    }
    test {
        // src/test/java is mixed Java+Kotlin; src/test/thrift-beans/java holds the hand-authored
        // Thrift beans. The shared test harness is the :skipper-testutils project (testutils/).
        java.setSrcDirs(listOf("src/test/java", "src/test/thrift-beans/java"))
        resources.setSrcDirs(listOf("src/test/resources"))
        testSubsetExcludes.forEach { java.exclude(it) }
    }
}

// Apply the same OSS-subset excludes to the Kotlin test compilation.
sourceSets.named("test").configure {
    val kotlinSrc = extensions.getByName("kotlin") as SourceDirectorySet
    testSubsetExcludes.forEach { kotlinSrc.exclude(it) }
}

// Third-party dependencies for the main source subset. Versions come from the
// version catalog (gradle/libs.versions.toml).
// Skipper compiles against the Jackson in the version catalog (2.9.10, shared with Airbnb's internal
// build) but must run on whatever Jackson a host service already has. `-PjacksonVersion=2.22.2` forces
// that version onto the runtime classpaths only, so the suite proves compile-low/run-high compatibility;
// CI runs it at the newest 2.x. Compile classpaths are untouched so the bytecode never changes.
providers.gradleProperty("jacksonVersion").orNull?.let { jackson ->
  configurations.matching { it.name.endsWith("RuntimeClasspath") }.configureEach {
    resolutionStrategy.eachDependency {
      if (requested.group.startsWith("com.fasterxml.jackson")) {
        // jackson-annotations dropped the patch digit from 2.20 on (2.20, 2.21, 2.22).
        val minor = jackson.split(".").getOrNull(1)?.toIntOrNull() ?: 0
        val v = if (requested.name == "jackson-annotations" && minor >= 20) jackson.substringBeforeLast(".") else jackson
        useVersion(v)
        because("running the suite on a newer Jackson than Skipper compiles against")
      }
    }
  }
}

dependencies {
    api(libs.vavr)
    api(libs.vavr.match)
    api(libs.guava)
    api(libs.jackson.annotations)
    api(libs.jackson.core)
    api(libs.jackson.databind)
    api(libs.jackson.datatype.jdk8)
    api(libs.jackson.datatype.jsr310)
    api(libs.jackson.module.kotlin)
    api(libs.jackson.module.parameter.names)
    api(libs.kotlinx.coroutines.core)
    api(libs.slf4j.api)
    api(libs.flyway.core)
    api(libs.sqlite.jdbc)
    api(libs.libthrift)
    api(libs.javassist)
    api(libs.opentracing.api)
    api(libs.opentracing.util)
    api(libs.javax.inject)
    api(libs.jakarta.ws.rs.api)

    // ---- Test-only dependencies (OSS test subset) ----
    // The `hello` workflow fixtures are Lombok @Value/@Builder POJOs.
    // The shared harness (TestRuntime, TestHelper, WorkflowTest, setup extensions) is its own
    // published project; the engine's tests consume it like an adopter would.
    testImplementation(project(":skipper-testutils"))
    testCompileOnly(libs.lombok)
    testAnnotationProcessor(libs.lombok)

    testImplementation(libs.junit.jupiter.api)
    testImplementation(libs.junit.jupiter.params)
    testRuntimeOnly(libs.junit.jupiter.engine)
    // The `util` suite (ExtraRequestDataTest, plus a few classes) is JUnit 4; the vintage engine
    // runs those on the JUnit Platform alongside the Jupiter tests.
    testImplementation(libs.junit4)
    testRuntimeOnly(libs.junit.vintage.engine)
    testImplementation(libs.assertj)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.kotlin)
    testImplementation(libs.kotlin.test.junit5)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.opentracing.mock)
    // AdminResource builds javax.ws.rs Responses; a JAX-RS RuntimeDelegate must exist to do so.
    testRuntimeOnly(libs.jersey.common)
    // SafeJsonScriptTest runs the admin UI's safe-json.js under GraalJS.
    testImplementation(libs.graal.polyglot)
    testRuntimeOnly(libs.graal.js)
    // testutils/tests use Guice (com.google.inject.*); main only needs javax.inject. Guice 6.x
    // still supports javax.inject bindings (@Named(UTC_CLOCK), etc.).
    testImplementation(libs.guice)
    testImplementation(libs.mariadb4j)
    testImplementation(libs.mariadb.java.client)
    testImplementation(libs.mysql.connector.java)
    // libthrift (the Thrift beans + ThriftSerde) is already an `api` dependency of main, so it is
    // on the test classpath transitively.
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // Trace validation (formal/tla/trace): -PskipperTraceDir=<dir> makes the test harness record every
    // store and scheduler write of each runtime there. Unset, tests run exactly as before.
    providers.gradleProperty("skipperTraceDir").orNull?.let { dir ->
        systemProperty("skipper.trace.dir", dir)
        outputs.upToDateWhen { false }
        // Traces are recorded from the SQLite runs only. The MySQL run of the same suite needs an
        // embedded database the trace-validation job does not install, and would record every
        // scenario a second time.
        filter { excludeTestsMatching("com.airbnb.skipper.integtest.MySqlWorkflowIntegTest") }
    }
}

// Apply the Kotlin AllOpen compiler plugin (bound to @SkipperOpen) to the TEST compilation only.
// @SkipperOpen classes and their subclasses become `open` so
// the workflow factory can proxy test Workflow/Actions subclasses, Mockito can mock them, and
// SkipperOpenTest's reflective assertions hold. It is intentionally NOT applied to main: main
// compiles without it (it uses explicit `open`), and enabling it there would clash with @JvmField
// members that @SkipperOpen classes carry (e.g. Actions.pendingCheckpointName) — a conflict the
// pinned kotlinc surfaces as "JvmField can only be applied to final property".
dependencies {
    "kotlinCompilerPluginClasspathTest"(
        "org.jetbrains.kotlin:kotlin-allopen-compiler-plugin-embeddable:${libs.versions.kotlin.get()}"
    )
}

tasks.named<KotlinCompile>("compileTestKotlin") {
    kotlinOptions.freeCompilerArgs +=
        listOf("-P", "plugin:org.jetbrains.kotlin.allopen:annotation=com.airbnb.skipper.SkipperOpen")
}

// ---------------------------------------------------------------------------------------
// Publishing
// ---------------------------------------------------------------------------------------
// One publication, one destination: Maven Central, published from CI on a v* tag with a
// semantic version. Central versions are permanent, public and undeletable, so only tagged
// releases are published at all. Internal consumers need nothing extra - Artifactory mirrors
// Central, so a release appears there on its own and is never uploaded directly.
//
// com.vanniktech.maven.publish owns the publication - coordinates, sources jar, the Dokka
// javadoc jar Central requires, the POM - and the Central Portal upload, which is a signed
// bundle plus a validation poll rather than a plain Maven PUT. That is why maven-publish on
// its own cannot reach Central.
//
// Credentials come from the CI context, as Gradle properties (ORG_GRADLE_PROJECT_ prefix)
// or environment variables. This is a public repository: none of it is committed here.
//
//   mavenCentralUsername / mavenCentralPassword   Central Portal user token
//   SIGNING_KEY / SIGNING_PASSWORD                 armoured PGP private key + passphrase
//                                                  (environment only - see `signing`)
//
// Nothing here is required to build. With none of it set, `build`, `assemble` and
// `publishToMavenLocal` work with no configuration whatsoever - which is what keeps
// pull-request builds green for anyone, including contributors who could never hold these.

// Byte-identical jars across rebuilds of the same commit, so a published artifact can be
// reproduced from its tag and compared against what the repository holds.
tasks.withType<Jar>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

mavenPublishing {
    // `skipper-core` rather than `skipper`: skipper-state-machine is a sibling module, and
    // coordinates cannot be renamed once consumers depend on them.
    coordinates("com.airbnb.skipper", "skipper-core", version.toString())

    // Central requires a javadoc jar. This module is Kotlin-first (128 .kt to 7 .java), so the
    // stock `javadoc` task would document seven files and risk symbol-resolution failures
    // against the jointly compiled Kotlin. Dokka's javadoc-format jar is the one that is both
    // accepted by Central and actually useful.
    configure(KotlinJvm(javadocJar = JavadocJar.Dokka("dokkaJavadoc"), sourcesJar = true))

    pom {
        name.set("Skipper")
        description.set(
            "Durable workflow engine for the JVM, embedded in the service that uses it."
        )
        url.set("https://github.com/airbnb/skipper")
        licenses {
            license {
                name.set("The Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
            }
        }
        developers {
            developer {
                id.set("airbnb")
                name.set("Airbnb, Inc.")
                url.set("https://github.com/airbnb")
            }
        }
        scm {
            url.set("https://github.com/airbnb/skipper")
            connection.set("scm:git:https://github.com/airbnb/skipper.git")
            developerConnection.set("scm:git:ssh://git@github.com/airbnb/skipper.git")
        }
    }

    // Uploads a signed bundle to the Central Portal and polls for validation. The deployment
    // is then left for a human to release in the Portal UI rather than released automatically,
    // so the first few releases can be inspected before they become permanent. Flip to
    // automaticRelease = true once the pipeline has proven itself.
    publishToMavenCentral()
}

// Central rejects a re-upload of an existing version, and the sentinel version must never
// reach it at all. Fail early and legibly rather than letting either turn into an HTTP error
// mid-upload. Matches every Central-bound task the plugin registers, including the
// repository-style ones that stage into build/; publishToMavenLocal is deliberately not covered.
tasks.matching { it.name.contains("MavenCentral") }
    .configureEach {
        doFirst {
            check(version.toString() != LOCAL_VERSION) {
                "Refusing to publish $LOCAL_VERSION. Pass -PVERSION_NAME=<version>, e.g. " +
                    "./gradlew publishToMavenCentral -PVERSION_NAME=0.2.0"
            }
        }
    }

// Signing is conditional on purpose: publishToMavenLocal needs no key material in scope, so
// anyone can validate the publication. Maven Central rejects unsigned artifacts, so the CI
// release job supplies SIGNING_KEY and SIGNING_PASSWORD and every publication is signed.
// These are read as environment variables rather than the plugin's own signingInMemoryKey
// properties so the names match what the CI context already holds.
//
// SIGNING_KEY may be either the ASCII-armoured key itself or base64 of it. CI variable fields
// routinely flatten a multi-line value onto one line, and a flattened armoured key fails
// with nothing more helpful than "Could not read PGP secret key"; base64 survives any field.
// The MIME decoder also tolerates a base64 blob that was itself line-wrapped.
signing {
    val signingKey = providers.environmentVariable("SIGNING_KEY")
    val signingPassword = providers.environmentVariable("SIGNING_PASSWORD")
    if (signingKey.isPresent && signingPassword.isPresent) {
        val armoured =
            signingKey.get().trim().let { value ->
                if (value.startsWith("-----BEGIN PGP")) value
                else String(Base64.getMimeDecoder().decode(value), Charsets.UTF_8)
            }
        useInMemoryPgpKeys(armoured, signingPassword.get())
        sign(publishing.publications)
    }
}

// ---------------------------------------------------------------------------------------
// Formatting
// ---------------------------------------------------------------------------------------
// `./gradlew spotlessApply` reformats every Kotlin and Java source; `./gradlew spotlessCheck`
// fails if any would change, and `check` (so `build`) depends on it. The format-check CI job
// runs spotlessCheck on every push.
//
// Configured once here for the whole build rather than per project: skipper-state-machine's and
// the plugins/ modules' sources are covered by the targets below, so there is a single spotlessApply and one place
// that says what "formatted" means. Formatter versions come from the version catalog.
//
//   Kotlin  ktlint, configured by the .editorconfig at the repository root
//   Java    google-java-format, Google style (it has no configuration)
//
// Both are the formatters Airbnb's internal linter uses, at the same versions, so code moved
// between here and the internal monorepo keeps its formatting either way.
spotless {
    kotlin {
        target("src/**/*.kt", "testutils/src/**/*.kt", "skipper-state-machine/src/**/*.kt", "plugins/*/src/**/*.kt")
        ktlint(libs.versions.ktlint.get())
    }
    java {
        target("src/**/*.java", "testutils/src/**/*.java", "skipper-state-machine/src/**/*.java", "plugins/*/src/**/*.java", "tools/*/src/**/*.java")
        googleJavaFormat(libs.versions.googleJavaFormat.get())
    }
}

// ---------------------------------------------------------------------------------------
// Test quality
// ---------------------------------------------------------------------------------------
// Two measures of how well the tests guard the code, both run by the coverage and mutation CI
// jobs (.github/workflows/build.yml) and gated there on the lines a pull request changes. Neither
// runs as part of `build`.
//
//   Coverage   Kover, which understands Kotlin's inline functions and coroutines where plain
//              JaCoCo misattributes them. `./gradlew koverHtmlReport` writes
//              build/reports/kover/html for every project merged, since the engine's tests cover
//              testutils and testutils' extensions run the engine. CI hands its XML report to
//              diff-cover for the changed-lines check; koverVerify holds the merged total to a
//              floor so it cannot slide one uncovered pull request at a time.
//
//   Mutation   PIT changes the compiled code one small edit at a time (a flipped condition, a
//              dropped call, a constant return) and reruns the tests that cover the edited line. A
//              mutant no test fails on is code the tests run but do not check: coverage counts it,
//              mutation testing does not. `./gradlew pitest` mutates every line, which takes a long
//              while on the engine. CI narrows it to a change:
//
//                git diff --unified=0 origin/main... > changes.diff
//                ./gradlew pitest -PpitestDiff=changes.diff -PpitestMinTestStrength=80
//
//              mutates only the lines the diff adds or modifies (tools/pitest-filters), skips the
//              projects it does not touch, and fails a project whose tests detect fewer than 80% of
//              the mutants on covered lines.
dependencies {
    kover(project(":skipper-state-machine"))
    kover(project(":skipper-testutils"))
    kover(project(":skipper-metrics-prometheus"))
    kover(project(":pitest-filters"))
}

kover {
    reports {
        filters {
            excludes {
                // The trace recorder only runs under -PskipperTraceDir, in the formal workflow's
                // trace-validation job, which is its test. Counted here it would read as untested.
                packages("com.airbnb.skipper.testutils.trace")
            }
        }
        verify {
            rule("Merged line coverage floor") {
                // CI measured 83.2% when this gate landed (2026-10-02), rounded down. Raise it as
                // coverage grows; the changed-lines gate in CI is what moves it. A local run
                // reads lower: the MySQL tests need MariaDB4j, which not every machine can start.
                minBound(83)
            }
        }
    }
}

allprojects {
    pluginManager.withPlugin("info.solidsoft.pitest") {
        configure<info.solidsoft.gradle.pitest.PitestPluginExtension> {
            pitestVersion.set(libs.versions.pitest)
            junit5PluginVersion.set(libs.versions.pitestJunit5Plugin)
            providers.gradleProperty("pitestDiff").orNull?.let {
                features.add("+CHANGED_LINES(diff[${rootProject.file(it).absolutePath}])")
            }
            // PIT's "test strength": detected mutants over covered ones. Uncovered lines are the
            // coverage gate's to report.
            providers.gradleProperty("pitestMinTestStrength").orNull?.let {
                testStrengthThreshold.set(it.toInt())
            }
            // Any test may kill a mutant, not only the one named after the class: PIT runs each
            // mutant against the tests its coverage pass saw reach that line.
            targetTests.set(setOf("com.airbnb.skipper.*"))
            threads.set(Runtime.getRuntime().availableProcessors())
            outputFormats.set(setOf("XML", "HTML"))
            timestampedReports.set(false)
            failWhenNoMutations.set(false)
            // A test that fails without any mutant is jvm-build's to report; here it would only
            // abort the run. PIT leaves it out instead.
            skipFailingTests.set(true)
            // Compiler-generated members of data classes (and the hand-written equivalents, which
            // are rarely what a change is about).
            excludedMethods.set(setOf("toString", "hashCode", "equals", "component*", "copy", "copy\$default"))
        }
        // This build's own interceptors (tools/pitest-filters) on PIT's tool classpath.
        dependencies.add("pitest", dependencies.project(mapOf("path" to ":pitest-filters")))
    }
}
