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

import net.fabricmc.tinyremapper.InputTag
import net.fabricmc.tinyremapper.TinyRemapper
import net.fabricmc.tinyremapper.api.TrEnvironment
import net.fabricmc.tinyremapper.api.TrField
import org.objectweb.asm.AnnotationVisitor
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmDeclarationContainer
import kotlin.metadata.KmType
import kotlin.metadata.KmTypeAlias
import kotlin.metadata.KmTypeProjection
import kotlin.metadata.KmVariance
import kotlin.metadata.Visibility
import kotlin.metadata.isDefinitelyNonNull
import kotlin.metadata.isNullable
import kotlin.metadata.isSuspend
import kotlin.metadata.jvm.JvmFieldSignature
import kotlin.metadata.jvm.JvmMethodSignature
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.fieldSignature
import kotlin.metadata.jvm.getterSignature
import kotlin.metadata.jvm.localDelegatedProperties
import kotlin.metadata.jvm.signature
import kotlin.metadata.visibility

/**
 * TinyRemapper 不保留类路径上的方法体，也会在写出后释放输入字节。
 * 各构建器在分析阶段独立收集原始 Kotlin 注解，按多版本归档和输入优先级查找，按需解码。
 */
internal class KotlinCallableDeclarations : TinyRemapper.AnalyzeVisitorProvider {
    private class Source(
        val input: Boolean,
        private val header: Metadata?,
        val outer: String?,
        val file: String?,
        private val ambiguous: Boolean = false,
    ) {
        val metadata by lazy { header?.let { KotlinClassMetadata.readLenient(it) } }

        // 分析回调没有类路径顺序。同级定义只有在可观察的 Kotlin 声明一致时才能复用。
        // 延迟到查找时报告歧义，避免尚未到达的高优先级输入因分析线程顺序不同而失败。
        fun merge(other: Source): Source =
            when {
                input != other.input -> {
                    if (input) this else other
                }

                ambiguous || other.ambiguous -> {
                    Source(input, null, null, null, true)
                }

                outer == other.outer && header == other.header -> {
                    if (file == other.file) this else Source(input, header, outer, null)
                }

                else -> {
                    Source(input, null, null, null, true)
                }
            }

        fun aliasPackage(owner: String): String? =
            when (header?.kind) {
                KotlinClassMetadata.FILE_FACADE_KIND, KotlinClassMetadata.MULTI_FILE_CLASS_PART_KIND -> {
                    targetPackage(owner)
                }

                else -> {
                    null
                }
            }

        fun targetPackage(owner: String): String =
            requireNotNull(header).packageName.replace('.', '/').ifEmpty { owner.substringBeforeLast('/', "") }

        fun resolved(
            owner: String,
            version: Int,
        ): Source {
            require(!ambiguous) { "同级 Kotlin 声明冲突：$owner，归档版本 $version" }
            return this
        }
    }

    private val versions = ConcurrentSkipListMap<Int, ConcurrentHashMap<String, Source>>()
    private val fileOwners = ConcurrentHashMap<String, MutableSet<String>>()

    @Deprecated("兼容 TinyRemapper 的三参数分析接口")
    override fun insertAnalyzeVisitor(
        mrjVersion: Int,
        className: String,
        next: ClassVisitor?,
    ): ClassVisitor = insertAnalyzeVisitor(true, mrjVersion, className, next, null)

    override fun insertAnalyzeVisitor(
        isInput: Boolean,
        mrjVersion: Int,
        className: String,
        next: ClassVisitor?,
        inputTags: Array<out InputTag>?,
    ): ClassVisitor =
        object : ClassVisitor(Opcodes.ASM9, next) {
            private var annotation: AnnotationNode? = null
            private var outer: String? = null
            private var sourceFile: String? = null

            override fun visitSource(
                source: String?,
                debug: String?,
            ) {
                sourceFile = source
                super.visitSource(source, debug)
            }

            override fun visitInnerClass(
                name: String,
                outerName: String?,
                innerName: String?,
                access: Int,
            ) {
                if (name == className) outer = outerName
                super.visitInnerClass(name, outerName, innerName, access)
            }

