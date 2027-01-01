/*
 * This file is part of fabric-loom, licensed under the MIT License (MIT).
 *
 * Copyright (c) 2026 FabricMC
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

package net.fabricmc.loom.pipeline;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.CacheableTask;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputFile;

import net.fabricmc.loom.util.cache.ArtifactReuse;
import net.fabricmc.loom.util.cache.CacheEntryLock;
import net.fabricmc.loom.util.gradle.LoomCacheService;

/** Forge 补丁链共用配置期的跨进程锁，锁内核对指纹、发布整批产物并登记新指纹. */
@CacheableTask
public abstract class ForgePatchedJarTask extends DefaultTask {
	/** 只决定互斥位置，移动缓存目录不改变产物. */
	@Internal
	public abstract Property<String> getLockRoot();

	/** 与配置期一致的 Minecraft 和 Forge 版本标识. */
	@Input
	public abstract Property<String> getLockKey();

	/** 显式刷新时即使指纹相同也要重新生成. */
	@Input
	public abstract Property<Boolean> getRefreshDeps();

	/** 本阶段的主产物，同时存放整批产物的复用标记. */
	@OutputFile
	public abstract RegularFileProperty getOutputJar();

	protected static Path path(RegularFileProperty property) {
		return property.get().getAsFile().toPath();
	}

	protected static void addOptional(List<Path> inputs, RegularFileProperty property) {
		if (property.isPresent()) {
			inputs.add(path(property));
		}
	}

	protected final void reuseOrProduce(String recipe, List<Path> inputs, List<Path> outputs, ArtifactReuse.Producer producer) throws Exception {
		final Path anchor = path(getOutputJar());

		CacheEntryLock.withLock(Path.of(getLockRoot().get()), getLockKey().get(), LoomCacheService.defaultTimeout(), () -> {
			if (!inputs.stream().allMatch(Files::isRegularFile)) {
				// 工具类路径也可能包含目录，不能把目录当作单个文件计算摘要。
				producer.produce();
			} else if (!getRefreshDeps().get() && ArtifactReuse.isReusable(anchor, recipe, outputs, inputs)) {
				ArtifactReuse.reportReused(anchor, recipe);
			} else {
				ArtifactReuse.produceAndRecord(anchor, recipe, outputs, inputs, producer);
			}

			return null;
		});
	}
}
