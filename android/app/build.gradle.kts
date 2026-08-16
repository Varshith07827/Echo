plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.echo.audio"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.echo.audio"
        // AudioPlaybackCaptureConfiguration was introduced in Android 10 (API 29).
        // There is no supported way to capture other apps' audio below this level,
        // so 29 is a hard floor rather than a product decision.
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Ktor's JVM artifacts reference java.time APIs that are only present
        // natively from API 26. Desugaring keeps our minSdk of 29 honest without
        // pinning an older Ktor release.
        isCoreLibraryDesugaringEnabled = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    buildFeatures {
        compose = true
        // AGP 8 no longer generates BuildConfig unless asked. EchoLog uses
        // BuildConfig.DEBUG to compile verbose logging out of release builds.
        buildConfig = true
    }

    packaging {
        resources {
            // Ktor ships duplicated metadata across its modules.
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/INDEX.LIST"
            excludes += "/META-INF/io.netty.versions.properties"
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.websockets)

    implementation(libs.zxing.core)

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.json)
}

/**
 * Compiles the TypeScript browser client into `src/main/assets/web` so the APK
 * always ships a client that matches the server it talks to.
 *
 * The task is skipped (with a warning, not a failure) when Node is unavailable,
 * because the generated JS is committed to the repository. That keeps a plain
 * `./gradlew assembleDebug` working on a machine with no Node toolchain, while
 * still regenerating assets automatically for anyone editing the TypeScript.
 */
val webClientDir = rootProject.file("../web")

val buildWebClient by tasks.registering(Exec::class) {
    group = "echo"
    description = "Compiles the TypeScript browser client into app assets."

    workingDir = webClientDir
    commandLine("sh", "-c", "npm run build")

    inputs.dir(webClientDir.resolve("src"))
    inputs.dir(webClientDir.resolve("public"))
    inputs.file(webClientDir.resolve("tsconfig.json"))
    outputs.dir(file("src/main/assets/web"))

    isIgnoreExitValue = true
    onlyIf {
        val nodeAvailable = runCatching {
            ProcessBuilder("node", "--version").start().waitFor() == 0
        }.getOrDefault(false)
        val npmAvailable = runCatching {
            ProcessBuilder("npm", "--version").start().waitFor() == 0
        }.getOrDefault(false)

        val available = nodeAvailable && npmAvailable
        if (!available) {
            logger.warn("Echo: Node or npm not found, using the committed web client in assets/web.")
        }
        available
    }
}

tasks.named("preBuild") {
    dependsOn(buildWebClient)
}
