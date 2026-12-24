plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.androidcompiler"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.androidcompiler"
        minSdk = 28
        targetSdk = 35
        versionCode = 17
        versionName = "1.2.1"

        // All four Android processor types. The only native code is the small
        // program launcher (native/acexec.c); the build tools themselves are
        // downloaded on the device for whichever type it runs.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // The launcher, built by native/build.sh and committed.
    sourceSets["main"].jniLibs.srcDir(rootProject.file("prebuilts/native-jniLibs"))

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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

    packaging {
        jniLibs {
            // Must stay true. It makes the installer unpack libacexec.so into
            // the app's native library folder, the one place an app may run a
            // program from on Android 10 and later. Left inside the APK it
            // could not be run and no build would start.
            useLegacyPackaging = true
            // It is a program, not a library: do not strip or rewrite it.
            keepDebugSymbols += "**/libacexec.so"
        }
    }
}

dependencies {
    // Modules
    implementation(project(":core:common"))
    implementation(project(":core:ui"))
    implementation(project(":core:data"))
    implementation(project(":feature:compiler"))
    implementation(project(":feature:monitor"))
    implementation(project(":feature:settings"))
    implementation(project(":feature:components"))
    implementation(project(":toolchain"))
    implementation(project(":network"))

    // Compose
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)
    debugImplementation(libs.compose.ui.tooling)

    // AndroidX
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.navigation.compose)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    // Coroutines
    implementation(libs.coroutines.core)
    implementation(libs.coroutines.android)

    // Serialization (for navigation routes)
    implementation(libs.serialization.json)
}
