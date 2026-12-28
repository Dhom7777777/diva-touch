import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val privateDir = rootProject.file("private")
val noAssets = project.hasProperty("noAssets")
val signingFile = File(privateDir, "signing.properties")

android {
    namespace = "com.portablediva.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.portablediva.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 176
        versionName = "1.7.6"
    }

    sourceSets {
        getByName("main") {
            if (noAssets) {
                res.srcDir("src/main/res-default")
            } else {
                assets.srcDir("generated/assets")
                assets.srcDir(File(privateDir, "assets"))
                val privateRes = File(privateDir, "res")
                res.srcDir(if (privateRes.isDirectory) privateRes else file("src/main/res-default"))
            }
        }
    }

    signingConfigs {
        if (signingFile.exists()) {
            create("fixed") {
                val props = Properties().apply { signingFile.inputStream().use { load(it) } }
                storeFile = File(privateDir, props.getProperty("storeFile"))
                storePassword = props.getProperty("storePassword")
                keyAlias = props.getProperty("keyAlias")
                keyPassword = props.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.findByName("fixed") ?: signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("fixed") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    androidResources {
        noCompress += listOf("pak", "mp4", "mp3", "ogg", "wav", "dsc")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("com.github.omicronapps:7-Zip-JBinding-4Android:Release-16.02-2.03")
    testImplementation("junit:junit:4.13.2")
}

val buildPak by tasks.registering(Exec::class) {
    workingDir = rootDir
    commandLine("python3", "tools/assets.py", "build")
}

if (!noAssets) {
    tasks.named("preBuild") { dependsOn(buildPak) }
}
