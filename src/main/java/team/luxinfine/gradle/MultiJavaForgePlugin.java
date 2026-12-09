package team.luxinfine.gradle;

import groovy.lang.Closure;
import org.gradle.api.GradleException;
import org.gradle.api.NamedDomainObjectContainer;
import org.gradle.api.Plugin;
import org.gradle.api.Project;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.FileTreeElement;
import org.gradle.api.plugins.JavaPluginExtension;
import org.gradle.api.plugins.UnknownPluginException;
import org.gradle.api.specs.Spec;
import org.gradle.api.tasks.bundling.Jar;
import org.gradle.api.tasks.compile.JavaCompile;
import org.gradle.jvm.toolchain.JavaLanguageVersion;
import org.gradle.jvm.toolchain.JavaToolchainService;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

public final class MultiJavaForgePlugin implements Plugin<Project> {
    @Override
    public void apply(Project project) {
        if (hasForgeBackend(project)) {
            configureForge(project);
            return;
        }
        // Older standalone ForgeGradle artifacts do not have the version-selecting DSL.
        if (getClass().getClassLoader().getResource("team/luxinfine/forge/MinecraftDsl.class") != null) {
            project.getPluginManager().withPlugin("forge", ignored -> configureForge(project));
            project.getPluginManager().withPlugin("net.minecraftforge.gradle.forge", ignored -> configureForge(project));
            project.getPluginManager().apply("team.luxinfine.forge");
        } else {
            applyForgeBackend(project);
            configureForge(project);
        }
    }

    private static boolean hasForgeBackend(Project project) {
        return project.getExtensions().findByName("minecraft") != null
                && (project.getTasks().findByName("reobf") != null
                || project.getExtensions().findByName("reobf") instanceof NamedDomainObjectContainer<?>);
    }

    private static void configureForge(Project project) {
        var reobf = project.getExtensions().findByName("reobf");
        var java = project.getExtensions().getByType(JavaPluginExtension.class);
        var main = java.getSourceSets().getByName("main");
        var splitter = new SplitterTasks(project, main);
        boolean includeJava25 = splitter.isLocal();
        configureJava(project, main::getCompileClasspath, includeJava25);
        var forgeTasks = new ForgeTasks(project, main, reobf, includeJava25);
        splitter.configure(forgeTasks.isPerJar());

        project.afterEvaluate(ignored -> {
            configureJarProperties(project, "jar");
            if (includeJava25) {
                configureJarProperties(project, "jarJava25");
            }
            SourceReplacements.configure(project, includeJava25);
            forgeTasks.configureLegacyReobf(includeJava25);
            splitter.registerBuilds(forgeTasks);
        });
    }

    private static void applyForgeBackend(Project project) {
        var pluginIds = new ArrayList<>(List.of("forge", "net.minecraftforge.gradle.forge"));
        if (project.getProviders().gradleProperty("forgeVersion").isPresent()) {
            pluginIds.addFirst("team.luxinfine.forge");
        }
        for (String id : pluginIds) {
            try {
                project.getPluginManager().apply(id);
                return;
            } catch (UnknownPluginException ignored) {
                // A standalone backend may be missing from the buildscript classpath.
            }
        }
        throw new GradleException("Apply ForgeGradle before MultiJavaForgePlugin, or add ForgeGradle to "
                + "buildscript.dependencies. For the hybrid plugin use team.luxinfine.forge and set forgeVersion.");
    }

    private static void configureJava(Project project, Callable<FileCollection> compileClasspath, boolean includeJava25) {
        var tasks = project.getTasks();
        tasks.withType(JavaCompile.class).configureEach(task -> task.getOptions().setEncoding("UTF-8"));
        tasks.named("compileJava", JavaCompile.class, task -> {
            task.setSourceCompatibility("8");
            task.setTargetCompatibility("8");
            task.getOptions().getRelease().set(task.getJavaCompiler().map(compiler ->
                    compiler.getMetadata().getLanguageVersion().asInt() >= 9 ? 8 : null));
        });
        tasks.named("jar", Jar.class, jar -> jar.getArchiveClassifier().set("j8"));

        if (includeJava25) {
            var toolchains = project.getExtensions().getByType(JavaToolchainService.class);
            var buildDir = project.getLayout().getBuildDirectory();
            var sourceMain = tasks.named("sourceMainJava");
            var classes = buildDir.dir("classes/java25/main");
            var compileJava25 = tasks.register("compileJava25", JavaCompile.class, task -> {
                task.dependsOn(sourceMain);
                task.setSource(sourceMain.map(source -> source.getOutputs().getFiles()));
                task.setClasspath(project.files(compileClasspath));
                task.getDestinationDirectory().set(classes);
                task.getJavaCompiler().set(toolchains.compilerFor(spec ->
                        spec.getLanguageVersion().set(JavaLanguageVersion.of(25))));
                task.setSourceCompatibility("8");
                task.setTargetCompatibility("25");
            });

            tasks.register("jarJava25", Jar.class, jar -> {
                jar.dependsOn(compileJava25);
                jar.from(classes, tasks.named("processResources"));
                jar.getArchiveClassifier().set("j25");
            });
        }
    }

    private static void configureJarProperties(Project project, String taskName) {
        var ext = project.getExtensions().getExtraProperties();
        var attributes = ext.has("manifestAttributes") ? ext.get("manifestAttributes") : null;
        var excludes = ext.has("jarExcludes") ? ext.get("jarExcludes") : null;
        if (attributes == null && excludes == null) {
            return;
        }
        project.getTasks().named(taskName, Jar.class, jar -> {
            if (attributes instanceof Map<?, ?> map && !map.isEmpty()) {
                var entries = new java.util.LinkedHashMap<String, Object>();
                map.forEach((key, value) -> entries.put(key.toString(), value));
                jar.getManifest().attributes(entries);
            }
            if (excludes instanceof Iterable<?> patterns) {
                for (var pattern : patterns) {
                    exclude(jar, pattern);
                }
            } else if (excludes != null) {
                exclude(jar, excludes);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static void exclude(Jar jar, Object pattern) {
        if (pattern instanceof Closure<?> closure) {
            jar.exclude(closure);
        } else if (pattern instanceof Spec<?> spec) {
            jar.exclude((Spec<FileTreeElement>) spec);
        } else if (pattern instanceof String[] strings) {
            jar.exclude(strings);
        } else {
            jar.exclude(pattern.toString());
        }
    }
}
