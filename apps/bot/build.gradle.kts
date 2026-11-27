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
    implementation(project(":modules:persistence-mariadb"))
    implementation(project(":modules:storage-local"))
    implementation(libs.jda)
    implementation(libs.jdave.api)
    implementation(libs.kotlinx.coroutines)
    implementation(libs.slf4j.api)
    runtimeOnly(libs.jdave.native)
    runtimeOnly(libs.slf4j.simple)

    testImplementation(libs.testcontainers.mariadb)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

application {
    mainClass = "net.kigawa.vorelis.bot.MainKt"
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

tasks.test {
    useJUnitPlatform()
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}
