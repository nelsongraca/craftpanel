import craftpanel.registerKoverCliReport
import org.openapitools.generator.gradle.plugin.tasks.GenerateTask

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.openapi.generator)
}

kotlin {
    jvmToolchain(25)
}

val openApiSpecFile = rootProject.layout.buildDirectory.file("openapi.json")
val generatedDir = layout.buildDirectory.dir("generated/openapi")
    .get().asFile

val generateApiClient by tasks.registering(GenerateTask::class) {
    notCompatibleWithConfigurationCache("Generated code is patched in doLast")
    group = "build"
    description = "Generates Kotlin HTTP client from openapi.json"
    dependsOn(":master:generateOpenApiSpec")
    generatorName.set("kotlin")
    validateSpec.set(false)
    inputSpec.set(openApiSpecFile.get().asFile.absolutePath)
    outputDir.set(generatedDir.absolutePath)
    apiPackage.set("craftpanel.systemtest.client.api")
    modelPackage.set("craftpanel.systemtest.client.model")
    configOptions.put("library", "jvm-okhttp4")
    configOptions.put("serializationLibrary", "gson")
    configOptions.put("useCoroutines", "true")
    configOptions.put("dateLibrary", "java8")
    globalProperties.put("modelDocs", "false")
    globalProperties.put("apiDocs", "false")
    globalProperties.put("modelTests", "false")
    globalProperties.put("apiTests", "false")

    // Patches applied after codegen because openapi-generator does not support them natively.
    doLast {
        // 1. Null-guard response.body so generated code compiles under Kotlin strict null safety.
        val apiClientFile = file("$generatedDir/src/main/kotlin/craftpanel/systemtest/client/api/ApiClient.kt")
        if (apiClientFile.exists()) {
            apiClientFile.writeText(
                apiClientFile.readText()
                    .replace(
                        "val body = response.body",
                        "val body = response.body ?: return null"
                    )
            )
        }

        // 2. Enable serializeNulls() so nullable fields (e.g. UpdateProxySettingsRequest)
        //    are included in JSON even when null — the server expects them.
        val serializerFile = file("$generatedDir/src/main/kotlin/org/openapitools/client/infrastructure/Serializer.kt")
        if (serializerFile.exists()) {
            serializerFile.writeText(
                serializerFile.readText()
                    .replace(
                        "val gsonBuilder: GsonBuilder = GsonBuilder()",
                        "val gsonBuilder: GsonBuilder = GsonBuilder().serializeNulls()"
                    )
            )
        }
    }
}

sourceSets {
    test {
        kotlin {
            srcDir("$generatedDir/src/main/kotlin")
        }
    }
}

tasks.named("compileTestKotlin") {
    if (systemTestsRequested) {
        dependsOn(generateApiClient)
    } else {
        enabled = false
        setDependsOn(emptyList<Any>())
    }
}

// -- Kover standalone agent + CLI (only resolved when -PwithCoverage is set) --
val koverAgent by configurations.registering {
    isCanBeConsumed = false
    isCanBeResolved = true
}

val koverCli by configurations.registering {
    isCanBeConsumed = false
    isCanBeResolved = true
}

val coverageOutputDir = layout.buildDirectory.dir("tmp/kover-coverage")

dependencies {
    koverAgent(libs.kover.jvm.agent)
    koverCli(libs.kover.cli)

    testImplementation(libs.kotest.runner.junit5)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.testcontainers.core)
    testImplementation(libs.okhttp)
    testImplementation(libs.okhttp.logging)
    testImplementation(libs.gson)
    testImplementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.tomlj)
    testImplementation(libs.docker.java.core)
}

val explicitSystemTestRequest = gradle.startParameter.taskNames.any {
    val normalized = if (it.startsWith(":")) it else ":$it"
    normalized == ":system-tests:test"
}
val systemTestsRequested = project.hasProperty("systemTest") || explicitSystemTestRequest

