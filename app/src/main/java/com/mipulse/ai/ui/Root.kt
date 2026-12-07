package com.mipulse.ai.ui

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mipulse.ai.ui.theme.Accent
import com.mipulse.ai.ui.theme.Bg
import com.mipulse.ai.ui.theme.Surface1
import com.mipulse.ai.ui.theme.TextSec

private data class Tab(val label: String, val icon: ImageVector)

@Composable
fun Root(vm: AppViewModel) {
    var tab by remember { mutableIntStateOf(0) }
    val snackbar = remember { SnackbarHostState() }
    val toast by vm.toast.collectAsStateWithLifecycle()

    LaunchedEffect(toast) {
        toast?.let {
            snackbar.showSnackbar(it)
            vm.clearToast()
        }
    }

    val tabs = listOf(
        Tab("对话", Icons.Outlined.ChatBubbleOutline),
        Tab("模型", Icons.Filled.Memory),
        Tab("调优", Icons.Filled.Tune),
        Tab("诊断", Icons.Filled.Speed)
    )

    val chatIme = tab == 0 && WindowInsets.ime.getBottom(LocalDensity.current) > 0
    Scaffold(
        containerColor = Bg,
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (!chatIme) NavigationBar(containerColor = Surface1) {
                tabs.forEachIndexed { i, t ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Icon(t.icon, contentDescription = t.label) },
                        label = { Text(t.label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = Accent,
                            selectedTextColor = Accent,
                            indicatorColor = Accent.copy(alpha = 0.14f),
                            unselectedIconColor = TextSec,
                            unselectedTextColor = TextSec
                        )
                    )
                }
            }
        }
    ) { inner ->
        Box(Modifier.fillMaxSize().padding(inner).consumeWindowInsets(inner).then(if(tab==0) Modifier.imePadding() else Modifier)) {
            when (tab) {
                0 -> ChatScreen(vm, imeVisible=chatIme, onOpenModels = { tab = 1 })
                1 -> ModelsScreen(vm)
                2 -> TuningScreen(vm)
                else -> DiagScreen(vm)
            }
        }
    }
}
