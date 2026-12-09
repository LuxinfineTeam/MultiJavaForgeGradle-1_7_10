package team.luxinfine.gradle


import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.regex.Matcher
import java.util.regex.Pattern
import java.util.stream.Collectors

import org.gradle.api.GradleException
import org.gradle.api.NamedDomainObjectContainer
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.plugins.UnknownPluginException
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.bundling.Jar
import org.gradle.jvm.toolchain.JavaLanguageVersion

class MultiJavaForgePlugin implements Plugin<Project> {

    @Override
    void apply(Project project) {
        applyForgeBackend(project)
        def reobfContainer = project.extensions.findByName('reobf')
        boolean singleReobf = reobfContainer instanceof NamedDomainObjectContainer

        def useLocalSplitter = checkLocalSplitter(project)

        configureJava(project)
        configureJars(project, useLocalSplitter)
        def reobfTasks = singleReobf
            ? configureSingleReobf(project, reobfContainer, useLocalSplitter)
            : [j8: project.tasks.named('reobf'), j25: project.tasks.named('reobf')]

        if (useLocalSplitter) {
            configureSplitter(project, singleReobf)
        } else {
            configurePublicSplitterPlugin(project)
        }

        project.afterEvaluate {
            configureManifest(project, useLocalSplitter)
            configureExcludes(project, useLocalSplitter)
            configureReplacements(project, useLocalSplitter)
            if (!singleReobf) {
                configureLegacyReobf(project, useLocalSplitter)
            }
            if (useLocalSplitter) {
                configureSplitterTasks(project, reobfTasks)
                configureProfileTasks(project)
                configureMultiBuild(project, true)
            } else {
                hidePublicPluginTasks(project)
                configurePublicSplitterTasks(project, reobfTasks.j8)
                configureMultiBuild(project, false)
            }
        }
    }

    private static void applyForgeBackend(Project project) {
        if (project.extensions.findByName('minecraft') != null
                && (project.tasks.findByName('reobf') != null || project.extensions.findByName('reobf') != null)) {
            return
        }

        // Prefer the hybrid selector on the buildscript classpath, but allow direct
        // standalone FG1 and FG2 projects to keep their existing Forge plugin IDs.
        def pluginIds = ['forge', 'net.minecraftforge.gradle.forge']
        if (project.providers.gradleProperty('forgeVersion').isPresent()) {
            pluginIds.add(0, 'team.luxinfine.forge')
        }
        for (String id : pluginIds) {
            try {
                project.pluginManager.apply(id)
                return
            } catch (UnknownPluginException ignored) {
                // A backend artifact is provided by the consuming build, not this wrapper.
            }
        }
        throw new GradleException('Apply ForgeGradle before MultiJavaForgePlugin, or add ForgeGradle to '
            + 'buildscript.dependencies. For the hybrid plugin use team.luxinfine.forge and set forgeVersion.')
    }

    private static Map configureSingleReobf(Project project, NamedDomainObjectContainer container, boolean includeJava25) {
        // FG2's factory registers afterEvaluate callbacks per jar; register this
        // extra entry here, not from our own afterEvaluate action.
        def variants = [j8: project.tasks.named('reobfJar')]
        if (includeJava25) {
            def java25 = container.maybeCreate('jarJava25')
            java25.setClasspath(project.sourceSets.main.compileClasspath)
            variants.j25 = project.tasks.named('reobfJarJava25')
        }

        // FG2 remaps in-place, and local JarSplitter can remove the input.
        // Never feed an already remapped JAR back into a fresh reobf invocation.
        project.tasks.named('jar', Jar) { outputs.upToDateWhen { false } }
        if (includeJava25) {
            project.tasks.named('jarJava25', Jar) { outputs.upToDateWhen { false } }
        }
        variants
    }

