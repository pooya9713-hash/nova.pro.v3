plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlinOptions {
    jvmTarget = "17"
}
namespace = "com.nova.care"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.nova.care"
        minSdk = 26
        targetSdk = 28
        versionCode = 2
        versionName = "2.0"
    }
}
dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.core:core-ktx:1.15.0")
}
