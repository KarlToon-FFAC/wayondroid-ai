import java.util.Properties

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties()
val hasReleaseSigning = keystorePropertiesFile.exists()
if (hasReleaseSigning) {
    keystorePropertiesFile.inputStream().use { keystoreProperties.load(it) }
}

val testkeyFile = file("signing/wayondroid-testkey.jks")
val hasTestkeySigning = testkeyFile.exists()

fun gitOutput(vararg args: String): String? = runCatching {
    val proc = ProcessBuilder(listOf("git") + args)
        .directory(rootProject.projectDir)
        .redirectErrorStream(true)
        .start()
    val out = proc.inputStream.bufferedReader().readText().trim()
    if (proc.waitFor() == 0 && out.isNotEmpty()) out else null
}.getOrNull()

fun stringPropOrEnv(propName: String, envName: String): String? =
    (findProperty(propName) as? String)?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv(envName)?.trim()?.takeIf { it.isNotEmpty() }

val voiceKeystoreFile = stringPropOrEnv("wayondroidVoiceKeystorePath", "WAYONDROID_VOICE_KEYSTORE_PATH")
    ?.let { file(it) }
    ?.takeIf { it.exists() }
val voiceKeystorePassword = stringPropOrEnv("wayondroidVoiceKeystorePassword", "WAYONDROID_VOICE_KEYSTORE_PASSWORD")
val voiceKeyAlias = stringPropOrEnv("wayondroidVoiceKeyAlias", "WAYONDROID_VOICE_KEY_ALIAS") ?: "voice"
val hasVoiceSigning = voiceKeystoreFile != null && !voiceKeystorePassword.isNullOrEmpty()

val resolvedVersionCode: Int =
    stringPropOrEnv("wayondroidVersionCode", "WAYONDROID_VERSION_CODE")?.toIntOrNull()
        ?: gitOutput("rev-list", "--count", "HEAD")?.toIntOrNull()?.let { 10000 + it }
        ?: 10001

val resolvedCommitSha: String =
    stringPropOrEnv("wayondroidCommitSha", "WAYONDROID_COMMIT_SHA")
        ?: gitOutput("rev-parse", "--short=12", "HEAD")
        ?: "unknown"

val resolvedVersionName: String =
    stringPropOrEnv("wayondroidVersionName", "WAYONDROID_VERSION_NAME")
        ?: "0.1.0-alpha"

val resolvedReleaseTag: String =
    stringPropOrEnv("wayondroidReleaseTag", "WAYONDROID_RELEASE_TAG")
        ?: ""

fun escapeBuildConfigString(value: String): String =
    value.replace("\\", "\\\\").replace("\"", "\\\"")

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    alias(libs.plugins.room)
    alias(libs.plugins.ktlint)
}

