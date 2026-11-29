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

package net.fabricmc.loom.test.integration

import spock.lang.Specification
import spock.lang.Unroll

import net.fabricmc.loom.test.util.GradleProjectTestTrait

import static net.fabricmc.loom.test.LoomTestConstants.STANDARD_TEST_VERSIONS
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS
import static org.gradle.testkit.runner.TaskOutcome.UP_TO_DATE

/**
 * 外部删除素材索引后，`downloadAssets` 能重新执行并把索引补回来——但前提是不启用文件系统监听。
 *
 * <p><b>这条记录的是一个边界事实，不是修复。</b>素材索引落在 Loom 的用户缓存里，而
 * `downloadAssets` 的就绪判据就是「该文件存在」。索引在 Gradle 之外被删除时，
 * 开启文件系统监听（Gradle 默认）会让 Gradle 沿用旧的虚拟文件系统快照，
 * 仍判任务为 UP-TO-DATE、根本不执行，索引由此补不回来。加 `--no-watch-fs` 让 Gradle
 * 重新枚举文件即可恢复正确行为。
 *
 * <p>实测四种组合确认归因在监听而非任务声明：在源码里把索引声明成 `@OutputFile`
 * 并不能改变结论（开监听仍 UP-TO-DATE、关监听才通过），因此本用例不改生产代码，
 * 只把「必须绕过监听」这一条件固定下来，避免以后有人误以为任务本身能自愈。
 *
 * <p>上游在构建期读索引时（例如导出客户端启动元数据），踩到的症状是「索引缺失」，
 * 而正确结论是「依赖任务被 VFS 快照骗过、没有执行」——两者的排查方向完全不同。
 *
 * <p>断言刻意用任务结局而不是只看文件存在：只断言「索引存在」会把「任务被跳过且索引碰巧还在」
 * 误判成通过。
 *
 * <p>本用例使用**独占的 gradle home**：素材索引落在 `&lt;gradleHome&gt;/caches/fabric-loom/assets/indexes`，
 * 而默认 home 是跨用例共享的。若在共享目录里删索引，会连带影响同批其它集成测试的缓存状态，
 * 制造与本次验证无关的失败。隔离之后，「产出 → 删除 → 必须重跑」三步都可控。
 */
class DownloadAssetsTaskTest extends Specification implements GradleProjectTestTrait {
	@Unroll
	def "index removal invalidates downloadAssets (gradle #version)"() {
		setup:
		// 独占 home：不动共享的 .gradle/test-files/integration/gradle_home。
		def home = File.createTempDir("loom-download-assets-home-")
		def gradle = gradleProject(project: "simple", version: version, gradleHomeDir: home)
		def indexes = new File(home, "caches/fabric-loom/assets/indexes")

		when: "先跑一次，确保索引已经产出"
		def first = gradle.run(task: "downloadAssets", args: ["--no-watch-fs"])

		then:
		first.task(":downloadAssets").outcome == SUCCESS
		versionIndexes(indexes, "1.16.5").size() == 1

		when: "删掉本版本的索引，模拟索引被外部清理"
		versionIndexes(indexes, "1.16.5").each { it.delete() }

		then:
		versionIndexes(indexes, "1.16.5").isEmpty()

		when: "再跑一次同一个任务"
		def second = gradle.run(task: "downloadAssets", args: ["--no-watch-fs"])

		then: "任务必须真正重新执行，而不是被判为最新——这正是修复前后的分界"
		second.task(":downloadAssets").outcome != UP_TO_DATE

		and: "索引必须被重新产出"
		versionIndexes(indexes, "1.16.5").size() == 1
		where:
		version << STANDARD_TEST_VERSIONS
	}

	/** 只匹配本夹具版本的索引，避免误删同一素材根下其它版本的文件。 */
	private static List<File> versionIndexes(File indexes, String minecraftVersion) {
		if (!indexes.isDirectory()) {
			return []
		}

		return indexes.listFiles()
				.findAll { it.isFile() && it.name.startsWith("$minecraftVersion-") && it.name.endsWith(".json") }
				.sort { it.name }
				.toList()
	}
}
