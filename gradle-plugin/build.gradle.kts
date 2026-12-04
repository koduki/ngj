plugins {
    id("java-gradle-plugin")
    id("maven-publish")
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

gradlePlugin {
    plugins {
        create("yame") {
            id = "dev.yame"
            implementationClass = "yame.gradle.YamePlugin"
            displayName = "YAME Gradle Plugin"
            description = "Gradle plugin for checking and compiling YAME sources"
        }
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        if (name == "pluginMaven") {
            artifactId = "yame-gradle-plugin"
        }
    }
}

tasks.jar {
    manifest {
        attributes("Implementation-Version" to project.version.toString())
    }
}
