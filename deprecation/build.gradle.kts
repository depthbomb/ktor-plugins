plugins {
    id("io.github.depthbomb.ktor-library")
    id("org.jetbrains.kotlin.plugin.serialization")
}

version = "0.1.0"
description = "Advertise route deprecation, migration links, and optional retirement for Ktor Server."

dependencies {
    api(libs.ktor.core)
    implementation(libs.ktor.auth)
    testImplementation(libs.ktor.resources)
    testImplementation(libs.ktor.test)
}
