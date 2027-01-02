package dev.birb.wgpu.rust

import dev.birb.wgpu.WgpuMcMod
import dev.birb.wgpu.backend.DisplayMode
import dev.birb.wgpu.render.Wgpu
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType

/**
 * The Rust -> Java side of the 26.1.x bridge, built from Panama upcall stubs.
 *
 * Rust calls back for resource bytes, biome tints, entity part indices, two notifications and the
 * debug/panic log lines. Every callback is a plain C function pointer installed in one
 * [WmNative.setEngineCallbacks] call; the stubs are kept alive for the life of the process in
 * [Arena.global]. Kotlin bridge methods use only `MemorySegment` and primitive arguments so their
 * signatures match the `EngineCallbacks` function descriptors in `bindings.h` exactly.
 *
 * No Java exception is allowed to escape an upcall: each bridge catches `Throwable`, logs or
 * degrades like the old JNI path did, and returns the callback's sentinel (`Int.MIN_VALUE` for a
 * failed tint, `-1` for a failed table) so one bad resource cannot take the native thread down.
 */
object WmUpcalls {
    private val linker: Linker = Linker.nativeLinker()

    /** One arena for every stub, so they stay valid for the lifetime of the process. */
    private val stubs = ArrayList<MemorySegment>()

    @Volatile
    private var installed = false

    @JvmStatic
    fun install() {
        if (installed) return
        installed = true

        val readResource = upcall(
            "readResource",
            MethodType.methodType(
                java.lang.Long.TYPE,
                MemorySegment::class.java,
                java.lang.Long.TYPE,
                MemorySegment::class.java,
                java.lang.Long.TYPE,
            ),
            FunctionDescriptor.of(ValueLayout.JAVA_LONG, WmNative.PTR, WmNative.LONG, WmNative.PTR, WmNative.LONG),
        )
        val blockColor = upcall(
            "blockColor",
            MethodType.methodType(
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
            ),
            FunctionDescriptor.of(
                ValueLayout.JAVA_INT,
                WmNative.INT, WmNative.INT, WmNative.INT, WmNative.INT,
            ),
        )
        val fluidColor = upcall(
            "fluidColor",
            MethodType.methodType(
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
            ),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, WmNative.INT, WmNative.INT, WmNative.INT),
        )
        val sectionTints = upcall(
            "sectionTints",
            MethodType.methodType(
                java.lang.Long.TYPE,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
                MemorySegment::class.java,
                java.lang.Long.TYPE,
            ),
            FunctionDescriptor.of(
                ValueLayout.JAVA_LONG,
                WmNative.INT, WmNative.INT, WmNative.INT, WmNative.PTR, WmNative.LONG,
            ),
        )
        val sectionFluidTints = upcall(
            "sectionFluidTints",
            MethodType.methodType(
                java.lang.Long.TYPE,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
                java.lang.Integer.TYPE,
                MemorySegment::class.java,
                java.lang.Long.TYPE,
            ),
            FunctionDescriptor.of(
                ValueLayout.JAVA_LONG,
                WmNative.INT, WmNative.INT, WmNative.INT, WmNative.PTR, WmNative.LONG,
            ),
        )
        val blockTexturesChanged = upcall(
            "blockTexturesChanged",
            MethodType.methodType(java.lang.Void.TYPE),
            FunctionDescriptor.ofVoid(),
        )
        val displayModeReapply = upcall(
            "displayModeReapply",
            MethodType.methodType(java.lang.Void.TYPE),
            FunctionDescriptor.ofVoid(),
        )
        val rustDebug = upcall(
            "rustDebug",
            MethodType.methodType(
                java.lang.Void.TYPE,
                MemorySegment::class.java,
                java.lang.Long.TYPE,
            ),
            FunctionDescriptor.ofVoid(WmNative.PTR, WmNative.LONG),
        )
        val rustPanic = upcall(
            "rustPanic",
            MethodType.methodType(
                java.lang.Void.TYPE,
                MemorySegment::class.java,
                java.lang.Long.TYPE,
            ),
            FunctionDescriptor.ofVoid(WmNative.PTR, WmNative.LONG),
        )
        val setPartIndex = upcall(
            "setPartIndex",
            MethodType.methodType(
                java.lang.Void.TYPE,
                MemorySegment::class.java,
                java.lang.Long.TYPE,
                MemorySegment::class.java,
                java.lang.Long.TYPE,
                java.lang.Integer.TYPE,
            ),
            FunctionDescriptor.ofVoid(WmNative.PTR, WmNative.LONG, WmNative.PTR, WmNative.LONG, WmNative.INT),
        )

        val table = Arena.global().allocate(WmNative.ENGINE_CALLBACKS)
        table.set(WmNative.PTR, WmNative.CALLBACK_READ_RESOURCE, readResource)
        table.set(WmNative.PTR, WmNative.CALLBACK_BLOCK_COLOR, blockColor)
        table.set(WmNative.PTR, WmNative.CALLBACK_FLUID_COLOR, fluidColor)
        table.set(WmNative.PTR, WmNative.CALLBACK_SECTION_TINTS, sectionTints)
        table.set(WmNative.PTR, WmNative.CALLBACK_SECTION_FLUID_TINTS, sectionFluidTints)
        table.set(WmNative.PTR, WmNative.CALLBACK_BLOCK_TEXTURES_CHANGED, blockTexturesChanged)
        table.set(WmNative.PTR, WmNative.CALLBACK_DISPLAY_MODE_REAPPLY, displayModeReapply)
        table.set(WmNative.PTR, WmNative.CALLBACK_RUST_DEBUG, rustDebug)
        table.set(WmNative.PTR, WmNative.CALLBACK_RUST_PANIC, rustPanic)
        table.set(WmNative.PTR, WmNative.CALLBACK_SET_PART_INDEX, setPartIndex)

