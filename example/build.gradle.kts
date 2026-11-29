plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "dev.catchdev.example"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "dev.catchdev.example"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.targetSdk.get().toInt()
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        // What a customer's release build does to the SDK: R8 shrinks, optimizes and renames it
        // by the rules the library ships (catchdev/consumer-rules.pro) and no others. Signed
        // with the debug key so the smoke test (src/androidTest) can run on it. The two rule
        // files are for that test and keep nothing of the SDK: see what each one says.
        create("minified") {
            initWith(getByName("release"))
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "smoke-test-keep.pro")
            testProguardFiles("test-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }

    // The smoke test runs on the minified build. -PexampleTestBuildType=debug runs it on the
    // plain one instead, which tells a problem R8 caused from any other.
    testBuildType = providers.gradleProperty("exampleTestBuildType").getOrElse("minified")

    sourceSets {
        // A local backend is reached over plain http, which Android refuses unless the app
        // allows it. These two builds allow it to this machine only; release does not.
        for (name in listOf("debug", "minified")) {
            getByName(name) {
                manifest.srcFile("src/localBackend/AndroidManifest.xml")
                res.srcDir("src/localBackend/res")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":catchdev"))
    implementation(libs.androidx.core.ktx)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.mockwebserver)
}
