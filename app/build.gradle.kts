import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

val rustProjectDir = file("src/main/rust/hoshiepub")
val uniffiOutDir = layout.buildDirectory.dir("generated/source/uniffi/main/kotlin").get().asFile
val rustDebugJniLibsDir = layout.buildDirectory.dir("jniLibs/debug").get().asFile
val rustReleaseJniLibsDir = layout.buildDirectory.dir("jniLibs/release").get().asFile
val cargo = System.getenv("HOME") + "/.cargo/bin/cargo"
val androidNdkHome = System.getenv("ANDROID_NDK_HOME") ?: "/opt/homebrew/share/android-ndk"
val secrets = Properties().apply {
    val secretsFile = rootProject.file("secrets.properties")
    if (secretsFile.isFile) secretsFile.inputStream().use { load(it) }
}
val releaseSigningNames = listOf(
    "ANDROID_KEYSTORE_FILE",
    "ANDROID_KEYSTORE_PASSWORD",
    "ANDROID_KEY_ALIAS",
    "ANDROID_KEY_PASSWORD",
)
val releaseSigningFromEnvironment = releaseSigningNames.associateWith { name ->
    providers.environmentVariable(name).orNull?.takeIf { it.isNotBlank() }
}
// CI sets the four variables above. Local release builds use the machine file
// only when none of those variables are set, so a partial environment cannot
// mix with a different keystore.
val localReleaseSigningFile = objects.fileProperty().apply {
    set(File(System.getProperty("user.home"), ".config/hoshi-reader/release-signing.env"))
}
val releaseSigningFromFile = if (releaseSigningFromEnvironment.values.any { it != null }) {
    emptyMap()
} else {
    parseReleaseSigningEnv(providers.fileContents(localReleaseSigningFile).asText.orNull)
}
fun releaseSigningValue(name: String): String? =
    releaseSigningFromEnvironment[name] ?: releaseSigningFromFile[name]?.takeIf { it.isNotBlank() }

val releaseKeystorePath = releaseSigningValue("ANDROID_KEYSTORE_FILE")
val releaseKeystorePassword = releaseSigningValue("ANDROID_KEYSTORE_PASSWORD")
val releaseKeyAlias = releaseSigningValue("ANDROID_KEY_ALIAS")
val releaseKeyPassword = releaseSigningValue("ANDROID_KEY_PASSWORD")
// First-run setup server, kept out of the repository. CI and other machines set HOSHI_SETUP_URL
// and HOSHI_SETUP_TOKEN; local builds read ~/.config/hoshi-reader/setup-url and setup-token.
// Without a URL the first-run setup screen is not shown.
fun hoshiLocalConfig(name: String): String? = providers.fileContents(
    objects.fileProperty().apply {
        set(File(System.getProperty("user.home"), ".config/hoshi-reader/$name"))
    },
).asText.orNull?.trim()?.takeIf { it.isNotBlank() }
val hoshiSetupUrl = providers.environmentVariable("HOSHI_SETUP_URL").orNull?.takeIf { it.isNotBlank() }
    ?: hoshiLocalConfig("setup-url").orEmpty()
require(hoshiSetupUrl.isEmpty() || hoshiSetupUrl.startsWith("https://")) { "HOSHI_SETUP_URL must be https." }
val hoshiSetupToken = providers.environmentVariable("HOSHI_SETUP_TOKEN").orNull?.takeIf { it.isNotBlank() }
    ?: hoshiLocalConfig("setup-token").orEmpty()
require(hoshiSetupToken.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
    "HOSHI_SETUP_TOKEN may only contain letters, digits, '-' and '_'."
}
val isCi = providers.environmentVariable("CI").isPresent
val forceGitMetadata = providers.gradleProperty("hoshi.gitMetadata").orNull.toBoolean()
val requestedReleaseVariant = gradle.startParameter.taskNames.any { it.lowercase().contains("release") }
val useRealGitMetadata = isCi || forceGitMetadata || requestedReleaseVariant
val debugAbis = (
    providers.gradleProperty("debugAbi").orNull
        ?: if (isCi) "arm64-v8a,x86_64" else "arm64-v8a"
    ).split(",").map(String::trim).filter(String::isNotEmpty).distinct()
