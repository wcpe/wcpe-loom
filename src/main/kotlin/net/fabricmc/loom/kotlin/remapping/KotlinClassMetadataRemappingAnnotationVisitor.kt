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

package net.fabricmc.loom.kotlin.remapping

import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.AnnotationNode
import org.slf4j.LoggerFactory
import kotlin.metadata.jvm.JvmFieldSignature
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.Metadata

class KotlinClassMetadataRemappingAnnotationVisitor(
    private val remapper: Remapper,
    val next: AnnotationVisitor,
    val className: String?,
) : AnnotationNode(Opcodes.ASM9, KotlinMetadataRemappingClassVisitor.ANNOTATION_DESCRIPTOR) {
    private val logger = LoggerFactory.getLogger(javaClass)
    internal var onMetadata: ((KotlinClassMetadata) -> Unit)? = null
    internal var fieldOwner: ((String, JvmFieldSignature) -> String)? = null
    internal var topLevelAlias: ((String, KotlinAliasReference) -> String)? = null

    override fun visitEnd() {
        super.visitEnd()

        val header = readKotlinHeader() ?: return accept(next)

        val headerVersion = KotlinVersion(header.metadataVersion[0], header.metadataVersion[1], 0)
        val currentMinorVersion = KotlinVersion(KotlinVersion.CURRENT.major, KotlinVersion.CURRENT.minor, 0)

        if (headerVersion != currentMinorVersion) {
            logger.info(
                "Kotlin metadata for class ($className) as it was built using a different major Kotlin " +
                    "version (${header.metadataVersion[0]}.${header.metadataVersion[1]}.x) while the remapper " +
                    "is using (${KotlinVersion.CURRENT}).",
            )
        }
        val metadata = KotlinClassMetadata.readLenient(header)
        onMetadata?.invoke(metadata)
        if (metadata.version.major < 1 || (metadata.version.major == 1 && metadata.version.minor < 4)) {
            logger.warn("$className is not supported by kotlin metadata remapping (version: ${metadata.version})")
            accept(next)
            return
        }

        val mapper = KotlinClassRemapper(remapper, requireNotNull(className))
        mapper.fieldOwner = fieldOwner
        mapper.topLevelAlias = topLevelAlias
        mapper.logicalPackage = header.packageName
        val remapped =
            when (metadata) {
                is KotlinClassMetadata.Class -> {
                    KotlinClassMetadata.Class(mapper.remap(metadata.kmClass), metadata.version, metadata.flags)
                }

                is KotlinClassMetadata.SyntheticClass -> {
                    val lambda = metadata.kmLambda ?: return accept(next)
                    KotlinClassMetadata.SyntheticClass(mapper.remap(lambda), metadata.version, metadata.flags)
                }

                is KotlinClassMetadata.FileFacade -> {
                    KotlinClassMetadata.FileFacade(mapper.remap(metadata.kmPackage), metadata.version, metadata.flags)
                }

                is KotlinClassMetadata.MultiFileClassPart -> {
                    KotlinClassMetadata.MultiFileClassPart(
                        mapper.remap(metadata.kmPackage),
                        remapper.mapType(metadata.facadeClassName),
                        metadata.version,
                        metadata.flags,
                    )
                }

                is KotlinClassMetadata.MultiFileClassFacade -> {
                    KotlinClassMetadata.MultiFileClassFacade(
                        metadata.partClassNames.map(remapper::mapType),
                        metadata.version,
                        metadata.flags,
                    )
                }

                is KotlinClassMetadata.Unknown -> {
                    return accept(next)
                }
            }.write()
        writeClassHeader(remapped)
        validateKotlinClassHeader(remapped, header)
    }

    private fun writeClassHeader(header: Metadata) {
        // 写入器只负责声明载荷。保留原始版本、标志、逻辑包名和未知扩展字段。
        // 只有多文件部件的 xs 是门面内部名，其他种类下的 xs 不参与映射。
        val payload = mutableMapOf("d1" to header.data1.toList(), "d2" to header.data2.toList())
        for (i in values.indices step 2) {
            when (val key = values[i] as String) {
                "d1", "d2" -> values[i + 1] = requireNotNull(payload.remove(key))
                "xs" -> if (header.kind == KotlinClassMetadata.MULTI_FILE_CLASS_PART_KIND) values[i + 1] = header.extraString
            }
        }
        for ((key, contents) in payload) {
            if (contents.isNotEmpty()) {
                values.add(key)
                values.add(contents)
            }
        }
        accept(next)
    }

    private fun validateKotlinClassHeader(
        remapped: Metadata,
        original: Metadata,
    ) {
        // This can happen when the remapper is ran on a kotlin version
        // that does not match the version the class was compiled with.
        if (remapped.data2.size != original.data2.size) {
            logger.info(
                "Kotlin class metadata size mismatch: data2 size does not match original in class $className. " +
                    "New: ${remapped.data2.size} Old: ${original.data2.size}",
            )
        }
    }
}

internal fun AnnotationNode.readKotlinHeader(): Metadata? {
    var kind: Int? = null
    var metadataVersion: IntArray? = null
    var data1: Array<String>? = null
    var data2: Array<String>? = null
    var extraString: String? = null
    var packageName: String? = null
    var extraInt: Int? = null

    if (values == null) {
        return null
    }

    values.chunked(2).forEach { (name, value) ->
        when (name) {
            "k" -> kind = value as Int
            "mv" -> metadataVersion = (value as List<*>).map { it as Int }.toIntArray()
            "d1" -> data1 = (value as List<*>).map { it as String }.toTypedArray()
            "d2" -> data2 = (value as List<*>).map { it as String }.toTypedArray()
            "xs" -> extraString = value as String
            "pn" -> packageName = value as String
            "xi" -> extraInt = value as Int
        }
    }

    return Metadata(kind, metadataVersion, data1, data2, extraString, packageName, extraInt)
}
