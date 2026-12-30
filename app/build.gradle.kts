plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val resolvedVersionName: String = (findProperty("appVersionName") as? String)
    ?.trim()
    ?.removePrefix("v")
    ?.removePrefix("V")
    ?.takeIf { it.isNotEmpty() }
    ?: "1.0.0"

fun computeSemverVersionCode(versionName: String): Int {
    val core = versionName.substringBefore("-").substringBefore("+")
    val parts = core.split(".")
    val major = parts.getOrNull(0)?.toIntOrNull() ?: 1
    val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
    val patch = parts.getOrNull(2)?.toIntOrNull() ?: 0
    return (major * 10000 + minor * 100 + patch).coerceAtLeast(1)
}

val resolvedVersionCode: Int = (findProperty("appVersionCode") as? String)
    ?.trim()
    ?.toIntOrNull()
    ?: computeSemverVersionCode(resolvedVersionName)

val releaseKeystorePath: String? = System.getenv("CRAFTGLASS_KEYSTORE_PATH")
    ?.trim()
    ?.takeIf { it.isNotEmpty() }
val releaseStorePassword: String? = System.getenv("CRAFTGLASS_STORE_PASSWORD")
val releaseKeyAlias: String? = System.getenv("CRAFTGLASS_KEY_ALIAS")
val releaseKeyPassword: String? = System.getenv("CRAFTGLASS_KEY_PASSWORD")
val hasReleaseSigning: Boolean = releaseKeystorePath != null &&
    file(releaseKeystorePath).exists() &&
    !releaseStorePassword.isNullOrEmpty() &&
    !releaseKeyAlias.isNullOrEmpty() &&
    !releaseKeyPassword.isNullOrEmpty()

android {
    namespace = "com.craftglass.mcserver"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.craftglass.mcserver"
        minSdk = 26
        // Target SDK 28 allows execve() on extracted Android Bionic JRE binaries in app filesDir
        // under Android 10-15 W^X SELinux policy while remaining installable on Android 14/15.
        targetSdk = 28
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        buildConfigField("String", "GITHUB_OWNER", "\"FYou87\"")
        buildConfigField("String", "GITHUB_REPO", "\"craftglass-mc-server\"")
        buildConfigField("String", "GITHUB_REPO_URL", "\"https://github.com/FYou87/craftglass-mc-server\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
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
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += setOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/DEPENDENCIES"
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = false
        disable += setOf("ExpiredTargetSdkVersion")
    }
}

dependencies {
    implementation(project(":liquidglass"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:1.8.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("org.apache.commons:commons-compress:1.26.2")
    implementation("org.tukaani:xz:1.9")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.json:json:20240303")
}
