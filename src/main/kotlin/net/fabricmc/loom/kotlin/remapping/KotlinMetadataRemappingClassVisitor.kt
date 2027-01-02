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

import org.jetbrains.annotations.VisibleForTesting
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.MethodNode

class KotlinMetadataRemappingClassVisitor internal constructor(
    private val remapper: Remapper,
    next: ClassVisitor?,
    private val callables: KotlinCallableReferences,
) : ClassVisitor(Opcodes.ASM9, next) {
    constructor(remapper: Remapper, next: ClassVisitor?) : this(remapper, next, KotlinCallableReferences(remapper))

    companion object {
        val ANNOTATION_DESCRIPTOR: String = Type.getDescriptor(Metadata::class.java)
    }

    var className: String? = null
    internal var topLevelAlias: ((String, KotlinAliasReference) -> String)? = null
    private var referenceClass: String? = null

    override fun visit(
        version: Int,
        access: Int,
        name: String?,
        signature: String?,
        superName: String?,
        interfaces: Array<out String>?,
    ) {
        this.className = name
        referenceClass = superName?.takeIf(callables::isReference)
        super.visit(version, access, name, signature, superName, interfaces)
    }

    override fun visitAnnotation(
        descriptor: String,
        visible: Boolean,
    ): AnnotationVisitor? {
        var result: AnnotationVisitor? = super.visitAnnotation(descriptor, visible)

        if (descriptor == ANNOTATION_DESCRIPTOR && result != null) {
            try {
                val owner = requireNotNull(className)
                result =
                    KotlinClassMetadataRemappingAnnotationVisitor(remapper, result, owner).apply {
                        onMetadata = { callables.declareLocals(owner, it) }
                        fieldOwner = callables::fieldOwner
                        topLevelAlias = this@KotlinMetadataRemappingClassVisitor.topLevelAlias
                    }
            } catch (e: Exception) {
                throw RuntimeException("Failed to remap Kotlin metadata annotation in class $className", e)
            }
        }

        return result
    }

    override fun visitMethod(
        access: Int,
        name: String?,
        descriptor: String?,
        signature: String?,
        exceptions: Array<out String>?,
    ): MethodVisitor? {
        val next = super.visitMethod(access, name, descriptor, signature, exceptions) ?: return null
        if (className?.startsWith("kotlin/jvm/internal/") == true) return next

        // 普通方法只缓冲当前方法体。SAM 包装器的引用构造器也可能位于 getFunctionDelegate 等非构造方法中。
        return object : MethodNode(Opcodes.ASM9, access, name, descriptor, signature, exceptions) {
            override fun visitEnd() {
                if (referenceClass?.contains("PropertyReference") == true) {
                    callables.deferPropertyMethod(this, next)
                    return
                }
                callables.remapConstructors(requireNotNull(className), this)
                if (referenceClass != null && callables.deferGetter(this, next)) return
                accept(next)
            }
        }
    }

    override fun visitEnd() {
        referenceClass?.let { callables.finish(requireNotNull(className), it) }
        super.visitEnd()
    }

    @VisibleForTesting
    fun getRuntimeKotlinVersion(): String = KotlinVersion.CURRENT.toString()
}
