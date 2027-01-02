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

import net.fabricmc.tinyremapper.api.TrEnvironment
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InsnList
import org.objectweb.asm.tree.InsnNode
import org.objectweb.asm.tree.LabelNode
import org.objectweb.asm.tree.LdcInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.VarInsnNode
import org.objectweb.asm.tree.analysis.Analyzer
import org.objectweb.asm.tree.analysis.SourceInterpreter
import org.objectweb.asm.tree.analysis.SourceValue
import kotlin.metadata.jvm.JvmFieldSignature
import kotlin.metadata.jvm.JvmMethodSignature
import kotlin.metadata.jvm.KotlinClassMetadata

/** Kotlin 编译器分别编码宿主类、逻辑名称和 JVM 签名，三者按各自的声明来源处理。 */
internal class KotlinCallableReferences(
    private val remapper: Remapper,
    private val environment: TrEnvironment? = null,
    private val declarations: KotlinCallableDeclarations? = null,
) {
    private val getters = mutableMapOf<String, Pair<MethodNode, MethodVisitor>>()
    private var localOwner: String? = null
    private var localMetadata: KotlinClassMetadata? = null
    private val propertyMethods = mutableListOf<Pair<MethodNode, MethodVisitor>>()
    private var readers: List<MethodNode> = emptyList()

    fun fieldOwner(
        owner: String,
        signature: JvmFieldSignature,
    ): String = if (environment != null && declarations != null) declarations.fieldOwner(environment, owner, signature) else owner

    fun deferPropertyMethod(
        method: MethodNode,
        next: MethodVisitor,
    ) {
        propertyMethods.add(method to next)
    }

    // 直接使用类访问器时没有 TinyRemapper 的分析阶段，仍可核对本类的局部属性表。
    fun declareLocals(
        owner: String,
        metadata: KotlinClassMetadata,
    ) {
        if (declarations != null) return
        localOwner = owner
        localMetadata = metadata
    }

    private fun localPropertyName(
        owner: String,
        index: Int,
    ): String? =
        when {
            environment != null && declarations != null -> declarations.localProperty(environment, owner, index)
            owner == localOwner -> localMetadata?.localPropertyName(index)
            else -> null
        }

    fun isReference(name: String?): Boolean = name in referenceTypes

    fun remapConstructors(
        caller: String,
        method: MethodNode,
    ) {
        // 只有确实创建引用的函数需要数据流。按操作数栈定位每个实参，避免将相邻 LDC 误认成宿主。
        val analysis = lazy(LazyThreadSafetyMode.NONE) { CallableArguments(caller, method) }

        for (instruction in method.instructions) {
            if (instruction !is MethodInsnNode || instruction.opcode != Opcodes.INVOKESPECIAL) continue
            if (instruction.name != "<init>" || !isReference(instruction.owner)) continue
            val flags =
                when {
                    instruction.desc.endsWith("${NAMES}I)V") -> 1
                    instruction.desc.endsWith("$NAMES)V") -> 0
                    else -> continue
                }
            val arguments = analysis.value
            val frame = arguments.frame(instruction)
            val slot = frame.stackSize - flags - 3
            val signature = arguments.string(frame.getStack(slot + 2)) ?: continue
            val name = arguments.string(frame.getStack(slot + 1))
            val receiverIndex = frame.stackSize - Type.getArgumentTypes(instruction.desc).size - 1
            val receiver = frame.getStack(receiverIndex).insns.singleOrNull()
            val dispatch =
                method.name == "<init>" && receiver is VarInsnNode && receiver.opcode == Opcodes.ALOAD && receiver.`var` == 0
            remap(
                arguments.owner(frame.getStack(slot)),
                name?.literal,
                signature.literal,
                instruction.owner,
                if (dispatch) readers else emptyList(),
            )
            arguments.replace(instruction, name, signature, flags != 0)
        }
        // 修改推迟到本方法各调用点均已验证之后，保留分析帧的原始指令序号。
        if (analysis.isInitialized()) analysis.value.commit()
    }

    // 旧编译器分三个访问器返回引用信息，读取顺序不受 class 中方法顺序的影响。
    fun deferGetter(
        method: MethodNode,
        next: MethodVisitor,
    ): Boolean {
        if (method.name + method.desc !in getterSignatures) return false
        check(getters.put(method.name, method to next) == null) { "重复的 Kotlin 引用访问器：${method.name}" }
        return true
    }

    fun finish(
        caller: String,
        referenceClass: String,
    ) {
        if (propertyMethods.isNotEmpty()) {
            readers = propertyReaders(caller, referenceClass)
            for ((method, next) in propertyMethods) {
                remapConstructors(caller, method)
                if (!deferGetter(method, next)) method.accept(next)
            }
        }
        if ("getSignature" in getters) {
            fun getter(name: String) = CallableArguments(caller, getters.getValue(name).first)
            val signatureGetter = getter("getSignature")
            val nameGetter = getter("getName")
            val ownerGetter = getter("getOwner")
            val signature = requireNotNull(signatureGetter.string(signatureGetter.returned()))
            val name = requireNotNull(nameGetter.string(nameGetter.returned()))
            remap(ownerGetter.owner(ownerGetter.returned()), name.literal, signature.literal, referenceClass, readers)
            nameGetter.replaceReturn(name)
            signatureGetter.replaceReturn(signature)
        }
        getters.values.forEach { (method, next) -> method.accept(next) }
    }

    /** 仅从擦除 get 及其实际转发的本类实现取证，不读取无关重载。 */
    private fun propertyReaders(
        caller: String,
        referenceClass: String,
    ): List<MethodNode> {
        val arity = referenceClass.substringAfter("PropertyReference").removeSuffix("Impl").toInt()
        val erased = "(" + "Ljava/lang/Object;".repeat(arity) + ")Ljava/lang/Object;"
        val methods = propertyMethods.map { it.first }
        val result = linkedSetOf<MethodNode>()

        fun collect(method: MethodNode) {
            if (!result.add(method) || method.access and (Opcodes.ACC_BRIDGE or Opcodes.ACC_SYNTHETIC) == 0) return
            for (call in method.instructions.filterIsInstance<MethodInsnNode>()) {
                if (call.owner == caller) methods.singleOrNull { it.name == call.name && it.desc == call.desc }?.let(::collect)
            }
        }
        methods.singleOrNull { it.name == "get" && it.desc == erased }?.let(::collect)
        return result.toList()
    }

    private fun remap(
        owner: String?,
        name: LdcInsnNode?,
        signature: LdcInsnNode,
        referenceClass: String,
        accessors: List<MethodNode>,
    ) {
        val text = signature.cst as String
        val property = referenceClass.contains("PropertyReference")
        val local = localProperty.matchEntire(text)
        if (local != null) {
            val index = local.groupValues[1].toIntOrNull()
            require(
                property && owner != null && index != null && name != null && localPropertyName(owner, index) == name.cst,
            ) { "局部委托属性宿主、索引或名称不匹配：$owner.${name?.cst} $text" }
            return
        }
        val start = text.indexOf('(')
        require(start > 0) { "无效的 Kotlin 引用签名：$text" }
        val member = text.substring(0, start)
        val descriptor = text.substring(start)
        if (property && owner != null && environment != null && declarations != null) {
            val field = declarations.field(environment, owner, JvmMethodSignature(member, descriptor), name?.cst as? String, accessors)
            if (field != null) {
                val target = field.declaration
                val mappedField = remapper.mapFieldName(target.owner.name, target.name, target.desc)
                requireNotNull(name).cst = field.kotlinName ?: mappedField
                signature.cst = getterName(mappedField) + remapper.mapMethodDesc(descriptor)
                return
            }
        }
        // 动态宿主只提供运行期 Class，不能猜测成员映射。描述符中的类名仍可独立重映射。
        val mapped = if (owner == null || member.startsWith('<')) member else remapper.mapMethodName(owner, member, descriptor)
        if (mapped != member && owner != null && name != null) {
            val logical =
                environment?.let {
                    declarations?.logicalName(it, owner, JvmMethodSignature(member, descriptor), property)
                }
            if (logical != null) {
                require(name.cst == logical) { "Kotlin 引用逻辑名与声明不符：$owner.$text，预期 $logical，实际 ${name.cst}" }
            } else if (!property && name.cst == member) {
                // JavaBean 的 isReady 即使与 getter 同名，也是独立的属性名。字段由上面的真实声明映射。
                name.cst = mapped
            }
        }
        signature.cst = mapped + remapper.mapMethodDesc(descriptor)
    }

    private class StringArgument(
        val source: SourceValue,
        private val text: String,
    ) {
        val literal = LdcInsnNode(text)
        val changed get() = text != literal.cst
    }

    // 默认形参的来源是空集合，遇到常量分支后会被集合并集覆盖。标记仅属于分析帧，不写入目标方法。
    private class ArgumentSources : SourceInterpreter(Opcodes.ASM9) {
        override fun newParameterValue(
            isInstanceMethod: Boolean,
            local: Int,
            type: Type,
        ): SourceValue = SourceValue(type.size, LabelNode())
    }

    private class CallableArguments(
        caller: String,
        private val method: MethodNode,
    ) {
        private val label = "$caller.${method.name}${method.desc}"
        private val frames = Analyzer(ArgumentSources()).analyze(caller, method)
        private val replacements = mutableListOf<() -> Unit>()

        fun frame(instruction: AbstractInsnNode) =
            requireNotNull(frames[method.instructions.indexOf(instruction)]) { "Kotlin 引用不可达：$label" }

        private fun resolve(
            value: SourceValue,
            owner: Boolean,
        ): String? {
            val pending = ArrayDeque<AbstractInsnNode>()
            val seen = mutableSetOf<AbstractInsnNode>()
            val results = mutableSetOf<String?>()

            fun follow(input: SourceValue) {
                if (input.insns.isEmpty()) results.add(null) else pending.addAll(input.insns)
            }
            follow(value)
            while (pending.isNotEmpty()) {
                val source = pending.removeFirst()
                if (!seen.add(source)) continue
                when {
                    source is VarInsnNode && source.opcode == Opcodes.ALOAD -> {
                        follow(frame(source).getLocal(source.`var`))
                    }

                    source.opcode == Opcodes.ASTORE || source.opcode == Opcodes.CHECKCAST || source.opcode == Opcodes.DUP -> {
                        follow(frame(source).let { it.getStack(it.stackSize - 1) })
                    }

                    source is LdcInsnNode -> {
                        results.add(if (owner) (source.cst as? Type)?.internalName else source.cst as? String)
                    }

                    owner && source is FieldInsnNode && source.opcode == Opcodes.GETSTATIC &&
                        source.name == "TYPE" && source.desc == "Ljava/lang/Class;" -> {
                        results.add(source.owner)
                    }

                    owner && source is MethodInsnNode && source.opcode == Opcodes.INVOKESTATIC &&
                        source.owner == INTERNAL + "Reflection" && source.name in ownerFactories -> {
                        val args = Type.getArgumentTypes(source.desc)
                        require(args.firstOrNull()?.descriptor == "Ljava/lang/Class;") { "Kotlin 引用宿主包装参数不完整：$label" }
                        follow(frame(source).let { it.getStack(it.stackSize - args.size) })
                    }

                    else -> {
                        results.add(null)
                    }
                }
            }
            require(results.size == 1) { "Kotlin 引用来源不唯一：$label -> $results" }
            return results.single()
        }

        fun owner(value: SourceValue): String? = resolve(value, true)

        fun string(value: SourceValue): StringArgument? = resolve(value, false)?.let { StringArgument(value, it) }

        private fun exit() = method.instructions.single { it.opcode == Opcodes.ARETURN }

        fun returned(): SourceValue = frame(exit()).let { it.getStack(it.stackSize - 1) }

        // 仅在无分支、无栈复制的直线段替换单个取值点。其他场景保留原有运算及其他消费者。
        private fun direct(
            arg: StringArgument,
            consumer: AbstractInsnNode,
        ): AbstractInsnNode? {
            val load = arg.source.insns.singleOrNull() ?: return null
            if (load.opcode != Opcodes.LDC && load.opcode != Opcodes.ALOAD) return null
            var cursor = load.next
            while (cursor != null && cursor !== consumer) {
                if (cursor is LabelNode || cursor.opcode in Opcodes.DUP..Opcodes.SWAP ||
                    cursor.opcode in Opcodes.IFEQ..Opcodes.LOOKUPSWITCH || cursor.opcode == Opcodes.IFNULL ||
                    cursor.opcode == Opcodes.IFNONNULL
                ) {
                    return null
                }
                cursor = cursor.next
            }
            return if (cursor === consumer) load else null
        }

        fun replaceReturn(arg: StringArgument) {
            if (!arg.changed) return
            val consumer = exit()
            val load = direct(arg, consumer)
            if (load != null) {
                method.instructions.set(load, arg.literal)
            } else {
                method.instructions.insertBefore(consumer, InsnNode(Opcodes.POP))
                method.instructions.insertBefore(consumer, arg.literal)
            }
        }

        fun replace(
            consumer: MethodInsnNode,
            name: StringArgument?,
            signature: StringArgument,
            flags: Boolean,
        ) {
            val rename = name?.takeIf { it.changed }
            if (rename == null && !signature.changed) return
            val nameLoad = rename?.let { direct(it, consumer) }
            val signatureLoad = direct(signature, consumer)
            val code = method.instructions
            if ((rename == null || nameLoad != null) && signatureLoad != null) {
                replacements.add {
                    if (rename != null) code.set(requireNotNull(nameLoad), rename.literal)
                    if (signature.changed) code.set(signatureLoad, signature.literal)
                }
                return
            }

            // 签名位于 flags 之前，旧式构造器则以签名结尾。先保留已计算的 flags，再只更新本次调用的实参。
            val local = method.maxLocals
            require(!flags || local < 65535) { "引用构造器缺少暂存 flags 的本地槽：$label" }
            replacements.add {
                val replacement = InsnList()
                if (flags) {
                    method.maxLocals = local + 1
                    replacement.add(VarInsnNode(Opcodes.ISTORE, local))
                }
                replacement.add(InsnNode(if (rename == null) Opcodes.POP else Opcodes.POP2))
                if (rename != null) replacement.add(rename.literal)
                replacement.add(signature.literal)
                if (flags) replacement.add(VarInsnNode(Opcodes.ILOAD, local))
                code.insertBefore(consumer, replacement)
            }
        }

        fun commit() = replacements.forEach { it() }
    }

    private companion object {
        val ownerFactories = setOf("getOrCreateKotlinClass", "getOrCreateKotlinPackage", "createKotlinClass")
        const val INTERNAL = "kotlin/jvm/internal/"
        const val NAMES = "Ljava/lang/String;Ljava/lang/String;"
        val localProperty = Regex("""<v#([0-9]+)>""")
        val getterSignatures =
            setOf(
                "getName()Ljava/lang/String;",
                "getSignature()Ljava/lang/String;",
                "getOwner()Lkotlin/reflect/KDeclarationContainer;",
            )
        val referenceTypes =
            buildSet {
                add(INTERNAL + "FunctionReference")
                add(INTERNAL + "FunctionReferenceImpl")
                add(INTERNAL + "AdaptedFunctionReference")
                for (prefix in listOf("PropertyReference", "MutablePropertyReference")) {
                    for (arity in 0..2) {
                        add("$INTERNAL$prefix$arity")
                        add("$INTERNAL$prefix${arity}Impl")
                    }
                }
            }
    }
}
