// The fixture's push messages with the client libraries of old apps. v11 (firebase-messaging 11.4.2) asks for its token
// with a com.google.iid.TOKEN_REQUEST broadcast; v21 (firebase-messaging 21.1.0, firebase-iid 21.1.0 and
// play-services-cloud-messaging 16.0.0) binds as today's does, through cloud-messaging 16's own client. Debug only:
// these libraries predate R8's rules.
plugins {
  id("com.android.application")
}

android {
  namespace = "dev.apksim.gmsfixture.oldfcm"
  compileSdk = 36
  defaultConfig {
    applicationId = "dev.apksim.gmsfixture.oldfcm"
    minSdk = 26
    // The old libraries' manifests do not say android:exported, which targeting 31 or later asks for.
    targetSdk = 30
    versionCode = 1
    versionName = "1.0"
    multiDexEnabled = true
  }
  flavorDimensions += "messaging"
  productFlavors {
    create("v11") { dimension = "messaging" }
    create("v21") { dimension = "messaging" }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

androidComponents {
  beforeVariants(selector().withBuildType("release")) { it.enable = false }
}

dependencies {
  "v11Implementation"("com.google.firebase:firebase-messaging:11.4.2")
  "v21Implementation"("com.google.firebase:firebase-messaging:21.1.0")
}
