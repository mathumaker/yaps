plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    `java-test-fixtures`
}

// Pure JVM: shared by the Android app (phone side of PC Link) and yaps-desktop (PC side).
kotlin {
    jvmToolchain(21)
}

dependencies {
    api(project(":core:model"))
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)

    // Fake phone + transport shared with :desktop tests (src/testFixtures).
    testFixturesImplementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.kotlinx.coroutines.test)
}
