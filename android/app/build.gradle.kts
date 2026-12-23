plugins {
  id("com.android.application")
  id("org.jetbrains.kotlin.android")
  id("org.jetbrains.kotlin.plugin.compose")
  id("org.jetbrains.kotlin.plugin.serialization")
  id("com.google.devtools.ksp")
}

android {
  namespace = "com.reader.app"
  compileSdk = 35
  defaultConfig {
    applicationId = "com.reader.app"
    minSdk = 26
    targetSdk = 35
    versionCode = 10
    versionName = "0.9.0-beta.9"
    testInstrumentationRunner = "com.reader.app.QaTestRunner"
  }
  buildTypes {
    debug {
      isMinifyEnabled = false
      if (providers.gradleProperty("readerQa").orNull == "true") applicationIdSuffix = ".qa"
    }
    release {
      if (providers.gradleProperty("readerQa").orNull == "true") applicationIdSuffix = ".qa"
      // The app on the phones was installed with the debug key of one Mac, and Android takes an
      // update only from the same key. Built on that Mac, a release therefore updates it in place;
      // built anywhere else, Android refuses it. Never uninstall to get around that: the library and the keys go with it.
      signingConfig = signingConfigs.getByName("debug")
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  kotlinOptions { jvmTarget = "17" }
  buildFeatures { compose = true; buildConfig = true }
  testOptions {
    unitTests.isReturnDefaultValues = true
    unitTests.isIncludeAndroidResources = true
  }
  sourceSets {
    getByName("test").resources.srcDir("../../shared/test-vectors")
    getByName("test").resources.srcDir("../../shared/fixtures")
    getByName("androidTest").assets.srcDir("../../shared/test-vectors")
    getByName("androidTest").assets.srcDir("schemas")
    // Database tests that need Android but no phone: Robolectric runs them with the unit tests,
    // and the same files run on a device.
    getByName("test").kotlin.srcDir("src/sharedTest/java")
    getByName("androidTest").kotlin.srcDir("src/sharedTest/java")
    // Room's schemas as assets for the migration tests under Robolectric; never in a release.
    getByName("debug").assets.srcDir("schemas")
  }
  packaging {
    jniLibs { useLegacyPackaging = false }
    resources {
      excludes += "/META-INF/{AL2.0,LGPL2.1}"
      excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    }
  }
}

ksp { arg("room.schemaLocation", "$projectDir/schemas") }

dependencies {
  val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
  implementation(composeBom)
  androidTestImplementation(composeBom)
  implementation("androidx.core:core-ktx:1.13.1")
  implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
  implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.3")
  implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.3")
  implementation("androidx.activity:activity-compose:1.9.2")
  // Custom Tabs: web links open in a light client surface and hand the
  // reader back cleanly instead of ejecting to a full browser.
  implementation("androidx.browser:browser:1.8.0")
  implementation("androidx.compose.ui:ui")
  implementation("androidx.compose.ui:ui-tooling-preview")
  implementation("androidx.compose.foundation:foundation")
  implementation("androidx.compose.material3:material3")
  implementation("androidx.compose.material:material-icons-core")
  implementation("androidx.compose.material:material-icons-extended")
  // Storage / background
  implementation("androidx.room:room-runtime:2.6.1")
  implementation("androidx.room:room-ktx:2.6.1")
  ksp("androidx.room:room-compiler:2.6.1")
  implementation("androidx.datastore:datastore-preferences:1.1.7")
  implementation("androidx.work:work-runtime-ktx:2.9.0")
  constraints {
    implementation("com.google.guava:guava:33.7.2-android") {
      because("Media3 pulls in a version affected by GHSA-xxph-c9ww-hj94")
    }
  }
  // Media
  implementation("androidx.media3:media3-session:1.4.1")
  implementation("androidx.media3:media3-ui:1.4.1")
  // Nostr transport (no NDK: BC secp256k1 + OkHttp WS)
  implementation("com.squareup.okhttp3:okhttp:4.12.0")
  implementation("org.bouncycastle:bcprov-jdk18on:1.85.2")
  implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
  // Markdown
  implementation("org.commonmark:commonmark:0.24.0")
  implementation("org.commonmark:commonmark-ext-gfm-tables:0.24.0")
  implementation("org.commonmark:commonmark-ext-gfm-strikethrough:0.24.0")
  implementation("org.commonmark:commonmark-ext-footnotes:0.24.0")
  implementation("org.commonmark:commonmark-ext-autolink:0.24.0")
  // QR (pure-JVM zxing core; camera via CameraX 1.5+ for 16 KB page alignment)
  implementation("com.google.zxing:core:3.5.3")
  implementation("org.jsoup:jsoup:1.23.2")
  implementation("androidx.camera:camera-core:1.5.0")
  implementation("androidx.camera:camera-camera2:1.5.0")
  implementation("androidx.camera:camera-lifecycle:1.5.0")
  implementation("androidx.camera:camera-view:1.5.0")
  // Images
  implementation("io.coil-kt:coil-compose:2.6.0")
  // Tests
  testImplementation("junit:junit:4.13.2")
  testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
  testImplementation("androidx.room:room-testing:2.6.1")
  testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
  testImplementation("org.robolectric:robolectric:4.14.1")
  testImplementation("androidx.test.ext:junit:1.2.1")
  testImplementation("androidx.test:core-ktx:1.6.1")
  androidTestImplementation("androidx.test.ext:junit:1.2.1")
  androidTestImplementation("androidx.test:core-ktx:1.6.1")
  androidTestImplementation("androidx.test:runner:1.6.1")
  androidTestImplementation("androidx.room:room-testing:2.6.1")
  debugImplementation("androidx.compose.ui:ui-tooling")
}

// Manual live-web eval (NOT a CI gate): fetches real pages politely and reports.
// Usage: ./gradlew :app:runCaptureEval -Purls=../../docs/eval/article-urls-v1.txt -Pout=../../docs/eval/report-v1.tsv
// (paths relative to android/; EvalMain never throws per URL).
tasks.register<JavaExec>("runCaptureEval") {
  group = "verification"
  description = "Run the URL-capture eval over a URL list file."
  dependsOn("compileDebugKotlin", "compileDebugUnitTestKotlin")
  classpath = files(
    layout.buildDirectory.dir("tmp/kotlin-classes/debug"),
    layout.buildDirectory.dir("tmp/kotlin-classes/debugUnitTest"),
    configurations.getByName("debugUnitTestRuntimeClasspath"),
  )
  mainClass.set("com.reader.app.EvalMain")
  val urls = providers.gradleProperty("urls").orElse("../../docs/eval/article-urls-v1.txt")
  val out = providers.gradleProperty("out").orElse("../../docs/eval/report-v1.tsv")
  args(urls.get(), out.get())
}

// 16 KiB page-size gate (Play requirement for Android 15+ targetSdk).
// Fails the build if any .so in the APK loses ELF LOAD alignment.
// Usage: ./gradlew :app:verify16KbAlignment
tasks.register<Exec>("verify16KbAlignment") {
  group = "verification"
  description = "Fail if any native library in the debug APK is not 16 KiB aligned."
  dependsOn("assembleDebug")
  commandLine("python3", "../../scripts/check_elf_alignment.py", "build/outputs/apk/debug/app-debug.apk")
}
