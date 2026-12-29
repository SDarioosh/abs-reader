plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

android {
    namespace = "com.absreader"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "com.absreader"
        minSdk = 26
        targetSdk = 36
        versionCode = 13
        versionName = "0.9.2"

        // Hardcover OAuth client id ("Mobile, desktop, or CLI" app with redirect URI
        // absreader://oauth/hardcover). Public by design (PKCE, no secret). Set it in
        // ~/.gradle/gradle.properties or the HARDCOVER_CLIENT_ID environment variable.
        val hardcoverClientId = (findProperty("hardcoverClientId") as String?) ?: System.getenv("HARDCOVER_CLIENT_ID") ?: ""
        buildConfigField("String", "HARDCOVER_CLIENT_ID", "\"$hardcoverClientId\"")

        // The public GitHub repository whose releases the app updates from ("" turns updates off).
        val updateRepo = (findProperty("updateRepo") as String?) ?: "SDarioosh/abs-reader"
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
    }

    // Two builds of the same app, with the same applicationId and signing so either installs over the
    // other: "foss" has no Google libraries (the GitHub release's main APK and the F-Droid build), "play"
    // adds Google Cast, which needs Google Play Services on the phone. Cast code lives in src/play, a
    // no-op stand-in in src/foss, and src/main imports neither.
    flavorDimensions += "distribution"
    productFlavors {
        create("foss") {
            dimension = "distribution"
            isDefault = true
        }
        create("play") {
            dimension = "distribution"
        }
    }

    // Release signing comes from Gradle properties or environment variables, never the repo:
    //   absReaderKeystore / ABS_READER_KEYSTORE              path to the .jks file
    //   absReaderKeystorePassword / ABS_READER_KEYSTORE_PASSWORD
    //   absReaderKeyAlias / ABS_READER_KEY_ALIAS
    //   absReaderKeyPassword / ABS_READER_KEY_PASSWORD
    fun signingValue(property: String, env: String): String? =
        (findProperty(property) as String?)?.takeIf { it.isNotBlank() } ?: System.getenv(env)?.takeIf { it.isNotBlank() }
    val keystorePath = signingValue("absReaderKeystore", "ABS_READER_KEYSTORE")
    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = signingValue("absReaderKeystorePassword", "ABS_READER_KEYSTORE_PASSWORD")
                keyAlias = signingValue("absReaderKeyAlias", "ABS_READER_KEY_ALIAS")
                keyPassword = signingValue("absReaderKeyPassword", "ABS_READER_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            // CI runners each generate a fresh debug key, so successive CI APKs couldn't
            // install over one another. Sign with the stable release key when it's configured.
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Unsigned when no keystore is configured (e.g. pull request builds).
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    // Room's exported schemas, read by the Robolectric migration test (debug builds only).
    sourceSets["debug"].assets.directories.add("$projectDir/schemas")

    packaging {
        resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1}", "META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties")
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.work.runtime)
    implementation(libs.datastore.preferences)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.work)
    implementation(libs.androidx.hilt.navigation.compose)
    ksp(libs.androidx.hilt.compiler)

    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.json)
    implementation(libs.ktor.client.logging)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    implementation(libs.readium.shared)
    implementation(libs.readium.streamer)
    implementation(libs.readium.navigator)
    implementation(libs.readium.adapter.pdfium)
    implementation(libs.readium.navigator.media.tts)
    implementation(libs.media3.session)
    // Audiobook playback: streams the server's files with the account's own HTTP client
    // (custom headers, trusted certificates), and HLS when the server transcodes.
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.socketio.client) {
        // Android ships org.json.
        exclude(group = "org.json", module = "json")
    }
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.browser)
    implementation(libs.glance.appwidget)
    implementation(libs.glance.material3)

    // Google Cast, in the play flavor only (it pulls in Google Play Services).
    "playImplementation"(libs.media3.cast)
    "playImplementation"(libs.play.services.cast.framework)

    coreLibraryDesugaring(libs.desugar.jdk.libs)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.robolectric)
    testImplementation(libs.room.testing)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.okhttp.tls)
    // The real org.json: plain JVM tests otherwise get Android's throwing stubs (socket.io parses JSON).
    testImplementation(libs.org.json)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
}
