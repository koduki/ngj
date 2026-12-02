plugins {
    id("application")
    id("maven-publish")
}

dependencies {
    testImplementation(platform("org.junit:junit-bom:5.10.2"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("ngj.cli.Main")
}

tasks.jar {
    manifest {
        attributes(
            "Main-Class" to "ngj.cli.Main",
            "Implementation-Title" to "NGJ Compiler",
            "Implementation-Version" to project.version
        )
    }
}

tasks.register<Jar>("fatJar") {
    archiveClassifier.set("all")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes(
            "Main-Class" to "ngj.cli.Main",
            "Implementation-Title" to "NGJ Compiler",
            "Implementation-Version" to project.version
        )
    }
    from(sourceSets.main.get().output)
    dependsOn(configurations.runtimeClasspath)
    from({
        configurations.runtimeClasspath.get().filter { it.name.endsWith("jar") }.map { zipTree(it) }
    })
}

val runtimeJar = tasks.register<Jar>("runtimeJar") {
    archiveBaseName.set("ngj-runtime")
    from(sourceSets.main.get().output) {
        include("ngj/runtime/**")
    }
    manifest {
        attributes(
            "Implementation-Title" to "NGJ Runtime",
            "Implementation-Version" to project.version
        )
    }
}

publishing {
    publications {
        create<MavenPublication>("ngjCompiler") {
            groupId = project.group.toString()
            artifactId = "ngj-compiler"
            version = project.version.toString()
            from(components["java"])
            artifact(tasks.named("fatJar"))
        }
        create<MavenPublication>("ngjRuntime") {
            groupId = project.group.toString()
            artifactId = "ngj-runtime"
            version = project.version.toString()
            artifact(runtimeJar)
        }
    }
}
