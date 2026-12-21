@file:Suppress("UNUSED_VARIABLE")

import com.android.build.gradle.AppExtension
import com.android.build.gradle.BaseExtension
import java.net.URL
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.*

buildscript {
    repositories {
        mavenCentral()
        google()
        maven("https://raw.githubusercontent.com/MetaCubeX/maven-backup/main/releases")
    }
    dependencies {
        classpath(libs.build.android)
        classpath(libs.build.kotlin.common)
        classpath(libs.build.kotlin.compose)
        classpath(libs.build.kotlin.serialization)
        classpath(libs.build.ksp)
        classpath(libs.build.golang)
    }
}

// 在根工程统一解析内核版本（格式：${branch}_${commit7}_${yyMMdd}），供 app BuildConfig 与 core CMake 共用
val coreGitVersion: String = run {
    val coreSubmoduleDir = rootProject.file("core/src/foss/golang/clash")
    if (!coreSubmoduleDir.isDirectory) {
        return@run "unknown"
    }

    val commitHash = runCatching {
        providers.exec {
            workingDir = coreSubmoduleDir
            commandLine("git", "log", "-1", "--format=%H")
            isIgnoreExitValue = true
        }.standardOutput.asText.get()
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?.take(7)
    }.getOrNull().orEmpty()

    if (commitHash.isEmpty()) {
        return@run "unknown"
    }

    val branchLines = runCatching {
        providers.exec {
            workingDir = coreSubmoduleDir
            commandLine("git", "branch", "-r", "--contains", commitHash)
            isIgnoreExitValue = true
        }.standardOutput.asText.get()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }.getOrDefault(emptyList())

    // 优先取首个具体远程分支（跳过 HEAD 指针行）；若仅有指针行则提取其指向的目标分支
    val rawBranch = branchLines.firstOrNull { !it.contains("->") }
        ?: branchLines.firstOrNull()?.substringAfter("->")?.trim()
    val branchName = rawBranch
        ?.removePrefix("origin/")
        ?.replace(Regex("\\s+"), "")
        .orEmpty()

    val compileDate = LocalDate.now().format(DateTimeFormatter.ofPattern("yyMMdd"))
    val rawVersion = if (branchName.isNotEmpty()) {
        "${branchName}_${commitHash}_${compileDate}"
    } else {
        "${commitHash}_${compileDate}"
    }
    rawVersion.replace(Regex("\\s+"), "")
}
extra["coreGitVersion"] = coreGitVersion

