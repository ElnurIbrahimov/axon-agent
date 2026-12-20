import com.android.build.api.dsl.Packaging
import org.gradle.api.tasks.testing.Test
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    // audit-2026-10-23 6.1 - coverage is measured where the logic is, not only in the pilot.
    jacoco
}

android {
    namespace = "me.rerere.rikkahub"
    compileSdk = 37
    // Same pinned NDK as the library modules (rikkahub.ndkVersion in gradle.properties).
    ndkVersion = providers.gradleProperty("rikkahub.ndkVersion").get()

    defaultConfig {
        applicationId = "excp.rikkahub"
        minSdk = 26
        targetSdk = 37
        // Local fork identity (Phase 12.1 / D13): upstream ExTV ships 2.5.1 (187); the
        // -myagent suffix + bumped code keep this fork's installs distinguishable and
        // updatable without touching the upstream version line.
        versionCode = 284
        // The name moves with every phone install, in the release commit itself (docs/releases.md
        // "How a release is cut"); versionCode stays 284. That is not a rollback that keeps data:
        // since Room schema 66 a build from before it cannot open the database, so reinstalling the
        // previous APK crashes the old app into Safe Mode. Going back means uninstalling, installing
        // the old APK and importing a backup made on the OLD build before the upgrade, with
        // Credentials on: the old build refuses a backup the new one made ("This backup was created
        // by a newer version"). The uninstall also deletes the pre-upgrade copy, the auto snapshots
        // and the Keystore-sealed secrets.
        versionName = "2.8.93-myagent"
        // The commit a build came from: tools/release.sh passes -Prikkahub.gitSha (a Gradle
        // property rather than a git call here, so a new commit does not invalidate the
        // configuration cache). Local builds say "dev".
        buildConfigField("String", "GIT_SHA", "\"${providers.gradleProperty("rikkahub.gitSha").getOrElse("dev")}\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Gemini sign-in borrows Google's Antigravity OAuth client, which is not committed (see
        // GeminiOAuthManager): local.properties or env vars supply it; without them sign-in
        // reports that the build has none.
        val geminiClient = Properties().apply {
            rootProject.file("local.properties").takeIf { it.exists() }?.let { f -> FileInputStream(f).use { load(it) } }
        }
        fun geminiClientValue(property: String, env: String): String =
            (System.getenv(env) ?: geminiClient.getProperty(property) ?: "").trim().replace("\"", "")
        buildConfigField("String", "GEMINI_OAUTH_CLIENT_ID", "\"${geminiClientValue("gemini.oauth.clientId", "GEMINI_OAUTH_CLIENT_ID")}\"")
        buildConfigField("String", "GEMINI_OAUTH_CLIENT_SECRET", "\"${geminiClientValue("gemini.oauth.clientSecret", "GEMINI_OAUTH_CLIENT_SECRET")}\"")

        // Audit 2026-10-18 P2.2.4 - the ABI set lives in `splits.abi.include` below (single
        // source: gradle.properties). Setting ndk.abiFilters here too is rejected by the
        // Android Gradle plugin when splits are enabled ("conflicting configuration"), and
        // with a universal APK no longer forced every packaged ABI comes from the split.
    }

    // Audit 2026-10-18 P1.5.8 - distribution dimension:
    //  - full: every capability the app ships (SMS, call log, all-files, accessibility).
    //  - foss: chat-first build WITHOUT those sensitive permissions; the accessibility
    //    service is removed from the merged manifest in src/foss/AndroidManifest.xml.
    // The full flavor is the default (existing task names gain the `Full` infix, e.g.
    // :app:assembleFullDebug / :app:testFullDebugUnitTest; CI, tools/verify.sh and
    // tools/release.sh were updated in the same change). The foss variant uses its own
    // applicationId suffix so both builds can coexist on a device.
    flavorDimensions += "distribution"
    productFlavors {
        create("full") {
            dimension = "distribution"
        }
        create("foss") {
            dimension = "distribution"
            applicationIdSuffix = ".foss"
            versionNameSuffix = "-foss"
        }
    }

    splits {
        abi {
            // Audit 2026-10-18 P2.2.3 - was `gradle.startParameter.taskNames`, a classic
            // configuration-cache hazard (task names are not a safe configuration input).
            // Bundle builds opt in explicitly; the artifact type no longer depends on how
            // the build was invoked.
            val isBuildingBundle = providers.gradleProperty("rikkahub.buildBundle")
                .map { it.toBoolean() }
                .getOrElse(false)
            isEnable = !isBuildingBundle
            reset()
            include(*providers.gradleProperty("rikkahub.abiFilters").get().split(",").toTypedArray())
            // Audit 2026-10-18 P2.2.4 - the universal APK duplicates the per-ABI outputs
            // (12 artifacts: 4 types x 3 combos). Drop it by default; opt in with
            // -Prikkahub.universalApk=true for devices that need a single fat APK.
            isUniversalApk = providers.gradleProperty("rikkahub.universalApk")
                .map { it.toBoolean() }
                .getOrElse(false)
        }
    }

    signingConfigs {
        create("release") {
            // Audit 2026-10-18 P2.2.1 - CI/release signing comes from the environment first
            // (RIKKAHUB_KEYSTORE / RIKKAHUB_KEYSTORE_PASSWORD / RIKKAHUB_KEY_ALIAS /
            // RIKKAHUB_KEY_PASSWORD), with the maintainer local.properties as the fallback.
            // A partially set environment is a hard configuration error: falling back to
            // local.properties there would silently sign with the wrong key.
            val envStore = providers.environmentVariable("RIKKAHUB_KEYSTORE").orNull
            val envStorePassword = providers.environmentVariable("RIKKAHUB_KEYSTORE_PASSWORD").orNull
            val envKeyAlias = providers.environmentVariable("RIKKAHUB_KEY_ALIAS").orNull
            val envKeyPassword = providers.environmentVariable("RIKKAHUB_KEY_PASSWORD").orNull
            val envProvided = listOf(envStore, envStorePassword, envKeyAlias, envKeyPassword)
            val anyEnv = envProvided.any { !it.isNullOrBlank() }
            require(!anyEnv || envProvided.all { !it.isNullOrBlank() }) {
                "Release signing: set all of RIKKAHUB_KEYSTORE, RIKKAHUB_KEYSTORE_PASSWORD, " +
                    "RIKKAHUB_KEY_ALIAS and RIKKAHUB_KEY_PASSWORD, or none (local.properties fallback)."
            }

            val localProperties = Properties()
            val localPropertiesFile = rootProject.file("local.properties")
            if (localPropertiesFile.exists()) {
                localPropertiesFile.inputStream().use { localProperties.load(it) }
            }

            val storeFilePath = envStore ?: localProperties.getProperty("storeFile")
            val storePasswordValue = envStorePassword ?: localProperties.getProperty("storePassword")
            val keyAliasValue = envKeyAlias ?: localProperties.getProperty("keyAlias")
            val keyPasswordValue = envKeyPassword ?: localProperties.getProperty("keyPassword")

            if (storeFilePath != null && storePasswordValue != null &&
                keyAliasValue != null && keyPasswordValue != null
            ) {
                storeFile = file(storeFilePath)
                storePassword = storePasswordValue
                keyAlias = keyAliasValue
                keyPassword = keyPasswordValue
            } else {
                val missing = buildList {
                    if (storeFilePath == null) add("storeFile/RIKKAHUB_KEYSTORE")
                    if (storePasswordValue == null) add("storePassword/RIKKAHUB_KEYSTORE_PASSWORD")
                    if (keyAliasValue == null) add("keyAlias/RIKKAHUB_KEY_ALIAS")
                    if (keyPasswordValue == null) add("keyPassword/RIKKAHUB_KEY_PASSWORD")
                }
                // Audit 2026-10-18 P2.2.1 - a release build without signing is a broken
                // artifact, not a warning. Pass -Prikkahub.requireReleaseSigning=true (the
                // release tooling does, after its env check) to turn this into a hard
                // configuration failure; fail-fast is also enforced by tools/release.sh's
                // apksigner verification before anything is published.
                val requireSigning = providers.gradleProperty("rikkahub.requireReleaseSigning")
                    .map { it.toBoolean() }
                    .getOrElse(false)
                val message = "Release signing is not configured; missing $missing. " +
                    "Set the RIKKAHUB_* env vars or local.properties."
                if (requireSigning) throw GradleException(message)
                logger.warn("Signing config: $message Release builds would be UNSIGNED.")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            optimization {
                enable = true
            }
            // Security round - strip content-bearing debug logging from release builds
            // (see proguard-rules.pro).
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            buildConfigField("String", "VERSION_NAME", "\"${android.defaultConfig.versionName}\"")
            buildConfigField("String", "VERSION_CODE", "\"${android.defaultConfig.versionCode}\"")
            buildConfigField("String", "UPDATE_API_URL", "\"\"")
        }
        // I7.2 - release-like build the macrobenchmark module drives and the baseline
        // profile targets: same optimization as release so profile entries map to shipped
        // code, plus profileable so ART accepts a profiling trace.
        create("benchmark") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            isDebuggable = false
            isProfileable = true
            // Its own package, excp.rikkahub.benchmark. On the release package a benchmark install
            // replaced the owner's daily app (same id, same release key), and a connected
            // :benchmark run uninstalls its target afterwards, taking that app's data and its
            // Keystore-held keys with it. Profile rules name classes, not the package, so the
            // baseline profile generated here still applies to the release build.
            applicationIdSuffix = ".benchmark"
        }
        debug {
            applicationIdSuffix = ".debug"
            buildConfigField("String", "VERSION_NAME", "\"${android.defaultConfig.versionName}\"")
            buildConfigField("String", "VERSION_CODE", "\"${android.defaultConfig.versionCode}\"")
            buildConfigField("String", "UPDATE_API_URL", "\"\"")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Audit 2026-10-18 P2.4.2 - Robolectric pilot: a small set of JVM tests needs the
    // Android runtime (Room). Resources must be available for the manifest context.
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
    buildFeatures {
        compose = true
        buildConfig = true
        // agent-keyboard IPC (IKeyboardApi.aidl + EditorInfoBundle.aidl) and the Shizuku
        // user service (IShizukuUserService.aidl) both live in src/main/aidl.
        aidl = true
        // The static shortcuts' per-variant target package is a generated resValue (see the
        // androidComponents block below); AGP 9 generates none unless this is on.
        resValues = true
    }
    sourceSets {
        getByName("androidTest").assets.directories.add("$projectDir/schemas")
        // MigrationChainRobolectricTest builds old databases from the exported schemas. Local unit
        // tests get no test-source-set assets, so they ride on the test classpath instead.
        getByName("test").resources.directories.add("$projectDir/schemas")
    }
    androidResources {
        generateLocaleConfig = true
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            pickFirsts += "lib/*/libtermux.so"
        }
        resources {
            // Angus Mail and Jakarta Activation each ship these; the text is kept in
            // assets/licenses/ instead. The mail providers and mailcap files differ by name.
            pickFirsts += listOf("META-INF/LICENSE.md", "META-INF/NOTICE.md")
        }
    }
    lint {
        // Green gate: everything not fixed is pinned in the committed baseline; any NEW
        // issue (or a change to a pinned one) fails the task.
        // deep-10 C35 - make that promise true: warnings were passing green (they only
        // report unless warningsAsErrors is on), and lint only analyzed :app. Dependency
        // analysis now covers the library modules; currency warnings land in the baseline
        // (re-run updateLintBaseline periodically to keep them visible).
        baseline = file("lint-baseline.xml")
        warningsAsErrors = true
        checkDependencies = true
        // Rules a baseline cannot hold portably (an issue lint records at an absolute,
        // machine-specific path): see lint.xml and docs/references/local-hardening-notes.md.
        lintConfig = file("lint.xml")
        // FullBackupContent insists every <exclude> path lives under a previously
        // <include>'d root. Our backup_rules.xml + data_extraction_rules.xml use
        // include="upload/" + explicit excludes for databases / sharedpref /
        // datastore/ / known_hosts / browser-profile/ / local-models/ as
        // belt-and-suspenders defence: if anyone later adds a broader <include>
        // (e.g. domain="root"), the excludes still keep credentials and
        // multi-GB local LLM weights off the cloud-backup path. Lint reads that
        // pattern as redundant; the runtime accepts it. Keep the rules; mute
        // the check.
        disable.add("FullBackupContent")
        // MissingTranslation: `values` (English) is the one maintained locale. zh/ja/ko/ru/ar/
        // zh-rTW are carried as they are and intentionally partial - Android falls back to
        // the default at runtime, and the 1,000+ lint entries drown every real finding. New
        // text is written in English only (the en<->zh key-for-key rule ended 2026-12-06).
        disable.add("MissingTranslation")
        // LocalContextGetResourceValueCall (x91): flags `context.getString()` on a hoisted
        // `LocalContext.current` inside callbacks. The reset only matters if the locale/
        // config changes mid-composition and an old closure still runs - activity
        // recreation makes that a non-issue in practice. Downgraded, not hidden: the
        // entries stay visible as warnings in the report + baseline.
        warning.add("LocalContextGetResourceValueCall")
        // improve-10 M55 - currency checks stay visible in every lint report but must not
        // fail the gate: an upstream publish (room 2.8.6, material3 beta02, ...) would
        // otherwise redden a green tree with zero code change. A periodic currency wave
        // bumps these deliberately (litertlm-style holds documented inline).
        informational.add("GradleDependency")
        informational.add("AndroidGradlePluginVersion")
        // NewerVersionAvailable is off by default for a reason: it asks the remote repositories
        // about every dependency on every lint run (slow, and hangs on a stalled connection).
        // Giving it a severity switched it ON. GradleDependency above keeps the offline currency
        // hints, so the intent of this block holds without the network round-trips.
        disable.add("NewerVersionAvailable")
    }
    tasks.withType<KotlinCompile>().configureEach {
        compilerOptions.optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
        compilerOptions.optIn.add("androidx.compose.material3.ExperimentalMaterial3ExpressiveApi")
        compilerOptions.optIn.add("androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi")
        compilerOptions.optIn.add("androidx.compose.animation.ExperimentalAnimationApi")
        compilerOptions.optIn.add("androidx.compose.animation.ExperimentalSharedTransitionApi")
        compilerOptions.optIn.add("androidx.compose.foundation.ExperimentalFoundationApi")
        compilerOptions.optIn.add("androidx.compose.foundation.layout.ExperimentalLayoutApi")
        compilerOptions.optIn.add("kotlin.uuid.ExperimentalUuidApi")
        compilerOptions.optIn.add("kotlin.time.ExperimentalTime")
        compilerOptions.optIn.add("kotlinx.coroutines.ExperimentalCoroutinesApi")
        // ExperimentalNavigation3Api was renamed/removed in newer navigation3 — opt-in is
        // no longer required and the marker class no longer exists in the runtime artifact.
    }
}

composeCompiler {
    stabilityConfigurationFiles.add(
        project.layout.projectDirectory.file("compose_compiler_config.conf")
    )
}

// The launcher's static shortcuts (res/xml/shortcuts.xml) must name their target package, and it
// differs per variant (.debug, .foss, .benchmark). Without it a shortcut is an implicit intent no
// filter matches, and the launcher answers "App isn't installed".
androidComponents {
    onVariants { variant ->
        variant.resValues.put(
            variant.makeResValueKey("string", "shortcut_target_package"),
            variant.applicationId.map { com.android.build.api.variant.ResValue(it, "static shortcut target package") },
        )
    }
}

tasks.register("buildAll") {
    dependsOn("assembleRelease", "bundleRelease")
    description = "Build both APK and AAB"
}

// Room reads the committed schemas in app/schemas for its AutoMigrations and exports the current
// one there. As a plain string option the directory was no input of the KSP tasks (a changed
// schema did not re-run them) and its absolute path sat in their cache key (another checkout
// missed the build cache). The provider makes the files a nested input, fingerprinted relative to
// the project.
class RoomSchemaArgProvider(
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    val schemaDir: File,
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> = listOf("room.schemaLocation=${schemaDir.path}")
}

ksp {
    val roomSchemas = file("schemas")
    // KSP 2.3.10 rejects a provider argument containing whitespace ("Processor arguments not in
    // the format \S+=\S+"), so a checkout path with a space keeps the plain option.
    if (roomSchemas.path.any { it.isWhitespace() }) {
        arg("room.schemaLocation", roomSchemas.path)
    } else {
        arg(RoomSchemaArgProvider(roomSchemas))
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    // I7.2 - installs the baseline/startup profiles shipped in the APK (dexopt metadata)
    // on devices where the profile is not already applied at install time.
    implementation(libs.androidx.profileinstaller)
    // Full-protocol round - used directly (ToolHostActivity, RabbitLoading) but previously
    // only inherited transitively: compile-time resolved 1.7.1 while the APK shipped 1.8.0.
    // Declaring it pins one version for both.
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.webkit)
    implementation(libs.termux.terminal.view)
    implementation(libs.guava.listenablefuture)

    // Compose
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material3.adaptive)
    implementation(libs.androidx.material3.adaptive.layout)

    // Navigation 3
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.material3.adaptive.navigation3)


    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Image metadata extractor
    // https://github.com/drewnoakes/metadata-extractor
    implementation(libs.metadata.extractor)

    // Haze (background blur)
    implementation(libs.haze)
    implementation(libs.haze.blur)
    implementation(libs.haze.blur.material3)

    // koin
    implementation(platform(libs.koin.bom))
    implementation(libs.koin.android)
    implementation(libs.koin.compose)
    implementation(libs.koin.androidx.workmanager)

    // jetbrains markdown parser
    implementation(libs.jetbrains.markdown)

    // okhttp
    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)

    // Audit 2026-10-18 P2.1.2 - direct dependencies: LocalTools evaluates QuickJS and
    // FloatingWindow embeds FloatingX; both used to compile only because :common leaked
    // them via api().
    implementation(libs.quickjs)
    implementation(libs.floatingx)

    // ktor client
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)

    // ucrop
    implementation(libs.ucrop)

    // pebble (template engine)
    implementation(libs.pebble)

    // java-diff-utils (unified diff)
    implementation(libs.diffutils)

    // coil
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.coil.okhttp)
    implementation(libs.coil.svg)
    implementation(libs.coil.cache.control)

    // serialization
    implementation(libs.kotlinx.serialization.json)
    // Audit 2026-10-18 P2.1.2 - direct dependency: the app formats dates with
    // kotlinx-datetime; it used to compile only because :common leaked it via api().
    implementation(libs.kotlinx.datetime)

    // YAML front matter
    implementation(libs.snakeyaml)

    // zxing
    implementation(libs.zxing.core)

    // quickie (qrcode scanner)
    implementation(libs.quickie.bundled)
    implementation(libs.barcode.scanning)
    implementation(libs.androidx.camera.core)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)
    ksp(libs.androidx.room.compiler)

    // Paging3
    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    // Apache Commons Text
    implementation(libs.commons.text)

    // Toast (Sonner)
    implementation(libs.sonner)

    // Reorderable (https://github.com/Calvin-LL/Reorderable/)
    implementation(libs.reorderable)

    implementation(libs.huge.icons)

    // image viewer
    implementation(libs.image.viewer)

    // JLatexMath
    // https://github.com/rikkahub/jlatexmath-android
    implementation(libs.jlatexmath)
    implementation(libs.jlatexmath.font.greek)
    implementation(libs.jlatexmath.font.cyrillic)

    // mcp
    implementation(libs.modelcontextprotocol.kotlin.sdk)

    // jmDNS (mDNS/Bonjour for .local hostname)

    // SLF4J Android binding — routes Ktor/SLF4J logs to logcat
    implementation(libs.slf4j.api)
    implementation(libs.slf4j.android)

    // sqlite-android (requery SQLite for Android)
    implementation(libs.sqlite.android)

    // Google Play Services Location (FusedLocationProvider)
    implementation(libs.play.services.location)
    // kotlinx.coroutines.tasks.await for Task<*> (was previously transitive via Firebase)
    implementation(libs.kotlinx.coroutines.play.services)

    // AndroidX Biometric (BiometricPrompt)
    implementation(libs.androidx.biometric)

    // AndroidX Media — MediaSessionCompat, MediaButtonReceiver, NotificationCompat.MediaStyle
    implementation(libs.androidx.media)

    // AndroidX DocumentFile — Phase 25 SAF tree traversal for the ExternalStorage tools
    // (USB / SD / Downloads / cloud DocumentsProvider access via persisted tree grants).
    implementation(libs.androidx.documentfile)

    // modules
    implementation(project(":ai"))
    implementation(project(":local-llm"))
    implementation(project(":llama-cpp"))
    implementation(project(":web"))
    implementation(project(":document"))
    implementation(project(":highlight"))
    implementation(project(":search"))
    implementation(project(":speech"))
    implementation(project(":videogen"))
    implementation(project(":common"))
    implementation(project(":material3"))
    implementation(project(":workspace"))
    implementation(project(":oauth"))
    testImplementation(kotlin("reflect"))

    // SSH client (Mwiede fork — maintained, Android-friendly)
    implementation(libs.jsch)

    // Read-only IMAP for the email_* tools: Eclipse Angus Mail (Jakarta Mail 2.x),
    // EPL-2.0 OR GPL-2.0 WITH Classpath-exception-2.0 (assets/licenses/angus-mail-EPL-2.0.txt).
    implementation(libs.angus.jakarta.mail)
    implementation(libs.angus.activation)
    implementation(libs.jakarta.activation.api)

    // Cron utilities (expression parsing & validation)
    implementation(libs.cron.utils)

    // Shizuku client — lets shizuku_exec run a shell command with the shell UID's
    // privileges without root. :api is the client SDK; :provider ships ShizukuProvider,
    // the ContentProvider that receives the binder from the Shizuku app.
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    // tests
    testImplementation(libs.junit)
    // runTest, advanceTimeBy, StandardTestDispatcher (10 JVM test files): declared rather than
    // taken from whichever test library happens to pull it in, on the same version as the core.
    testImplementation(libs.kotlinx.coroutines.test)
    // Audit 2026-10-18 P2.4.2 - Android runtime for Room DAO tests on the JVM.
    testImplementation(libs.robolectric)
    testImplementation(libs.koin.test)
    // Drive real WorkManager enqueue/KEEP/REPLACE/RUNNING behaviour in JVM tests.
    testImplementation(libs.androidx.work.testing)
    // Audit 2026-10-18 P0.6.8 - boot a real Ktor application in unit tests so the web auth
    // gate is covered end to end (WebAuthServerTest), not just through pure decisions.
    testImplementation(libs.ktor.server.test.host)
    // The Android-targeted slf4j binding calls android.util.Log (unmocked in plain JVM
    // tests). Force the plain SLF4J provider for the unit-test runtime instead of enabling
    // return-default stubs globally (which would weaken every other test's platform checks).
    testImplementation(libs.slf4j.simple)
    // Compose UI tests on the JVM (Robolectric) - render real composables and assert on the
    // semantics tree instead of pinning source text. ui-test-manifest (debugImplementation
    // below) supplies the host activity.
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.ui.test.junit4)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.ui.test.junit4)
    androidTestImplementation(libs.androidx.room.testing)
    debugImplementation(libs.androidx.ui.tooling)
    debugImplementation(libs.androidx.ui.test.manifest)
}

