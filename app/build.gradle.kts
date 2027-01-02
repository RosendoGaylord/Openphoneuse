import java.util.Properties
import java.security.MessageDigest
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.aboutlibraries)
}

android {
    namespace = "com.phoneuse"
    compileSdk = 37

    defaultConfig {
        applicationId = "ai.luimas.assistant"
        minSdk = 30
        targetSdk = 36
        versionCode = 11
        versionName = "0.1.0-voice"
    }

    // The release key stays outside the repository: in ~/.openphoneuse/keystore.properties on the maintainer's
    // machine, or in RELEASE_* environment variables in the release workflow. A build without either stays unsigned.
    val releaseKeys = Properties().apply {
        val file = File(System.getProperty("user.home"), ".openphoneuse/keystore.properties")
        if (file.isFile) file.inputStream().use { load(it) }
        mapOf(
            "storeFile" to "RELEASE_STORE_FILE",
            "storePassword" to "RELEASE_STORE_PASSWORD",
            "keyAlias" to "RELEASE_KEY_ALIAS",
            "keyPassword" to "RELEASE_KEY_PASSWORD",
        ).forEach { (key, env) -> System.getenv(env)?.takeIf { it.isNotEmpty() }?.let { setProperty(key, it) } }
    }
    signingConfigs {
        if (releaseKeys.isNotEmpty()) create("release") {
            storeFile = file(releaseKeys.getProperty("storeFile"))
            storePassword = releaseKeys.getProperty("storePassword")
            keyAlias = releaseKeys.getProperty("keyAlias")
            keyPassword = releaseKeys.getProperty("keyPassword")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // User-facing text follows the device language (i18n/Lang); tests pin it to Korean.
        unitTests.all {
            it.systemProperty("user.language", "ko")
            it.systemProperty("user.country", "KR")
        }
    }
    // Compressed dex keeps the download small enough to attach to an email (about 75MB uncompressed).
    packaging {
        dex { useLegacyPackaging = true }
        // Keep base APK lean: liblitertlm_jni.so is downloaded dynamically & SHA-256-verified by LocalModelManager.
        jniLibs { excludes += "**/liblitertlm_jni.so" }
    }
    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }
}

// Pin the native runtime; no model is bundled in the APK. Cache outside app/build so clean is safe.
val sherpaAar = rootProject.layout.projectDirectory.file(".gradle/voice-runtime/sherpa-onnx-2.0.4.aar")
val sherpaDigest = "1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc"
fun runtimeDigest(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
val prepareKokoroRuntime = tasks.register("prepareKokoroRuntime") {
    outputs.file(sherpaAar)
    outputs.upToDateWhen { sherpaAar.asFile.isFile && runtimeDigest(sherpaAar.asFile) == sherpaDigest }
    doLast {
        val output = sherpaAar.asFile
        if (output.isFile && runtimeDigest(output) == sherpaDigest) return@doLast
        output.parentFile.mkdirs()
        val temporary = File(output.parentFile, output.name + ".part")
        try {
            val connection = URI.create("https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar").toURL().openConnection()
            connection.connectTimeout = 30_000
            connection.readTimeout = 60_000
            connection.getInputStream().use { input ->
                temporary.outputStream().use { dest -> input.copyTo(dest) }
            }
            check(temporary.length() == 58117176L && runtimeDigest(temporary) == sherpaDigest) {
                "Kokoro runtime checksum mismatch"
            }
            Files.move(temporary.toPath(), output.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temporary.delete()
        }
    }
}

dependencies {
    implementation(files(sherpaAar).builtBy(prepareKokoroRuntime))
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.text.google.fonts)
    implementation(libs.activity.compose)
    implementation(libs.fragment) // A library brings 1.1.0, too old for registerForActivityResult (release lint).
    implementation(libs.coroutines.android)
    implementation(libs.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.datastore.preferences)
    implementation(libs.lifecycle.runtime)
    implementation(libs.lifecycle.service)
    implementation(libs.savedstate)
    implementation(libs.exifinterface)
    implementation(libs.osmdroid)
    implementation(libs.window)
    // Place routines: geofences (Galaxy phones have Play services; without them place routines are off).
    implementation(libs.play.services.location)
    // Home-screen widgets (widget/): Glance, and WorkManager for the Today brief's background refresh.
    implementation(libs.glance.appwidget)
    implementation(libs.glance.material3)
    implementation(libs.work.runtime)
    // Claude (Anthropic API key). Its Jackson Kotlin module needs kotlin-reflect at the compiler's version.
    implementation(libs.anthropic.java)
    implementation(libs.kotlin.reflect)
    // Optional Shizuku IPC backend (non-root ADB shell; app continues working without Shizuku).
    implementation(libs.shizuku.api)
    implementation(libs.shizuku.provider)
    // On-device offline ML Kit OCR (Latin + Devanagari) & Subject Segmentation.
    implementation(libs.mlkit.ocr.latin)
    implementation(libs.mlkit.ocr.devanagari)
    implementation(libs.mlkit.subject.segment)
    // On-device LiteRT-LM (native .so excluded above & downloaded on demand with SHA-256 pin).
    implementation(libs.litertlm.android)

    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    // Runs the chat.db schema and its FTS queries on real SQLite in JVM tests.
    testImplementation(libs.sqlite.jdbc)
}
