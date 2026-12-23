// The fixture's location calls with client libraries from before 21.1, which send other transaction codes and parcels,
// and the GoogleApiClient form of the API. A flavor per library: 19.0.1 sends the oldest codes, 20.0.0 and 21.0.1 read
// with the callback-only ones, and 21.0.1 alone requests updates as 21.1 does.
plugins {
  id("com.android.application")
}

android {
  namespace = "dev.apksim.gmsfixture.legacy"
  compileSdk = 36
  defaultConfig {
    applicationId = "dev.apksim.gmsfixture.legacy"
    minSdk = 26
    targetSdk = 36
    versionCode = 1
    versionName = "1.0"
  }
  buildFeatures {
    buildConfig = true
  }
  flavorDimensions += "location"
  productFlavors {
    // LAST_ON_MAIN: 21.0.1's GoogleApiClient getLastLocation() waits for a listener of its own on the main thread.
    create("v19") {
      dimension = "location"
      buildConfigField("boolean", "LAST_ON_MAIN", "true")
    }
    create("v20") {
      dimension = "location"
      buildConfigField("boolean", "LAST_ON_MAIN", "true")
    }
    create("v21") {
      dimension = "location"
      buildConfigField("boolean", "LAST_ON_MAIN", "false")
    }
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
  "v19Implementation"("com.google.android.gms:play-services-location:19.0.1")
  "v20Implementation"("com.google.android.gms:play-services-location:20.0.0")
  "v21Implementation"("com.google.android.gms:play-services-location:21.0.1")
}
