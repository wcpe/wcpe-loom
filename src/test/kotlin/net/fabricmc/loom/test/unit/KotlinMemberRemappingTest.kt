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

import net.fabricmc.loom.kotlin.remapping.KotlinCallableDeclarations
import net.fabricmc.loom.kotlin.remapping.KotlinCallableReferences
import net.fabricmc.loom.kotlin.remapping.KotlinClassRemapper
import net.fabricmc.loom.kotlin.remapping.KotlinMetadataRemappingClassVisitor
import net.fabricmc.loom.kotlin.remapping.KotlinMetadataTinyRemapperExtensionImpl
import net.fabricmc.tinyremapper.IMappingProvider
import net.fabricmc.tinyremapper.TinyRemapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.analysis.Analyzer
import org.objectweb.asm.tree.analysis.BasicVerifier
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.contracts.ExperimentalContracts
import kotlin.metadata.ExperimentalAnnotationsInMetadata
import kotlin.metadata.ExperimentalContextReceivers
import kotlin.metadata.KmAnnotation
import kotlin.metadata.KmAnnotationArgument
import kotlin.metadata.KmClass
import kotlin.metadata.KmClassifier
import kotlin.metadata.KmContract
import kotlin.metadata.KmEffect
import kotlin.metadata.KmEffectExpression
import kotlin.metadata.KmEffectType
import kotlin.metadata.KmFunction
import kotlin.metadata.KmPackage
import kotlin.metadata.KmProperty
import kotlin.metadata.KmType
import kotlin.metadata.KmValueParameter
import kotlin.metadata.jvm.JvmFieldSignature
import kotlin.metadata.jvm.JvmMetadataVersion
import kotlin.metadata.jvm.JvmMethodSignature
import kotlin.metadata.jvm.KotlinClassMetadata
import kotlin.metadata.jvm.Metadata
import kotlin.metadata.jvm.fieldSignature
import kotlin.metadata.jvm.getterSignature
import kotlin.metadata.jvm.setterSignature
import kotlin.metadata.jvm.signature
import kotlin.reflect.KProperty

private class ReloadInput

private class CompanionStorage {
    companion object {
        @JvmField val count = 42
    }
}

private interface GameReload {
    var current: ReloadInput

    fun reload(input: ReloadInput): Runnable
}

private interface LoaderReload : GameReload

private class LocalDelegate {
    operator fun getValue(
        receiver: Nothing?,
        property: KProperty<*>,
    ): Int = property.name.length
}

private class LocalOwner {
    fun size(): Int {
        val ticket by LocalDelegate()
        return ticket
    }
}

private open class ReloadParent {
    private val slot = 2

    fun original() = slot
}

private class KotlinListener :
    ReloadParent(),
    LoaderReload {
    override var current = ReloadInput()
    val slot = 1

    override fun reload(input: ReloadInput): Runnable =
        object : Runnable {
            override fun run() {
                current = input
            }
        }

    fun binding() = ::reload
}

class KotlinMemberRemappingTest {
    @Test
    @OptIn(ExperimentalContextParameters::class)
    fun `隔离读取器同时保留旧版上下文接收者和新版上下文参数的类型`() {
        val mapper =
            object : Remapper(Opcodes.ASM9) {
                override fun map(internalName: String) = internalName.replace("api/", "mapped/")
            }
        for (version in listOf(JvmMetadataVersion(2, 1, 0), JvmMetadataVersion(2, 3, 0))) {
            fun argument() =
                KmValueParameter("input").apply {
                    type = KmType().apply { classifier = KmClassifier.Class("api/Input") }
                }
            val pkg =
                KmPackage().apply {
                    functions.add(
                        KmFunction("read").apply {
                            returnType = KmType().apply { classifier = KmClassifier.Class("kotlin/Int") }
                            contextParameters.add(argument())
                        },
                    )
                    properties.add(
                        KmProperty("current").apply {
                            returnType = KmType().apply { classifier = KmClassifier.Class("kotlin/Int") }
                            contextParameters.add(argument())
                        },
                    )
                }
            val source = KotlinClassMetadata.FileFacade(pkg, version, 0).write()
            val original = KotlinClassMetadata.readStrict(source) as KotlinClassMetadata.FileFacade
            KotlinClassRemapper(mapper).remap(original.kmPackage)
            val result = KotlinClassMetadata.readStrict(original.write()) as KotlinClassMetadata.FileFacade
            assertEquals(version, result.version)
            val expected = KmClassifier.Class("mapped/Input")
            assertEquals(
                expected,
                result.kmPackage.functions
                    .single()
                    .contextParameters
                    .single()
                    .type.classifier,
            )
            assertEquals(
                expected,
                result.kmPackage.properties
                    .single()
                    .contextParameters
                    .single()
                    .type.classifier,
            )
        }
    }

