package com.yoga.dolbyatmos.audio

import android.content.Context
import android.media.audiofx.AudioEffect
import android.os.Build
import android.util.Log
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

data class RootEngineStatus(
    val driverMountedInHal: Boolean,
    val rootShellGranted: Boolean,
    val detectedRootManagerPkg: String = "",
    val detectedRootManagerName: String = ""
) {
    val isRootNativeActive: Boolean
        get() = driverMountedInHal
}

/**
 * Manages the ARM64 NEON C++20 iOS 27 Native AudioFlinger Driver (`libios27coreaudio.so` + `ios27_ctl`):
 * - Pure RAM (`tmpfs` + `mount --bind` in global mount namespace `su -M`) hot-mount — zero modification to `/vendor`.
 * - Automatic detection via `AudioEffect.queryEffects()` (`a7c27027-1407-4808-9a27-696f73323700`) so Rootless
 *   `DynamicsProcessing` NEVER double-stacks even if the driver was pre-mounted externally.
 * - Sub-35ms glitch-free live toggle (`masterEnabled` + `bypassOnHeadphone`) via `/data/vendor/audio/ios27_ctrl.bin`.
 */
object RootNativeEngineManager {

    private const val TAG = "Ios27RootMgr"
    private const val ASSET_SO_PATH = "root/arm64-v8a/libios27coreaudio.so"
    private const val ASSET_CTL_PATH = "root/arm64-v8a/ios27_ctl"
    private const val UUID_STR = "a7c27027-1407-4808-9a27-696f73323700"
    val IOS27_NATIVE_UUID: UUID = UUID.fromString(UUID_STR)

    private val ROOT_MANAGERS = listOf(
        "me.weishu.kernelsu" to "KernelSU",
        "com.rifsxd.ksunext" to "KernelSU Next",
        "com.topjohnwu.magisk" to "Magisk",
        "me.bmax.apatch" to "APatch",
        "com.sukisu.ultra" to "SukiSU"
    )

    private val mountLock = Any()

    fun isArm64Device(): Boolean {
        return Build.SUPPORTED_64_BIT_ABIS.any { it == "arm64-v8a" }
    }

    fun isDriverRegisteredInAudioFlinger(): Boolean {
        return try {
            AudioEffect.queryEffects()?.any { desc -> desc?.uuid == IOS27_NATIVE_UUID } == true
        } catch (_: Throwable) {
            false
        }
    }

    fun detectInstalledRootManager(context: Context): Pair<String, String> {
        val pm = context.packageManager
        for ((pkg, label) in ROOT_MANAGERS) {
            try {
                if (pm.getLaunchIntentForPackage(pkg) != null) {
                    return pkg to label
                }
            } catch (_: Throwable) {
            }
        }
        return "" to ""
    }

    fun probeStatusQuick(context: Context): RootEngineStatus {
        val mounted = isDriverRegisteredInAudioFlinger()
        val (mgrPkg, mgrName) = detectInstalledRootManager(context)
        return RootEngineStatus(
            driverMountedInHal = mounted,
            rootShellGranted = false,
            detectedRootManagerPkg = mgrPkg,
            detectedRootManagerName = mgrName
        )
    }

