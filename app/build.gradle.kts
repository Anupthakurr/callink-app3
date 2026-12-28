plugins {
    id("com.android.application")
    kotlin("android")
}

android {
    namespace = "com.callmind.ai"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.callmind.ai"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
        val pinnedCert = (project.findProperty("GOCALL_CERT_SHA256") as? String)
            ?: System.getenv("GOCALL_CERT_SHA256")
            ?: ""
        buildConfigField("String", "EXPECTED_CERT_SHA256", "\"$pinnedCert\"")
        val remoteConfigUrl = ((project.findProperty("GOCALL_REMOTE_CONFIG_URL") as? String)
            ?: System.getenv("GOCALL_REMOTE_CONFIG_URL")
            ?: "").trim().replace("\\", "\\\\").replace("\"", "\\\"")
        buildConfigField("String", "REMOTE_CONFIG_URL", "\"$remoteConfigUrl\"")
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }
    ndkVersion = "27.0.12077973"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "4.4.5"
        }
    }

    val keystorePath = System.getenv("GOCALL_KEYSTORE_PATH")
    val keystorePass = System.getenv("GOCALL_KEYSTORE_PASSWORD")
    val keyAlias = System.getenv("GOCALL_KEY_ALIAS")
    val keyPass = System.getenv("GOCALL_KEY_PASSWORD")
    val hasReleaseSigning = !keystorePath.isNullOrBlank() &&
        !keystorePass.isNullOrBlank() &&
        !keyAlias.isNullOrBlank() &&
        !keyPass.isNullOrBlank()
    val pinnedCertVal = (project.findProperty("GOCALL_CERT_SHA256") as? String)
        ?: System.getenv("GOCALL_CERT_SHA256")
        ?: ""
    val allowUnsignedRelease = (project.findProperty("allowUnsignedRelease") as? String)
        ?.equals("true", ignoreCase = true) == true
    if (hasReleaseSigning) {
        signingConfigs {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = keystorePass
                this.keyAlias = keyAlias
                keyPassword = keyPass
                enableV1Signing = false
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    gradle.taskGraph.whenReady {
        val buildingRelease = allTasks.any { it.name.contains("Release", ignoreCase = false) && it.path.startsWith(":app:") }
        if (buildingRelease && !allowUnsignedRelease) {
            check(hasReleaseSigning) {
                "Release signing env vars (GOCALL_KEYSTORE_PATH/PASSWORD, GOCALL_KEY_ALIAS, GOCALL_KEY_PASSWORD) are required. Pass -PallowUnsignedRelease=true only for local verification."
            }
            check(pinnedCertVal.isNotBlank()) {
                "GOCALL_CERT_SHA256 must be set for release builds so AppSecurity signature pinning is active. Pass -PallowUnsignedRelease=true only for local verification."
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            isJniDebuggable = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
        getByName("debug") {
            isMinifyEnabled = false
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

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/DEPENDENCIES",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF",
            )
        }
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // In-app wireless ADB: pairs with this phone's own adbd to launch the shell-UID call-audio server.
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81")

    // On-device PDF text extraction for Zero-Latency Business Knowledge Base grounding.
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
