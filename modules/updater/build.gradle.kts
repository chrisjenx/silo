plugins {
    id("silo.coverage-conventions")
    id("silo.testing-conventions")
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    implementation(libs.kotlin.stdlib)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.sigstore.java)
    constraints {
        // sigstore-java's transitive tree resolves versions with known CVEs; raise them.
        // Drop each pin once sigstore-java's own floor is patched (trivy on the -all jar).
        implementation(libs.guava) { because("CVE-2026-102554: Guava < 33.7.2") }
        implementation(libs.httpclient5) { because("httpclient5 < 5.6.3 has a known CVE") }
        implementation(libs.httpcore5) { because("httpcore5 < 5.4.3 has a known CVE") }
        implementation(libs.httpcore5.h2) { because("httpcore5-h2 < 5.4.3 has a known CVE") }
    }
    implementation(libs.slf4j.api)

    "unitTestImplementation"(libs.mockk)
}
