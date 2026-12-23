plugins {
    id("com.android.application")
    // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
    id("dev.flutter.flutter-gradle-plugin")
}

// Push (truly_notifications) needs this app's google-services.json, from the
// Firebase console for com.trulysuite.spamblocker in the server's
// Firebase project (the one serverws's FCM service account sends from).
// Without it the app builds and runs all the same, with no push: voicemail
// left for the Truly Suite ID # is then collected when the app opens and
// every two minutes while it is open.
// Where to find it: Firebase project "unified-hub-4ba13" (number
// 512794383163, named after the old All In One app; it is the live one;
// sign in as trevor@trevorcroft.com, the Google account that owns it),
// https://console.firebase.google.com/project/unified-hub-4ba13/settings/general
// (Project settings > General > Your apps). As of 2026-12-14 there is no
// com.trulysuite.spamblocker app in it and no google-services.json here:
// "Add app" > Android with that package, then download its
// google-services.json into android/app/ (git-ignored).
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

// Truly Suite Voicemail (the user asked, 2026-10-21): voicemail with a
// Truly Suite ID: what callers leave for the user's ID # at
// trulysuite.com/voicemail, and the links missed callers are texted (by
// Truly Suite SMS when it is the default SMS app, else one tap in the
// phone's own). Built from truly_voice_mail, truly_account, truly_profile
// and truly_notifications, which All In One is to use too.
android {
    namespace = "com.trulysuite.spamblocker"
    compileSdk = 37
    ndkVersion = flutter.ndkVersion

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // flutter_local_notifications (truly_notifications) uses Java 8+
        // time APIs on older Androids.
        isCoreLibraryDesugaringEnabled = true
    }

    defaultConfig {
        applicationId = "com.trulysuite.spamblocker"
        // Only the ABIs asked for (--target-platform), as All In One.
        val abiOf = mapOf(
            "android-arm" to "armeabi-v7a",
            "android-arm64" to "arm64-v8a",
            "android-x64" to "x86_64",
        )
        val askedAbis = (project.findProperty("target-platform") as String?)
            ?.split(",")?.mapNotNull { abiOf[it.trim()] }.orEmpty()
        if (askedAbis.isNotEmpty()) {
            ndk {
                abiFilters.clear()
                abiFilters += askedAbis
            }
        }
        // Android 7 and up, as All In One.
        minSdk = maxOf(flutter.minSdkVersion, 24)
        targetSdk = flutter.targetSdkVersion
        versionCode = flutter.versionCode
        versionName = flutter.versionName
    }

    // The Truly release key (the user asked, 2026-10-29, for Google Play, as
    // the Phone's): one keystore for every Truly app, kept outside the repo,
    // named by the user's environment (TRULY_KEYSTORE_PATH,
    // TRULY_KEYSTORE_PASSWORD, TRULY_KEY_ALIAS, TRULY_KEY_PASSWORD, which
    // defaults to the store's). Without them the release build is signed
    // with the debug key, as before, and says so. No signature permission is
    // shared with the other Truly apps (see AndroidManifest.xml), so a key
    // of its own never stops it installing beside them.
    val releaseStore = System.getenv("TRULY_KEYSTORE_PATH")
        ?.takeIf { it.isNotBlank() && file(it).exists() }
    signingConfigs {
        if (releaseStore != null) {
            create("release") {
                storeFile = file(releaseStore)
                storePassword = System.getenv("TRULY_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("TRULY_KEY_ALIAS") ?: "truly"
                keyPassword = System.getenv("TRULY_KEY_PASSWORD")
                    ?: System.getenv("TRULY_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = if (releaseStore != null) {
                signingConfigs.getByName("release")
            } else {
                // A release build never goes out on the debug key (2026-10-29:
                // eight Play bundles were, the variable unseen and this only a
                // warning): it stops. Debug builds and flutter run still go.
                gradle.taskGraph.whenReady {
                    if (allTasks.any { it.name.contains("Release") }) {
                        throw GradleException("TRULY_KEYSTORE_PATH is not set (or its file is missing): no release build on the debug key.")
                    }
                }
                signingConfigs.getByName("debug")
            }
            // No R8 shrinking: shared_preferences_android is called from
            // Dart over JNI by name, and shrinking broke it in the Home
            // Screen (2026-10-20).
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    // Auto-reply's notices (AutoReply.kt).
    implementation("androidx.core:core-ktx:1.13.1")
}

flutter {
    source = "../.."
}
