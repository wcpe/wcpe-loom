/*
 * This file is part of fabric-loom, licensed under the MIT License (MIT).
 *
 * Copyright (c) 2025 FabricMC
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

package net.fabricmc.loom.configuration.mods.dependency;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.gradle.api.provider.Property;

import net.fabricmc.loom.LoomGradlePlugin;
import net.fabricmc.loom.configuration.mods.ArtifactMetadata;
import net.fabricmc.loom.util.CacheKey;
import net.fabricmc.loom.util.Checksum;

/**
 * Inputs used to process a mod dependency. The output jar is cached based on these properties.
 */
public abstract class ModDependencyOptions extends CacheKey {
	// 仅决定本地发布目录。Gradle 以实际的有序类路径、输入归档和映射判定内容复用，
	// 不把项目路径、绝对文件路径或其它机器相关的存储位置混入可迁移的制品键。
	private transient String outputScope = "";

	public abstract Property<String> getMappings();

	public abstract Property<Boolean> getInlineRefmap();

	/** 按字段名排序后的重映射参数，不依赖项目路径和对象标识. */
	public abstract Property<String> getRemapContext();

	public final void configureRemapContext(Map<String, String> identity) {
		outputScope = "";
		getRemapContext().set(LoomGradlePlugin.GSON.toJson(new TreeMap<>(identity)));
	}

	/**
	 * Kotlin 引用的逻辑名取决于另一个依赖的声明.
	 * 类路径在任务快照时才解析，不能在配置期
	 * 仅凭相同坐标就共用首个项目的生产者。同一项目内，批次输入与普通 classpath 的优先级
	 * 也不同，因此只在实际输入批次相同时共享落位。输入文件内容仍由任务自身跟踪。
	 */
	public final void configureRemapContext(Map<String, String> identity, String projectPath, List<Path> inputs) {
		configureRemapContext(identity);

		if (!identity.getOrDefault("kotlinVersion", "").isEmpty()) {
			final List<String> paths = inputs.stream().map(path -> path.toAbsolutePath().normalize().toString()).toList();
			final String scope = LoomGradlePlugin.GSON.toJson(List.of(projectPath, paths));
			outputScope = "kotlin-" + Checksum.of(scope).sha256().hex(32);
		}
	}

	/** 生产、消费与源码附加始终使用同一个本地仓库根目录. */
	public final Path outputRoot(Path sharedRoot) {
		return sharedRoot.resolve(outputScope);
	}

	/** 同一批次中，每个依赖使用自己的实际混入模式. */
	public final String artifactKey(ArtifactMetadata.MixinRemapType mixin) {
		return Checksum.of(getJson() + ":" + mixin.name()).sha256().hex(16);
	}
}
