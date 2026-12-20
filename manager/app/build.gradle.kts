import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.testing.Test
import java.io.ByteArrayOutputStream

plugins {
    alias(libs.plugins.aboutlibraries)
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.android)
}

// Stage only loader artifacts into the manager's assets. Pointing the asset
// directory at ../dist directly would also embed dist/surfloader-manager.apk
// (the previous build output) into the next build.
val loaderAssetsDir = layout.buildDirectory.dir("generated/loaderAssets")
val syncLoaderAssets = tasks.register<Sync>("syncLoaderAssets") {
    // Only the loader is shipped by default. The demo mod under
    // ../dist/arm64-v8a is an example/test artifact and must not be embedded
    // into every patched game implicitly. Future bundled mods can be placed in
    // ../dist/bundled-mods/arm64-v8a/.
    from(rootProject.file("../dist/arm64-v8a")) {
        include("libsurfloader.so")
        into("arm64-v8a")
    }
    from(rootProject.file("../dist/bundled-mods/arm64-v8a")) {
        include("libslmod_*.so")
        into("arm64-v8a")
    }
    from(rootProject.file("../dist/bootstrap.dex"))
    into(loaderAssetsDir)
}

android {
    namespace = "dev.surfloader.manager"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.surfloader.manager"
        minSdk = 28
        targetSdk = 34
        versionName = version.toString()
        versionCode = versionName!!.removePrefix("v").split("-").first().replace(".", "").toInt()

        buildConfigField("String", "MOD_NAME", "\"SurfLoader\"")
        buildConfigField("String", "MANAGER_NAME", "\"SurfLoaderManager\"")
        buildConfigField("String", "TARGET_APP_PACKAGE_NAME", "\"com.kiloo.subwaysurf\"")
        buildConfigField("String", "TARGET_APP_NAME", "\"Subway Surfers\"")
        buildConfigField("String", "MODDED_APP_PACKAGE_NAME", "\"com.kiloo.subwaysurf.surfloader\"")
        buildConfigField("String", "UPSTREAM_NAME", "\"Revenge Manager\"")
        buildConfigField("String", "UPSTREAM_REPO", "\"revenge-mod/revenge-manager\"")
        buildConfigField("String", "UPSTREAM_LINK", "\"https://github.com/revenge-mod/revenge-manager\"")
        buildConfigField("int", "BRAND_COLOR", "${0xFFFFB300.toInt()}")

        buildConfigField("String", "GIT_BRANCH", "\"${getCurrentBranch()}\"")
        buildConfigField("String", "GIT_COMMIT", "\"${getLatestCommit()}\"")
        buildConfigField("boolean", "GIT_LOCAL_COMMITS", "${hasLocalCommits()}")
        buildConfigField("boolean", "GIT_LOCAL_CHANGES", "${hasLocalChanges()}")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )

            val keystoreFile = file("keystore.jks")
            signingConfig = if (keystoreFile.exists()) {
                signingConfigs.create("release") {
                    storeFile = keystoreFile
                    storePassword = System.getenv("KEYSTORE_PASSWORD")
                    keyAlias = System.getenv("KEYSTORE_ENTRY_ALIAS")
                    keyPassword = System.getenv("KEYSTORE_ENTRY_PASSWORD")
                }
            } else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-Xcontext-receivers")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.6"
    }

    applicationVariants.all {
        outputs.all {
            this as com.android.build.gradle.internal.api.ApkVariantOutputImpl

            outputFileName = "surfloader-manager.apk"
        }
    }

    packaging {
        jniLibs {
            // SurfLoader targets arm64-v8a only.
            excludes += listOf("lib/armeabi-v7a/**", "lib/x86/**", "lib/x86_64/**")
        }
        resources {
            // BouncyCastle ships Java 9+ multi-release metadata and signatures.
            excludes += "/**/*.kotlin_builtins"
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            excludes += "META-INF/versions/11/OSGI-INF/MANIFEST.MF"
            excludes += "**/module-info.class"
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/INDEX.LIST"
        }
    }

    sourceSets["main"].assets.srcDir(loaderAssetsDir)

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    configurations {
        all {
            exclude(module = "error_prone_annotations")
        }
    }
}

tasks.withType<Test>().configureEach {
    // Location of the built loader/mod/bootstrap binaries used by patcher tests.
    systemProperty("surfloader.dist", rootProject.file("../dist").absolutePath)
    // Optional path to a real stock APK for the opt-in integration test.
    (findProperty("surfloader.realStock") as String?)?.let {
        systemProperty("surfloader.realStock", it)
    }
}

tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) {
        dependsOn(syncLoaderAssets)
    }
}

dependencies {
    implementation(platform(libs.compose.bom))

    implementation(libs.bundles.androidx)
    implementation(libs.bundles.compose)
    implementation(libs.bundles.koin)
    implementation(libs.bundles.shizuku)
    implementation(libs.bundles.voyager)

    implementation(libs.aboutlibraries.core)
    implementation(libs.coil.compose)
    implementation(libs.kotlinx.datetime)
    implementation(libs.kotlinx.collections)

    // Pure-Java APK patching stack (mirrors the desktop Python patcher).
    implementation("com.android.tools.build:apksig:8.7.3")
    implementation("com.android:zipflinger:8.7.3")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.79")
    implementation("org.bouncycastle:bcprov-jdk18on:1.79")
    implementation("org.bouncycastle:bcutil-jdk18on:1.79")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("androidx.test:core:1.6.1")
}

fun getCurrentBranch(): String? =
    exec("git", "symbolic-ref", "--short", "HEAD") ?: "local"

fun getLatestCommit(): String? =
    exec("git", "rev-parse", "--short", "HEAD") ?: "local"

fun hasLocalCommits(): Boolean {
    val branch = exec("git", "symbolic-ref", "--short", "HEAD") ?: return false
    return exec("git", "log", "origin/$branch..HEAD")?.isNotBlank() ?: false
}

fun hasLocalChanges(): Boolean =
    exec("git", "status", "-s")?.isNotEmpty() ?: false

fun exec(vararg command: String): String? {
    return try {
        val stdout = ByteArrayOutputStream()
        val errout = ByteArrayOutputStream()

        exec {
            commandLine = command.toList()
            standardOutput = stdout
            errorOutput = errout
            isIgnoreExitValue = true
        }

        if (errout.size() > 0)
            return null

        stdout.toString(Charsets.UTF_8).trim().ifBlank { null }
    } catch (e: Throwable) {
        null
    }
}