    private static void configureJava(Project project) {
        project.tasks.withType(JavaCompile).configureEach {
            options.encoding = 'UTF-8'
        }
        project.tasks.named('compileJava', JavaCompile) {
            sourceCompatibility = '8'
            targetCompatibility = '8'
            // Gradle itself runs on a recent JDK, but legacy projects can still
            // select javac 8 for this task, which does not support --release.
            options.release.set(javaCompiler.map { compiler ->
                compiler.metadata.languageVersion.asInt() >= 9 ? 8 : null
            })
        }
    }

    private static void configureJars(Project project, boolean createJava25) {
        project.tasks.named('jar', Jar) {
            archiveClassifier = 'j8'
        }

        if (createJava25) {
            def sourceMain = project.tasks.named('sourceMainJava')
            project.tasks.register('compileJava25', JavaCompile) {
                dependsOn sourceMain
                source = sourceMain.map { it.outputs.files }
                classpath = project.files {
                    project.sourceSets.main.compileClasspath
                }
                destinationDirectory = project.layout.buildDirectory.dir('classes/java25/main')
                javaCompiler = project.javaToolchains.compilerFor {
                    languageVersion = JavaLanguageVersion.of(25)
                }
                sourceCompatibility = '8'
                targetCompatibility = '25'
                options.encoding = 'UTF-8'
            }

            project.tasks.register('jarJava25', Jar) {
                dependsOn 'compileJava25'

                from(project.layout.buildDirectory.dir('classes/java25/main'))
                from(project.tasks.named('processResources'))

                archiveClassifier = 'j25'
            }
        }
    }

    private static void configureManifest(Project project, boolean includeJava25) {
        if (!project.hasProperty('manifestAttributes'))
            return

        def manifestAttributes = project.ext.manifestAttributes

        if (manifestAttributes.isEmpty())
            return

        project.tasks.named('jar', Jar) {
            manifest {
                attributes manifestAttributes
            }
        }

        if (includeJava25) {
            project.tasks.named('jarJava25', Jar) {
                manifest {
                    attributes manifestAttributes
                }
            }
        }
    }

    private static void configureExcludes(Project project, boolean includeJava25) {
        if (!project.hasProperty('jarExcludes'))
            return

        def jarExcludes = project.ext.jarExcludes

        if (jarExcludes instanceof List && jarExcludes.isEmpty())
            return

        project.tasks.named('jar', Jar) {
            if (jarExcludes instanceof List) {
                jarExcludes.each { pattern ->
                    exclude pattern
                }
            } else {
                exclude jarExcludes
            }
        }

        if (includeJava25) {
            project.tasks.named('jarJava25', Jar) {
                if (jarExcludes instanceof List) {
                    jarExcludes.each { pattern ->
                        exclude pattern
                    }
                } else {
                    exclude jarExcludes
                }
            }
        }
    }