android {
    namespace = "com.hexadecinull.vineos"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.hexadecinull.vineos"
        minSdk = 26
        targetSdk = 37
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        buildConfigField("String", "GIT_COMMIT_SHA", "\"${escapeBuildConfigString(resolvedCommitSha)}\"")
        buildConfigField("String", "RELEASE_TAG", "\"${escapeBuildConfigString(resolvedReleaseTag)}\"")
        buildConfigField("String", "GITHUB_REPO", "\"KarlToon-FFAC/wayondroid-ai\"")
        buildConfigField("String", "EXPECTED_SIGNING_SHA256", "\"de4ef343d4039fb4038de146e5ce066364ccc52154de200263e8552a80fd4fa7\"")
        buildConfigField("String", "HOST_APK_ASSET_NAME", "\"wayondroid-ai-p0-debug.apk\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // Matches the host ABIs AbiCompat knows how to run natively or via QEMU; armeabi is excluded since no 32-bit-only ARM devices ship with Android 8+ (minSdk 26) in practice
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86")
        }

        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-Wall", "-Wextra", "-Wpedantic")
                arguments += listOf(
                    "-DANDROID_STL=c++_static",
                    "-DANDROID_PLATFORM=android-26",
                )
            }
        }
    }

    signingConfigs {
        if (hasTestkeySigning) {
            create("debugTestkey") {
                storeFile = testkeyFile
                storePassword = "wayondroid-testkey"
                keyAlias = "wayondroid-testkey"
                keyPassword = "wayondroid-testkey"
            }
        }
        if (hasVoiceSigning) {
            create("voice") {
                storeFile = voiceKeystoreFile
                storeType = "PKCS12"
                storePassword = voiceKeystorePassword
                keyAlias = voiceKeyAlias
                keyPassword = voiceKeystorePassword
            }
        }
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Without keystore.properties (e.g. a plain local checkout) this produces an unsigned release build rather than failing configuration entirely
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isDebuggable = true
            buildConfigField("String", "EXPECTED_SIGNING_SHA256", "\"de4ef343d4039fb4038de146e5ce066364ccc52154de200263e8552a80fd4fa7\"")
            buildConfigField("String", "HOST_APK_ASSET_NAME", "\"wayondroid-ai-p0-debug.apk\"")
            if (hasTestkeySigning) {
                signingConfig = signingConfigs.getByName("debugTestkey")
            }
        }
        create("voice") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".voice"
            versionNameSuffix = "-voice"
            isDebuggable = true
            matchingFallbacks += listOf("debug")
            buildConfigField("String", "EXPECTED_SIGNING_SHA256", "\"36dc7c7db8824008f60b6a9cc423033f30964b223d4bc977a980a0fc37f5aacd\"")
            buildConfigField("String", "HOST_APK_ASSET_NAME", "\"wayondroid-ai-p0-voice.apk\"")
            signingConfig = when {
                hasVoiceSigning -> signingConfigs.getByName("voice")
                hasTestkeySigning -> signingConfigs.getByName("debugTestkey")
                else -> signingConfig
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // AGP 9's built-in Kotlin reads the JVM target from here; there's no separate kotlinOptions block anymore
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    room {
        schemaDirectory("$projectDir/schemas")
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
    }

    packaging {
        jniLibs {
            // libvine_helper.so is an executable that su starts, so it has to be extracted to disk instead of mapped from the APK
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

ktlint {
    version.set("1.5.0")
    android.set(true)
    outputToConsole.set(true)
    ignoreFailures.set(false)
    reporters {
        reporter(org.jlleitschuh.gradle.ktlint.reporter.ReporterType.PLAIN)
        reporter(org.jlleitschuh.gradle.ktlint.reporter.ReporterType.CHECKSTYLE)
    }
    filter {
        exclude("**/generated/**")
        exclude("**/build/**")
        include("**/kotlin/**")
    }
}

dependencies {
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.activity.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons)

    implementation(libs.navigation.compose)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)
    implementation(libs.hilt.lifecycle.viewmodel.compose)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.datastore.preferences)
    implementation(libs.coroutines.android)
    implementation(libs.kotlinx.serialization)
    implementation(libs.okhttp)
    implementation(libs.coil.compose)
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)

    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.truth)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.room.testing)

    androidTestImplementation(libs.junit.android)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.mockk.android)
    androidTestImplementation(libs.truth)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)

    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)
}

// tawcroot and binderd, the rootless engine's runtime (docs/rootless.md), staged as libtawcroot.so and libbinderd.so like libvine_helper.so.
// It only exists for the 64-bit ABIs, so the rootless engine is unavailable on armeabi-v7a and x86.
val ndkDirectory = androidComponents.sdkComponents.ndkDirectory
for ((abi, scriptAbi) in listOf("arm64-v8a" to "aarch64", "x86_64" to "x86_64")) {
    val buildTawcroot = tasks.register<Exec>("buildTawcroot${scriptAbi.replaceFirstChar { it.uppercase() }}") {
        workingDir = rootProject.projectDir
        doFirst { environment("ANDROID_NDK_HOME", ndkDirectory.get().asFile.path) }
        commandLine("tawcroot/build.sh", "--abi=$scriptAbi")
        inputs.file(rootProject.file("tawcroot/build.sh"))
        inputs.dir(rootProject.file("tawcroot/src"))
        inputs.dir(rootProject.file("tawcroot/include"))
        inputs.dir(rootProject.file("tawcroot/binderd"))
        outputs.file("$projectDir/src/main/jniLibs/$abi/libtawcroot.so")
        outputs.file("$projectDir/src/main/jniLibs/$abi/libbinderd.so")
    }
    tasks.named("preBuild") { dependsOn(buildTawcroot) }
}
