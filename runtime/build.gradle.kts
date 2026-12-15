plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.mo.scrcpy_plugin.runtime"
    compileSdk = 35
    ndkVersion = "26.1.10909125"

    defaultConfig {
        minSdk = 29
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                cppFlags += listOf(
                    "-std=c++17",
                    "-fvisibility=hidden",
                    "-fno-exceptions",
                    "-fno-rtti",
                    "-Wall"
                )
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures { prefab = true }

    externalNativeBuild {
        cmake {
            path = file("native/CMakeLists.txt")
        }
    }

    buildTypes {
        release { isMinifyEnabled = false }
        debug { isMinifyEnabled = false }
    }
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":core"))
    implementation(libs.shadowhook)
}

val serverRuntimeClasspath = configurations.create("serverRuntimeClasspath") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    serverRuntimeClasspath(kotlin("stdlib"))
}

val serverClassesJar = layout.buildDirectory.file("intermediates/server_classes/server-classes.jar")
val serverDexDir = layout.buildDirectory.dir("intermediates/server_dex")

tasks.register<Jar>("packageServerClasses") {
    group = "scrcpy-plugin"
    description = "Merge runtime + core + kotlin stdlib .class into one jar for d8"
    archiveFileName.set("server-classes.jar")
    destinationDirectory.set(layout.buildDirectory.dir("intermediates/server_classes"))
    dependsOn("compileReleaseKotlin", ":core:compileReleaseKotlin")
    from(layout.buildDirectory.dir("tmp/kotlin-classes/release"))
    from(project(":core").layout.buildDirectory.dir("tmp/kotlin-classes/release"))
    from(serverRuntimeClasspath.map { if (it.isDirectory) it else zipTree(it) })
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "META-INF/MANIFEST.MF")
}

tasks.register<Exec>("dexServerClasses") {
    group = "scrcpy-plugin"
    description = "Run d8 on merged server classes"
    dependsOn("packageServerClasses")
    val sdk = android.sdkDirectory
    val buildTools = android.buildToolsVersion
    val d8 = File(sdk, "build-tools/$buildTools/d8")
    val androidJar = File(sdk, "platforms/android-${android.compileSdk}/android.jar")
    inputs.file(serverClassesJar)
    outputs.dir(serverDexDir)
    doFirst {
        serverDexDir.get().asFile.deleteRecursively()
        serverDexDir.get().asFile.mkdirs()
    }
    commandLine(
        d8.absolutePath,
        "--release",
        "--min-api",
        android.defaultConfig.minSdk.toString(),
        "--lib",
        androidJar.absolutePath,
        "--output",
        serverDexDir.get().asFile.absolutePath,
        serverClassesJar.get().asFile.absolutePath,
    )
}

// scrcpy-style: jar root contains classes.dex for app_process CLASSPATH.
tasks.register<Jar>("assembleServerJar") {
    group = "scrcpy-plugin"
    description = "Dex jar for device-side app_process server"
    archiveBaseName.set("scrcpy-plugin-server")
    destinationDirectory.set(layout.buildDirectory.dir("outputs/server"))
    dependsOn("dexServerClasses")
    from(serverDexDir) { include("classes.dex") }
}
