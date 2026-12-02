package ngj.gradle;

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

class NgjPluginTest {

    @TempDir
    Path tempDir;

    @Test
    void applyingDevNgjRegistersExtensionAndTasks() {
        Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        project.getPluginManager().apply("dev.ngj");

        NgjExtension extension = project.getExtensions().findByType(NgjExtension.class);
        assertNotNull(extension, "ngj extension should be registered");
        assertSame(extension, project.getExtensions().findByName(NgjPlugin.EXTENSION_NAME));
        assertEquals("valhalla", extension.getTarget().get());
        assertEquals(tempDir.resolve("src/main/ngj").toFile(), extension.getSourceDir().get().getAsFile());
        assertEquals(
            project.getLayout().getBuildDirectory().dir("classes/ngj/main").get().getAsFile(),
            extension.getOutputDir().get().getAsFile()
        );

        assertNotNull(project.getConfigurations().findByName(NgjPlugin.COMPILER_CONFIGURATION_NAME));

        Task checkTask = project.getTasks().findByName("ngjCheck");
        assertInstanceOf(NgjCheckTask.class, checkTask);

        Task compileTask = project.getTasks().findByName("compileNgj");
        assertInstanceOf(NgjCompileTask.class, compileTask);
    }

    @Test
    void applyingJavaPluginWiresCompileNgjAndNgjCheck() {
        Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        project.getPluginManager().apply("java");
        project.getPluginManager().apply("dev.ngj");

        Task compileNgj = project.getTasks().getByName("compileNgj");
        Task ngjCheck = project.getTasks().getByName("ngjCheck");
        JavaCompile compileJava = project.getTasks().named("compileJava", JavaCompile.class).get();
        Task classes = project.getTasks().getByName("classes");
        Task check = project.getTasks().getByName("check");

        Set<? extends Task> compileJavaDeps = compileJava.getTaskDependencies().getDependencies(compileJava);
        assertTrue(compileJavaDeps.contains(compileNgj), "compileJava should depend on compileNgj");

        Set<? extends Task> classesDeps = classes.getTaskDependencies().getDependencies(classes);
        assertTrue(classesDeps.contains(compileNgj), "classes should depend on compileNgj");

        Set<? extends Task> checkDeps = check.getTaskDependencies().getDependencies(check);
        assertTrue(checkDeps.contains(ngjCheck), "check should depend on ngjCheck");

        JavaPluginExtension javaExt = project.getExtensions().getByType(JavaPluginExtension.class);
        SourceSet mainSourceSet = javaExt.getSourceSets().getByName(SourceSet.MAIN_SOURCE_SET_NAME);
        File ngjOutDir = ((NgjCompileTask) compileNgj).getOutputDir().get().getAsFile();
        assertTrue(
            mainSourceSet.getOutput().getDirs().getFiles().contains(ngjOutDir),
            "main SourceSet output should include compileNgj output directory"
        );
    }

    @Test
    void extensionTargetPropagatesToTasks() {
        Project project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build();
        project.getPluginManager().apply("dev.ngj");

        NgjExtension extension = project.getExtensions().getByType(NgjExtension.class);
        extension.getTarget().set("java25");

        NgjCompileTask compileNgj = (NgjCompileTask) project.getTasks().getByName("compileNgj");
        NgjCheckTask ngjCheck = (NgjCheckTask) project.getTasks().getByName("ngjCheck");

        assertEquals("java25", compileNgj.getTarget().get());
        assertEquals("java25", ngjCheck.getTarget().get());
    }
}
