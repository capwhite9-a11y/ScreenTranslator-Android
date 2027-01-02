import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val signingPropsFile = rootProject.file("signing/signing.properties")
val signingProps = Properties().apply {
    if (signingPropsFile.exists()) {
        signingPropsFile.inputStream().use { load(it) }
    }
}

// Only the Full flavor selects the separately generated FP32 graph. An explicit
// -PfullOriginalModels=true builds the untouched model set with the same app code.
val fullAssetDir = if (providers.gradleProperty("fullOriginalModels").orNull == "true") {
    "src/full/assets"
} else {
    "src/fullOptimized/assets"
}

android {
    namespace = "com.screentrans.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.screentrans.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 15
        versionName = "0.3.11-speed"

        ndk {
            abiFilters += "arm64-v8a"
            abiFilters += "x86_64"
        }
    }

    signingConfigs {
        if (signingPropsFile.exists()) {
            create("release") {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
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
            if (signingPropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    flavorDimensions += "modelBundle"
    productFlavors {
        create("lite") {
            dimension = "modelBundle"
            buildConfigField("String", "MODEL_BUNDLE_FLAVOR", "\"lite\"")
        }
        create("standard") {
            dimension = "modelBundle"
            buildConfigField("String", "MODEL_BUNDLE_FLAVOR", "\"standard\"")
        }
        create("full") {
            dimension = "modelBundle"
            isDefault = true
            buildConfigField("String", "MODEL_BUNDLE_FLAVOR", "\"full\"")
        }
    }

    sourceSets.getByName("full").assets.setSrcDirs(listOf(fullAssetDir))

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    androidResources {
        // Keep .ort FlatBuffers compressed inside APK for compact delivery (lazy-extracted once to filesDir).
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("Assets")) {
        doFirst {
            val lower = name.lowercase()
            val flavor = when {
                lower.contains("full") -> "full"
                lower.contains("standard") -> "standard"
                lower.contains("lite") -> "lite"
                else -> return@doFirst
            }
            val base = if (flavor == "full") file("$fullAssetDir/mangaocr") else file("src/$flavor/assets/mangaocr")
            if (flavor == "full" && fullAssetDir == "src/fullOptimized/assets" &&
                !File(base, "bundled-manifest.json").isFile) {
                throw GradleException("Restore the Full FP32 asset bundle or use -PfullOriginalModels=true.")
            }
            val manifest = File(base, "bundled-manifest.json")
            if (!manifest.isFile) {
                throw GradleException("Missing bundled-manifest.json for flavor '$flavor': $manifest. Run scripts/stage_bundled_models.py first.")
            }
            val required = when (flavor) {
                "full" -> listOf(
                    "common/detector.ort",
                    "jp-zh/recognizer.ort", "jp-zh/vocab.txt", "jp-zh/config.json",
                    "ko/recognizer.ort", "ko/vocab.txt", "ko/config.json"
                )
                "standard" -> listOf(
                    "common/detector.ort",
                    "jp-zh/recognizer.ort", "jp-zh/vocab.txt", "jp-zh/config.json"
                )
                else -> emptyList()
            }
            val missing = required.filter { !File(base, it).isFile || File(base, it).length() <= 0L }
            if (missing.isNotEmpty()) {
                throw GradleException(
                    "Flavor '$flavor' is missing required bundled B2 model files in $base: $missing. " +
                        "Run `python scripts/stage_bundled_models.py` before building."
                )
            }
        }
    }
}

dependencies {
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
