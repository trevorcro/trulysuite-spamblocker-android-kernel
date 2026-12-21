// Calls and texts through the phone (TrulyTelephonyPlugin.kt; the user asked,
// 2026-10-21). Laid out as share_plus 13 is: AGP 9 builds Kotlin itself
// unless the app opts out with android.builtInKotlin=false, as the Flutter
// template (and All In One) does.
group = "org.unifiedhub.truly_telephony"
version = "1.0"

buildscript {
    val kotlinVersion = "2.2.0"

    repositories {
        google()
        mavenCentral()
    }

    dependencies {
        classpath("com.android.tools.build:gradle:8.12.1")
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:$kotlinVersion")
    }
}

allprojects {
    repositories {
        google()
        mavenCentral()
    }
}

plugins {
    id("com.android.library")
}

val agpMajor = com.android.Version.ANDROID_GRADLE_PLUGIN_VERSION.substringBefore('.').toInt()

val builtInKotlinEnabled =
    agpMajor >= 9 &&
        (providers.gradleProperty("android.builtInKotlin").orNull?.toBoolean() ?: true)

if (!builtInKotlinEnabled) {
    apply(plugin = "org.jetbrains.kotlin.android")
}

project.extensions.configure(org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension::class.java) {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

android {
    namespace = "org.unifiedhub.truly_telephony"
    // As All In One (client/android/app/build.gradle.kts).
    compileSdk = 37

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        minSdk = 24
    }

    lint {
        disable.add("InvalidPackage")
    }

    dependencies {
        // Badges, Looking, SeenNotifications (truly_unseen_notifications).
        implementation(project(":truly_unseen_notifications"))
        // TrulySmsRequest: a reply asked of our default SMS app (TimedRules.kt
        // ReplyTexts, 2026-12-18), as truly_hide_block does.
        implementation(project(":truly_sms_request"))
        // TrulySharedStore: each person's rules, one set for every Truly app
        // on the phone, read and (a ban lifted by its unblock word) written
        // here (PersonRulesShared.kt, 2026-12-21).
        implementation(project(":truly_shared_store"))
        // ContextCompat, ActivityCompat, NotificationCompat, FileProvider (MMS files).
        implementation("androidx.core:core:1.13.1")
        implementation("androidx.annotation:annotation:1.9.1")
        // Smart replies for a text (SmartReplies.kt): ML Kit, on the phone,
        // its model inside the app (about 10 MB).
        implementation("com.google.mlkit:smart-reply:17.0.4")
    }
}
