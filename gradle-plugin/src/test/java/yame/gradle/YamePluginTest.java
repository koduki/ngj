package yame.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.nio.file.Path;
import java.util.Set;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class YamePluginTest {

    @TempDir
    Path tempDir;

    @Test
    void applyingDevYameRegistersExtensionAndTasks() {
        Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        project.getPluginManager().apply("dev.yame");

        YameExtension extension = project.getExtensions().findByType(YameExtension.class);
        assertNotNull(extension, "yame extension should be registered");
        assertSame(extension, project.getExtensions().findByName(YamePlugin.EXTENSION_NAME));
        assertEquals("valhalla", extension.getTarget().get());
        assertEquals(tempDir.resolve("src/main/yame").toFile(), extension.getSourceDir().get().getAsFile());
        assertEquals(
            project.getLayout().getBuildDirectory().dir("classes/yame/main").get().getAsFile(),
            extension.getOutputDir().get().getAsFile()
        );

        assertNotNull(project.getConfigurations().findByName(YamePlugin.COMPILER_CONFIGURATION_NAME));

        Task checkTask = project.getTasks().findByName("yameCheck");
        assertInstanceOf(YameCheckTask.class, checkTask);

        Task compileTask = project.getTasks().findByName("compileYame");
        assertInstanceOf(YameCompileTask.class, compileTask);
    }

    @Test
    void applyingJavaPluginWiresCompileYameAndYameCheck() {
        Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        project.getPluginManager().apply("java");
        project.getPluginManager().apply("dev.yame");

        Task compileYame = project.getTasks().getByName("compileYame");
        Task yameCheck = project.getTasks().getByName("yameCheck");
        JavaCompile compileJava = project.getTasks().named("compileJava", JavaCompile.class).get();
        Task classes = project.getTasks().getByName("classes");
        Task check = project.getTasks().getByName("check");

        Set<? extends Task> compileJavaDeps = compileJava.getTaskDependencies().getDependencies(compileJava);
        assertTrue(compileJavaDeps.contains(compileYame), "compileJava should depend on compileYame");

        Set<? extends Task> classesDeps = classes.getTaskDependencies().getDependencies(classes);
        assertTrue(classesDeps.contains(compileYame), "classes should depend on compileYame");

        Set<? extends Task> checkDeps = check.getTaskDependencies().getDependencies(check);
        assertTrue(checkDeps.contains(yameCheck), "check should depend on yameCheck");

        JavaPluginExtension javaExt = project.getExtensions().getByType(JavaPluginExtension.class);
        SourceSet mainSourceSet = javaExt.getSourceSets().getByName(SourceSet.MAIN_SOURCE_SET_NAME);
        File yameOutDir = ((YameCompileTask) compileYame).getOutputDir().get().getAsFile();
        assertTrue(
            mainSourceSet.getOutput().getDirs().getFiles().contains(yameOutDir),
            "main SourceSet output should include compileYame output directory"
        );
    }

    @Test
    void extensionTargetPropagatesToTasks() {
        Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        project.getPluginManager().apply("dev.yame");

        YameExtension extension = project.getExtensions().getByType(YameExtension.class);
        extension.getTarget().set("java25");

        YameCompileTask compileYame = (YameCompileTask) project.getTasks().getByName("compileYame");
        YameCheckTask yameCheck = (YameCheckTask) project.getTasks().getByName("yameCheck");

        assertEquals("java25", compileYame.getTarget().get());
        assertEquals("java25", yameCheck.getTarget().get());
    }
}
