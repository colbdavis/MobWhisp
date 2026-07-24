import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.mobwhispr"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "dev.mobwhispr"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// The project ships zero third-party dependencies, test frameworks included, so the
// pure logic is verified by a plain main() in the unit test source set.
afterEvaluate {
    tasks.register<JavaExec>("jvmChecks") {
        group = "verification"
        description = "Runs the dependency-free JVM checks in src/test."
        val mainClasses = tasks.named("compileDebugKotlin").map { it.outputs.files }
        val testClasses = tasks.named("compileDebugUnitTestKotlin").map { it.outputs.files }
        classpath(mainClasses, testClasses, configurations.named("debugUnitTestRuntimeClasspath"))
        mainClass.set("dev.mobwhispr.PhaseOneChecksKt")
    }
}
