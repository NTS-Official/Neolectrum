package dev.birb.wgpu.rust

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.HashMap
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Where the native library may sit inside the mod jar, in probe order.
 *
 * Deliberately a top-level declaration rather than a member of [WgpuNative]: the object loads the
 * native library from its own `init` block, and Kotlin runs an object's initializers in
 * declaration order, so a property declared below that `init` block is still `null` when the
 * loader reads it. Keeping it here makes the ordering impossible to get wrong.
 */
private val NATIVE_RESOURCE_ROOTS = listOf("META-INF/natives/", "assets/wgpu_mc/natives/")

/**
 * The properties a launcher uses to name the directory it unpacks the game's natives into, in probe
 * order. NeoForge's own version JSON sets every one of them to `${natives_directory}`.
 */
private val NATIVE_DIRECTORY_PROPERTIES = listOf(
	"org.lwjgl.system.SharedLibraryExtractPath",
	"jna.tmpdir",
	"io.netty.native.workdir",
	"org.lwjgl.librarypath",
)

/**
 * The directory the native library and its symbols are unpacked into.
 *
 * The launcher's natives directory rather than a `lib` folder of this mod's own: that is where the
 * game's other natives (LWJGL, GLFW, jemalloc, JNA) already sit, it is on `java.library.path`, and it
 * is the directory a debugger searches when it resolves a module's symbols - which is what PIX needs
 * the PDB for. The launcher names it in [NATIVE_DIRECTORY_PROPERTIES]; failing that it is found by
 * looking through `java.library.path` for the directory holding LWJGL's own libraries, identified by
 * their names rather than by the directory's, so it works on every platform and cannot be confused
 * with the JDK's own `bin`.
 *
 * A development run has neither, so the fallback is `natives/` under the working directory, which is
 * the same layout one level down.
 */
private fun nativeDirectory(): File {
	for (property in NATIVE_DIRECTORY_PROPERTIES) {
		val configured = System.getProperty(property)?.takeIf { it.isNotBlank() } ?: continue
		val directory = File(configured)
		if (directory.isDirectory) return directory
	}

	val searchPath = System.getProperty("java.library.path").orEmpty()
	for (entry in searchPath.split(File.pathSeparator)) {
		val directory = File(entry)
		if (!directory.isDirectory) continue
		val holdsLwjgl = directory.listFiles()?.any { file ->
			val name = file.name.lowercase()
			name.contains("lwjgl") || name.contains("glfw")
		} == true
		if (holdsLwjgl) return directory
	}

	return File("natives")
}

/**
 * The gameplay side of the native bridge on the 26.1.x branch: settings, entity model registration,
 * block-state baking, palettes, panic handling and the renderer handle itself.
 *
 * Every native call here goes through [WmNative]'s Panama downcalls over the C ABI exported by
 * `rust/wgpu-mc-jni`; the Rust -> Java callbacks are Panama upcall stubs installed by [WmUpcalls].
 * There are no JNI declarations in this file:
 * `rust/wgpu-mc-jni` no longer links the JNI bridge on this branch. The public Kotlin methods and
 * constants are kept so call sites and Java mixins do not have to know which transport is used.
 */
object WgpuNative {
	init {
		loadWm()
	}

	@JvmStatic
	fun getClassLoader(): ClassLoader {
		return WgpuNative::class.java.classLoader
	}

	/**
	 * Extracts and loads the native library, then hands the JVM side what Rust needs from it.
	 *
	 * `load` puts the cdylib in place and `System.load`s it; then [WmUpcalls.install] registers the
	 * ten Panama upcall stubs before any native call can ask for a resource, tint, entity part or
	 * notification. There is no class loader to hand over because no callback looks classes up by
	 * name any more.
	 */
	@JvmStatic
	fun loadWm() {
		try {
			load("wgpu_mc_jni", true)
			WmUpcalls.install()
		} catch (e: Exception) {
			throw IllegalStateException(e)
		}
	}

	@Suppress("unused")
	private val idLists: HashMap<Any, Long> = HashMap()

	private val matrixScratch: ThreadLocal<MemorySegment> = ThreadLocal.withInitial {
		Arena.global().allocate(16L * 4L, 4L)
	}

	private val fogScratch: ThreadLocal<MemorySegment> = ThreadLocal.withInitial {
		Arena.global().allocate(12L * 4L, 4L)
	}

