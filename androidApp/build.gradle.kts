plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "it.mato.livebus"
    compileSdk = 35

    defaultConfig {
        applicationId = "it.torinobusradar.app"
        minSdk = 26
        targetSdk = 35
        versionCode = providers.environmentVariable("MATO_VERSION_CODE").orNull?.toIntOrNull() ?: 1
        versionName = providers.environmentVariable("MATO_VERSION_NAME").orNull ?: "0.5.0"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // Every Robolectric screen test loads the offline city; Gradle's default 512 MB worker runs out,
        // and one worker for the whole suite fills even 2 GB as classes are added, so it is renewed.
        unitTests.all {
            it.maxHeapSize = "2g"
            it.setForkEvery(10)
            // The screen tests must not depend on whether, or when, GTT's live feed answers.
            it.systemProperty("torinobusradar.offline", "true")
        }
    }

    // Two APKs from one source, the same app to Android so each installs over the other: "gtt" is the
    // standard app on GTT's feeds; "mato" takes bus positions from the MATO website's live feed and GTT's together, so either covers for the other.
    flavorDimensions += "feed"
    productFlavors {
        create("gtt") {
            dimension = "feed"
            isDefault = true
            buildConfigField("boolean", "MATO_LIVE_DEFAULT", "false")
        }
        create("mato") {
            dimension = "feed"
            versionNameSuffix = "-mato"
            buildConfigField("boolean", "MATO_LIVE_DEFAULT", "true")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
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
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.transit:gtfs-realtime-bindings:0.0.4")
    implementation("org.osmdroid:osmdroid-android:6.1.20")
    implementation("org.osmdroid:osmdroid-mapsforge:6.1.20")
}
