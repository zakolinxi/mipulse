package com.mipulse.ai

import android.app.Application
import com.mipulse.ai.engine.LlamaBridge

class MiPulseApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 尽早加载 native 库：ABI/页大小不匹配要在启动期暴露，而不是第一次说话才崩
        runCatching { LlamaBridge.nativeBackendInfo() }
            .onFailure { android.util.Log.e("MiPulse", "native 加载失败", it) }
    }
}