// Audit 2026-10-18 P0.6.8 - the Ktor test host boots a real server in JVM unit tests. The
// Android slf4j binding calls android.util.Log during initialization, which is unmocked in
// plain unit tests, so the unit-test runtime excludes that binding and uses slf4j-simple
// (declared above) instead of weakening every test with return-default platform stubs.
configurations.configureEach {
    if (name.endsWith("UnitTestRuntimeClasspath")) {
        exclude(group = "uk.uuid.slf4j", module = "slf4j-android")
    }
}

// ---------------------------------------------------------------------------------------------
// audit-2026-10-23 6.1 - JaCoCo for :app.
//
// The pilot measured :ai (13.5K lines) while the agent loop, the database layer, the approval
// machinery and every UI decision live here - 209K lines with no number at all. That is the
// single reason 23 review rounds could not see what was broken.
//
// AGP 9 removed testOptions.enableUnitTestCoverage, so the agent attaches to the Test task
// directly (same approach as :ai). ONLY the `full` variant is instrumented: the lane runs it,
// and instrumenting both would double the cost of every run to measure the same classes.
// ---------------------------------------------------------------------------------------------
tasks.withType<Test>().configureEach {
    if (name == "testFullDebugUnitTest") {
        extensions.configure<JacocoTaskExtension> {
            isEnabled = true
            destinationFile = layout.buildDirectory.file("jacoco/${name}.exec").get().asFile
            // Robolectric loads app classes through its own class loader, with no code-source
            // location; JaCoCo skips such classes by default, so every Robolectric test (Room
            // DAOs, the ChatEngineRig scenarios, ~418 classes) counted for nothing.
            isIncludeNoLocationClasses = true
            excludes = listOf("jdk.internal.*")
        }
    }
}

