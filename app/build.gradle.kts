import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.gitlab.arturbosch.detekt")
    id("org.jetbrains.kotlinx.kover")
}

// Single source of truth for the Java bytecode/language target; also feeds detekt's
// type-resolution `jvmTarget` so the two never drift.
val javaVersion = JavaVersion.VERSION_21

// Security: AGP embeds a lint toolchain in the `androidLintTool` configuration
// whose transitive dependencies (guava, bouncycastle, commons, httpcomponents)
// are pinned at older versions than the patched releases. Trivy scans
// app/gradle.lockfile, so each CVE-affected artifact is forced to its fixed
// version. Re-check the CVE database after each AGP upgrade and remove a
// force once AGP tracks the patched version itself.
val lintToolCveFixes =
    mapOf(
        "com.google.guava:guava" to "33.7.2-jre",
        "org.apache.commons:commons-lang3" to "3.18.0",
        "org.apache.httpcomponents:httpclient" to "4.5.13",
        "org.apache.httpcomponents:httpmime" to "4.5.13",
        "org.apache.httpcomponents:httpcore" to "4.4.16",
        "org.bouncycastle:bcpkix-jdk18on" to "1.87",
        "org.bouncycastle:bcprov-jdk18on" to "1.87",
        "org.bouncycastle:bcutil-jdk18on" to "1.87",
    )

configurations.all {
    lintToolCveFixes.forEach { (coord, version) ->
        resolutionStrategy.force("$coord:$version")
    }
}

// Reproducible builds + supply-chain hardening:
// - gradle.lockfile (committed) pins resolved transitive versions; Trivy scans it in CI.
// - gradle/verification-metadata.xml (committed) pins sha256 of every downloaded
//   artifact (verify-signatures=false; see the Gradle "Securing Dependencies" docs).
// Regenerate both after changing dependencies:
//   `gradle dependencies --write-locks --write-verification-metadata sha256`
dependencyLocking {
    lockAllConfigurations()
}

android {
    namespace = "org.github.jcmuel.voltcheck"
    compileSdk = 37

    defaultConfig {
        applicationId = "org.github.jcmuel.voltcheck"
        // minSdk is pinned to the newest API so the app can drop version-guarded legacy
        // code paths (pre-Tiramisu GATT writes, deprecated callbacks, legacy permission
        // grants). Bump to 37 once the Compose BOM update allows it.
        minSdk = 36
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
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
        sourceCompatibility = javaVersion
        targetCompatibility = javaVersion
    }

    buildFeatures {
        compose = true
    }

    // AGP 9.5 registers a Compose Preview runfiles task for every variant when
    // `compose` is enabled, and its configuration throws unless unit tests exist
    // for the variant AND include Android resources (includeAndroidResources
    // defaults to false). Realizing all tasks — `tasks --all` on the CLI, the
    // IDE's task model builder during sync — therefore fails without this; normal
    // builds (assembleDebug) are unaffected. Enabling release unit tests via
    // beforeVariants additionally triggers an NPE in AGP 9.5.0 (VariantManager),
    // so the release variant stays test-free; its runfiles task is never realized
    // by the IDE.
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    lint {
        // Fail the build on Lint errors. Warnings are reported but tolerated:
        // they are reviewed manually (IDE inspections) and addressed separately.
        abortOnError = true
    }
}

dependencies {
    // Compose BOM pins all `androidx.compose.*` versions; the individual modules
    // below are declared without a version and inherit from the BOM.
    implementation(platform(libs.compose.bom))
    androidTestImplementation(platform(libs.compose.bom))

    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.kotlinx.coroutines.android)
    debugImplementation(libs.compose.ui.tooling)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    // Compose UI tests run under Robolectric (no emulator): ui-test-manifest supplies
    // the test activity that hosts the compose scene.
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    testDebugImplementation(libs.compose.ui.test.manifest)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.test.ext.junit)
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(files("$rootDir/config/detekt/detekt.yaml"))
}

// Unit-test coverage gate: the build fails if line coverage drops below the bound
// set in `minBound` below. Run `gradle :app:koverLog` to see the current number;
// the HTML report lives at app/build/reports/kover/. The gate runs as part of
// `check` (koverVerify is wired in by the plugin), so a coverage regression breaks
// the build.
kover {
    reports {
        total {
            verify {
                rule {
                    minBound(95)
                }
            }
        }
    }
}

// Type resolution. AGP 9's built-in Kotlin does not apply the `kotlin-android` plugin,
// so the detekt plugin never registers the per-variant `detektMain`/`detektTest` TR
// tasks — only the plain `detekt` task exists. We enable TR on it by supplying both
// required inputs: the Android boot classpath (android.jar) and the app's compile
// classpath. `debugCompileClasspath` is resolvable; the unit-test compile/runtime
// configurations are not (they depend on the app's own compiled classes), so test
// sources get the non-type-resolution rules only.
fun resolveSdkDir(): File {
    val localProps = rootProject.file("local.properties")
    if (localProps.exists()) {
        val p = Properties()
        localProps.inputStream().use { p.load(it) }
        p.getProperty("sdk.dir")?.let { return File(it) }
    }
    val env =
        System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
            ?: error("Android SDK location not found (set sdk.dir in local.properties or ANDROID_HOME)")
    return File(env)
}

val sdkDir: File = resolveSdkDir()

tasks.withType<io.gitlab.arturbosch.detekt.Detekt>().configureEach {
    jvmTarget = javaVersion.toString()
    classpath.from(
        File(sdkDir, "platforms/android-${android.compileSdk}/android.jar"),
        configurations.named("debugCompileClasspath"),
    )
}
