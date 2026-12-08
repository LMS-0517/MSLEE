import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 서명 키는 저장소 밖에 두고 환경 변수로만 넘긴다(scripts/build-release.sh 참고).
val keystorePath: String? = System.getenv("GV_KEYSTORE")

android {
    namespace = "com.mslee.galaxyvoice"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.mslee.galaxyvoice"
        minSdk = 30
        targetSdk = 36
        versionCode = 3
        versionName = "0.1.2"
    }

    signingConfigs {
        if (keystorePath != null) {
            create("release") {
                storeFile = file(keystorePath)
                storePassword = System.getenv("GV_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("GV_KEY_ALIAS") ?: "galaxyvoice"
                keyPassword = System.getenv("GV_KEY_PASSWORD") ?: System.getenv("GV_KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // Claude SDK가 50MB를 넘어서, 쓰지 않는 코드를 덜어 낸다(SDK가 자기 규칙을 함께 제공한다).
            // 이름은 바꾸지 않는다(proguard-rules.pro): 오류 기록을 그대로 읽을 수 있어야 고치기 쉽다.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
            )
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
        // 한국어만 쓰는 개인용 앱이고 스토어에 올리지 않으므로, 번역용 문자열 분리와 스토어 정책 검사는 끈다.
        disable += setOf("HardcodedText", "SetTextI18n", "BatteryLife", "ButtonStyle")
        // 아이콘 폴더 이름에서 -v26을 떼라는 권고는 따르지 않는다(떼면 이 빌드 도구에서 아이콘을 못 찾는다).
        disable += "ObsoleteSdkInt"
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("com.google.android.material:material:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // Claude 공식 SDK(코틀린에서는 Java SDK를 쓴다)
    implementation("com.anthropic:anthropic-java:3.18.0")
    implementation(kotlin("reflect"))

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