    /**
     * Ensures the Root Native C++ driver is hot-mounted in RAM (if Root shell is granted) and syncs
     * `masterEnabled` + `bypassOnHeadphone` into `/data/vendor/audio/ios27_ctrl.bin` without audio glitches.
     */
    fun ensureMountedAndSync(
        context: Context,
        masterEnabled: Boolean,
        bypassOnHeadphone: Boolean,
        forceRemount: Boolean = false
    ): RootEngineStatus = synchronized(mountLock) {
        val appCtx = context.applicationContext
        val (mgrPkg, mgrName) = detectInstalledRootManager(appCtx)

        if (!isArm64Device()) {
            return RootEngineStatus(
                driverMountedInHal = isDriverRegisteredInAudioFlinger(),
                rootShellGranted = false,
                detectedRootManagerPkg = mgrPkg,
                detectedRootManagerName = mgrName
            )
        }

        val (idCode, idOut) = runRootScript("id", timeoutMs = 2500L)
        val hasRoot = (idCode == 0 && idOut.contains("uid=0"))
        val alreadyMounted = isDriverRegisteredInAudioFlinger()

        if (!hasRoot) {
            return RootEngineStatus(
                driverMountedInHal = alreadyMounted,
                rootShellGranted = false,
                detectedRootManagerPkg = mgrPkg,
                detectedRootManagerName = mgrName
            )
        }

        val expectedSoSize = getAssetLength(appCtx, ASSET_SO_PATH)
        val expectedCtlSize = getAssetLength(appCtx, ASSET_CTL_PATH)

        var needsMount = forceRemount || !alreadyMounted
        if (!needsMount && expectedSoSize > 0 && expectedCtlSize > 0) {
            val (_, sizeOut) = runRootScript(
                "wc -c < /data/adb/ios27_root/soundfx/libios27coreaudio.so 2>/dev/null; " +
                    "wc -c < /data/adb/ios27_root/ios27_ctl 2>/dev/null",
                timeoutMs = 2500L
            )
            val nums = sizeOut.lines().mapNotNull { it.trim().toLongOrNull() }
            if (nums.size < 2 || nums[0] != expectedSoSize || nums[1] != expectedCtlSize) {
                needsMount = true
            }
        }

        if (!needsMount) {
            // Fast glitch-free live control sync (< 35 ms, zero audioserver restart!)
            val onOff = if (masterEnabled) "on" else "off"
            val hpFlag = if (bypassOnHeadphone) "1" else "0"
            runRootScript(
                """
                /data/adb/ios27_root/ios27_ctl hp_bypass $hpFlag >/dev/null 2>&1 || true
                /data/adb/ios27_root/ios27_ctl $onOff >/dev/null 2>&1 || true
                pidof ios27_ctl >/dev/null 2>&1 || (nohup /data/adb/ios27_root/ios27_ctl daemon >/dev/null 2>&1 </dev/null &)
                """.trimIndent(),
                timeoutMs = 3500L
            )
            return RootEngineStatus(
                driverMountedInHal = true,
                rootShellGranted = true,
                detectedRootManagerPkg = mgrPkg,
                detectedRootManagerName = mgrName
            )
        }

        // Perform safe pure-RAM tmpfs hot-mount
        val mountedOk = performRamHotMount(appCtx, masterEnabled, bypassOnHeadphone)
        return RootEngineStatus(
            driverMountedInHal = mountedOk || isDriverRegisteredInAudioFlinger(),
            rootShellGranted = true,
            detectedRootManagerPkg = mgrPkg,
            detectedRootManagerName = mgrName
        )
    }

