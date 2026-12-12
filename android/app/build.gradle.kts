import java.util.Properties

plugins {
    id("com.android.application")
    kotlin("plugin.serialization")
}

private val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.isFile) file.inputStream().use(::load)
}

private fun signingMaterial(property: String, vararg environments: String): String? =
    environments.firstNotNullOfOrNull { System.getenv(it)?.takeIf(String::isNotBlank) }
        ?: keystoreProperties.getProperty(property)?.takeIf(String::isNotBlank)

private val storeFilePath = signingMaterial("storeFile", "OPENMAUSBOT_KEYSTORE_FILE", "ANDROID_KEYSTORE_PATH")
private val storePasswordValue = signingMaterial("storePassword", "OPENMAUSBOT_KEYSTORE_PASSWORD", "ANDROID_KEYSTORE_PASS")
private val keyAliasValue = signingMaterial("keyAlias", "OPENMAUSBOT_KEY_ALIAS", "ANDROID_KEY_ALIAS")
private val keyPasswordValue = signingMaterial("keyPassword", "OPENMAUSBOT_KEY_PASSWORD", "ANDROID_KEY_PASS") ?: storePasswordValue

private val releaseKeystore: java.io.File? = when {
    listOf(storeFilePath, storePasswordValue, keyAliasValue).all { it == null } -> null
    listOf(storeFilePath, storePasswordValue, keyAliasValue).any { it == null } -> error(
        "Incomplete release signing configuration; supply all signing variables or none for an unsigned build."
    )
    else -> rootProject.file(storeFilePath!!).also {
        if (!it.isFile) error("Release keystore not found at ${it.absolutePath}.")
    }
}

android {
    namespace = "com.openmausbot.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.openmausbot.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 10000
        versionName = "1.0.0"

    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = false
        }
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = storePasswordValue
                keyAlias = keyAliasValue
                keyPassword = keyPasswordValue
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
    }

    androidResources {
        noCompress += listOf("png", "webp", "wav", "ogg")
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-ktx:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    implementation("androidx.lifecycle:lifecycle-process:2.9.4")
    implementation("androidx.webkit:webkit:1.13.0")
    implementation("androidx.browser:browser:1.9.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha07")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    implementation("androidx.camera:camera-core:1.5.0")
    implementation("androidx.camera:camera-camera2:1.5.0")
    implementation("androidx.camera:camera-lifecycle:1.5.0")
    implementation("androidx.camera:camera-view:1.5.0")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")

    testImplementation("org.jetbrains.kotlin:kotlin-test-junit:2.2.21")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
}
