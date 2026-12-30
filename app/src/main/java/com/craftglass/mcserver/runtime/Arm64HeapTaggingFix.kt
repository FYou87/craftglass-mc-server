package com.craftglass.mcserver.runtime

import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Generates and installs a minimal, 16KB-page-aligned AArch64 ELF64 `LD_PRELOAD` shim
 * (`libcraftglass_notags.so`) that disables Android Bionic Scudo heap pointer tagging on startup
 * via `mallopt(M_BIONIC_SET_HEAP_TAGGING_LEVEL /* -204 */, M_HEAP_TAGGING_LEVEL_NONE /* 0 */)`
 * (Android 12-15+) with a weak-symbol fallback to `android_mallopt(8, &zero, 4)` (Android 11).
 *
 * Why this is critical on Android 11-15 ARM64:
 * - Standalone `execve(jre/bin/java)` starts a fresh Bionic process with Scudo TBI pointer
 *   tagging enabled (unlike JNI-hosted launchers such as PojavLauncher/Amethyst that inherit
 *   `android:allowNativeHeapPointerTagging="false"` from Zygote).
 * - OpenJDK 17/21 HotSpot JIT (C1/C2) and native libraries truncate top-byte pointer tags,
 *   causing Android Bionic to immediately abort (`SIGABRT`, exit 134) with:
 *   `Pointer tag for 0x... was truncated, see 'https://source.android.com/devices/tech/debug/tagged-pointers'.`
 * - Preloading this `.init_array` shim disables heap tagging before HotSpot initializes,
 *   enabling full C1+C2 JIT server performance with zero pointer-tag aborts.
 */
object Arm64HeapTaggingFix {

    const val LIB_FILE_NAME = "libcraftglass_notags.so"
    private const val MIN_TAGGING_API_LEVEL = 30 // Android 11 (R) introduced TBI pointer tagging
    private const val PAGE_ALIGN = 0x4000 // 16KB aligned for Android 11-15+ (4KB & 16KB pages)

    private const val OFF_EHDR = 0x0000
    private const val OFF_PHDR = 0x0040
    private const val OFF_HASH = 0x0100
    private const val OFF_DYNSYM = 0x0120
    private const val OFF_DYNSTR = 0x0170
    private const val OFF_RELADYN = 0x01D0
    private const val OFF_TEXT = 0x0220

    private const val OFF_DATA = PAGE_ALIGN // 0x4000
    private const val OFF_INIT_ARRAY = OFF_DATA // 0x4000
    private const val OFF_GOT_MALLOPT = OFF_DATA + 8 // 0x4008
    private const val OFF_GOT_ANDROID_MALLOPT = OFF_DATA + 16 // 0x4010
    private const val OFF_DYNAMIC = OFF_DATA + 24 // 0x4018

    private val cachedElfBytes: ByteArray by lazy { buildElfBytes() }

    /**
     * Materializes [LIB_FILE_NAME] under [runtimesRootDir] and marks it executable (`0755`)
     * when running on an Android 11+ (`API >= 30`) `arm64-v8a` device.
     * Returns `null` on non-ARM64 ABIs, Android 8-10, or desktop JVM unit tests.
     */
    fun ensureInstalled(
        runtimesRootDir: File,
        abi: String,
        androidSdkInt: Int = detectAndroidSdkInt(),
    ): File? {
        if (androidSdkInt < MIN_TAGGING_API_LEVEL) return null
        if (JreDownloadSpec.normalizeAbi(abi) != "arm64-v8a") return null

        val bytes = cachedElfBytes
        if (!runtimesRootDir.exists()) runtimesRootDir.mkdirs()
        val target = File(runtimesRootDir, LIB_FILE_NAME)

        val needsWrite = !target.isFile ||
            target.length() != bytes.size.toLong() ||
            !runCatching { target.readBytes().contentEquals(bytes) }.getOrDefault(false)

        if (needsWrite) {
            val tmp = File(runtimesRootDir, "$LIB_FILE_NAME.tmp")
            try {
                tmp.writeBytes(bytes)
                chmodExecutable(tmp)
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            } catch (_: Throwable) {
                tmp.delete()
                return null
            }
        }

        chmodExecutable(target)
        return target.takeIf { it.isFile }
    }

