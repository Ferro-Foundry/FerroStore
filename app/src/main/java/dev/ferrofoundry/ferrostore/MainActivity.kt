package dev.ferrofoundry.ferrostore

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Button
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import androidx.tv.material3.darkColorScheme
import dev.ferrofoundry.ferrostore.adb.AdbKeyManager
import dev.ferrofoundry.ferrostore.adb.LoopbackAdbClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    private lateinit var keyManager: AdbKeyManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        keyManager = AdbKeyManager(applicationContext)

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFFFF6B35),
                    background = Color(0xFF0D1117),
                    surface = Color(0xFF161B22)
                )
            ) {
                PhaseOneConsole(
                    keyManager = keyManager,
                    selfApkPath = applicationInfo.sourceDir
                )
            }
        }
    }
}

@Composable
private fun PhaseOneConsole(
    keyManager: AdbKeyManager,
    selfApkPath: String
) {
    val scope = rememberCoroutineScope()
    val firstButtonFocus = remember { FocusRequester() }
    val logs = remember { mutableStateListOf("FerroStore Phase 1 — Loopback ADB PoC ready.") }
    var busy by remember { mutableStateOf(false) }

    fun log(msg: String) {
        logs.add(msg)
    }

    LaunchedEffect(Unit) {
        firstButtonFocus.requestFocus()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0D1117))
            .padding(horizontal = 48.dp, vertical = 28.dp)
    ) {
        Text(
            text = "FerroStore TV  •  Loopback ADB Diagnostics",
            color = Color(0xFFF0F6FC),
            fontSize = 26.sp
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Target: 127.0.0.1:5555  |  Streaming pm install-write PoC",
            color = Color(0xFF8B949E),
            fontSize = 14.sp
        )
        Spacer(Modifier.height(20.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Button(
                onClick = {
                    if (busy) return@Button
                    busy = true
                    scope.launch {
                        log("Connecting to 127.0.0.1:5555...")
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                LoopbackAdbClient(keyManager).use { adb ->
                                    adb.connect {
                                        scope.launch { log("Approve the 'Allow USB debugging' prompt on screen...") }
                                    }
                                    val model = adb.shell("getprop ro.product.model")
                                    val sdk = adb.shell("getprop ro.build.version.sdk")
                                    val abi = adb.shell("getprop ro.product.cpu.abi")
                                    val pkgCount = adb.shell("pm list packages")
                                        .lines()
                                        .count { it.startsWith("package:") }
                                    "Connected (${adb.deviceBanner})\nModel: $model | SDK: $sdk | ABI: $abi | Packages: $pkgCount"
                                }
                            }
                        }
                        result.onSuccess { log(it) }
                            .onFailure { log("ERROR: ${it.javaClass.simpleName}: ${it.message}") }
                        busy = false
                    }
                },
                enabled = !busy,
                modifier = Modifier.focusRequester(firstButtonFocus)
            ) {
                Text("1. Test Handshake & Probe STB")
            }

            Button(
                onClick = {
                    if (busy) return@Button
                    busy = true
                    scope.launch {
                        val apkFile = File(selfApkPath)
                        log("Streaming self-APK (${apkFile.length() / 1024} KB) via pm install-write...")
                        val result = withContext(Dispatchers.IO) {
                            runCatching {
                                LoopbackAdbClient(keyManager).use { adb ->
                                    adb.connect()
                                    apkFile.inputStream().use { stream ->
                                        adb.installApkStream(stream, apkFile.length())
                                    }
                                }
                            }
                        }
                        result.onSuccess { log("SILENT INSTALL OK: $it") }
                            .onFailure { log("INSTALL ERROR: ${it.javaClass.simpleName}: ${it.message}") }
                        busy = false
                    }
                },
                enabled = !busy
            ) {
                Text("2. Test Silent Self-Reinstall")
            }

            Button(
                onClick = { logs.clear(); log("Log cleared.") },
                enabled = !busy
            ) {
                Text("Clear Log")
            }
        }

        Spacer(Modifier.height(20.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF161B22))
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(logs) { line ->
                    Text(
                        text = line,
                        color = Color(0xFFE6EDF3),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 14.sp
                    )
                }
            }
        }
    }
}
