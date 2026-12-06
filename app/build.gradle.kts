import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 内置开源模型：Qwen2.5-0.5B-Instruct Q4_K_M GGUF（官方 Qwen 仓库）。
// 构建时由 downloadModel 任务下载并校验 sha256 后放入 assets，模型随 APK 一起交付，
// 用户不需要再单独下载模型包。sha256/size 来自 Hugging Face 文件指针（Xet/LFS oid）。
val modelFileName = "qwen2.5-0.5b-instruct-q4_k_m.gguf"
val modelSha256 = "74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db"
val modelSizeBytes = 491400032L
val modelUrl =
    "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/$modelFileName"
val modelAssetsDir = layout.buildDirectory.dir("generated/modelAssets")

fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(1024 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

fun downloadFollowingRedirects(url: String, dest: File) {
    var current = url
    repeat(10) {
        val conn = URL(current).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 30_000
        conn.readTimeout = 300_000
        conn.setRequestProperty("User-Agent", "automation-apk-build/5.7.0")
        val code = conn.responseCode
        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
            val location = conn.getHeaderField("Location")
                ?: throw org.gradle.api.GradleException("模型下载重定向缺少 Location：$current")
            current = URL(URL(current), location).toString()
            conn.disconnect()
            return@repeat
        }
        if (code != 200) {
            throw org.gradle.api.GradleException("模型下载失败：HTTP $code $current")
        }
        conn.inputStream.use { input ->
            dest.outputStream().use { output -> input.copyTo(output, 1024 * 1024) }
        }
        return
    }
    throw org.gradle.api.GradleException("模型下载失败：重定向过多 $url")
}

val downloadModel by tasks.registering {
    description = "Download and verify the built-in Qwen GGUF model into generated assets"
    val outFile = modelAssetsDir.map { it.file("models/$modelFileName") }
    outputs.file(outFile)
    doLast {
        val target = outFile.get().asFile
        target.parentFile.mkdirs()
        if (target.exists() && target.length() == modelSizeBytes && sha256Of(target) == modelSha256) {
            logger.lifecycle("内置模型已存在且校验通过：${target.absolutePath}")
            return@doLast
        }
        // 本地构建可通过 MODEL_LOCAL_FILE 指向已下载并校验过的模型缓存，避免重复下载；
        // 未设置时仍从官方仓库下载。两种路径都必须通过 size+sha256 校验。
        val localModel = System.getenv("MODEL_LOCAL_FILE")?.let { File(it) }
        if (localModel != null && localModel.exists() &&
            localModel.length() == modelSizeBytes && sha256Of(localModel) == modelSha256
        ) {
            localModel.copyTo(target, overwrite = true)
            logger.lifecycle(
                "内置模型下载并校验通过（本地缓存复制）：size=$modelSizeBytes sha256=$modelSha256 ${localModel.absolutePath}"
            )
            return@doLast
        }
        val tmp = File(target.parentFile, "$modelFileName.tmp")
        if (tmp.exists()) tmp.delete()
        logger.lifecycle("正在下载内置模型：$modelUrl")
        downloadFollowingRedirects(modelUrl, tmp)
        val actualSize = tmp.length()
        val actualSha = sha256Of(tmp)
        if (actualSize != modelSizeBytes || actualSha != modelSha256) {
            tmp.delete()
            throw org.gradle.api.GradleException(
                "模型校验失败：期望 size=$modelSizeBytes sha256=$modelSha256，实际 size=$actualSize sha256=$actualSha"
            )
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        logger.lifecycle("内置模型下载并校验通过：size=$actualSize sha256=$actualSha")
    }
}

// Test-only emulator variant: -PexcludeModelAsset=true builds without the model asset
// (release builds never set this property and are unchanged).
val excludeModelAsset = providers.gradleProperty("excludeModelAsset").orNull == "true"
if (!excludeModelAsset) {
    tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }
        .configureEach { dependsOn(downloadModel) }
    tasks.named("preBuild").configure { dependsOn(downloadModel) }
}

android {
    namespace = "com.automation.work"
    compileSdk = 34
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "com.automation.work"
        minSdk = 26
        targetSdk = 34
        versionCode = 52
        versionName = "5.7.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                arguments += "-DCMAKE_BUILD_TYPE=Release"
                arguments += "-DBUILD_SHARED_LIBS=ON"
                arguments += "-DLLAMA_BUILD_COMMON=OFF"
                arguments += "-DLLAMA_BUILD_TESTS=OFF"
                arguments += "-DLLAMA_BUILD_EXAMPLES=OFF"
                arguments += "-DLLAMA_BUILD_TOOLS=OFF"
                arguments += "-DLLAMA_BUILD_SERVER=OFF"
                arguments += "-DLLAMA_OPENSSL=OFF"
                arguments += "-DGGML_NATIVE=OFF"
                arguments += "-DGGML_BACKEND_DL=ON"
                arguments += "-DGGML_CPU_ALL_VARIANTS=ON"
                arguments += "-DGGML_LLAMAFILE=OFF"
                arguments += "-DGGML_OPENMP=OFF"
            }
        }

        buildConfigField("String", "MODEL_FILE_NAME", "\"$modelFileName\"")
        buildConfigField("String", "MODEL_SHA256", "\"$modelSha256\"")
        buildConfigField("long", "MODEL_SIZE_BYTES", "${modelSizeBytes}L")
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    sourceSets {
        getByName("main") {
            if (!excludeModelAsset) {
                assets.srcDir(modelAssetsDir.get().asFile)
            }
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    androidResources {
        noCompress += listOf("gguf")
    }

    // 固定签名：用同一把签名钥匙签每一个 Release 包。
    // 钥匙文件和密码存在 GitHub Secrets 里，不进仓库、不进代码：
    // ANDROID_KEYSTORE_BASE64、KEYSTORE_PASSWORD、KEY_ALIAS、KEY_PASSWORD。
    // 本地没有这些环境变量时，release 构建不设签名（不影响 debug 开发）。
    signingConfigs {
        create("release") {
            val keystoreFile = System.getenv("KEYSTORE_FILE")
            if (!keystoreFile.isNullOrBlank()) {
                storeFile = file(keystoreFile)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (!System.getenv("KEYSTORE_FILE").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.ui:ui:1.7.2")
    implementation("androidx.compose.ui:ui-tooling-preview:1.7.2")
    implementation("androidx.compose.material3:material3:1.3.0")
    debugImplementation("androidx.compose.ui:ui-tooling:1.7.2")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
}
