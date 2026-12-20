plugins {
    alias(libs.plugins.kotlin.jvm)
    // GrantFixtures and TestClock, for both apps' tests (testFixtures(project(":grant"))).
    `java-test-fixtures`
}

// The key script's code, kept out of grant.jar so it never ships inside the apps.
val keys: SourceSet = sourceSets.create("keys") {
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().compileClasspath
    runtimeClasspath += sourceSets.main.get().output + sourceSets.main.get().runtimeClasspath
}

sourceSets.test {
    compileClasspath += keys.output
    runtimeClasspath += keys.output
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    // Strict JSON for the claims: duplicate keys and trailing data are refused. Both apps have it already.
    implementation(libs.jackson.databind)

    testFixturesImplementation(platform(libs.spring.boot.bom))
    testFixturesImplementation(libs.jackson.databind)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

// scripts/grant-keys.sh runs this from the repo's root: ./gradlew -q :grant:grantKeys --args=--write
tasks.register<JavaExec>("grantKeys") {
    description = "Prints a new grant key pair as .env lines (--write puts it in .env)."
    classpath = keys.runtimeClasspath
    mainClass = "archive.grant.GrantKeyFileKt"
    workingDir = rootDir
}
