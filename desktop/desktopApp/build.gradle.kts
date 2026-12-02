plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose)
    alias(libs.plugins.javafx)
}

group = "com.lingji.desktop"
version = "0.1.0"

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":core"))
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
            packageName = "Lingji"
            packageVersion = "0.1.0"
            // JavaFX 模块随包携带，供复杂 HTML 块 WebView 兜底
            modules("java.sql", "jdk.unsupported")
        }
    }
}
