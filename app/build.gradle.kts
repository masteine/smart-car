plugins {
    id("com.android.application") version "8.13.2"
    id("org.jetbrains.kotlin.android") version "2.2.0"
    id("com.google.devtools.ksp") version "2.2.0-2.0.2"
}

android {
    namespace = "ua.playauto"
    compileSdk = 36
    defaultConfig {
        applicationId = "ua.playauto"
        minSdk = 29
        targetSdk = 36
        versionCode = 13
        versionName = "0.9.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("boolean", "DEMO", "false")
        resValue("string", "app_name", "PlayAuto")
    }
    buildFeatures { buildConfig = true }
    // The Android OCR test renders the same explicitly synthetic corpus as the JVM parser test.
    sourceSets.getByName("androidTest").assets.srcDir("src/test/resources")
    buildTypes {
        getByName("debug") { applicationIdSuffix = ".debug" }
        create("demo") {
            initWith(getByName("debug"))
            matchingFallbacks += "debug"
            applicationIdSuffix = ".demo"
            buildConfigField("boolean", "DEMO", "true")
            resValue("string", "app_name", "PlayAuto Демо")
        }
    }
    for (variant in listOf("debug", "release")) {
        sourceSets.getByName(variant).java.srcDir("src/real/java")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
ksp { arg("room.schemaLocation", "$projectDir/schemas") }
dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.room:room-runtime:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")
    implementation("androidx.car.app:app:1.7.0")
    implementation("cz.adaptech.tesseract4android:tesseract4android:4.9.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
