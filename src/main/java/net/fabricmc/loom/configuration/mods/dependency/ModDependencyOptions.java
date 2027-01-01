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
	public abstract Property<String> getMappings();

	public abstract Property<Boolean> getInlineRefmap();

	/** 按字段名排序后的重映射参数，不依赖项目路径和对象标识. */
	public abstract Property<String> getRemapContext();

	public final void configureRemapContext(Map<String, String> identity) {
		getRemapContext().set(LoomGradlePlugin.GSON.toJson(new TreeMap<>(identity)));
	}

	/** 同一批次中，每个依赖使用自己的实际混入模式. */
	public final String artifactKey(ArtifactMetadata.MixinRemapType mixin) {
		return Checksum.of(getJson() + ":" + mixin.name()).sha256().hex(16);
	}
}
