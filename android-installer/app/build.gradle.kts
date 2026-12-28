plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.nwtf.pe4installer.beta"
    compileSdk = 34
    buildToolsVersion = "34.0.0"

    defaultConfig {
        applicationId = "org.nwtf.pe4installer.beta"
        minSdk = 26
        targetSdk = 34
        versionCode = 3
        versionName = "4.0.0-beta.3"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
    }

    signingConfigs {
        create("betaRelease") {
            val keystore = rootProject.file("signing/nwtf-beta-release.jks")
            if (keystore.exists()) {
                storeFile = keystore
                storePassword = providers.gradleProperty("signingStorePassword").orElse("nwtf-pe4-beta-2026").get()
                keyAlias = providers.gradleProperty("signingKeyAlias").orElse("nwtf-pe4-beta").get()
                keyPassword = providers.gradleProperty("signingKeyPassword").orElse("nwtf-pe4-beta-2026").get()
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            val betaCfg = signingConfigs.getByName("betaRelease")
            signingConfig = if (betaCfg.storeFile != null) betaCfg else signingConfigs.getByName("debug")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    flavorDimensions += "edition"
    productFlavors {
        create("lite") {
            dimension = "edition"
            buildConfigField("String", "EDITION_LABEL", "\"Beta 3 \u5728\u7ebf\u7248\"")
            buildConfigField("String", "EDITION_DESC", "\"\u5185\u7f6e Ventoy 1.1.18\uff0c\u5b89\u88c5\u65f6\u4ece GitHub \u62c9\u53d6\u5e76\u6821\u9a8c\u6700\u65b0 PE ISO\"")
        }
    }

    androidResources {
        noCompress += listOf("iso", "xz", "img")
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources {
            excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.fragment:fragment-ktx:1.7.1")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.tukaani:xz:1.9")

    testImplementation("junit:junit:4.13.2")
}
