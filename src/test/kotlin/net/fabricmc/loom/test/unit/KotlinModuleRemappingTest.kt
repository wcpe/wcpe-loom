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

package net.fabricmc.loom.test.unit

import com.google.protobuf.CodedOutputStream
import net.fabricmc.loom.configuration.mods.JarSplitter
import net.fabricmc.loom.kotlin.remapping.KotlinMetadataTinyRemapperExtensionImpl
import net.fabricmc.loom.kotlin.remapping.KotlinModuleResourceRemapper
import net.fabricmc.loom.kotlin.remapping.readKotlinHeader
import net.fabricmc.loom.util.Constants
import net.fabricmc.loom.util.kotlin.KotlinRemapperClassloader
import net.fabricmc.tinyremapper.NonClassCopyMode
import net.fabricmc.tinyremapper.OutputConsumerPath
import net.fabricmc.tinyremapper.TinyRemapper
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.ClassNode
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.Attributes
import java.util.jar.JarOutputStream
import java.util.jar.Manifest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import kotlin.metadata.KmPackage
import kotlin.metadata.jvm.JvmMetadataVersion
import kotlin.metadata.jvm.KmModule
import kotlin.metadata.jvm.KmPackageParts
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.KotlinModuleMetadata
import kotlin.metadata.jvm.UnstableMetadataApi

@OptIn(UnstableMetadataApi::class)
class KotlinModuleRemappingTest {
    @TempDir
    lateinit var directory: Path

    private val version = JvmMetadataVersion(2, 1, 0)
    private val modulePath = "META-INF/entries.kotlin_module"

    @Test
    fun `显式逻辑包中单文件宿主排在异包多文件部件之前仍保留逐行门面号`() {
        val pkg = KmPackage()
        val input =
            KmModule().apply {
                packageParts["api"] = KmPackageParts(mutableListOf("old/A"), linkedMapOf("old/P" to "old/F"))
            }
        val before = KotlinModuleMetadata(input, version).write()
        writeClass(directory, "old/A", KotlinClassMetadata.FileFacade(pkg, version, 0).write(), "api")
        writeClass(directory, "old/P", KotlinClassMetadata.MultiFileClassPart(pkg, "old/F", version, 0).write(), "api")
        writeClass(directory, "old/F", KotlinClassMetadata.MultiFileClassFacade(listOf("old/P"), version, 0).write(), "api")
        val mapped =
            KotlinModuleResourceRemapper(directory).remapModule(
                before,
                object : Remapper(Opcodes.ASM9) {
                    override fun map(internalName: String): String =
                        when (internalName) {
                            "old/A" -> "a/A"
                            "old/P" -> "z/P"
                            "old/F" -> "z/F"
                            else -> internalName
                        }
                },
            )
        val actual =
            KotlinModuleMetadata
                .read(mapped)
                .kmModule.packageParts
                .getValue("api")
        assertEquals(listOf("a/A"), actual.fileFacades)
        assertEquals(mapOf("z/P" to "z/F"), actual.multiFileClassParts)
    }

    @Test
    fun `拆包按实际宿主分别交付完整模块并拒绝跨侧门面`() {
        val module =
            KmModule().apply {
                packageParts["api"] =
                    KmPackageParts(mutableListOf("api/A", "api/B"), linkedMapOf("api/P" to "api/F"))
            }
        val bytes = KotlinModuleMetadata(module, version).write()
        val common = directory.resolve("common.jar")
        val client = directory.resolve("client.jar")
        val source = directory.resolve("all.jar")
        val file = KotlinClassMetadata.FileFacade(KmPackage(), version, 0).write()
        writeClass(directory, "api/A", file)
        writeClass(directory, "api/B", file)
        writeClass(directory, "api/P", KotlinClassMetadata.MultiFileClassPart(KmPackage(), "api/F", version, 0).write())
        writeClass(directory, "api/F", KotlinClassMetadata.MultiFileClassFacade(listOf("api/P"), version, 0).write())

        fun split(entries: String) {
            val manifest =
                Manifest().apply {
                    mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                    mainAttributes.putValue(Constants.Manifest.SPLIT_ENV, "true")
                    mainAttributes.putValue(Constants.Manifest.CLIENT_ENTRIES, entries)
                }
            JarOutputStream(Files.newOutputStream(source), manifest).use { jar ->
                for (name in listOf("api/A", "api/B", "api/P", "api/F")) {
                    jar.putNextEntry(ZipEntry("$name.class"))
                    Files.copy(directory.resolve("$name.class"), jar)
                    jar.closeEntry()
                }
                jar.putNextEntry(ZipEntry(modulePath))
                jar.write(bytes)
                jar.closeEntry()
            }
            JarSplitter(source).split(common, client)
        }

        fun actual(file: Path) =
            ZipFile(file.toFile()).use { zip ->
                val data = zip.getInputStream(requireNotNull(zip.getEntry(modulePath))).use { it.readBytes() }
                KotlinModuleMetadata
                    .read(data)
                    .kmModule.packageParts
                    .getValue("api")
            }
        split("api/B.class;api/P.class;api/F.class")
        assertEquals(listOf("api/A"), actual(common).fileFacades)
        assertEquals(emptyMap<String, String>(), actual(common).multiFileClassParts)
        assertEquals(listOf("api/B"), actual(client).fileFacades)
        assertEquals(mapOf("api/P" to "api/F"), actual(client).multiFileClassParts)
        assertThrows(IOException::class.java) { split("api/P.class") }
        assertEquals(mapOf("api/P" to "api/F"), actual(client).multiFileClassParts)
    }

