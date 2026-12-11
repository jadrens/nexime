import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.HexFormat

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val v2Gguf = rootProject.file("../models/v2/gguf_p4/qwen3-0.6b-pinyin-v2-q4_k_m.gguf")
val bundleGguf = providers.gradleProperty("bundleGguf").orNull?.toBoolean() == true
val bundledAssets = layout.buildDirectory.dir("generated/bundledV2Assets")
if (bundleGguf) {
    require(v2Gguf.isFile) { "Missing NexIME v2 GGUF: ${v2Gguf.path}. Supply the model or set -PbundleGguf=false." }
    val v2Sha256 = "7a40c2ec16e1c4b03ecbf124c0129eb2d846aa7666f01037d3737f13a30e017f"
    val prepareBundledGguf = tasks.register<Sync>("prepareBundledGguf") {
        inputs.property("v2Sha256", v2Sha256)
        doFirst {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestInputStream(v2Gguf.inputStream(), digest).use { it.transferTo(OutputStream.nullOutputStream()) }
            check(HexFormat.of().formatHex(digest.digest()) == v2Sha256) {
                "NexIME v2 GGUF SHA-256 mismatch: ${v2Gguf.path}"
            }
        }
        from(v2Gguf) {
            into("models")
            rename { "nexime-bundled-pinyin-v2-q4_k_m.gguf" }
        }
        into(bundledAssets)
    }
    tasks.matching { it.name == "preBuild" }.configureEach {
        dependsOn(prepareBundledGguf)
    }
}

android {
    namespace = "dev.nexime.ime"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "dev.nexime.ime"
        minSdk = 28
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = if (bundleGguf) 26 else 25
        versionName = if (bundleGguf) "0.7.3-v2" else "0.7.3"

        ndk {
            abiFilters += if (bundleGguf) listOf("arm64-v8a") else listOf("arm64-v8a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20", "-O3", "-fvisibility=hidden")
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DNEXIME_ENABLE_KLEIDIAI=ON",
                    "-DNEXIME_ENABLE_VULKAN=OFF"
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    val releaseKeystorePath = System.getenv("NEXIME_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }

    signingConfigs {
        create("release") {
            if (releaseKeystorePath != null) {
                storeFile = file(releaseKeystorePath)
                storePassword = System.getenv("NEXIME_KEYSTORE_PASSWORD").orEmpty()
                keyAlias = System.getenv("NEXIME_KEY_ALIAS").orEmpty()
                keyPassword = System.getenv("NEXIME_KEY_PASSWORD") ?: storePassword
            }
        }
    }

    buildTypes {
        release {
            buildConfigField("boolean", "OFFLINE", "false")
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (releaseKeystorePath != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            buildConfigField("boolean", "OFFLINE", "false")
            isMinifyEnabled = false
        }
        create("offline") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            buildConfigField("boolean", "OFFLINE", "true")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    androidResources {
        // Keep quantized GGUF models uncompressed for mmap; dictionary assets are deflated & extracted once
        noCompress += listOf("gguf")
    }

    if (bundleGguf) {
        sourceSets.getByName("main").assets.directories.add(bundledAssets.get().asFile.path)
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }

    lint {
        error += "MissingTranslation"
        abortOnError = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.09.00")
    implementation(composeBom)
    testImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.0")
    implementation("androidx.savedstate:savedstate-ktx:1.4.0")
    implementation("androidx.autofill:autofill:1.1.0")
    implementation("androidx.emoji2:emoji2:1.5.0")
    implementation("androidx.emoji2:emoji2-bundled:1.5.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.microsoft.cognitiveservices.speech:client-sdk:1.48.1")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.runtime:runtime")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