    private fun performRamHotMount(
        context: Context,
        masterEnabled: Boolean,
        bypassOnHeadphone: Boolean
    ): Boolean {
        return try {
            val stageDir = File(context.filesDir, "ios27_root_stage").apply {
                mkdirs()
                setReadable(true, false)
                setExecutable(true, false)
            }
            val soFile = File(stageDir, "libios27coreaudio.so")
            val ctlFile = File(stageDir, "ios27_ctl")
            extractAsset(context, ASSET_SO_PATH, soFile)
            extractAsset(context, ASSET_CTL_PATH, ctlFile)

            // Read clean underlying /vendor/etc/audio_effects.xml (unmounting any stale xml bind first)
            val (_, skuOut) = runRootScript(
                """
                umount -l /vendor/etc/audio_effects.xml 2>/dev/null || true
                sku=${'$'}(getprop ro.boot.product.vendor.sku)
                if [ -n "${'$'}sku" ] && [ -f "/vendor/etc/audio/sku_${'$'}{sku}/audio_effects.xml" ]; then
                  umount -l "/vendor/etc/audio/sku_${'$'}{sku}/audio_effects.xml" 2>/dev/null || true
                  echo "SKU_PATH=/vendor/etc/audio/sku_${'$'}{sku}/audio_effects.xml"
                fi
                """.trimIndent(),
                timeoutMs = 3500L
            )
            val skuXmlRemotePath = skuOut.lineSequence()
                .firstOrNull { it.startsWith("SKU_PATH=") }
                ?.removePrefix("SKU_PATH=")
                ?.trim()
                .orEmpty()

            val (mainCode, mainRawXml) = runRootScript("cat /vendor/etc/audio_effects.xml", timeoutMs = 4000L)
            if (mainCode != 0 || !mainRawXml.contains("<audio_effects_conf")) {
                Log.e(TAG, "Failed reading /vendor/etc/audio_effects.xml")
                return false
            }
            val patchedMainXml = patchAudioEffectsXml(mainRawXml) ?: run {
                Log.e(TAG, "XML validation failed for patched /vendor/etc/audio_effects.xml")
                return false
            }
            val mainXmlStage = File(stageDir, "patched_audio_effects.xml")
            mainXmlStage.writeBytes(patchedMainXml.replace("\r\n", "\n").toByteArray(Charsets.UTF_8))

            var skuXmlStage: File? = null
            if (skuXmlRemotePath.isNotEmpty()) {
                val (skuCode, skuRawXml) = runRootScript("cat \"$skuXmlRemotePath\"", timeoutMs = 4000L)
                if (skuCode == 0 && skuRawXml.contains("<audio_effects_conf")) {
                    val patchedSku = patchAudioEffectsXml(skuRawXml)
                    if (patchedSku != null) {
                        skuXmlStage = File(stageDir, "patched_sku_audio_effects.xml").also {
                            it.writeBytes(patchedSku.replace("\r\n", "\n").toByteArray(Charsets.UTF_8))
                        }
                    }
                }
            }

            val onOff = if (masterEnabled) "on" else "off"
            val hpFlag = if (bypassOnHeadphone) "1" else "0"
            val skuBindBlock = if (skuXmlStage != null && skuXmlRemotePath.isNotEmpty()) {
                """
                cat "${skuXmlStage.absolutePath}" > /data/adb/ios27_root/sku_audio_effects.xml
                chown root:root /data/adb/ios27_root/sku_audio_effects.xml
                chmod 0644 /data/adb/ios27_root/sku_audio_effects.xml
                chcon u:object_r:vendor_configs_file:s0 /data/adb/ios27_root/sku_audio_effects.xml
                mount --bind /data/adb/ios27_root/sku_audio_effects.xml "$skuXmlRemotePath"
                """.trimIndent()
            } else {
                ""
            }

            val mountScript = """
                set -e
                killall -9 ios27_ctl 2>/dev/null || true
                umount -l /vendor/lib64/soundfx 2>/dev/null || true
                umount -l /data/adb/ios27_root/soundfx 2>/dev/null || true

                mkdir -p /data/adb/ios27_root/soundfx
                mount -t tmpfs -o size=32M,mode=0755 tmpfs /data/adb/ios27_root/soundfx

                for f in /vendor/lib64/soundfx/*.so; do
                  bn=${'$'}(basename "${'$'}f")
                  cat "${'$'}f" > "/data/adb/ios27_root/soundfx/${'$'}bn"
                done
                cat "${soFile.absolutePath}" > /data/adb/ios27_root/soundfx/libios27coreaudio.so
                chown -R root:root /data/adb/ios27_root/soundfx
                chmod 0755 /data/adb/ios27_root/soundfx
                chmod 0644 /data/adb/ios27_root/soundfx/*.so
                chcon -R u:object_r:vendor_file:s0 /data/adb/ios27_root/soundfx

                orig_cnt=${'$'}(ls /vendor/lib64/soundfx/*.so | wc -l)
                new_cnt=${'$'}(ls /data/adb/ios27_root/soundfx/*.so | wc -l)
                if [ "${'$'}new_cnt" -le "${'$'}orig_cnt" ]; then
                  umount -l /data/adb/ios27_root/soundfx 2>/dev/null || true
                  exit 2
                fi

                cat "${mainXmlStage.absolutePath}" > /data/adb/ios27_root/audio_effects.xml
                chown root:root /data/adb/ios27_root/audio_effects.xml
                chmod 0644 /data/adb/ios27_root/audio_effects.xml
                chcon u:object_r:vendor_configs_file:s0 /data/adb/ios27_root/audio_effects.xml

                rm -f /data/adb/ios27_root/ios27_ctl
                cat "${ctlFile.absolutePath}" > /data/adb/ios27_root/ios27_ctl
                chown root:root /data/adb/ios27_root/ios27_ctl
                chmod 0755 /data/adb/ios27_root/ios27_ctl

                /data/adb/ios27_root/ios27_ctl $onOff
                /data/adb/ios27_root/ios27_ctl hp_bypass $hpFlag
                chown audioserver:audio /data/vendor/audio/ios27_ctrl.bin 2>/dev/null || true
                chmod 0666 /data/vendor/audio/ios27_ctrl.bin
                chcon u:object_r:vendor_audio_data_file:s0 /data/vendor/audio/ios27_ctrl.bin 2>/dev/null || true

                mount --bind /data/adb/ios27_root/soundfx /vendor/lib64/soundfx
                mount --bind /data/adb/ios27_root/audio_effects.xml /vendor/etc/audio_effects.xml
                $skuBindBlock

                resetprop --delete af.resampler.quality 2>/dev/null || setprop af.resampler.quality "" 2>/dev/null || true
                killall -9 android.hardware.audio.service_64 audioserver 2>/dev/null || true
                sleep 2.0
                nohup /data/adb/ios27_root/ios27_ctl daemon >/dev/null 2>&1 </dev/null &
                echo "MOUNT_DONE"
            """.trimIndent()

            val (mCode, mOut) = runRootScript(mountScript, timeoutMs = 12_000L)
            Log.i(TAG, "RAM hot-mount exit=$mCode out=${mOut.takeLast(160)}")
            isDriverRegisteredInAudioFlinger()
        } catch (e: Throwable) {
            Log.e(TAG, "RAM hot-mount error: ${e.message}")
            false
        }
    }