// Research upgrade R1 - the live research test bench (ResearchLiveEval) calls real search engines and
// the user's own model, so it never runs in the gate: it is excluded unless Gradle runs with
// -PresearchEval. Settings come from research-eval.local.properties at the repo root (gitignored,
// filled in by hand) plus any -Presearch.eval.* overrides, and reach the test JVM as system
// properties. Nothing prints the key.
val researchEval = providers.gradleProperty("researchEval").isPresent
// The live memory evals (MemoryLifeEval, SurpriseLoopEval) use the same key file and are just as
// opt-in: -PmemoryEval.
val memoryEval = providers.gradleProperty("memoryEval").isPresent
// The live room quality bench (RoomBenchEval, docs/references/rooms-evals.md): opt-in, -ProomEval.
val roomEval = providers.gradleProperty("roomEval").isPresent
// The floating-family renders (FloatingFamilyRenders) draw PNGs for a look by eye and assert
// nothing, so they are not part of the suite: opt-in, -Prenders.
val renders = providers.gradleProperty("renders").isPresent
tasks.withType<Test>().configureEach {
    if (!renders) exclude("**/ui/overlay/FloatingFamilyRenders*")
    if (!roomEval) exclude("**/eval/room/RoomBenchEval*")
    if (!memoryEval) {
        exclude("**/eval/memory/MemoryLifeEval*")
        exclude("**/eval/memory/SurpriseLoopEval*")
    } else {
        project.findProperty("memory.eval.label")?.let { systemProperty("memory.eval.label", it.toString()) }
    }
    if (!researchEval && !memoryEval && !roomEval) {
        exclude("**/eval/research/ResearchLiveEval*")
    } else {
        if (!researchEval) exclude("**/eval/research/ResearchLiveEval*")
        val benchProps = Properties()
        val benchFile = rootProject.file("research-eval.local.properties")
        if (benchFile.exists()) benchFile.inputStream().use { benchProps.load(it) }
        project.properties.filterKeys { it.startsWith("research.eval.") || it.startsWith("room.eval.") }
            .forEach { (key: String, value: Any?) -> benchProps.setProperty(key, value.toString()) }
        benchProps.stringPropertyNames().forEach { key: String -> systemProperty(key, benchProps.getProperty(key)) }
        outputs.upToDateWhen { false }
    }
}

tasks.register<JacocoReport>("jacocoTestReport") {
    dependsOn("testFullDebugUnitTest")
    reports {
        // tools/coverage-check.mjs reads the XML only; the HTML (164 packages) took minutes of
        // every gate run and nobody opened it.
        xml.required.set(true)
        html.required.set(false)
    }
    classDirectories.setFrom(
        fileTree(
            layout.buildDirectory.dir("intermediates/built_in_kotlinc/fullDebug/compileFullDebugKotlin/classes"),
        ) {
            exclude("**/R.class", "**/R\$*.class", "**/BuildConfig.*", "**/Manifest*.*")
        },
    )
    sourceDirectories.setFrom(files("src/main/java"))
    executionData.setFrom(fileTree(layout.buildDirectory) { include("jacoco/*.exec") })
}
