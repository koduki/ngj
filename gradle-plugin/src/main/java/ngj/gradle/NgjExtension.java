package ngj.gradle;

import javax.inject.Inject;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.ProjectLayout;
import org.gradle.api.provider.Property;

/**
 * Gradle extension for configuring NGJ compilation and checking.
 */
public abstract class NgjExtension {

    @Inject
    public NgjExtension(ProjectLayout layout) {
        getSourceDir().convention(layout.getProjectDirectory().dir("src/main/ngj"));
        getOutputDir().convention(layout.getBuildDirectory().dir("classes/ngj/main"));
        getTarget().convention("valhalla");
    }

    public abstract DirectoryProperty getSourceDir();

    public abstract DirectoryProperty getOutputDir();

    public abstract Property<String> getTarget();

    public abstract ConfigurableFileCollection getCompilerClasspath();

    public abstract Property<String> getJavaExecutable();
}
