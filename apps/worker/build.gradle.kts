import org.gradle.api.attributes.java.TargetJvmVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

kotlin {
    jvmToolchain(25)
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
    implementation(project(":modules:metrics"))
    implementation(project(":modules:observability"))
    implementation(project(":modules:persistence-mariadb"))
    implementation(project(":modules:audio-codec"))
    implementation(project(":modules:audio-ffmpeg"))
    implementation(project(":modules:storage-s3"))
    implementation(project(":modules:transcription"))
    implementation(project(":modules:summarization"))
    implementation(project(":modules:webhook"))
    implementation(libs.kotlinx.coroutines)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.slf4j.api)
    runtimeOnly(libs.slf4j.simple)

    testImplementation(libs.testcontainers.mariadb)
    testImplementation(project(":modules:audio-codec"))
    testImplementation(libs.testcontainers.localstack)
    testImplementation(libs.opentelemetry.sdk)
    testImplementation(libs.opentelemetry.sdk.testing)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

application {
    mainClass = "net.kigawa.vorelis.worker.MainKt"
}

tasks.test {
    useJUnitPlatform()
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}
