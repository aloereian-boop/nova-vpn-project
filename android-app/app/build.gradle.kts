plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mitarsom.vpn"
    compileSdk = 34

    // The CI job decodes the signing key into AYANDE_KEYSTORE. Without it the release build stays
    // unsigned rather than failing, so a checkout without the secrets can still build debug.
    val keystorePath = System.getenv("AYANDE_KEYSTORE") ?: ""
    val releaseKeyReady = keystorePath.isNotBlank() && File(keystorePath).exists()

    defaultConfig {
        applicationId = "com.mitarsom.vpn"
        minSdk = 26
        targetSdk = 34
        versionCode = 23
        versionName = "1.3.9"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }

        // The bot + API run on the VPS behind Caddy/TLS; change only here if the host moves.
        buildConfigField("String", "API_BASE_URL", "\"https://api.ayande.fun\"")
        buildConfigField("String", "API_SECRET", "\"\"")
    }

    signingConfigs {
        if (releaseKeyReady) {
            create("ayande") {
                storeType = "PKCS12"
                storeFile = file(keystorePath)
                storePassword = System.getenv("AYANDE_STORE_PASS")
                keyAlias = System.getenv("AYANDE_KEY_ALIAS") ?: "ayande"
                keyPassword = System.getenv("AYANDE_KEY_PASS")
            }
        }
    }

    buildTypes {
        release {
            // Minify stays off: libv2ray is a gomobile archive whose Java bindings are reached from
            // native code, and R8 renaming those classes breaks the core at runtime.
            isMinifyEnabled = false
            isDebuggable = false
            if (releaseKeyReady) signingConfig = signingConfigs.getByName("ayande")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        // 60 MB of this APK is two copies of libgojni.so, stored uncompressed by default. Letting
        // the installer extract them instead of mmap-ing straight out of the archive deflates the
        // file the user downloads by roughly half, and costs nothing but a little app-data space.
        jniLibs.useLegacyPackaging = true
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "/META-INF/*.version"
            excludes += "/META-INF/*.kotlin_module"
            excludes += "/DebugProbesKt.bin"
        }
    }

    // The file people download is named like every other app's: name + version, no -release tail.
    @Suppress("UnstableApiUsage")
    applicationVariants.all {
        val variant = this
        if (variant.buildType.name != "release") return@all
        val name = "AyandeVPN-${variant.versionName ?: defaultConfig.versionName}.apk"
        variant.outputs.forEach { output ->
            (output as? com.android.build.gradle.internal.api.BaseVariantOutputImpl)?.outputFileName = name
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    // Networking
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")

    // Ads (Google AdMob) - optional, used when ad type is google
    implementation("com.google.android.gms:play-services-ads:23.3.0")

    // Image loading for manual ads
    implementation("io.coil-kt:coil:2.7.0")
    implementation("com.airbnb.android:lottie:6.5.2")
    implementation(files("libs/libv2ray.aar"))
}