subprojects {
    repositories {
        mavenCentral()
        google()
        maven("https://raw.githubusercontent.com/MetaCubeX/maven-backup/main/releases")
    }

    val isApp = name == "app"

    fun queryConfigProperty(key: String): Any? {
        val localProperties = Properties()
        val localPropertiesFile = rootProject.file("local.properties")
        if (localPropertiesFile.exists()) {
            localPropertiesFile.inputStream().use { localProperties.load(it) }
        } else {
            return null
        }
        return localProperties.getProperty(key)
    }

    // 优先读取命令行 -PtargetAbi；未显式传入时回退读取 local.properties 中的 target.abi
    val targetAbiProperty = if (rootProject.hasProperty("targetAbi")) {
        (rootProject.findProperty("targetAbi") as? String)?.trim().orEmpty()
    } else {
        (queryConfigProperty("target.abi") as? String)?.trim().orEmpty()
    }
    val enabledAbis = if (targetAbiProperty.isNotEmpty()) {
        targetAbiProperty.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    } else {
        listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
    }
    val isSingleAbiBuild = targetAbiProperty.isNotEmpty()

    apply(plugin = if (isApp) "com.android.application" else "com.android.library")

    extensions.configure<BaseExtension> {
        // 仅 app 模块使用 BuildConfig，避免库模块生成无意义的 BuildConfig 类
        buildFeatures.buildConfig = isApp
        defaultConfig {
            if (isApp) {
                val customApplicationId = queryConfigProperty("custom.application.id") as? String?
                applicationId = customApplicationId.takeIf { it?.isNotBlank() == true } ?: "com.github.wangbo96.clash"
                buildConfigField(
                    "String",
                    "UPDATE_MANIFEST_URL",
                    "\"https://github.com/wangbo-96/ClashMetaLiquidForAndroid/releases/latest/download/update.json\""
                )
                // 编译期注入内核展示版本号，供“关于”弹窗直接读取，避免主进程误触 Bridge 加载内核库
                val coreDisplayVersion = coreGitVersion
                    .replace("_", "-")
                    .replace("\\", "\\\\")
                    .replace("\"", "\\\"")
                buildConfigField(
                    "String",
                    "CORE_VERSION",
                    "\"$coreDisplayVersion\""
                )
            }

            project.name.let { name ->
                namespace = if (name == "app") "com.github.kr328.clash"
                else "com.github.kr328.clash.$name"
            }

            minSdk = 24
            targetSdk = 35

            versionName = "2.11.38.11"
            versionCode = 211049

            if (isApp) {
                resValue("string", "release_name", "v$versionName")
                resValue("integer", "release_code", "$versionCode")
            }

            // AGP 在 app 模块关闭 universalApk 时禁止同时设置 ndk.abiFilters 与 splits.abi；
            // 单架构构建时 app 交由 splits.abi 过滤，library（如 core）保留 ndk.abiFilters
            if (!isApp || !isSingleAbiBuild) {
                ndk {
                    abiFilters += enabledAbis
                }
            }

            externalNativeBuild {
                cmake {
                    abiFilters(*enabledAbis.toTypedArray())
                }
            }

            if (!isApp) {
                consumerProguardFiles("consumer-rules.pro")
            } else {
                setProperty("archivesBaseName", "cmfa-$versionName")
            }
        }

        ndkVersion = "29.0.14206865"

        compileSdkVersion(defaultConfig.targetSdk!!)

        if (isApp) {
            packagingOptions {
                resources {
                    excludes.add("DebugProbesKt.bin")
                }
            }
        }

        productFlavors {
            flavorDimensions("feature")

            val removeSuffix = (queryConfigProperty("remove.suffix") as? String)?.toBoolean() == true

            create("alpha") {
                isDefault = true
                dimension = flavorDimensionList[0]
                if (!removeSuffix) {
                    versionNameSuffix = ".Alpha"
                }


                if (isApp) {
                    buildConfigField("boolean", "PREMIUM", "Boolean.parseBoolean(\"false\")")
                }

                resValue("string", "launch_name", "@string/launch_name_alpha")
                resValue("string", "application_name", "@string/application_name_alpha")

                if (isApp && !removeSuffix) {
                    applicationIdSuffix = ".alpha"
                }
            }

            create("meta") {

                dimension = flavorDimensionList[0]
                if (!removeSuffix) {
                    versionNameSuffix = ".Meta"
                }

                if (isApp) {
                    buildConfigField("boolean", "PREMIUM", "Boolean.parseBoolean(\"false\")")
                }

                resValue("string", "launch_name", "@string/launch_name_meta")
                resValue("string", "application_name", "@string/application_name_meta")

                if (isApp && !removeSuffix) {
                    applicationIdSuffix = ".meta"
                }
            }
        }

        sourceSets {
            getByName("meta") {
                java.srcDirs("src/foss/java")
            }
            getByName("alpha") {
                java.srcDirs("src/foss/java")
            }
        }

        signingConfigs {
            val keystore = rootProject.file("signing.properties")
            if (keystore.exists()) {
                create("release") {
                    val prop = Properties().apply {
                        keystore.inputStream().use(this::load)
                    }

                    // 优先读取 signing.properties 指定的独立签名文件，避免改动仓库内已跟踪的 release.keystore
                    val keystoreFileName = prop.getProperty("keystore.file")
                        ?.takeIf { it.isNotBlank() }
                        ?: "release.keystore"

                    storeFile = rootProject.file(keystoreFileName)
                    storePassword = prop.getProperty("keystore.password")!!
                    keyAlias = prop.getProperty("key.alias")!!
                    keyPassword = prop.getProperty("key.password")!!
                }
            }
        }

        buildTypes {
            named("release") {
                isMinifyEnabled = isApp
                isShrinkResources = isApp
                signingConfig = signingConfigs.findByName("release") ?: signingConfigs["debug"]
                proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-rules.pro"
                )
            }
            named("debug") {
                versionNameSuffix = ".debug"
            }
        }

        // 仅在 design 与 app 模块启用 Jetpack Compose，已彻底移除 DataBinding 与 kapt
        buildFeatures.apply {
            val isUiModule = name == "design" || name == "app"
            compose = isUiModule
        }

        if (isApp) {
            this as AppExtension

            splits {
                abi {
                    isEnable = true
                    isUniversalApk = !isSingleAbiBuild
                    reset()
                    include(*enabledAbis.toTypedArray())
                }
            }
        }

        compileOptions {
            sourceCompatibility = JavaVersion.VERSION_21
            targetCompatibility = JavaVersion.VERSION_21
        }
    }
}

task("clean", type = Delete::class) {
    delete(rootProject.buildDir)
}

tasks.wrapper {
    distributionType = Wrapper.DistributionType.ALL

    doLast {
        val sha256 = URL("$distributionUrl.sha256").openStream()
            .use { it.reader().readText().trim() }

        file("gradle/wrapper/gradle-wrapper.properties")
            .appendText("distributionSha256Sum=$sha256")
    }
}