    private static void configureReplacements(Project project, boolean includeJava25) {
        // Check if replacements are configured via ext
        if (!project.hasProperty('replace'))
            return

        def replaceConfig = project.ext.replace

        // Parse replacement configuration
        def replacements = [:]
        def includes = []

        if (replaceConfig instanceof Map) {
            // Format: ext.replace = ['@VERSION@': project.version, '@MC@': '1.7.10']
            replacements.putAll(replaceConfig)
        } else if (replaceConfig instanceof List) {
            // Format: ext.replace = [['@VERSION@', project.version], ['@MC@', '1.7.10']]
            replaceConfig.each { item ->
                if (item instanceof List && item.size() >= 2) {
                    replacements.put(item[0], item[1])
                } else if (item instanceof Map) {
                    replacements.putAll(item)
                }
            }
        } else {
            project.logger.warn("Invalid replace format. Use Map or List of pairs.")
            return
        }

        // Get includes from ext.replaceIn if available
        if (project.hasProperty('replaceIn')) {
            def replaceIn = project.ext.replaceIn
            if (replaceIn instanceof String) {
                includes.add(replaceIn)
            } else if (replaceIn instanceof List) {
                includes.addAll(replaceIn)
            }
        }

        // If no replacements configured, skip
        if (replacements.isEmpty()) {
            return
        }

        project.logger.lifecycle('=== Configuring source replacements ===')
        project.logger.lifecycle("Replacements: ${replacements}")
        project.logger.lifecycle("Includes: ${includes.isEmpty() ? 'all files' : includes}")

        // Resolve replacements (handle closures)
        def resolvedReplacements = [:]
        replacements.each { key, value ->
            if (key == null || value == null) {
                return
            }

            def resolvedValue = value
            while (resolvedValue instanceof Closure) {
                resolvedValue = resolvedValue.call()
            }

            resolvedReplacements.put(Pattern.quote(key.toString()), resolvedValue.toString())
        }

        // Create temporary source directories for processed sources
        def tempSourceDir8 = project.layout.buildDirectory.dir('sources/java8').get().asFile
        def tempSourceDir25 = includeJava25 ? project.layout.buildDirectory.dir('sources/java25').get().asFile : null

        // Both ForgeGradle lines already stage sources and apply minecraft.replace.
        // Apply these additional substitutions to that output, not the raw sources.
        def sourceMain = project.tasks.named('sourceMainJava')
        def compileJava8 = project.tasks.named('compileJava', JavaCompile)
        compileJava8.configure {
            inputs.property('multiJavaForgeReplacements', resolvedReplacements)
            inputs.property('multiJavaForgeReplaceIn', includes)
            doFirst {
                // Copy and process sources to temp directory
                copyAndProcessSources(project, sourceMain.get().outputs.files.files, tempSourceDir8, resolvedReplacements, includes, 'Java 8')
                // Update source to use processed sources
                source = project.fileTree(tempSourceDir8)
            }
        }

        // Apply replacements to Java 25 sources before compilation if needed
        if (includeJava25) {
            def compileJava25 = project.tasks.named('compileJava25', JavaCompile)
            compileJava25.configure {
                inputs.property('multiJavaForgeReplacements', resolvedReplacements)
                inputs.property('multiJavaForgeReplaceIn', includes)
                doFirst {
                    // Copy and process sources to temp directory
                    copyAndProcessSources(project, sourceMain.get().outputs.files.files, tempSourceDir25, resolvedReplacements, includes, 'Java 25')
                    // Update source to use processed sources
                    source = project.fileTree(tempSourceDir25)
                }
            }
        }
    }