            override fun visitAnnotation(
                descriptor: String,
                visible: Boolean,
            ): AnnotationVisitor? {
                val delegate = super.visitAnnotation(descriptor, visible)
                if (descriptor != KotlinMetadataRemappingClassVisitor.ANNOTATION_DESCRIPTOR) return delegate
                return object : AnnotationNode(Opcodes.ASM9, descriptor) {
                    override fun visitEnd() {
                        super.visitEnd()
                        if (delegate != null) accept(delegate)
                    }
                }.also { annotation = it }
            }

            override fun visitEnd() {
                val source = Source(isInput, annotation?.readKotlinHeader(), outer, sourceFile)
                versions.computeIfAbsent(mrjVersion) { ConcurrentHashMap() }.merge(className, source, Source::merge)
                source.aliasPackage(className)?.let { pkg ->
                    fileOwners.computeIfAbsent(pkg) { ConcurrentHashMap.newKeySet() }.add(className)
                }
                super.visitEnd()
            }
        }

    private fun source(
        environment: TrEnvironment,
        owner: String,
    ): Source? {
        for ((version, classes) in versions.headMap(environment.mrjVersion, true).descendingMap()) {
            classes[owner]?.let { return it.resolved(owner, version) }
        }
        return null
    }

    fun localProperty(
        environment: TrEnvironment,
        owner: String,
        index: Int,
    ): String? = source(environment, owner)?.metadata?.localPropertyName(index)

    /** 顶层别名没有对应的 JVM 类，只有声明它的文件门面或部件能决定迁移后的逻辑包。 */
    fun topLevelAlias(
        environment: TrEnvironment,
        caller: String,
        reference: KotlinAliasReference,
    ): String {
        val name = reference.name
        val pkg = name.substringBeforeLast('/', "")
        val simple = name.substringAfterLast('/')
        val hosts = fileOwners[pkg] ?: return name
        // pn 是逻辑声明包。宿主原本就在不同物理包中时，不能据此断定发生了迁包。
        if (hosts.none { host ->
                val original = host.substringBeforeLast('/', "")
                environment.remapper.mapType(host).substringBeforeLast('/', "") != original &&
                    source(environment, host)?.targetPackage(environment.remapper.mapType(host)) != pkg
            }
        ) {
            return name
        }
        val use = source(environment, caller)
        val visible = mutableSetOf<String>()
        val inputs = mutableSetOf<String>()
        var found = false
        for (host in hosts) {
            val declaration = source(environment, host) ?: continue
            // 索引记录所有版本的宿主。只采纳当前实际生效的那份声明。
            if (declaration.aliasPackage(host) != pkg) continue
            val aliases =
                when (val metadata = declaration.metadata) {
                    is KotlinClassMetadata.FileFacade -> metadata.kmPackage.typeAliases
                    is KotlinClassMetadata.MultiFileClassPart -> metadata.kmPackage.typeAliases
                    else -> continue
                }
            for (alias in aliases) {
                if (alias.name != simple) continue
                if (alias.visibility == Visibility.PRIVATE || alias.visibility == Visibility.PRIVATE_TO_THIS) {
                    if (use == null || use.input != declaration.input) continue
                    if (use.file != null && declaration.file != null && use.file != declaration.file) continue
                }
                found = true
                if (!reference.matches(alias)) continue
                val target = declaration.targetPackage(environment.remapper.mapType(host))
                val mapped = if (target.isEmpty()) simple else "$target/$simple"
                if (host == caller) return mapped
                if (declaration.input) inputs.add(mapped)
                visible.add(mapped)
            }
        }
        if (!found) return name
        val targets = inputs.ifEmpty { visible }
        return requireNotNull(targets.singleOrNull()) { "Kotlin 别名迁移目标不唯一：$caller -> $name，候选 $targets" }
    }

    /** 伴生属性可存放在直接外层类，多文件部件的常量可存放在门面。字段不参与虚方法覆写。 */
    fun fieldOwner(
        environment: TrEnvironment,
        owner: String,
        signature: JvmFieldSignature,
    ): String {
        if (environment.getField(owner, signature.name, signature.descriptor) != null) return owner
        val original = source(environment, owner) ?: return owner
        val part = original.metadata as? KotlinClassMetadata.MultiFileClassPart
        val host = part?.facadeClassName ?: original.outer ?: return owner
        val field = environment.getField(host, signature.name, signature.descriptor) ?: return owner
        if (part != null) {
            val facade = source(environment, host)?.metadata as? KotlinClassMetadata.MultiFileClassFacade
            require(field.isStatic && facade?.partClassNames?.count { it == owner } == 1) {
                "多文件字段与门面归属不符：$owner -> $host.$signature"
            }
        }
        return host
    }