    /**
     * Deterministically builds the 16KB-page-aligned AArch64 ELF64 shared object bytes.
     */
    fun buildElfBytes(): ByteArray {
        // 1. .dynstr
        val dynstrOut = ByteArrayOutputStream()
        dynstrOut.write(0)
        val strLibcOff = dynstrOut.size()
        dynstrOut.write("libc.so\u0000".toByteArray(StandardCharsets.US_ASCII))
        val strMalloptOff = dynstrOut.size()
        dynstrOut.write("mallopt\u0000".toByteArray(StandardCharsets.US_ASCII))
        val strAndroidMalloptOff = dynstrOut.size()
        dynstrOut.write("android_mallopt\u0000".toByteArray(StandardCharsets.US_ASCII))
        val strSonameOff = dynstrOut.size()
        dynstrOut.write("$LIB_FILE_NAME\u0000".toByteArray(StandardCharsets.US_ASCII))
        val dynstr = dynstrOut.toByteArray()
        check(OFF_DYNSTR + dynstr.size <= OFF_RELADYN)

        // 2. .dynsym: [0]=UNDEF, [1]=mallopt (STB_GLOBAL|STT_FUNC=0x12), [2]=android_mallopt (STB_WEAK|STT_FUNC=0x22)
        val dynsym = leBuffer(24 * 3).apply {
            putSym(0, 0x00)
            putSym(strMalloptOff, 0x12)
            putSym(strAndroidMalloptOff, 0x22)
        }.array()

        // 3. SysV .hash (nbucket=1, nchain=3, bucket[0]=0, chain[0..2]=0)
        val hashSec = leBuffer(4 * 6).apply {
            putInt(1)
            putInt(3)
            putInt(0)
            putInt(0)
            putInt(0)
            putInt(0)
        }.array()

        // 4. .rela.dyn (1 R_AARCH64_RELATIVE first so DT_RELACOUNT=1, then 2 R_AARCH64_GLOB_DAT)
        val reladyn = leBuffer(24 * 3).apply {
            putRela(OFF_INIT_ARRAY.toLong(), 1027L, OFF_TEXT.toLong()) // R_AARCH64_RELATIVE
            putRela(OFF_GOT_MALLOPT.toLong(), (1L shl 32) or 1025L, 0L) // R_AARCH64_GLOB_DAT mallopt
            putRela(OFF_GOT_ANDROID_MALLOPT.toLong(), (2L shl 32) or 1025L, 0L) // R_AARCH64_GLOB_DAT android_mallopt
        }.array()
        check(OFF_RELADYN + reladyn.size <= OFF_TEXT)

        // 5. AArch64 .text (.init_array constructor)
        val idxDone = 16
        fun va(idx: Int): Int = OFF_TEXT + idx * 4
        val insns = intArrayOf(
            0xA9BE7BFD.toInt(), // 0:  stp x29, x30, [sp, #-32]!
            0x910003FD.toInt(), // 1:  mov x29, sp
            movn32(0, 203), // 2:  mov w0, #-204 (M_BIONIC_SET_HEAP_TAGGING_LEVEL)
            movz32(1, 0), // 3:  mov w1, #0    (M_HEAP_TAGGING_LEVEL_NONE)
            adrp(16, va(4), OFF_GOT_MALLOPT), // 4:  adrp x16, got_mallopt
            ldrUoff64(16, 16, OFF_GOT_MALLOPT and 0xFFF), // 5:  ldr x16, [x16, #8]
            blr(16), // 6:  blr x16 -> mallopt(-204, 0) [Android 12-15+]
            cbnz32(0, va(7), va(idxDone)), // 7:  cbnz w0, done
            adrp(16, va(8), OFF_GOT_ANDROID_MALLOPT), // 8:  adrp x16, got_android_mallopt (weak)
            ldrUoff64(16, 16, OFF_GOT_ANDROID_MALLOPT and 0xFFF), // 9:  ldr x16, [x16, #16]
            cbz64(16, va(10), va(idxDone)), // 10: cbz x16, done
            strUoff32(31, 31, 16), // 11: str wzr, [sp, #16] (int level = 0)
            movz32(0, 8), // 12: mov w0, #8 (M_SET_HEAP_TAGGING_LEVEL, Android 11)
            addImm64(1, 31, 16), // 13: add x1, sp, #16 (&level)
            movz64(2, 4), // 14: mov x2, #4 (sizeof(int))
            blr(16), // 15: blr x16 -> android_mallopt(8, &level, 4)
            // idxDone = 16:
            0xA8C27BFD.toInt(), // 16: ldp x29, x30, [sp], #32
            0xD65F03C0.toInt(), // 17: ret
        )
        val textBytes = leBuffer(insns.size * 4).apply {
            for (insn in insns) putInt(insn)
        }.array()
        val textEnd = OFF_TEXT + textBytes.size

        // 6. .dynamic
        val dynEntries = listOf(
            1L to strLibcOff.toLong(), // DT_NEEDED libc.so
            14L to strSonameOff.toLong(), // DT_SONAME
            25L to OFF_INIT_ARRAY.toLong(), // DT_INIT_ARRAY
            27L to 8L, // DT_INIT_ARRAYSZ
            4L to OFF_HASH.toLong(), // DT_HASH
            5L to OFF_DYNSTR.toLong(), // DT_STRTAB
            10L to dynstr.size.toLong(), // DT_STRSZ
            6L to OFF_DYNSYM.toLong(), // DT_SYMTAB
            11L to 24L, // DT_SYMENT
            7L to OFF_RELADYN.toLong(), // DT_RELA
            8L to reladyn.size.toLong(), // DT_RELASZ
            9L to 24L, // DT_RELAENT
            0x6ffffff9L to 1L, // DT_RELACOUNT
            0L to 0L, // DT_NULL
        )
        val dynamicBytes = leBuffer(dynEntries.size * 16).apply {
            for ((tag, value) in dynEntries) {
                putLong(tag)
                putLong(value)
            }
        }.array()
        val dataSize = 24 + dynamicBytes.size

        // 7. Section headers (NULL, .shstrtab, .dynstr, .dynamic) required by Bionic ElfReader
        val offShstrtab = OFF_DATA + dataSize
        val shstrtab = "\u0000.shstrtab\u0000.dynstr\u0000.dynamic\u0000".toByteArray(StandardCharsets.US_ASCII)
        val offShdrs = (offShstrtab + shstrtab.size + 7) and 7.inv()

        val shdrs = leBuffer(64 * 4).apply {
            // Shdr 0: SHT_NULL
            putShdr(0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
            // Shdr 1: .shstrtab (SHT_STRTAB=3)
            putShdr(1, 3, 0, 0, offShstrtab.toLong(), shstrtab.size.toLong(), 0, 0, 1, 0)
            // Shdr 2: .dynstr (SHT_STRTAB=3, SHF_ALLOC=2)
            putShdr(11, 3, 2, OFF_DYNSTR.toLong(), OFF_DYNSTR.toLong(), dynstr.size.toLong(), 0, 0, 1, 0)
            // Shdr 3: .dynamic (SHT_DYNAMIC=6, SHF_WRITE|SHF_ALLOC=3, sh_link=2)
            putShdr(19, 6, 3, OFF_DYNAMIC.toLong(), OFF_DYNAMIC.toLong(), dynamicBytes.size.toLong(), 2, 0, 8, 16)
        }.array()

        // 8. Program headers: PT_LOAD(RX), PT_LOAD(RW), PT_DYNAMIC
        val phdrs = leBuffer(56 * 3).apply {
            putPhdr(1, 5, 0, 0, 0, textEnd.toLong(), textEnd.toLong(), PAGE_ALIGN.toLong())
            putPhdr(1, 6, OFF_DATA.toLong(), OFF_DATA.toLong(), OFF_DATA.toLong(), dataSize.toLong(), dataSize.toLong(), PAGE_ALIGN.toLong())
            putPhdr(2, 6, OFF_DYNAMIC.toLong(), OFF_DYNAMIC.toLong(), OFF_DYNAMIC.toLong(), dynamicBytes.size.toLong(), dynamicBytes.size.toLong(), 8)
        }.array()

        // 9. Elf64_Ehdr
        val ehdr = leBuffer(64).apply {
            put(0x7F); put('E'.code.toByte()); put('L'.code.toByte()); put('F'.code.toByte())
            put(2) // ELFCLASS64
            put(1) // ELFDATA2LSB
            put(1) // EV_CURRENT
            put(0) // ELFOSABI_NONE
            repeat(8) { put(0) }
            putShort(3) // ET_DYN
            putShort(183) // EM_AARCH64
            putInt(1) // EV_CURRENT
            putLong(0L) // e_entry
            putLong(OFF_PHDR.toLong()) // e_phoff
            putLong(offShdrs.toLong()) // e_shoff
            putInt(0) // e_flags
            putShort(64) // e_ehsize
            putShort(56) // e_phentsize
            putShort(3) // e_phnum
            putShort(64) // e_shentsize
            putShort(4) // e_shnum
            putShort(1) // e_shstrndx
        }.array()

        val image = ByteArray(offShdrs + shdrs.size)
        System.arraycopy(ehdr, 0, image, OFF_EHDR, ehdr.size)
        System.arraycopy(phdrs, 0, image, OFF_PHDR, phdrs.size)
        System.arraycopy(hashSec, 0, image, OFF_HASH, hashSec.size)
        System.arraycopy(dynsym, 0, image, OFF_DYNSYM, dynsym.size)
        System.arraycopy(dynstr, 0, image, OFF_DYNSTR, dynstr.size)
        System.arraycopy(reladyn, 0, image, OFF_RELADYN, reladyn.size)
        System.arraycopy(textBytes, 0, image, OFF_TEXT, textBytes.size)
        System.arraycopy(dynamicBytes, 0, image, OFF_DYNAMIC, dynamicBytes.size)
        System.arraycopy(shstrtab, 0, image, offShstrtab, shstrtab.size)
        System.arraycopy(shdrs, 0, image, offShdrs, shdrs.size)
        return image
    }

    private fun detectAndroidSdkInt(): Int {
        return runCatching { Build.VERSION.SDK_INT }.getOrDefault(0)
    }

    private fun chmodExecutable(file: File) {
        file.setReadable(true, false)
        file.setExecutable(true, false)
        runCatching {
            val osClass = Class.forName("android.system.Os")
            val chmodMethod = osClass.getMethod("chmod", String::class.java, Int::class.javaPrimitiveType)
            chmodMethod.invoke(null, file.absolutePath, 493) // 0755 octal
        }
    }

    private fun leBuffer(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun ByteBuffer.putSym(nameOff: Int, info: Int) {
        putInt(nameOff)
        put(info.toByte())
        put(0)
        putShort(0)
        putLong(0L)
        putLong(0L)
    }

    private fun ByteBuffer.putRela(offset: Long, info: Long, addend: Long) {
        putLong(offset)
        putLong(info)
        putLong(addend)
    }

    private fun ByteBuffer.putPhdr(
        type: Int,
        flags: Int,
        offset: Long,
        vaddr: Long,
        paddr: Long,
        filesz: Long,
        memsz: Long,
        align: Long,
    ) {
        putInt(type)
        putInt(flags)
        putLong(offset)
        putLong(vaddr)
        putLong(paddr)
        putLong(filesz)
        putLong(memsz)
        putLong(align)
    }

    private fun ByteBuffer.putShdr(
        name: Int,
        type: Int,
        flags: Long,
        addr: Long,
        offset: Long,
        size: Long,
        link: Int,
        info: Int,
        addralign: Long,
        entsize: Long,
    ) {
        putInt(name)
        putInt(type)
        putLong(flags)
        putLong(addr)
        putLong(offset)
        putLong(size)
        putInt(link)
        putInt(info)
        putLong(addralign)
        putLong(entsize)
    }

    private fun adrp(rd: Int, pc: Int, target: Int): Int {
        val imm = (target ushr 12) - (pc ushr 12)
        return (1 shl 31) or ((imm and 3) shl 29) or (0b10000 shl 24) or (((imm shr 2) and 0x7FFFF) shl 5) or rd
    }

    private fun ldrUoff64(rt: Int, rn: Int, byteOff: Int): Int =
        0xF9400000.toInt() or (((byteOff / 8) and 0xFFF) shl 10) or (rn shl 5) or rt

    private fun strUoff32(rt: Int, rn: Int, byteOff: Int): Int =
        0xB9000000.toInt() or (((byteOff / 4) and 0xFFF) shl 10) or (rn shl 5) or rt

    private fun cbz64(rt: Int, pc: Int, target: Int): Int =
        0xB4000000.toInt() or ((((target - pc) / 4) and 0x7FFFF) shl 5) or rt

    private fun cbnz32(rt: Int, pc: Int, target: Int): Int =
        0x35000000 or ((((target - pc) / 4) and 0x7FFFF) shl 5) or rt

    private fun movn32(rd: Int, imm16: Int): Int = 0x12800000 or ((imm16 and 0xFFFF) shl 5) or rd
    private fun movz32(rd: Int, imm16: Int): Int = 0x52800000 or ((imm16 and 0xFFFF) shl 5) or rd
    private fun movz64(rd: Int, imm16: Int): Int = 0xD2800000.toInt() or ((imm16 and 0xFFFF) shl 5) or rd
    private fun addImm64(rd: Int, rn: Int, imm12: Int): Int =
        0x91000000.toInt() or ((imm12 and 0xFFF) shl 10) or (rn shl 5) or rd

    private fun blr(rn: Int): Int = 0xD63F0000.toInt() or (rn shl 5)
}
