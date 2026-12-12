plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Upstream data files are taken straight from the fork's root directory so
// there is a single source of truth for config defaults, locales and the IP
// attribution database.
val upstreamAssetsDir = layout.buildDirectory.dir("generated/upstreamAssets")

android {
    namespace = "com.iptvapi.android"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.iptvapi.android"
        // Pure Kotlin/Java app: no native code, so one APK covers
        // armeabi-v7a, arm64-v8a, x86 and x86_64 alike.
        minSdk = 21
        targetSdk = 34
        versionCode = 3100
        versionName = "3.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        // App level tests run the real Android framework on the JVM (Robolectric).
        unitTests.isIncludeAndroidResources = true
        // Robolectric fetches the Android runtime jar at test time; take it from the same mirror as the other dependencies.
        unitTests.all { it.systemProperty("robolectric.dependency.repo.url", "https://maven.aliyun.com/repository/central") }
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/*.kotlin_module",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
            "META-INF/DEPENDENCIES",
            "META-INF/AL2.0",
            "META-INF/LGPL2.1"
        )
    }

    sourceSets.getByName("main").assets.srcDir(upstreamAssetsDir)
}

val syncUpstreamAssets by tasks.registering(Copy::class) {
    from("../../config") { into("config") }
    from("../../locales") { into("locales") }
    from("../../utils/ip_checker/data/qqwry.ipdb") { into("ipdb") }
    from("../../version.json")
    into(upstreamAssetsDir)
}

tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(syncUpstreamAssets)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.robolectric:robolectric:4.12.2")
}

tasks.withType<Test>().configureEach {
    // The Android runtime used by Robolectric needs more than the default heap.
    maxHeapSize = "3g"
}