    private fun containers(
        environment: TrEnvironment,
        owner: String,
    ): List<KmDeclarationContainer> =
        when (val header = source(environment, owner)?.metadata) {
            is KotlinClassMetadata.Class -> {
                listOf(header.kmClass)
            }

            is KotlinClassMetadata.FileFacade -> {
                listOf(header.kmPackage)
            }

            is KotlinClassMetadata.MultiFileClassPart -> {
                listOf(header.kmPackage)
            }

            is KotlinClassMetadata.MultiFileClassFacade -> {
                header.partClassNames.map { part ->
                    val declaration = source(environment, part)?.metadata
                    require(declaration is KotlinClassMetadata.MultiFileClassPart && declaration.facadeClassName == owner) {
                        "多文件部件与门面归属不符：$owner -> $part"
                    }
                    declaration.kmPackage
                }
            }

            else -> {
                emptyList()
            }
        }

    internal data class FieldTarget(
        val declaration: TrField,
        val kotlinName: String?,
    )

    /** 字段和方法可能同名同型。有实际 get 入口时优先按读指令区分，禁止私有同名方法抢占字段。 */
    fun field(
        environment: TrEnvironment,
        owner: String,
        signature: JvmMethodSignature,
        logical: String?,
        readers: List<MethodNode>,
    ): FieldTarget? {
        if (!signature.descriptor.startsWith("()") || signature.descriptor == "()V") return null
        val type = environment.getClass(owner) ?: return null
        val getter = type.resolveMethod(signature.name, signature.descriptor)
        if (logical == null) {
            // 动态名称只能依据真实方法绑定，不能从虚拟 getter 名逆推字段。
            require(getter != null) { "动态属性名缺少可绑定的 JVM 方法：$owner.$signature" }
            return null
        }
        val descriptor = signature.descriptor.substring(2)

        fun backingField(declaring: String) =
            containers(environment, declaring)
                .flatMap { it.properties }
                .singleOrNull {
                    val field = it.fieldSignature
                    it.getterSignature == null && field != null && field.descriptor == descriptor &&
                        getterName(field.name) == signature.name && it.name == logical
                }

        val property = backingField(owner)
        val fieldName = property?.fieldSignature?.name ?: logical
        if (getterName(fieldName) != signature.name) return null
        val field =
            if (property == null) {
                type.resolveField(fieldName, descriptor)
            } else {
                val host = fieldOwner(environment, owner, requireNotNull(property.fieldSignature))
                environment.getField(host, fieldName, descriptor)
            } ?: return null
        if (field.desc != descriptor || (field.isPrivate && field.owner.name != owner && property == null)) return null
        if (getter != null) {
            var readsField = false
            var callsGetter = false
            for (method in readers) {
                for (instruction in method.instructions) {
                    when (instruction) {
                        is FieldInsnNode -> {
                            if (instruction.opcode != Opcodes.GETFIELD && instruction.opcode != Opcodes.GETSTATIC) continue
                            if (instruction.name != field.name || instruction.desc != descriptor) continue
                            val host = environment.getClass(instruction.owner)
                            if (host?.resolveField(instruction.name, descriptor) == field) readsField = true
                        }

                        is MethodInsnNode -> {
                            if (instruction.name != signature.name || instruction.desc != signature.descriptor) continue
                            val host = environment.getClass(instruction.owner)
                            if (host?.resolveMethod(instruction.name, instruction.desc) == getter) callsGetter = true
                        }
                    }
                }
            }
            require(!(readsField && callsGetter)) { "属性同时访问同名字段和方法：$owner.$signature" }
            if (callsGetter) return null
            if (!readsField && property == null) {
                require(readers.isEmpty()) { "属性分派入口没有访问目标字段或方法：$owner.$signature" }
                // 普通工厂没有 get 方法体。可见的 Java 访问器优先，私有同名方法不能遮蔽公开字段。
                if (!getter.isPrivate) return null
                require(!field.isPrivate) { "属性字段和方法均不可访问：$owner.$signature" }
            }
        }
        val declaration = property ?: backingField(field.owner.name)
        return FieldTarget(field, declaration?.name)
    }

