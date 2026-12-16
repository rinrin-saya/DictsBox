import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

val versionPropertiesFile = rootProject.file("version.properties")
val versionProperties = Properties().apply {
    versionPropertiesFile.inputStream().use { load(it) }
}
val cloudPreviewBuild = providers.environmentVariable("CLOUD_PREVIEW_BUILD").orNull == "true"
val isCiBuild = !System.getenv("CI").isNullOrBlank() || !System.getenv("GITHUB_ACTIONS").isNullOrBlank()
val buildsApk = gradle.startParameter.taskNames.any { requested ->
    val taskName = requested.substringAfterLast(':')
    taskName == "build" || taskName.startsWith("assemble") ||
        taskName.startsWith("bundle") || taskName.startsWith("install")
}
val buildVersionName = System.getenv("RELEASE_VERSION_NAME") ?: versionProperties.getProperty("versionName", "2.0")
var buildVersionCode = System.getenv("RELEASE_VERSION_CODE")?.toIntOrNull() ?: versionProperties.getProperty("versionCode").toInt()
if (buildsApk && !isCiBuild) {
    buildVersionCode += 1
    versionPropertiesFile.writeText("versionCode=$buildVersionCode\nversionName=$buildVersionName\n")
}

android {
    namespace = "box.dicts.app"
    ndkVersion = "27.2.12479018"

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }
    buildToolsVersion = "37.0.0"

    defaultConfig {
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++20", "-O3", "-fvisibility=hidden")
            }
        }
        applicationId = if (cloudPreviewBuild) "box.dicts.app.cloudpreview" else "box.dicts.app"
        manifestPlaceholders["appLabel"] = if (cloudPreviewBuild) "DictsBox 云端预览" else "DictsBox"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        minSdk = 28
        targetSdk = 37
        versionCode = buildVersionCode
        versionName = buildVersionName
        ndk {
            abiFilters += listOf("arm64-v8a")
            // CI emulator only; signed Release builds remain ARM64-only.
            if (providers.environmentVariable("CLOUD_EMULATOR_TEST").orNull == "true") {
                abiFilters += "x86_64"
            }
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    buildFeatures {
        compose = true
        aidl = true
    }

    // Release signing: use the release keystore when its path is provided (CI),
    // otherwise fall back to the debug certificate for local preview builds.
    val releaseKeystorePath = providers.environmentVariable("RELEASE_KEYSTORE_PATH").orNull
    val releaseStorePassword = providers.environmentVariable("RELEASE_STORE_PASSWORD").orNull
    if (!releaseKeystorePath.isNullOrBlank()) {
        signingConfigs.create("release") {
            storeFile = file(releaseKeystorePath)
            storePassword = releaseStorePassword
            keyAlias = providers.environmentVariable("RELEASE_KEY_ALIAS").orNull ?: "ksm"
            keyPassword = providers.environmentVariable("RELEASE_KEY_PASSWORD").orNull ?: releaseStorePassword
            storeType = providers.environmentVariable("RELEASE_STORE_TYPE").orNull ?: "PKCS12"
        }
    }

    // Compact Release: shrink unused code and resources; dependency versions remain pinned.
    buildTypes {
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    packaging {
        jniLibs {
            pickFirsts += "**/libandroidx.graphics.path.so"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

dependencies {
    implementation(compose.runtime)
    implementation(compose.foundation)
    implementation(compose.ui)
    implementation(compose.components.resources)
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    implementation("androidx.graphics:graphics-path:1.1.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("org.lsposed.hiddenapibypass:hiddenapibypass:6.1")
    // Legacy engine is an Android test oracle only; production has no QuickJS runtime.
    androidTestImplementation(group = "", name = "quickjs-android-0.9.2-16kb", ext = "aar")

    implementation("top.yukonga.miuix.kmp:miuix-ui:0.9.5-rc06")
    implementation("top.yukonga.miuix.kmp:miuix-glass:0.9.5-rc06")
    implementation("top.yukonga.miuix.kmp:miuix-preference:0.9.5-rc06")
    implementation("top.yukonga.miuix.kmp:miuix-icons-symbol:0.9.5-rc06")
    implementation("androidx.compose.material3:material3:1.5.0-alpha22")
    implementation("io.github.kyant0:shapes:1.2.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")

    testImplementation("junit:junit:4.13.2")
    // Exercise Android filesystem APIs in JVM regressions without changing production IO.
    testImplementation("org.robolectric:robolectric:4.18.1")
    // Real JSON for JVM protocol simulations; Android uses its platform org.json implementation.
    testImplementation("org.json:json:20240303")
    testImplementation("androidx.navigationevent:navigationevent-compose:1.2.0")
}
// Reproducibly derive native data from the pinned, locally bundled MIT pinyin-pro data.
// Node is BUILD-TIME only; production body processing is C++/JNI, never JavaScript.
val generatedPinyinAssets = layout.buildDirectory.dir("generated/pinyin-assets")
val generatedPinyinGolden = layout.buildDirectory.file("generated/pinyin-golden.tsv")
val generateKotlinPinyin by tasks.registering(Exec::class) {
    workingDir(rootProject.projectDir)
    commandLine("node", rootProject.file("tools/pinyin-data.mjs").absolutePath,
        "--output", generatedPinyinAssets.get().file("kotlin_pinyin.tsv").asFile.absolutePath,
        "--golden", generatedPinyinGolden.get().asFile.absolutePath)
    inputs.files(rootProject.file("tools/pinyin-data.mjs"),
        file("src/main/assets/pinyin-pro.js"), file("src/main/assets/zi_weights.json.deflate"))
    outputs.dir(generatedPinyinAssets)
    outputs.file(generatedPinyinGolden)
}
// Android asset SourceDirectorySet has no include/exclude API. Keep source inputs
// untouched and copy the selected assets to separate generated main/test trees.
val productionAssets = layout.buildDirectory.dir("generated/production-assets")
val legacyTestAssets = layout.buildDirectory.dir("generated/legacy-test-assets")
val prepareProductionAssets = tasks.register<Sync>("prepareProductionAssets") {
    from("src/main/assets") { exclude("pinyin-pro.js", "dict_engine.js", "zi_weights.json.deflate") }
    into(productionAssets)
}
val prepareLegacyTestAssets = tasks.register<Sync>("prepareLegacyTestAssets") {
    from("src/main/assets") { include("pinyin-pro.js", "dict_engine.js", "zi_weights.json.deflate") }
    into(legacyTestAssets)
}
android.sourceSets.getByName("main").assets.setSrcDirs(listOf(productionAssets.get().asFile, generatedPinyinAssets.get().asFile))
android.sourceSets.getByName("androidTest").assets.srcDir(legacyTestAssets.get().asFile)
tasks.named("preBuild").configure { dependsOn(prepareProductionAssets, prepareLegacyTestAssets) }
tasks.named("preBuild").configure { dependsOn(generateKotlinPinyin) }
tasks.withType<Test>().configureEach {
    testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    dependsOn(generateKotlinPinyin)
    systemProperty("dictsbox.pinyinAsset", generatedPinyinAssets.get().file("kotlin_pinyin.tsv").asFile.absolutePath)
    systemProperty("dictsbox.pinyinGolden", generatedPinyinGolden.get().asFile.absolutePath)
    systemProperty("dictsbox.pinyin.golden", generatedPinyinGolden.get().asFile.absolutePath)
}
