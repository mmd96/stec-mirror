plugins {
    id("com.android.application")
}

android {
    namespace = "com.stec.mirror"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.stec.mirror"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/INDEX.LIST",
                "META-INF/license/**",
                "META-INF/maven/**",
                "META-INF/io.netty.versions.properties",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/native/**",
                "META-INF/native-image/**",
                "META-INF/versions/**",
                "META-INF/*.kotlin_module"
            )
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

configurations.all {
    // Desktop-only native transports that netty-all pulls in; Android uses NIO.
    listOf(
        "netty-transport-native-epoll", "netty-transport-native-kqueue",
        "netty-transport-native-io_uring", "netty-resolver-dns-native-macos",
        "netty-codec-native-quic", "netty-tcnative-boringssl-static", "netty-tcnative-classes"
    ).forEach { exclude(group = "io.netty", module = it) }
}

dependencies {
    compileOnly("org.projectlombok:lombok:1.18.34")
    annotationProcessor("org.projectlombok:lombok:1.18.34")

    implementation("io.netty:netty-all:4.2.20.Final")
    implementation("org.jmdns:jmdns:3.6.1")
    implementation("org.slf4j:slf4j-api:2.0.16")
    implementation("com.googlecode.plist:dd-plist:1.30")
    implementation("net.i2p.crypto:eddsa:0.3.0")
    implementation("org.whispersystems:curve25519-java:0.5.0")
    implementation("io.lindstrom:m3u8-parser:0.30")

    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.2")
}