    fun logicalName(
        environment: TrEnvironment,
        owner: String,
        signature: JvmMethodSignature,
        property: Boolean,
    ): String? {
        val declaring =
            environment
                .getClass(owner)
                ?.resolveMethod(signature.name, signature.descriptor)
                ?.owner
                ?.name ?: owner
        val candidates = containers(environment, declaring)
        val names = candidates.flatMap { it.names(signature, property) }.distinct()
        require(names.size <= 1) { "Kotlin 引用对应多个声明：$owner.$signature -> $names" }
        return names.singleOrNull()
    }

    private fun KmDeclarationContainer.names(
        signature: JvmMethodSignature,
        property: Boolean,
    ): List<String> =
        if (property) {
            properties.filter { it.getterSignature == signature }.map { it.name }
        } else {
            functions.filter { it.signature == signature }.map { it.name }
        }
}

/** 类型别名的声明与使用点均在改名前核对。形参编号只在声明的作用域内进行一次代入。 */
internal class KotlinAliasReference(
    val name: String,
    private val use: KmType,
    private val expansion: KmType?,
) {
    fun matches(alias: KmTypeAlias): Boolean {
        if (alias.typeParameters.size != use.arguments.size) return false
        val actual = expansion ?: return true
        val arguments =
            alias.typeParameters
                .map { it.id }
                .zip(use.arguments)
                .toMap()
        return matchesType(alias.expandedType, actual, arguments, use.isNullable)
    }

    private fun matchesType(
        template: KmType?,
        actual: KmType?,
        arguments: Map<Int, KmTypeProjection>,
        nullable: Boolean = false,
    ): Boolean {
        if (template == null || actual == null) return template == actual
        val parameter = template.classifier as? KmClassifier.TypeParameter
        val bound = parameter?.let { arguments[it.id] }
        if (bound != null) return matchesType(bound.type, actual, emptyMap(), nullable || template.isNullable)
        val upper = actual.flexibleTypeUpperBound
        val boundsMatch =
            if (template.flexibleTypeUpperBound == null && upper?.typeFlexibilityId == "kotlin.jvm.PlatformType") {
                // Java 调用在使用点引入平台类型时，上下界仍必须是同一别名的合法实参展开。
                upper.type.flexibleTypeUpperBound == null &&
                    matchesType(template, upper.type, arguments, upper.type.isNullable)
            } else {
                matchesType(template.flexibleTypeUpperBound?.type, upper?.type, arguments)
            }
        if (template.classifier != actual.classifier || (nullable || template.isNullable) != actual.isNullable ||
            template.isSuspend != actual.isSuspend || template.isDefinitelyNonNull != actual.isDefinitelyNonNull ||
            template.arguments.size != actual.arguments.size ||
            !matchesType(template.outerType, actual.outerType, arguments) ||
            !boundsMatch
        ) {
            return false
        }
        return template.arguments.indices.all { index ->
            val original = template.arguments[index]
            val target = actual.arguments[index]
            val id = original.type?.classifier as? KmClassifier.TypeParameter
            val substituted = id?.let { arguments[it.id] }
            val variance = if (substituted != null && original.variance == KmVariance.INVARIANT) substituted.variance else original.variance
            variance == target.variance &&
                if (substituted == null) {
                    matchesType(original.type, target.type, arguments)
                } else {
                    matchesType(substituted.type, target.type, emptyMap(), original.type?.isNullable == true)
                }
        }
    }
}

/** 与 Kotlin JVM ABI 的 getter 规则一致，仅大写首个 ASCII 小写字母。 */
internal fun getterName(field: String): String =
    if (field.startsWith("is") && field.length > 2 && field[2] !in 'a'..'z') {
        field
    } else {
        "get" + field.replaceFirstChar { if (it in 'a'..'z') it.uppercaseChar() else it }
    }

internal fun KotlinClassMetadata.localPropertyName(index: Int): String? =
    when (this) {
        is KotlinClassMetadata.Class -> kmClass.localDelegatedProperties
        is KotlinClassMetadata.FileFacade -> kmPackage.localDelegatedProperties
        is KotlinClassMetadata.MultiFileClassPart -> kmPackage.localDelegatedProperties
        else -> emptyList()
    }.getOrNull(index)?.name
