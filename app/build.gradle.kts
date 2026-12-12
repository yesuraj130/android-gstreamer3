plugins {
  alias(libs.plugins.android.application)
  // alias(libs.plugins.google.devtools.ksp)
  alias(libs.plugins.secrets)
  // alias(libs.plugins.google.services)
}

val appMode = (providers.gradleProperty("appMode").orNull?.trim()?.lowercase())
  ?.takeIf { it == "player" || it == "full" } ?: "full"
val isPlayerOnly = appMode == "player"

if (!isPlayerOnly) {
  apply(plugin = "org.jetbrains.kotlin.plugin.compose")
}

val minSdkOverride = providers.gradleProperty("minSdk").orNull?.trim()?.toIntOrNull() ?: 26
val ndkVersionOverride = providers.gradleProperty("ndkVersion").orNull?.trim()?.takeIf { it.isNotEmpty() }
  ?: "29.0.14206865"

val gstRoot = System.getenv("GSTREAMER_ROOT_ANDROID")
  ?: (project.findProperty("gstAndroidRoot") as? String)
val hasGstNativeBuild = !gstRoot.isNullOrEmpty() && file(gstRoot).exists() && file("src/main/jni/Android.mk").exists()

android {
  namespace = "com.example"
  compileSdk = 36
  ndkVersion = ndkVersionOverride // Default: Android NDK r29 (matches GStreamer 1.28.9 toolchain)

  val targetAbi = providers.gradleProperty("targetAbi").orNull?.trim()
  val enabledAbis = if (!targetAbi.isNullOrEmpty()) listOf(targetAbi) else listOf("armeabi-v7a", "arm64-v8a")

  defaultConfig {
    applicationId = if (isPlayerOnly) "com.hjm.gstreamer.player" else "com.hjm.gstreamer.full"
    minSdk = minSdkOverride
    targetSdk = 35
    versionCode = 1
    versionName = "1.0"

    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

    ndk {
      abiFilters.addAll(enabledAbis)
    }

    if (!gstRoot.isNullOrEmpty()) {
      externalNativeBuild {
        ndkBuild {
          arguments(
            "NDK_APPLICATION_MK=src/main/jni/Application.mk",
            "GSTREAMER_JAVA_SRC_DIR=${if (isPlayerOnly) "src/player/java" else "src/main/java"}",
            "GSTREAMER_ROOT_ANDROID=$gstRoot",
            "GSTREAMER_ASSETS_DIR=src/main/assets",
            "APP_MODE=$appMode",
            "APP_PLATFORM=android-$minSdkOverride",
            "TARGET_API=$minSdkOverride"
          )
          abiFilters.addAll(enabledAbis)
          targets.add("tutorial-1")
        }
      }
    }
  }

  if (isPlayerOnly) {
    sourceSets {
      getByName("main") {
        manifest.srcFile("src/player/AndroidManifest.xml")
        java.setSrcDirs(listOf("src/player/java"))
        kotlin.setSrcDirs(listOf("src/player/java"))
      }
    }
  }

  if (hasGstNativeBuild) {
    externalNativeBuild {
      ndkBuild {
        path = file("src/main/jni/Android.mk")
      }
    }
  }

  // Do not remove or modify these signingConfigs. They are necessary for building, installing,
  // and updating Android apps in AI Studio.
  signingConfigs {
    create("release") {
      val keystorePath = System.getenv("KEYSTORE_PATH") ?: "${rootDir}/my-upload-key.jks"
      storeFile = file(keystorePath)
      storePassword = System.getenv("STORE_PASSWORD")
      keyAlias = "upload"
      keyPassword = System.getenv("KEY_PASSWORD")
    }
    create("debugConfig") {
      storeFile = file("${rootDir}/debug.keystore")
      storePassword = "android"
      keyAlias = "androiddebugkey"
      keyPassword = "android"
    }
  }

  buildTypes {
    release {
      isCrunchPngs = false
      isMinifyEnabled = false
      isShrinkResources = false
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("release")
    }
    debug {
      isMinifyEnabled = false
      isShrinkResources = false
      // Do not remove or modify this signingConfig assignment. It is necessary for Android apps in
      // AI Studio.
      signingConfig = signingConfigs.getByName("debugConfig")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
  }
  buildFeatures {
    compose = !isPlayerOnly
    buildConfig = true
  }
  packaging {
    jniLibs {
      useLegacyPackaging = true
    }
  }
  testOptions { unitTests { isIncludeAndroidResources = true } }
  dependenciesInfo {
    includeInApk = false
    includeInBundle = true
  }
}

// Configure the Secrets Gradle Plugin to use .env and .env.example files
// to match the convention used in Web projects.
secrets {
  propertiesFileName = ".env"
  defaultPropertiesFileName = ".env.example"
  ignoreList.add("FIREBASE_APPCHECK_DEBUG_TOKEN")
}

// googleServices { missingGoogleServicesStrategy = MissingGoogleServicesStrategy.WARN }

// Some unused dependencies are commented out below instead of being removed.
// This makes it easy to add them back in the future if needed.
dependencies {
  if (!isPlayerOnly) {
    implementation(platform(libs.androidx.compose.bom))
    // implementation(platform(libs.firebase.bom))
    // implementation(libs.accompanist.permissions)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.compose.material.icons.core)
    // implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    // implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    // implementation(libs.androidx.lifecycle.viewmodel.compose)
    // implementation(libs.androidx.navigation.compose)
    // implementation(libs.androidx.room.ktx)
    // implementation(libs.androidx.room.runtime)
    // implementation(libs.coil.compose)
    // implementation(libs.converter.moshi)
    // implementation(libs.firebase.ai)
    // Uncomment to use Firestore:
    // implementation(libs.firebase.firestore)

    // Uncomment ALL FOUR of the following dependencies together to use Firebase Auth and Google
    // Sign-In via Credential Manager:
    // implementation(libs.firebase.auth)
    // implementation(libs.androidx.credentials)
    // implementation(libs.androidx.credentials.play.services)
    // implementation(libs.googleid)
    // implementation(libs.firebase.appcheck.recaptcha)
    // implementation(libs.firebase.appcheck.debug)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)
    // implementation(libs.logging.interceptor)
    // implementation(libs.moshi.kotlin)
    // implementation(libs.okhttp)
    // implementation(libs.play.services.location)
    // implementation(libs.retrofit)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.core)
    testImplementation(libs.androidx.junit)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.runner)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
    // "ksp"(libs.androidx.room.compiler)
    // "ksp"(libs.moshi.kotlin.codegen)
  }
}

if (hasGstNativeBuild) {
  tasks.matching { it.name == "compileDebugJavaWithJavac" || it.name == "compileDebugKotlin" }.configureEach {
    dependsOn("externalNativeBuildDebug")
  }
  tasks.matching { it.name == "compileReleaseJavaWithJavac" || it.name == "compileReleaseKotlin" }.configureEach {
    dependsOn("externalNativeBuildRelease")
  }
}
