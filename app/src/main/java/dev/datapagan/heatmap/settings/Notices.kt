package dev.datapagan.heatmap.settings

import android.content.res.AssetManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import dev.datapagan.heatmap.Header
import dev.datapagan.heatmap.PageColumn

internal fun AssetManager.noticeInventory(): String {
    val name = list("")!!.single { it.startsWith("runtime-licenses-") && it.endsWith(".csv") }
    return open(name).bufferedReader().useLines { rows ->
        rows.drop(1).joinToString("\n") { row ->
            // The first three fields are Maven identifiers, with neither commas nor quoting.
            val fields = row.split(',', limit = 4)
            val (group, artifact, version) = fields
            val license = fields.last()
            val label =
                when {
                    "apache.org/licenses/LICENSE-2.0" in license -> "Apache-2.0"
                    "BSD-3-Clause" in license -> "BSD-3-Clause"
                    "opensource.org/licenses/MIT" in license -> "MIT"
                    "ARCore Additional Terms" in license -> "ARCore terms"
                    else -> "See inventory"
                }
            "$group:$artifact:$version · $label"
        }
    }
}

private val noticeFiles =
    linkedMapOf(
        "WiFi Heatmap license (LGPL 2.1)" to "LGPL-2.1.txt",
        "Apache License 2.0" to "Apache-2.0.txt",
        "Jakarta Dependency Injection notice" to "Jakarta-NOTICE.txt",
        "Protocol Buffers BSD license" to "protobuf-LICENSE.txt",
        "DataStore bundled protobuf notice" to "DataStore-protobuf-embedded.txt",
        "Mozilla Public License 2.0" to "MPL-2.0.txt",
        "OkHttp Public Suffix List notice" to "okhttp-psl-NOTICE",
        "LLVM license and exceptions" to "LLVM-LICENSE.txt",
        "Argon2 license (CC0 1.0 or Apache 2.0)" to "Argon2-LICENSE.txt",
        "ONNX Runtime license (MIT)" to "ONNX-Runtime-LICENSE.txt",
        "ONNX Runtime third-party notices" to "ONNX-Runtime-ThirdPartyNotices.txt",
    )

@Suppress("FunctionNaming")
@Composable
internal fun NoticesPage(back: () -> Unit) {
    val assets = LocalContext.current.assets
    val browser = LocalUriHandler.current
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler(selected != null) { selected = null }
    val title = selected
    if (title == null) {
        PageColumn {
            Header("Open-source notices", back)
            Text("WiFi Heatmap is licensed under LGPL 2.1.")
            TextButton({ browser.openUri("https://github.com/datapagan1/wifi-heatmap") }) {
                Text("WiFi Heatmap source")
            }
            Text("License texts", style = MaterialTheme.typography.titleLarge)
            for (name in noticeFiles.keys) {
                TextButton({ selected = name }) { Text(name) }
            }
            TextButton({ browser.openUri("https://developers.google.com/ar/develop/terms") }) {
                Text("ARCore terms")
            }
            TextButton({
                browser.openUri(
                    "https://github.com/lysine-dev/okhttp/blob/be5151ac3b63d3db405b9dbb62632c36cc6a657e/" +
                        "okhttp/src/jvmTest/resources/okhttp3/internal/publicsuffix/public_suffix_list.dat"
                )
            }) {
                Text("Public Suffix List corresponding source (OkHttp 5.5.1)")
            }
            Text(
                "The Public Suffix List is covered by MPL 2.0. The native library uses the " +
                    "Android NDK C++ runtime, licensed with LLVM exceptions, and the Argon2 " +
                    "reference code. ONNX Runtime is included for 64-bit ARM phones only."
            )
            Text("Resolved library inventory", style = MaterialTheme.typography.titleLarge)
            Text("Includes metadata-only coordinates; not every entry is a separate binary.")
            Text(remember(assets) { assets.noticeInventory() })
        }
    } else {
        val paragraphs =
            remember(assets, title) {
                assets.open("notices/${noticeFiles.getValue(title)}").bufferedReader().use {
                    it.readText().split("\n\n")
                }
            }
        // One of them has 6,000 lines, more than fits in a single text on screen.
        LazyColumn(
            Modifier.widthIn(max = 760.dp).fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item { Header(title, { selected = null }) }
            items(paragraphs) { Text(it) }
        }
    }
}