    @Test
    @OptIn(ExperimentalContextReceivers::class, ExperimentalContracts::class, ExperimentalAnnotationsInMetadata::class)
    fun `类上下文与契约递归类型以及注解参数使用真实映射`() {
        fun input() = KmType().apply { classifier = KmClassifier.Class("api/Input") }

        fun condition() = KmEffectExpression().apply { isInstanceType = input() }
        val nested =
            KmAnnotationArgument.AnnotationValue(
                KmAnnotation("api/Tag", mapOf("target" to KmAnnotationArgument.KClassValue("api/Input"))),
            )
        val values =
            KmAnnotationArgument.ArrayValue(
                listOf(
                    nested,
                    KmAnnotationArgument.ArrayKClassValue("api/Input", 2),
                    KmAnnotationArgument.EnumValue("api/Flag", "FIRST"),
                    KmAnnotationArgument.StringValue("api/Input"),
                ),
            )
        val effect =
            KmEffect(KmEffectType.RETURNS_CONSTANT, null).apply {
                constructorArguments.add(condition())
                conclusion =
                    condition().apply {
                        andArguments.add(condition().apply { orArguments.add(condition()) })
                    }
            }
        val declaration =
            KmClass().apply {
                name = "api/Holder"
                contextReceiverTypes.add(input())
                annotations.add(KmAnnotation("api/Wrapper", mapOf("items" to values)))
                functions.add(
                    KmFunction("check").apply {
                        returnType = input()
                        contract = KmContract().apply { effects.add(effect) }
                    },
                )
            }
        val mapper =
            object : Remapper(Opcodes.ASM9) {
                override fun map(internalName: String) = internalName.replace("api/", "mapped/")

                override fun mapFieldName(
                    owner: String,
                    name: String,
                    descriptor: String,
                ) = if (owner == "api/Flag" && descriptor == "Lapi/Flag;" && name == "FIRST") "field_1" else name

                override fun mapAnnotationAttributeName(
                    descriptor: String,
                    name: String,
                ) = if (descriptor == "Lapi/Tag;" && name == "target") "kind" else name
            }
        KotlinClassRemapper(mapper).remap(declaration)
        val mapped = KmClassifier.Class("mapped/Input")
        assertEquals(mapped, declaration.contextReceiverTypes.single().classifier)
        assertEquals(
            mapped,
            effect.constructorArguments
                .single()
                .isInstanceType
                ?.classifier,
        )
        assertEquals(mapped, effect.conclusion?.isInstanceType?.classifier)
        assertEquals(
            mapped,
            effect.conclusion
                ?.andArguments
                ?.single()
                ?.orArguments
                ?.single()
                ?.isInstanceType
                ?.classifier,
        )
        val annotation = declaration.annotations.single()
        assertEquals("mapped/Wrapper", annotation.className)
        val arguments = (annotation.arguments.getValue("items") as KmAnnotationArgument.ArrayValue).elements
        val tag = (arguments[0] as KmAnnotationArgument.AnnotationValue).annotation
        assertEquals("mapped/Tag", tag.className)
        assertEquals(KmAnnotationArgument.KClassValue("mapped/Input"), tag.arguments.getValue("kind"))
        assertEquals(KmAnnotationArgument.ArrayKClassValue("mapped/Input", 2), arguments[1])
        assertEquals(KmAnnotationArgument.EnumValue("mapped/Flag", "field_1"), arguments[2])
        assertEquals(KmAnnotationArgument.StringValue("api/Input"), arguments[3])
    }

    @Test
    fun `外部接口传播真实覆写名并保持逻辑名和同名字段`(
        @TempDir project: Path,
    ) {
        val root = "net/fabricmc/loom/test/unit/"
        val listener = root + "KotlinListener"
        val parent = root + "GameReload"
        val storage = root + "CompanionStorage"
        val resource = "L${root}ReloadInput;"
        val descriptor = "($resource)Ljava/lang/Runnable;"

        fun source(name: String): Path {
            val path = project.resolve("$name.class")
            requireNotNull(javaClass.classLoader.getResourceAsStream("$root$name.class")).use { Files.copy(it, path) }
            return path
        }

        val remapper =
            TinyRemapper
                .newRemapper()
                .withMappings {
                    it.acceptClass(root + "ReloadInput", "mapped/Input")
                    it.acceptMethod(IMappingProvider.Member(parent, "reload", descriptor), "method_1")
                    it.acceptMethod(IMappingProvider.Member(parent, "getCurrent", "()$resource"), "method_2")
                    it.acceptMethod(IMappingProvider.Member(parent, "setCurrent", "($resource)V"), "method_3")
                    it.acceptField(IMappingProvider.Member(root + "ReloadParent", "slot", "I"), "parentSlot")
                    it.acceptField(IMappingProvider.Member(storage, "count", "I"), "field_42")
                }.extension(KotlinMetadataTinyRemapperExtensionImpl)
                .build()
        val output = ConcurrentHashMap<String, ClassNode>()
        try {
            remapper.readClassPath(source("GameReload"), source("LoaderReload"), source("ReloadParent"), source("ReloadInput"))
            remapper.readInputs(source("KotlinListener"), source("KotlinListener\$reload\$1"), source("KotlinListener\$binding\$1"))
            remapper.readInputs(source("CompanionStorage"), source("CompanionStorage\$Companion"))
            remapper.apply { name, bytes -> output[name] = ClassNode().also { ClassReader(bytes).accept(it, 0) } }
        } finally {
            remapper.finish()
        }

        val type = output.getValue(listener)
        val metadata = type.visibleAnnotations.single { it.desc == "Lkotlin/Metadata;" }
        val parsed = KotlinClassMetadata.readStrict(metadata.header()) as KotlinClassMetadata.Class
        val method = parsed.kmClass.functions.single { it.name == "reload" }
        val mapped = "(Lmapped/Input;)Ljava/lang/Runnable;"
        assertEquals("method_1", method.signature?.name)
        assertEquals(mapped, method.signature?.descriptor)
        assertTrue(type.methods.any { it.name == "method_1" && it.desc == mapped })
        val current = parsed.kmClass.properties.single { it.name == "current" }
        assertEquals("method_2", current.getterSignature?.name)
        assertEquals("method_3", current.setterSignature?.name)
        assertEquals(
            "slot",
            parsed.kmClass.properties
                .single { it.name == "slot" }
                .fieldSignature
                ?.name,
        )
        val anonymous = output.getValue("$listener\$reload\$1")
        assertEquals("method_1", anonymous.outerMethod)
        assertEquals(mapped, anonymous.outerMethodDesc)
        val reference = output.getValue("$listener\$binding\$1")
        val constants =
            reference.methods
                .single { it.name == "<init>" }
                .instructions
                .filterIsInstance<LdcInsnNode>()
        assertTrue(constants.any { it.cst == "method_1$mapped" })
        assertEquals(listOf(method.name, "method_1$mapped"), constants.mapNotNull { it.cst as? String })
        assertTrue(output.getValue(storage).fields.any { it.name == "field_42" && it.desc == "I" })
        val companion = output.getValue("$storage\$Companion").visibleAnnotations.single { it.desc == "Lkotlin/Metadata;" }
        val companionMetadata = KotlinClassMetadata.readStrict(companion.header()) as KotlinClassMetadata.Class
        assertEquals(
            "field_42",
            companionMetadata.kmClass.properties
                .single { it.name == "count" }
                .fieldSignature
                ?.name,
        )
    }

