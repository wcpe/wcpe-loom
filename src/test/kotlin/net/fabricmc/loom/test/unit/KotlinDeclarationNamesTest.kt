/*
 * This file is part of fabric-loom, licensed under the MIT License (MIT).
 *
 * Copyright (c) 2022-2023 FabricMC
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

package net.fabricmc.loom.test.unit

import net.fabricmc.loom.kotlin.remapping.KotlinAliasReference
import net.fabricmc.loom.kotlin.remapping.KotlinClassRemapper
import net.fabricmc.loom.kotlin.remapping.KotlinMetadataTinyRemapperExtensionImpl
import net.fabricmc.loom.kotlin.remapping.readKotlinHeader
import net.fabricmc.tinyremapper.TinyRemapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.ClassNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.metadata.ClassKind
import kotlin.metadata.KmClass
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmEnumEntry
import kotlin.metadata.KmFlexibleTypeUpperBound
import kotlin.metadata.KmFunction
import kotlin.metadata.KmPackage
import kotlin.metadata.KmType
import kotlin.metadata.KmTypeAlias
import kotlin.metadata.KmTypeParameter
import kotlin.metadata.KmTypeProjection
import kotlin.metadata.KmVariance
import kotlin.metadata.Visibility
import kotlin.metadata.isNullable
import kotlin.metadata.jvm.JvmMetadataVersion
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.kind
import kotlin.metadata.visibility

class KotlinDeclarationNamesTest {
    private val version = JvmMetadataVersion(2, 1, 0)

    @Test
    fun `按真实门面迁移跨库顶层别名并保留显式逻辑包`(
        @TempDir root: Path,
    ) {
        for (explicit in listOf(false, true)) {
            val aliases =
                KmPackage().apply {
                    typeAliases.add(
                        KmTypeAlias("Size").apply {
                            visibility = Visibility.PUBLIC
                            underlyingType = integer()
                            expandedType = integer()
                        },
                    )
                }
            val consumer =
                KmPackage().apply {
                    functions.add(
                        KmFunction("size").apply {
                            returnType = integer().apply { abbreviatedType = alias("old/Size") }
                        },
                    )
                }
            val library = write(root, "old/TypesKt", aliases, if (explicit) "old" else "")
            val caller = write(root, "use/ReaderKt", consumer, "")
            val output = ConcurrentHashMap<String, ByteArray>()
            val mapper =
                TinyRemapper
                    .newRemapper()
                    .withMappings { it.acceptClass("old/TypesKt", "new/T") }
                    .extension(KotlinMetadataTinyRemapperExtensionImpl)
                    .build()
            try {
                mapper.readClassPath(library)
                mapper.readInputs(caller)
                mapper.apply { name, data -> output[name] = data }
            } finally {
                mapper.finish()
            }
            val node = ClassNode()
            ClassReader(output.getValue("use/ReaderKt")).accept(node, 0)
            val header = requireNotNull(node.visibleAnnotations.single().readKotlinHeader())
            val result = KotlinClassMetadata.readStrict(header) as KotlinClassMetadata.FileFacade
            val type =
                result.kmPackage.functions
                    .single()
                    .returnType
            assertEquals(integer().classifier, type.classifier)
            assertEquals(KmClassifier.TypeAlias(if (explicit) "old/Size" else "new/Size"), type.abbreviatedType?.classifier)
        }
    }

    @Test
    fun `同根别名必须先代入使用点实参再按结构识别声明`() {
        fun box(element: KmType) =
            KmType().apply {
                classifier = KmClassifier.Class("api/Box")
                arguments.add(KmTypeProjection(KmVariance.INVARIANT, element))
            }

        val use =
            alias("old/Boxes").apply {
                arguments.add(KmTypeProjection(KmVariance.INVARIANT, integer()))
            }
        val definition =
            KmTypeAlias("Boxes").apply {
                typeParameters.add(KmTypeParameter("T", 7, KmVariance.INVARIANT))
                expandedType = box(KmType().apply { classifier = KmClassifier.TypeParameter(7) })
            }
        assertTrue(KotlinAliasReference("old/Boxes", use, box(integer())).matches(definition))
        val text = KmType().apply { classifier = KmClassifier.Class("kotlin/String") }
        assertFalse(KotlinAliasReference("old/Boxes", use, box(text)).matches(definition))

        fun platform(element: KmType) =
            box(integer()).apply {
                flexibleTypeUpperBound =
                    KmFlexibleTypeUpperBound(
                        box(element).apply { isNullable = true },
                        "kotlin.jvm.PlatformType",
                    )
            }
        assertTrue(KotlinAliasReference("old/Boxes", use, platform(integer())).matches(definition))
        assertFalse(KotlinAliasReference("old/Boxes", use, platform(text)).matches(definition))
    }

    @Test
    fun `嵌套别名和伴生对象按完整宿主改名`() {
        val mapper =
            object : Remapper(Opcodes.ASM9) {
                override fun map(internalName: String): String =
                    when (internalName) {
                        "api/Container" -> "m/C"
                        "api/Container\$Inner" -> "m/C\$N"
                        "api/Container\$Companion" -> "m/C\$K"
                        "api/Container\$Inner\$Alias", "Inner", "Companion" -> error("使用了错误的 JVM 宿主")
                        else -> internalName
                    }
            }
        val owner =
            KmClass().apply {
                name = "api/Container"
                nestedClasses.addAll(listOf("Inner", "Companion"))
                companionObject = "Companion"
                functions.add(
                    KmFunction("read").apply {
                        returnType = integer().apply { abbreviatedType = alias("api/Container.Inner.Alias") }
                    },
                )
            }
        KotlinClassRemapper(mapper).remap(owner)
        assertEquals(listOf("N", "K"), owner.nestedClasses)
        assertEquals("K", owner.companionObject)
        assertEquals(
            KmClassifier.TypeAlias("m/C.N.Alias"),
            owner.functions
                .single()
                .returnType.abbreviatedType
                ?.classifier,
        )
    }

    @Test
    fun `枚举声明按字段键映射且禁止重名`() {
        fun declaration() =
            KmClass().apply {
                name = "api/Flag"
                kind = ClassKind.ENUM_CLASS
                kmEnumEntries.add(KmEnumEntry("FIRST"))
                kmEnumEntries.add(KmEnumEntry("SECOND"))
            }

        fun mapper(first: String) =
            KotlinClassRemapper(
                object : Remapper(Opcodes.ASM9) {
                    override fun mapFieldName(
                        owner: String,
                        name: String,
                        descriptor: String,
                    ): String {
                        assertEquals("api/Flag", owner)
                        assertEquals("Lapi/Flag;", descriptor)
                        return if (name == "FIRST") first else name
                    }
                },
            )
        assertEquals(listOf("field_1", "SECOND"), mapper("field_1").remap(declaration()).kmEnumEntries.map { it.name })
        assertThrows(IllegalArgumentException::class.java) { mapper("SECOND").remap(declaration()) }
    }

    private fun integer() = KmType().apply { classifier = KmClassifier.Class("kotlin/Int") }

    private fun alias(name: String) = KmType().apply { classifier = KmClassifier.TypeAlias(name) }

    private fun write(
        root: Path,
        owner: String,
        pkg: KmPackage,
        logicalPackage: String,
    ): Path {
        val header = KotlinClassMetadata.FileFacade(pkg, version, 0).write()
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, owner, null, "java/lang/Object", null)
        writer.visitAnnotation("Lkotlin/Metadata;", true).apply {
            visit("k", header.kind)
            visit("mv", header.metadataVersion)
            if (logicalPackage.isNotEmpty()) visit("pn", logicalPackage)
            visitArray("d1").apply {
                header.data1.forEach { visit(null, it) }
                visitEnd()
            }
            visitArray("d2").apply {
                header.data2.forEach { visit(null, it) }
                visitEnd()
            }
            visitEnd()
        }
        for (function in pkg.functions) {
            writer.visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_NATIVE, function.name, "()I", null, null).visitEnd()
        }
        writer.visitEnd()
        val file = root.resolve("$owner.class")
        Files.createDirectories(file.parent)
        return Files.write(file, writer.toByteArray())
    }
}
