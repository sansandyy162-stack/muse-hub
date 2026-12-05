package com.masdien.musehub.core

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import com.masdien.musehub.core.store.DashboardStore

/**
 * Monitor RAM & CPU proses aplikasi (v1.0.6). Tanpa root.
 *
 * - RAM: [ActivityManager.getProcessMemoryInfo] → totalPss (KB).
 * - CPU%: sampling /proc/<pid>/stat (utime+stime) terhadap total
 *   jiffies /proc/stat selama interval refresh — [CpuSampler] menyimpan
 *   sampel sebelumnya; sampel pertama selalu null ("—").
 * - Memori perangkat: [ActivityManager.MemoryInfo] (total / tersedia).
 * - Hanya proses aplikasi sendiri yang dibaca (UID sama) — tidak ada
 *   akses ke proses aplikasi lain.
 */
object ProcessMonitor {

    data class ProcInfo(
        val slotId: String?,
        val displayName: String,
        val processName: String,
        val pid: Int,
        /** PSS dalam KB; -1 = proses tidak jalan. */
        val pssKb: Long,
        /** CPU% sejak sampel sebelumnya; null = belum ada sampel / tidak jalan. */
        val cpuPercent: Float?,
        val running: Boolean,
        /** Label kursi netral ("Slot N") untuk baris akun; null untuk proses utama (R4). */
        val slotLabel: String? = null,
    )

    data class DeviceMemory(val totalBytes: Long, val availBytes: Long)

    data class Snapshot(
        val main: ProcInfo?,
        val accounts: List<ProcInfo>,
        val deviceMemory: DeviceMemory,
        /** Sesi yang ditandai terbuka (open_sessions.json). */
        val openSessions: Int,
        /** Dari sesi terbuka, yang prosesnya masih warm di RAM. */
        val warmSessions: Int,
    ) {
        /** Total RAM semua proses aplikasi yang sedang jalan. */
        val totalAppPssKb: Long
            get() = (listOfNotNull(main) + accounts)
                .filter { it.running }
                .sumOf { it.pssKb.coerceAtLeast(0L) }
    }

    /** Sampler CPU: simpan sampel sebelumnya per PID; sampel pertama selalu null. */
    class CpuSampler {
        private var prevProc = mapOf<Int, Long>()
        private var prevTotal = 0L

        fun sample(pidsToProcTicks: Map<Int, Long>, totalTicks: Long): Map<Int, Float?> {
            val out = mutableMapOf<Int, Float?>()
            if (prevTotal > 0L && totalTicks > prevTotal) {
                val totalDelta = (totalTicks - prevTotal).toFloat()
                for ((pid, ticks) in pidsToProcTicks) {
                    val prev = prevProc[pid]
                    out[pid] = if (prev != null && ticks >= prev) {
                        ((ticks - prev).toFloat() / totalDelta * 100f).coerceIn(0f, 100f)
                    } else {
                        null
                    }
                }
            } else {
                for (pid in pidsToProcTicks.keys) out[pid] = null
            }
            prevProc = pidsToProcTicks
            prevTotal = totalTicks
            return out
        }
    }

    /** Jiffies CPU proses (utime+stime) dari /proc/<pid>/stat; null bila tidak bisa dibaca. */
    fun readProcTicks(pid: Int): Long? = try {
        val stat = java.io.File("/proc/$pid/stat").readText()
        val afterComm = stat.substringAfterLast(") ")
        val fields = afterComm.trim().split(" ")
        // Sesudah "pid (comm) ": field[0]=state(3) … utime=field[11], stime=field[12].
        val utime = fields.getOrNull(11)?.toLongOrNull() ?: return null
        val stime = fields.getOrNull(12)?.toLongOrNull() ?: return null
        utime + stime
    } catch (e: Exception) {
        null
    }

    /** Total jiffies semua CPU dari baris "cpu" di /proc/stat; 0 bila gagal. */
    fun readTotalCpuTicks(): Long = try {
        val line = java.io.File("/proc/stat").bufferedReader().readLine() ?: return 0L
        line.trim().split(Regex("\\s+")).drop(1).sumOf { it.toLongOrNull() ?: 0L }
    } catch (e: Exception) {
        0L
    }

