package com.dsh.comic.llm

/**
 * 本地 LLM 翻译的**后端抽象**（任务卡 T5）。
 *
 * ## 为什么先定接口、后接 native
 * llama.cpp 的 JNI / CMake 集成风险高、由交付方主导；但上层（翻译调度、降级、
 * 缓存）不必等它——只要先有这个接口 + [NoopTranslator] 占位，上层就能完整接线、
 * 编译通过、走在线降级。native 后端落地时实现本接口、注册进 [LlmBackends] 即可，
 * 上层一行不改（与 EnhanceBackend 的演进路径同一思路）。
 *
 * ## 边界
 * 本文件**故意不含**任何 JNI 声明、System.loadLibrary、native 方法——
 * 那些属于 native 集成任务，混进来会让"纯 Kotlin 可单测的接口层"变成必须真机才能验证的东西。
 */
interface LlmTranslator {

    /** 稳定标识（如 "llama_cpp"）。将来落盘路径/偏好键会引用它，只用小写字母/数字/下划线。 */
    val id: String

    /** 模型是否已加载到内存。false 时调用 [translate] 没有意义。 */
    fun isReady(): Boolean

    /**
     * 加载模型（懒加载）。幂等：已加载时直接返回 true，不重复加载。
     * 返回 false 表示加载失败（文件缺失、内存不足、native 崩了）——调用方走降级，**不抛异常**。
     */
    suspend fun prepare(): Boolean

    /**
     * 翻译一批掩码后的原文。
     *
     * @param lines  掩码后的原文，与 [prompt] 的行一一对应（保留参数是为了让
     *               实现方不必从 prompt 里反解原文；两者应同源）
     * @param prompt 组装好的 prompt（系统指令 + 用户消息 + 术语占位符对照）
     * @return 与 [lines] 等长的译文列表；**任何失败返回 null**（行数不符、推理失败、
     *         被取消……），由上层走在线降级。与 PageTranslator 同一风格：失败不炸、不弹框。
     */
    suspend fun translate(lines: List<String>, prompt: LlmPrompt.Bundle): List<String>?

    /** 释放 native 资源（模型句柄、显存/内存）。进程退出前或切换模型时调用；可重复调用。 */
    fun close()
}

/**
 * LLM 后端注册表。沿用 EnhanceBackends 的 registry 风格：
 * LinkedHashMap 保序、register 覆盖同名 id、查询纯函数。
 *
 * 现在只有 [NoopTranslator]（永远不可用）；native 后端落地时在 app 启动处
 * register 一次即可，上层只认 [get] / [all]，不感知具体实现。
 */
object LlmBackends {

    private val registry = LinkedHashMap<String, LlmTranslator>()

    init {
        register(NoopTranslator)
    }

    fun register(t: LlmTranslator) {
        registry[t.id] = t
    }

    fun get(id: String): LlmTranslator? = registry[id]

    fun all(): List<LlmTranslator> = registry.values.toList()

    /**
     * 当前可用的本地后端：跳过占位实现，且要求模型已加载（[isReady]）。
     *
     * 返回 null 表示「没有本地能力」，调用方据此走在线通道 —— 这正是
     * [NoopTranslator] 存在的意义：native 后端没装时，行为就是一路降级。
     */
    fun active(): LlmTranslator? =
        registry.values.firstOrNull { it.id != NoopTranslator.id && it.isReady() }
}

/**
 * 占位实现：恒不可用、恒返回 null。
 *
 * 为什么需要它：上层在 native 后端就绪前就要接线。没有它，上层要么写
 * `if (有本地后端)` 的分支代码，要么编译不过。有它则"没装 native"就自然
 * 表现为"translate 恒失败 → 走在线降级"，与真后端失败的行为完全一致。
 */
object NoopTranslator : LlmTranslator {

    override val id: String = "noop"

    override fun isReady(): Boolean = false

    override suspend fun prepare(): Boolean = false

    override suspend fun translate(lines: List<String>, prompt: LlmPrompt.Bundle): List<String>? = null

    override fun close() = Unit
}
