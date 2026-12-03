package yame.gradle;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import javax.inject.Inject;
import org.gradle.api.DefaultTask;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.IgnoreEmptyDirectories;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.Optional;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.SkipWhenEmpty;
import org.gradle.api.tasks.TaskAction;
import org.gradle.jvm.toolchain.JavaLanguageVersion;
import org.gradle.jvm.toolchain.JavaToolchainService;
import org.gradle.process.ExecOperations;
import org.gradle.work.DisableCachingByDefault;

/**
 * Gradle task that runs {@code yame.cli.Main check} on YAME source files.
 */
@DisableCachingByDefault(because = "Verification task without declared outputs")
public abstract class YameCheckTask extends DefaultTask {

    @Inject
    public abstract ExecOperations getExecOperations();

    @Inject
    public abstract JavaToolchainService getToolchainService();

    @Internal
    public abstract DirectoryProperty getSourceDir();

    @InputFiles
    @SkipWhenEmpty
    @IgnoreEmptyDirectories
    @PathSensitive(PathSensitivity.RELATIVE)
    public abstract ConfigurableFileCollection getSourceFiles();

    @Input
    @Optional
    public abstract Property<String> getTarget();

    @InputFiles
    @Classpath
    public abstract ConfigurableFileCollection getCompilerClasspath();

    @InputFiles
    @Classpath
    @Optional
    public abstract ConfigurableFileCollection getCompileClasspath();

    @Input
    @Optional
    public abstract Property<String> getJavaExecutable();

    @TaskAction
    public void check() {
        List<File> files = getSourceFiles().getFiles().stream()
            .filter(File::isFile)
            .sorted(Comparator.comparing(File::getAbsolutePath))
            .toList();
        if (files.isEmpty()) {
            return;
        }

        List<String> cliArgs = new ArrayList<>();
        cliArgs.add("check");

        if (getTarget().isPresent() && !getTarget().get().isBlank()) {
            cliArgs.add("--target=" + getTarget().get());
        }

        if (!getCompileClasspath().isEmpty()) {
            String cp = getCompileClasspath().getFiles().stream()
                .map(File::getAbsolutePath)
                .collect(Collectors.joining(File.pathSeparator));
            if (!cp.isEmpty()) {
                cliArgs.add("--classpath=" + cp);
            }
        }

        for (File f : files) {
            cliArgs.add(f.getAbsolutePath());
        }

        String javaExec = resolveJavaExecutable();
        getExecOperations().javaexec(spec -> {
            spec.setClasspath(getCompilerClasspath());
            spec.getMainClass().set("yame.cli.Main");
            spec.jvmArgs("--enable-preview");
            if (javaExec != null && !javaExec.isBlank()) {
                spec.executable(javaExec);
            }
            spec.args(cliArgs);
        });
    }

    private String resolveJavaExecutable() {
        if (getJavaExecutable().isPresent() && !getJavaExecutable().get().isBlank()) {
            return getJavaExecutable().get();
        }
        String target = getTarget().getOrElse("valhalla");
        boolean preferValhalla = !"java25".equals(target) && !"valhalla-compat".equals(target);

        if (preferValhalla) {
            String jdk28 = findToolchainJava(28);
            if (jdk28 != null) {
                return jdk28;
            }
            String javaHome28 = findJavaInHome(System.getenv("JAVA_HOME_28"));
            if (javaHome28 != null) {
                return javaHome28;
            }
            String yameJavaHome = findJavaInHome(System.getenv("YAME_JAVA_HOME"));
            if (yameJavaHome != null) {
                return yameJavaHome;
            }
        }

        String jdk25 = findToolchainJava(25);
        if (jdk25 != null) {
            return jdk25;
        }
        String yameJavaHome = findJavaInHome(System.getenv("YAME_JAVA_HOME"));
        if (yameJavaHome != null) {
            return yameJavaHome;
        }
        File fallbackJdk25 = new File("/usr/lib/jvm/java-25-openjdk-amd64/bin/java");
        if (fallbackJdk25.isFile()) {
            return fallbackJdk25.getAbsolutePath();
        }
        return null;
    }

    private String findToolchainJava(int version) {
        try {
            return getToolchainService()
                .launcherFor(spec -> spec.getLanguageVersion().set(JavaLanguageVersion.of(version)))
                .get()
                .getExecutablePath()
                .getAsFile()
                .getAbsolutePath();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String findJavaInHome(String home) {
        if (home != null && !home.isBlank()) {
            File bin = new File(home, "bin/java");
            if (bin.isFile()) {
                return bin.getAbsolutePath();
            }
        }
        return null;
    }
}