require(debugAbis.isNotEmpty() && debugAbis.all { it in listOf("arm64-v8a", "armeabi-v7a", "x86_64") }) {
    "debugAbi must be a comma-separated list of arm64-v8a, armeabi-v7a, x86_64."
}
val releaseAbi = providers.gradleProperty("releaseAbi").getOrElse("arm64-v8a")
require(releaseAbi in listOf("arm64-v8a", "armeabi-v7a", "x86_64"))
// Without CI's release properties, use the latest vX.Y.Z tag reachable from HEAD (none in a
// shallow clone), encoded the same way release-apk.yml does: 1.5.0 is 1.5.0 (10500).
val latestReleaseVersion = if (useRealGitMetadata) {
    runCatching {
        providers.exec {
            commandLine("git", "describe", "--tags", "--abbrev=0", "--match", "v[0-9]*.[0-9]*.[0-9]*")
            isIgnoreExitValue = true
        }.standardOutput.asText.get().trim().removePrefix("v")
    }.getOrNull()?.takeIf { it.matches(Regex("""\d+\.\d+\.\d+""")) }
} else {
    null
}
val releaseVersionName = providers.gradleProperty("releaseVersionName").orNull ?: latestReleaseVersion
val buildCommitSha = providers.gradleProperty("buildCommitSha").orElse(
    if (useRealGitMetadata && rootProject.file(".git").exists()) {
        providers.exec {
            workingDir(rootProject.projectDir)
            commandLine("git", "rev-parse", "HEAD")
            isIgnoreExitValue = true
        }.standardOutput.asText.map { it.trim() }
    } else {
        providers.provider { "" }
    }
).get()
require(buildCommitSha.isEmpty() || buildCommitSha.matches(Regex("[0-9a-f]{40}"))) {
    "buildCommitSha must be a full lowercase Git commit SHA."
}
if (providers.gradleProperty("releaseVersionCode").isPresent &&
    providers.gradleProperty("releaseVersionCode").get().toIntOrNull() == null
) {
    throw GradleException("releaseVersionCode must be an integer.")
}
val releaseVersionCode = providers.gradleProperty("releaseVersionCode").orNull?.toIntOrNull()
    ?: releaseVersionName?.split(".")?.mapNotNull(String::toIntOrNull)?.takeIf { it.size == 3 }
        ?.let { (major, minor, patch) -> major * 10000 + minor * 100 + patch }
val releaseSigningValues = listOf(
    releaseKeystorePath,
    releaseKeystorePassword,
    releaseKeyAlias,
    releaseKeyPassword,
)
val isReleaseSigningRequested = releaseSigningValues.any { !it.isNullOrBlank() }
val isReleaseSigningConfigured = releaseSigningValues.all { !it.isNullOrBlank() } &&
    releaseKeystorePath?.let { file(it).isFile } == true

if (isReleaseSigningRequested && !isReleaseSigningConfigured) {
    throw GradleException(
        "Release signing requires ANDROID_KEYSTORE_FILE, ANDROID_KEYSTORE_PASSWORD, " +
            "ANDROID_KEY_ALIAS, and ANDROID_KEY_PASSWORD, and the keystore file must exist. " +
            "Local builds read ~/.config/hoshi-reader/release-signing.env when those variables are unset."
    )
}

fun parseReleaseSigningEnv(text: String?): Map<String, String> {
    if (text.isNullOrBlank()) return emptyMap()
    val values = linkedMapOf<String, String>()
    text.lineSequence().forEach { raw ->
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEach
        val separator = line.indexOf('=')
        if (separator <= 0) return@forEach
        val key = line.substring(0, separator).removePrefix("export ").trim()
        if (key.isEmpty()) return@forEach
        values[key] = unescapeReleaseSigningValue(line.substring(separator + 1).trim())
    }
    return values
}

