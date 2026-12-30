package com.screentrans.app.ocr.comic

import java.io.Closeable
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

data class OrtRuntimeStatus(val available: Boolean, val version: String? = null, val detail: String = "")

data class OrtFloatTensorResult(val data: FloatArray, val shape: LongArray)

// Initializing the shared environment also checks that the JNI library can load.
private fun environment(): Any = checkNotNull(
    Class.forName("ai.onnxruntime.OrtEnvironment").getMethod("getEnvironment").invoke(null)
)

object OrtRuntimeProbe {
    fun inspect(): OrtRuntimeStatus = runCatching {
        val env = environment()
        val version = runCatching { env.javaClass.getMethod("getVersion").invoke(env) as? String }
            .getOrNull() ?: env.javaClass.`package`?.implementationVersion
        OrtRuntimeStatus(true, version)
    }.getOrElse {
        val cause = it.cause ?: it
        OrtRuntimeStatus(false, detail = cause.message ?: cause.javaClass.name)
    }
}

// The caller owns the returned buffer until the next prepare or clear.
internal class DirectFloatBufferPool(private val maxCapFloats: Int = 8 * 1024 * 1024) {
    private var cached: FloatBuffer? = null

    fun prepare(data: FloatArray): FloatBuffer {
        // Keep the previous working set and let ORT handle exceptional sizes.
        if (data.size > maxCapFloats || data.size > Int.MAX_VALUE / Float.SIZE_BYTES) {
            return FloatBuffer.wrap(data)
        }
        val buffer = cached?.takeIf { it.capacity() >= data.size }
            ?: ByteBuffer.allocateDirect(data.size * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder()).asFloatBuffer().also { cached = it }
        buffer.clear()
        buffer.put(data)
        buffer.flip()
        return buffer
    }

    fun clear() {
        cached = null
    }
}

class OrtReflectionSession private constructor(
    private val env: Any,
    private val options: AutoCloseable,
    private val session: AutoCloseable,
    val executionProvider: String
) : Closeable {
    private var closed = false
    private val inputBuffers = DirectFloatBufferPool()

    companion object {
        // Retain the original JVM signature and Kotlin default-argument bridge.
        fun open(modelFile: File, intraOpThreads: Int = 4, useNnapi: Boolean = false): OrtReflectionSession =
            open(modelFile, intraOpThreads, useNnapi, useXnnpack = true)

        fun open(
            modelFile: File,
            intraOpThreads: Int = 4,
            useNnapi: Boolean = false,
            useXnnpack: Boolean = true
        ): OrtReflectionSession {
            require(intraOpThreads > 0)
            try {
                val env = environment()
                check(modelFile.isFile) { "Missing ORT model: $modelFile" }
                val type = Class.forName("ai.onnxruntime.OrtSession\$SessionOptions")
                val create = env.javaClass.getMethod("createSession", String::class.java, type)
                // Some builds reject a registered provider only at session creation.
                // Give each attempt fresh options so CPU fallback is independent.
                fun attempt(provider: String, register: (AutoCloseable) -> Unit): OrtReflectionSession {
                    val options = type.getConstructor().newInstance() as AutoCloseable
                    try {
                        type.getMethod("setIntraOpNumThreads", Integer.TYPE).invoke(options, intraOpThreads)
                        runCatching {
                            val level = Class.forName(type.name + "\$OptLevel")
                            type.getMethod("setOptimizationLevel", level)
                                .invoke(options, level.getField("ALL_OPT").get(null))
                        }
                        register(options)
                        val session = create.invoke(env, modelFile.absolutePath, options) as AutoCloseable
                        return OrtReflectionSession(env, options, session, provider)
                    } catch (failure: Throwable) {
                        runCatching { options.close() }.exceptionOrNull()?.let(failure::addSuppressed)
                        throw failure
                    }
                }

                if (useNnapi) runCatching {
                    attempt("nnapi") { type.getMethod("addNnapi").invoke(it) }
                }.getOrNull()?.let { return it }
                if (useXnnpack) {
                    runCatching {
                        val add = type.getMethod("addXnnpack", Map::class.java)
                        val config = mapOf("intra_op_num_threads" to intraOpThreads.toString())
                        attempt("xnnpack") { add.invoke(it, config) }
                    }.recoverCatching {
                        val add = type.getMethod("addXnnpack")
                        attempt("xnnpack") { add.invoke(it) }
                    }.getOrNull()?.let { return it }
                }
                return attempt("cpu") {}
            } catch (e: LinkageError) {
                throw IllegalStateException("ORT native runtime unavailable", e)
            } catch (e: ReflectiveOperationException) {
                val cause = (e as? InvocationTargetException)?.targetException ?: e
                throw IllegalStateException("Cannot open ORT session: ${cause.message}", cause)
            }
        }
    }

    // Serialize inference with close so native handles stay valid until all copies finish.
    @Synchronized
    fun runSingleFloatInput(
        inputData: FloatArray,
        inputShape: LongArray,
        inputName: String? = null
    ): List<OrtFloatTensorResult> {
        check(!closed) { "ORT session is closed" }
        try {
            val type = session.javaClass
            val name = inputName ?: (type.getMethod("getInputNames").invoke(session) as Set<*>)
                .singleOrNull() as? String ?: error("Specify the model input name")
            val create = Class.forName("ai.onnxruntime.OnnxTensor").getMethod(
                "createTensor", env.javaClass, FloatBuffer::class.java, LongArray::class.java
            )
            val tensor = create.invoke(null, env, inputBuffers.prepare(inputData), inputShape) as AutoCloseable
            return tensor.use {
                val result = type.getMethod("run", Map::class.java)
                    .invoke(session, mapOf(name to tensor)) as AutoCloseable
                result.use {
                    val count = result.javaClass.getMethod("size").invoke(result) as Int
                    val get = result.javaClass.getMethod("get", Integer.TYPE)
                    List(count) { index -> copyOutput(checkNotNull(get.invoke(result, index))) }
                }
            }
        } catch (e: InvocationTargetException) {
            val cause = e.targetException ?: e
            throw IllegalStateException("ORT run failed: ${cause.javaClass.simpleName}: ${cause.message}", cause)
        }
    }

    private fun copyOutput(output: Any): OrtFloatTensorResult {
        val info = checkNotNull(output.javaClass.getMethod("getInfo").invoke(output))
        val shape = info.javaClass.getMethod("getShape").invoke(info) as LongArray
        val buffer = output.javaClass.getMethod("getFloatBuffer").invoke(output) as? FloatBuffer
            ?: error("Expected a floating-point tensor")
        val data = FloatArray(buffer.remaining())
        buffer.get(data)
        return OrtFloatTensorResult(data, shape.copyOf())
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        inputBuffers.clear()
        // SessionOptions owns resources referenced by the session.
        options.use { session.close() }
    }
}
