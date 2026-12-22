import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.ByteArrayOutputStream
import java.util.zip.ZipFile
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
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

    testOptions.unitTests {
        isIncludeAndroidResources = true
        all {
            // Sessions have a real terminal, also on the host.
            it.dependsOn(":termlib:cmakeBuildHost")
            it.systemProperty("java.library.path", project(":termlib").layout.buildDirectory.dir("host-jni").get().asFile.path)
        }
    }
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

/**
 * Collects the licences of everything that ends up in the app, for its Licences screen. What cannot
 * be found out is in licenses/components.json. A library without a known licence fails the build.
 */
abstract class LicensesTask : DefaultTask() {
    @get:Internal abstract val root: DirectoryProperty

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    /** The Android libraries, as group:name:version, and where they are. */
    @get:Input abstract val libraries: MapProperty<String, String>

    @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

    @get:Inject abstract val exec: ExecOperations

    private val texts = linkedMapOf<String, Pair<Int, String>>()

    private fun add(text: String): Int =
        texts.getOrPut(text.lowercase().split(Regex("\\s+")).joinToString(" ").trim()) { texts.size to text.trim('\n', '\r') }.first

    private fun file(path: Any?) = root.get().file(path as String).asFile.readText()

    private fun entry(section: String, name: String, version: String, license: String, url: String, texts: List<Int>): Map<String, Any> {
        if (texts.isEmpty()) throw GradleException("No licence text for $name ($license): see licenses/components.json")
        return mapOf("section" to section, "name" to name, "version" to version, "license" to license, "url" to url, "texts" to texts.distinct())
    }

    @TaskAction
    @Suppress("UNCHECKED_CAST")
    fun collect() {
        val known = JsonSlurper().parseText(file("licenses/components.json")) as Map<String, Any>
        val standard = known["texts"] as Map<String, String>
        val included = (known["included"] as List<Map<String, Any>>).map {
            entry("INCLUDED", it["name"] as String, "", it["license"] as String, it["url"] as String, (it["files"] as List<*>).map { path -> add(file(path)) })
        }
        val result = mapOf(
            "components" to included + android(known["android"] as Map<String, Map<String, Any>>, standard) + rust(standard),
            "texts" to texts.values.map { it.second },
        )
        outputDirectory.get().file("licenses.json").asFile.writeText(JsonOutput.toJson(result))
    }

    private fun android(known: Map<String, Map<String, Any>>, standard: Map<String, String>) =
        libraries.get().toSortedMap().entries.groupBy { it.key.substringBefore(':') }.map { (group, modules) ->
            val rules = modules.map { (id, path) ->
                val rule = known.filterKeys(id::startsWith).maxByOrNull { it.key.length }?.value
                    ?: throw GradleException("What is the licence of $id? Add it to licenses/components.json")
                val found = ZipFile(path).use { zip ->
                    zip.entries().asSequence().filter { Regex("(META-INF/(.*/)?)?(LICENSE|NOTICE)(\\.txt)?").matches(it.name) }
                        .map { add(zip.getInputStream(it).reader().readText()) }.toList()
                } + (rule["files"] as List<*>?).orEmpty().map { add(file(it)) }
                rule to found.ifEmpty { listOfNotNull(standard[rule["license"]]).map { add(file(it)) } }
                    .ifEmpty { throw GradleException("No licence text for $id: see licenses/components.json") }
            }
            entry(
                "ANDROID", group, modules.joinToString("\n") { it.key.substringAfter(':').replace(':', ' ') },
                rules.map { it.first["license"] as String }.distinct().joinToString(" AND "), rules.first().first["url"] as String, rules.flatMap { it.second },
            )
        }

