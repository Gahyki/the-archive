plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.spring.boot)
}

// -Pnative adds GraalVM's plugin, for nativeCompile: the api as a native image (Vercel's Container
// runtime; see api/Dockerfile). Without it the build is the plain JVM one, with no AOT step in
// bootJar or test.
if (providers.gradleProperty("native").isPresent) {
    apply(plugin = libs.plugins.graalvm.native.get().pluginId)
    configure<org.graalvm.buildtools.gradle.dsl.GraalVMExtension> {
        binaries.named("main") {
            imageName = "archive-api"
            // Fits Vercel's 8 GB build machine, and runs on any x86-64, not only x86-64-v3.
            buildArgs.addAll("-J-Xmx5g", "-march=compatibility")
        }
    }
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(project(":grant"))
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.security)
    implementation(libs.spring.boot.starter.jdbc)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.jackson.kotlin)
    implementation(libs.kotlin.reflect)
    runtimeOnly(libs.flyway.postgresql)
    runtimeOnly(libs.postgresql)

    testImplementation(project(":openapi"))
    testImplementation(testFixtures(project(":grant")))
    testImplementation(libs.spring.boot.test)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.bootJar {
    archiveFileName = "archive-api.jar"
}
