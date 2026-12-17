plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

/*
 * The phone's processing engine, compiled for the PC (PC Link "Process all").
 *
 * The Kotlin sources of :core:native-cv, :core:pipeline, :core:pdf and the app's `domain/` package
 * are compiled AS IS (no copies, no edits); `src/main/kotlin` supplies JVM stand-ins for the few
 * Android APIs they touch (android.graphics.Bitmap & co., Context, LruCache, ExifInterface,
 * OpenCV's Android Utils) and a working-copy ProjectRepository. The C++ engines are the same
 * sources built as yaps_native.dll (native/CMakeLists.txt).
 */
kotlin {
    jvmToolchain(21)
}

val repoRoot = rootProject.layout.projectDirectory
val appDomainDir = layout.buildDirectory.dir("generated/appDomain")

val syncAppDomain = tasks.register<Sync>("syncAppDomain") {
    from(repoRoot.dir("app/src/main/kotlin/io/github/mathumaker/yaps/domain"))
    into(appDomainDir.map { it.dir("io/github/mathumaker/yaps/domain") })
}

sourceSets {
    main {
        kotlin {
            srcDir(repoRoot.dir("core/native-cv/src/main/kotlin"))
            srcDir(repoRoot.dir("core/pipeline/src/main/kotlin"))
            srcDir(repoRoot.dir("core/pdf/src/main/kotlin"))
            srcDir(appDomainDir)
        }
    }
}

tasks.named("compileKotlin") { dependsOn(syncAppDomain) }

val nativeBuildDir = layout.buildDirectory.dir("native")
val cmakeExe = providers.environmentVariable("YAPS_CMAKE").orElse(
    providers.environmentVariable("LOCALAPPDATA").map { "$it/Android/Sdk/cmake/3.22.1/bin/cmake.exe" },
)

/** Builds yaps_native.dll with MinGW-w64 g++ (C:\msys64\mingw64\bin on PATH or YAPS_MINGW_BIN). */
val buildNative = tasks.register<Exec>("buildNative") {
    val mingw = providers.environmentVariable("YAPS_MINGW_BIN").getOrElse("C:/msys64/mingw64/bin")
    inputs.dir(repoRoot.dir("core/native-cv/src/main/cpp"))
    inputs.dir("native")
    outputs.dir(nativeBuildDir)
    environment("PATH", mingw + File.pathSeparator + System.getenv("PATH"))
    val buildDir = nativeBuildDir.get().asFile.absolutePath
    val cmake = cmakeExe.get()
    // Static SIMD libjpeg-turbo (native/build-libjpeg-turbo.ps1); default: ../yaps-deps next to the repo.
    val turboRoot = (System.getenv("YAPS_TURBOJPEG_ROOT")
        ?: repoRoot.asFile.parentFile.resolve("yaps-deps/libjpeg-turbo").absolutePath).replace('\\', '/')
    commandLine(
        "cmd", "/c",
        "\"$cmake\" -S native -B \"$buildDir\" -G \"MinGW Makefiles\" -DCMAKE_BUILD_TYPE=Release -DCMAKE_CXX_COMPILER=g++ " +
            "\"-DYAPS_TURBOJPEG_ROOT=$turboRoot\" " +
            "&& \"$cmake\" --build \"$buildDir\" -j 8",
    )
    // SIMD libjpeg-turbo for the PC decoder (native/turbo_jpeg.cpp): turbojpeg.dll next to
    // yaps_native.dll. Point YAPS_TURBOJPEG_DLL at a libjpeg-turbo build (TurboJPEG API, x64).
    val turboDll = providers.environmentVariable("YAPS_TURBOJPEG_DLL").orNull
    doLast {
        if (turboDll != null && File(turboDll).isFile) {
            File(turboDll).copyTo(File(buildDir, "turbojpeg.dll"), overwrite = true)
        }
    }
}

dependencies {
    api(project(":core:model"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    api(libs.opencv.desktop)
    implementation(libs.javax.inject)
    implementation(libs.dagger.core)
    implementation(libs.hilt.core)

    testImplementation(libs.junit)
    testImplementation(libs.truth)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    dependsOn(buildNative)
    systemProperty("java.library.path", nativeBuildDir.get().asFile.absolutePath)
    maxHeapSize = "6g"
    environment("YAPS_PARITY_DIR", System.getenv("YAPS_PARITY_DIR") ?: "")
    environment("YAPS_GPU", System.getenv("YAPS_GPU") ?: "1")
    environment("YAPS_MRC_RECORD", System.getenv("YAPS_MRC_RECORD") ?: "0")
    environment("YAPS_BUDGET_SCAN", System.getenv("YAPS_BUDGET_SCAN") ?: "")
    environment("YAPS_BUDGET_PAGES", System.getenv("YAPS_BUDGET_PAGES") ?: "30")
    environment("YAPS_STUDY_DIR", System.getenv("YAPS_STUDY_DIR") ?: "")
    environment("YAPS_STUDY_DIM", System.getenv("YAPS_STUDY_DIM") ?: "1024")
    environment("YAPS_STUDY_PAGES", System.getenv("YAPS_STUDY_PAGES") ?: "")
    environment("YAPS_STUDY_TAG", System.getenv("YAPS_STUDY_TAG") ?: "")
    outputs.upToDateWhen { false }
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
