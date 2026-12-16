plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val buildNumber = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()

android {
    namespace = "no.lionflow.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "no.lionflow.app"
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = 36
        versionCode = buildNumber
        // Shown version (1.1.x) comes from the build; versionCode keeps counting up for Android.
        versionName = System.getenv("APP_VERSION_NAME") ?: "1.1.0-dev"
        // NOBIL charger API key, from GitHub Secrets (NOBIL_API_KEY); empty in local builds.
        buildConfigField("String", "NOBIL_KEY", "\"${System.getenv("NOBIL_API_KEY") ?: ""}\"")
        // MapTiler key for the satellite pictures, from GitHub Secrets (MAPTILER_KEY); empty in local builds (Esri's then).
        buildConfigField("String", "MAPTILER_KEY", "\"${System.getenv("MAPTILER_KEY") ?: ""}\"")
    }

    signingConfigs {
        create("release") {
            // Signing key comes from GitHub Secrets (see .github/workflows/build.yml), never from the repo.
            val ks = System.getenv("SIGNING_STORE_FILE")
            if (ks != null) {
                storeFile = file(ks)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
            }
        }
    }

    // `-Pplay=true` (the Google Play bundle): drop the self-updater's permissions.
    if (project.hasProperty("play")) {
        sourceSets.getByName("release").manifest.srcFile("src/play/AndroidManifest.xml")
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
        // Same as release (R8 on), but signed with the debug key and installed next to the real app, for testing.
        create("r8test") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            applicationIdSuffix = ".r8test"
            matchingFallbacks += listOf("release")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    testOptions {
        // The car screen pictures (CarPreviewTest) draw the app's own icons.
        unitTests.isIncludeAndroidResources = true
    }
    packaging {
        resources {
            excludes += setOf("META-INF/INDEX.LIST", "META-INF/DEPENDENCIES", "META-INF/*.kotlin_module")
        }
    }
}

// The Android Auto tests (the screens drawn to pictures, and taps and screens followed through) need Android's own
// graphics from the network, so they only run when asked for: gradle :app:testDebugUnitTest -PcarPreviews
tasks.withType<Test>().configureEach {
    if (project.hasProperty("carPreviews")) {
        systemProperty("carPreviewDir", layout.buildDirectory.dir("car-previews").get().asFile.absolutePath)
        // Android's graphics for the tests, from the same copy of Maven Central as in settings.gradle.kts.
        systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2/")
        systemProperty("robolectric.dependency.repo.id", "maven-central-google")
        maxHeapSize = "2g"
    } else {
        exclude("**/no/lionflow/app/car/**")
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.car.app:app-testing:1.7.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // TLS 1.3 on Android 8/9 (see LionFlowApp.onCreate)
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")
    implementation("org.maplibre.gl:android-sdk:11.13.1")

    // Android Auto
    implementation("com.google.android.gms:play-services-wearable:19.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("androidx.car.app:app:1.7.0")
    implementation("androidx.car.app:app-projected:1.7.0")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
