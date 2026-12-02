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
        create("ngj") {
            id = "dev.ngj"
            implementationClass = "ngj.gradle.NgjPlugin"
            displayName = "NGJ Gradle Plugin"
            description = "Gradle plugin for checking and compiling NGJ sources"
        }
    }
}

publishing {
    publications.withType<MavenPublication>().configureEach {
        if (name == "pluginMaven") {
            artifactId = "ngj-gradle-plugin"
        }
    }
}

tasks.jar {
    manifest {
        attributes("Implementation-Version" to project.version.toString())
    }
}
