import java.util.Properties
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val buildVersion = Properties().apply {
    rootProject.file("version.properties").inputStream().use { load(it) }
}
val betaNumber = providers.gradleProperty("clipBeta").orElse(buildVersion.getProperty("beta")).get().toInt()
val buildNumber = providers.gradleProperty("clipCode").orElse(buildVersion.getProperty("code")).get().toInt()
require(betaNumber >= 0 && buildNumber > 0)

android {
    namespace = "com.loez.cliprelay"
    compileSdk = 36
    sourceSets["main"].assets.srcDir("../../crates/diagnostics/assets")

    defaultConfig {
        applicationId = "com.loez.cliprelay"
        minSdk = 26
        targetSdk = 36
        versionCode = buildNumber
        versionName = buildVersion.getProperty("base") + if (betaNumber > 0) "-beta.$betaNumber" else ""
        buildConfigField("String", "UPDATE_CHANNEL", "\"stable\"")
    }

    signingConfigs {
        System.getenv("CLIPRELAY_SIGNING_STORE")?.let { path ->
            create("distribution") {
                storeFile = file(path)
                storePassword = System.getenv("CLIPRELAY_STORE_PASSWORD")
                keyAlias = System.getenv("CLIPRELAY_KEY_ALIAS")
                keyPassword = System.getenv("CLIPRELAY_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            buildConfigField("String", "UPDATE_CHANNEL", "\"debug\"")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("distribution")
        }
        create("deviceTest") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            buildConfigField("String", "UPDATE_CHANNEL", "\"debug\"")
            matchingFallbacks += "release"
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
        aidl = true
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation(platform("androidx.compose:compose-bom:2025.06.01"))
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    val cameraxVersion = "1.4.2"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")
    implementation("io.github.zxing-cpp:android:2.3.0")
    implementation("com.google.zxing:core:3.5.3")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