fun unescapeReleaseSigningValue(raw: String): String {
    if (raw.length >= 2 && raw.first() == '\'' && raw.last() == '\'') {
        return raw.substring(1, raw.lastIndex).replace("'\"'\"'", "'")
    }
    if (raw.length >= 2 && raw.first() == '"' && raw.last() == '"') {
        val body = raw.substring(1, raw.lastIndex)
        return buildString {
            var escaped = false
            for (character in body) {
                if (escaped) {
                    append(character)
                    escaped = false
                } else if (character == '\\') {
                    escaped = true
                } else {
                    append(character)
                }
            }
            if (escaped) append('\\')
        }
    }
    return raw
}

val hostLibExtension = when {
    System.getProperty("os.name").lowercase().contains("mac") -> "dylib"
    System.getProperty("os.name").lowercase().contains("win") -> "dll"
    else -> "so"
}

android {
    namespace = "moe.antimony.hoshi"
    ndkVersion = "29.0.14206865"
    buildToolsVersion = "37.0.0"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "nl.steindekker.hoshi"
        minSdk = 26
        targetSdk = 36
        versionCode = 10600
        versionName = "1.6.0"
        releaseVersionCode?.let { versionCode = it }
        releaseVersionName?.let { versionName = it }
        buildConfigField("String", "BUILD_COMMIT_SHA", "\"$buildCommitSha\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "HOSHI_SETUP_URL", "\"$hoshiSetupUrl\"")
        buildConfigField("String", "HOSHI_SETUP_TOKEN", "\"$hoshiSetupToken\"")
        externalNativeBuild {
            cmake {
                targets += listOf("hoshidicts_jni", "hoshilocalaudio_jni", "lens_asset_init")
            }
        }
    }

    if (isReleaseSigningConfigured) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseKeystorePath!!)
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        configureEach {
            val key = "HOSHI_GOOGLE_CLIENT_ID_${name.uppercase()}"
            val clientId = providers.environmentVariable(key).getOrElse(secrets.getProperty(key, "")).trim()
            buildConfigField("String", "HOSHI_GOOGLE_CLIENT_ID", "\"$clientId\"")
            manifestPlaceholders["googleOAuthRedirectScheme"] = clientId.split('.').reversed().joinToString(".")
                .ifEmpty { "moe.antimony.hoshi.$name.oauth" }
        }
        debug {
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appLabel"] = "Hoshi Debug"
            ndk {
                //noinspection ChromeOsAbiSupport
                abiFilters += debugAbis
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            manifestPlaceholders["appLabel"] = "Hoshi Reader"
            ndk {
                // Each release APK targets one ABI. CI publishes ARM builds, and debug also supports x86_64.
                //noinspection ChromeOsAbiSupport
                abiFilters += listOf(releaseAbi)
            }
            if (isReleaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    androidResources {
        generateLocaleConfig = true
    }
    lint {
        disable += "DirectSystemCurrentTimeMillisUsage"
        warningsAsErrors = true
        // External releases should trigger a planned upgrade, not break a previously green build.
        informational += setOf("AndroidGradlePluginVersion", "GradleDependency", "NewerVersionAvailable", "OldTargetApi")
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }
    sourceSets["main"].java.directories.add(uniffiOutDir.absolutePath)
    sourceSets["debug"].jniLibs.directories.add(rustDebugJniLibsDir.absolutePath)
    sourceSets["release"].jniLibs.directories.add(rustReleaseJniLibsDir.absolutePath)
}

dependencies {
    implementation(libs.google.play.services.auth)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.androidx.browser)
    implementation(libs.jsoup)
    implementation(project(":hoshi-card"))
    implementation(libs.okhttp)
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.compose.material3)
    implementation(libs.material.color.utilities)
    implementation(libs.androidx.compose.material3.adaptive.navigation.suite)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.coil.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.lifecycle.process)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.media3.datasource)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.session)
    implementation(libs.androidx.media3.transformer)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)
    implementation(libs.androidx.hilt.work)
    implementation(libs.ankidroid.api)
    implementation(libs.google.dagger.hilt.android)
    implementation(libs.re2j)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.serialization.protobuf)
    implementation(variantOf(libs.jna) { artifactType("aar") })
    ksp(libs.androidx.hilt.compiler)
    ksp(libs.google.dagger.hilt.android.compiler)
    testImplementation(libs.mockwebserver)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver3)
    testRuntimeOnly(variantOf(libs.jna) { artifactType("jar") })
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

