import org.gradle.api.tasks.Exec

plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "io.github.a6wjv.mobilerelapse"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "io.github.a6wjv.mobilerelapse"
        minSdk = 24
        targetSdk = 37
        versionCode = 5
        versionName = "1.3.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

tasks.register<Exec>("syncAutoloaderAssets") {
    group = "assets"
    description = "Download and stage the pinned PS5 WebKit Autoloader page and payloads."
    workingDir = rootProject.projectDir
    commandLine("python3", "tools/sync_assets.py")
}

dependencies {
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