    @Test
    fun `局部委托属性只按真实宿主中的声明索引和属性名绑定`() {
        val owner = "net/fabricmc/loom/test/unit/LocalOwner"
        val raw = requireNotNull(javaClass.classLoader.getResourceAsStream("$owner.class")).use { it.readBytes() }
        val output = ClassNode()
        ClassReader(raw).accept(KotlinMetadataRemappingClassVisitor(object : Remapper(Opcodes.ASM9) {}, output), 0)
        val locals = output.methods.flatMap { it.instructions.filterIsInstance<LdcInsnNode>() }
        assertTrue(locals.any { it.cst == "<v#0>" })
        val remapper = TinyRemapper.newRemapper().build()
        try {
            val environment = remapper.environment
            val declarations = KotlinCallableDeclarations()
            ClassReader(raw).accept(declarations.insertAnalyzeVisitor(true, environment.mrjVersion, owner, null, null), 0)
            val references = KotlinCallableReferences(environment.remapper, environment, declarations)

            fun property(
                name: String,
                signature: String,
                host: String = owner,
                kind: String = "PropertyReference0Impl",
            ): List<String> {
                val method = MethodNode(Opcodes.ACC_STATIC, "property", "()Ljava/lang/Object;", null, null)
                val type = "kotlin/jvm/internal/$kind"
                method.visitCode()
                method.visitTypeInsn(Opcodes.NEW, type)
                method.visitInsn(Opcodes.DUP)
                method.visitLdcInsn(Type.getObjectType(host))
                method.visitLdcInsn(name)
                method.visitLdcInsn(signature)
                method.visitInsn(Opcodes.ICONST_0)
                method.visitMethodInsn(
                    Opcodes.INVOKESPECIAL,
                    type,
                    "<init>",
                    "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;I)V",
                    false,
                )
                method.visitInsn(Opcodes.ARETURN)
                method.visitMaxs(6, 0)
                method.visitEnd()
                references.remapConstructors(owner, method)
                return method.instructions.filterIsInstance<LdcInsnNode>().mapNotNull { it.cst as? String }
            }
            assertEquals(listOf("ticket", "<v#0>"), property("ticket", "<v#0>"))
            assertThrows(IllegalArgumentException::class.java) { property("other", "<v#0>") }
            assertThrows(IllegalArgumentException::class.java) { property("ticket", "<v#1>") }
            assertThrows(IllegalArgumentException::class.java) { property("ticket", "<v#0>", "other/Owner") }
            assertThrows(IllegalArgumentException::class.java) { property("ticket", "<v#x>") }
            assertThrows(IllegalArgumentException::class.java) { property("ticket", "<v#0>", kind = "FunctionReferenceImpl") }
        } finally {
            remapper.finish()
        }
    }

    @Test
    fun `同级重复声明与分析先后无关且输入类优先`() {
        val owner = "net/fabricmc/loom/test/unit/LocalOwner"
        val raw = requireNotNull(javaClass.classLoader.getResourceAsStream("$owner.class")).use { it.readBytes() }
        val other =
            ClassWriter(0)
                .apply {
                    visit(Opcodes.V17, Opcodes.ACC_PUBLIC, owner, null, "java/lang/Object", null)
                    visitEnd()
                }.toByteArray()
        val remapper = TinyRemapper.newRemapper().build()
        try {
            val environment = remapper.environment
            for (order in listOf(listOf(raw, other), listOf(other, raw))) {
                val declarations = KotlinCallableDeclarations()

                fun analyze(
                    bytes: ByteArray,
                    input: Boolean,
                ) {
                    ClassReader(bytes).accept(declarations.insertAnalyzeVisitor(input, environment.mrjVersion, owner, null, null), 0)
                }
                order.forEach { analyze(it, false) }
                assertThrows(IllegalArgumentException::class.java) { declarations.localProperty(environment, owner, 0) }
                analyze(raw, true)
                analyze(raw, true)
                analyze(other, false)
                assertEquals("ticket", declarations.localProperty(environment, owner, 0))
            }
        } finally {
            remapper.finish()
        }
    }

