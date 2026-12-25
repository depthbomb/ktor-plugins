plugins {
    id("io.github.depthbomb.ktor-library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

version = "0.2.0"
description = "Version Ktor server routes under API paths with shared and version-specific handlers."

dependencies {
    api(libs.ktor.core)
    api(project(":deprecation"))
    implementation(libs.ktor.resources)
    testImplementation(libs.ktor.auth)
    testImplementation(libs.ktor.status)
    testImplementation(libs.ktor.test)
}
