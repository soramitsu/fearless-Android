import groovy.lang.Closure

plugins {
    id("com.android.library")
    id("dagger.hilt.android.plugin")
    id("kotlin-android")
    id("com.google.devtools.ksp")
    id("kotlin-parcelize")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "jp.co.soramitsu.feature_nft_impl"
    compileSdk = rootProject.ext["compileSdkVersion"] as Int

    defaultConfig {
        minSdk = rootProject.ext["minSdkVersion"] as Int
        targetSdk = rootProject.ext["targetSdkVersion"] as Int

        buildConfigField("String", "ALCHEMY_API_KEY", readAlchemyApiKey())
    }

    buildTypes {
        release {

        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(project(":feature-wallet-api"))

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.bundles.compose)
    implementation(libs.fragmentKtx)
    implementation(libs.material)
    implementation(project(":core-chain"))
    implementation(libs.retrofit)
    implementation(libs.gson)
    implementation(libs.web3jDep) {
        exclude(group = "org.java-websocket", module = "Java-WebSocket")
    }

    implementation(libs.converter.gson)
    implementation(libs.converter.scalars)

    implementation(libs.navigation.compose)

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-rx2:1.7.3")

    implementation(libs.zxing.core)
    implementation(libs.zxing.embedded)

    implementation(projects.common)
    implementation(projects.runtime)
    implementation(projects.featureNftApi)
    implementation(projects.featureAccountApi)
    implementation(projects.featureWalletImpl)
    implementation(projects.coreApi)
    implementation(kotlin("script-runtime"))

    testImplementation(projects.testShared)
}

fun readAlchemyApiKey(): String{
    return (rootProject.ext["readSecretInQuotes"] as Closure<String>).invoke("FL_ANDROID_ALCHEMY_API_ETHEREUM_KEY")
}