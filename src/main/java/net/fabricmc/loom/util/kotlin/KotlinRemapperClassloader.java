/*
 * This file is part of fabric-loom, licensed under the MIT License (MIT).
 *
 * Copyright (c) 2022 FabricMC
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

package net.fabricmc.loom.util.kotlin;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.function.UnaryOperator;
import java.util.jar.Manifest;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;

import net.fabricmc.loom.LoomGradlePlugin;
import net.fabricmc.loom.kotlin.remapping.KotlinMetadataTinyRemapperExtensionImpl;
import net.fabricmc.loom.util.Constants;
import net.fabricmc.tinyremapper.MetaInfFixer;
import net.fabricmc.tinyremapper.NonClassCopyMode;
import net.fabricmc.tinyremapper.OutputConsumerPath;
import net.fabricmc.tinyremapper.TinyRemapper;

/**
 * Used to run the Kotlin remapper with a specific version of Kotlin that may not match the kotlin version included with gradle.
 */
public class KotlinRemapperClassloader extends URLClassLoader {
	// Packages that should be loaded from the gradle plugin classloader.
	private static final List<String> PARENT_PACKAGES = List.of(
			"net.fabricmc.tinyremapper",
			"net.fabricmc.loom.util.kotlin",
			"com.google.protobuf.",
			"org.objectweb.asm",
			"org.slf4j"
	);
	private @Nullable KotlinMetadataTinyRemapperExtension extension;

	private KotlinRemapperClassloader(URL[] urls) {
		super(urls, null);
	}

	@Override
	protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
		if (PARENT_PACKAGES.stream().anyMatch(name::startsWith)) {
			return LoomGradlePlugin.class.getClassLoader().loadClass(name);
		}

		return super.loadClass(name, resolve);
	}

	public static KotlinRemapperClassloader create(KotlinClasspath classpathProvider) {
		// Include the libraries that are not on the kotlin classpath.
		final Stream<URL> loomUrls = getClassUrls(
				KotlinMetadataTinyRemapperExtensionImpl.class // Loom (Kotlin)
		);

		final URL[] urls = Stream.concat(
				loomUrls,
				classpathProvider.classpath().stream()
		).toArray(URL[]::new);

		return new KotlinRemapperClassloader(urls);
	}

	private static Stream<URL> getClassUrls(Class<?>... classes) {
		return Arrays.stream(classes).map(klass -> klass.getProtectionDomain().getCodeSource().getLocation());
	}

	@Override
	public Enumeration<URL> getResources(String name) throws IOException {
		// 开发时 Kotlin 类和资源可以位于不同目录。只有 Loom 自己的 SPI 配置来自插件类加载器。
		if (name.equals("META-INF/services/" + KotlinMetadataTinyRemapperExtension.class.getName())) {
			return LoomGradlePlugin.class.getClassLoader().getResources(name);
		}

		return super.getResources(name);
	}

	/** 通过 SPI 在隔离的 Kotlin 类路径中加载重映射扩展. */
	public synchronized KotlinMetadataTinyRemapperExtension getTinyRemapperExtension() {
		if (extension == null) {
			extension = ServiceLoader.load(KotlinMetadataTinyRemapperExtension.class, this)
					.findFirst()
					.orElseThrow(() -> new IllegalStateException("缺少 Loom Kotlin 重映射扩展"));
		}

		return extension;
	}

	/** 与类转换共用 Kotlin 版本。只从当前输入读取显式逻辑包，避免借用另一个依赖中的同名声明. */
	public static void copyNonClassFiles(OutputConsumerPath output, Path input, NonClassCopyMode mode,
			TinyRemapper remapper, @Nullable KotlinRemapperClassloader loader) throws IOException {
		try (FileSystem archive = Files.isDirectory(input) ? null : FileSystems.newFileSystem(input)) {
			Path root = archive == null ? input : archive.getPath("/");
			List<OutputConsumerPath.ResourceRemapper> resources = new ArrayList<>();

			if (loader != null) {
				resources.add(loader.getTinyRemapperExtension().moduleRemapper(root));
			}

			resources.add(new MappedServices(mode));
			resources.addAll(mode.remappers);
			output.addNonClassFiles(root, remapper, false, resources);
		}
	}

	/** 正式归档的类标记与拆分清单使用相同的实际条目映射. */
	public static String mapClientEntry(String path, TinyRemapper remapper) {
		if (path.endsWith(".class")) {
			return remapper.getEnvironment().getRemapper().mapType(path.substring(0, path.length() - 6)) + ".class";
		}

		final String services = "META-INF/services/";
		return path.startsWith(services) ? services + MappedServices.mapService(path.substring(services.length()), remapper) : path;
	}

	public static void mapClientEntries(Manifest manifest, UnaryOperator<String> mapper) {
		final String clients = manifest.getMainAttributes().getValue(Constants.Manifest.CLIENT_ENTRIES);

		if (clients != null && !clients.isBlank()) {
			final String mapped = Arrays.stream(clients.split(";")).map(mapper).collect(Collectors.joining(";"));
			manifest.getMainAttributes().putValue(Constants.Manifest.CLIENT_ENTRIES, mapped);
		}
	}

	/** 两个复制入口共用 Tiny 的 SPI 文件映射。正式归档在合并清单后再映射路径，避免重复改名. */
	private static final class MappedServices implements OutputConsumerPath.ResourceRemapper {
		private final Map<String, String> sources = new HashMap<>();
		private final NonClassCopyMode mode;

		private MappedServices(NonClassCopyMode mode) {
			this.mode = mode;
		}

		@Override
		public boolean canTransform(TinyRemapper remapper, Path path) {
			return path.getNameCount() == 3 && path.startsWith("META-INF/services")
					|| mode == NonClassCopyMode.FIX_META_INF && path.equals(path.getFileSystem().getPath(Constants.Manifest.PATH));
		}

		@Override
		public void transform(Path destination, Path path, InputStream input, TinyRemapper remapper) throws IOException {
			if (path.getNameCount() == 3) {
				final String source = path.getFileName().toString();
				final String mapped = mapService(source, remapper);
				final String previous = sources.putIfAbsent(mapped, source);

				if (previous != null) {
					throw new IOException("SPI 服务重映射重名：" + previous + " 与 " + source + " -> " + mapped);
				}

				MetaInfFixer.INSTANCE.transform(destination, path, input, remapper);
				return;
			}

			final Manifest manifest = new Manifest(input);
			mapClientEntries(manifest, entry -> mapClientEntry(entry, remapper));

			final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
			manifest.write(bytes);
			MetaInfFixer.INSTANCE.transform(destination, path, new ByteArrayInputStream(bytes.toByteArray()), remapper);
		}

		private static String mapService(String name, TinyRemapper remapper) {
			return remapper.getEnvironment().getRemapper().mapType(name.replace('.', '/')).replace('/', '.');
		}
	}
}
