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

    // Ktor 同进程服务端（P2）
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.slf4j.simple)

    // SQLite（JDBC，显式 SQL，与 Python 版表结构一致）
    implementation(libs.sqlite.jdbc)
    implementation(libs.gson)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.kotlinx.coroutines.core)
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "skipped", "failed") }
}

application {
    mainClass.set("com.lingji.syncserver.ServerMainKt")
}
