import org.gradle.api.attributes.java.TargetJvmVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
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
    configurations.named(compileClasspathConfigurationName) {
        // SDK 0.16.0 has Kotlin 2.2 metadata but brings in a Kotlin 2.4 runtime.
        // Compile our sources against the workspace stdlib and keep the SDK's runtime version.
        resolutionStrategy.force("org.jetbrains.kotlin:kotlin-stdlib:${libs.versions.kotlin.get()}")
    }
}

dependencies {
    implementation(project(":modules:persistence-mariadb"))
    implementation(project(":modules:storage-api"))
    implementation(project(":modules:storage-s3"))
    implementation(libs.mcp.sdk)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines)
    implementation(libs.slf4j.api)
    runtimeOnly(libs.slf4j.simple)

    testImplementation(libs.testcontainers.mariadb)
    testImplementation(libs.testcontainers.localstack)
    testImplementation(libs.aws.sdk.s3)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

application {
    applicationName = "vorelis-mcp"
    mainClass = "net.kigawa.vorelis.mcp.MainKt"
}

tasks.test {
    useJUnitPlatform()
    systemProperty("vorelis.mcp.testClasspath", sourceSets.test.get().runtimeClasspath.asPath)
}
