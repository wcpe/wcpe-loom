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

package net.fabricmc.loom.test.unit.pipeline

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

import org.gradle.testfixtures.ProjectBuilder
import spock.lang.Specification
import spock.lang.TempDir

import net.fabricmc.loom.pipeline.GenerateForgePatchedJarTask
import net.fabricmc.loom.util.FileSystemUtil

/** 直接执行最终任务，验证两个输出的复用及补丁清单仍有效时的失效判断. */
class ForgePatchedJarReuseTaskTest extends Specification {
	@TempDir
	Path tempDir

	private GenerateForgePatchedJarTask task
	private Path input
	private Path output
	private Path extra

	def setup() {
		def project = ProjectBuilder.builder().withProjectDir(tempDir.toFile()).build()
		task = project.tasks.create("patched", GenerateForgePatchedJarTask)
		input = tempDir.resolve("at.jar")
		output = tempDir.resolve("patched.jar")
		extra = tempDir.resolve("client-extra.jar")
		def userdev = tempDir.resolve("userdev.jar")
		def client = tempDir.resolve("client.jar")
		writeEntry(input, "game.txt", "first")
		writeEntry(userdev, "inject/data.txt", "injected")
		writeEntry(client, "asset.txt", "client")

		task.lockRoot.set(tempDir.resolve("locks").toString())
		task.lockKey.set("forge-patched:test")
		task.refreshDeps.set(false)
		task.atPatchedJar.set(input.toFile())
		task.completeForgeInput.set(false)
		task.forgeJar.set(userdev.toFile())
		task.forgeUserdevJar.set(userdev.toFile())
		task.clientJar.set(client.toFile())
		task.clientExtraEnabled.set(true)
		task.patchVersion.set("test")
		task.neoForge.set(false)
		task.forge.set(true)
		task.unobfuscatedForge.set(true)
		task.runtimeMojang.set(false)
		task.merged.set(true)
		task.remapNamespace.set("srg")
		task.coreModNamespace.set("srg")
		task.distAttribute.set("client")
		task.outputJar.set(output.toFile())
		task.clientExtraJar.set(extra.toFile())
	}

	def "相同输入跳过两个输出，修改输入时即使旧清单有效也重建"() {
		given:
		task.generate()
		def stamp = FileTime.fromMillis(1000000000000L)
		Files.setLastModifiedTime(output, stamp)
		Files.setLastModifiedTime(extra, stamp)

		when:
		task.generate()

		then:
		Files.getLastModifiedTime(output) == stamp
		Files.getLastModifiedTime(extra) == stamp

		when:
		writeEntry(input, "game.txt", "second")
		task.generate()

		then:
		readEntry(output, "game.txt") == "second"
		readEntry(extra, "asset.txt") == "client"
	}

	def "缺失或被改写的 client-extra 不能凭主产物命中"() {
		given:
		task.generate()
		def stamp = FileTime.fromMillis(1000000000000L)
		Files.setLastModifiedTime(output, stamp)

		when:
		Files.delete(extra)
		task.generate()

		then:
		readEntry(extra, "asset.txt") == "client"
		Files.getLastModifiedTime(output) == stamp

		when:
		writeEntry(extra, "asset.txt", "broken")
		task.generate()

		then:
		readEntry(extra, "asset.txt") == "client"
		Files.getLastModifiedTime(output) == stamp
	}

	def "显式刷新时两个输出都要重建"() {
		given:
		task.generate()
		def stamp = FileTime.fromMillis(1000000000000L)
		Files.setLastModifiedTime(output, stamp)
		Files.setLastModifiedTime(extra, stamp)

		when:
		task.refreshDeps.set(true)
		task.generate()

		then:
		Files.getLastModifiedTime(output) != stamp
		Files.getLastModifiedTime(extra) != stamp
	}

	private static void writeEntry(Path jar, String name, String value) {
		FileSystemUtil.getJarFileSystem(jar, true).withCloseable { zip ->
			def path = zip.getPath("/").resolve(name)
			Files.createDirectories(path.parent)
			Files.writeString(path, value)
		}
	}

	private static String readEntry(Path jar, String name) {
		return FileSystemUtil.getReadOnlyJarFileSystem(jar).withCloseable { zip ->
			Files.readString(zip.getPath(name))
		}
	}
}