val buildRustHost by tasks.registering(Exec::class) {
    workingDir = rustProjectDir
    inputs.files(
        rustProjectDir.resolve("Cargo.toml"),
        rustProjectDir.resolve("Cargo.lock"),
        rustProjectDir.resolve("uniffi.toml"),
    )
    inputs.dir(rustProjectDir.resolve("src"))
    outputs.file(rustProjectDir.resolve("target/debug/libhoshiepub.$hostLibExtension"))

    commandLine(cargo, "build", "--lib")
}

val generateUniffiKotlin by tasks.registering(Exec::class) {
    dependsOn(buildRustHost)
    workingDir = rustProjectDir

    val hostLibPath = rustProjectDir.resolve("target/debug/libhoshiepub.$hostLibExtension")

    inputs.file(hostLibPath)
    inputs.file(rustProjectDir.resolve("uniffi.toml"))
    inputs.file(rustProjectDir.resolve("Cargo.toml"))
    inputs.file(rustProjectDir.resolve("Cargo.lock"))
    outputs.dir(uniffiOutDir)

    commandLine(
        cargo,
        "run",
        "--features",
        "bindgen",
        "--bin",
        "uniffi-bindgen",
        "--",
        "generate",
        "--library",
        hostLibPath.absolutePath,
        "--config",
        rustProjectDir.resolve("uniffi.toml").absolutePath,
        "--language",
        "kotlin",
        "--out-dir",
        uniffiOutDir.absolutePath,
        "--no-format",
    )
}

val buildRustAndroidDebug by tasks.registering(Exec::class) {
    workingDir = rustProjectDir
    environment("ANDROID_NDK_HOME", androidNdkHome)
    inputs.files(
        rustProjectDir.resolve("Cargo.toml"),
        rustProjectDir.resolve("Cargo.lock"),
        rustProjectDir.resolve("uniffi.toml"),
    )
    inputs.dir(rustProjectDir.resolve("src"))
    inputs.property("androidNdkHome", androidNdkHome)
    inputs.property("debugAbis", debugAbis.joinToString(","))
    outputs.files(debugAbis.map { abi -> rustDebugJniLibsDir.resolve("$abi/libhoshiepub.so") })

    commandLine(
        listOf(cargo, "ndk") +
            debugAbis.flatMap { abi -> listOf("-t", abi) } +
            listOf(
                "-o",
                rustDebugJniLibsDir.absolutePath,
                "build",
                "--lib",
            )
    )
}

val buildRustAndroidRelease by tasks.registering(Exec::class) {
    workingDir = rustProjectDir
    environment("ANDROID_NDK_HOME", androidNdkHome)
    inputs.files(
        rustProjectDir.resolve("Cargo.toml"),
        rustProjectDir.resolve("Cargo.lock"),
        rustProjectDir.resolve("uniffi.toml"),
    )
    inputs.dir(rustProjectDir.resolve("src"))
    inputs.property("androidNdkHome", androidNdkHome)
    inputs.property("releaseAbi", releaseAbi)
    outputs.file(rustReleaseJniLibsDir.resolve("$releaseAbi/libhoshiepub.so"))

    commandLine(
        cargo,
        "ndk",
        "-t",
        releaseAbi,
        "-o",
        rustReleaseJniLibsDir.absolutePath,
        "build",
        "--lib",
        "--release",
    )
}

tasks.named("preBuild") {
    dependsOn(generateUniffiKotlin)
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    dependsOn(generateUniffiKotlin)
    source(uniffiOutDir)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    dependsOn(buildRustHost)
    systemProperty("jna.library.path", rustProjectDir.resolve("target/debug").absolutePath)
}

afterEvaluate {
    tasks.named("preDebugBuild") {
        dependsOn(buildRustAndroidDebug)
    }
    tasks.named("preReleaseBuild") {
        dependsOn(buildRustAndroidRelease)
    }
}
