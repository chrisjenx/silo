import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    id("silo.ktor-conventions")
    id("silo.testing-conventions")
    alias(libs.plugins.shadow)
    // SBOM for the slim jar: release.yml runs :server:cyclonedxBom to publish
    // silo-slim-sbom.cdx.json, documenting the slim jar's reduced dependency set.
    alias(libs.plugins.cyclonedx)
}

base {
    // The slim distributable (Docker): silo-<version>-slim.jar — no :updater/sigstore.
    archivesName.set("silo")
}

// Short commit SHA embedded in the jar manifest. CI passes -Psilo.commit;
// locally we shell out to git; if neither is available, "unknown".
val commitSha: String =
    (project.findProperty("silo.commit") as String?)?.takeIf { it.isNotBlank() }
        ?: runCatching {
            providers.exec {
                commandLine("git", "rev-parse", "--short", "HEAD")
                isIgnoreExitValue = true
            }.standardOutput.asText.get().trim()
        }.getOrNull()?.takeIf { it.isNotEmpty() }
        ?: "unknown"

tasks.named<ShadowJar>("shadowJar") {
    archiveClassifier.set("slim")
    manifest {
        attributes["Main-Class"] = "com.chrisjenx.silo.server.Main"
        attributes["Implementation-Title"] = "silo"
        attributes["Implementation-Version"] = project.version.toString()
        attributes["Implementation-SHA"] = commitSha
    }
    mergeServiceFiles()
    // Shadow 9 defaults duplicatesStrategy to EXCLUDE, which drops duplicate
    // META-INF/services files *before* mergeServiceFiles() sees them. Let service
    // files through so they merge (see :server-update for the entries this lost).
    filesMatching("META-INF/services/**") { duplicatesStrategy = DuplicatesStrategy.INCLUDE }
}

dependencies {
    implementation(project(":protocol"))
    implementation(project(":storage"))
    implementation(project(":storage-fs"))
    implementation(project(":metadata-sqlite"))
    implementation(project(":metrics"))

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.default.headers)
    implementation(libs.ktor.server.metrics.micrometer)
    implementation(libs.ktor.server.auth)
    implementation(libs.ktor.server.call.id)
    implementation(libs.micrometer.registry.prometheus)
    implementation(libs.bcrypt)
    implementation(libs.nimbus.jose.jwt)
    implementation(libs.typesafe.config)

    implementation(libs.logback.classic)
    implementation(libs.logstash.logback.encoder)
    // Not a Jackson dependency of ours (Jackson is banned in core): logstash-logback-encoder
    // pulls Jackson 3 transitively; this BOM only raises it past known CVEs. Drop once the
    // encoder's own floor is patched.
    implementation(platform(libs.jackson3.bom))
    implementation(libs.slf4j.api)

    "unitTestImplementation"(project(":test-fixtures"))
    "unitTestImplementation"(libs.ktor.server.test.host)

    "integrationTestImplementation"(project(":test-fixtures"))
    "integrationTestImplementation"(libs.ktor.server.test.host)
}
