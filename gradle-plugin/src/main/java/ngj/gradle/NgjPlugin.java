package ngj.gradle;

import java.util.Map;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.file.FileTree;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.jvm.toolchain.JavaLanguageVersion;

/**
 * Gradle plugin ({@code dev.ngj}) for checking and compiling NGJ sources.
 */
public class NgjPlugin implements Plugin<Project> {

    public static final String EXTENSION_NAME = "ngj";
    public static final String COMPILER_CONFIGURATION_NAME = "ngjCompiler";

    @Override
    public void apply(Project project) {
        String pkgVersion = NgjPlugin.class.getPackage().getImplementationVersion();
        String pluginVersion = (pkgVersion != null && !pkgVersion.isBlank()) ? pkgVersion : "0.1.0-SNAPSHOT";

        NgjExtension extension = project.getExtensions().create(EXTENSION_NAME, NgjExtension.class);

        Configuration compilerConfig = project.getConfigurations().create(COMPILER_CONFIGURATION_NAME, config -> {
            config.setCanBeConsumed(false);
            config.setCanBeResolved(true);
            config.setDescription("Classpath for the NGJ compiler (ngj.cli.Main)");
        });
        compilerConfig.defaultDependencies(deps ->
            deps.add(project.getDependencies().create("dev.ngj:ngj-compiler:" + pluginVersion))
        );

        FileTree sourceTree = project.fileTree(extension.getSourceDir(), tree -> tree.include("**/*.ngj"));

        TaskProvider<NgjCheckTask> checkNgj = project.getTasks().register("ngjCheck", NgjCheckTask.class, task -> {
            task.setGroup("verification");
            task.setDescription("Type-checks and verifies NGJ source files.");
            task.getSourceDir().set(extension.getSourceDir());
            task.getSourceFiles().from(sourceTree);
            task.getTarget().set(extension.getTarget());
            task.getCompilerClasspath().from(extension.getCompilerClasspath(), compilerConfig);
            task.getJavaExecutable().set(extension.getJavaExecutable());
        });

        TaskProvider<NgjCompileTask> compileNgj = project.getTasks().register("compileNgj", NgjCompileTask.class, task -> {
            task.setGroup("build");
            task.setDescription("Compiles NGJ source files to JVM class files.");
            task.getSourceDir().set(extension.getSourceDir());
            task.getSourceFiles().from(sourceTree);
            task.getOutputDir().set(extension.getOutputDir());
            task.getTarget().set(extension.getTarget());
            task.getCompilerClasspath().from(extension.getCompilerClasspath(), compilerConfig);
            task.getJavaExecutable().set(extension.getJavaExecutable());
        });

        project.getPlugins().withId("java", javaPlugin -> {
            project.getDependencies().add("implementation", "dev.ngj:ngj-runtime:" + pluginVersion);

            JavaPluginExtension javaExt = project.getExtensions().getByType(JavaPluginExtension.class);
            javaExt.getToolchain().getLanguageVersion().convention(JavaLanguageVersion.of(25));
            SourceSet mainSourceSet = javaExt.getSourceSets().getByName(SourceSet.MAIN_SOURCE_SET_NAME);

            checkNgj.configure(task -> task.getCompileClasspath().from(mainSourceSet.getCompileClasspath()));
            compileNgj.configure(task -> task.getCompileClasspath().from(mainSourceSet.getCompileClasspath()));

            mainSourceSet.getOutput().dir(
                Map.of("builtBy", compileNgj),
                compileNgj.flatMap(NgjCompileTask::getOutputDir)
            );

            project.getTasks().named("compileJava", JavaCompile.class, compileJava -> {
                compileJava.dependsOn(compileNgj);
                compileJava.setClasspath(
                    compileJava.getClasspath().plus(project.files(compileNgj.flatMap(NgjCompileTask::getOutputDir)))
                );
            });

            project.getTasks().named("classes", task -> task.dependsOn(compileNgj));
            project.getTasks().named("check", task -> task.dependsOn(checkNgj));
        });
    }
}
