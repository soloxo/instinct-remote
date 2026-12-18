import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystoreFile = file("instinct-release.jks")

// Automatically generate the release keystore during the build if it does not exist.
val generateReleaseKeystore by tasks.registering {
    outputs.file(keystoreFile)
    doLast {
        if (!keystoreFile.exists()) {
            val keytoolBin = listOf(
                System.getenv("JAVA_HOME")?.let { "$it/bin/keytool" },
                "/usr/bin/keytool",
                "keytool"
            ).firstOrNull { it != null && (it == "keytool" || File(it).exists()) } ?: "keytool"

            exec {
                commandLine(
                    keytoolBin,
                    "-genkeypair",
                    "-v",
                    "-keystore", keystoreFile.absolutePath,
                    "-alias", "instinct",
                    "-keyalg", "RSA",
                    "-keysize", "2048",
                    "-validity", "10000",
                    "-storepass", "instinctremote",
                    "-keypass", "instinctremote",
                    "-dname", "CN=InstinctRemote, OU=Mobile, O=Instinct, L=Unknown, ST=Unknown, C=US"
                )
            }
        }
    }
}

android {
    namespace = "com.instinct.remote"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.instinct.remote"
        minSdk = 30
        targetSdk = 34
        versionCode = 3
        versionName = "2.2.0"
    }

    signingConfigs {
        create("release") {
            storeFile = keystoreFile
            storePassword = "instinctremote"
            keyAlias = "instinct"
            keyPassword = "instinctremote"
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        getByName("debug") {
            signingConfig = null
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
        viewBinding = true
    }
}

tasks.configureEach {
    if (name.contains("Release") && (name.startsWith("package") || name.startsWith("validateSigning"))) {
        dependsOn(generateReleaseKeystore)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")
    implementation("com.google.zxing:core:3.5.3")
    // Bundled offline ML Kit text recognition (Latin script)
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
