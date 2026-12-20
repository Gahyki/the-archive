// The two specs (api.yaml, store.yaml) and the checker HTTP tests use to hold every route to them.
plugins {
    alias(libs.plugins.kotlin.jvm)
}

dependencies {
    implementation(platform(libs.spring.boot.bom))
    implementation(libs.jackson.databind)
    implementation(libs.jackson.yaml)
    implementation(libs.json.schema.validator)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.processResources {
    from(layout.projectDirectory) {
        include("*.yaml", "cases/*.json")
        into("openapi")
    }
}