tasks.named<Test>("test") {
    useJUnitPlatform()
    maxParallelForks = 1
    systemProperty("kotest.framework.config.fqn", "craftpanel.systemtest.harness.SystemTestConfig")

    if (!systemTestsRequested) {
        // Running `./gradlew test` selects every task named `test`, including this one. Keep the
        // normal unit-test command fast and side-effect-free: skip this task and detach its heavy
        // dependencies (Docker image builds, OpenAPI client generation, test compilation). Emptying
        // the classpath/source sets also drops Gradle's implicit `builtBy` dependency edges.
        enabled = false
        testClassesDirs = files()
        classpath = files()
        setDependsOn(emptyList<Any>())
    } else if (!project.hasProperty("skipDockerBuild")) {
        dependsOn(
            ":master:buildxBuild",
            ":agent:buildxBuild",
            ":fake-server:dockerBuildImage"
        )
    }

    val kotestTags = project.findProperty("kotestTags") as String?
    if (kotestTags != null) {
        systemProperty("kotest.tags", kotestTags)
    }

    val withCoverage = project.hasProperty("withCoverage")
    if (withCoverage) {
        val agentJar = koverAgent.get()
            .filter { it.name.startsWith("kover-jvm-agent") }.singleFile
        val outputDir = coverageOutputDir.get().asFile.also { it.mkdirs() }
        systemProperty("kover.agent.jar", agentJar.absolutePath)
        systemProperty("kover.output.dir", outputDir.absolutePath)
        outputs.cacheIf { false }
    }
}

// System tests need Docker — don't include in default check lifecycle
tasks.named("check") {
    dependsOn.clear()
}

// Cache priming for CI: the single `build-images` job resolves the full test runtime classpath
// (testcontainers, tomlj/antlr4, etc.) so the parallel shards never download those runtime-only
// dependencies concurrently from Maven Central (429 Too Many Requests).
//
// Anything a *report* task resolves must be primed here too: `koverSystemTestReport` resolves
// `koverCli` when it executes, and on a cold cache a single 429 from Maven Central failed the
// merge job — and, when it hit a shard, skipped the whole image publish for a release tag.
tasks.register("resolveTestRuntimeClasspath") {
    group = "verification"
    description = "Resolves the test runtime classpath (CI dependency-cache priming)."
    // A lazy FileCollection input is config-cache-safe (unlike capturing the configuration provider).
    val testRuntime = configurations.named("testRuntimeClasspath")
    inputs.files(testRuntime)
    doLast { inputs.files.files.size }
}

tasks.register("resolveCoverageTooling") {
    group = "verification"
    description = "Resolves the Kover CLI/agent artifacts (CI dependency-cache priming)."
    val cli = configurations.named("koverCli")
    val agent = configurations.named("koverAgent")
    inputs.files(cli, agent)
    doLast { inputs.files.files.size }
}

val masterJarFile = rootProject.layout.projectDirectory.file("master/build/libs/master.jar")
val agentJarFile = rootProject.layout.projectDirectory.file("agent/build/libs/agent.jar")
val masterSrcDir = rootProject.layout.projectDirectory.dir("master/src/main/kotlin")
val agentSrcDir = rootProject.layout.projectDirectory.dir("agent/src/main/kotlin")

val classfiles = listOf(masterJarFile.asFile, agentJarFile.asFile)
val srcDirs = listOf(masterSrcDir.asFile, agentSrcDir.asFile)
val cliFiles = files(koverCli)

tasks.registerKoverCliReport(
    taskName = "koverSystemTestReport",
    description = "Generates HTML+XML coverage report from system-test .ic files via Kover CLI",
    title = "CraftPanel System Tests",
    icDirs = listOf(coverageOutputDir.get().asFile),
    classfiles = classfiles,
    srcDirs = srcDirs,
    htmlOut = layout.buildDirectory.dir("reports/kover/system-tests/html")
        .get().asFile,
    xmlOut = layout.buildDirectory.file("reports/kover/system-tests/report.xml")
        .get().asFile,
    cliClasspath = cliFiles
)
    .configure {
        enabled = project.hasProperty("withCoverage")
        mustRunAfter("test")
    }

tasks.registerKoverCliReport(
    taskName = "koverMergedReport",
    description = "Generates merged HTML+XML coverage report (unit + system tests) via Kover CLI",
    title = "CraftPanel (merged)",
    icDirs = listOf(
        coverageOutputDir.get().asFile,
        rootProject.layout.projectDirectory.dir("master/build/kover/bin-reports").asFile,
        rootProject.layout.projectDirectory.dir("agent/build/kover/bin-reports").asFile
    ),
    classfiles = classfiles,
    srcDirs = srcDirs,
    htmlOut = rootProject.layout.buildDirectory.dir("reports/kover/merged/html")
        .get().asFile,
    xmlOut = rootProject.layout.buildDirectory.file("reports/kover/merged/report.xml")
        .get().asFile,
    cliClasspath = cliFiles
)
    .configure {
        enabled = project.hasProperty("withCoverage")
        mustRunAfter(":master:test", ":agent:test", ":system-tests:test")
    }

if (project.hasProperty("withCoverage")) {
    tasks.named("test") {
        finalizedBy("koverSystemTestReport")
    }
}
