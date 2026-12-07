package com.mipulse.ai.engine

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File

data class CpuCluster(val cores: List<Int>, val maxKhz: Long) {
    val label: String
        get() = when {
            maxKhz >= 3_000_000 -> "超大核"
            maxKhz >= 2_200_000 -> "大核"
            else -> "小核"
        }
}

/**
 * 设备画像：用于给线程数、上下文规模、KV 精度、批大小找一组「按芯片实测更稳」的默认值。
 * 目标机型：小米 HyperOS 4 + 骁龙 8 至尊版（SM8750 / Qualcomm Oryon）。
 */
data class SocProfile(
    val socModel: String,
    val codename: String,
    val isElite: Boolean,
    val clusters: List<CpuCluster>,
    val totalCores: Int,
    val ramMb: Int,
    val gpuRenderer: String,
    val pageSize16k: Boolean
) {
    val primeCores: Int get() = clusters.firstOrNull { it.maxKhz >= 3_000_000 }?.cores?.size ?: 2
    val bigCores: Int get() = totalCores

    /**
     * decode 单 token 是内存带宽/延迟敏感：线程过多反而抢带宽。
     * 8 Elite 上 4~6 线程最稳；batch(prefill) 是算力敏感：吃满全部核。
     */
    val decodeThreads: Int
        get() = if (isElite) 6 else (totalCores / 2).coerceIn(4, 8)

    val batchThreads: Int get() = if (isElite) totalCores else (totalCores - 1).coerceAtLeast(2)

    /** KV 与计算缓冲都要落在物理内存里，按可用 RAM 反推安全上下文。 */
    // Conservative initial preference only. Actual model geometry and available
    // memory are checked again immediately before allocating the KV cache.
    fun recommendedCtx(): Int = when { ramMb >= 15 * 1024 -> 32768; ramMb >= 11 * 1024 -> 16384; ramMb >= 7 * 1024 -> 8192; else -> 4096 }

    fun summary(): String = buildString {
        append(socModel)
        if (isElite) append(" · 8 Elite 专项档")
        append(" | ").append(totalCores).append("核 [")
        append(clusters.joinToString("/") { "${it.cores.size}×${it.label}" })
        append("] | RAM ").append(ramMb / 1024).append("GB")
        if (gpuRenderer.isNotEmpty()) append(" | GPU ").append(gpuRenderer)
        if (pageSize16k) append(" | 16K页")
    }
}

object SocProfiler {

    fun detect(context: Context): SocProfile {
        val clusters = readClusters()
        val total = clusters.sumOf { it.cores.size }.takeIf { it > 0 } ?: Runtime.getRuntime().availableProcessors()
        val soc = readProp("ro.board.platform").ifEmpty { Build.HARDWARE }
        val model = Build.MODEL ?: "unknown"
        val renderer = readGpu()

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val ramMb = (memInfo.totalMem / (1024 * 1024)).toInt()

        val chip = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else readProp("ro.soc.model")
        val elite = chip.equals("SM8750",true) || chip.startsWith("SM8750-",true) || soc.equals("sun",true) || soc.equals("sm8750",true)

        return SocProfile(
            socModel = if (soc.isEmpty()) model else soc,
            codename = readProp("ro.soc.model").ifEmpty { soc },
            isElite = elite,
            clusters = clusters,
            totalCores = total,
            ramMb = ramMb,
            gpuRenderer = renderer,
            pageSize16k = android.os.Build.VERSION.SDK_INT >= 35 && pageSizeIs16k()
        )
    }

    private fun pageSizeIs16k(): Boolean = try {
        android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) >= 16384
    } catch (t: Throwable) {
        false
    }

    private fun readClusters(): List<CpuCluster> {
        val map = sortedMapOf<Long, MutableList<Int>>()
        for (i in 0 until 32) {
            val max = readLong("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq")
            if (max <= 0) continue
            map.getOrPut(max) { mutableListOf() }.add(i)
        }
        return map.map { (khz, cores) -> CpuCluster(cores.sorted(), khz) }
    }

    fun readLong(path: String): Long = try {
        File(path).readText().trim().toLongOrNull() ?: 0L
    } catch (t: Throwable) {
        0L
    }

    fun thermalStatus(context: Context): Int = runCatching {
        context.getSystemService(android.os.PowerManager::class.java).currentThermalStatus
    }.getOrDefault(-1)

    fun thermalLabel(status: Int): String = when(status) {
        0 -> "正常"; 1 -> "轻度"; 2 -> "中度"; 3 -> "严重"; 4,5,6 -> "过热"; else -> "未知"
    }

    fun readProp(key: String): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("getprop", key))
        p.inputStream.bufferedReader().use { it.readText().trim() }
    } catch (t: Throwable) {
        ""
    }

    private fun readGpu(): String = try {
        val lines = File("/proc/gpuinfo").readLines().firstOrNull { it.contains("GPU", true) }
        lines?.trim()?.take(48) ?: ""
    } catch (t: Throwable) {
        ""
    }
}
