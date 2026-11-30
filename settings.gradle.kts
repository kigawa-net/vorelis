plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "vorelis"
include(":apps:bot")
include(":apps:spike-bot")
include(":apps:worker")
include(":modules:audio-codec")
include(":modules:audio-ffmpeg")
include(":modules:persistence-mariadb")
include(":modules:metrics")
include(":modules:observability")
include(":modules:storage-api")
include(":modules:storage-local")
include(":modules:storage-s3")
include(":modules:authentication")
include(":modules:transcription")
include(":modules:summarization")
include(":modules:webhook")
include(":apps:api")
include(":apps:mcp")
