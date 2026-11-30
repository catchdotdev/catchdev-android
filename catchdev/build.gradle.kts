import com.vanniktech.maven.publish.AndroidSingleVariantLibrary

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.maven.publish)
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
}

dependencies {
    // No runtime dependencies beyond the Kotlin stdlib: everything ships on the platform APIs.

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.mockwebserver)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.mockwebserver)
}

// Single source of truth for the version: SdkInfo.VERSION (also sent to the backend as
// `sdkVersion`). Changing it on main is what releases a version (.github/workflows/release.yml).
val sdkVersion = Regex("VERSION = \"([^\"]+)\"")
    .find(file("src/main/java/dev/catchdev/SdkInfo.kt").readText())
    ?.groupValues?.get(1) ?: error("VERSION not found in SdkInfo.kt")

// Maven Central through the Sonatype Central Portal. com.vanniktech.maven.publish is a
// build-only plugin (it never reaches consumers) that covers the POM, the sources and javadoc
// jars, signing, and the Portal upload; Gradle has no built-in Portal upload.
// .github/workflows/release.yml runs `publishAndReleaseToMavenCentral` once CI passes on main with
// a new SdkInfo.VERSION, and never for a pull request.
mavenPublishing {
    coordinates("dev.catch", "catchdev-android", sdkVersion)
    configure(AndroidSingleVariantLibrary(variant = "release", sourcesJar = true, publishJavadocJar = true))
    publishToMavenCentral()

    // Central rejects unsigned artifacts. CI supplies the key as Gradle properties
    // (ORG_GRADLE_PROJECT_signingInMemoryKey / ..._signingInMemoryKeyPassword); without
    // them, publishToMavenLocal still works, unsigned.
    if (providers.gradleProperty("signingInMemoryKey").isPresent) {
        signAllPublications()
    }

    // Org identity only — never a person (the POM is public and permanent).
    pom {
        name.set("CatchDev Android")
        description.set("Shake-to-report user feedback SDK for Android, by catch.dev.")
        url.set("https://catch.dev/docs/android")
        licenses {
            license {
                name.set("Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                distribution.set("repo")
            }
        }
        organization {
            name.set("catch.dev")
            url.set("https://catch.dev")
        }
        developers {
            developer {
                id.set("catch.dev")
                name.set("Catch Team")
                email.set("support@catch.dev")
                organization.set("catch.dev")
                organizationUrl.set("https://catch.dev")
            }
        }
        scm {
            url.set("https://github.com/catchdotdev/catchdev-android")
            connection.set("scm:git:https://github.com/catchdotdev/catchdev-android.git")
            developerConnection.set("scm:git:ssh://git@github.com/catchdotdev/catchdev-android.git")
        }
    }
}