    fun readDeviceMemory(context: Context): DeviceMemory {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        return try {
            am.getMemoryInfo(mi)
            DeviceMemory(totalBytes = mi.totalMem, availBytes = mi.availMem)
        } catch (e: Exception) {
            DeviceMemory(0L, 0L)
        }
    }

    /**
     * Satu snapshot: proses utama + tiap akun terdaftar (jalan /
     * "tidak aktif"). Dijalankan di thread latar (baca /proc +
     * getProcessMemoryInfo).
     */
    fun snapshot(context: Context, sampler: CpuSampler): Snapshot {
        val appContext = context.applicationContext
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val running = try {
            am.runningAppProcesses ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }.filter {
            it.processName == appContext.packageName ||
                it.processName.startsWith(appContext.packageName + ":")
        }

        val pids = running.map { it.pid }
        val pssByPid: Map<Int, Long> = try {
            if (pids.isEmpty()) {
                emptyMap()
            } else {
                val infos: Array<Debug.MemoryInfo> = am.getProcessMemoryInfo(pids.toIntArray())
                pids.zip(infos.map { it.totalPss.toLong() }).toMap()
            }
        } catch (e: Exception) {
            emptyMap()
        }
        val ticksByPid: Map<Int, Long> = pids.mapNotNull { pid ->
            readProcTicks(pid)?.let { pid to it }
        }.toMap()
        val totalTicks = readTotalCpuTicks()
        val cpuByPid = sampler.sample(ticksByPid, totalTicks)

        val store = AccountStore(appContext)
        val mainProc = running.firstOrNull { it.processName == appContext.packageName }?.let { proc ->
            ProcInfo(
                slotId = null,
                displayName = "Muse Hub (utama)",
                processName = proc.processName,
                pid = proc.pid,
                pssKb = pssByPid[proc.pid] ?: -1L,
                cpuPercent = cpuByPid[proc.pid],
                running = true,
            )
        }
        val accounts = store.accounts().map { entry ->
            val procName = "${appContext.packageName}:${entry.slotId}"
            val proc = running.firstOrNull { it.processName == procName }
            // R4: nama tampil dari SATU helper yang sama dengan
            // dashboard — nama terdeteksi dari sesi (bukan nama
            // tersimpan saja). Label kursi netral "Slot N" ikut
            // dibawa supaya layar tidak menampilkan suffix mentah.
            val info = try {
                DashboardStore.getAccountInfo(appContext, entry.slotId)
            } catch (e: Exception) {
                null
            }
            val name = store.displayName(
                entry.slotId,
                detectedName = info?.detectedName,
                sessionExpired = info?.sessionExpired ?: false,
            )
            val label = store.slotLabel(entry.slotId)
            if (proc != null) {
                ProcInfo(
                    slotId = entry.slotId,
                    displayName = name,
                    processName = proc.processName,
                    pid = proc.pid,
                    pssKb = pssByPid[proc.pid] ?: -1L,
                    cpuPercent = cpuByPid[proc.pid],
                    running = true,
                    slotLabel = label,
                )
            } else {
                ProcInfo(
                    slotId = entry.slotId,
                    displayName = name,
                    processName = procName,
                    pid = -1,
                    pssKb = -1L,
                    cpuPercent = null,
                    running = false,
                    slotLabel = label,
                )
            }
        }
        val openSessions = try {
            DashboardStore.getOpenSessionsRaw(appContext)
        } catch (e: Exception) {
            emptySet()
        }
        val warmSessions = try {
            DashboardStore.getWarmOpenSessions(appContext)
        } catch (e: Exception) {
            emptySet()
        }
        return Snapshot(
            main = mainProc,
            accounts = accounts,
            deviceMemory = readDeviceMemory(appContext),
            openSessions = openSessions.size,
            warmSessions = warmSessions.size,
        )
    }
}
