import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.travelblock.app"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.travelblock.app"
        minSdk = 29
        targetSdk = 36
        val buildNumber = providers.gradleProperty("buildNumber").orNull?.toIntOrNull() ?: 0
        versionCode = 20000 + buildNumber
        versionName = "0.14.0"
        buildConfigField("int", "BUILD_NUMBER", buildNumber.toString())
        buildConfigField("String", "BUILD_SHA", "\"${providers.gradleProperty("buildSha").orNull ?: "local"}\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Fixed key (not a secret) so every CI-built APK is signed the same way and
    // installs as an in-place update over the previous one on the phone.
    signingConfigs {
        create("sideload") {
            storeFile = file("keystore/travelblock-sideload.jks")
            storePassword = "travelblock"
            keyAlias = "travelblock"
            keyPassword = "travelblock"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("sideload")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.runtime)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.osmdroid.android)
    ksp(libs.androidx.room.compiler)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

abstract class GenerateAirportsAssetTask : DefaultTask() {
    @get:InputFile
    abstract val sourceAirportsFile: RegularFileProperty

    @get:OutputFile
    abstract val outputAssetFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val input = sourceAirportsFile.get().asFile
        val output = outputAssetFile.get().asFile
        @Suppress("UNCHECKED_CAST")
        val rawMap = JsonSlurper().parse(input) as Map<String, Any?>
        val filtered = LinkedHashMap<String, Map<String, Any?>>()
        val seenCodes = HashSet<String>()

        for ((rawKey, rawValue) in rawMap) {
            val entry = rawValue as? Map<*, *> ?: continue
            val code = rawKey.uppercase()
            if (code.isBlank() || !seenCodes.add(code)) continue

            val name = entry["name"]?.toString() ?: continue
            val icao = entry["icao"]?.toString()?.trim()?.uppercase().orEmpty()
            val iata = entry["iata"]?.toString()?.trim()?.uppercase().orEmpty()
            if (icao.isBlank() || iata.isBlank()) continue

            val lat = (entry["lat"] as? Number)?.toDouble() ?: entry["lat"]?.toString()?.toDoubleOrNull() ?: continue
            val lon = (entry["lon"] as? Number)?.toDouble() ?: entry["lon"]?.toString()?.toDoubleOrNull() ?: continue
            if (!lat.isFinite() || !lon.isFinite() || lat !in -90.0..90.0 || lon !in -180.0..180.0) continue

            val compact = LinkedHashMap<String, Any?>(9)
            compact["icao"] = icao
            compact["iata"] = iata
            compact["name"] = name
            val city = entry["city"]?.toString().orEmpty()
            if (city.isNotEmpty()) compact["city"] = city
            val state = entry["state"]?.toString()?.takeIf { it.isNotBlank() }
            if (state != null) compact["state"] = state
            val country = entry["country"]?.toString().orEmpty()
            if (country.isNotEmpty()) compact["country"] = country
            val elevation = (entry["elevation"] as? Number)?.toInt() ?: entry["elevation"]?.toString()?.toIntOrNull()
            if (elevation != null) compact["elevation"] = elevation
            compact["lat"] = lat
            compact["lon"] = lon

            filtered[code] = compact
        }

        output.parentFile?.mkdirs()
        output.writeText(JsonOutput.toJson(filtered), Charsets.UTF_8)
        logger.lifecycle("Generated ${output.path} with ${filtered.size} usable airports (${output.length()} bytes).")
    }
}

tasks.register<GenerateAirportsAssetTask>("generateAirportsAsset") {
    group = "assets"
    description = "Pre-filters data/airports.json into a minified app/src/main/assets/airports.json with only routable airports."
    sourceAirportsFile.set(rootProject.layout.projectDirectory.file("data/airports.json"))
    outputAssetFile.set(layout.projectDirectory.file("src/main/assets/airports.json"))
}

