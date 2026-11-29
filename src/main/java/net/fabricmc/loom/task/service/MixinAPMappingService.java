/*
 * This file is part of fabric-loom, licensed under the MIT License (MIT).
 *
 * Copyright (c) 2024 FabricMC
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package net.fabricmc.loom.task.service;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.Classpath;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.SourceSet;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.loom.LoomGradleExtension;
import net.fabricmc.loom.LoomNoRemapGradlePlugin;
import net.fabricmc.loom.build.mixin.AnnotationProcessorInvoker;
import net.fabricmc.loom.extension.MixinExtension;
import net.fabricmc.loom.internal.LoomProjectData;
import net.fabricmc.loom.util.TinyRemapperHelper;
import net.fabricmc.loom.util.gradle.GradleUtils;
import net.fabricmc.loom.util.gradle.SourceSetHelper;
import net.fabricmc.loom.util.service.Service;
import net.fabricmc.loom.util.service.ServiceFactory;
import net.fabricmc.loom.util.service.ServiceType;
import net.fabricmc.tinyremapper.IMappingProvider;

public class MixinAPMappingService extends Service<MixinAPMappingService.Options> {
	public static final ServiceType<Options, MixinAPMappingService> TYPE = new ServiceType<>(Options.class, MixinAPMappingService.class);

	// Again look into what the result of changing this would be.
	private static final boolean USE_ALL_SOURCE_SETS = true;
	private static final Logger LOGGER = LoggerFactory.getLogger(MixinAPMappingService.class);

	public interface Options extends Service.Options {
		@Classpath // We need to depend on all the outputs, as we don't know if the mixin mapping will exist at the time of task creation
		ConfigurableFileCollection getCompileOutputs();
		@Input
		Property<String> getMixinMappingFileName();
		@Input
		Property<String> getFrom();
		@Input
		Property<String> getTo();
	}

	/**
	 * 收集用于 Mixin AP 的映射来源.
	 *
	 * <p>两种模式覆盖的项目集合不同，这是隔离模式下的已知取舍（不是等价实现）：
	 *
	 * <ul>
	 *     <li>非隔离模式用 {@link GradleUtils#allLoomProjects} 遍历<b>整个构建</b>中 mappingId 相同的
	 *         Loom 项目。它需要读其它项目的扩展状态，在 Isolated Projects 下是不允许的；
	 *     <li>隔离模式只覆盖<b>当前项目</b>与 {@link LoomProjectData#getDependencies(Project)} 得到的
	 *         runtime/compileClasspath 上的<b>直接</b> {@code ProjectDependency}（同样按 mappingId 过滤）。
	 *         DTO 里没有依赖图，不读别的项目就无法递归展开传递依赖。
	 * </ul>
	 *
	 * <p>后果：若项目 A 通过 B 间接依赖 C，隔离模式下 C 的 mixin 映射不会被纳入，
	 * A 重映射出的 refmap 可能与普通模式不同；直接依赖的场景不受影响。
	 * 需要完整覆盖时请关闭 Isolated Projects，或把 C 也声明成直接依赖。
	 *
	 * @param thisProject 当前项目
	 * @param from 源命名空间
	 * @param to 目标命名空间
	 * @return 每个（项目，源集）组合一份选项的惰性提供者
	 */
	public static Provider<List<Options>> createOptions(Project thisProject, Provider<String> from, Provider<String> to) {
		final LoomGradleExtension thisExtension = LoomGradleExtension.get(thisProject);
		String mappingId = thisExtension.getMappingConfiguration().mappingsIdentifier;

		var providers = new ArrayList<Provider<Options>>();

		Consumer<Project> processProject = project -> {
			final LoomGradleExtension extension = LoomGradleExtension.get(project);

			Collection<SourceSet> sourceSets = USE_ALL_SOURCE_SETS ? SourceSetHelper.getSourceSets(project) : extension.getMixin().getMixinSourceSets();

			for (SourceSet sourceSet : sourceSets) {
				LOGGER.debug("Creating MixinAPMappingService for source set: {}", sourceSet.getName());

				var provider = createOptions(
						thisProject,
						sourceSet,
						from,
						to
				);

				if (provider != null) {
					providers.add(provider);
				} else {
					LOGGER.debug("Failed to create MixinAPMappingService for source set: {}", sourceSet.getName());
				}
			}
		};

		if (thisExtension.isProjectIsolationActive()) {
			// 隔离模式：只允许读本项目与 DTO。这里刻意不遍历 gradle.allprojects——那会在别的项目
			// 还没配置完时读取它们的扩展状态。覆盖范围差异见本方法 Javadoc。
			processProject.accept(thisProject);

			for (LoomProjectData projectData : LoomProjectData.getDependencies(thisProject)) {
				if (!mappingId.equals(projectData.mappingId())) {
					LOGGER.debug("Skipping mixin mappings of {}: its mapping id {} differs from {}", projectData.projectPath(), projectData.mappingId(), mappingId);
					continue;
				}

				processProjectData(thisProject, projectData, from, to, providers);
			}
		} else {
			GradleUtils.allLoomProjects(thisProject.getGradle(), project -> {
				if (LoomNoRemapGradlePlugin.isApplied(project)) {
					// Unobfuscated projects do not have mappings to provide.
					return;
				}

				final LoomGradleExtension extension = LoomGradleExtension.get(project);

				if (!mappingId.equals(extension.getMappingConfiguration().mappingsIdentifier)) {
					// Only find mixin mappings that are from other projects with the same mapping id.
					return;
				}

				processProject.accept(project);
			});
		}

		return thisProject.provider(() -> providers.stream().map(Provider::get).toList());
	}

	private static void processProjectData(Project project, LoomProjectData projectData, Provider<String> from, Provider<String> to, List<Provider<Options>> providers) {
		for (String mappingFile : projectData.mixinMappingFiles()) {
			Path path = Path.of(mappingFile);
			providers.add(TYPE.create(project, options -> {
				options.getCompileOutputs().from(path);
				options.getMixinMappingFileName().set(path.getFileName().toString());
				options.getFrom().set(from);
				options.getTo().set(to);
			}));
		}
	}

	@Nullable
	public static Provider<Options> createOptions(Project project, SourceSet sourceSet, Provider<String> from, Provider<String> to) {
		final File mixinMappings = AnnotationProcessorInvoker.getMixinMappingsForSourceSet(project, sourceSet);
		final Task compileTask = project.getTasks().findByName(sourceSet.getCompileJavaTaskName()); // TODO what about other languages?

		if (compileTask == null) {
			return null;
		}

		boolean containsOutput = false;

		for (File file : compileTask.getOutputs().getFiles()) {
			if (file.getName().equals(mixinMappings.getName())) {
				containsOutput = true;
				break;
			}
		}

		if (!containsOutput) {
			// 只有登记了 Mixin AP 的源码集才应声明映射输出，其他源码集仍按原逻辑收集已有输出。
			if (MixinExtension.getMixinInformationContainer(sourceSet) != null) {
				LOGGER.warn("Failed to find mixin mappings {} in task outputs: {}", mixinMappings.getName(), compileTask.getOutputs().getFiles());
			} else {
				LOGGER.debug("Skipping absent mixin mappings {} for unregistered source set {}", mixinMappings.getName(), sourceSet.getName());
			}

			return null;
		}

		return TYPE.create(project, o -> {
			o.getCompileOutputs().from(compileTask.getOutputs());
			o.getMixinMappingFileName().set(mixinMappings.getName());
			o.getFrom().set(from);
			o.getTo().set(to);
		});
	}

	private IMappingProvider mappingProvider = null;
	private boolean exists = true;

	public MixinAPMappingService(Options options, ServiceFactory serviceFactory) {
		super(options, serviceFactory);
	}

	@Nullable
	public IMappingProvider getMappingsProvider() {
		if (!exists) {
			return null;
		}

		if (mappingProvider == null) {
			final Path mappingsPath = getMappingsPath();

			if (!Files.exists(mappingsPath)) {
				exists = false;
				return null;
			}

			try {
				mappingProvider = TinyRemapperHelper.create(
						mappingsPath,
						getOptions().getFrom().get(),
						getOptions().getTo().get(),
						false
				);
			} catch (IOException e) {
				throw new UncheckedIOException("Failed to read mappings from: " + mappingsPath, e);
			}
		}

		return mappingProvider;
	}

	// We should always find the file in the task outputs, regardless of if it exists or not.
	private Path getMappingsPath() {
		for (File file : getOptions().getCompileOutputs().getFiles()) {
			if (file.getName().equals(getOptions().getMixinMappingFileName().get())) {
				return file.toPath();
			}
		}

		throw new RuntimeException("Failed to find mixin mappings file: " + getOptions().getMixinMappingFileName().get());
	}
}
