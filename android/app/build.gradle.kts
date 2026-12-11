plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The phone app shows the same web page as the browser version: copy it in at build time.
val copyWeb by tasks.registering(Copy::class) {
    from(rootProject.file("..")) { include("index.html", "manifest.webmanifest", "icons/**") }
    into(layout.projectDirectory.dir("src/main/assets/www"))
}
tasks.named("preBuild") { dependsOn(copyWeb) }

android {
    namespace = "org.groupmessenger.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "org.groupmessenger.app"
        minSdk = 24
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
    }

    // A fixed key so each new version installs over the old one and keeps your data.
    signingConfigs {
        create("release") {
            storeFile = file("release.keystore")
            storePassword = "groupmessenger"
            keyAlias = "groupmessenger"
            keyPassword = "groupmessenger"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.webkit:webkit:1.11.0")
}
