/*
 * This file is part of fabric-loom, licensed under the MIT License (MIT).
 *
 * Copyright (c) 2016-2017 FabricMC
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

import java.util.jar.JarFile

import spock.lang.Specification
import spock.lang.Unroll

import net.fabricmc.loom.test.util.GradleProjectTestTrait

import static net.fabricmc.loom.test.LoomTestConstants.*
import static org.gradle.testkit.runner.TaskOutcome.SUCCESS

class MixinApSimpleTest extends Specification implements GradleProjectTestTrait {
	@Unroll
	def "build (gradle #version)"() {
		setup:
		def gradle = gradleProject(project: "mixinApSimple", version: version)
		// 在 Loom 配置编译任务之后才登记，制造「已登记但编译任务未声明映射输出」的对照。
		gradle.buildGradle.append('''
			afterEvaluate {
				loom.mixin.add(sourceSets.create('unwiredMixin'), 'unwired-refmap.json')
			}
		'''.stripIndent())

		when:
		def result = gradle.run(task: "build", args: ["--warn"])

		then:
		result.task(":build").outcome == SUCCESS
		result.task(":remapJar").outcome == SUCCESS

		and: "只对已登记但未声明映射输出的源码集发出告警"
		def warnings = result.output.readLines().findAll { it.contains("Failed to find mixin mappings ") }
		!warnings.isEmpty()
		warnings.every { it.contains(".unwiredMixin.tiny in task outputs:") }

		and: "正常映射仍能参与重映射，并保留打包后的 refmap"
		gradle.hasOutputZipEntry("fabric-example-mod-1.0.0.jar", "main-refmap0000.json")

		// verify the ref-map name is correctly generated
		def main = new JarFile(new File(gradle.projectDir, "build/devlibs/fabric-example-mod-1.0.0-dev.jar").absoluteFile)
		main.getEntry("main-refmap0000.json") != null
		def mixin = new JarFile(gradle.getOutputFile("fabric-example-mod-1.0.0-mixin.jar").absoluteFile)
		mixin.getEntry("default-refmap0000.json") != null
		def mixin1 = new JarFile(gradle.getOutputFile("fabric-example-mod-1.0.0-mixin1.jar").absoluteFile)
		mixin1.getEntry("main-refmap0000.json") == null
		mixin1.getEntry("default-refmap0000.json") == null

		where:
		version << STANDARD_TEST_VERSIONS
	}
}
