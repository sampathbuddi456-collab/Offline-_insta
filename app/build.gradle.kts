plugins {
    id("com.android.application") version "8.9.1" apply false
    id("org.jetbrains.kotlin.android") version "2.1.20" apply false
}

android {
    namespace = "com.local.reelcache"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.local.reelcache"
        minSdk = 24
        targetSdk = 34
        versionCode = 5
        versionName = "1.5"
    }

    signingConfigs {
        create("release") {
            val keystoreFile = file("signing.keystore")
            if (keystoreFile.exists()) {
                storeFile = keystoreFile
                storePassword = "android123"
                keyAlias = "reelcache"
                keyPassword = "android123"
            }
        }
    }

    buildTypes {
        debug {
            val keystoreFile = file("signing.keystore")
            if (keystoreFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        release {
            isMinifyEnabled = false
            val keystoreFile = file("signing.keystore")
            if (keystoreFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