    @Test
    fun `多文件部件与属性引用按真实门面字段映射`(
        @TempDir project: Path,
    ) {
        val facade = "fixture/Api"
        val part = "fixture/Api__FirstKt"
        val version = JvmMetadataVersion(2, 1, 0)
        val field = JvmFieldSignature("count", "I")
        val pkg =
            KmPackage().apply {
                properties +=
                    KmProperty("count").apply {
                        returnType = KmType().apply { classifier = KmClassifier.Class("kotlin/Int") }
                        fieldSignature = field
                    }
            }

        fun source(
            owner: String,
            header: Metadata,
        ): Path {
            val writer = ClassWriter(0)
            writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC or Opcodes.ACC_FINAL, owner, null, "java/lang/Object", null)
            writer.visitAnnotation("Lkotlin/Metadata;", true).apply {
                visit("k", header.kind)
                visit("mv", header.metadataVersion)
                visit("xs", header.extraString)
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
            if (owner == facade) {
                writer
                    .visitField(
                        Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL,
                        field.name,
                        field.descriptor,
                        null,
                        42,
                    ).visitEnd()
            }
            writer.visitEnd()
            return Files.write(project.resolve(owner.substringAfterLast('/') + ".class"), writer.toByteArray())
        }

        val facadeFile = source(facade, KotlinClassMetadata.MultiFileClassFacade(listOf(part), version, 0).write())
        val partFile = source(part, KotlinClassMetadata.MultiFileClassPart(pkg, facade, version, 0).write())
        val remapper =
            TinyRemapper
                .newRemapper()
                .withMappings {
                    it.acceptClass(facade, "mapped/Api")
                    it.acceptField(IMappingProvider.Member(facade, "count", "I"), "field_42")
                }.extension(KotlinMetadataTinyRemapperExtensionImpl)
                .build()
        val output = ConcurrentHashMap<String, ClassNode>()
        try {
            remapper.readInputs(facadeFile, partFile)
            remapper.apply { name, bytes -> output[name] = ClassNode().also { ClassReader(bytes).accept(it, 0) } }
            val declarations = KotlinCallableDeclarations()
            val environment = remapper.environment

            fun analyze(
                name: String,
                path: Path,
            ) {
                ClassReader(
                    Files.readAllBytes(path),
                ).accept(declarations.insertAnalyzeVisitor(true, environment.mrjVersion, name, null, null), 0)
            }
            analyze(part, partFile)
            assertThrows(IllegalArgumentException::class.java) { declarations.fieldOwner(environment, part, field) }
            analyze(facade, facadeFile)
            val references = KotlinCallableReferences(environment.remapper, environment, declarations)
            val method = MethodNode(Opcodes.ACC_STATIC, "property", "()Ljava/lang/Object;", null, null)
            val ref = "kotlin/jvm/internal/PropertyReference0Impl"
            method.visitCode()
            method.visitTypeInsn(Opcodes.NEW, ref)
            method.visitInsn(Opcodes.DUP)
            method.visitLdcInsn(Type.getObjectType(part))
            method.visitLdcInsn("count")
            method.visitLdcInsn("getCount()I")
            method.visitInsn(Opcodes.ICONST_1)
            method.visitMethodInsn(Opcodes.INVOKESPECIAL, ref, "<init>", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;I)V", false)
            method.visitInsn(Opcodes.ARETURN)
            method.visitMaxs(6, 0)
            method.visitEnd()
            references.remapConstructors(part, method)
            assertEquals(
                listOf("count", "getField_42()I"),
                method.instructions.filterIsInstance<LdcInsnNode>().mapNotNull { it.cst as? String },
            )
        } finally {
            remapper.finish()
        }
        assertEquals(
            "field_42",
            output
                .getValue("mapped/Api")
                .fields
                .single()
                .name,
        )
        val annotation = output.getValue(part).visibleAnnotations.single { it.desc == "Lkotlin/Metadata;" }
        val parsed = KotlinClassMetadata.readStrict(annotation.header()) as KotlinClassMetadata.MultiFileClassPart
        assertEquals("mapped/Api", parsed.facadeClassName)
        val property = parsed.kmPackage.properties.single()
        assertEquals("count", property.name)
        assertEquals(JvmFieldSignature("field_42", "I"), property.fieldSignature)
    }

