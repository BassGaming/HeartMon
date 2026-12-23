plugins { id("com.android.application") }

android {
    namespace = "heartmon.phone"
    compileSdk = 36
    defaultConfig {
        // Watch and phone must share this id and the signing key, or the Data Layer drops their messages.
        applicationId = "heartmon.app"
        minSdk = 28
        targetSdk = 35
        versionCode = providers.gradleProperty("heartmon.code").get().toInt()
        versionName = providers.gradleProperty("heartmon.name").get()
    }
    buildTypes { release { signingConfig = signingConfigs.getByName("debug") } }
    // Compressed code: a much smaller download, which matters on the watch.
    packaging.dex.useLegacyPackaging = true
    sourceSets["main"].kotlin.directories += "../shared/src"
    testOptions.unitTests {
        isIncludeAndroidResources = true
        all { t -> System.getProperty("demo")?.let { t.systemProperty("demo", it) } }
    }
}

dependencies {
    implementation("com.google.android.gms:play-services-wearable:20.0.1")
    implementation("androidx.wear:wear-remote-interactions:1.2.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
}
