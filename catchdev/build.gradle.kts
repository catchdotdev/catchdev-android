plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
}

android {
    namespace = "dev.catchdev"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
        // targetSdk is unused by the AAR itself, but sets the androidTest APK's target so the
        // OS doesn't show the "built for an older version of Android" dialog (which steals the
        // window focus Espresso needs).
        @Suppress("DEPRECATION")
        targetSdk = libs.versions.targetSdk.get().toInt()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = false
    }

    lint {
        abortOnError = false
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    // Registers the `release` component so it can be published (sources jar included).
    publishing {
        singleVariant("release") {
            withSourcesJar()
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.mockwebserver)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.mockwebserver)
}

// Single source of truth for the version: SdkInfo.VERSION (also sent to the backend as
// `sdkVersion`). A release supplies CATCHDEV_VERSION (the git tag); local/dev uses SdkInfo.
val sdkVersion = Regex("VERSION = \"([^\"]+)\"")
    .find(file("src/main/java/dev/catchdev/SdkInfo.kt").readText())
    ?.groupValues?.get(1) ?: "0.0.0"

// Built-in maven-publish → GitHub Packages (private phase).
// Maven Central (signing + Sonatype Central Portal) is added at public launch.
publishing {
    publications {
        register<MavenPublication>("release") {
            groupId = "dev.catch"
            artifactId = "catchdev-android"
            version = System.getenv("CATCHDEV_VERSION") ?: sdkVersion

            afterEvaluate {
                from(components["release"])
            }

            pom {
                name.set("CatchDev Android")
                description.set("Shake-to-report user feedback SDK for Android, by catch.dev.")
                url.set("https://github.com/catchdotdev/catchdev-android")
                licenses {
                    license {
                        name.set("Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0")
                    }
                }
                scm {
                    url.set("https://github.com/catchdotdev/catchdev-android")
                    connection.set("scm:git:git://github.com/catchdotdev/catchdev-android.git")
                }
            }
        }
    }
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/catchdotdev/catchdev-android")
            credentials {
                username = System.getenv("GITHUB_ACTOR")
                password = System.getenv("GITHUB_TOKEN")
            }
        }
    }
}
