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

package net.fabricmc.loom.kotlin.remapping

import net.fabricmc.loom.util.kotlin.KotlinMetadataTinyRemapperExtension
import net.fabricmc.tinyremapper.OutputConsumerPath
import net.fabricmc.tinyremapper.TinyRemapper
import net.fabricmc.tinyremapper.api.TrClass
import org.objectweb.asm.ClassVisitor
import java.nio.file.Path

/** 保留已有单例入口，单独提供 SPI 所需的公开无参构造器。 */
class KotlinMetadataTinyRemapperProvider : KotlinMetadataTinyRemapperExtension by KotlinMetadataTinyRemapperExtensionImpl

object KotlinMetadataTinyRemapperExtensionImpl : KotlinMetadataTinyRemapperExtension {
    override fun moduleRemapper(inputRoot: Path): OutputConsumerPath.ResourceRemapper = KotlinModuleResourceRemapper(inputRoot)

    override fun insertApplyVisitor(
        cls: TrClass,
        next: ClassVisitor?,
    ): ClassVisitor = KotlinMetadataRemappingClassVisitor(cls.environment.remapper, next)

    override fun attach(builder: TinyRemapper.Builder) {
        val declarations = KotlinCallableDeclarations()
        builder.extraAnalyzeVisitor(declarations)
        builder.extraPreApplyVisitor { cls, next ->
            val environment = cls.environment
            KotlinMetadataRemappingClassVisitor(
                environment.remapper,
                next,
                KotlinCallableReferences(environment.remapper, environment, declarations),
            ).apply {
                topLevelAlias = { owner, reference -> declarations.topLevelAlias(environment, owner, reference) }
            }
        }
    }
}
