plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

group = "com.lingji.syncserver"
version = "0.1.0"

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":core"))
    implementation(libs.kotlinx.coroutines.core)
}

application {
    mainClass.set("com.lingji.syncserver.ServerMainKt")
}
