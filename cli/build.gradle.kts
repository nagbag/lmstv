plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}
kotlin { jvmToolchain(17) }
dependencies { implementation(project(":slimproto")) }
application { mainClass.set("lmstv.cli.MainKt") }
