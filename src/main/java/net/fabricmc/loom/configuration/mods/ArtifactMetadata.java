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

package net.fabricmc.loom.configuration.mods;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.regex.Pattern;

import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import org.gradle.api.Project;
import org.jetbrains.annotations.VisibleForTesting;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.loom.LoomGradleExtension;
import net.fabricmc.loom.LoomGradlePlugin;
import net.fabricmc.loom.configuration.InstallerData;
import net.fabricmc.loom.util.Constants;
import net.fabricmc.loom.util.FileSystemUtil;
import net.fabricmc.loom.util.ModPlatform;
import net.fabricmc.loom.util.fmj.FabricModJsonFactory;
import net.fabricmc.loom.util.gradle.GradleUtils;

// ARCH: isFabricMod means "is mod on current platform"
public record ArtifactMetadata(boolean isFabricMod, RemapRequirements remapRequirements, @Nullable InstallerData installerData, MixinRemapType mixinRemapType, List<String> knownIdyBsms) {
	private static final String INSTALLER_PATH = "fabric-installer.json";

	private static final Logger LOGGER = LoggerFactory.getLogger(ArtifactMetadata.class);

	/**
	 * 开发线限定后缀：{@code -SNAPSHOT} / {@code -dev.<运行号>} / {@code -PR.<PR号>.<运行号>}.
	 *
	 * <p>这三种都由本项目的发布流水线自己产生（见 build.gradle 的版本推导），
	 * 必须与 {@code -wcpe-<序号>} 一样先剥掉，否则 {@code 1.17-SNAPSHOT} 会被切成
	 * {@code 17-SNAPSHOT} 而判成非法版本。
	 */
	private static final Pattern DEVELOPMENT_VERSION_SUFFIX = Pattern.compile("-(?:SNAPSHOT|dev\\.\\d+|PR\\.\\d+\\.\\d+)$");

	/**
	 * 版本号末尾的 WCPE 序号后缀：{@code -wcpe-<序号>} / {@code -wcpe-dev} / {@code -wcpe-ci}.
	 */
	private static final Pattern WCPE_VERSION_SUFFIX = Pattern.compile("-wcpe-(?:0|[1-9]\\d*|dev|ci)$");

	// ARCH: Quilt support
	private static final String QUILT_INSTALLER_PATH = "quilt_installer.json";

	@VisibleForTesting
	public static ArtifactMetadata create(ArtifactRef artifact, String currentLoomVersion, MixinRemapType defaultMixinRemapType) throws IOException {
		return create(null, artifact, currentLoomVersion, ModPlatform.FABRIC, defaultMixinRemapType);
	}

	public static ArtifactMetadata create(@Nullable Project project, ArtifactRef artifact, String currentLoomVersion, ModPlatform platform, MixinRemapType defaultMixinRemapType) throws IOException {
		final boolean lenient = project != null && GradleUtils.getBooleanProperty(project, Constants.Properties.IGNORE_DEPENDENCY_LOOM_VERSION_VALIDATION);
		return read(artifact, currentLoomVersion, platform, defaultMixinRemapType, lenient);
	}

	static ArtifactMetadata read(ArtifactRef artifact, String currentLoomVersion, ModPlatform platform, MixinRemapType defaultMixinRemapType, boolean lenient) throws IOException {
		boolean isFabricMod;
		RemapRequirements remapRequirements = RemapRequirements.DEFAULT;
		InstallerData installerData = null;
		MixinRemapType refmapRemapType = defaultMixinRemapType;
		List<String> knownIndyBsms = new ArrayList<>();

		// Force-remap all mods on Forge and NeoForge.
		if (platform.isForgeLike()) {
			remapRequirements = RemapRequirements.OPT_IN;
		}

		// 只读：依赖 jar 由 Gradle 缓存提供、loom 从不写入，用独立文件系统打开即可。
		// 关键点是它不进入 JDK 进程级 zipfs 登记簿（JDK-8291712 的毒化只发生在登记簿里）：
		// 该路径正是 remapJar 的 classpath 条目，一旦在这里被登记，refresh-dependencies 期间
		// 依赖 jar 被「先删后写」替换时，关闭瞬间文件不在盘上就会把该路径永久毒化。
		try (FileSystemUtil.Delegate fs = FileSystemUtil.getReadOnlyJarFileSystem(artifact.path())) {
			isFabricMod = FabricModJsonFactory.containsMod(fs, platform);
			final Path manifestPath = fs.getPath(Constants.Manifest.PATH);

			if (Files.exists(manifestPath)) {
				final var manifest = new Manifest(new ByteArrayInputStream(Files.readAllBytes(manifestPath)));
				final Attributes mainAttributes = manifest.getMainAttributes();
				final String remapValue = mainAttributes.getValue(Constants.Manifest.REMAP_KEY);
				final String loomVersion = mainAttributes.getValue(Constants.Manifest.LOOM_VERSION);
				final String mixinRemapType = mainAttributes.getValue(Constants.Manifest.MIXIN_REMAP_TYPE);
				final String knownIndyBsmsValue = mainAttributes.getValue(Constants.Manifest.KNOWN_IDY_BSMS);
				final String mixinConfigs = mainAttributes.getValue(Constants.Forge.MIXIN_CONFIGS_MANIFEST_KEY);

				if (remapValue != null) {
					// Support opting into and out of remapping with "Fabric-Loom-Remap" manifest entry
					remapRequirements = Boolean.parseBoolean(remapValue) ? RemapRequirements.OPT_IN : RemapRequirements.OPT_OUT;
				}

				if (mixinRemapType != null) {
					try {
						refmapRemapType = MixinRemapType.valueOf(mixinRemapType.toUpperCase(Locale.ROOT));
					} catch (IllegalArgumentException e) {
						throw new IllegalStateException("Unknown mixin remap type: " + mixinRemapType);
					}
				} else if (mixinConfigs != null && !mixinConfigs.isBlank() && platform == ModPlatform.FORGE && hasRefmaplessMixinConfig(fs, mixinConfigs)) {
					// On Forge, we support both mixins with and without refmaps.
					// Check for mixins without them, and if any are found, mark the remap type as static.
					refmapRemapType = MixinRemapType.STATIC;
				}

				if (loomVersion != null && refmapRemapType == MixinRemapType.STATIC) {
					validateLoomVersion(loomVersion, currentLoomVersion, lenient);
				}

				if (knownIndyBsmsValue != null) {
					Collections.addAll(knownIndyBsms, knownIndyBsmsValue.split(","));
				}
			}

			final String installerFile = platform == ModPlatform.QUILT ? QUILT_INSTALLER_PATH : INSTALLER_PATH;
			final Path installerPath = fs.getPath(installerFile);

			if (isFabricMod && Files.exists(installerPath)) {
				installerData = InstallerData.fromBytes(Files.readAllBytes(installerPath), artifact.version());
			}
		}

		return new ArtifactMetadata(isFabricMod, remapRequirements, installerData, refmapRemapType, Collections.unmodifiableList(knownIndyBsms));
	}