        val accepted = WmNative.setEngineCallbacks.invokeExact(table) as Boolean
        if (!accepted) {
            WgpuMcMod.LOGGER.warn("wgpu: the native renderer did not accept the Panama callback table")
        }
    }

    private fun upcall(name: String, type: MethodType, descriptor: FunctionDescriptor): MemorySegment {
        val handle = MethodHandles.lookup().findStatic(WmUpcalls::class.java, name, type)
        val stub = linker.upcallStub(handle, descriptor, Arena.global())
        stubs.add(stub)
        return stub
    }

    private fun readUtf8(ptr: MemorySegment, len: Long): String {
        if (len <= 0L) return ""
        val bytes = ByteArray(len.toInt())
        MemorySegment.copy(ptr.reinterpret(len), ValueLayout.JAVA_BYTE, 0L, bytes, 0, len.toInt())
        return String(bytes, Charsets.UTF_8)
    }

    private fun writeBytes(outPtr: MemorySegment, outCap: Long, bytes: ByteArray): Int {
        if (outCap <= 0L || outPtr.address() == 0L) return 0
        val count = minOf(bytes.size.toLong(), outCap).toInt()
        if (count > 0) {
            MemorySegment.copy(bytes, 0, outPtr.reinterpret(outCap), ValueLayout.JAVA_BYTE, 0L, count)
        }
        return count
    }

    private fun writeLongs(outPtr: MemorySegment, outCap: Long, values: LongArray): Int {
        if (outCap <= 0L || outPtr.address() == 0L) return 0
        val count = minOf(values.size.toLong(), outCap).toInt()
        if (count > 0) {
            MemorySegment.copy(values, 0, outPtr.reinterpret(outCap * 8L), ValueLayout.JAVA_LONG, 0L, count)
        }
        return count
    }

    @JvmStatic
    fun readResource(pathPtr: MemorySegment, pathLen: Long, outPtr: MemorySegment, outCap: Long): Long {
        return try {
            val bytes = WgpuResourceProvider.getResource(readUtf8(pathPtr, pathLen))
            writeBytes(outPtr, outCap, bytes)
            bytes.size.toLong()
        } catch (failure: Throwable) {
            WgpuMcMod.LOGGER.debug("wgpu: resource callback failed", failure)
            -1L
        }
    }

    @JvmStatic
    fun blockColor(x: Int, y: Int, z: Int, tintIndex: Int): Int {
        return try {
            Wgpu.helperGetBlockColor(x, y, z, tintIndex)
        } catch (failure: Throwable) {
            WgpuMcMod.LOGGER.warn("wgpu: block tint callback failed", failure)
            Int.MIN_VALUE
        }
    }

    @JvmStatic
    fun fluidColor(x: Int, y: Int, z: Int): Int {
        return try {
            Wgpu.helperGetFluidColor(x, y, z)
        } catch (failure: Throwable) {
            WgpuMcMod.LOGGER.warn("wgpu: fluid tint callback failed", failure)
            Int.MIN_VALUE
        }
    }

    @JvmStatic
    fun sectionTints(x: Int, y: Int, z: Int, outPtr: MemorySegment, outCap: Long): Long {
        return try {
            val values = Wgpu.helperGetSectionTints(x, y, z)
            writeLongs(outPtr, outCap, values)
            values.size.toLong()
        } catch (failure: Throwable) {
            WgpuMcMod.LOGGER.warn("wgpu: bulk block tint callback failed", failure)
            -1L
        }
    }

    @JvmStatic
    fun sectionFluidTints(x: Int, y: Int, z: Int, outPtr: MemorySegment, outCap: Long): Long {
        return try {
            val values = Wgpu.helperGetSectionFluidTints(x, y, z)
            writeLongs(outPtr, outCap, values)
            values.size.toLong()
        } catch (failure: Throwable) {
            WgpuMcMod.LOGGER.warn("wgpu: bulk fluid tint callback failed", failure)
            -1L
        }
    }

    @JvmStatic
    fun blockTexturesChanged() {
        try {
            dev.birb.wgpu.BlockCache.blockTexturesChanged()
        } catch (failure: Throwable) {
            WgpuMcMod.LOGGER.warn("wgpu: could not ask the game to re-bake block textures", failure)
        }
    }

    @JvmStatic
    fun displayModeReapply() {
        try {
            DisplayMode.reapply()
        } catch (failure: Throwable) {
            WgpuMcMod.LOGGER.warn("wgpu: could not reapply the window mode", failure)
        }
    }

    @JvmStatic
    fun rustDebug(messagePtr: MemorySegment, messageLen: Long) {
        try {
            WgpuMcMod.LOGGER.info("[Engine] {}", readUtf8(messagePtr, messageLen))
        } catch (_: Throwable) {
        }
    }

    @JvmStatic
    fun rustPanic(messagePtr: MemorySegment, messageLen: Long) {
        try {
            WgpuMcMod.LOGGER.error(readUtf8(messagePtr, messageLen))
        } catch (_: Throwable) {
            WgpuMcMod.LOGGER.error("wgpu-mc has panicked")
        }
    }

    @JvmStatic
    fun setPartIndex(
        entityPtr: MemorySegment,
        entityLen: Long,
        partPtr: MemorySegment,
        partLen: Long,
        index: Int,
    ) {
        try {
            Wgpu.helperSetPartIndex(readUtf8(entityPtr, entityLen), readUtf8(partPtr, partLen), index)
        } catch (failure: Throwable) {
            WgpuMcMod.LOGGER.debug("wgpu: entity part index callback failed", failure)
        }
    }
}
