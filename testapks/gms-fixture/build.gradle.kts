// An app on the real Play services, Firebase and Play Billing client libraries, for apksim's stand-in for Play services.
// No google-services plugin or google-services.json: FirebaseOptions are built at run time (Config.java).
plugins {
  id("com.android.application") version "9.1.1"
}

android {
  namespace = "dev.apksim.gmsfixture"
  compileSdk = 36
  defaultConfig {
    applicationId = "dev.apksim.gmsfixture"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    // gmsfixture://maps: ORG_GRADLE_PROJECT_mapsApiKey=KEY or -PmapsApiKey=KEY (never committed); it ends up in the APK.
    // Without one the key is a fake, which Google refuses ("Authorization failure"). No tiles are drawn yet either way.
    manifestPlaceholders["mapsApiKey"] =
      providers.gradleProperty("mapsApiKey").getOrElse("AFAKE-gms-fixture-key-not-a-real-000000")
  }
  buildTypes {
    // build.sh --release: R8 renames the app's and the libraries' classes, as in a shipped app.
    release {
      isMinifyEnabled = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
      signingConfig = signingConfigs.getByName("debug")
    }
    // The debug build without the AD_ID permission that play-services-ads-identifier's manifest adds (src/noAdId).
    create("noAdId") {
      initWith(getByName("debug"))
    }
    // The debug build whose manifest has firebase-messaging register by installation ID (src/fidRegistration).
    create("fidRegistration") {
      initWith(getByName("debug"))
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies {
  implementation("com.google.android.gms:play-services-base:18.9.0")
  implementation("com.google.android.gms:play-services-location:21.2.0")
  // 21.x, not 22: the old GoogleSignIn API that apps still ship is here.
  implementation("com.google.android.gms:play-services-auth:21.6.0")
  implementation("com.google.firebase:firebase-messaging:25.1.3")
  // Its Rpc, which the FCM screen calls as firebase-messaging does for proxied notifications.
  implementation("com.google.android.gms:play-services-cloud-messaging:17.4.0")
  implementation("com.google.firebase:firebase-installations:19.1.1")
  implementation("androidx.credentials:credentials:1.6.0")
  implementation("androidx.credentials:credentials-play-services-auth:1.6.0")
  implementation("com.google.android.libraries.identity.googleid:googleid:1.2.0")
  implementation("com.android.billingclient:billing:9.2.1")
  implementation("com.google.android.play:integrity:1.7.0")
  implementation("com.google.android.gms:play-services-ads-identifier:18.3.0")
  implementation("androidx.ads:ads-identifier:1.0.0-alpha05")
  implementation("com.google.android.gms:play-services-safetynet:18.1.0")
  implementation("com.google.android.gms:play-services-wearable:20.0.1")
  implementation("com.google.android.gms:play-services-maps:19.2.0")
  androidTestImplementation("androidx.test:runner:1.7.0")
  androidTestImplementation("androidx.test:core:1.7.0")
  androidTestImplementation("androidx.test.espresso:espresso-intents:3.7.0")
}
