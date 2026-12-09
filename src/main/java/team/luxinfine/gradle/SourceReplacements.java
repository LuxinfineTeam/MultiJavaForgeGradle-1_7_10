package team.luxinfine.gradle;

import groovy.lang.Closure;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.api.tasks.compile.JavaCompile;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

final class SourceReplacements {
    private SourceReplacements() {}

    static void configure(Project project, boolean includeJava25) {
        var ext = project.getExtensions().getExtraProperties();
        if (!ext.has("replace")) {
            return;
        }
        var raw = new LinkedHashMap<Object, Object>();
        var value = ext.get("replace");
        if (value instanceof Map<?, ?> map) {
            raw.putAll(map);
        } else if (value instanceof List<?> list) {
            for (var entry : list) {
                if (entry instanceof List<?> pair && pair.size() >= 2) {
                    raw.put(pair.get(0), pair.get(1));
                } else if (entry instanceof Map<?, ?> map) {
                    raw.putAll(map);
                }
            }
        } else {
            project.getLogger().warn("Invalid replace format. Use Map or List of pairs.");
            return;
        }

        var includes = new ArrayList<String>();
        if (ext.has("replaceIn")) {
            var filter = ext.get("replaceIn");
            if (filter instanceof CharSequence path) {
                includes.add(path.toString());
            } else if (filter instanceof List<?> paths) {
                paths.forEach(path -> includes.add(path.toString()));
            }
        }

        var replacements = new LinkedHashMap<String, String>();
        raw.forEach((key, replacement) -> {
            if (key == null || replacement == null) {
                return;
            }
            // Keep accepting lazy Groovy DSL values without compiling the plugin with Groovy.
            Object resolved = replacement;
            while (resolved instanceof Closure<?> closure) {
                resolved = closure.call();
            }
            replacements.put(key.toString(), String.valueOf(resolved));
        });
        if (replacements.isEmpty()) {
            return;
        }

        var tasks = project.getTasks();
        var sourceMain = tasks.named("sourceMainJava");
        configureCompile(project, tasks.named("compileJava", JavaCompile.class), sourceMain,
                "java8", replacements, includes);
        if (includeJava25) {
            configureCompile(project, tasks.named("compileJava25", JavaCompile.class), sourceMain,
                    "java25", replacements, includes);
        }
    }

    private static void configureCompile(Project project, TaskProvider<JavaCompile> compiler,
                                         TaskProvider<Task> sourceMain, String variant,
                                         Map<String, String> replacements, List<String> includes) {
        var dir = project.getLayout().getBuildDirectory().dir("sources/" + variant);
        compiler.configure(task -> {
            task.getInputs().property("multiJavaForgeReplacements", replacements);
            task.getInputs().property("multiJavaForgeReplaceIn", includes);
            task.doFirst(ignored -> {
                var output = dir.get().getAsFile();
                // Both Forge backends stage sources and apply minecraft.replace first.
                copySources(project, sourceMain.get().getOutputs().getFiles().getFiles(),
                        output, replacements, includes);
                task.setSource(project.fileTree(output));
            });
        });
    }

    private static void copySources(Project project, Set<File> inputs, File output,
                                    Map<String, String> replacements, List<String> includes) {
        project.delete(output);
        try {
            Files.createDirectories(output.toPath());
            for (File input : inputs) {
                if (!input.isDirectory()) {
                    continue;
                }
                for (File file : project.fileTree(input)) {
                    var path = file.toPath();
                    var dest = output.toPath().resolve(input.toPath().relativize(path));
                    Files.createDirectories(dest.getParent());
                    boolean selected = file.getName().endsWith(".java") && (includes.isEmpty()
                            || matches(file, includes));
                    if (selected) {
                        String text = Files.readString(path);
                        for (var entry : replacements.entrySet()) {
                            text = text.replace(entry.getKey(), entry.getValue());
                        }
                        Files.writeString(dest, text);
                    } else {
                        Files.copy(path, dest, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot stage sources in " + output, e);
        }
    }

    private static boolean matches(File file, List<String> includes) throws IOException {
        var path = file.getCanonicalPath().replace('\\', '/');
        return includes.stream().anyMatch(path::endsWith);
    }
}
