import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
}

val androidNdk = "27.1.12297006"
val androidMinSdk = 30

android {
    namespace = "org.thegraveyard.shellock"
    compileSdk = 37
    compileSdkMinor = 1
    ndkVersion = androidNdk

    defaultConfig {
        applicationId = "org.thegraveyard.shellock"
        minSdk = androidMinSdk
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }

    testOptions.unitTests.isIncludeAndroidResources = true
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

room {
    schemaDirectory("$projectDir/schemas")
}

/** Cross-compiles the Rust core. Cargo does its own up-to-date checks. */
abstract class CargoNdkTask : DefaultTask() {
    @get:Internal abstract val workspace: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input abstract val optimized: Property<Boolean>

    @get:Input abstract val platform: Property<Int>

    @get:Input abstract val ndkDirectory: Property<String>

    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @get:Inject abstract val exec: ExecOperations

    @TaskAction
    fun build() {
        exec.exec {
            workingDir = workspace.get().asFile
            environment("ANDROID_NDK_HOME", ndkDirectory.get())
            environment("RUSTFLAGS", "-Clink-arg=-Wl,-z,max-page-size=16384")
            commandLine(
                listOf("cargo", "ndk", "-t", "arm64-v8a", "-t", "x86_64", "-P", platform.get().toString()) +
                    listOf("-o", outputDirectory.get().asFile.absolutePath) +
                    listOf("build", "--locked", "-p", "shellock-ffi", "--lib") +
                    if (optimized.get()) listOf("--release") else emptyList(),
            )
        }
    }
}

/** Generates the Kotlin side of the Rust interface from a host build of the core. */
abstract class UniffiBindingsTask : DefaultTask() {
    @get:Internal abstract val workspace: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @get:Inject abstract val exec: ExecOperations

    @TaskAction
    fun generate() {
        val directory = workspace.get().asFile
        val library = directory.resolve("target/debug").resolve(System.mapLibraryName("shellock"))
        exec.exec {
            workingDir = directory
            commandLine("cargo", "build", "--locked", "-p", "shellock-ffi", "--features", "bindgen")
        }
        exec.exec {
            workingDir = directory
            commandLine(
                "target/debug/uniffi-bindgen", "generate", library.absolutePath,
                "--language", "kotlin", "--no-format", "--out-dir", outputDirectory.get().asFile.absolutePath,
            )
        }
    }
}

val rustWorkspace = rootProject.layout.projectDirectory.dir("rust")
val rustSources = fileTree(rustWorkspace) {
    include("Cargo.toml", "Cargo.lock", "*/Cargo.toml", "*/uniffi.toml", "*/src/**")
}

val uniffiBindings = tasks.register<UniffiBindingsTask>("uniffiBindings") {
    workspace.set(rustWorkspace)
    sources.from(rustSources)
}

androidComponents {
    onVariants { variant ->
        val name = variant.name.replaceFirstChar(Char::uppercase)
        val cargo = tasks.register<CargoNdkTask>("cargoNdk$name") {
            workspace.set(rustWorkspace)
            sources.from(rustSources)
            optimized.set(variant.buildType != "debug")
            platform.set(androidMinSdk)
            ndkDirectory.set(
                sdkComponents.sdkDirectory.map { it.dir("ndk/$androidNdk").asFile.absolutePath },
            )
        }
        variant.sources.jniLibs?.addGeneratedSourceDirectory(cargo, CargoNdkTask::outputDirectory)
        variant.sources.kotlin?.addGeneratedSourceDirectory(uniffiBindings, UniffiBindingsTask::outputDirectory)
    }
}

dependencies {
    implementation(project(":termlib"))
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.datastore)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.runtime)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(variantOf(libs.jna) { artifactType("aar") })
    ksp(libs.androidx.room.compiler)

    testImplementation(libs.androidx.test.core)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.espresso)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
