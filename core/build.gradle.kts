import com.android.build.gradle.tasks.ExternalNativeBuildTask
import com.github.kr328.golang.GolangBuildTask
import com.github.kr328.golang.GolangPlugin

plugins {
    kotlin("android")
    id("com.android.library")
    id("kotlinx-serialization")
    id("golang-android")
}

val golangSource = file("src/main/golang/native")
val coreGitVersion = rootProject.extra["coreGitVersion"] as String

golang {
    sourceSets {
        create("alpha") {
            tags.set(listOf("foss","with_gvisor","cmfa"))
            srcDir.set(file("src/foss/golang"))
        }
        create("meta") {
            tags.set(listOf("foss","with_gvisor","cmfa"))
            srcDir.set(file("src/foss/golang"))
        }
        all {
            fileName.set("libclash.so")
            packageName.set("cfa/native")
        }
    }
}

android {
    productFlavors {
        all {
            externalNativeBuild {
                cmake {
                    arguments("-DGO_SOURCE:STRING=${golangSource}")
                    arguments("-DGO_OUTPUT:STRING=${GolangPlugin.outputDirOf(project, null, null)}")
                    arguments("-DFLAVOR_NAME:STRING=$name")
                    arguments("-DGIT_VERSION:STRING=${coreGitVersion}")
                }
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
}

dependencies {
    implementation(project(":common"))

    implementation(libs.androidx.core)
    implementation(libs.kotlin.coroutine)
    implementation(libs.kotlin.serialization.json)
}

afterEvaluate {
    tasks.withType(GolangBuildTask::class.java).forEach {
        it.inputs.dir(golangSource)
    }
}

val abiToGoName = mapOf(
    "arm64-v8a" to "Arm64V8a",
    "armeabi-v7a" to "ArmeabiV7a",
    "x86" to "X86",
    "x86_64" to "X8664",
)

// 每个 buildCMake 任务只依赖与自身 variantName 和 ABI 匹配的 Go 编译任务，
// 避免构建单个 flavor（如 meta）时重复触发另一个 flavor（如 alpha）的 Go 内核编译
tasks.withType(ExternalNativeBuildTask::class.java).configureEach {
    if (!name.startsWith("buildCMake")) {
        return@configureEach
    }

    val matchedAbi = abiToGoName.entries.firstOrNull { (abi, _) ->
        name.contains("[$abi]")
    } ?: return@configureEach

    val cmakeTask = this
    // 延迟读取 variantName，确保 AGP 完成任务配置后再绑定对应的 Go 编译任务
    val goTaskProvider = provider {
        val capitalizedVariant = cmakeTask.variantName.replaceFirstChar { it.uppercaseChar() }
        "externalGolangBuild${capitalizedVariant}${matchedAbi.value}"
    }.flatMap { goTaskName ->
        tasks.named(goTaskName)
    }
    dependsOn(goTaskProvider)
}