plugins { id("com.android.application") }

android {
    namespace = "heartmon.wear"
    compileSdk = 36
    defaultConfig {
        // Watch and phone must share this id and the signing key, or the Data Layer drops their messages.
        applicationId = "heartmon.app"
        minSdk = 33
        targetSdk = 35
        versionCode = providers.gradleProperty("heartmon.code").get().toInt()
        versionName = providers.gradleProperty("heartmon.name").get()
    }
    buildTypes { release { signingConfig = signingConfigs.getByName("debug") } }
    // Compressed code: a much smaller download, which matters on the watch.
    packaging.dex.useLegacyPackaging = true
    sourceSets["main"].kotlin.directories += "../shared/src"
}

dependencies {
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    implementation("androidx.health:health-services-client:1.1.0")
    implementation("com.google.guava:listenablefuture:1.0")
    implementation("androidx.wear:wear-ongoing:1.1.1")
    implementation("androidx.core:core-ktx:1.16.0")
}
