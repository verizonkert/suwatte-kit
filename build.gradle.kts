plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    id("com.android.application") version "8.8.2" apply false
    kotlin("android") version "2.4.21" apply false
    kotlin("plugin.compose") version "2.4.21" apply false
    `maven-publish`
}

group = "com.github.verizonkert"
version = "0.1.0"

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
    withJavadocJar()
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
    api("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("io.github.dokar3:quickjs-kt:1.1.0")
    implementation("org.jsoup:jsoup:1.18.1")
    compileOnly("org.jspecify:jspecify:1.0.0")
    implementation("org.json:json:20240303")

    testImplementation("junit:junit:4.13.2")
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            groupId = project.group.toString()
            artifactId = "suwatte-kit"
            version = project.version.toString()

            pom {
                name.set("suwatte-kit")
                description.set("Kotlin/JVM library for running Suwatte (.stt) JavaScript extensions in any JVM or Android app.")
                licenses {
                    license {
                        name.set("The Apache License, Version 2.0")
                        url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                    }
                }
            }
        }
    }
    repositories {
        maven {
            name = "mvnRepo"
            url = uri(layout.buildDirectory.dir("mvn-repo"))
        }
    }
}