    @Test
    fun `两个重映射入口同步替换服务名与实现且保留注释`() {
        val source = Files.createDirectories(directory.resolve("services"))
        val service = source.resolve("META-INF/services/api.Reader")
        Files.createDirectories(service.parent)
        Files.writeString(service, "# impl.Old\n  impl.Old  # impl.Old\n")
        val selection = "impl/Old.class;META-INF/services/api.Reader;pack.json"
        val manifest =
            Manifest().apply {
                mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
                mainAttributes.putValue(Constants.Manifest.CLIENT_ENTRIES, selection)
            }
        Files.newOutputStream(source.resolve(Constants.Manifest.PATH)).use { manifest.write(it) }
        writeClass(source, "impl/Old", KotlinClassMetadata.FileFacade(KmPackage(), version, 0).write())
        for (mode in listOf(NonClassCopyMode.UNCHANGED, NonClassCopyMode.FIX_META_INF)) {
            val output = Files.createDirectories(directory.resolve(mode.name))
            val tiny =
                TinyRemapper
                    .newRemapper()
                    .withMappings {
                        it.acceptClass("api/Reader", "api/R")
                        it.acceptClass("impl/Old", "impl/New")
                    }.build()
            try {
                tiny.readInputs(source)
                OutputConsumerPath.Builder(output).build().use {
                    KotlinRemapperClassloader.copyNonClassFiles(it, source, mode, tiny, null)
                    tiny.apply(it)
                }
                val marked = KotlinRemapperClassloader.mapClientEntry("impl/Old.class", tiny)
                assertEquals("impl/New.class", marked)
                assertEquals(true, Files.isRegularFile(output.resolve(marked)))
                val result = Files.newInputStream(output.resolve(Constants.Manifest.PATH)).use { Manifest(it) }
                if (mode == NonClassCopyMode.UNCHANGED) {
                    // remapJar 在最后写入任务清单，清单属性和标类动作均须使用同一映射。
                    result.mainAttributes.putValue(Constants.Manifest.CLIENT_ENTRIES, selection)
                    KotlinRemapperClassloader.mapClientEntries(result) { KotlinRemapperClassloader.mapClientEntry(it, tiny) }
                }
                assertEquals(
                    "$marked;META-INF/services/api.R;pack.json",
                    result.mainAttributes.getValue(Constants.Manifest.CLIENT_ENTRIES),
                )
            } finally {
                tiny.finish()
            }
            assertEquals(listOf("# impl.Old", "  impl.New  # impl.Old"), Files.readAllLines(output.resolve("META-INF/services/api.R")))
            assertEquals(false, Files.exists(output.resolve("META-INF/services/api.Reader")))
        }
    }

