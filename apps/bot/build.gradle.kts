import org.gradle.api.attributes.java.TargetJvmVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

kotlin {
    jvmToolchain(25)
    // Kotlin 2.2 emits up to Java 24 bytecode. JDAVE runs on Java 25.
    compilerOptions.jvmTarget = JvmTarget.JVM_24
}

java {
    sourceCompatibility = JavaVersion.VERSION_24
    targetCompatibility = JavaVersion.VERSION_24
}

sourceSets.configureEach {
    for (classpath in listOf(compileClasspathConfigurationName, runtimeClasspathConfigurationName)) {
        configurations.named(classpath) {
            attributes.attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25)
        }
    }
}

dependencies {
    implementation(project(":modules:audio-codec"))
    implementation(project(":modules:metrics"))
    implementation(project(":modules:observability"))
    implementation(project(":modules:persistence-mariadb"))
    implementation(project(":modules:storage-local"))
    implementation(project(":modules:storage-s3"))
    implementation(libs.jda)
    implementation(libs.libdave.adapter.jda)
    implementation(libs.libdave.impl.jni)
    implementation(libs.kotlinx.coroutines)
    implementation(libs.slf4j.api)
    runtimeOnly(libs.libdave.native.x64)
    runtimeOnly(libs.slf4j.simple)

    testImplementation(libs.testcontainers.mariadb)
    testImplementation(libs.opentelemetry.sdk)
    testImplementation(libs.opentelemetry.sdk.testing)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

application {
    mainClass = "net.kigawa.vorelis.bot.MainKt"
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.test {
    useJUnitPlatform {
        excludeTags("load")
    }
}

// Recording-path load test (ADR 0024). Excluded from `test`/`build`.
// ./gradlew :apps:bot:loadTest -Pspeakers=20 -Pminutes=10 [-Pspeedup=100] [-Pheap=512m] [-Pqueue=64] [-Pasync=false]
tasks.register<Test>("loadTest") {
    description = "Runs the synthetic recording load test."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("load") }
    maxHeapSize = (findProperty("heap") as String?) ?: "512m"
    val report = layout.buildDirectory.file("reports/loadtest/result.txt").get().asFile
    systemProperty("load.speakers", (findProperty("speakers") as String?) ?: "20")
    systemProperty("load.minutes", (findProperty("minutes") as String?) ?: "10")
    systemProperty("load.speedup", (findProperty("speedup") as String?) ?: "20")
    systemProperty("load.queue", (findProperty("queue") as String?) ?: "64")
    systemProperty("load.async", (findProperty("async") as String?) ?: "true")
    systemProperty("load.report", report.absolutePath)
    doFirst { report.parentFile.mkdirs() }
    testLogging { showStandardStreams = true }
    outputs.upToDateWhen { false }
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}