    /** The crates that are linked into the core: not those that only run while building it. */
    @Suppress("UNCHECKED_CAST")
    private fun rust(standard: Map<String, String>): List<Map<String, Any>> {
        val output = ByteArrayOutputStream()
        exec.exec {
            workingDir = root.get().dir("rust").asFile
            commandLine(
                "cargo", "metadata", "--format-version", "1", "--locked",
                "--filter-platform", "aarch64-linux-android", "--filter-platform", "x86_64-linux-android",
            )
            standardOutput = output
        }
        val metadata = JsonSlurper().parseText(output.toString("UTF-8")) as Map<String, Any>
        val packages = (metadata["packages"] as List<Map<String, Any?>>).associateBy { it["id"] as String }
        val nodes = ((metadata["resolve"] as Map<String, Any>)["nodes"] as List<Map<String, Any>>).associateBy { it["id"] as String }
        val linked = linkedSetOf<String>()
        val pending = ArrayDeque(packages.filterValues { it["name"] == "shellock-ffi" }.keys)
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if ((packages.getValue(id)["targets"] as List<Map<String, Any>>).any { "proc-macro" in it["kind"] as List<*> }) continue
            if (!linked.add(id)) continue
            for (dependency in nodes.getValue(id)["deps"] as List<Map<String, Any>>) {
                if ((dependency["dep_kinds"] as List<Map<String, Any?>>).any { it["kind"] == null }) pending += dependency["pkg"] as String
            }
        }
        // Those without a source are in this repository.
        return linked.map(packages::getValue).filter { it["source"] != null }.sortedBy { "${it["name"]} ${it["version"]}" }.map { crate ->
            val license = crate["license"] as String? ?: "see below"
            val found = File(crate["manifest_path"] as String).parentFile.listFiles().orEmpty().sorted()
                .filter { it.isFile && Regex("(un)?licen[cs]e.*|copying.*|notice.*|copyright.*", RegexOption.IGNORE_CASE).matches(it.name) }
                .map { add(it.readText()) }
                .ifEmpty { standard.filterKeys { it in license.split(Regex("[ ()/]+")) }.values.map { add(file(it)) } }
            val name = crate["name"] as String
            val version = crate["version"] as String
            entry("RUST", name, version, license, "https://crates.io/crates/$name/$version", found)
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

/**
 * The version comes from the tag: v1.2.3, or v1.2.3-rc.1 for a release candidate. Builds on GitHub
 * name it in SHELLOCK_VERSION. Others take the latest tag, so that they install over that release.
 */
abstract class VersionSource : ValueSource<String, VersionSource.Parameters> {
    interface Parameters : ValueSourceParameters {
        val given: Property<String>
        val directory: DirectoryProperty
    }

    @get:Inject abstract val exec: ExecOperations

    override fun obtain(): String {
        parameters.given.orNull?.let { version ->
            requireNotNull(code(version)) { "\"$version\" is not a version like 1.2.3 or 1.2.3-rc.1" }
            return version
        }
        val tags = ByteArrayOutputStream()
        try {
            exec.exec {
                workingDir = parameters.directory.get().asFile
                commandLine("git", "tag", "--merged", "HEAD", "--list", "v*")
                standardOutput = tags
                errorOutput = ByteArrayOutputStream()
                isIgnoreExitValue = true
            }
        } catch (_: Exception) {
            // No git, or not a clone.
        }
        val latest = tags.toString().lines().map { it.removePrefix("v") }.filter { code(it) != null }.maxByOrNull { code(it)!! }
        return (latest ?: "0.0.0") + "+dev"
    }

    companion object {
        private val pattern = Regex("(0|[1-9]\\d{0,2})\\.(0|[1-9]\\d?)\\.(0|[1-9]\\d?)(?:-rc\\.([1-9]\\d?))?(?:\\+dev)?")

        /** Increases with each version: 1.2.3-rc.1 is 1020301, rc.2 is 1020302, and 1.2.3 itself 1020399. */
        fun code(version: String): Int? {
            val (major, minor, patch, candidate) = pattern.matchEntire(version)?.destructured ?: return null
            if (candidate == "99") return null
            return ((major.toInt() * 100 + minor.toInt()) * 100 + patch.toInt()) * 100 + (candidate.toIntOrNull() ?: 99)
        }
    }
}

val version = providers.of(VersionSource::class) {
    parameters.given.set(providers.environmentVariable("SHELLOCK_VERSION"))
    parameters.directory.set(rootProject.layout.projectDirectory)
}

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            output.versionName.set(version)
            output.versionCode.set(version.map { VersionSource.code(it)!! })
        }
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
        val licenses = tasks.register<LicensesTask>("licenses$name") {
            root.set(rootProject.layout.projectDirectory)
            sources.from(
                rustWorkspace.file("Cargo.lock"), fileTree(rustWorkspace) { include("*/Cargo.toml", "*/LICENSE*", "*/src/**/LICENSE") },
                rootProject.fileTree("licenses"), rootProject.files("LICENSE", "NOTICE", "termlib/LICENSE", "termlib/lib/src/main/cpp/libvterm/LICENSE"),
            )
            libraries.set(
                variant.runtimeConfiguration.incoming.artifactView { componentFilter { it is ModuleComponentIdentifier } }
                    .artifacts.resolvedArtifacts.map { all -> all.associate { it.id.componentIdentifier.displayName to it.file.absolutePath } },
            )
        }
        variant.sources.assets?.addGeneratedSourceDirectory(licenses, LicensesTask::outputDirectory)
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
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.espresso)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.runner)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
