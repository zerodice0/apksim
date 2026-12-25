// Firebase Analytics (GA4), in its own module: it reads the project from string resources, as the google-services
// plugin writes them, and resources would also initialize the main fixture's FirebaseApp.
plugins {
  id("com.android.application")
}

android {
  namespace = "dev.apksim.gmsfixture.analytics"
  compileSdk = 36
  defaultConfig {
    applicationId = "dev.apksim.gmsfixture.analytics"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }
  buildTypes {
    release {
      isMinifyEnabled = true
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
      signingConfig = signingConfigs.getByName("debug")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies {
  implementation("com.google.firebase:firebase-analytics:23.0.0")
}
