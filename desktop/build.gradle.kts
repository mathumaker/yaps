import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

// yaps-desktop: the PC side of PC Link. Talks to the phone over adb (and edits USB pendrives directly).
kotlin {
    jvmToolchain(21)
}

/*
 * The phone's editor (Crop / Refine / Filters / Arrange / Export) compiled AS IS for the PC, like
 * :desktop:engine does for the processing code: the sources below are copied unchanged and
 * src/main/kotlin supplies stand-ins for the few Android-only APIs they touch (BackHandler, LocalContext,
 * hiltViewModel, Bitmap.asImageBitmap, window insets, haptics).
 */
val repoRoot = rootProject.layout.projectDirectory
val phoneUiDir = layout.buildDirectory.dir("generated/phoneUi")
val syncPhoneUi = tasks.register<Sync>("syncPhoneUi") {
    from(repoRoot.dir("app/src/main/kotlin")) {
        include("io/github/mathumaker/yaps/ui/editor/**")
        include("io/github/mathumaker/yaps/ui/link/EditingOnPcUi.kt")
        // The Scans list card: the PC home lists the phone's scans with the phone's own card.
        include("io/github/mathumaker/yaps/ui/home/ProjectSummaryCard.kt")
        include("io/github/mathumaker/yaps/link/LinkEditorRegistry.kt")
        // Vibrator / HapticFeedbackConstants: replaced by a no-op on the PC (src/main/kotlin).
        exclude("io/github/mathumaker/yaps/ui/editor/crop/SnapHapticsHelper.kt")
    }
    into(phoneUiDir)
}

sourceSets {
    main {
        kotlin {
            srcDir(phoneUiDir)
            srcDir(repoRoot.dir("core/designsystem/src/main/kotlin"))
        }
    }
}

tasks.named("compileKotlin") { dependsOn(syncPhoneUi) }

dependencies {
    implementation(project(":core:link"))
    implementation(project(":desktop:engine"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation(libs.jb.lifecycle.viewmodel.compose)
    implementation(libs.jb.lifecycle.runtime.compose)
    implementation(libs.coil.compose)
    implementation(libs.javax.inject)
    implementation(libs.kotlinx.coroutines.swing)

    testImplementation(testFixtures(project(":core:link")))
    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(compose.desktop.uiTestJUnit4)
}

// yaps_native.dll ships inside the app (app/resources); `-Djava.library.path` points the loader at it.
val appResources = layout.buildDirectory.dir("appResources")
val syncAppResources = tasks.register<Sync>("syncAppResources") {
    dependsOn(":desktop:engine:buildNative")
    from(project(":desktop:engine").layout.buildDirectory.file("native/yaps_native.dll"))
    into(appResources.map { it.dir("windows") })
}

compose.desktop {
    application {
        mainClass = "io.github.mathumaker.yaps.desktop.MainKt"
        jvmArgs += listOf("-Xmx6g", "-Djava.library.path=\$APPDIR/resources")
        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            packageName = "YAPS"
            packageVersion = "1.0.0"
            description = "Offline, local-first document scanner — PC companion"
            vendor = "YAPS Contributors"
            copyright = "Copyright 2026 YAPS Contributors"
            licenseFile.set(repoRoot.file("LICENSE"))
            includeAllModules = true
            appResourcesRootDir.set(appResources)
            windows {
                iconFile.set(layout.projectDirectory.file("packaging/yaps.ico"))
                shortcut = true
                menu = true
                menuGroup = "YAPS"
                perUserInstall = true
                dirChooser = true
                upgradeUuid = "6f2b1c0e-3c55-4c1e-9a8e-5d7f0a2b9c41"
            }
        }
    }
}

tasks.matching { it.name == "prepareAppResources" }.configureEach { dependsOn(syncAppResources) }

// The emulator end-to-end test only runs when YAPS_E2E_SERIAL names a device (see EmulatorEndToEndTest).
tasks.test {
    environment("YAPS_E2E_SERIAL", System.getenv("YAPS_E2E_SERIAL") ?: "")
    // DesktopEditorSnapshotTest: a YAPS home (work/<projectId>/...) to open in the PC editor.
    environment("YAPS_EDITOR_HOME", System.getenv("YAPS_EDITOR_HOME") ?: "")
    dependsOn(":desktop:engine:buildNative")
    systemProperty("java.library.path", project(":desktop:engine").layout.buildDirectory.dir("native").get().asFile.absolutePath)
    maxHeapSize = "6g"
    outputs.upToDateWhen { false }
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = System.getenv("YAPS_E2E_SERIAL").isNullOrBlank().not()
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

// Dev runs: `.\gradlew.bat :desktop:run "-PyapsHome=C:\tmp\yaps" "--args=cli list"` keeps state out of %LOCALAPPDATA%.
tasks.withType<JavaExec>().configureEach {
    providers.gradleProperty("yapsHome").orNull?.let { systemProperty("yaps.home", it) }
    // yaps_native.dll (the phone's C++ engines built for Windows) for "Process all".
    dependsOn(":desktop:engine:buildNative")
    systemProperty("java.library.path", project(":desktop:engine").layout.buildDirectory.dir("native").get().asFile.absolutePath)
    maxHeapSize = "6g"
}
