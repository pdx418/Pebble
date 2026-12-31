import org.gradle.api.GradleException
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.isFile) {
        keystorePropertiesFile.inputStream().use(::load)
    }
}

// Keep a single tracked copy of each notice. Package only the named public files.
val legalAssets = layout.buildDirectory.dir("generated/pebbleLegal")
val prepareLegalAssets = tasks.register<Sync>("prepareLegalAssets") {
    from(rootProject.file("LICENSE"), rootProject.file("THIRD_PARTY_NOTICES.md"))
    from(rootProject.file("licenses")) {
        include("Apache-2.0.txt", "Gradle-NOTICE.txt")
        into("licenses")
    }
    into(legalAssets)
}

android {
    sourceSets.getByName("main").assets.srcDir(legalAssets)
    namespace = "com.quietledger.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.quietledger.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 23
        versionName = "1.3.2"
    }

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.isFile) {
                val storePath = keystoreProperties.getProperty("storeFile")?.trim().orEmpty()
                if (storePath.isNotEmpty()) {
                    storeFile = rootProject.file(storePath)
                }
                storePassword = keystoreProperties.getProperty("storePassword")?.trim()
                keyAlias = keystoreProperties.getProperty("keyAlias")?.trim()
                keyPassword = keystoreProperties.getProperty("keyPassword")?.trim()
                enableV1Signing = true
                enableV2Signing = true
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            if (keystorePropertiesFile.isFile) signingConfig = signingConfigs.getByName("release")
        }
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("file.encoding", "UTF-8")
            it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
        }
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        // 保留 Android 15/16 所需的 16 KB 页对齐，原生库由 AGP 直接打包。
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

tasks.named("preBuild") { dependsOn(prepareLegalAssets) }

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.generateKotlin", "true")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation("androidx.room:room-runtime:2.7.2")
    implementation("androidx.room:room-ktx:2.7.2")
    ksp("androidx.room:room-compiler:2.7.2")

    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.documentfile:documentfile:1.0.0")
    // 显式覆盖 compose-bom:2024.10.00 带入的旧版 libandroidx.graphics.path.so（旧版未按 16 KB 对齐）。
    implementation("androidx.graphics:graphics-path:1.1.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.room:room-testing:2.7.2")
}

gradle.taskGraph.whenReady {
    val needsReleaseSigning = allTasks.any { task ->
        task.project == project &&
            task.name.contains("Release") &&
            (task.name.startsWith("assemble") ||
                task.name.startsWith("package") ||
                task.name.startsWith("bundle") ||
                task.name.startsWith("validateSigning"))
    }
    if (needsReleaseSigning && keystorePropertiesFile.isFile) {
        val missingKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword").filter {
            keystoreProperties.getProperty(it).isNullOrBlank()
        }
        if (missingKeys.isNotEmpty()) {
            throw GradleException(
                "签名配置 ${keystorePropertiesFile.absolutePath} 缺少必要字段: ${missingKeys.joinToString(", ")}",
            )
        }
        val resolvedStore = rootProject.file(keystoreProperties.getProperty("storeFile").trim())
        if (!resolvedStore.isFile) {
            throw GradleException(
                "找不到 Release 签名密钥库文件: ${resolvedStore.absolutePath}",
            )
        }
    }
}
