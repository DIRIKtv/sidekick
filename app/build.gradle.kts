import java.util.Properties
import java.util.UUID

plugins {
    id("com.android.application")
}

// Release signing comes from keystore.properties (kept out of version control).
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

// Where opt-in problem reports go (a Sentry DSN): sentry.dsn in local.properties, which git ignores,
// or the SIDEKICK_SENTRY_DSN environment variable. Without one the feature is hidden.
val sentryDsn: String = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}.getProperty("sentry.dsn")?.trim() ?: providers.environmentVariable("SIDEKICK_SENTRY_DSN").orNull?.trim() ?: ""

val appVersionName = "1.14.0"
val appVersionCode = 11400

android {
    namespace = "com.diriktv.sidekick"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.diriktv.sidekick"
        minSdk = 23
        targetSdk = 37
        versionCode = appVersionCode
        versionName = appVersionName
        buildConfigField("String", "SENTRY_DSN", "\"$sentryDsn\"")
    }

    signingConfigs {
        create("release") {
            if (keystoreProps.isNotEmpty()) {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (keystoreProps.isNotEmpty()) signingConfigs.getByName("release")
                else signingConfigs.getByName("debug")
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            // Fake languages in the TV's language list: accented, longer English (en-XA) and right-to-left (ar-XB).
            isPseudoLocalesEnabled = true
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        // Media3 marks much of its API @UnstableApi; that's fine for an app.
        disable += "UnsafeOptInUsageError"
        // Style suggestions only: core-ktx shorthands for code that's already correct.
        disable += "UseKtx"
        // TVs are xhdpi; one well-sized copy of each picture is enough and Android scales the rest.
        disable += listOf("IconDensities", "IconMissingDensityFolder")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    val media3 = "1.11.1"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    // ☰ → Image enhancement.
    implementation("androidx.media3:media3-effect:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    // A media session: voice commands ("pause", "rewind 30 seconds"), HDMI-CEC remote keys and the TV's Now Playing card.
    implementation("androidx.media3:media3-session:$media3")

    implementation("androidx.core:core-ktx:1.19.1")
    // Installs the startup profile (src/main/baseline-prof.txt) on sideloaded installs too.
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")
    implementation("androidx.fragment:fragment-ktx:1.9.1")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    // Settings → Playback → DNS server; keep at okhttp's version.
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:5.5.1")
    implementation("io.coil-kt.coil3:coil:3.6.3")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.6.3")
    // Animated emotes in chat (Settings → Chat → Animated emotes).
    implementation("io.coil-kt.coil3:coil-gif:3.6.3")
    implementation("com.google.zxing:core:3.5.4")
    // Opt-in problem reports (data/ProblemReports.kt). Core only: no native, replay or OkHttp hooks.
    implementation("io.sentry:sentry-android-core:8.69.1")

    // Debug builds only: watches for leaked screens and views and reports them to logcat
    // (adb logcat -s LeakCanary). Never part of the release APK.
    debugImplementation("com.squareup.leakcanary:leakcanary-android:2.14")

    testImplementation("junit:junit:4.13.2")
    // The real org.json, so tests can parse Kick's JSON (android.jar only has stubs).
    testImplementation("org.json:json:20260814")
}

// The tests read the English text from the XML (see EnglishText.kt).
tasks.withType<Test>().configureEach { inputs.dir("src/main/res/values") }

// ./gradlew dist  ->  dist/Sidekick-<version>.apk, ready to sideload.
tasks.register<Copy>("dist") {
    dependsOn("assembleRelease")
    from(layout.buildDirectory.file("outputs/apk/release/app-release.apk"))
    into(rootProject.layout.projectDirectory.dir("dist"))
    rename { "Sidekick-$appVersionName.apk" }
    // Problem reports name their mapping by the id R8 wrote into the app (see ProblemReports.mappingUuid).
    val mapping = layout.buildDirectory.file("outputs/mapping/release/mapping.txt")
    val reports = sentryDsn.isNotEmpty()
    // Always runs, because release.sh needs the line printed below.
    outputs.upToDateWhen { false }
    doLast {
        val file = mapping.get().asFile
        if (!reports || !file.exists()) return@doLast
        val id = file.useLines { l -> l.firstOrNull { it.startsWith("# pg_map_id: ") } }?.substringAfter(": ")?.trim() ?: return@doLast
        println("Mapping file for this version's problem reports (scripts/release.sh uploads it):\n" +
            "  sentry debug-file proguard upload diriktv/sidekick --uuid ${UUID.nameUUIDFromBytes(id.lowercase().toByteArray())} $file")
    }
}
