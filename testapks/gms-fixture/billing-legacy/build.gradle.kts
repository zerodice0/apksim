// An app on Play Billing Library 4.1.0 or 5.2.1, a flavor each: the calls later libraries dropped (SKU details,
// purchase history, a flow from SkuDetails), and the old AIDL's own transactions, which the activity sends itself.
plugins {
  id("com.android.application")
}

android {
  namespace = "dev.apksim.gmsfixture.billing"
  compileSdk = 36
  defaultConfig {
    applicationId = "dev.apksim.gmsfixture.billing"
    minSdk = 26
    // 33: these libraries register their receivers without the export flag Android 14 asks of targetSdk 34.
    targetSdk = 33
    versionCode = 1
    versionName = "1.0"
  }
  flavorDimensions += "billing"
  productFlavors {
    create("v4") {
      dimension = "billing"
    }
    create("v5") {
      dimension = "billing"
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
  "v4Implementation"("com.android.billingclient:billing:4.1.0")
  "v5Implementation"("com.android.billingclient:billing:5.2.1")
}