    private static void copyAndProcessSources(Project project, Set<File> srcDirs, File outputDir, Map<String, String> replacements, List<String> includes, String target) {
        project.logger.lifecycle("Processing sources for ${target}...")

        // Clean output directory
        if (outputDir.exists()) {
            project.delete(outputDir)
        }
        outputDir.mkdirs()

        srcDirs.each { srcDir ->
            if (!srcDir.exists() || !srcDir.isDirectory()) {
                return
            }

            project.fileTree(srcDir).each { file ->
                def relativePath = srcDir.toPath().relativize(file.toPath()).toString()
                def outputFile = new File(outputDir, relativePath)

                // Create parent directories
                outputFile.parentFile.mkdirs()

                // Check if this is a Java file that should be processed
                if (file.name.endsWith('.java')) {
                    // Check if file should be processed
                    def shouldProcess = includes.isEmpty()
                    if (!shouldProcess) {
                        def filePath = file.canonicalPath.replace('\\', '/')
                        shouldProcess = includes.any { pattern ->
                            filePath.endsWith(pattern.replace('\\', '/'))
                        }
                    }

                    if (shouldProcess) {
                        // Read, process, and write
                        def content = file.getText('UTF-8')
                        def originalContent = content

                        // Apply all replacements
                        replacements.each { pattern, replacement ->
                            content = content.replaceAll(pattern, Matcher.quoteReplacement(replacement))
                        }

                        // Write processed content
                        outputFile.write(content, 'UTF-8')

                        if (content != originalContent) {
                            project.logger.info("Applied replacements to: ${relativePath}")
                        }
                    } else {
                        // Copy without processing
                        Files.copy(file.toPath(), outputFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    }
                } else {
                    // Copy non-Java files as-is
                    Files.copy(file.toPath(), outputFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }

        project.logger.lifecycle("Processed sources written to: ${outputDir}")
    }

    private static boolean checkLocalSplitter(Project project) {
        def splitterRepo = Paths.get(System.getProperty('user.home'), 'IDEA Projects', 'JarSplitter').toAbsolutePath()
        def splitterJar = splitterRepo.resolve('Main/JarSplitter-3.0.jar')

        if (Files.exists(splitterJar)) {
            project.logger.lifecycle('=== Local JarSplitter found ===')
            project.logger.lifecycle("Path: ${splitterJar}")
            return true
        } else {
            project.logger.lifecycle('=== Local JarSplitter not found ===')
            project.logger.lifecycle("Expected path: ${splitterJar}")
            project.logger.lifecycle('Using public JarSplitter plugin from JitPack')
            return false
        }
    }

    private static void configurePublicSplitterPlugin(Project project) {
        try {
            project.pluginManager.apply('team.luxinfine.jarsplitter')
            project.logger.lifecycle('Public JarSplitter plugin applied successfully')
        } catch (Exception e) {
            project.logger.warn("Error: ${e.message}")
        }
    }

    private static void configureSplitter(Project project, boolean singleReobf) {
        def splitterRepo = Paths.get(System.getProperty('user.home'), 'IDEA Projects', 'JarSplitter').toAbsolutePath()
        def splitterJar = splitterRepo.resolve('Main/JarSplitter-3.0.jar')
        def mappingsOverride = project.providers.gradleProperty('multiJavaForgeMappings')
        def genSrgs = mappingsOverride.isPresent() ? null : project.tasks.named('genSrgs')

        project.configurations {
            jarSplitterDependencies {
                canBeConsumed = false
                canBeResolved = true
                extendsFrom project.configurations.implementation
                extendsFrom project.configurations.compileOnly
            }
        }

        project.ext.multiJavaForgeCreateSplitterTask = {
            String taskName,
            def jarTask,
            def reobfTask ->
                project.tasks.register(taskName, JavaExec) {
                    dependsOn reobfTask
                    if (genSrgs != null) {
                        dependsOn genSrgs
                    }
                    group = 'build'
                    classpath = project.files(splitterJar)

                    doFirst {
                        File mappingsFile = genSrgs != null
                            ? genSrgs.get().mcpToSrg
                            : project.file(mappingsOverride.get())
                        def mappingsPath = mappingsFile.toPath().toAbsolutePath().normalize()
                        if (!Files.isRegularFile(mappingsPath) || !Files.isReadable(mappingsPath)) {
                            def source = genSrgs != null ? genSrgs.get().path : '-PmultiJavaForgeMappings'
                            throw new GradleException("JarSplitter MCP -> SRG mappings from ${source} are missing or unreadable: ${mappingsPath}")
                        }

                        def builtJar = jarTask.archiveFile.get().asFile
                        def depsFile = Files.createTempFile('JarSplitter', '.tmp')
                        def depends = new HashSet<String>()

                        try {
                            project.configurations.jarSplitterDependencies.resolve().each { depends.add(it.toString()) }
                            if (singleReobf) {
                                // FG2 separates the game/library dependencies from implementation.
                                project.sourceSets.main.compileClasspath.files.each { depends.add(it.toString()) }
                                def clientDeps = project.configurations.findByName('forgeGradleMcDepsClient')
                                if (clientDeps?.canBeResolved) {
                                    clientDeps.files.each { depends.add(it.toString()) }
                                }
                            }
                        } catch (Throwable t) {
                            t.printStackTrace()
                        }

                        def propertiesList = new ArrayList<String>()
                        def properties = new Properties()

                        def propertiesFile = project.file('gradle.properties')
                        if (propertiesFile.isFile()) {
                            propertiesFile.withInputStream { properties.load(it) }
                        }
                        properties.propertyNames().each { propertiesList.add(it.toString() + '=' + properties.getProperty(it.toString())) }

                        // Добавляем профиль если он установлен
                        if (project.ext.has('Profile') && project.ext.Profile) {
                            propertiesList.add('Modules.ModuleBuildSystem.Profile=' + project.ext.Profile)
                        }

                        propertiesList.add('BuildPath=' + builtJar.absolutePath)
                        propertiesList.add('SourcesDir=' + project.sourceSets.main.java.srcDirs[0])
                        propertiesList.add('DependenciesPaths=' + depends.stream().filter {it.toString().endsWith('.jar')}.collect(Collectors.joining(';')))
                        propertiesList.add('MCMappingsPath=' + mappingsPath)
                        project.logger.info("JarSplitter MCP -> SRG mappings: ${mappingsPath}")

                        Files.write(depsFile, propertiesList)

                        args = [depsFile.toString()]

                        def profileInfo = (project.ext.has('Profile') && project.ext.Profile) ? " with profile ${project.ext.Profile}" : ''

                        project.logger.lifecycle('')
                        project.logger.lifecycle('========================================')
                        project.logger.lifecycle("Running JarSplitter${profileInfo}")
                        project.logger.lifecycle("Input: ${builtJar}")
                        project.logger.lifecycle('========================================')
                    }
                }
        }
    }

    private static void configureLegacyReobf(Project project, boolean includeJava25) {
        def reobfTask = project.tasks.getByName('reobf')

        project.logger.lifecycle('=== Adding jars to reobf ===')

        // ForgeGradle automatically adds 'jar' task to reobf, so we don't add it manually
        // Only add jarJava25 if needed

        if (includeJava25) {
            def java25Jar = project.tasks.getByName('jarJava25')
            reobfTask.reobf(java25Jar) { artifactSpec ->
                artifactSpec.setClasspath(project.sourceSets.main.compileClasspath)
            }
        }

        project.logger.lifecycle("Reobf artifacts count: " + reobfTask.getObfuscated().size())

        reobfTask.getObfuscated().each { artifact ->
            project.logger.lifecycle("  Input: ${artifact.getToObf()}")
            project.logger.lifecycle("  Output: ${artifact.getFile()}")
            try {
                project.logger.lifecycle("  Classpath: " + (artifact.classpath != null ? artifact.classpath.files.size() + ' files' : 'null'))
            } catch(ignored) {
                project.logger.lifecycle("  Classpath: <unresolved>")
            }
        }
    }

    private static void hidePublicPluginTasks(Project project) {
        // Hide public plugin tasks as they are confusing when only j8 is supported
        ['buildAll', 'buildClient', 'buildServer', 'buildDev'].each { taskName ->
            try {
                project.tasks.named(taskName).configure {
                    group = null  // Remove from task list
                }
            } catch (Exception e) {
                // Task doesn't exist, ignore
            }
        }
        project.logger.lifecycle('Public JarSplitter plugin tasks hidden (only j8 build supported without local splitter)')
    }

    private static void configurePublicSplitterTasks(Project project, reobfTask) {
        def java8Jar = project.tasks.getByName('jar')

        // Only create task for Java 8 - public plugin doesn't support multiple jars
        def useSplitterJ8 = project.tasks.register('useSplitterJ8') {
            group = 'build'
            description = 'Runs public JarSplitter plugin buildAll for Java 8 jar'

            dependsOn reobfTask

            doFirst {
                project.logger.lifecycle('')
                project.logger.lifecycle('========================================')
                project.logger.lifecycle('Running public JarSplitter for Java 8')
                project.logger.lifecycle("Input: ${java8Jar.archiveFile.get().asFile}")
                project.logger.lifecycle('========================================')
            }
        }

        // Add dependency on buildAll for j8
        try {
            def buildAllTask = project.tasks.named('buildAll')
            useSplitterJ8.configure { dependsOn buildAllTask }
            ['buildAll', 'buildClient', 'buildServer', 'buildDev'].each { taskName ->
                project.tasks.findByName(taskName)?.mustRunAfter(reobfTask)
            }
            project.logger.lifecycle('JarSplitter buildAll task configured for Java 8')
        } catch (Exception e) {
            project.logger.warn("buildAll task not found: ${e.message}")
        }

        project.logger.lifecycle('NOTE: Java 25 build requires local JarSplitter')
    }

    private static void configureSplitterTasks(Project project, Map reobfTasks) {
        def java8Jar = project.tasks.getByName('jar')
        def java25Jar = project.tasks.getByName('jarJava25')
        project.ext.multiJavaForgeCreateSplitterTask('useSplitterJ8', java8Jar, reobfTasks.j8)
        project.ext.multiJavaForgeCreateSplitterTask('useSplitterJ25', java25Jar, reobfTasks.j25)
    }

    private static void configureProfileTasks(Project project) {
        def profilesDir = project.file('BuildProfiles')

        if (!profilesDir.exists() || !profilesDir.isDirectory()) {
            project.logger.lifecycle('BuildProfiles directory not found, skipping profile tasks')
            return
        }

        // Инициализация свойства Profile
        if (!project.ext.has('Profile')) {
            project.ext.set('Profile', '')
        }

        def profileFiles = profilesDir.listFiles({ f -> f.name.endsWith('.yml') } as FileFilter)

        if (profileFiles == null || profileFiles.length == 0) {
            project.logger.lifecycle('No profile files found in BuildProfiles')
            return
        }

        profileFiles.each { profileFile ->
            def profileName = profileFile.name.replace('.yml', '')
            def taskName = profileName.capitalize()
            def profilePath = "BuildProfiles/${profileFile.name}"

            // Создаем задачу профиля, которая запускает multiBuild с установленным профилем
            project.tasks.register(taskName) {
                group = 'build profiles'
                description = "Build with profile ${profileFile.name} (Java 8 + Java 25)"

                // Устанавливаем профиль в configure, чтобы он был доступен до выполнения зависимостей
                project.gradle.taskGraph.whenReady { taskGraph ->
                    if (taskGraph.hasTask(":${taskName}")) {
                        project.ext.set('Profile', profilePath)
                        project.logger.lifecycle('')
                        project.logger.lifecycle('========================================')
                        project.logger.lifecycle("Building with profile: ${profilePath}")
                        project.logger.lifecycle('========================================')
                    }
                }

                dependsOn 'multiBuild'
            }

            project.logger.lifecycle("Registered profile task: ${taskName}")
        }
    }

    private static void configureMultiBuild(Project project, boolean useLocalSplitter) {
        project.tasks.register('multiBuild') {
            group = 'build'

            if (useLocalSplitter) {
                dependsOn 'useSplitterJ8'
                dependsOn 'useSplitterJ25'
                description = 'Builds Java 8 and Java 25 versions, reobfs them and runs JarSplitter'
            } else {
                dependsOn 'useSplitterJ8'
                description = 'Builds Java 8 version, reobfs it and runs JarSplitter (Java 25 requires local JarSplitter)'
            }

            doLast {
                def java8Jar = project.tasks.named('jar')
                project.logger.lifecycle('')
                project.logger.lifecycle('========================================')
                project.logger.lifecycle('Полная сборка завершена:')
                project.logger.lifecycle("  Java 8:  " + java8Jar.get().archiveFile.get().asFile)

                if (useLocalSplitter) {
                    def java25Jar = project.tasks.named('jarJava25')
                    project.logger.lifecycle("  Java 25: " + java25Jar.get().archiveFile.get().asFile)
                    project.logger.lifecycle("  Splitter: Local JarSplitter")
                } else {
                    project.logger.lifecycle("  Java 25: SKIPPED (requires local JarSplitter)")
                    project.logger.lifecycle("  Splitter: Public plugin from JitPack (j8 only)")
                }
                project.logger.lifecycle('========================================')
            }
        }
    }
}