package com.nezhahq.agent.collector

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import com.nezhahq.agent.util.Logger

/**
 * 通过 EGL14 创建离屏上下文获取 GPU 信息。
 *
 * 创建 pbuffer surface（无需可见窗口），调用 GLES20.glGetString()
 * 获取 GPU 渲染器名称和厂商名称，采集完成后立即释放所有 EGL 资源。
 *
 * @return Pair(GL_RENDERER, GL_VENDOR)，失败返回 null
 */
internal fun queryGpuInfoViaEgl(): Pair<String, String>? {
    var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    var context: EGLContext = EGL14.EGL_NO_CONTEXT
    var surface: EGLSurface = EGL14.EGL_NO_SURFACE

    try {
        // 1. 获取 EGL 默认显示设备
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        if (display == EGL14.EGL_NO_DISPLAY) {
            Logger.i("GpuCollector: EGL 默认显示设备不可用")
            return null
        }

        // 2. 初始化 EGL
        val version = IntArray(2)
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
            Logger.i("GpuCollector: EGL 初始化失败")
            return null
        }

        // 3. 选择 EGL 配置（最小化需求：GLES2 + pbuffer 支持）
        val configAttribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        val chosen = EGL14.eglChooseConfig(display, configAttribs, 0, configs, 0, 1, numConfigs, 0)
        // 三个条件都满足才算拿到配置；收进局部变量后后续两处直接使用，无需 !!
        val config = configs[0]?.takeIf { chosen && numConfigs[0] > 0 }
        if (config == null) {
            Logger.i("GpuCollector: EGL 配置选择失败")
            return null
        }

        // 4. 创建 1x1 pbuffer surface（离屏，无需可见窗口）
        val surfaceAttribs = intArrayOf(
            EGL14.EGL_WIDTH, 1,
            EGL14.EGL_HEIGHT, 1,
            EGL14.EGL_NONE
        )
        surface = EGL14.eglCreatePbufferSurface(display, config, surfaceAttribs, 0)
        if (surface == EGL14.EGL_NO_SURFACE) {
            Logger.i("GpuCollector: EGL pbuffer surface 创建失败")
            return null
        }

        // 5. 创建 GLES2 上下文
        val contextAttribs = intArrayOf(
            EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
            EGL14.EGL_NONE
        )
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, contextAttribs, 0)
        if (context == EGL14.EGL_NO_CONTEXT) {
            Logger.i("GpuCollector: EGL 上下文创建失败")
            return null
        }

        // 6. 绑定上下文到当前线程
        if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
            Logger.i("GpuCollector: EGL makeCurrent 失败")
            return null
        }

        // 7. 查询 GPU 信息
        val renderer = GLES20.glGetString(GLES20.GL_RENDERER)?.takeIf { it.isNotBlank() } ?: return null
        val vendor = GLES20.glGetString(GLES20.GL_VENDOR) ?: "unknown"

        Logger.i("GpuCollector: GPU 型号检测成功")
        return Pair(renderer, vendor)
    } catch (e: Exception) {
        Logger.e("GpuCollector: EGL GPU 信息查询异常", e)
        return null
    } finally {
        // 8. 确保释放所有 EGL 资源（无论成功与否）
        try {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
                EGL14.eglTerminate(display)
            }
        } catch (e: Exception) {
            Logger.e("GpuCollector: EGL 资源释放异常", e)
        } finally {
            // 最后一次 EGL 调用，避免后续查询重新创建线程状态。
            try {
                if (!EGL14.eglReleaseThread()) {
                    Logger.e("GpuCollector: EGL 线程状态释放失败 (eglReleaseThread)")
                }
            } catch (e: Exception) {
                Logger.e("GpuCollector: EGL 线程状态释放异常 (eglReleaseThread)", e)
            }
        }
    }
}
