plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose)
    alias(libs.plugins.javafx)
}

group = "com.lingji.desktop"
version = "0.1.1"

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":core"))
    // 进程内 v6 同步服务端（Ktor CIO），随桌面应用一起启动 / 关闭
    implementation(project(":syncServer"))
    implementation(compose.desktop.currentOs)
    implementation("org.jetbrains.compose.material3:material3:1.13.0")
    implementation(libs.kotlinx.coroutines.swing)

    // 本地数据层：SQLite（JDBC，显式 SQL，表结构对齐 Android Room 实体）
    implementation(libs.sqlite.jdbc)
    implementation(libs.gson)

    // Markdown 渲染 A 路线：commonmark + Jsoup -> AnnotatedString
    implementation(libs.commonmark)
    implementation(libs.commonmark.ext.gfm.tables)
    implementation(libs.commonmark.ext.gfm.strikethrough)
    implementation(libs.jsoup)
    implementation(libs.pdfbox)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.processResources {
    from("../../android/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png") {
        rename { "lingji.png" }
    }
    from("../../android/app/src/main/res/raw/changelog.json") {
        rename { "android-changelog.json" }
    }
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("passed", "skipped", "failed") }
}

javafx {
    version = libs.versions.javafx.get()
    modules = listOf("javafx.controls", "javafx.web", "javafx.swing")
}

compose.desktop {
    application {
        mainClass = "com.lingji.desktop.MainKt"
        nativeDistributions {
            targetFormats(org.jetbrains.compose.desktop.application.dsl.TargetFormat.Msi)
            windows { iconFile.set(project.file("lingji.ico")) }
            packageName = "Lingji"
            packageVersion = "0.1.1"
            // JavaFX 模块随包携带，供复杂 HTML 块 WebView 兜底
            modules("java.sql", "java.net.http", "jdk.unsupported", "jdk.unsupported.desktop", "jdk.localedata", "jdk.charsets", "java.management", "java.naming", "jdk.httpserver")
        }
    }
}
