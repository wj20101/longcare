plugins {
    alias(libs.plugins.android.test)
    alias(libs.plugins.androidx.baseline.profile)
}

val appCompileSdkVersion = rootProject.extra["appCompileSdkVersion"] as Int
val appCompileSdkMinorVersion = rootProject.extra["appCompileSdkMinorVersion"] as Int
val appTargetSdkVersion = rootProject.extra["appTargetSdkVersion"] as Int
val appMinSdkVersion = rootProject.extra["appMinSdkVersion"] as Int
val appJdkVersion = rootProject.extra["appJdkVersion"] as Int

android {
    namespace = "com.ytone.longcare.baselineprofile"
    compileSdk {
        version = release(appCompileSdkVersion) {
            minorApiLevel = appCompileSdkMinorVersion
        }
    }

    kotlin {
        // 根据您的 constants.gradle.kts 文件，您使用的是 Java 21
        // 这里直接设置 jvmToolchain 为 21
        jvmToolchain(appJdkVersion)
    }

    defaultConfig {
        minSdk = appMinSdkVersion
        targetSdk = appTargetSdkVersion

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.toVersion(appJdkVersion)
        targetCompatibility = JavaVersion.toVersion(appJdkVersion)
    }

    packaging {
        jniLibs {
            keepDebugSymbols +=
                setOf(
                    "**/libbenchmarkNative.so",
                    "**/libtracing_perfetto.so",
                )
        }
    }

    testOptions.managedDevices.localDevices {
        create("pixel6Api33") {
            device = "Pixel 6"
            apiLevel = 33
            systemImageSource = "aosp"
        }
    }

    targetProjectPath = ":app"
    experimentalProperties["android.experimental.self-instrumenting"] = true

//    flavorDimensions += listOf("environment")
//    productFlavors {
//        create("dev") { dimension = "environment" }
//        create("prod") { dimension = "environment" }
//    }

}

// This is the configuration block for the Baseline Profile plugin.
// You can specify to run the generators on a managed devices or connected devices.
baselineProfile {
    managedDevices.clear()
    managedDevices += "pixel6Api33"
    useConnectedDevices = false
}

dependencies {
    implementation(libs.androidx.test.ext.junit)
    implementation(libs.androidx.test.espresso.core)
    implementation(libs.androidx.uiautomator)
    implementation(libs.androidx.benchmark.macro.junit4)
}

androidComponents {
    onVariants { v ->
        v.instrumentationRunnerArguments.put("targetAppId", "com.ytone.longcare")
    }
}
