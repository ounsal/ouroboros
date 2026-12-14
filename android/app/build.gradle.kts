plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.ouroboros.ring"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.ouroboros.ring"
        minSdk = 28
        targetSdk = 36
        versionCode = 7
        versionName = "2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // The phone's door agent (BIG BRAIN app): MCP endpoint and bearer of
        // the enrolled phone-oltac token. Passed only as Gradle properties
        // (ORG_GRADLE_PROJECT_doorUrl / ORG_GRADLE_PROJECT_doorToken) by the
        // APK build; empty by default. Never commit real values.
        buildConfigField("String", "DOOR_URL", buildConfigString(gradleProp("doorUrl")))
        buildConfigField("String", "DOOR_TOKEN", buildConfigString(gradleProp("doorToken")))

        // Health Connect intake endpoint and bearer token. Passed at build
        // time as Gradle properties (ORG_GRADLE_PROJECT_hcIntakeUrl /
        // ORG_GRADLE_PROJECT_hcIntakeToken). Never commit real values; the
        // default is empty and Settings can override both on the phone.
        buildConfigField("String", "HC_INTAKE_URL", buildConfigString(gradleProp("hcIntakeUrl")))
        buildConfigField("String", "HC_INTAKE_TOKEN", buildConfigString(gradleProp("hcIntakeToken")))
    }

    signingConfigs {
        getByName("debug") {
            // A stable keystore lets each rebuilt debug APK install over the
            // last one. Falls back to the default debug keystore when unset.
            val ks = gradleProp("ouroborosDebugKeystore")
            if (ks.isNotBlank()) {
                storeFile = file(ks)
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

fun gradleProp(name: String): String = providers.gradleProperty(name).orNull?.trim() ?: ""

fun buildConfigString(value: String): String =
    "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

// Canonical config for a Kotlin-only project: have Room emit Kotlin DAO
// implementations rather than Java. Eliminates a class of interop friction
// (suspend-fun erasure, nullable platform types) and is the direction Room
// is moving toward as the default.
ksp {
    arg("room.generateKotlin", "true")
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)

    // Slice 1: BLE + storage + serialization
    implementation(libs.kable.core)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.datetime)
    implementation(libs.kotlinx.serialization.json)

    // Slice 4 / Slice 6: on-device LLM via Google AI Edge LiteRT-LM (.litertlm files)
    implementation(libs.litertlm)
    // Slice 4b: persistent prefs (paired ring MAC)
    implementation(libs.androidx.datastore.preferences)
    // Health Connect reader
    implementation(libs.androidx.health.connect.client)
    implementation(libs.androidx.work.runtime.ktx)
    // Train tab: exercise demo videos
    implementation(libs.android.youtube.player.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
