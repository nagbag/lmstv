plugins { id("org.jetbrains.kotlin.jvm") }
kotlin { jvmToolchain(17) }
dependencies {
    // Pure-Java MP3 decoder (LGPL). LMS has no mp3 -> pcm rule, so we decode MP3 ourselves.
    implementation("com.googlecode.soundlibs:jlayer:1.0.1.4") { exclude(group = "junit") }
    testImplementation(kotlin("test"))
}
tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "failed"); showStandardStreams = false; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
