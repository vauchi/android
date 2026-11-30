import java.security.MessageDigest
import org.gradle.api.tasks.PathSensitivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.android.compose.screenshot")
    id("com.github.triplet.play")
}

// Local bindings: build with ./gradlew assembleDebug -PlocalBindings
// to use jniLibs + Kotlin source from `just bindings` instead of Maven AAR.
// See: .claude/docs/local-bindings.md
val useLocalBindings = project.hasProperty("localBindings") || System.getenv("VAUCHI_LOCAL_BINDINGS") != null

android {
    namespace = "app.vauchi"
    compileSdk = 36

    defaultConfig {
        applicationId = "app.vauchi"
        minSdk = 26  // Android 8.0 - 94.8% coverage
        targetSdk = 36
        versionCode = 6
        versionName = "0.1.5"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Timestamp-based build ID for dev diagnostics
        val buildTimestamp = SimpleDateFormat("yyyyMMdd-HHmmss").apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date())
        buildConfigField("String", "BUILD_ID", "\"$buildTimestamp\"")
        // -PrequireUserAuth keeps Keystore keys bound to user authentication
        // in a debug build, so the device rig can drive Core's locked start
        // without release signing (vauchi/private#580).
        buildConfigField(
            "boolean",
            "REQUIRE_USER_AUTH",
            (project.findProperty("requireUserAuth")?.toString()?.let { it.isEmpty() || it.toBoolean() } == true)
                .toString(),
        )

        // Digest of the locale catalogue packaged from ../locales. The
        // extracted copy under filesDir is reused only while this matches,
        // so a catalogue edit always reaches the device even when the
        // version is unchanged. Reading the files here makes them
        // configuration-cache inputs, so the digest cannot go stale.
        val localesDigest = rootProject.file("../locales")
            .listFiles { f -> f.isFile && f.name.matches(Regex("^[a-z]{2}(-[A-Z]{2})?\\.json$")) }
            ?.sortedBy { it.name }
            ?.fold(MessageDigest.getInstance("SHA-256")) { md, f ->
                md.apply { update(f.name.toByteArray()); update(f.readBytes()) }
            }
            ?.digest()
            ?.joinToString("") { "%02x".format(it) }
            ?.take(16)
            ?: "none"
        buildConfigField("String", "LOCALES_DIGEST", "\"$localesDigest\"")

        // Load native libraries for these ABIs
        // arm64-v8a: Modern 64-bit ARM devices
        // armeabi-v7a: Older 32-bit ARM devices (still ~10% of market)
        // x86_64: Emulator (included for local dev with local bindings)
        ndk {
            abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a", "x86_64"))
        }
    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("ANDROID_KEYSTORE_PATH")
            if (ksPath != null) {
                storeFile = file(ksPath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                    ?: error("ANDROID_KEYSTORE_PASSWORD must be set when ANDROID_KEYSTORE_PATH is provided")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                    ?: error("ANDROID_KEY_ALIAS must be set when ANDROID_KEYSTORE_PATH is provided")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
                    ?: error("ANDROID_KEY_PASSWORD must be set when ANDROID_KEYSTORE_PATH is provided")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release")
            // Bundle native debug symbols so Play crash/ANR reports for the
            // Rust/JNA .so libraries are symbolicated (silences the upload
            // "native code without debug symbols" warning).
            ndk { debugSymbolLevel = "FULL" }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    experimentalProperties["android.experimental.enableScreenshotTest"] = true

    // Host-JVM tests that touch UniFFI need the native library for the host
    // platform: the layoutlib preview screenshot tests and the Robolectric
    // screen walk (`app.vauchi.screenshots.ScreenWalkScreenshotTest`, run by
    // `testDebugUnitTest`). Every Test task gets the path so the walk runs
    // under plain `./gradlew test` too; tests that never load Core ignore it.
    // The library is built by CI (test:screenshots job) or locally with
    // `cargo build -p vauchi-platform --release` from a core checkout at the
    // pinned AAR tag, copied into app/native-host-libs/.
    // See: 2026-03-18-android-screenshot-native-dep
    val hostNativeLibDir = file("native-host-libs")
    tasks.withType<Test>().configureEach {
        systemProperty("jna.library.path", hostNativeLibDir.absolutePath)
        // The walk skips itself without the library, so a run must not be
        // replayed from cache once the library appears.
        inputs.files(fileTree(hostNativeLibDir))
        systemProperty("robolectric.logging", "stdout")
        systemProperty(
            "robolectric.dependency.repo.url",
            "https://maven-central.storage-download.googleapis.com/maven2",
        )
        systemProperty("vauchi.screenshotDir", layout.buildDirectory.dir("screenshots").get().asFile.absolutePath)
        // Core's screen catalogue replay (`ScreenCatalogRenderTest`): the
        // catalogue path arrives as a gradle property so CI can point at
        // whichever fixture it fetched; the test skips itself without one.
        providers.gradleProperty("vauchi.screenCatalog").orNull?.let { catalog ->
            val file = rootProject.file(catalog)
            systemProperty("vauchi.screenCatalog", file.absolutePath)
            inputs.file(file)
        }
        systemProperty(
            "vauchi.screenCatalogDir",
            providers
                .gradleProperty("vauchi.screenCatalogDir")
                .map { rootProject.file(it).absolutePath }
                .getOrElse(layout.buildDirectory.dir("screen-catalog").get().asFile.absolutePath),
        )
    }

    testOptions {
        // The screen walk launches MainActivity from the manifest and needs
        // its theme, splash attributes, and locale assets under Robolectric.
        unitTests.isIncludeAndroidResources = true
    }

    lint {
        lintConfig = file("lint.xml")
    }

    // Pull locale JSON catalogs from the shared `locales/` repo so the
    // packaged APK includes the latest translations without duplicating
    // them inside the Android sub-repo. Files land at the asset root, and
    // `LocalizationManager` discovers them by locale-like filename.
    sourceSets.getByName("main") {
        assets.srcDir(rootProject.file("../locales"))
    }

    // When using local bindings, include the locally-generated Kotlin source.
    // Files live in src/local-bindings/kotlin/ (not the default source set),
    // so they're only compiled when explicitly added.
    if (useLocalBindings) {
        sourceSets.getByName("main") {
            kotlin.srcDir("src/local-bindings/kotlin")
            // UI code that depends on UniFFI-generated types (e.g. MobileOnboardingWorkflow).
            // Only compiled when bindings are available locally. After core release publishes
            // bindings with these types, move files back to the main source set.
            kotlin.srcDir("src/binding-dependent/kotlin")
        }
        sourceSets.getByName("test") {
            // Unit tests that exercise classes from the binding-dependent source
            // set (e.g. ExchangeCommandHandler). Mirrors the main-side conditional
            // include so CI's `test:unit` (which runs without -PlocalBindings)
            // does not see and fail to compile these tests.
            kotlin.srcDir("src/test/binding-dependent/kotlin")
        }
    } else {
        // Without -PlocalBindings the published Maven AAR is the only intended
        // source for native libs. `just bindings` writes a host-arch
        // libvauchi_platform.so into src/main/jniLibs/ for screenshot tests
        // and local iteration; if that file lags the pinned AAR's UniFFI
        // surface, Gradle merges them and the loser of the dedup race ends up
        // at runtime — producing a `UniFFI API checksum mismatch` crash on
        // first JNI call. Excluding src/main/jniLibs/ from the variant when
        // localBindings is off makes the AAR the single source of truth.
        sourceSets.getByName("main") {
            jniLibs.setSrcDirs(emptyList<Any>())
        }
    }

    packaging {
        resources {
            excludes += listOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.kotlin_module",
                "META-INF/versions/**"
            )
        }
        jniLibs {
            useLegacyPackaging = false
            // Don't keep debug symbols in release for smaller APK
        }
    }
}

play {
    track.set("internal")
    val saPath = System.getenv("GOOGLE_PLAY_SERVICE_ACCOUNT")
    if (saPath != null) {
        serviceAccountCredentials.set(file(saPath))
    }
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// Api36BehaviourContractTest reads the manifest and this file at runtime to
// guard the declarations Android 16 behaviour depends on. Gradle cannot infer
// those from the test classpath, so without declaring them the task stays
// up-to-date when the manifest changes and the guard silently never re-runs —
// observed: injecting an orientation lock left the build green until
// --rerun-tasks was passed.
tasks.withType<Test>().configureEach {
    inputs.file("src/main/AndroidManifest.xml")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("build.gradle.kts")
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

dependencies {
    implementation("app.vauchi:android-display:0.1.0")
    // Runtime activation must retire the legacy HCE service first (private#773).
    testImplementation("app.vauchi:android-hw:0.1.0")
    // Core Android
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.biometric:biometric:1.1.0")

    // Jetpack Compose
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.8.5")

    // ViewModel
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Serialization (for ContentUpdateWorker)
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // WorkManager for background sync
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // CameraX for QR scanning (camera access only — decoding is Rust via UniFFI)
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")

    // VauchiPlatform native bindings
    if (useLocalBindings) {
        // Local: JNA needed explicitly (Maven AAR bundles it, local jniLibs don't)
        implementation("net.java.dev.jna:jna:5.14.0@aar")
    } else {
        // Remote: published AAR includes JNA + JNI libs + Kotlin bindings
        implementation("app.vauchi:vauchi-platform:0.112.0")
    }

    // Testing
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.mockito:mockito-core:5.14.2")
    testImplementation("org.mockito.kotlin:mockito-kotlin:5.4.0")
    testImplementation("org.robolectric:robolectric:4.16.1")
    // Robolectric 4.16.1 shades ASM 9.8, which cannot read JDK 26 class
    // files (major version 70) — unit tests die with
    // "IllegalArgumentException at ClassReader" on JDK 26 runners
    // (robolectric/robolectric#11204). Force ASM 9.10 on the test
    // classpath; drop this pin once Robolectric 4.17 stable ships.
    testImplementation("org.ow2.asm:asm:9.10.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("androidx.arch.core:core-testing:2.2.0")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.work:work-testing:2.9.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    // The published AAR bundles JNA's Android dispatch library only; host-JVM
    // tests that load Core need the plain jar's darwin/linux libjnidispatch.
    testImplementation("net.java.dev.jna:jna:5.14.0")
    androidTestImplementation(kotlin("test"))
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // Screenshot testing (Compose Preview Screenshot Testing)
    screenshotTestImplementation("com.android.tools.screenshot:screenshot-validation-api:0.0.1-alpha13")
    screenshotTestImplementation("androidx.compose.ui:ui-tooling")
    if (useLocalBindings) {
        screenshotTestImplementation("net.java.dev.jna:jna:5.14.0@aar")
    } else {
        screenshotTestImplementation("app.vauchi:vauchi-platform:0.112.0")
    }
    screenshotTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    screenshotTestImplementation("androidx.compose.ui:ui")
    screenshotTestImplementation("androidx.compose.ui:ui-graphics")
    screenshotTestImplementation("androidx.compose.ui:ui-tooling-preview")
    screenshotTestImplementation("androidx.compose.material3:material3")
}

apply(from = rootProject.file("test-coverage.gradle"))


abstract class VerifyDisplayDependencyTask : DefaultTask() {
    @get:Input
    abstract val projectsByClasspath: MapProperty<String, List<String>>

    @get:Input
    abstract val modulesByClasspath: MapProperty<String, List<String>>

    @get:Classpath
    abstract val artifactFiles: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        val modules = modulesByClasspath.get()
        projectsByClasspath.get().forEach { (name, projects) ->
            check(":display" !in projects) { "$name must consume the published android-display artifact" }
            // The instrumentation APK reuses dependencies packaged in its tested app.
            val providedByApp = name == "debugAndroidTestRuntimeClasspath"
            listOf("android-display" to "0.1.0", "contract" to "0.103.0").forEach { (module, version) ->
                val prefix = "app.vauchi:$module:"
                val selected = modules.getValue(name).filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
                check(selected == listOf(version) || (providedByApp && selected.isEmpty())) {
                    "Unexpected $module cohort on $name: $selected"
                }
            }
        }
    }

    companion object {
        fun projectPaths(root: org.gradle.api.artifacts.result.ResolvedComponentResult): List<String> {
            val pending = ArrayDeque<org.gradle.api.artifacts.result.ResolvedComponentResult>()
            val visited = mutableSetOf<org.gradle.api.artifacts.component.ComponentIdentifier>()
            val projects = mutableListOf<String>()
            pending.add(root)
            while (pending.isNotEmpty()) {
                val component = pending.removeFirst()
                if (!visited.add(component.id)) continue
                (component.id as? org.gradle.api.artifacts.component.ProjectComponentIdentifier)?.let {
                    projects.add(it.projectPath)
                }
                component.dependencies.filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                    .forEach { pending.add(it.selected) }
            }
            return projects.sorted()
        }
    }
}

val verifyDisplayDependency by tasks.registering(VerifyDisplayDependencyTask::class) {
    listOf("debugRuntimeClasspath", "releaseRuntimeClasspath", "debugUnitTestRuntimeClasspath", "debugAndroidTestRuntimeClasspath").forEach { name ->
        val incoming = configurations.getByName(name).incoming
        val external = incoming.artifactView {
            componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier }
        }.artifacts
        projectsByClasspath.put(name, incoming.resolutionResult.rootComponent.map { root ->
            VerifyDisplayDependencyTask.projectPaths(root)
        })
        modulesByClasspath.put(name, external.resolvedArtifacts.map { artifacts ->
            artifacts.map { it.id.componentIdentifier as org.gradle.api.artifacts.component.ModuleComponentIdentifier }
                .map { "${it.group}:${it.module}:${it.version}" }.distinct().sorted()
        })
        artifactFiles.from(external.artifactFiles)
    }
}
