import craftpanel.dockerArch
import craftpanel.dockerCacheEnabled
import craftpanel.dockerDigestPushArgs
import craftpanel.dockerImageBase
import craftpanel.dockerImageTag
import craftpanel.dockerPlatforms
import craftpanel.dockerPushByDigestEnabled
import craftpanel.dockerPushEnabled

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kover)
    alias(libs.plugins.flowkode.buildx)
    application
}

application {
    mainClass.set("io.craftpanel.agent.MainKt")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

val dockerGidProvider = providers.provider {
    (findProperty("dockerGid")?.toString())
        ?: run {
            val result = providers.exec {
                commandLine("getent", "group", "docker")
            }
            result.standardOutput.asText.get()
                .trim()
                .split(":")
                .getOrNull(2) ?: "999"
        }
}

dependencies {
    implementation(project(":common"))
    implementation(libs.bundles.grpc.server)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.docker.java.api)
    implementation(libs.docker.java.core)
    implementation(libs.docker.java.transport.httpclient5)
    implementation(libs.logback.classic)
    implementation(libs.koin.core)
    testImplementation(libs.kotest.runner.junit5)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotest.framework.engine)
    testImplementation(libs.grpc.inprocess)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.koin.test)
}

tasks.withType<Test> {
    useJUnitPlatform()
}

tasks.register<Copy>("stageDocker") {
    dependsOn(tasks.installDist)
    from(layout.buildDirectory.dir("install/agent")) { into("build/install/agent") }
    from(layout.projectDirectory.file("Dockerfile"))
    from(layout.projectDirectory.file("docker-entrypoint.sh"))
    into(layout.buildDirectory.dir("docker"))
}

@Suppress("UNCHECKED_CAST")
val gitVersion = rootProject.extra["gitVersion"] as Provider<String>
val pushEnabled = dockerPushEnabled(project)
val pushByDigest = dockerPushByDigestEnabled(project)
val image = dockerImageBase(project, "agent")

buildx {
    imageName = image
    tags = listOf(dockerImageTag(project))
    context = layout.buildDirectory.dir("docker")
        .get()
    dockerfile = layout.buildDirectory.file("docker/Dockerfile")
        .get().asFile
    platforms.set(dockerPlatforms(project))
    buildArgs {
        put("DOCKER_GID", dockerGidProvider.get())
    }
    labels { put("org.opencontainers.image.version", gitVersion.get()) }
    push = pushEnabled
    load = !pushEnabled
    if (pushByDigest) {
        tags.set(emptyList())
        push.set(false)
        load.set(false)
        extraArgs.set(dockerDigestPushArgs(project, image))
    }
    if (dockerCacheEnabled(project)) {
        cacheFrom.set("type=gha,scope=agent-${dockerArch(project)}")
        cacheTo.set("type=gha,scope=agent-${dockerArch(project)},mode=max")
    }
}

tasks.named("buildxBuild") {
    dependsOn("stageDocker")
    mustRunAfter(tasks.named("assemble"), tasks.named("check"))
}

if (project.hasProperty("withCoverage")) {
    tasks.named("test") {
        finalizedBy("koverHtmlReport", "koverXmlReport")
    }
}

kover {
    if (!project.hasProperty("withCoverage")) {
        currentProject {
            instrumentation {
                disabledForTestTasks.add("test")
            }
        }
    }
    reports {
        filters {
            excludes {
                classes("io.craftpanel.agent.MainKt")
            }
        }
        total {
            html { title = "CraftPanel Agent" }
            xml { xmlFile = layout.buildDirectory.file("reports/kover/report.xml") }
        }
    }
}
