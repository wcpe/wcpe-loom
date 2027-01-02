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

package net.fabricmc.loom.kotlin.remapping

import net.fabricmc.loom.util.kotlin.KotlinModuleIndex
import net.fabricmc.loom.util.kotlin.KotlinModuleIndex.Part
import net.fabricmc.tinyremapper.OutputConsumerPath
import net.fabricmc.tinyremapper.TinyRemapper
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.AnnotationNode
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.metadata.jvm.KmModule
import kotlin.metadata.jvm.KotlinModuleMetadata
import kotlin.metadata.jvm.UnstableMetadataApi

/** JVM 宿主按类映射迁移，显式声明的 Kotlin 包名独立于物理包。 */
@OptIn(UnstableMetadataApi::class)
internal class KotlinModuleResourceRemapper(
    private val root: Path,
) : OutputConsumerPath.ResourceRemapper {
    override fun canTransform(
        remapper: TinyRemapper,
        relativePath: Path,
    ): Boolean =
        relativePath.nameCount == 2 &&
            relativePath.getName(0).toString() == "META-INF" &&
            relativePath.fileName.toString().endsWith(".kotlin_module")

    override fun transform(
        destinationDirectory: Path,
        relativePath: Path,
        input: InputStream,
        remapper: TinyRemapper,
    ) {
        val output = destinationDirectory.resolve("META-INF").resolve(relativePath.fileName.toString())
        val result = remapModule(input.readBytes(), remapper.environment.remapper)
        Files.createDirectories(output.parent)
        Files.write(output, result)
    }

    internal fun remapModule(
        bytes: ByteArray,
        mapper: Remapper,
    ): ByteArray {
        val original = KotlinModuleMetadata.read(bytes)
        val before = parts(original.kmModule)
        val index = KotlinModuleIndex.read(bytes)
        require(index.parts().size == before.size && index.parts().toSet() == before.toSet()) {
            "Kotlin 模块原始索引与声明不一致"
        }
        val sourceNames = mutableMapOf<String, String>()

        fun mapped(name: String): String {
            val result = mapper.mapType(name)
            val previous = sourceNames.putIfAbsent(result, name)
            require(previous == null || previous == name) { "Kotlin 模块类名冲突：$previous 与 $name -> $result" }
            return result
        }
        val after =
            before.map { part ->
                val owner = mapped(part.owner)
                val facade = part.facade?.let(::mapped)
                require(facade == null || (facade.jvmPackage() == owner.jvmPackage() && facade != owner)) {
                    "Kotlin 多文件部件与门面重映射后无法在同一个 JVM 包中表示：$owner -> $facade"
                }
                val logical =
                    if (owner.jvmPackage() == part.owner.jvmPackage()) {
                        part.logicalPackage
                    } else {
                        mappedPackage(part, owner)
                    }
                Part(logical, owner, facade)
            }
        if (before == after) return bytes

        val result = index.write(after)
        val actual = parts(KotlinModuleMetadata.read(result).kmModule)
        require(actual.size == after.size && actual.toSet() == after.toSet()) { "Kotlin 模块回读的门面或部件归属与类映射不符" }
        return result
    }

    private fun parts(module: KmModule): List<Part> =
        buildList {
            for ((pkg, entries) in module.packageParts) {
                entries.fileFacades.forEach { add(Part(pkg, it, null)) }
                entries.multiFileClassParts.forEach { (owner, facade) -> add(Part(pkg, owner, facade)) }
            }
        }

    private fun String.jvmPackage(): String = substringBeforeLast('/', "").replace('/', '.')

    // pn 可以与原 JVM 包恰好相同。仅凭模块中的两个包名无法区分显式包与默认包。
    private fun mappedPackage(
        part: Part,
        target: String,
    ): String {
        val owner = part.owner
        require(owner.isNotEmpty() && owner.none { it == '.' || it == '\\' || it == ':' } && !owner.startsWith('/')) {
            "非法 Kotlin 模块宿主：$owner"
        }
        val file = root.resolve("$owner.class")
        val reader = Files.newInputStream(file).use { ClassReader(it) }
        require(reader.className == owner) { "Kotlin 模块宿主路径与类声明不一致：$file" }
        var declaration: AnnotationNode? = null
        val visitor =
            object : ClassVisitor(Opcodes.ASM9) {
                override fun visitAnnotation(
                    descriptor: String,
                    visible: Boolean,
                ): AnnotationNode? {
                    if (descriptor != KotlinMetadataRemappingClassVisitor.ANNOTATION_DESCRIPTOR) return null
                    require(declaration == null) { "Kotlin 模块宿主含重复元数据：$owner" }
                    return AnnotationNode(descriptor).also { declaration = it }
                }
            }
        reader.accept(visitor, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        val header = requireNotNull(declaration?.readKotlinHeader()) { "Kotlin 模块宿主缺少元数据：$owner" }
        require(header.packageName.ifEmpty { owner.jvmPackage() } == part.logicalPackage) {
            "Kotlin 模块逻辑包与原始声明不一致：$owner -> ${part.logicalPackage}"
        }
        return header.packageName.ifEmpty { target.jvmPackage() }
    }
}