    internal fun patchAudioEffectsXml(rawXml: String): String? {
        if (rawXml.contains(UUID_STR) || rawXml.contains("libios27coreaudio.so")) {
            return if (validateXmlWellFormed(rawXml)) rawXml else null
        }

        // Mask comment interiors with spaces so indices match rawXml 1:1 while ignoring commented-out tags!
        val masked = maskXmlComments(rawXml)
        val libCloseIdx = masked.indexOf("</libraries>")
        val effCloseIdx = masked.indexOf("</effects>")
        if (libCloseIdx < 0 || effCloseIdx < 0) return null

        val postOpenIdx = masked.indexOf("<postprocess>")
        val postCloseIdx = if (postOpenIdx >= 0) masked.indexOf("</postprocess>", postOpenIdx) else -1
        val musicStreamMatch = if (postOpenIdx >= 0 && postCloseIdx > postOpenIdx) {
            Regex("""<stream\s+type\s*=\s*"music"\s*>""").find(masked, postOpenIdx)
                ?.takeIf { it.range.last < postCloseIdx }
        } else {
            null
        }

        val sb = StringBuilder(rawXml)
        // Insert in descending index order so earlier indices never shift!
        val edits = ArrayList<Pair<Int, String>>(3)

        if (musicStreamMatch != null) {
            edits.add(
                (musicStreamMatch.range.last + 1) to "\n            <apply effect=\"ios27_coreaudio\"/>"
            )
        } else if (postCloseIdx > 0) {
            edits.add(
                postCloseIdx to "    <stream type=\"music\">\n            <apply effect=\"ios27_coreaudio\"/>\n        </stream>\n    "
            )
        } else {
            val anchorIdx = masked.indexOf("<preprocess>")
                .takeIf { it >= 0 }
                ?: masked.lastIndexOf("</audio_effects_conf>")
            if (anchorIdx < 0) return null
            edits.add(
                anchorIdx to "<postprocess>\n        <stream type=\"music\">\n            <apply effect=\"ios27_coreaudio\"/>\n        </stream>\n    </postprocess>\n    "
            )
        }

        edits.add(
            effCloseIdx to "    <effect name=\"ios27_coreaudio\" library=\"ios27_coreaudio\" uuid=\"$UUID_STR\"/>\n    "
        )
        edits.add(
            libCloseIdx to "    <library name=\"ios27_coreaudio\" path=\"libios27coreaudio.so\"/>\n    "
        )

        for ((idx, insertion) in edits.sortedByDescending { it.first }) {
            sb.insert(idx, insertion)
        }

        val result = sb.toString()
        return if (validateXmlWellFormed(result)) result else null
    }

