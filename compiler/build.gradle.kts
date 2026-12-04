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
    mainClass.set("yame.cli.Main")
}

tasks.jar {
    manifest {
        attributes(
            "Main-Class" to "yame.cli.Main",
            "Implementation-Title" to "YAME Compiler",
            "Implementation-Version" to project.version
        )
    }
}

tasks.register<Jar>("fatJar") {
    archiveClassifier.set("all")
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    manifest {
        attributes(
            "Main-Class" to "yame.cli.Main",
            "Implementation-Title" to "YAME Compiler",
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
    archiveBaseName.set("yame-runtime")
    from(sourceSets.main.get().output) {
        include("yame/runtime/**")
    }
    manifest {
        attributes(
            "Implementation-Title" to "YAME Runtime",
            "Implementation-Version" to project.version
        )
    }
}

publishing {
    publications {
        create<MavenPublication>("yameCompiler") {
            groupId = project.group.toString()
            artifactId = "yame-compiler"
            version = project.version.toString()
            from(components["java"])
            artifact(tasks.named("fatJar"))
        }
        create<MavenPublication>("yameRuntime") {
            groupId = project.group.toString()
            artifactId = "yame-runtime"
            version = project.version.toString()
            artifact(runtimeJar)
        }
    }
}
