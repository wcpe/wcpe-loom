/*
 * This file is part of fabric-loom, licensed under the MIT License (MIT).
 *
 * Copyright (c) 2023 FabricMC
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

import net.fabricmc.tinyremapper.api.TrRemapper
import org.objectweb.asm.commons.Remapper
import kotlin.contracts.ExperimentalContracts
import kotlin.metadata.ClassName
import kotlin.metadata.ExperimentalAnnotationsInMetadata
import kotlin.metadata.ExperimentalContextReceivers
import kotlin.metadata.KmAnnotation
import kotlin.metadata.KmAnnotationArgument
import kotlin.metadata.KmClass
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmConstructor
import kotlin.metadata.KmEffectExpression
import kotlin.metadata.KmFlexibleTypeUpperBound
import kotlin.metadata.KmFunction
import kotlin.metadata.KmLambda
import kotlin.metadata.KmPackage
import kotlin.metadata.KmProperty
import kotlin.metadata.KmType
import kotlin.metadata.KmTypeAlias
import kotlin.metadata.KmTypeParameter
import kotlin.metadata.KmTypeProjection
import kotlin.metadata.KmValueParameter
import kotlin.metadata.isLocalClassName
import kotlin.metadata.jvm.JvmFieldSignature
import kotlin.metadata.jvm.JvmMethodSignature
import kotlin.metadata.jvm.annotations
import kotlin.metadata.jvm.anonymousObjectOriginName
import kotlin.metadata.jvm.fieldSignature
import kotlin.metadata.jvm.getterSignature
import kotlin.metadata.jvm.lambdaClassOriginName
import kotlin.metadata.jvm.localDelegatedProperties
import kotlin.metadata.jvm.setterSignature
import kotlin.metadata.jvm.signature
import kotlin.metadata.jvm.syntheticMethodForAnnotations
import kotlin.metadata.jvm.syntheticMethodForDelegate
import kotlin.metadata.jvm.toJvmInternalName

@OptIn(
    ExperimentalContextReceivers::class,
    ExperimentalContextParameters::class,
    ExperimentalContracts::class,
    ExperimentalAnnotationsInMetadata::class,
)
class KotlinClassRemapper(
    private val remapper: Remapper,
    private val owner: String?,
) {
    constructor(remapper: Remapper) : this(remapper, null)

    internal var fieldOwner: ((String, JvmFieldSignature) -> String)? = null
    internal var topLevelAlias: ((String, KotlinAliasReference) -> String)? = null
    internal var logicalPackage: String = ""

    fun remap(clazz: KmClass): KmClass {
        if (owner == null) {
            val mapper = KotlinClassRemapper(remapper, clazz.name.toJvmInternalName().replace('.', '$'))
            mapper.fieldOwner = fieldOwner
            mapper.topLevelAlias = topLevelAlias
            return mapper.remap(clazz)
        }
        clazz.name = remap(clazz.name)
        clazz.anonymousObjectOriginName = clazz.anonymousObjectOriginName?.let(remapper::mapType)
        clazz.typeParameters.replaceAll(this::remap)
        clazz.supertypes.replaceAll(this::remap)
        // 类上的旧式上下文接收者仍保存在二进制元数据中，没有等价的命名参数 API。
        clazz.contextReceiverTypes.replaceAll(this::remap)
        clazz.annotations.replaceAll(this::remap)
        val entries = mutableSetOf<String>()
        clazz.kmEnumEntries.forEach {
            it.name = remapper.mapFieldName(owner, it.name, "L$owner;")
            require(entries.add(it.name)) { "Kotlin 枚举项映射冲突：$owner.${it.name}" }
            it.annotations.replaceAll(this::remap)
        }
        clazz.inlineClassUnderlyingType = clazz.inlineClassUnderlyingType?.let { remap(it) }
        clazz.functions.replaceAll(this::remap)
        clazz.properties.replaceAll(this::remap)
        clazz.typeAliases.replaceAll(this::remap)
        clazz.constructors.replaceAll(this::remap)

        // Kotlin 保存短名，和 JVM InnerClasses 的 inner_name 必须使用相同映射。
        fun inner(short: String): String = remapper.mapInnerClassName("$owner\$$short", owner, short)
        clazz.nestedClasses.replaceAll(::inner)
        require(clazz.nestedClasses.distinct().size == clazz.nestedClasses.size) { "Kotlin 嵌套类映射冲突：$owner" }
        clazz.companionObject = clazz.companionObject?.let(::inner)
        clazz.sealedSubclasses.replaceAll(this::remap)
        clazz.localDelegatedProperties.replaceAll(this::remap)
        return clazz
    }

    fun remap(lambda: KmLambda): KmLambda {
        lambda.function = remap(lambda.function)
        return lambda
    }

    fun remap(pkg: KmPackage): KmPackage {
        // 单类访问器没有 Tiny 的全量分析阶段，仍能直接解析本文件内的别名。
        if (owner != null && topLevelAlias == null && pkg.typeAliases.isNotEmpty()) {
            fun scope(host: String): String {
                val path = logicalPackage.replace('.', '/').ifEmpty { host.substringBeforeLast('/', "") }
                return if (path.isEmpty()) "" else "$path/"
            }
            val before = scope(owner)
            val after = scope(remapper.mapType(owner))
            val aliases = pkg.typeAliases.associate { before + it.name to after + it.name }
            val mapper = KotlinClassRemapper(remapper, owner)
            mapper.fieldOwner = fieldOwner
            mapper.topLevelAlias = { _, reference -> aliases[reference.name] ?: reference.name }
            return mapper.remap(pkg)
        }
        pkg.functions.replaceAll(this::remap)
        pkg.properties.replaceAll(this::remap)
        pkg.typeAliases.replaceAll(this::remap)
        pkg.localDelegatedProperties.replaceAll(this::remap)
        return pkg
    }

    private fun remap(name: ClassName): ClassName {
        val internalName = name.toJvmInternalName().replace('.', '$')
        val mapped = remapper.map(internalName)
        // 未映射的名字必须逐字保留，局部类和普通类名中的美元符号不是嵌套分隔符。
        if (mapped == internalName) return name
        if (name.isLocalClassName()) return ".$mapped"
        return if ('.' in name) mapped.replace('$', '.') else mapped
    }

    private fun remap(type: KmType): KmType = remapType(type, null)

    private fun remapType(
        type: KmType,
        expansion: KmType?,
    ): KmType {
        // 缩写使用的是原始展开类型。先定位声明，再对展开类型及其实参执行 Tiny 映射。
        type.abbreviatedType = type.abbreviatedType?.let { remapType(it, type) }
        type.classifier =
            when (val classifier = type.classifier) {
                is KmClassifier.Class -> KmClassifier.Class(remap(classifier.name))
                is KmClassifier.TypeParameter -> KmClassifier.TypeParameter(classifier.id)
                is KmClassifier.TypeAlias -> KmClassifier.TypeAlias(remapAlias(KotlinAliasReference(classifier.name, type, expansion)))
            }
        type.arguments.replaceAll(this::remap)
        type.outerType = type.outerType?.let { remap(it) }
        type.flexibleTypeUpperBound = type.flexibleTypeUpperBound?.let { remap(it) }
        type.annotations.replaceAll(this::remap)
        return type
    }

    private fun remapAlias(reference: KotlinAliasReference): String {
        val name = reference.name
        // 嵌套别名的宿主是类，最后一个分隔符后为逻辑名，不能当作字段或内部类改名。
        if ('.' in name) return remap(name.substringBeforeLast('.')) + "." + name.substringAfterLast('.')
        return owner?.let { topLevelAlias?.invoke(it, reference) } ?: name
    }

    private fun remap(function: KmFunction): KmFunction {
        function.lambdaClassOriginName = function.lambdaClassOriginName?.let(remapper::mapType)
        function.typeParameters.replaceAll(this::remap)
        function.receiverParameterType = function.receiverParameterType?.let { remap(it) }
        function.contextParameters.replaceAll(this::remap)
        function.annotations.replaceAll(this::remap)
        function.extensionReceiverParameterAnnotations.replaceAll(this::remap)
        function.valueParameters.replaceAll(this::remap)
        function.returnType = remap(function.returnType)
        function.contract?.effects?.forEach { effect ->
            effect.constructorArguments.forEach(::remapEffect)
            effect.conclusion?.let(::remapEffect)
        }
        function.signature = function.signature?.let { remap(it) }
        return function
    }

    private fun remapEffect(expression: KmEffectExpression) {
        expression.isInstanceType = expression.isInstanceType?.let { remap(it) }
        expression.andArguments.forEach(::remapEffect)
        expression.orArguments.forEach(::remapEffect)
    }

    private fun remap(property: KmProperty): KmProperty {
        property.typeParameters.replaceAll(this::remap)
        property.receiverParameterType = property.receiverParameterType?.let { remap(it) }
        property.contextParameters.replaceAll(this::remap)
        property.annotations.replaceAll(this::remap)
        property.extensionReceiverParameterAnnotations.replaceAll(this::remap)
        property.backingFieldAnnotations.replaceAll(this::remap)
        property.delegateFieldAnnotations.replaceAll(this::remap)
        property.getter.annotations.replaceAll(this::remap)
        property.setter?.annotations?.replaceAll(this::remap)
        property.setterParameter = property.setterParameter?.let { remap(it) }
        property.returnType = remap(property.returnType)
        property.fieldSignature = property.fieldSignature?.let { remap(it) }
        property.getterSignature = property.getterSignature?.let { remap(it) }
        property.setterSignature = property.setterSignature?.let { remap(it) }
        property.syntheticMethodForAnnotations = property.syntheticMethodForAnnotations?.let { remap(it) }
        property.syntheticMethodForDelegate = property.syntheticMethodForDelegate?.let { remap(it) }
        return property
    }

    private fun remap(typeAlias: KmTypeAlias): KmTypeAlias {
        typeAlias.typeParameters.replaceAll(this::remap)
        typeAlias.underlyingType = remap(typeAlias.underlyingType)
        typeAlias.expandedType = remap(typeAlias.expandedType)
        typeAlias.annotations.replaceAll(this::remap)
        return typeAlias
    }

    private fun remap(constructor: KmConstructor): KmConstructor {
        constructor.annotations.replaceAll(this::remap)
        constructor.valueParameters.replaceAll(this::remap)
        constructor.signature = constructor.signature?.let { remap(it) }
        return constructor
    }

    private fun remap(typeParameter: KmTypeParameter): KmTypeParameter {
        typeParameter.upperBounds.replaceAll(this::remap)
        typeParameter.annotations.replaceAll(this::remap)
        return typeParameter
    }

    private fun remap(typeProjection: KmTypeProjection): KmTypeProjection =
        KmTypeProjection(
            typeProjection.variance,
            typeProjection.type?.let {
                remap(it)
            },
        )

    private fun remap(flexibleTypeUpperBound: KmFlexibleTypeUpperBound): KmFlexibleTypeUpperBound =
        KmFlexibleTypeUpperBound(remap(flexibleTypeUpperBound.type), flexibleTypeUpperBound.typeFlexibilityId)

    private fun remap(valueParameter: KmValueParameter): KmValueParameter {
        valueParameter.annotations.replaceAll(this::remap)
        valueParameter.annotationParameterDefaultValue = valueParameter.annotationParameterDefaultValue?.let(::remapArgument)
        valueParameter.type = remap(valueParameter.type)
        valueParameter.varargElementType = valueParameter.varargElementType?.let { remap(it) }
        return valueParameter
    }

    private fun remap(annotation: KmAnnotation): KmAnnotation {
        val descriptor = "L${annotation.className.toJvmInternalName().replace('.', '$')};"
        val arguments = linkedMapOf<String, KmAnnotationArgument>()
        for ((name, argument) in annotation.arguments) {
            val mapped =
                if (remapper is TrRemapper) {
                    remapper.mapAnnotationAttributeName(descriptor, name, null)
                } else {
                    remapper.mapAnnotationAttributeName(descriptor, name)
                }
            require(arguments.put(mapped, remapArgument(argument)) == null) { "Kotlin 注解参数映射冲突：$descriptor.$mapped" }
        }
        return KmAnnotation(remap(annotation.className), arguments)
    }

    private fun remapArgument(argument: KmAnnotationArgument): KmAnnotationArgument =
        when (argument) {
            is KmAnnotationArgument.KClassValue -> {
                argument.copy(className = remap(argument.className))
            }

            is KmAnnotationArgument.ArrayKClassValue -> {
                argument.copy(className = remap(argument.className))
            }

            is KmAnnotationArgument.AnnotationValue -> {
                argument.copy(annotation = remap(argument.annotation))
            }

            is KmAnnotationArgument.ArrayValue -> {
                argument.copy(elements = argument.elements.map(::remapArgument))
            }

            is KmAnnotationArgument.EnumValue -> {
                val enumOwner = argument.enumClassName.toJvmInternalName().replace('.', '$')
                val entry = remapper.mapFieldName(enumOwner, argument.enumEntryName, "L$enumOwner;")
                KmAnnotationArgument.EnumValue(remap(argument.enumClassName), entry)
            }

            is KmAnnotationArgument.LiteralValue<*> -> {
                argument
            }
        }

    private fun remap(signature: JvmMethodSignature): JvmMethodSignature {
        // 使用与字节码访问器相同的原始宿主和描述符，继承传播由 TinyRemapper 的完整类路径负责。
        // <anonymous> 是挂起匿名函数的逻辑占位符，不是方法表中的声明。
        val name =
            if (owner == null || signature.name.startsWith('<')) {
                signature.name
            } else {
                remapper.mapMethodName(owner, signature.name, signature.descriptor)
            }
        return JvmMethodSignature(name, remapper.mapMethodDesc(signature.descriptor))
    }

    private fun remap(signature: JvmFieldSignature): JvmFieldSignature =
        JvmFieldSignature(
            owner?.let {
                val declaring = fieldOwner?.invoke(it, signature) ?: it
                remapper.mapFieldName(declaring, signature.name, signature.descriptor)
            } ?: signature.name,
            remapper.mapDesc(signature.descriptor),
        )
}