	private static boolean hasRefmaplessMixinConfig(FileSystemUtil.Delegate fs, String mixinConfigs) throws IOException {
		for (String mixinConfig : mixinConfigs.split(",")) {
			try {
				final JsonObject json = LoomGradlePlugin.GSON.fromJson(Files.readString(fs.getPath(mixinConfig)), JsonObject.class);

				if (!json.has("refmap")) {
					return true;
				}
			} catch (JsonSyntaxException e) {
				LOGGER.error("Could not parse mixin config in file {}", mixinConfig, e);
			}
		}

		return false;
	}

	// Validates that the version matches or is less than the current loom version
	// This is only done for jars with tiny-remapper remapped mixins.
	private static void validateLoomVersion(String version, String currentLoomVersion, boolean lenient) {
		if ("0.0.0+unknown".equals(currentLoomVersion)) {
			// Unknown version, skip validation. This is the case when running from source (tests)
			return;
		}

		// Check major and minor version
		for (int i = 0; i < 2; i++) {
			final int versionPart = parseVersionPart(version, i);
			final int currentVersionPart = parseVersionPart(currentLoomVersion, i);

			if (versionPart > currentVersionPart) {
				if (lenient) {
					System.err.printf("Mod was built with a newer version of Loom (%s), you are using Loom (%s)%n", version, currentLoomVersion);
					return;
				}

				throw new IllegalStateException("Mod was built with a newer version of Loom (%s), you are using Loom (%s)".formatted(version, currentLoomVersion));
			} else if (versionPart < currentVersionPart) {
				// Older version, no need to check further
				break;
			}
		}
	}

	private static int parseVersionPart(String version, int part) {
		// 先剥开发线后缀再剥 WCPE 序号后缀：两者不会同时出现，但这样写对任一种都不会留下残渣。
		// 只剥白名单里的形态，不剥任意 -xxx —— 否则 1.17-wcpe-x 这类笔误会变成合法版本号。
		String normalizedVersion = version;
		normalizedVersion = DEVELOPMENT_VERSION_SUFFIX.matcher(normalizedVersion).replaceFirst("");
		normalizedVersion = WCPE_VERSION_SUFFIX.matcher(normalizedVersion).replaceFirst("");

		final String[] versionParts = normalizedVersion.split("\\.");

		if (versionParts.length <= part || !versionParts[part].matches("\\d+")) {
			throw new IllegalStateException("Invalid Loom version: " + version);
		}

		return Integer.parseInt(versionParts[part]);
	}

	public boolean shouldRemap() {
		return remapRequirements().getShouldRemap().test(this);
	}

	public enum RemapRequirements {
		DEFAULT(ArtifactMetadata::isFabricMod),
		OPT_IN(true),
		OPT_OUT(false);

		private final Predicate<ArtifactMetadata> shouldRemap;

		RemapRequirements(Predicate<ArtifactMetadata> shouldRemap) {
			this.shouldRemap = shouldRemap;
		}

		RemapRequirements(final boolean shouldRemap) {
			this.shouldRemap = artifactMetadata -> shouldRemap;
		}

		private Predicate<ArtifactMetadata> getShouldRemap() {
			return shouldRemap;
		}
	}

	public enum MixinRemapType {
		// Jar uses refmaps, so will be remapped by mixin
		MIXIN,
		// Jar does not use refmaps, so will be remapped by tiny-remapper
		STATIC;

		public String manifestValue() {
			return name().toLowerCase(Locale.ROOT);
		}

		public static MixinRemapType getDefaultValue(Project project) {
			final LoomGradleExtension extension = LoomGradleExtension.get(project);

			// Upstream logic: STATIC on unobf, MIXIN otherwise
			if (extension.getMetadataProvider().isUnobfuscated()) return STATIC;

			// We change the default to STATIC on NeoForge or Forge 50+.
			if (extension.isForgeLike() && extension.getForgeProvider().usesMojangAtRuntime()) return STATIC;

			return MIXIN;
		}
	}
}
