package team.luxinfine.gradle;

import org.gradle.api.Action;
import org.gradle.api.GradleException;
import org.gradle.api.NamedDomainObjectContainer;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.file.FileCollection;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;

import java.io.File;
import java.lang.reflect.InvocationTargetException;

/** Bridges the two ForgeGradle APIs without a compile-time dependency on either backend. */
final class ForgeTasks {
    private final Project project;
    private final SourceSet main;
    private final boolean perJar;
    final TaskProvider<Task> java8;
    final TaskProvider<Task> java25;

    ForgeTasks(Project project, SourceSet main, Object reobf, boolean includeJava25) {
        this.project = project;
        this.main = main;
        var tasks = project.getTasks();
        perJar = reobf instanceof NamedDomainObjectContainer<?>;
        if (reobf instanceof NamedDomainObjectContainer<?> variants) {
            // FG2 registers its callbacks per JAR, before afterEvaluate runs.
            java8 = tasks.named("reobfJar");
            if (includeJava25) {
                var variant = variants.maybeCreate("jarJava25");
                call(variant, "setClasspath", new Class<?>[]{FileCollection.class}, main.getCompileClasspath());
                java25 = tasks.named("reobfJarJava25");
            } else {
                java25 = null;
            }
            // FG2 rewrites the input JAR in place; always give it a fresh input.
            tasks.named("jar", Jar.class, jar -> jar.getOutputs().upToDateWhen(task -> false));
            if (includeJava25) {
                tasks.named("jarJava25", Jar.class, jar -> jar.getOutputs().upToDateWhen(task -> false));
            }
        } else {
            java8 = tasks.named("reobf");
            java25 = includeJava25 ? java8 : null;
        }
    }

    boolean isPerJar() {
        return perJar;
    }

    void configureLegacyReobf(boolean includeJava25) {
        if (perJar) {
            return;
        }
        var reobf = java8.get();
        if (includeJava25) {
            // The main JAR is already registered by ForgeGradle 1.2.
            Action<Object> configure = artifact ->
                    call(artifact, "setClasspath", new Class<?>[]{Object.class}, main.getCompileClasspath());
            call(reobf, "reobf", new Class<?>[]{Task.class, Action.class},
                    project.getTasks().getByName("jarJava25"), configure);
        }

        if (project.getLogger().isInfoEnabled() && call(reobf, "getObfuscated") instanceof Iterable<?> artifacts) {
            for (var artifact : artifacts) {
                project.getLogger().info("ForgeGradle reobf input: {}", call(artifact, "getToObf"));
            }
        }
    }

    static File mappings(Task genSrgs) {
        return (File) call(genSrgs, "getMcpToSrg");
    }

    private static Object call(Object target, String method) {
        return call(target, method, new Class<?>[0]);
    }

    private static Object call(Object target, String method, Class<?>[] types, Object... args) {
        try {
            return target.getClass().getMethod(method, types).invoke(target, args);
        } catch (InvocationTargetException e) {
            throw new GradleException("ForgeGradle " + method + " failed on " + target, e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new GradleException("Incompatible ForgeGradle API: " + target.getClass().getName() + "." + method, e);
        }
    }
}
