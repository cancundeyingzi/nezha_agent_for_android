package com.nezhahq.agent.service

import com.nezhahq.agent.util.Logger
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Called before this runtime accepts uploads; no live runtime may still own these cache files. */
internal suspend fun cleanupStaleUploads(cacheDir: File) {
    currentCoroutineContext().ensureActive()
    val staleFiles = try {
        cacheDir.listFiles { file ->
            file.name.startsWith("nezha_upload_") && file.name.endsWith(".tmp")
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (exception: Exception) {
        Logger.e("AgentRuntime: 枚举残留上传临时文件失败", exception)
        return
    }
    if (staleFiles == null) {
        Logger.e("AgentRuntime: 枚举残留上传临时文件失败")
        return
    }
    for (staleFile in staleFiles) {
        currentCoroutineContext().ensureActive()
        try {
            if (staleFile.delete()) {
                Logger.i("AgentRuntime: 已清理残留上传临时文件")
            } else {
                Logger.e("AgentRuntime: 删除残留上传临时文件失败")
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (exception: Exception) {
            Logger.e("AgentRuntime: 删除残留上传临时文件失败", exception)
        }
    }
    currentCoroutineContext().ensureActive()
}
