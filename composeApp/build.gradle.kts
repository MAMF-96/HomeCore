import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinSerialization)
}

// Release version: -PhomecoreVersion=1.2.3 (CI passes the tag). Native installers need plain MAJOR.MINOR.PATCH.
val homecoreVersion = (findProperty("homecoreVersion") as String?)?.removePrefix("v") ?: "1.0.0"
val homecoreInstallerVersion = Regex("""^\d+\.\d+\.\d+""").find(homecoreVersion)?.value ?: "1.0.0"
val homecoreVersionCode = homecoreInstallerVersion.split(".").let { (a, b, c) ->
    a.toInt() * 10_000 + b.toInt() * 100 + c.toInt()
}

kotlin {
    compilerOptions { freeCompilerArgs.add("-Xexpect-actual-classes") }

    // Default hierarchy + a `nonWeb` group (Android, JVM, Apple) for code that needs raw TCP sockets.
    applyDefaultHierarchyTemplate {
        common {
            group("nonWeb") {
                withAndroidTarget()
                withJvm()
                withNative()
            }
        }
    }

    androidTarget {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    listOf(iosX64(), iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "ComposeApp"
            isStatic = true
        }
    }

    jvm("desktop")

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        outputModuleName.set("homecore")
        // Bundles to composeApp.js + .wasm (index.html loads it); `wasmJsBrowserDevelopmentRun` serves it locally.
        browser()
        binaries.executable()
    }

    sourceSets {
        val desktopMain by getting

        commonMain.dependencies {
            implementation(projects.core)

            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.materialIconsExtended)
            implementation(compose.ui)
            implementation(compose.components.resources)

            implementation(libs.androidx.lifecycle.viewmodel.compose)
            implementation(libs.androidx.lifecycle.runtime.compose)

            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.datetime)

            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.serialization.kotlinx.json)

            implementation(libs.multiplatform.settings)
            implementation(libs.multiplatform.settings.no.arg)
        }
        val nonWebMain by getting {
            dependencies {
                implementation(libs.ktor.network)
            }
        }
        wasmJsMain.dependencies {
            implementation(libs.ktor.client.js)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        androidMain.dependencies {
            implementation(compose.preview)
            implementation(libs.androidx.activity.compose)
            implementation(libs.kotlinx.coroutines.android)
            implementation(libs.ktor.client.okhttp)
            // RTSP / HLS camera live view (+ camera microphone audio).
            implementation(libs.androidx.media3.exoplayer)
            implementation(libs.androidx.media3.exoplayer.rtsp)
            implementation(libs.androidx.media3.exoplayer.hls)
            implementation(libs.androidx.media3.ui)
        }
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
        desktopMain.dependencies {
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutines.swing)
            implementation(libs.ktor.client.cio)
            // mDNS browse for HomeCore servers (`_homecore._tcp`).
            implementation(libs.jmdns)
        }
        val desktopTest by getting {
            dependencies {
                // Compose UI tests (runComposeUiTest) on the desktop target.
                @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
                implementation(compose.uiTest)
                implementation(compose.desktop.currentOs)
            }
        }
    }
}

android {
    namespace = "com.homecore.smarthome"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.homecore.smarthome"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = homecoreVersionCode
        versionName = homecoreVersion
    }
    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1,INDEX.LIST,io.netty.versions.properties}" }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // HomeCore-<version>-debug.apk
    @Suppress("DEPRECATION")
    applicationVariants.all {
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                "HomeCore-$homecoreVersion-$name.apk"
        }
    }
}

compose.resources {
    // Bundled fonts (Plus Jakarta Sans, DM Sans, JetBrains Mono, IBM Plex Sans Arabic — all SIL OFL).
    packageOfResClass = "com.homecore.smarthome.resources"
    publicResClass = false
}

compose.desktop {
    application {
        mainClass = "com.homecore.smarthome.MainKt"
        nativeDistributions {
            targetFormats(
                TargetFormat.Dmg, TargetFormat.Pkg, // macOS
                TargetFormat.Msi, TargetFormat.Exe, // Windows
                TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.AppImage, // Linux
            )
            packageName = "HomeCore"
            packageVersion = homecoreInstallerVersion
            description = "HomeCore Smart Home Control"
            vendor = "HomeCore"
            copyright = "© 2026 HomeCore"
            // From `suggestRuntimeModules`, plus java.naming (DNS) and jdk.crypto.ec (TLS to https:// HA instances).
            modules("java.instrument", "java.management", "java.prefs", "java.naming", "java.net.http", "java.sql", "jdk.unsupported", "jdk.crypto.ec")

            val icons = rootProject.layout.projectDirectory.dir("packaging/icons")

            windows {
                iconFile.set(icons.file("icon.ico"))
                menu = true
                menuGroup = "HomeCore"
                shortcut = true
                perUserInstall = true
                dirChooser = true
                // Must never change: lets newer MSIs upgrade older installs in place.
                upgradeUuid = "6F1C2B7E-4A3D-4E8B-9C21-5D7A0E3B9F42"
            }
            macOS {
                iconFile.set(icons.file("icon.icns"))
                // macOS requires MAJOR >= 1
                packageVersion = homecoreInstallerVersion.let { if (it.startsWith("0.")) "1" + it.removePrefix("0") else it }
                bundleID = "com.homecore.smarthome"
                appCategory = "public.app-category.utilities"
                dockName = "HomeCore"
            }
            linux {
                iconFile.set(icons.file("icon.png"))
                packageName = "homecore"
                shortcut = true
                menuGroup = "Utility"
                appCategory = "Utility"
            }
        }
    }
}
