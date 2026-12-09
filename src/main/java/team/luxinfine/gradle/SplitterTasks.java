package team.luxinfine.gradle;

import groovy.lang.Closure;
import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.artifacts.Configuration;
import org.gradle.api.tasks.JavaExec;
import org.gradle.api.tasks.SourceSet;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.bundling.Jar;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.stream.Collectors;

final class SplitterTasks {
    private static final String PROFILE = "Profile";
    private static final String MAPPINGS_OVERRIDE = "multiJavaForgeMappings";
    private static final String JAVA8_SPLITTER = "useSplitterJ8";
    private static final String JAVA25_SPLITTER = "useSplitterJ25";
    private static final String MULTI_BUILD = "multiBuild";
    private static final List<String> PUBLIC_TASKS = List.of("buildAll", "buildClient", "buildServer", "buildDev");

    private final Project project;
    private final SourceSet main;
    private final Path splitterJar;
    private final boolean local;
    private Configuration dependencies;

    SplitterTasks(Project project, SourceSet main) {
        this.project = project;
        this.main = main;
        splitterJar = Path.of(System.getProperty("user.home"), "IDEA Projects", "JarSplitter", "Main",
                "JarSplitter-3.0.jar").toAbsolutePath();
        local = Files.exists(splitterJar);
        project.getLogger().lifecycle(local ? "Local JarSplitter: " + splitterJar
                : "Local JarSplitter not found at " + splitterJar + "; using the public plugin");
    }

    boolean isLocal() {
        return local;
    }

    void configure(boolean perJar) {
        if (!local) {
            try {
                project.getPluginManager().apply("team.luxinfine.jarsplitter");
            } catch (Exception e) {
                project.getLogger().warn("Could not apply public JarSplitter: {}", e.getMessage());
            }
            return;
        }

        var configurations = project.getConfigurations();
        dependencies = configurations.create("jarSplitterDependencies", config -> {
            config.setCanBeConsumed(false);
            config.setCanBeResolved(true);
            config.extendsFrom(configurations.getByName("implementation"), configurations.getByName("compileOnly"));
        });

        // Preserve the existing hook for Groovy build scripts that create extra splitter tasks.
        project.getExtensions().getExtraProperties().set("multiJavaForgeCreateSplitterTask",
                new Closure<TaskProvider<JavaExec>>(project) {
                    public TaskProvider<JavaExec> doCall(String name, Jar jar, Object reobf) {
                        return registerLocal(name, project.getTasks().named(jar.getName(), Jar.class), reobf, perJar);
                    }

                    public TaskProvider<JavaExec> doCall(String name, TaskProvider<Jar> jar, Object reobf) {
                        return registerLocal(name, jar, reobf, perJar);
                    }
                });
    }

    void registerBuilds(ForgeTasks forge) {
        var tasks = project.getTasks();
        var java8 = tasks.named("jar", Jar.class);
        if (local) {
            var java25 = tasks.named("jarJava25", Jar.class);
            var splitter8 = registerLocal(JAVA8_SPLITTER, java8, forge.java8, forge.isPerJar());
            var splitter25 = registerLocal(JAVA25_SPLITTER, java25, forge.java25, forge.isPerJar());
            registerMultiBuild(java8, java25, splitter8, splitter25);
            registerProfiles();
        } else {
            var splitter8 = registerPublic(java8, forge.java8);
            registerMultiBuild(java8, null, splitter8, null);
        }
    }

