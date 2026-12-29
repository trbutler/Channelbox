plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CB-18: the Spectrum inline player lives in its own app module so GeckoView's
// minSdk 26 / compileSdk 36 requirements never touch the main app (minSdk 21).
android {
    namespace = "io.github.trbutler.cablebox.inline"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.github.trbutler.cablebox.inline"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // AGP 8.7.3's lintVitalRelease crashes inspecting GeckoView 162's metadata/bytecode;
    // match app/build.gradle.kts so :inlineplayer:assembleRelease runs cleanly.
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    // GeckoView 162's AAR declares minCompileSdk 37, which does not exist in the
    // SDK repo yet; the spike proved 36 works. Skip that one metadata check.
    tasks.withType<com.android.build.gradle.internal.tasks.CheckAarMetadataTask>().configureEach {
        enabled = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("org.mozilla.geckoview:geckoview-armeabi-v7a:162.0.20261218144139")
    testImplementation("junit:junit:4.13.2")
}

// Same pins as the proven spike: GeckoView 162's transitive AndroidX/Kotlin
// requirements are newer than the main app's; keep this module self-contained.
configurations.all {
    resolutionStrategy {
        force("androidx.core:core:1.15.0")
        force("androidx.core:core-ktx:1.15.0")
        force("androidx.lifecycle:lifecycle-common:2.8.7")
        force("androidx.lifecycle:lifecycle-runtime:2.8.7")
        force("androidx.media3:media3-common:1.5.1")
        force("org.jetbrains.kotlin:kotlin-stdlib:2.1.0")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk7:2.1.0")
        force("org.jetbrains.kotlin:kotlin-stdlib-jdk8:2.1.0")
    }
}
