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
    versionCode = 2
    versionName = "0.9.0-beta.1"
    testInstrumentationRunner = "com.reader.app.QaTestRunner"
  }
  buildTypes {
    debug {
      isMinifyEnabled = false
      if (providers.gradleProperty("readerQa").orNull == "true") applicationIdSuffix = ".qa"
    }
    release {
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
  buildFeatures { compose = true }
  testOptions { unitTests.isReturnDefaultValues = true }
  sourceSets {
    getByName("test").resources.srcDir("../../shared/test-vectors")
    getByName("androidTest").assets.srcDir("../../shared/test-vectors")
    getByName("androidTest").assets.srcDir("schemas")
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
  // Media
  implementation("androidx.media3:media3-session:1.4.1")
  implementation("androidx.media3:media3-ui:1.4.1")
  // Nostr transport (no NDK: BC secp256k1 + OkHttp WS)
  implementation("com.squareup.okhttp3:okhttp:4.12.0")
  implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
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
  implementation("org.jsoup:jsoup:1.17.2")
  implementation("androidx.camera:camera-core:1.5.0")
  implementation("androidx.camera:camera-camera2:1.5.0")
  implementation("androidx.camera:camera-lifecycle:1.5.0")
  implementation("androidx.camera:camera-view:1.5.0")
  // Tests
  testImplementation("junit:junit:4.13.2")
  testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
  testImplementation("androidx.room:room-testing:2.6.1")
  testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
  androidTestImplementation("androidx.test.ext:junit:1.2.1")
  androidTestImplementation("androidx.test:core-ktx:1.6.1")
  androidTestImplementation("androidx.test:runner:1.6.1")
  androidTestImplementation("androidx.room:room-testing:2.6.1")
  debugImplementation("androidx.compose.ui:ui-tooling")
}