    @Test
    fun `两个资源复制模式使用实际类映射并保留逻辑包和模块扩展`() {
        val input = Files.createDirectories(directory.resolve("input"))
        val facade = "old/Facade"
        val part = "old/Part"
        val metadata =
            KmModule().apply {
                packageParts["old"] = KmPackageParts(mutableListOf("old/ImplicitKt", "old/ExplicitKt"), linkedMapOf(part to facade))
                packageParts["logical"] = KmPackageParts(mutableListOf("old/OtherKt"), linkedMapOf())
            }
        val extension = ByteArrayOutputStream()
        CodedOutputStream.newInstance(extension).apply {
            writeByteArray(100, byteArrayOf(3, 7, 9))
            flush()
        }
        val bytes = KotlinModuleMetadata(metadata, version).write() + extension.toByteArray()
        ByteBuffer.wrap(bytes).putInt(16, 1)
        Files.createDirectories(input.resolve("META-INF"))
        Files.write(input.resolve(modulePath), bytes)
        val file = KotlinClassMetadata.FileFacade(KmPackage(), version, 0).write()
        writeClass(input, "old/ImplicitKt", file)
        writeClass(input, "old/ExplicitKt", file, "old")
        writeClass(input, "old/OtherKt", file, "logical")
        writeClass(input, part, KotlinClassMetadata.MultiFileClassPart(KmPackage(), facade, version, 0).write())
        writeClass(input, facade, KotlinClassMetadata.MultiFileClassFacade(listOf(part), version, 0).write())

        for (mode in listOf(NonClassCopyMode.UNCHANGED, NonClassCopyMode.FIX_META_INF)) {
            val destination = Files.createDirectories(directory.resolve(mode.name))
            val tiny =
                TinyRemapper
                    .newRemapper()
                    .withMappings {
                        it.acceptClass("old/ImplicitKt", "new/First")
                        it.acceptClass("old/ExplicitKt", "new/Second")
                        it.acceptClass("old/OtherKt", "new/Third")
                        it.acceptClass(part, "new/P")
                        it.acceptClass(facade, "new/F")
                    }.extension(KotlinMetadataTinyRemapperExtensionImpl)
                    .build()
            try {
                tiny.readInputs(input)
                OutputConsumerPath.Builder(destination).build().use { output ->
                    val resource = KotlinMetadataTinyRemapperExtensionImpl.moduleRemapper(input)
                    output.addNonClassFiles(input, tiny, listOf(resource) + mode.remappers)
                    tiny.apply(output)
                }
            } finally {
                tiny.finish()
            }

            val result = Files.readAllBytes(destination.resolve(modulePath))
            assertArrayEquals(bytes.copyOf(20), result.copyOf(20))
            assertArrayEquals(extension.toByteArray(), result.copyOfRange(20, 20 + extension.size()))
            val packages = KotlinModuleMetadata.read(result).kmModule.packageParts
            assertEquals(setOf("new", "old", "logical"), packages.keys)
            assertEquals(listOf("new/First"), packages.getValue("new").fileFacades)
            assertEquals(listOf("new/Second"), packages.getValue("old").fileFacades)
            assertEquals(listOf("new/Third"), packages.getValue("logical").fileFacades)
            assertEquals(mapOf("new/P" to "new/F"), packages.getValue("new").multiFileClassParts)
            assertEquals("new/F", header(destination, "new/P").extraString)
            assertEquals("old", header(destination, "new/Second").packageName)
            assertEquals("logical", header(destination, "new/Third").packageName)
        }
    }

    @Test
    fun `无映射原样保留并拒绝重名宿主与无法编码的跨包门面`() {
        val module =
            KmModule().apply {
                packageParts["source"] =
                    KmPackageParts(mutableListOf("source/A", "source/B"), linkedMapOf("source/Part" to "source/Facade"))
            }
        val bytes = KotlinModuleMetadata(module, version).write()
        val resources = KotlinModuleResourceRemapper(directory)

        fun map(names: Map<String, String>): ByteArray =
            resources.remapModule(
                bytes,
                object : Remapper(Opcodes.ASM9) {
                    override fun map(internalName: String): String = names[internalName] ?: internalName
                },
            )
        assertArrayEquals(bytes, map(emptyMap()))
        assertThrows(IllegalArgumentException::class.java) { map(mapOf("source/A" to "source/B")) }
        assertThrows(IllegalArgumentException::class.java) { map(mapOf("source/Facade" to "other/Facade")) }
    }

    private fun writeClass(
        root: Path,
        owner: String,
        header: Metadata,
        logical: String = "",
    ) {
        val writer = ClassWriter(0)
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, owner, null, "java/lang/Object", null)
        writer.visitAnnotation("Lkotlin/Metadata;", true).apply {
            visit("k", header.kind)
            visit("mv", header.metadataVersion)
            visit("xs", header.extraString)
            if (logical.isNotEmpty()) visit("pn", logical)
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
        writer.visitEnd()
        val path = root.resolve("$owner.class")
        Files.createDirectories(path.parent)
        Files.write(path, writer.toByteArray())
    }

    private fun header(
        root: Path,
        owner: String,
    ): Metadata {
        val node = ClassNode()
        ClassReader(Files.readAllBytes(root.resolve("$owner.class"))).accept(node, ClassReader.SKIP_CODE)
        return requireNotNull(node.visibleAnnotations.single { it.desc == "Lkotlin/Metadata;" }.readKotlinHeader())
    }
}