    @Test
    fun `Java 继承字段按声明宿主映射虚拟 getter 且真实方法优先`(
        @TempDir project: Path,
    ) {
        val parent = "fixture/Parent"
        val child = "fixture/Child"
        val caller = "fixture/References"
        val reference = "kotlin/jvm/internal/PropertyReference1Impl"

        fun write(
            owner: String,
            superName: String = "java/lang/Object",
            body: ClassWriter.() -> Unit = {},
        ): Path {
            val bytes =
                ClassWriter(0)
                    .apply {
                        visit(Opcodes.V17, Opcodes.ACC_PUBLIC, owner, null, superName, null)
                        body()
                        visitEnd()
                    }.toByteArray()
            return Files.write(project.resolve(owner.substringAfterLast('/') + ".class"), bytes)
        }
        val base =
            write(parent) {
                visitField(Opcodes.ACC_PUBLIC, "count", "I", null, null).visitEnd()
                visitField(Opcodes.ACC_PUBLIC, "isReady", "Z", null, null).visitEnd()
                visitField(Opcodes.ACC_PUBLIC, "value", "I", null, null).visitEnd()
                visitField(Opcodes.ACC_PUBLIC, "secret", "I", null, null).visitEnd()
                visitField(Opcodes.ACC_PRIVATE, "hidden", "I", null, null).visitEnd()
                visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_NATIVE, "getValue", "()I", null, null).visitEnd()
                visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_NATIVE, "getSecret", "()I", null, null).visitEnd()
                visitMethod(Opcodes.ACC_PRIVATE or Opcodes.ACC_NATIVE, "getHidden", "()I", null, null).visitEnd()
            }
        val references =
            write(caller) {
                val sites =
                    listOf(
                        Triple(child, "count", "getCount()I"),
                        Triple(child, "isReady", "isReady()Z"),
                        Triple(child, "value", "getValue()I"),
                        Triple(parent, "secret", "getSecret()I"),
                    )
                for ((owner, name, signature) in sites) {
                    visitMethod(Opcodes.ACC_PUBLIC or Opcodes.ACC_STATIC, name, "()Ljava/lang/Object;", null, null).apply {
                        visitCode()
                        visitTypeInsn(Opcodes.NEW, reference)
                        visitInsn(Opcodes.DUP)
                        visitLdcInsn(Type.getObjectType(owner))
                        visitLdcInsn(name)
                        visitLdcInsn(signature)
                        visitInsn(Opcodes.ICONST_0)
                        visitMethodInsn(
                            Opcodes.INVOKESPECIAL,
                            reference,
                            "<init>",
                            "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;I)V",
                            false,
                        )
                        visitInsn(Opcodes.ARETURN)
                        visitMaxs(6, 0)
                        visitEnd()
                    }
                }
            }

        fun accessor(
            type: String,
            field: String,
            getter: String,
            readField: Boolean,
        ) = write(type, reference) {
            visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 0)
                visitLdcInsn(Type.getObjectType(child))
                visitLdcInsn(field)
                visitLdcInsn("$getter()I")
                visitInsn(Opcodes.ICONST_0)
                visitMethodInsn(
                    Opcodes.INVOKESPECIAL,
                    reference,
                    "<init>",
                    "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;I)V",
                    false,
                )
                visitInsn(Opcodes.RETURN)
                visitMaxs(5, 1)
                visitEnd()
            }
            visitMethod(Opcodes.ACC_PUBLIC, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null).apply {
                visitCode()
                visitVarInsn(Opcodes.ALOAD, 1)
                visitTypeInsn(Opcodes.CHECKCAST, child)
                if (readField) {
                    visitFieldInsn(Opcodes.GETFIELD, child, field, "I")
                } else {
                    visitMethodInsn(Opcodes.INVOKEVIRTUAL, child, getter, "()I", false)
                }
                visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
                visitInsn(Opcodes.ARETURN)
                visitMaxs(1, 2)
                visitEnd()
            }
        }
        val remapper =
            TinyRemapper
                .newRemapper()
                .withMappings {
                    it.acceptField(IMappingProvider.Member(parent, "count", "I"), "field_123")
                    it.acceptField(IMappingProvider.Member(parent, "isReady", "Z"), "isSelected")
                    it.acceptField(IMappingProvider.Member(parent, "value", "I"), "field_789")
                    it.acceptField(IMappingProvider.Member(parent, "secret", "I"), "field_900")
                    it.acceptMethod(IMappingProvider.Member(parent, "getValue", "()I"), "method_456")
                }.extension(KotlinMetadataTinyRemapperExtensionImpl)
                .build()
        val output = ClassNode()
        val readers = ConcurrentHashMap<String, List<String>>()
        try {
            remapper.readClassPath(base, write(child, parent))
            remapper.readInputs(
                references,
                accessor("fixture/ReadField", "value", "getValue", true),
                accessor("fixture/ReadMethod", "value", "getValue", false),
                accessor("fixture/PrivateCollision", "secret", "getSecret", true),
            )
            remapper.apply { name, bytes ->
                if (name == caller) {
                    ClassReader(bytes).accept(output, 0)
                } else {
                    val node = ClassNode().also { ClassReader(bytes).accept(it, 0) }
                    val constructor = node.methods.single { it.name == "<init>" }
                    readers[name] = constructor.instructions.filterIsInstance<LdcInsnNode>().mapNotNull { it.cst as? String }
                }
            }
            val environment = remapper.environment
            val declarations = KotlinCallableDeclarations()
            val emptyReader = MethodNode(Opcodes.ACC_PUBLIC, "get", "(Ljava/lang/Object;)Ljava/lang/Object;", null, null)
            emptyReader.visitCode()
            emptyReader.visitInsn(Opcodes.ACONST_NULL)
            emptyReader.visitInsn(Opcodes.ARETURN)
            emptyReader.visitMaxs(1, 2)
            emptyReader.visitEnd()
            assertThrows(IllegalArgumentException::class.java) {
                declarations.field(environment, parent, JvmMethodSignature("getValue", "()I"), "value", listOf(emptyReader))
            }
            assertThrows(IllegalArgumentException::class.java) {
                declarations.field(environment, parent, JvmMethodSignature("getHidden", "()I"), "hidden", emptyList())
            }
            assertThrows(IllegalArgumentException::class.java) {
                declarations.field(environment, parent, JvmMethodSignature("getCount", "()I"), null, emptyList())
            }
        } finally {
            remapper.finish()
        }
        val constants =
            output.methods.associate { method ->
                method.name to method.instructions.filterIsInstance<LdcInsnNode>().mapNotNull { it.cst as? String }
            }
        assertEquals(listOf("field_123", "getField_123()I"), constants.getValue("count"))
        assertEquals(listOf("isSelected", "isSelected()Z"), constants.getValue("isReady"))
        assertEquals(listOf("value", "method_456()I"), constants.getValue("value"))
        assertEquals(listOf("field_900", "getField_900()I"), constants.getValue("secret"))
        assertEquals(listOf("field_789", "getField_789()I"), readers.getValue("fixture/ReadField"))
        assertEquals(listOf("value", "method_456()I"), readers.getValue("fixture/ReadMethod"))
        assertEquals(listOf("field_900", "getField_900()I"), readers.getValue("fixture/PrivateCollision"))
    }

    @Test
    fun `静态宿主与暂存签名独立于动态逻辑名并保留其他字符串用途`() {
        val remapper =
            object : Remapper(Opcodes.ASM9) {
                override fun map(internalName: String) = if (internalName == "api/Input") "mapped/Input" else internalName

                override fun mapMethodName(
                    owner: String,
                    name: String,
                    descriptor: String,
                ): String {
                    assertEquals("api/Api", owner)
                    assertEquals("read", name)
                    assertEquals("(Lapi/Input;)I", descriptor)
                    return "method_21"
                }
            }
        val type = "kotlin/jvm/internal/FunctionReferenceImpl"
        val signature = "read(Lapi/Input;)I"
        val owner = Type.getObjectType("api/Api")
        val method = MethodNode(Opcodes.ACC_STATIC, "wrap", "(Ljava/lang/String;I)Ljava/lang/String;", null, null)
        method.visitCode()
        method.visitLdcInsn(owner)
        method.visitVarInsn(Opcodes.ASTORE, 2)
        method.visitLdcInsn(signature)
        method.visitVarInsn(Opcodes.ASTORE, 3)
        method.visitLdcInsn("read")
        method.visitVarInsn(Opcodes.ASTORE, 4)
        for (nameSlot in listOf(0, 4)) {
            method.visitTypeInsn(Opcodes.NEW, type)
            method.visitInsn(Opcodes.DUP)
            method.visitInsn(Opcodes.ICONST_1)
            method.visitVarInsn(Opcodes.ALOAD, 2)
            method.visitVarInsn(Opcodes.ALOAD, nameSlot)
            method.visitVarInsn(Opcodes.ALOAD, 3)
            method.visitVarInsn(Opcodes.ILOAD, 1)
            method.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                type,
                "<init>",
                "(ILjava/lang/Class;Ljava/lang/String;Ljava/lang/String;I)V",
                false,
            )
            method.visitInsn(Opcodes.POP)
        }
        method.visitVarInsn(Opcodes.ALOAD, 3)
        method.visitInsn(Opcodes.ARETURN)
        method.visitMaxs(7, 5)
        method.visitEnd()
        KotlinCallableReferences(remapper).remapConstructors("api/Wrapper", method)
        val mapped = "method_21(Lmapped/Input;)I"
        val constants = method.instructions.filterIsInstance<LdcInsnNode>().map { it.cst }
        assertEquals(listOf(owner, signature, "read", mapped, "method_21", mapped), constants)
        assertEquals(Opcodes.ALOAD, method.instructions.last.previous.opcode)
    }

    @Test
    fun `签名与原始形参合流不能被常量覆盖，同值分支在调用点保留强转和标志`() {
        val mapper =
            object : Remapper(Opcodes.ASM9) {
                override fun mapMethodName(
                    owner: String,
                    name: String,
                    descriptor: String,
                ) = if (owner == "api/Api" && name == "read" && descriptor == "()I") "method_21" else name
            }
        val type = "kotlin/jvm/internal/FunctionReferenceImpl"

        fun factory(initial: String?): MethodNode {
            val body = MethodNode(Opcodes.ACC_STATIC, "make", "(Ljava/lang/String;ZI)Ljava/lang/Object;", null, null)
            body.visitCode()
            if (initial != null) {
                body.visitLdcInsn(initial)
                body.visitVarInsn(Opcodes.ASTORE, 0)
            }
            val merge = Label()
            body.visitVarInsn(Opcodes.ILOAD, 1)
            body.visitJumpInsn(Opcodes.IFEQ, merge)
            body.visitLdcInsn("read()I")
            body.visitVarInsn(Opcodes.ASTORE, 0)
            body.visitLabel(merge)
            body.visitTypeInsn(Opcodes.NEW, type)
            body.visitInsn(Opcodes.DUP)
            body.visitInsn(Opcodes.ICONST_1)
            body.visitLdcInsn(Type.getObjectType("api/Api"))
            body.visitLdcInsn("read")
            body.visitVarInsn(Opcodes.ALOAD, 0)
            body.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/String")
            body.visitVarInsn(Opcodes.ILOAD, 2)
            body.visitMethodInsn(Opcodes.INVOKESPECIAL, type, "<init>", "(ILjava/lang/Class;Ljava/lang/String;Ljava/lang/String;I)V", false)
            body.visitInsn(Opcodes.ARETURN)
            body.visitMaxs(7, 3)
            body.visitEnd()
            return body
        }
        for (initial in listOf(null, "other()I")) {
            val ambiguous = factory(initial)
            val original = ambiguous.instructions.toList()
            assertThrows(IllegalArgumentException::class.java) {
                KotlinCallableReferences(mapper).remapConstructors("api/Wrapper", ambiguous)
            }
            assertEquals(original, ambiguous.instructions.toList())
        }
        val same = factory("read()I")
        KotlinCallableReferences(mapper).remapConstructors("api/Wrapper", same)
        Analyzer(BasicVerifier()).analyze("api/Wrapper", same)
        val constants = same.instructions.filterIsInstance<LdcInsnNode>().mapNotNull { it.cst as? String }
        assertEquals(listOf("read()I", "read()I", "read", "method_21", "method_21()I"), constants)
        assertTrue(same.instructions.any { it.opcode == Opcodes.CHECKCAST })
        assertEquals(Opcodes.ILOAD, same.instructions.last.previous.previous.opcode)
    }

    @Test
    fun `旧式声明容器的 Class 参数按来源解析，布尔属性名与改名后的 getter 保持独立`() {
        val mapper =
            object : Remapper(Opcodes.ASM9) {
                override fun mapMethodName(
                    owner: String,
                    name: String,
                    descriptor: String,
                ): String {
                    assertEquals("api/Bean", owner)
                    assertEquals("isReady", name)
                    assertEquals("()Z", descriptor)
                    return "method_42"
                }
            }
        for (property in listOf(false, true)) {
            val type = "kotlin/jvm/internal/" + if (property) "MutablePropertyReference1Impl" else "FunctionReferenceImpl"
            val method = MethodNode(Opcodes.ACC_STATIC, "wrap", "()Ljava/lang/Object;", null, null)
            method.visitCode()
            method.visitLdcInsn(Type.getObjectType("api/Bean"))
            method.visitVarInsn(Opcodes.ASTORE, 0)
            method.visitTypeInsn(Opcodes.NEW, type)
            method.visitInsn(Opcodes.DUP)
            if (!property) method.visitInsn(Opcodes.ICONST_1)
            method.visitVarInsn(Opcodes.ALOAD, 0)
            method.visitMethodInsn(
                Opcodes.INVOKESTATIC,
                "kotlin/jvm/internal/Reflection",
                "getOrCreateKotlinClass",
                "(Ljava/lang/Class;)Lkotlin/reflect/KClass;",
                false,
            )
            method.visitLdcInsn("isReady")
            method.visitLdcInsn("isReady()Z")
            val prefix = if (property) "(" else "(I"
            method.visitMethodInsn(
                Opcodes.INVOKESPECIAL,
                type,
                "<init>",
                prefix + "Lkotlin/reflect/KDeclarationContainer;Ljava/lang/String;Ljava/lang/String;)V",
                false,
            )
            method.visitInsn(Opcodes.ARETURN)
            method.visitMaxs(6, 1)
            method.visitEnd()
            KotlinCallableReferences(mapper).remapConstructors("api/Wrapper", method)
            Analyzer(BasicVerifier()).analyze("api/Wrapper", method)
            val constants = method.instructions.filterIsInstance<LdcInsnNode>().mapNotNull { it.cst as? String }
            assertEquals(listOf(if (property) "isReady" else "method_42", "method_42()Z"), constants)
        }
    }

    @Test
    fun `动态宿主不能猜测目标方法名但签名中的类仍需重映射`() {
        val remapper =
            object : Remapper(Opcodes.ASM9) {
                override fun map(internalName: String) = if (internalName == "api/Input") "mapped/Input" else internalName

                override fun mapMethodName(
                    owner: String,
                    name: String,
                    descriptor: String,
                ): String = error("动态宿主没有静态成员的映射依据")
            }
        val method = MethodNode(Opcodes.ACC_STATIC, "wrap", "(Ljava/lang/Class;)Ljava/lang/Object;", null, null)
        val type = "kotlin/jvm/internal/FunctionReferenceImpl"
        method.visitCode()
        method.visitTypeInsn(Opcodes.NEW, type)
        method.visitInsn(Opcodes.DUP)
        method.visitInsn(Opcodes.ICONST_1)
        method.visitVarInsn(Opcodes.ALOAD, 0)
        method.visitLdcInsn("read")
        method.visitLdcInsn("read(Lapi/Input;)I")
        method.visitInsn(Opcodes.ICONST_0)
        method.visitMethodInsn(Opcodes.INVOKESPECIAL, type, "<init>", "(ILjava/lang/Class;Ljava/lang/String;Ljava/lang/String;I)V", false)
        method.visitInsn(Opcodes.ARETURN)
        method.visitMaxs(7, 1)
        method.visitEnd()
        KotlinCallableReferences(remapper).remapConstructors("api/Wrapper", method)
        assertEquals(listOf("read", "read(Lmapped/Input;)I"), method.instructions.filterIsInstance<LdcInsnNode>().map { it.cst })
        val dynamic = MethodNode(Opcodes.ACC_STATIC, "wrap", "(Ljava/lang/Class;Ljava/lang/String;I)Ljava/lang/Object;", null, null)
        dynamic.visitCode()
        dynamic.visitTypeInsn(Opcodes.NEW, type)
        dynamic.visitInsn(Opcodes.DUP)
        dynamic.visitInsn(Opcodes.ICONST_1)
        dynamic.visitVarInsn(Opcodes.ALOAD, 0)
        dynamic.visitVarInsn(Opcodes.ALOAD, 1)
        dynamic.visitLdcInsn("read(Lapi/Input;)I")
        dynamic.visitVarInsn(Opcodes.ILOAD, 2)
        dynamic.visitMethodInsn(Opcodes.INVOKESPECIAL, type, "<init>", "(ILjava/lang/Class;Ljava/lang/String;Ljava/lang/String;I)V", false)
        dynamic.visitInsn(Opcodes.ARETURN)
        dynamic.visitMaxs(7, 3)
        dynamic.visitEnd()
        KotlinCallableReferences(remapper).remapConstructors("api/Wrapper", dynamic)
        assertEquals(
            "read(Lmapped/Input;)I",
            dynamic.instructions
                .filterIsInstance<LdcInsnNode>()
                .single()
                .cst,
        )
    }

    private fun AnnotationNode.header(): Metadata {
        val entries = values.chunked(2).associate { it[0] as String to it[1] }
        return Metadata(
            kind = entries["k"] as? Int,
            metadataVersion = (entries.getValue("mv") as List<*>).map { it as Int }.toIntArray(),
            data1 = (entries.getValue("d1") as List<*>).map { it as String }.toTypedArray(),
            data2 = (entries.getValue("d2") as List<*>).map { it as String }.toTypedArray(),
            extraString = entries["xs"] as? String,
            extraInt = entries["xi"] as? Int,
        )
    }

    @Test
    fun `仅更新引用目标且保留普通字符串和逻辑名`() {
        val remapper =
            object : Remapper(Opcodes.ASM9) {
                override fun mapMethodName(
                    owner: String,
                    name: String,
                    descriptor: String,
                ) = if (owner == "api/Target" && name == "getFoo" && descriptor == "()I") "method_4" else name
            }
        val output = ClassNode()
        val visitor = KotlinMetadataRemappingClassVisitor(remapper, output)
        visitor.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "api/Adapter", null, "java/lang/Object", null)
        val method = requireNotNull(visitor.visitMethod(0, "getFunctionDelegate", "()Ljava/lang/Object;", null, null))
        val ref = "kotlin/jvm/internal/PropertyReference1Impl"
        method.visitCode()
        method.visitLdcInsn("getFoo()I")
        method.visitInsn(Opcodes.POP)
        method.visitTypeInsn(Opcodes.NEW, ref)
        method.visitInsn(Opcodes.DUP)
        method.visitLdcInsn(Type.getObjectType("api/Target"))
        method.visitLdcInsn("foo")
        method.visitLdcInsn("getFoo()I")
        method.visitInsn(Opcodes.ICONST_0)
        method.visitMethodInsn(Opcodes.INVOKESPECIAL, ref, "<init>", "(Ljava/lang/Class;Ljava/lang/String;Ljava/lang/String;I)V", false)
        method.visitInsn(Opcodes.ARETURN)
        method.visitMaxs(6, 1)
        method.visitEnd()
        visitor.visitEnd()
        val constants =
            output.methods
                .single()
                .instructions
                .filterIsInstance<LdcInsnNode>()
                .map { it.cst }
        assertEquals(listOf("getFoo()I", Type.getObjectType("api/Target"), "foo", "method_4()I"), constants)
    }

    @Test
    fun `重写声明载荷保留逻辑包扩展字符串与版本字段`() {
        val source = ClassNode()
        val path = "net/fabricmc/loom/test/unit/KotlinListener.class"
        requireNotNull(javaClass.classLoader.getResourceAsStream(path)).use { ClassReader(it).accept(source, 0) }
        val annotation = source.visibleAnnotations.single { it.desc == "Lkotlin/Metadata;" }
        annotation.visit("pn", "original.logical")
        annotation.visit("xs", "source-extra")
        val original = annotation.values.chunked(2).associate { it[0] to it[1] }
        val output = ClassNode()
        val remapper =
            object : Remapper(Opcodes.ASM9) {
                override fun map(internalName: String) =
                    if (internalName == "net/fabricmc/loom/test/unit/ReloadInput") "mapped/Input" else internalName
            }
        source.accept(KotlinMetadataRemappingClassVisitor(remapper, output))
        val result = output.visibleAnnotations.single { it.desc == "Lkotlin/Metadata;" }
        val fields = result.values.chunked(2).associate { it[0] to it[1] }
        for (key in listOf("mv", "xi", "pn", "xs")) {
            assertEquals(original.getValue(key), fields.getValue(key))
        }
        val metadata = KotlinClassMetadata.readStrict(result.header()) as KotlinClassMetadata.Class
        val declaration = metadata.kmClass.functions.single { it.name == "reload" }
        assertEquals("(Lmapped/Input;)Ljava/lang/Runnable;", declaration.signature?.descriptor)
    }

    @Test
    fun `旧引用按三个访问器的返回值绑定目标`() {
        val output = ClassNode()
        val remapper =
            object : Remapper(Opcodes.ASM9) {
                override fun mapMethodName(
                    owner: String,
                    name: String,
                    descriptor: String,
                ) = if (owner == "api/Target" && name == "reload" && descriptor == "()V") "method_9" else name
            }
        val visitor = KotlinMetadataRemappingClassVisitor(remapper, output)
        visitor.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "api/Reference", null, "kotlin/jvm/internal/FunctionReference", null)
        for ((key, literal) in listOf("getSignature" to "reload()V", "getName" to "reload")) {
            val method = requireNotNull(visitor.visitMethod(Opcodes.ACC_PUBLIC, key, "()Ljava/lang/String;", null, null))
            method.visitCode()
            method.visitLdcInsn(literal)
            method.visitInsn(Opcodes.ARETURN)
            method.visitMaxs(1, 1)
            method.visitEnd()
        }
        val desc = "()Lkotlin/reflect/KDeclarationContainer;"
        val owner = requireNotNull(visitor.visitMethod(Opcodes.ACC_PUBLIC, "getOwner", desc, null, null))
        owner.visitCode()
        owner.visitLdcInsn(Type.getObjectType("api/Target"))
        owner.visitMethodInsn(
            Opcodes.INVOKESTATIC,
            "kotlin/jvm/internal/Reflection",
            "getOrCreateKotlinClass",
            "(Ljava/lang/Class;)Lkotlin/reflect/KClass;",
            false,
        )
        owner.visitInsn(Opcodes.ARETURN)
        owner.visitMaxs(1, 1)
        owner.visitEnd()
        visitor.visitEnd()
        val constants =
            output.methods.associate {
                it.name to
                    it.instructions
                        .filterIsInstance<LdcInsnNode>()
                        .single()
                        .cst
            }
        assertEquals("method_9()V", constants.getValue("getSignature"))
        assertEquals("method_9", constants.getValue("getName"))
    }
}
