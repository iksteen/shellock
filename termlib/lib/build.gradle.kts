import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.roborazzi)
    id("kotlin-parcelize")
}

// The unit tests run the native terminal on the host JVM.
val hostJniDir = layout.buildDirectory.dir("host-jni")
val cppSourceDir = layout.projectDirectory.dir("src/main/cpp")

val cmakeConfigureHost = tasks.register<Exec>("cmakeConfigureHost") {
    inputs.dir(cppSourceDir)
    outputs.file(hostJniDir.map { it.file("CMakeCache.txt") })
    commandLine(
        "cmake",
        "-S",
        cppSourceDir.asFile.absolutePath,
        "-B",
        hostJniDir.get().asFile.absolutePath,
        "-DCMAKE_BUILD_TYPE=Debug",
    )
}

val cmakeBuildHost = tasks.register<Exec>("cmakeBuildHost") {
    dependsOn(cmakeConfigureHost)
    inputs.dir(cppSourceDir)
    outputs.file(hostJniDir.map { it.file("libjni_cb_term.so") })
    commandLine("cmake", "--build", hostJniDir.get().asFile.absolutePath, "--target", "jni_cb_term")
}

android {
    namespace = "org.connectbot.terminal"
    compileSdk = 37
    compileSdkMinor = 1

    defaultConfig {
        // As upstream: the unit tests also cover old Android versions.
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    ndkVersion = "27.1.12297006"

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all { testTask ->
                testTask.dependsOn(cmakeBuildHost)
                testTask.jvmArgs("-Djava.library.path=${hostJniDir.get().asFile.absolutePath}")
                testTask.maxParallelForks = 4
            }
        }
    }

    sourceSets {
        getByName("test").kotlin.directories.add("src/sharedTest/java")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    implementation(libs.slf4j.api)

    testImplementation(composeBom)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi.capture)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.slf4j.test)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

roborazzi {
    outputDir.set(file("src/test/roborazzi"))
}