    private fun maskXmlComments(xml: String): String {
        val chars = xml.toCharArray()
        var i = 0
        while (i < chars.size - 3) {
            if (chars[i] == '<' && chars[i + 1] == '!' && chars[i + 2] == '-' && chars[i + 3] == '-') {
                var j = i + 4
                while (j < chars.size - 2) {
                    if (chars[j] == '-' && chars[j + 1] == '-' && chars[j + 2] == '>') {
                        j += 3
                        break
                    }
                    j++
                }
                for (k in i until j.coerceAtMost(chars.size)) {
                    if (chars[k] != '\n' && chars[k] != '\r') chars[k] = ' '
                }
                i = j
            } else {
                i++
            }
        }
        return String(chars)
    }

    private fun validateXmlWellFormed(xml: String): Boolean {
        return try {
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setInput(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)), "UTF-8")
            while (parser.next() != XmlPullParser.END_DOCUMENT) {
                // advance through entire document to verify strict XML syntax
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "XML validation error: ${e.message}")
            false
        }
    }

    private fun getAssetLength(context: Context, assetPath: String): Long {
        return try {
            context.assets.open(assetPath).use { input ->
                var total = 0L
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                }
                total
            }
        } catch (_: Throwable) {
            -1L
        }
    }

    private fun extractAsset(context: Context, assetPath: String, dest: File) {
        context.assets.open(assetPath).use { input ->
            dest.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        dest.setReadable(true, false)
    }

    private fun runRootScript(script: String, timeoutMs: Long): Pair<Int, String> {
        val firstTry = execSuCommand(listOf("su", "-M"), script, timeoutMs)
        if (firstTry.first == 0) return firstTry
        if (firstTry.first == -99) return firstTry // su binary missing / hidden by KernelSU
        // Fallback for su implementations without -M flag
        return execSuCommand(listOf("su"), script, timeoutMs)
    }

    private fun execSuCommand(cmd: List<String>, script: String, timeoutMs: Long): Pair<Int, String> {
        return try {
            val proc = ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
            try {
                proc.outputStream.bufferedWriter(Charsets.UTF_8).use { writer ->
                    writer.write(script)
                    writer.write("\nexit\n")
                    writer.flush()
                }
                val outHolder = StringBuilder()
                val readerThread = Thread {
                    try {
                        proc.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                            outHolder.append(reader.readText())
                        }
                    } catch (_: Throwable) {
                    }
                }
                readerThread.start()
                val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    return -1 to "timeout"
                }
                readerThread.join(600L)
                proc.exitValue() to outHolder.toString()
            } finally {
                try {
                    proc.destroy()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
            -99 to ""
        }
    }
}
