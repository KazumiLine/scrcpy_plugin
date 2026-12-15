plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "io.mo.scrcpy_plugin.agent"
    compileSdk = 35
    defaultConfig { minSdk = 29 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":core"))
    implementation("top.canyie.pine:core:0.3.0")
}

val bootstrapClassesJar = layout.buildDirectory.file("intermediates/bootstrap_classes/bootstrap-classes.jar")
val bootstrapDexDir = layout.buildDirectory.dir("intermediates/bootstrap_dex")

val pineBootstrap = configurations.detachedConfiguration(
    dependencies.create("top.canyie.pine:core:0.3.0"),
)

val pineClassesDir = layout.buildDirectory.dir("intermediates/pine_classes")

tasks.register<Sync>("unpackPineClasses") {
    group = "scrcpy-plugin"
    dependsOn(pineBootstrap)
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    into(pineClassesDir)
    from(pineBootstrap.map { zipTree(it) })
    include("classes.jar")
}

tasks.register<Jar>("packageBootstrapClasses") {
    group = "scrcpy-plugin"
    archiveFileName.set("bootstrap-classes.jar")
    destinationDirectory.set(layout.buildDirectory.dir("intermediates/bootstrap_classes"))
    dependsOn("compileReleaseKotlin", ":core:compileReleaseKotlin", "unpackPineClasses")
    from(layout.buildDirectory.dir("tmp/kotlin-classes/release"))
    from(project(":core").layout.buildDirectory.dir("tmp/kotlin-classes/release"))
    from(pineClassesDir.map { dir -> zipTree(dir.file("classes.jar")) })
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
}

tasks.register<Exec>("dexBootstrapClasses") {
    group = "scrcpy-plugin"
    dependsOn("packageBootstrapClasses")
    val sdk = android.sdkDirectory
    val d8 = File(sdk, "build-tools/${android.buildToolsVersion}/d8")
    val androidJar = File(sdk, "platforms/android-${android.compileSdk}/android.jar")
    inputs.file(bootstrapClassesJar)
    outputs.file(layout.buildDirectory.file("outputs/bootstrap/agent-bootstrap.dex"))
    doFirst {
        bootstrapDexDir.get().asFile.deleteRecursively()
        bootstrapDexDir.get().asFile.mkdirs()
    }
    commandLine(
        d8.absolutePath,
        "--release",
        "--min-api",
        android.defaultConfig.minSdk.toString(),
        "--lib",
        androidJar.absolutePath,
        "--output",
        bootstrapDexDir.get().asFile.absolutePath,
        bootstrapClassesJar.get().asFile.absolutePath,
    )
    doLast {
        val dex = bootstrapDexDir.get().asFile.resolve("classes.dex")
        val out = layout.buildDirectory.file("outputs/bootstrap/agent-bootstrap.dex").get().asFile
        out.parentFile.mkdirs()
        dex.copyTo(out, overwrite = true)
    }
}

tasks.register("assembleBootstrapDex") {
    group = "scrcpy-plugin"
    dependsOn("dexBootstrapClasses")
}
