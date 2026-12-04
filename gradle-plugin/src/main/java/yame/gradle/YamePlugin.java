package yame.gradle;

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
 * Gradle plugin ({@code dev.yame}) for checking and compiling YAME sources.
 */
public class YamePlugin implements Plugin<Project> {

    public static final String EXTENSION_NAME = "yame";
    public static final String COMPILER_CONFIGURATION_NAME = "yameCompiler";

    @Override
    public void apply(Project project) {
        String pkgVersion = YamePlugin.class.getPackage().getImplementationVersion();
        String pluginVersion = (pkgVersion != null && !pkgVersion.isBlank()) ? pkgVersion : "0.1.0-SNAPSHOT";

        YameExtension extension = project.getExtensions().create(EXTENSION_NAME, YameExtension.class);

        Configuration compilerConfig = project.getConfigurations().create(COMPILER_CONFIGURATION_NAME, config -> {
            config.setCanBeConsumed(false);
            config.setCanBeResolved(true);
            config.setDescription("Classpath for the YAME compiler (yame.cli.Main)");
        });
        compilerConfig.defaultDependencies(deps ->
            deps.add(project.getDependencies().create("dev.yame:yame-compiler:" + pluginVersion))
        );

        FileTree sourceTree = project.fileTree(extension.getSourceDir(), tree -> tree.include("**/*.yame"));

        TaskProvider<YameCheckTask> checkYame = project.getTasks().register("yameCheck", YameCheckTask.class, task -> {
            task.setGroup("verification");
            task.setDescription("Type-checks and verifies YAME source files.");
            task.getSourceDir().set(extension.getSourceDir());
            task.getSourceFiles().from(sourceTree);
            task.getTarget().set(extension.getTarget());
            task.getCompilerClasspath().from(extension.getCompilerClasspath(), compilerConfig);
            task.getJavaExecutable().set(extension.getJavaExecutable());
        });

        TaskProvider<YameCompileTask> compileYame = project.getTasks().register("compileYame", YameCompileTask.class, task -> {
            task.setGroup("build");
            task.setDescription("Compiles YAME source files to JVM class files.");
            task.getSourceDir().set(extension.getSourceDir());
            task.getSourceFiles().from(sourceTree);
            task.getOutputDir().set(extension.getOutputDir());
            task.getTarget().set(extension.getTarget());
            task.getCompilerClasspath().from(extension.getCompilerClasspath(), compilerConfig);
            task.getJavaExecutable().set(extension.getJavaExecutable());
        });

        project.getPlugins().withId("java", javaPlugin -> {
            project.getDependencies().add("implementation", "dev.yame:yame-runtime:" + pluginVersion);

            JavaPluginExtension javaExt = project.getExtensions().getByType(JavaPluginExtension.class);
            javaExt.getToolchain().getLanguageVersion().convention(JavaLanguageVersion.of(25));
            SourceSet mainSourceSet = javaExt.getSourceSets().getByName(SourceSet.MAIN_SOURCE_SET_NAME);

            checkYame.configure(task -> task.getCompileClasspath().from(mainSourceSet.getCompileClasspath()));
            compileYame.configure(task -> task.getCompileClasspath().from(mainSourceSet.getCompileClasspath()));

            mainSourceSet.getOutput().dir(
                Map.of("builtBy", compileYame),
                compileYame.flatMap(YameCompileTask::getOutputDir)
            );

            project.getTasks().named("compileJava", JavaCompile.class, compileJava -> {
                compileJava.dependsOn(compileYame);
                compileJava.setClasspath(
                    compileJava.getClasspath().plus(project.files(compileYame.flatMap(YameCompileTask::getOutputDir)))
                );
            });

            project.getTasks().named("classes", task -> task.dependsOn(compileYame));
            project.getTasks().named("check", task -> task.dependsOn(checkYame));
        });
    }
}
