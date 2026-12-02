import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
}

group = "com.lingji.core"
version = "0.1.0"

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
    sourceSets {
        main {
            // 跨仓库单一真源的 agent 共享层（纯 Kotlin/JVM），详见 shared/agent/README.md
            kotlin.srcDir("../agent/src/main/kotlin")
        }
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

dependencies {
    implementation(libs.okhttp)
    implementation(libs.gson)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.kotlinx.coroutines.core)
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
    }
}

/**
 * P0.5 硬约束：core 不得出现 Android / Hilt / Compose 依赖。
 * 扫描 src/main 的 import 与依赖坐标，命中即构建失败。
 */
val verifyCorePurity by tasks.registering {
    group = "verification"
    description = "确保 core 不依赖 android.* / dagger.* / androidx.compose.*"
    val srcDir = layout.projectDirectory.dir("src/main/kotlin")
    doLast {
        val forbidden = Regex("""^\s*import\s+(android\.|dagger\.|androidx\.compose\.)""", RegexOption.MULTILINE)
        val hits = mutableListOf<String>()
        srcDir.asFile.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            if (forbidden.containsMatchIn(text)) {
                val first = forbidden.find(text)?.value?.trim()
                hits += "${file.relativeTo(srcDir.asFile)}: $first"
            }
        }
        if (hits.isNotEmpty()) {
            throw GradleException("core 出现被禁止的依赖：\n" + hits.joinToString("\n"))
        }
    }
}

tasks.named("check") { dependsOn(verifyCorePurity) }