    private TaskProvider<JavaExec> registerLocal(String name, TaskProvider<Jar> jar, Object reobf, boolean perJar) {
        var mappingsOverride = project.getProviders().gradleProperty(MAPPINGS_OVERRIDE);
        var genSrgs = mappingsOverride.isPresent() ? null : project.getTasks().named("genSrgs");
        return project.getTasks().register(name, JavaExec.class, task -> {
            task.setGroup("build");
            task.dependsOn(reobf);
            if (genSrgs != null) {
                task.dependsOn(genSrgs);
            }
            task.setClasspath(project.files(splitterJar.toFile()));
            task.doFirst(ignored -> {
                File mappingsFile = genSrgs == null ? project.file(mappingsOverride.get())
                        : ForgeTasks.mappings(genSrgs.get());
                var path = mappingsFile.toPath().toAbsolutePath().normalize();
                if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
                    String source = genSrgs == null ? "-P" + MAPPINGS_OVERRIDE : genSrgs.get().getPath();
                    throw new GradleException("JarSplitter MCP -> SRG mappings from " + source
                            + " are missing or unreadable: " + path);
                }

                var input = archive(jar);
                var config = writeConfig(input, path, perJar);
                task.setArgs(List.of(config.toString()));
                project.getLogger().info("JarSplitter MCP -> SRG mappings: {}", path);
                project.getLogger().lifecycle("Running JarSplitter: {}", input);
            });
        });
    }

    private Path writeConfig(File input, Path mappings, boolean perJar) {
        var properties = new Properties();
        try {
            var propertiesFile = project.file("gradle.properties").toPath();
            if (Files.isRegularFile(propertiesFile)) {
                try (var stream = Files.newInputStream(propertiesFile)) {
                    properties.load(stream);
                }
            }

            var lines = new ArrayList<String>();
            for (String name : properties.stringPropertyNames()) {
                lines.add(name + "=" + properties.getProperty(name));
            }

            var ext = project.getExtensions().getExtraProperties();
            if (ext.has(PROFILE)) {
                var value = ext.get(PROFILE);
                if (value != null && !value.toString().isBlank()) {
                    lines.add("Modules.ModuleBuildSystem.Profile=" + value);
                }
            }

            var jars = new LinkedHashSet<>(dependencies.resolve());
            if (perJar) {
                // FG2 separates the game/library dependencies from implementation.
                jars.addAll(main.getCompileClasspath().getFiles());
                var clientDeps = project.getConfigurations().findByName("forgeGradleMcDepsClient");
                if (clientDeps != null && clientDeps.isCanBeResolved()) {
                    jars.addAll(clientDeps.getFiles());
                }
            }
            lines.add("BuildPath=" + input.getAbsolutePath());
            lines.add("SourcesDir=" + main.getJava().getSrcDirs().iterator().next());
            lines.add("DependenciesPaths=" + jars.stream().map(File::toString)
                    .filter(path -> path.endsWith(".jar")).collect(Collectors.joining(";")));
            lines.add("MCMappingsPath=" + mappings);

            return Files.write(Files.createTempFile("JarSplitter", ".tmp"), lines);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot prepare JarSplitter configuration for " + input, e);
        }
    }

    private TaskProvider<Task> registerPublic(TaskProvider<Jar> jar, TaskProvider<Task> reobf) {
        var tasks = project.getTasks();
        var splitter = tasks.register(JAVA8_SPLITTER, task -> {
            task.setGroup("build");
            task.setDescription("Runs public JarSplitter plugin buildAll for Java 8 jar");
            task.dependsOn(reobf);
            task.doFirst(ignored -> project.getLogger().lifecycle("Running public JarSplitter: {}", archive(jar)));
        });
        if (tasks.getNames().contains("buildAll")) {
            splitter.configure(task -> task.dependsOn(tasks.named("buildAll")));
            for (String name : PUBLIC_TASKS) {
                if (tasks.getNames().contains(name)) {
                    tasks.named(name).configure(task -> {
                        task.setGroup(null);
                        task.mustRunAfter(reobf);
                    });
                }
            }
        } else {
            project.getLogger().warn("Public JarSplitter task buildAll was not found");
        }
        project.getLogger().lifecycle("Java 25 build requires local JarSplitter");
        return splitter;
    }

    private void registerMultiBuild(TaskProvider<Jar> java8, TaskProvider<Jar> java25,
                                    TaskProvider<? extends Task> splitter8,
                                    TaskProvider<? extends Task> splitter25) {
        project.getTasks().register(MULTI_BUILD, task -> {
            task.setGroup("build");
            task.dependsOn(splitter8);
            if (splitter25 == null) {
                task.setDescription("Builds and splits the Java 8 JAR (Java 25 requires local JarSplitter)");
            } else {
                task.dependsOn(splitter25);
                task.setDescription("Builds and splits the Java 8 and Java 25 JARs");
            }
            task.doLast(ignored -> {
                project.getLogger().lifecycle("Java 8:  {}", archive(java8));
                if (java25 != null) {
                    project.getLogger().lifecycle("Java 25: {}", archive(java25));
                }
            });
        });
    }

    private void registerProfiles() {
        var directory = project.file("BuildProfiles");
        var profiles = directory.listFiles(file -> file.isFile() && file.getName().endsWith(".yml"));
        if (profiles == null) {
            return;
        }
        var ext = project.getExtensions().getExtraProperties();
        if (!ext.has(PROFILE)) {
            ext.set(PROFILE, "");
        }

        for (File profile : profiles) {
            var fileName = profile.getName();
            var name = fileName.substring(0, fileName.length() - 4);
            var taskName = name.isEmpty() ? name : Character.toUpperCase(name.charAt(0)) + name.substring(1);
            project.getTasks().register(taskName, task -> {
                task.setGroup("build profiles");
                task.setDescription("Build with profile " + fileName + " (Java 8 + Java 25)");
                task.dependsOn(MULTI_BUILD);

                project.getGradle().getTaskGraph().whenReady(graph -> {
                    if (graph.hasTask(task)) {
                        var profilePath = "BuildProfiles/" + fileName;
                        ext.set(PROFILE, profilePath);
                        project.getLogger().lifecycle("Building with profile: {}", profilePath);
                    }
                });
            });
        }
    }

    private static File archive(TaskProvider<Jar> task) {
        return task.get().getArchiveFile().get().getAsFile();
    }
}
