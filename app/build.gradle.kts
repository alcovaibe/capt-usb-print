import java.security.MessageDigest

plugins {
    id("com.android.application")
}

// Test-only release instrumentation lives in a separate output tree and uses the debug key.
val r8Smoke = providers.gradleProperty("r8Smoke").map { it.toBooleanStrict() }.getOrElse(false)
val splitApks = providers.gradleProperty("splitApks").map { it.toBooleanStrict() }.getOrElse(!r8Smoke)
if (r8Smoke) layout.buildDirectory.set(rootProject.layout.projectDirectory.dir("r8-smoke-build/app"))

val releaseKeystorePath = providers.environmentVariable("RELEASE_KEYSTORE_PATH").orNull
require(!r8Smoke || releaseKeystorePath == null) { "Smoke APK must never use the permanent key" }
// Engine binaries are built from pinned sources outside Gradle. Missing packages fail closed.
val officeEngineDir = file(providers.gradleProperty("officeEngineDir").getOrElse("${rootDir}/office-engine"))
val officeAbis = providers.gradleProperty("officeAbis").getOrElse("arm64-v8a,armeabi-v7a,x86_64")
    .split(",").also { require(it.isNotEmpty() && it.distinct().size == it.size &&
        it.all { abi -> abi in listOf("arm64-v8a", "armeabi-v7a", "x86_64") }) }


android {
    namespace = "com.cryonum.captusbprint"
    compileSdk = 36
    ndkVersion = "27.2.12479018"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    defaultConfig {
        applicationId = "com.cryonum.captusbprint"
        minSdk = 29
        ndk {
            if (!splitApks) abiFilters += officeAbis
        }
        targetSdk = 36
        // A release build number is versionCode - 1000, independent of PR/CI runs.
        val configuredCode = rootProject.file("config/release-code.txt").readText().trim().toInt()
        val signedVersionCode = providers.environmentVariable("APP_VERSION_CODE").orNull?.toInt()
        versionCode = signedVersionCode ?: configuredCode
        if (releaseKeystorePath != null) require(requireNotNull(signedVersionCode) >= configuredCode)
        val ciRunNumber = providers.environmentVariable("GITHUB_RUN_NUMBER").orNull?.toIntOrNull()
        val configuredVersion = rootProject.file("config/release-version.txt").readText().trim()
        require(configuredVersion == "legacy" || Regex("(?:0|[1-9][0-9]{0,8})\\.(?:0|[1-9][0-9]{0,8})\\.(?:0|[1-9][0-9]{0,8})").matches(configuredVersion)) {
            "Expected legacy or MAJOR.MINOR.PATCH"
        }
        versionName = if (configuredVersion != "legacy") configuredVersion
            else if (ciRunNumber != null) "0.1.0-a2.$ciRunNumber" else "0.1.0-a2.local"
        require(versionCode in 1..2_100_000_000) { "Invalid versionCode" }

        val revision = providers.environmentVariable("GITHUB_SHA")
            .orElse("local-source").get().take(12)
        buildConfigField("String", "SOURCE_REVISION", "\"$revision\"")
        buildConfigField("boolean", "R8_SMOKE", r8Smoke.toString())
    }

    signingConfigs {
        // Permanent private key is restored only on trusted CI main builds.
        if (releaseKeystorePath != null) {
            create("permanent") {
                storeFile = file(releaseKeystorePath)
                storePassword = providers.environmentVariable("RELEASE_STORE_PASSWORD").get()
                keyAlias = providers.environmentVariable("RELEASE_KEY_ALIAS").get()
                keyPassword = providers.environmentVariable("RELEASE_STORE_PASSWORD").get()
            }
        }
    }

    buildTypes {
        release {
            if (r8Smoke) {
                signingConfig = signingConfigs.getByName("debug")
                applicationIdSuffix = ".debug"
            } else if (releaseKeystorePath != null) signingConfig = signingConfigs.getByName("permanent")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            buildConfigField("boolean", "PUBLIC_UPDATE_CHECKS", (!r8Smoke).toString())
        }
        debug {
            applicationIdSuffix = ".debug"
            buildConfigField("boolean", "PUBLIC_UPDATE_CHECKS", "false")
        }
    }

    splits {
        abi {
            isEnable = splitApks
            reset()
            include(*officeAbis.toTypedArray())
            // Legacy updaters still request the original universal asset name.
            isUniversalApk = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
    // A universal APK otherwise stores three large engines uncompressed. Android
    // extracts only the device ABI; verify both installation and JNI in API 29/36 CI.
    packaging { jniLibs { useLegacyPackaging = true } }
    // Compile the synthetic JNI probe in regular debug checks; never initialize it there.
    sourceSets.getByName("debug") {
        // AGP 9 built-in Kotlin ignores extra Kotlin roots registered as Java.
        kotlin.directories += "src/officeProbe/java"
        java.srcDir("src/officeProbe/java")
    }
    if (r8Smoke) sourceSets.getByName("release") {
        // Only the opt-in CI APK receives synthetic documents and Instrumentation entries.
        kotlin.directories += setOf("src/debug/java", "src/officeProbe/java")
        java.srcDirs("src/debug/java", "src/officeProbe/java")
        assets.srcDir("src/debug/assets")
        manifest.srcFile("src/debug/AndroidManifest.xml")
    }
    sourceSets.getByName("main") {
        assets.srcDir("${officeEngineDir}/assets")
        assets.srcDir("${officeEngineDir}/assets_strippedUI")
        jniLibs.srcDir("${officeEngineDir}/jniLibs")
    }
}

tasks.register("verifyOfficeEngine") {
    doLast {
        officeAbis.forEach { abi ->
            require(file("${officeEngineDir}/jniLibs/$abi/liblo-native-code.so").isFile) {
                "Pinned Office engine missing for $abi. See docs/OFFICE-USER-WORKFLOW.md"
            }
        }
        require(file("${officeEngineDir}/assets/office-licenses/index.json").isFile)
        require(file("${officeEngineDir}/assets/unpack/etc/fonts/fonts.conf").isFile)
    }
}
tasks.named("preBuild") { dependsOn("verifyOfficeEngine") }


dependencies {
    implementation(libs.androidx.activity)
    implementation(libs.androidx.core)
    implementation(libs.okhttp)
    implementation(libs.coroutines.android)
    testImplementation(libs.junit)
}

// Capture exactly the release classpath that R8 receives. A resolved dependency
// is a build input, not a claim that every class survives shrinking.
tasks.register("recordReleaseInputs") {
    val directory = layout.buildDirectory.dir("release-inputs")
    val runtime = configurations.named("releaseRuntimeClasspath")
    doLast {
        val dir = directory.get().asFile.apply { mkdirs() }
        val rows = runtime.get().resolvedConfiguration.resolvedArtifacts.map { artifact ->
            val name = artifact.moduleVersion.id.toString()
            require(name.matches(Regex("[A-Za-z0-9._+-]+:[A-Za-z0-9._+-]+:[A-Za-z0-9._+-]+")))
            val pom = configurations.detachedConfiguration(dependencies.create("$name@pom"))
                .apply { isTransitive = false }.singleFile
            val metadata = "$name.pom".replace(':', '_')
            pom.copyTo(dir.resolve(metadata), overwrite = true)
            val digest = MessageDigest.getInstance("SHA-256")
            artifact.file.inputStream().use { input ->
                val buffer = ByteArray(65536)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            listOf(name, artifact.file.name, hash, metadata).joinToString("\t")
        }
        require(rows.isNotEmpty())
        dir.resolve("index.tsv").writeText(rows.sorted().joinToString("\n", postfix = "\n"))
    }
}