	private inline fun <T> confined(block: (Arena) -> T): T {
		val arena = Arena.ofConfined()
		try {
			return block(arena)
		} finally {
			arena.close()
		}
	}

	private fun readResult(ok: Boolean, out: MemorySegment): String? =
		if (!ok) null else String(WmNative.takeFfiBuffer(out), Charsets.UTF_8)

	private fun bytesOf(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

	/**
	 * Loads a native library from the resources of this Jar.
	 *
	 * @param name Library to load
	 * @param forceOverwrite Force overwrite the library file
	 * @throws FileNotFoundException Library not found in resources
	 * @throws IOException Cannot move library out of Jar
	 */
	@JvmStatic
	@Throws(IOException::class)
	fun load(name: String, forceOverwrite: Boolean) {
		System.load(resolveNativeLibrary(name, forceOverwrite))
	}

	/**
	 * Extracts the native library [name] out of the mod jar and returns the absolute path of
	 * the extracted file, without loading it.
	 *
	 * The path is what [java.lang.foreign.SymbolLookup.libraryLookup] needs in order to bind
	 * the C ABI surface exposed by the same cdylib that backs the JNI entry points.
	 *
	 * Both roots in [NATIVE_RESOURCE_ROOTS] are probed. This build populates the
	 * `assets/wgpu_mc/natives/` one - `copyNatives` in build.gradle.kts puts the Rust build's
	 * library and its PDB there - so the other is only for a jar assembled the other way around.
	 */
	@JvmStatic
	@Throws(IOException::class)
	fun resolveNativeLibrary(name: String, forceOverwrite: Boolean = false): String {
		val mappedName = System.mapLibraryName(name)
		val libraryFile = File(nativeDirectory(), mappedName)
		// Fast path: the prebuilt library sits in the Rust workspace output.
		if (!libraryFile.exists() || forceOverwrite) {
			libraryFile.parentFile?.mkdirs()
			val resourceName = NATIVE_RESOURCE_ROOTS
				.firstOrNull { WgpuNative::class.java.classLoader.getResource(it + mappedName) != null }
				?: throw FileNotFoundException(
					"Could not find lib $mappedName in jar (looked in ${NATIVE_RESOURCE_ROOTS.joinToString()})"
				)

			WgpuNative::class.java.classLoader.getResourceAsStream(resourceName + mappedName).use { input ->
				try {
					Files.copy(input!!, libraryFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
				} catch (denied: AccessDeniedException) {
					// Windows keeps a loaded DLL locked until the process that mapped it exits,
					// and two clients sharing a run directory is what that looks like: the copy
					// cannot replace the file the other instance is running. The file that is
					// there is the same library this build produced, so use it rather than
					// refusing to start - the alternative is a crash on launch.
					if (!libraryFile.exists()) throw denied
					dev.birb.wgpu.WgpuMcMod.LOGGER.warn(
						"wgpu: {} is locked by another process; using the copy already on disk",
						libraryFile,
					)
				}
			}

			// The symbols for that same build, next to the library - which is where a debugger looks
			// for them. A PIX timing capture resolves the functions in its CPU samples and
			// callstacks through the PDB that matches the module, so without this every frame from
			// the native renderer is an address in the capture's function information. Written at
			// the same time as the library and for the same reason: the two are one build, and a
			// PDB from the previous one no longer matches.
			copySymbolsBeside(mappedName)
		}
		return libraryFile.absolutePath
	}

	/**
	 * Puts the PDB for [mappedName] beside the extracted library, if this build has one.
	 *
	 * Best effort on purpose: a build without symbols - or a packaged jar that carries only the
	 * library - works exactly as before, it just profiles by address. The file is not locked by the
	 * process that loaded the library (only debuggers read it), so it can be replaced while another
	 * client is running.
	 */
	@JvmStatic
	@Throws(IOException::class)
	fun copySymbolsBeside(mappedName: String) {
		val symbolsName = mappedName.substringBeforeLast('.') + ".pdb"
		val resourceName = NATIVE_RESOURCE_ROOTS
			.firstOrNull { WgpuNative::class.java.classLoader.getResource(it + symbolsName) != null }
			?: return

		val symbolsFile = File(nativeDirectory(), symbolsName)

		try {
			WgpuNative::class.java.classLoader.getResourceAsStream(resourceName + symbolsName).use { input ->
				Files.copy(input!!, symbolsFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
			}
		} catch (error: IOException) {
			dev.birb.wgpu.WgpuMcMod.LOGGER.warn("wgpu: could not write {}: {}", symbolsFile, error.message)
		}
	}

	@JvmStatic
	fun getSettingsStructure(): String = confined { arena ->
		val out = WmNative.allocateFfiBuffer(arena)
		readResult(WmNative.getSettingsStructure.invokeExact(out) as Boolean, out) ?: "{}"
	}

	@JvmStatic
	fun getSettings(): String = confined { arena ->
		val out = WmNative.allocateFfiBuffer(arena)
		readResult(WmNative.getSettings.invokeExact(out) as Boolean, out) ?: "{}"
	}

	@JvmStatic
	fun sendSettings(settings: String): Boolean = confined { arena ->
		val bytes = bytesOf(settings)
		val segment = WmNative.copyBytes(arena, bytes)
		WmNative.sendSettings.invokeExact(segment, bytes.size.toLong()) as Boolean
	}

	@JvmStatic
	fun sendRunDirectory(dir: String) = confined { arena ->
		val bytes = bytesOf(dir)
		val segment = WmNative.copyBytes(arena, bytes)
		WmNative.sendRunDirectory.invokeExact(segment, bytes.size.toLong()) as Unit
	}

	@JvmStatic
	fun setPanicHook() {
		WmNative.setPanicHook.invokeExact() as Unit
	}

	@JvmStatic
	fun registerBlockState(state: Any, blockId: String, stateKey: String) {
		confined { arena ->
			val idBytes = bytesOf(blockId)
			val keyBytes = bytesOf(stateKey)
			val idSegment = WmNative.copyBytes(arena, idBytes)
			val keySegment = WmNative.copyBytes(arena, keyBytes)
			WmNative.registerBlockState.invokeExact(
				idSegment, idBytes.size.toLong(), keySegment, keyBytes.size.toLong()
			) as Unit
		}
	}

	@JvmStatic
	fun registerSprite(
		name: String,
		u0: Float,
		v0: Float,
		u1: Float,
		v1: Float,
		layer: Int,
		levelCap: Int,
	) {
		confined { arena ->
			val bytes = bytesOf(name)
			val segment = WmNative.copyBytes(arena, bytes)
			WmNative.registerSprite.invokeExact(
				segment, bytes.size.toLong(), u0, v0, u1, v1, layer, levelCap
			) as Unit
		}
	}

	const val LAYER_SOLID = 0
	const val LAYER_CUTOUT = 1
	const val LAYER_TRANSPARENT = 2

	fun setVisibleSections(keys: LongArray) {
		confined { arena ->
			val segment = WmNative.copyLongs(arena, keys)
			WmNative.setVisibleSections.invokeExact(segment, keys.size.toLong()) as Unit
		}
	}

	fun queuedBakes(): Int = WmNative.queuedBakes.invokeExact() as Int

	fun maxQueuedBakes(): Int = WmNative.maxQueuedBakes.invokeExact() as Int

	fun arenaSections(): Int = WmNative.arenaSections.invokeExact() as Int

	fun terrainArenaAtCapacity(): Boolean =
		WmNative.terrainArenaAtCapacity.invokeExact() as Boolean

	fun registerBlockStateFaceFlags(
		key: Int,
		occlusion: Int,
		selfHide: Int,
		shades: Int,
		blocksMotion: Int,
		offsetMaxY: Float,
		offsetXz: Int,
		leaves: Int,
	) {
		WmNative.registerBlockStateFaceFlags.invokeExact(
			key, occlusion, selfHide, shades, blocksMotion, offsetMaxY, offsetXz, leaves
		) as Unit
	}

	@JvmStatic
	fun getBackend(): String = confined { arena ->
		val out = WmNative.allocateFfiBuffer(arena)
		readResult(WmNative.getBackend.invokeExact(out) as Boolean, out)
			?: throw IllegalStateException("wgpu-mc: the renderer has not been created")
	}

	@JvmStatic
	fun getBackendSafe(): String =
		try {
			getBackend()
		} catch (_: Throwable) {
			"wgpu"
		}

	@JvmStatic
	fun getAdapterInfo(): String = confined { arena ->
		val out = WmNative.allocateFfiBuffer(arena)
		readResult(WmNative.getAdapterInfo.invokeExact(out) as Boolean, out) ?: ""
	}

	@JvmStatic
	fun getAdapterInfoSafe(): String =
		try {
			getAdapterInfo()
		} catch (_: Throwable) {
			""
		}

	@JvmStatic
	fun setWorldRenderState(render: Boolean) {
		WmNative.setWorldRenderState.invokeExact(render) as Unit
	}

	@JvmStatic
	fun createPalette(): Long = WmNative.createPalette.invokeExact() as Long

	@JvmStatic
	fun destroyPalette(rustPalettePointer: Long) {
		WmNative.destroyPalette.invokeExact(rustPalettePointer) as Unit
	}

	@JvmStatic
	@Suppress("UNUSED_PARAMETER")
	fun paletteIndex(ptr: Long, `object`: Any, index: Int): Int =
		WmNative.paletteIndex.invokeExact(ptr, index) as Int

	@JvmStatic
	fun paletteSize(rustPalettePointer: Long): Int =
		WmNative.paletteSize.invokeExact(rustPalettePointer) as Int

	@JvmStatic
	fun createPaletteStorage(
		copy: LongArray,
		elementsPerLong: Int,
		elementBits: Int,
		maxValue: Long,
		indexScale: Int,
		indexOffset: Int,
		indexShift: Int,
		size: Int,
	): Long = confined { arena ->
		val segment = WmNative.copyLongs(arena, copy)
		WmNative.createPaletteStorage.invokeExact(
			segment, copy.size.toLong(), elementsPerLong, elementBits, maxValue,
			indexScale, indexOffset, indexShift, size,
		) as Long
	}

	@JvmStatic
	fun paletteReadPacket(
		slabIndex: Long,
		array: ByteArray,
		currentPosition: Int,
		blockstateOffsets: LongArray,
	): Int = confined { arena ->
		val arraySegment = WmNative.copyBytes(arena, array)
		val offsetsSegment = WmNative.copyLongs(arena, blockstateOffsets)
		WmNative.paletteReadPacket.invokeExact(
			slabIndex,
			arraySegment,
			array.size.toLong(),
			currentPosition,
			offsetsSegment,
			blockstateOffsets.size.toLong(),
		) as Int
	}

	@JvmStatic
	fun registerBlock(name: String) {
		confined { arena ->
			val bytes = bytesOf(name)
			val segment = WmNative.copyBytes(arena, bytes)
			WmNative.registerBlock.invokeExact(segment, bytes.size.toLong()) as Unit
		}
	}

	@JvmStatic
	fun blocksCached(): Boolean = WmNative.blocksCached.invokeExact() as Boolean

	@JvmStatic
	fun clearPalette(l: Long) {
		WmNative.clearPalette.invokeExact(l) as Unit
	}

	@JvmStatic
	fun cacheBlockStates() {
		val keys = confined { arena ->
			val out = WmNative.allocateFfiBuffer(arena)
			val ok = WmNative.cacheBlockStates.invokeExact(out) as Boolean
			val bytes = if (!ok) ByteArray(0) else WmNative.takeFfiBuffer(out)
			if (bytes.isEmpty()) {
				IntArray(0)
			} else {
				val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asIntBuffer()
				IntArray(buffer.remaining()).also { buffer.get(it) }
			}
		}

		if (keys.isNotEmpty()) {
			dev.birb.wgpu.BlockRegistryFeed.applyBlockStateKeys(keys)
		}

		WmNative.finishBlockStates.invokeExact() as Unit
	}

	fun beginBlockBake(reload: Boolean) {
		WmNative.beginBlockBake.invokeExact(reload) as Unit
	}

	@JvmStatic
	fun blockBakeDiagnostics(): String = confined { arena ->
		val out = WmNative.allocateFfiBuffer(arena)
		readResult(WmNative.blockBakeDiagnostics.invokeExact(out) as Boolean, out) ?: ""
	}

	@JvmStatic
	fun setCutoutLeaves(cutout: Boolean) {
		WmNative.setCutoutLeaves.invokeExact(cutout) as Unit
	}

	@JvmStatic
	fun setTextureFiltering(method: Int) {
		WmNative.setTextureFiltering.invokeExact(method) as Unit
	}

	@JvmStatic
	fun setMaxAnisotropyBit(bit: Int) {
		WmNative.setMaxAnisotropyBit.invokeExact(bit) as Unit
	}

	@JvmStatic
	fun setCardinalLighting(
		west: Float,
		east: Float,
		down: Float,
		up: Float,
		north: Float,
		south: Float,
	) {
		WmNative.setCardinalLighting.invokeExact(west, east, down, up, north, south) as Unit
	}

	@JvmStatic
	fun windowMode(): Int = WmNative.windowMode.invokeExact() as Int

	@JvmStatic
	fun windowModeReloadResult(): Int = WmNative.windowModeReloadResult.invokeExact() as Int

	@JvmStatic
	fun setFullscreenMode(mode: Int) {
		WmNative.setFullscreenMode.invokeExact(mode) as Unit
	}

	@JvmStatic
	fun atlasFaceCounts(): String = confined { arena ->
		val out = WmNative.allocateFfiBuffer(arena)
		readResult(WmNative.atlasFaceCounts.invokeExact(out) as Boolean, out) ?: ""
	}

	@JvmStatic
	fun watchedBlockFaces(): String = confined { arena ->
		val out = WmNative.allocateFfiBuffer(arena)
		readResult(WmNative.watchedBlockFaces.invokeExact(out) as Boolean, out) ?: ""
	}

	@JvmStatic
	fun bakeSections(x: Int, y: Int, z: Int, address: Long, length: Int): Int =
		WmNative.bakeSections.invokeExact(x, y, z, address, length) as Int

	@JvmStatic
	fun retryBakes(limit: Int): Int =
		WmNative.retryBakes.invokeExact(limit) as Int

	@JvmStatic
	fun clearSections(): Int = WmNative.clearSections.invokeExact() as Int

	@JvmStatic
	fun refusedSections(): LongArray = confined { arena ->
		val out = WmNative.allocateFfiBuffer(arena)
		val ok = WmNative.refusedSections.invokeExact(out) as Boolean
		val bytes = if (!ok) ByteArray(0) else WmNative.takeFfiBuffer(out)
		if (bytes.isEmpty()) {
			LongArray(0)
		} else {
			val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).asLongBuffer()
			LongArray(buffer.remaining()).also { buffer.get(it) }
		}
	}

	@JvmStatic
	fun setMatrix(type: Int, mat: FloatArray) {
		val segment = matrixScratch.get()
		val count = minOf(mat.size, 16)
		if (count > 0) {
			MemorySegment.copy(mat, 0, segment, ValueLayout.JAVA_FLOAT, 0L, count)
		}
		WmNative.setMatrix.invokeExact(type, segment, mat.size.toLong()) as Unit
	}

	@JvmStatic
	fun setFogEnvironment(values: FloatArray) {
		val segment = fogScratch.get()
		val count = minOf(values.size, 12)
		if (count > 0) {
			MemorySegment.copy(values, 0, segment, ValueLayout.JAVA_FLOAT, 0L, count)
		}
		WmNative.setFogEnvironment.invokeExact(segment, values.size.toLong()) as Unit
	}

	@JvmStatic
	fun registerEntities(toString: String) {
		confined { arena ->
			val bytes = bytesOf(toString)
			val segment = WmNative.copyBytes(arena, bytes)
			WmNative.registerEntities.invokeExact(segment, bytes.size.toLong()) as Unit
		}
	}

	@JvmStatic
	fun scheduleStop() {
		WmNative.scheduleStop.invokeExact() as Unit
	}

	@JvmStatic
	fun reloadShaders() {
		WmNative.reloadShaders.invokeExact() as Unit
	}

	@JvmStatic
	fun createWmRenderer(): Long = rendererPointer(WmNative.createWmRenderer.invokeExact() as MemorySegment)

	@JvmStatic
	fun createWmRendererOnWindow(display: Long, window: Long, width: Int, height: Int): Long =
		rendererPointer(
			WmNative.createWmRendererOnWindow.invokeExact(display, window, width, height) as MemorySegment
		)

	private fun rendererPointer(pointer: MemorySegment): Long =
		if (pointer.address() == 0L) 0L else pointer.address()

	@JvmStatic
	fun setCameraSection(x: Int, y: Int, z: Int) {
		WmNative.setCameraSection.invokeExact(x, y, z) as Unit
	}

	@JvmStatic
	fun setRenderDistance(chunks: Int) {
		WmNative.setRenderDistance.invokeExact(chunks) as Unit
	}
}
