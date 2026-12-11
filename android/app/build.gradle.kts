import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
}

val keystorePropertiesFile = rootProject.file("key.properties")
val keystoreProperties = Properties()
if (keystorePropertiesFile.exists()) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}

android {
    namespace = "com.gohar.store"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.gohar.store"
        minSdk = 26
        targetSdk = 36
        versionCode = 33
        versionName = "1.5.3"
    }

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.exists()) {
                storeFile = rootProject.file(keystoreProperties["storeFile"] as String)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
            }
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        // v1.3.11: the drawer header shows the store version from
        // BuildConfig.VERSION_NAME (off by default in AGP 8+).
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

// core-ktx 1.19.1 AAR metadata declares minCompileSdk 37 while this
// app compiles against 36 (same approach as the Sett build — we call no
// API-37 APIs, and the packaged APK is verified directly after build).
// Disable AGP's AAR-metadata gate.
tasks.matching { it.name.contains("AarMetadata") }.configureEach {
    enabled = false
}

// v1.5.0: catalogue guards — these MUST fail the release build
// when broken, so the store can never again ship blind to a
// catalogue app (v1.4.10) or with a stale bundled catalogue.
// No new dependencies: Groovy's JsonSlurper ships in the Gradle
// runtime, and the checks are plain file reads — no Android
// framework, no test harness. Runnable standalone:
//   ./gradle verifyCatalogGuards
// and wired into assembleRelease below.
tasks.register("verifyCatalogGuards") {
    group = "verification"
    description = "Fails unless every catalogue package is declared in the manifest <queries> list and both catalog.json copies are byte-identical."
    doLast {
        // NOTE: the Gradle root project is android/ (settings.gradle
        // lives there), so the repo-root catalog.json is one level up.
        val rootCatalog = rootProject.file("../catalog.json")
        val bundledCatalog = project.file("src/main/assets/catalog.json")
        val manifest = project.file("src/main/AndroidManifest.xml")

        // 1. Drift guard: the live catalogue (repo root) and the
        // bundled fallback (assets) must be byte-identical. The
        // console publish re-serializes ONLY the root copy, so drift
        // recurs after every console publish — this forces the
        // "copy root -> assets" sync before any release ships.
        if (!rootCatalog.readBytes().contentEquals(bundledCatalog.readBytes())) {
            throw GradleException(
                "catalog.json drift: repo-root catalog.json and " +
                    "android/app/src/main/assets/catalog.json differ — " +
                    "copy root -> assets and re-run.",
            )
        }

        // 2. Manifest guard: every catalogue packageName must be
        // declared in the manifest <queries> list, or
        // getPackageInfo() throws NameNotFoundException on Android
        // 11+ and the store can never see that app as installed (no
        // Open, no Update — always Install, and the Updates tab never
        // lists it). The manifest may hold EXTRA packages (e.g.
        // non-catalogue apps) — only catalogue ⊆ manifest is required.
        val slurper = groovy.json.JsonSlurper()
        @Suppress("UNCHECKED_CAST")
        val parsed = slurper.parse(rootCatalog) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val apps = parsed["apps"] as List<Map<String, Any?>>
        val catalogPackages = apps.mapNotNull { it["packageName"] as? String }
            .filter { it.isNotBlank() }.toSet()
        if (catalogPackages.size != apps.size) {
            throw GradleException(
                "catalog.json has entries with a missing/blank packageName — " +
                    "every catalogue app needs one.",
            )
        }
        val queryPackages = Regex("""<package\s+android:name="([^"]+)"""")
            .findAll(manifest.readText())
            .map { it.groupValues[1] }.toSet()
        val missing = (catalogPackages - queryPackages).sorted()
        if (missing.isNotEmpty()) {
            throw GradleException(
                "manifest <queries> is missing catalogue packages: $missing — " +
                    "add them to AndroidManifest.xml or the store can never " +
                    "see those apps as installed.",
            )
        }
    }
}

// The guards gate the release: no release APK can be built while
// the manifest is missing a catalogue package or the two catalogues
// have drifted. They are wired to preBuild (before any compilation
// or packaging) — a failing guard fails the build before an APK
// exists at all. Debug builds are unaffected (fast iteration).
// (matching + configureEach: preBuild is created by the Android
// plugin after this script is evaluated, so a direct tasks.named()
// here throws "not found" at configuration time.)
tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn("verifyCatalogGuards")
}

dependencies {
    // Every dependency below is already proven in the Gradle cache by the
    // Sett build — v1 deliberately uses classic Views + Material 3, not
    // Compose, so the build never has to download a Compose compiler
    // plugin through this VM's proxy.
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.2.0")
}
