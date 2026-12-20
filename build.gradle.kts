plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.spring) apply false
    alias(libs.plugins.spring.boot) apply false
    alias(libs.plugins.graalvm.native) apply false
}

// Every subproject: Kotlin on Java 25 with warnings as errors, tests on JUnit 5.
subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
            jvmToolchain(25)
            compilerOptions {
                allWarningsAsErrors = true
            }
        }
    }
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        // Always run: tests read what Gradle doesn't see as inputs (the test database, ffmpeg), and
        // scripts/verify.sh counts this run's results.
        outputs.upToDateWhen { false }
        // A test that hangs fails after this, instead of holding the build.
        systemProperty("junit.jupiter.execution.timeout.default", "5m")
    }
}
