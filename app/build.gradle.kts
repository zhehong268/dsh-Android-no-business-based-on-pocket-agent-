plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.pocketagent"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.pocketagent"
        minSdk = 30
        targetSdk = 36
        versionCode = 16
        versionName = "0.15.0"
    }

    buildTypes {
        release {
            if (providers.gradleProperty("localTestSigning").orNull == "true") {
                signingConfig = signingConfigs.getByName("debug")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }

    sourceSets.getByName("main") {
        assets.directories.add(layout.buildDirectory.dir("frontend/assets").get().asFile.path)
        jniLibs.directories.add(layout.buildDirectory.dir("frontend/jniLibs").get().asFile.path)
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    val flutterEngine = "1.0.0-deb287481e3ce9468f3434937ced4240a70539ca"
    implementation("io.flutter:flutter_embedding_release:$flutterEngine")
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
}

val verifyFrontend = tasks.register("verifyFrontend") {
    val frontend = layout.buildDirectory.dir("frontend")
    doLast {
        val root = frontend.get().asFile
        val files = listOf("assets/flutter_assets/AssetManifest.bin") +
            listOf("arm64-v8a", "x86_64").flatMap { abi ->
                listOf("jniLibs/$abi/libapp.so", "jniLibs/$abi/libflutter.so")
            }
        check(files.all { root.resolve(it).isFile }) {
            "Missing Flutter frontend artifacts. Run tools/build-frontend.ps1 first."
        }
    }
}
tasks.matching { it.name == "mergeDebugAssets" || it.name == "mergeReleaseAssets" }.configureEach {
    dependsOn(verifyFrontend)
}
