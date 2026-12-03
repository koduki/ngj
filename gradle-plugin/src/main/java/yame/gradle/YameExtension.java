package yame.gradle;

import javax.inject.Inject;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.ProjectLayout;
import org.gradle.api.provider.Property;

/**
 * Gradle extension for configuring YAME compilation and checking.
 */
public abstract class YameExtension {

    @Inject
    public YameExtension(ProjectLayout layout) {
        getSourceDir().convention(layout.getProjectDirectory().dir("src/main/yame"));
        getOutputDir().convention(layout.getBuildDirectory().dir("classes/yame/main"));
        getTarget().convention("valhalla");
    }

    public abstract DirectoryProperty getSourceDir();

    public abstract DirectoryProperty getOutputDir();

    public abstract Property<String> getTarget();

    public abstract ConfigurableFileCollection getCompilerClasspath();

    public abstract Property<String> getJavaExecutable();
}
