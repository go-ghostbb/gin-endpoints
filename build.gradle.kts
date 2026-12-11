import org.jetbrains.changelog.Changelog
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.changelog")
    id("org.jetbrains.intellij.platform")
}

// Read more: https://plugins.jetbrains.com/docs/intellij/tools-intellij-platform-gradle-plugin.html
dependencies {
    testImplementation(libs.junit)

    intellijPlatform {
        // 開發時可在 gradle.properties 設定 platformLocalPath 指向本機 GoLand，省去下載
        val localPath = providers.gradleProperty("platformLocalPath").orNull
        if (!localPath.isNullOrBlank()) {
            local(localPath)
        } else {
            goland(providers.gradleProperty("platformVersion"))
        }

        bundledPlugin("org.jetbrains.plugins.go")
        testFramework(TestFrameworkType.Platform)
    }
}

kotlin {
    compilerOptions {
        // 實作平台的 interface 時，不要在我們的類別裡產生「轉呼叫介面預設方法」的轉接方法。
        // 否則 Plugin Verifier 會把這些自動產生的方法當成「覆寫了平台 internal / experimental API」，
        // Marketplace 審核會因此退件（例如 Search Everywhere 的 fetchWeightedElementsWithOperationDisposable）。
        jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
    }
}

tasks.test {
    // 整合測試讀取的測試資料不在 classpath 上，要告訴 Gradle：這些檔案變了也要重跑測試
    inputs.dir("src/test/testData")
    inputs.dir("samples")
    // -PginPerfScaling=true：額外跑效能規模曲線（GinPerformanceTest.testScaling）
    systemProperty("gin.perf.scaling", providers.gradleProperty("ginPerfScaling").getOrElse("false"))
}

tasks.runIde {
    // internal mode：沙盒 IDE 有 Tools → View PSI Structure，可以看 Go PSI 樹
    jvmArgs("-Didea.is.internal=true", "-Xmx3g")
    // -PrunIdeProject=/path/to/go/project：沙盒 IDE 啟動時直接開該專案
    providers.gradleProperty("runIdeProject").orNull?.takeIf { it.isNotBlank() }?.let { args(it) }
}

intellijPlatform {
    pluginConfiguration {
        // 外掛的「What's New」：取 CHANGELOG.md 中目前版本的段落（找不到就用 Unreleased）
        changeNotes = provider {
            with(changelog) {
                renderItem(
                    (getOrNull(project.version.toString()) ?: getUnreleased())
                        .withHeader(false)
                        .withEmptySections(false),
                    Changelog.OutputType.HTML,
                )
            }
        }
        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = provider { null }
        }
    }

    // ./gradlew verifyPlugin：用 JetBrains 官方 Plugin Verifier 檢查相容性（Marketplace 審核也會跑）
    pluginVerification {
        ides {
            // 有設定本機 GoLand 就用本機的（快）；否則讓工具挑選相容範圍內的建議版本（會下載）
            val localPath = providers.gradleProperty("platformLocalPath").orNull
            if (!localPath.isNullOrBlank()) local(file(localPath)) else recommended()
        }
    }

    // ./gradlew publishPlugin：第二版之後用這個上傳；Token 在 Marketplace 個人頁面產生，放環境變數，不要寫進檔案
    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
}
